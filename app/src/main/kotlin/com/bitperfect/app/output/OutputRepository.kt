package com.bitperfect.app.output

import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.media3.common.Player
import com.bitperfect.app.player.PlayerRepository
import com.bitperfect.app.usb.DeviceStateManager
import com.bitperfect.core.output.OutputDevice
import com.bitperfect.core.output.PlaybackSnapshot
import com.bitperfect.core.output.SpeakerGroupState
import com.bitperfect.core.output.SpeakerPreferences
import com.bitperfect.core.output.SpeakerPreferencesRepository
import com.bitperfect.core.output.TrackInfo
import com.bitperfect.core.output.UsbDacState
import com.bitperfect.core.utils.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

data class PlaybackRoutingState(
    val targetDevice: OutputDevice = OutputDevice.ThisPhone,
    val castPlayer: WiimCastPlayer? = null,
    val useUsbAudioSink: Boolean = false,
    val pauseOnSwitch: Boolean = false,
    val snapshot: PlaybackSnapshot? = null,
    val generation: Long = 0L
)

@OptIn(ExperimentalCoroutinesApi::class)
open class OutputRepository(
    private val context: Context,
    private val playerRepository: PlayerRepository,
    private val scope: CoroutineScope,
    private val speakerPreferencesRepository: SpeakerPreferencesRepository = SpeakerPreferencesRepository(context),
    private val upnpManager: UpnpManager = UpnpManager(context, scope),
    private val wiimControllerFactory: (OutputDevice.Upnp, () -> Int, () -> Unit) -> WiimOutputController = { dev, delayProvider, onLost ->
        WiimOutputController(
            context = context,
            device = dev,
            audioDelayMsProvider = delayProvider,
            onConnectionLost = onLost
        )
    }
) {
    companion object {
        private const val TAG = "OutputRepository"
    }

    private fun <T> safeFlow(defaultValue: T, provider: () -> Flow<T>?): Flow<T> {
        return try {
            provider() ?: flowOf(defaultValue)
        } catch (_: Throwable) {
            flowOf(defaultValue)
        }
    }

    private val _availableDevices = MutableStateFlow<List<OutputDevice>>(
        listOf(OutputDevice.ThisPhone)
    )
    open val availableDevices: StateFlow<List<OutputDevice>> = _availableDevices.asStateFlow()

    var userSelectedDevice: OutputDevice? = null

    private val _activeDevice = MutableStateFlow<OutputDevice>(OutputDevice.ThisPhone)
    open val activeDevice: StateFlow<OutputDevice> = _activeDevice.asStateFlow()

    private val _connectingDeviceId = MutableStateFlow<String?>(null)
    open val connectingDeviceId: StateFlow<String?> = _connectingDeviceId.asStateFlow()

    private val _outputError = MutableSharedFlow<String>(
        extraBufferCapacity = 4,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    open val outputError: SharedFlow<String> = _outputError.asSharedFlow()

    private val _sheetErrorMessage = MutableStateFlow<String?>(null)
    open val sheetErrorMessage: StateFlow<String?> = _sheetErrorMessage.asStateFlow()

    open val usbDacState: StateFlow<UsbDacState>
        get() = DeviceStateManager.dacState

    open val isDiscoveringWifi: StateFlow<Boolean>
        get() = upnpManager.isDiscovering

    open val speakerPreferences: StateFlow<Map<String, SpeakerPreferences>>
        get() = speakerPreferencesRepository.preferences

    private val _speakerGroupState = MutableStateFlow(SpeakerGroupState())
    open val speakerGroupState: StateFlow<SpeakerGroupState> = _speakerGroupState.asStateFlow()

    private val _routingState = MutableStateFlow(PlaybackRoutingState())
    open val routingState: StateFlow<PlaybackRoutingState> = _routingState.asStateFlow()

    private val _isWiredHeadsetConnected = MutableStateFlow(false)
    open val isWiredHeadsetConnected: StateFlow<Boolean> = _isWiredHeadsetConnected.asStateFlow()

    private val _volume = MutableStateFlow(50)
    open val volume: StateFlow<Int> = _volume.asStateFlow()

    private val _activeController = MutableStateFlow<WiimOutputController?>(null)
    private var activeCastPlayer: WiimCastPlayer? = null
    private var routingGeneration: Long = 0L

    private val localIsPlaying: Flow<Boolean> = safeFlow(false) { playerRepository.isPlaying }
    private val localPositionMs: Flow<Long> = safeFlow(0L) { playerRepository.positionMs }
    private val localCurrentIndex: Flow<Int> = safeFlow(0) { playerRepository.currentIndex }
    private val localShuffleEnabled: Flow<Boolean> = safeFlow(false) { playerRepository.shuffleModeEnabled }
    private val localRepeatMode: Flow<Int> = safeFlow(Player.REPEAT_MODE_OFF) { playerRepository.repeatMode }
    private val localTrackTitle: Flow<String?> = safeFlow(null) { playerRepository.currentTrackTitle }
    private val localTrackArtist: Flow<String?> = safeFlow(null) { playerRepository.currentTrackArtist }
    private val localAlbumTitle: Flow<String?> = safeFlow(null) { playerRepository.currentAlbumTitle }

    open val isPlaying: StateFlow<Boolean> = _activeController
        .flatMapLatest { controller -> controller?.isPlaying ?: localIsPlaying }
        .stateIn(scope, SharingStarted.Eagerly, false)

    open val positionMs: StateFlow<Long> = _activeController
        .flatMapLatest { controller -> controller?.positionMs ?: localPositionMs }
        .stateIn(scope, SharingStarted.Eagerly, 0L)

    open val currentTrackIndex: StateFlow<Int> = _activeController
        .flatMapLatest { controller -> controller?.currentTrackIndex ?: localCurrentIndex }
        .stateIn(scope, SharingStarted.Eagerly, 0)

    open val shuffleModeEnabled: StateFlow<Boolean> = _activeController
        .flatMapLatest { controller -> controller?.shuffleModeEnabled ?: localShuffleEnabled }
        .stateIn(scope, SharingStarted.Eagerly, false)

    open val repeatMode: StateFlow<Int> = _activeController
        .flatMapLatest { controller -> controller?.repeatMode ?: localRepeatMode }
        .stateIn(scope, SharingStarted.Eagerly, Player.REPEAT_MODE_OFF)

    open val currentTrackTitle: StateFlow<String?> = _activeController
        .flatMapLatest { controller -> controller?.currentTitle ?: localTrackTitle }
        .stateIn(scope, SharingStarted.Eagerly, null)

    open val currentTrackArtist: StateFlow<String?> = _activeController
        .flatMapLatest { controller -> controller?.currentArtist ?: localTrackArtist }
        .stateIn(scope, SharingStarted.Eagerly, null)

    open val currentAlbumTitle: StateFlow<String?> = _activeController
        .flatMapLatest { controller -> controller?.currentAlbum ?: localAlbumTitle }
        .stateIn(scope, SharingStarted.Eagerly, null)

    private val switchMutex = Mutex()
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private var lastBluetoothDevices: List<OutputDevice.Bluetooth> = emptyList()

    private val bluetoothReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED) {
                val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_DISCONNECTED)
                val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                }
                when (state) {
                    BluetoothProfile.STATE_CONNECTED -> refreshDevices()
                    BluetoothProfile.STATE_DISCONNECTED -> {
                        val active = _activeDevice.value
                        if (active is OutputDevice.Bluetooth && (device == null || device.address == active.address)) {
                            handleExternalDisconnect(active)
                        } else {
                            refreshDevices()
                        }
                    }
                }
            }
        }
    }

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            updateWiredHeadsetState()
            refreshDevices()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            updateWiredHeadsetState()
            if (removedDevices?.any { it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET } == true) {
                DeviceStateManager.rescanIfNeeded()
            }
            refreshDevices()
        }
    }

    private val volumeObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            if (_activeController.value == null && _activeDevice.value !is OutputDevice.UsbDac) {
                syncSystemVolumeToFlow()
            }
        }
    }

    init {
        updateWiredHeadsetState()
        syncSystemVolumeToFlow()
        refreshDevices()

        try {
            val filter = IntentFilter(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(bluetoothReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.registerReceiver(bluetoothReceiver, filter)
            }
        } catch (_: Exception) {
        }

        try {
            audioManager?.registerAudioDeviceCallback(audioDeviceCallback, Handler(Looper.getMainLooper()))
        } catch (_: Exception) {
        }

        try {
            context.contentResolver.registerContentObserver(
                Settings.System.CONTENT_URI,
                true,
                volumeObserver
            )
        } catch (_: Exception) {
        }

        // Keep available devices synchronized with USB DAC state & handle sudden unplug
        scope.launch {
            var previousDacConnected: OutputDevice.UsbDac? = null
            DeviceStateManager.dacState.collect { dac ->
                when (dac) {
                    is UsbDacState.Connected -> {
                        previousDacConnected = OutputDevice.UsbDac(
                            deviceId = dac.deviceId,
                            productName = dac.productName,
                            vendorName = dac.vendorName,
                            protocol = dac.protocol,
                            deviceName = dac.deviceName
                        )
                        rebuildAvailableDevices()
                    }
                    is UsbDacState.Absent,
                    is UsbDacState.PermissionPending -> {
                        val active = _activeDevice.value
                        val removedDac = previousDacConnected
                        previousDacConnected = null
                        rebuildAvailableDevices()
                        if (active is OutputDevice.UsbDac && (removedDac == null || active.deviceId == removedDac.deviceId)) {
                            handleExternalDisconnect(active)
                        }
                    }
                }
            }
        }

        // Keep available devices synchronized with SSDP / Wi-Fi speakers
        scope.launch {
            upnpManager.devices.collect {
                rebuildAvailableDevices()
            }
        }

        // Mirror active Wi-Fi speaker volume into unified volume StateFlow
        scope.launch {
            _activeController
                .flatMapLatest { controller -> controller?.volume ?: flowOf(-1) }
                .collect { remoteVol ->
                    if (remoteVol in 0..100) {
                        _volume.value = remoteVol
                    }
                }
        }
    }

    open fun release() {
        try {
            context.unregisterReceiver(bluetoothReceiver)
        } catch (_: Exception) {
        }
        try {
            audioManager?.unregisterAudioDeviceCallback(audioDeviceCallback)
        } catch (_: Exception) {
        }
        try {
            context.contentResolver.unregisterContentObserver(volumeObserver)
        } catch (_: Exception) {
        }
        upnpManager.stop()
        val ctrl = _activeController.value
        _activeController.value = null
        activeCastPlayer = null
        if (ctrl != null) {
            scope.launch { ctrl.release() }
        }
    }

    // --- Speaker Preferences (Story 5) ---

    open fun resolveDisplayName(device: OutputDevice): String =
        speakerPreferencesRepository.resolveDisplayName(device)

    open fun setSpeakerCustomName(deviceId: String, customName: String?) {
        speakerPreferencesRepository.setCustomName(deviceId, customName)
    }

    open fun setSpeakerAudioDelayMs(deviceId: String, delayMs: Int) {
        speakerPreferencesRepository.setAudioDelayMs(deviceId, delayMs)
    }

    open fun resetSpeakerPreferences(deviceId: String) {
        speakerPreferencesRepository.resetDevicePreferences(deviceId)
    }

    open fun requestUsbDacPermission() {
        DeviceStateManager.requestDacPermissionIfPending()
    }

    open fun clearSheetError() {
        _sheetErrorMessage.value = null
    }

    open fun refreshActiveRemotePlayback() {
        _activeController.value?.triggerImmediatePoll()
    }

    // --- Playback delegation ---

    open suspend fun takeOverAndPlay(tracks: List<TrackInfo>, startIndex: Int) {
        val controller = _activeController.value
        val active = _activeDevice.value
        AppLogger.i(TAG, "takeOverAndPlay device='${active.displayName}' controller=${controller != null} tracks=${tracks.size} startIndex=$startIndex")
        if (controller != null) {
            val shuffle = _activeController.value?.shuffleModeEnabled?.value ?: shuffleModeEnabled.value
            val repeat = _activeController.value?.repeatMode?.value ?: repeatMode.value
            activeCastPlayer?.syncPlaylist(playerRepository.buildMediaItems(tracks))
            val ok = controller.takeOver(
                tracks = tracks,
                startIndex = startIndex,
                startPositionMs = 0L,
                playWhenReady = true,
                shuffleModeEnabled = shuffle,
                repeatMode = repeat
            )
            AppLogger.i(TAG, "takeOverAndPlay remote takeOver ok=$ok")
            if (!ok) {
                val errMsg = "Couldn't play on ${resolveDisplayName(active)}"
                _sheetErrorMessage.value = errMsg
                _outputError.tryEmit(errMsg)
            }
        } else {
            playerRepository.playTrack(tracks, startIndex)
        }
    }

    open suspend fun play() {
        val controller = _activeController.value
        if (controller != null) {
            controller.play()
        } else {
            playerRepository.play()
        }
    }

    open suspend fun pause() {
        val controller = _activeController.value
        if (controller != null) {
            controller.pause()
        } else {
            playerRepository.pause()
        }
    }

    open suspend fun togglePlayPause() {
        val controller = _activeController.value
        if (controller != null) {
            if (controller.isPlaying.value) controller.pause() else controller.play()
        } else {
            playerRepository.togglePlayPause()
        }
    }

    open suspend fun seekTo(positionMs: Long) {
        val controller = _activeController.value
        if (controller != null) {
            controller.seekTo(positionMs)
        } else {
            playerRepository.seekTo(positionMs)
        }
    }

    open suspend fun getPositionMs(): Long {
        val controller = _activeController.value
        return if (controller != null) {
            controller.getPositionMs()
        } else {
            try {
                playerRepository.positionMs?.value ?: 0L
            } catch (_: Throwable) {
                0L
            }
        }
    }

    open suspend fun skipNext() {
        val controller = _activeController.value
        if (controller != null) {
            controller.skipNext()
        } else {
            playerRepository.skipNext()
        }
    }

    open suspend fun skipPrev() {
        val controller = _activeController.value
        if (controller != null) {
            controller.skipPrev()
        } else {
            playerRepository.skipPrev()
        }
    }

    open suspend fun setVolume(volumePercent: Int) {
        val clamped = volumePercent.coerceIn(0, 100)
        val controller = _activeController.value
        if (controller != null) {
            _volume.value = clamped
            controller.setVolume(clamped)
            return
        }
        if (_activeDevice.value is OutputDevice.UsbDac) {
            // Bit-perfect USB DAC bypasses Android mixer; hardware controls volume.
            return
        }
        _volume.value = clamped
        try {
            val am = audioManager ?: return
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val targetIdx = ((clamped / 100f) * max).toInt().coerceIn(0, max)
            am.setStreamVolume(AudioManager.STREAM_MUSIC, targetIdx, 0)
        } catch (_: Exception) {
        }
    }

    open suspend fun setShuffleModeEnabled(enabled: Boolean) {
        val controller = _activeController.value
        if (controller != null) {
            controller.setShuffleModeEnabled(enabled)
        } else {
            playerRepository.setShuffleModeEnabled(enabled)
        }
    }

    open suspend fun toggleShuffle() {
        val controller = _activeController.value
        if (controller != null) {
            controller.setShuffleModeEnabled(!controller.shuffleModeEnabled.value)
        } else {
            playerRepository.toggleShuffle()
        }
    }

    open suspend fun setRepeatMode(mode: Int) {
        val controller = _activeController.value
        if (controller != null) {
            controller.setRepeatMode(mode)
        } else {
            playerRepository.setRepeatMode(mode)
        }
    }

    open suspend fun cycleRepeatMode() {
        val controller = _activeController.value
        if (controller != null) {
            val next = when (controller.repeatMode.value) {
                Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                else -> Player.REPEAT_MODE_OFF
            }
            controller.setRepeatMode(next)
        } else {
            playerRepository.cycleRepeatMode()
        }
    }

    open suspend fun appendToQueue(track: TrackInfo) {
        val controller = _activeController.value
        if (controller != null) {
            controller.appendToQueue(track)
        } else {
            playerRepository.addToQueue(track)
        }
    }

    open suspend fun appendAlbumToQueue(tracks: List<TrackInfo>) {
        val controller = _activeController.value
        if (controller != null) {
            controller.appendAlbumToQueue(tracks)
        } else {
            playerRepository.addAlbumToQueue(tracks)
        }
    }

    open suspend fun insertNextInQueue(track: TrackInfo) {
        val controller = _activeController.value
        if (controller != null) {
            controller.insertNextInQueue(track)
        } else {
            playerRepository.playNext(track)
        }
    }

    open suspend fun insertAlbumNextInQueue(tracks: List<TrackInfo>) {
        val controller = _activeController.value
        if (controller != null) {
            controller.insertAlbumNextInQueue(tracks)
        } else {
            playerRepository.playAlbumNext(tracks)
        }
    }

    open suspend fun reorderQueue(fromIndex: Int, toIndex: Int) {
        val controller = _activeController.value
        if (controller != null) {
            controller.reorderQueue(fromIndex, toIndex)
        } else {
            playerRepository.moveMediaItem(fromIndex, toIndex)
        }
    }

    open suspend fun removeFromQueue(index: Int) {
        val controller = _activeController.value
        if (controller != null) {
            controller.removeFromQueue(index)
        } else {
            playerRepository.removeMediaItem(index)
        }
    }

    // --- Transactional Output Switching (Stories 2 & 3) ---

    open fun switchTo(target: OutputDevice, currentTracks: List<TrackInfo>, currentIndex: Int) {
        scope.launch(Dispatchers.Main) {
            switchToAndAwait(target, currentTracks, currentIndex)
        }
    }

    open suspend fun switchToAndAwait(
        target: OutputDevice,
        currentTracks: List<TrackInfo>,
        currentIndex: Int
    ): Boolean = switchMutex.withLock {
        _sheetErrorMessage.value = null
        val previousDevice = _activeDevice.value
        if (target.id == previousDevice.id) {
            userSelectedDevice = target
            _connectingDeviceId.value = null
            return@withLock true
        }

        _connectingDeviceId.value = target.id
        AppLogger.i(TAG, "switchToAndAwait: '${previousDevice.displayName}' -> '${target.displayName}' (id=${target.id}) tracks=${currentTracks.size} index=$currentIndex")
        try {
            val snapshot = captureCurrentSnapshot(currentTracks, currentIndex)
            AppLogger.d(TAG, "Captured hand-off snapshot: tracks=${snapshot.tracks.size} idx=${snapshot.currentIndex} pos=${snapshot.positionMs}ms playing=${snapshot.isPlaying}")

            when (target) {
                is OutputDevice.Upnp -> {
                    val newController = wiimControllerFactory(
                        target,
                        { speakerPreferencesRepository.getAudioDelayMs(target.id) },
                        { handleExternalDisconnect(target) }
                    )

                    val connected = try {
                        newController.takeOver(
                            tracks = snapshot.tracks,
                            startIndex = snapshot.currentIndex,
                            startPositionMs = snapshot.positionMs,
                            playWhenReady = snapshot.isPlaying,
                            shuffleModeEnabled = snapshot.shuffleModeEnabled,
                            repeatMode = snapshot.repeatMode
                        )
                    } catch (e: Exception) {
                        AppLogger.w(TAG, "takeOver exception for ${target.displayName}: ${e.message}")
                        false
                    }

                    AppLogger.i(TAG, "switchToAndAwait Upnp '${target.displayName}' -> connected=$connected")
                    if (!connected) {
                        try {
                            newController.release()
                        } catch (_: Exception) {
                        }
                        val errMsg = "Couldn't connect to ${resolveDisplayName(target)}"
                        _sheetErrorMessage.value = errMsg
                        _outputError.tryEmit(errMsg)
                        return@withLock false
                    }

                    val oldController = _activeController.value
                    if (oldController == null) {
                        try {
                            playerRepository.pause()
                        } catch (_: Exception) {
                        }
                    }

                    val mediaItems: List<androidx.media3.common.MediaItem> = try {
                        @Suppress("USELESS_ELVIS")
                        playerRepository.buildMediaItems(snapshot.tracks) ?: emptyList()
                    } catch (_: Throwable) {
                        emptyList()
                    }
                    val castPlayer = withContext(Dispatchers.Main) {
                        WiimCastPlayer(newController, mediaItems)
                    }

                    _activeController.value = newController
                    activeCastPlayer = castPlayer
                    userSelectedDevice = target
                    _activeDevice.value = target
                    _speakerGroupState.value = SpeakerGroupState(
                        primaryDeviceId = target.id,
                        memberDeviceIds = setOf(target.id),
                        supportsMultiRoom = target.supportsLinkPlay
                    )
                    _volume.value = newController.volume.value

                    routingGeneration++
                    _routingState.value = PlaybackRoutingState(
                        targetDevice = target,
                        castPlayer = castPlayer,
                        useUsbAudioSink = false,
                        pauseOnSwitch = false,
                        snapshot = snapshot,
                        generation = routingGeneration
                    )

                    if (oldController != null && oldController !== newController) {
                        try {
                            oldController.release()
                        } catch (_: Exception) {
                        }
                    }
                    return@withLock true
                }

                is OutputDevice.UsbDac,
                is OutputDevice.ThisPhone,
                is OutputDevice.Bluetooth -> {
                    val oldController = _activeController.value
                    val needUsbSink = target is OutputDevice.UsbDac
                    val wasUsbSink = previousDevice is OutputDevice.UsbDac
                    val wasRemote = oldController != null

                    val delayOffsetMs = speakerPreferencesRepository.getAudioDelayMs(target.id)
                    val adjustedSnapshot = snapshot.copy(
                        positionMs = (snapshot.positionMs + delayOffsetMs).coerceAtLeast(0L)
                    )

                    _activeController.value = null
                    activeCastPlayer = null
                    userSelectedDevice = target
                    _activeDevice.value = target
                    _speakerGroupState.value = SpeakerGroupState(
                        primaryDeviceId = target.id,
                        memberDeviceIds = setOf(target.id),
                        supportsMultiRoom = false
                    )
                    syncSystemVolumeToFlow()

                    if (wasRemote || needUsbSink != wasUsbSink) {
                        routingGeneration++
                        _routingState.value = PlaybackRoutingState(
                            targetDevice = target,
                            castPlayer = null,
                            useUsbAudioSink = needUsbSink,
                            pauseOnSwitch = false,
                            snapshot = adjustedSnapshot,
                            generation = routingGeneration
                        )
                    }

                    if (oldController != null) {
                        try {
                            oldController.release()
                        } catch (_: Exception) {
                        }
                    }
                    return@withLock true
                }
            }
        } finally {
            _connectingDeviceId.value = null
        }
    }

    open fun handleExternalDisconnect(disconnected: OutputDevice) {
        AppLogger.w(TAG, "handleExternalDisconnect for '${disconnected.displayName}' (id=${disconnected.id})")
        scope.launch(Dispatchers.Main) {
            switchMutex.withLock {
                val active = _activeDevice.value
                if (active.id != disconnected.id) {
                    AppLogger.d(TAG, "Ignoring stale disconnect for ${disconnected.id}; active is ${active.id}")
                    refreshDevices()
                    return@withLock
                }

                val snapshot = captureCurrentSnapshot(emptyList(), 0)
                val oldController = _activeController.value
                _activeController.value = null
                activeCastPlayer = null

                if (disconnected is OutputDevice.Upnp) {
                    upnpManager.removeDevice(disconnected.id)
                }

                userSelectedDevice = OutputDevice.ThisPhone
                _activeDevice.value = OutputDevice.ThisPhone
                _speakerGroupState.value = SpeakerGroupState(
                    primaryDeviceId = OutputDevice.ThisPhone.id,
                    memberDeviceIds = setOf(OutputDevice.ThisPhone.id),
                    supportsMultiRoom = false
                )
                syncSystemVolumeToFlow()

                val pausedSnapshot = snapshot.copy(isPlaying = false)
                routingGeneration++
                _routingState.value = PlaybackRoutingState(
                    targetDevice = OutputDevice.ThisPhone,
                    castPlayer = null,
                    useUsbAudioSink = false,
                    pauseOnSwitch = true,
                    snapshot = pausedSnapshot,
                    generation = routingGeneration
                )

                if (disconnected is OutputDevice.Bluetooth) {
                    playerRepository.pause()
                }

                val message = "${resolveDisplayName(disconnected)} disconnected. Playback paused."
                _sheetErrorMessage.value = message
                _outputError.tryEmit(message)
                rebuildAvailableDevices()

                if (oldController != null) {
                    scope.launch(Dispatchers.IO) {
                        try {
                            oldController.release()
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        }
    }

    private suspend fun captureCurrentSnapshot(
        fallbackTracks: List<TrackInfo>,
        fallbackIndex: Int
    ): PlaybackSnapshot {
        val controller = _activeController.value
        if (controller != null) {
            val ctrlTracks = controller.tracks.value.ifEmpty { fallbackTracks }
            val safeIdx = if (ctrlTracks.isEmpty()) 0 else controller.currentTrackIndex.value.coerceIn(0, ctrlTracks.lastIndex)
            return PlaybackSnapshot(
                tracks = ctrlTracks,
                currentIndex = safeIdx,
                positionMs = controller.getPositionMs().coerceAtLeast(0L),
                isPlaying = controller.isPlaying.value,
                shuffleModeEnabled = controller.shuffleModeEnabled.value,
                repeatMode = controller.repeatMode.value
            )
        }
        val captured: PlaybackSnapshot? = try {
            playerRepository.captureSnapshot(fallbackTracks, fallbackIndex)
        } catch (_: Throwable) {
            null
        }
        return captured ?: PlaybackSnapshot(
            tracks = fallbackTracks,
            currentIndex = if (fallbackTracks.isEmpty()) 0 else fallbackIndex.coerceIn(0, fallbackTracks.lastIndex),
            positionMs = 0L,
            isPlaying = false,
            shuffleModeEnabled = false,
            repeatMode = Player.REPEAT_MODE_OFF
        )
    }

    // --- Discovery ---

    open fun startLiveDiscovery() {
        refreshDevices()
        DeviceStateManager.rescanIfNeeded()
        upnpManager.startLiveDiscovery()
    }

    open fun stopLiveDiscovery() {
        upnpManager.stopLiveDiscovery()
    }

    open fun refreshDevices() {
        scope.launch {
            val btDevices = fetchConnectedA2dpDevices()
            lastBluetoothDevices = btDevices
            rebuildAvailableDevices()

            if (btDevices.isNotEmpty() && _activeDevice.value is OutputDevice.ThisPhone && userSelectedDevice == null) {
                switchMutex.withLock {
                    if (_activeDevice.value is OutputDevice.ThisPhone && userSelectedDevice == null) {
                        val bt = btDevices.first()
                        _activeDevice.value = bt
                        _speakerGroupState.value = SpeakerGroupState(
                            primaryDeviceId = bt.id,
                            memberDeviceIds = setOf(bt.id),
                            supportsMultiRoom = false
                        )
                    }
                }
            }
        }
    }

    private fun rebuildAvailableDevices() {
        val devices = mutableListOf<OutputDevice>(OutputDevice.ThisPhone)
        devices.addAll(lastBluetoothDevices)

        when (val dac = DeviceStateManager.dacState.value) {
            is UsbDacState.Connected -> {
                devices.add(
                    OutputDevice.UsbDac(
                        deviceId = dac.deviceId,
                        productName = dac.productName,
                        vendorName = dac.vendorName,
                        protocol = dac.protocol,
                        deviceName = dac.deviceName
                    )
                )
            }
            else -> {}
        }

        devices.addAll(upnpManager.devices.value)
        _availableDevices.value = devices
    }

    private fun updateWiredHeadsetState() {
        try {
            val outputs = audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS) ?: emptyArray()
            _isWiredHeadsetConnected.value = outputs.any { info ->
                info.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    info.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    info.type == AudioDeviceInfo.TYPE_LINE_ANALOG ||
                    info.type == AudioDeviceInfo.TYPE_AUX_LINE
            }
        } catch (_: Exception) {
        }
    }

    private fun syncSystemVolumeToFlow() {
        try {
            val am = audioManager ?: return
            val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            _volume.value = ((cur * 100f) / max).toInt().coerceIn(0, 100)
        } catch (_: Exception) {
        }
    }

    private suspend fun fetchConnectedA2dpDevices(): List<OutputDevice.Bluetooth> =
        suspendCancellableCoroutine { cont ->
            try {
                val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
                val adapter = manager?.adapter
                if (adapter == null || !adapter.isEnabled) {
                    if (cont.isActive) cont.resume(emptyList())
                    return@suspendCancellableCoroutine
                }
                val profileProxyResult = adapter.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
                    override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                        try {
                            @Suppress("MissingPermission")
                            val connectedDevices = proxy.connectedDevices
                            val result = connectedDevices.map { bt ->
                                @Suppress("MissingPermission")
                                OutputDevice.Bluetooth(
                                    address = bt.address,
                                    name = bt.name ?: "Bluetooth Device",
                                    batteryPercent = null
                                )
                            }
                            adapter.closeProfileProxy(profile, proxy)
                            if (cont.isActive) cont.resume(result)
                        } catch (_: Exception) {
                            adapter.closeProfileProxy(profile, proxy)
                            if (cont.isActive) cont.resume(emptyList())
                        }
                    }

                    override fun onServiceDisconnected(profile: Int) {
                        if (cont.isActive) cont.resume(emptyList())
                    }
                }, BluetoothProfile.A2DP)

                if (!profileProxyResult) {
                    if (cont.isActive) cont.resume(emptyList())
                }
            } catch (_: Exception) {
                if (cont.isActive) cont.resume(emptyList())
            }
        }
}
