package com.bitperfect.app.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import com.bitperfect.core.utils.AppLogger
import com.bitperfect.core.UsbDebugLogger
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.ByteBuffer

class UsbDriveDetector(
    private val context: Context,
    private val transportFactory: ((android.hardware.usb.UsbDeviceConnection) -> UsbTransport)? = null
) {
    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager

    private val _driveStatus = MutableStateFlow<DriveStatus>(DriveStatus.NoDrive)
    val driveStatus: StateFlow<DriveStatus> = _driveStatus.asStateFlow()

    private var usbConnection: android.hardware.usb.UsbDeviceConnection? = null
    private var massStorageInterface: UsbInterface? = null
    var transport: UsbTransport? = null
    var inEndpoint: UsbEndpoint? = null
    var outEndpoint: UsbEndpoint? = null

    @Volatile
    private var targetDeviceName: String? = null
    @Volatile
    private var targetVendorId: Int? = null
    @Volatile
    private var targetProductId: Int? = null

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val connectionLock = Mutex()
    private val pollTransferMutex = Mutex()
    @Volatile
    private var pollingPaused = false
    @Volatile
    private var interrogateJob: Job? = null
    @Volatile
    private var pollingJob: Job? = null
    @Volatile
    private var reconnectJob: Job? = null

    @Volatile
    private var pendingPermissionDeviceName: String? = null
    @Volatile
    private var pendingPermissionTimestampMs: Long = 0L
    private val knownNonOpticalDevices = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    @Volatile
    private var virtualTransport: VirtualCdTransport? = null

    val isVirtualDriveActive: Boolean
        get() = virtualTransport != null || transport is VirtualEndpointlessTransport

    private val ACTION_USB_PERMISSION = "com.bitperfect.app.USB_PERMISSION"

    private fun extractUsbDevice(intent: Intent): UsbDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    }

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    val device = extractUsbDevice(intent)
                    if (device != null && pendingPermissionDeviceName == device.deviceName) {
                        pendingPermissionDeviceName = null
                    }
                    if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                        device?.let { startInterrogation(it) }
                    } else {
                        AppLogger.d(TAG, "permission denied for device $device")
                        pendingPermissionDeviceName = null
                        _driveStatus.value = DriveStatus.PermissionDenied
                    }
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    val device = extractUsbDevice(intent)
                    device?.let { onDeviceAttached(it) }
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    val device = extractUsbDevice(intent)
                    if (device != null) {
                        knownNonOpticalDevices.remove(device.deviceName)
                        if (pendingPermissionDeviceName == device.deviceName) {
                            pendingPermissionDeviceName = null
                        }
                        if (targetDeviceName == null || device.deviceName == targetDeviceName) {
                            targetDeviceName = null
                            interrogateJob?.cancel()
                            interrogateJob = null
                            pollingJob?.cancel()
                            pollingJob = null
                            reconnectJob?.cancel()
                            reconnectJob = null
                            cleanupConnection()
                            _driveStatus.value = DriveStatus.NoDrive
                        }
                    }
                }
            }
        }
    }

    init {
        val filter = IntentFilter(ACTION_USB_PERMISSION).apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(
            context,
            usbReceiver,
            filter,
            ContextCompat.RECEIVER_EXPORTED
        )

        // Scan for existing devices on startup
        scanForDevices()
    }

    fun reportError(message: String) {
        val currentInfo = _driveStatus.value.info
        _driveStatus.value = DriveStatus.Error(message, currentInfo)
    }

    fun onDeviceAttached(device: UsbDevice) {
        if (!isMassStorageDevice(device)) return
        knownNonOpticalDevices.remove(device.deviceName)
        checkAndRequestPermission(device, force = false)
    }

    fun rescanIfNeeded() {
        if (isVirtualDriveActive) return
        val currentStatus = _driveStatus.value
        val attachedMassStorage = usbManager.deviceList.values.filter { isMassStorageDevice(it) }

        val activeDeviceName = targetDeviceName
        if (activeDeviceName != null &&
            currentStatus !is DriveStatus.NoDrive &&
            currentStatus !is DriveStatus.NotOptical &&
            currentStatus !is DriveStatus.Error &&
            currentStatus !is DriveStatus.PermissionDenied
        ) {
            val stillAttached = attachedMassStorage.any { it.deviceName == activeDeviceName }
            if (!stillAttached && interrogateJob?.isActive != true && reconnectJob?.isActive != true) {
                UsbDebugLogger.log("rescanIfNeeded: target device $activeDeviceName disappeared, resetting")
                scanForDevices()
                return
            }
        }

        val isConnectingStale = currentStatus is DriveStatus.Connecting &&
            interrogateJob?.isActive != true &&
            reconnectJob?.isActive != true &&
            (pendingPermissionDeviceName == null ||
                (System.currentTimeMillis() - pendingPermissionTimestampMs) >= PERMISSION_COOLDOWN_MS)

        if (currentStatus is DriveStatus.NoDrive ||
            currentStatus is DriveStatus.Error ||
            currentStatus is DriveStatus.PermissionDenied ||
            isConnectingStale
        ) {
            if (interrogateJob?.isActive == true || reconnectJob?.isActive == true) return
            val candidate = attachedMassStorage.firstOrNull { it.deviceName !in knownNonOpticalDevices }
            if (candidate != null) {
                if (currentStatus is DriveStatus.PermissionDenied && !usbManager.hasPermission(candidate)) {
                    return
                }
                UsbDebugLogger.log("rescanIfNeeded: found candidate ${candidate.deviceName} while in $currentStatus")
                checkAndRequestPermission(candidate, force = false)
            } else if ((currentStatus is DriveStatus.Error ||
                    currentStatus is DriveStatus.PermissionDenied ||
                    isConnectingStale) && attachedMassStorage.isEmpty()
            ) {
                _driveStatus.value = DriveStatus.NoDrive
            }
        }
    }

    fun scanForDevices() {
        val activeVirtual = virtualTransport
        if (activeVirtual != null) {
            startVirtualInterrogation(activeVirtual)
            return
        }

        interrogateJob?.cancel()
        interrogateJob = null
        pollingJob?.cancel()
        pollingJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        targetDeviceName = null
        pendingPermissionDeviceName = null
        knownNonOpticalDevices.clear()
        cleanupConnection()
        _driveStatus.value = DriveStatus.NoDrive

        val deviceList = usbManager.deviceList
        for (device in deviceList.values) {
            if (isMassStorageDevice(device)) {
                checkAndRequestPermission(device, force = true)
                return
            }
        }
    }

    fun attachVirtualDrive(
        preset: VirtualDiscPreset = VirtualDiscPreset.KYUSS_BLUES_FOR_THE_RED_SUN,
        simulateSpinUp: Boolean = true,
        simulateTransientJitter: Boolean = false
    ): VirtualCdTransport {
        val vTransport = VirtualCdTransport(
            initialPreset = preset,
            simulateSpinUp = simulateSpinUp,
            simulateTransientJitter = simulateTransientJitter
        )
        virtualTransport = vTransport
        startVirtualInterrogation(vTransport)
        return vTransport
    }

    fun detachVirtualDrive() {
        virtualTransport = null
        scanForDevices()
    }

    fun swapVirtualDisc(preset: VirtualDiscPreset) {
        val vTransport = virtualTransport ?: return
        vTransport.loadDisc(preset, withSpinUp = true)
        startVirtualInterrogation(vTransport)
    }

    fun reloadVirtualTray() {
        val vTransport = virtualTransport ?: return
        vTransport.closeTrayAndReload(withSpinUp = true)
        startVirtualInterrogation(vTransport)
    }

    fun setVirtualJitterSimulation(enabled: Boolean) {
        virtualTransport?.simulateTransientJitter = enabled
    }

    @Synchronized
    private fun startVirtualInterrogation(vTransport: VirtualCdTransport) {
        val previousInterrogate = interrogateJob
        pollingJob?.cancel()
        pollingJob = null
        reconnectJob?.cancel()
        reconnectJob = null

        interrogateJob = scope.launch {
            previousInterrogate?.cancelAndJoin()
            connectionLock.withLock {
                interrogateVirtualDevice(vTransport)
            }
        }
    }

    private suspend fun interrogateVirtualDevice(vTransport: VirtualCdTransport) {
        if (virtualTransport !== vTransport) return
        UsbDebugLogger.log("interrogateVirtualDevice: preset=${vTransport.preset.name}")
        pollingJob?.cancel()
        pollingJob = null
        cleanupConnection()

        if (virtualTransport !== vTransport) return
        _driveStatus.value = DriveStatus.Connecting()
        targetDeviceName = VirtualCdTransport.VIRTUAL_DEVICE_PATH
        targetVendorId = 0x1D6B
        targetProductId = 0x0002
        transport = vTransport
        inEndpoint = null
        outEndpoint = null

        try {
            val baseInfo = ScsiInquiryCommand(vTransport, null, null).execute()
            if (baseInfo == null) {
                _driveStatus.value = DriveStatus.Error("Virtual INQUIRY command failed")
                cleanupConnection()
                return
            }
            val info = baseInfo.copy(
                vendorId = 0x1D6B,
                productId = 0x0002,
                devicePath = VirtualCdTransport.VIRTUAL_DEVICE_PATH
            )

            val cbwTag = vTransport.nextTag()
            when (executeSingleTestUnitReady(vTransport, null, null, cbwTag)) {
                TurResult.READY -> {
                    val tocResult = readTocWithRetry(vTransport, null, null)
                    if (tocResult != null) {
                        _driveStatus.value = DriveStatus.DiscReady(info, tocResult.first, tocResult.second)
                    } else {
                        _driveStatus.value = DriveStatus.Error("Failed to read virtual disc layout", info)
                    }
                }
                TurResult.SPINNING_UP -> _driveStatus.value = DriveStatus.SpinningUp(info)
                TurResult.TRAY_OPEN -> _driveStatus.value = DriveStatus.Open(info)
                TurResult.NOT_READY, TurResult.TRANSFER_ERROR -> _driveStatus.value = DriveStatus.Empty(info)
                TurResult.CONNECTION_DEAD -> {
                    _driveStatus.value = DriveStatus.Error("Virtual connection error", info)
                    cleanupConnection()
                    return
                }
            }

            startPollingLoop(info)
        } catch (e: CancellationException) {
            cleanupConnection()
            throw e
        } catch (e: Exception) {
            AppLogger.e(TAG, "Error interrogating virtual device", e)
            _driveStatus.value = DriveStatus.Error(e.message ?: "Unknown virtual drive error", _driveStatus.value.info)
            cleanupConnection()
        }
    }

    fun destroy() {
        context.unregisterReceiver(usbReceiver)
        interrogateJob?.cancel()
        pollingJob?.cancel()
        reconnectJob?.cancel()
        cleanupConnection()
    }

    private fun cleanupConnection() {
        try {
            massStorageInterface?.let { usbConnection?.releaseInterface(it) }
            usbConnection?.close()
        } catch (e: Exception) {
            AppLogger.e(TAG, "Error cleaning up USB connection", e)
        } finally {
            usbConnection = null
            massStorageInterface = null
            transport = null
            inEndpoint = null
            outEndpoint = null
        }
    }

    private fun isMassStorageDevice(device: UsbDevice): Boolean {
        for (i in 0 until device.interfaceCount) {
            val usbInterface = device.getInterface(i)
            // Class 8 (Mass Storage), Subclass 2 (ATAPI) or 6 (SCSI)
            if (usbInterface.interfaceClass == 8 &&
                (usbInterface.interfaceSubclass == 2 || usbInterface.interfaceSubclass == 6)) {
                return true
            }
        }
        return false
    }

    private fun isAlreadyTrackingDevice(deviceName: String): Boolean {
        if (targetDeviceName != deviceName) return false
        val status = _driveStatus.value
        if (status is DriveStatus.Error || status is DriveStatus.NoDrive || status is DriveStatus.PermissionDenied) {
            return interrogateJob?.isActive == true
        }
        return interrogateJob?.isActive == true || (pollingJob?.isActive == true && usbConnection != null)
    }

    private fun checkAndRequestPermission(device: UsbDevice, force: Boolean = false) {
        if (!isMassStorageDevice(device)) return
        if (!force && isAlreadyTrackingDevice(device.deviceName)) {
            UsbDebugLogger.log("Ignoring duplicate attach for active device ${device.deviceName}")
            return
        }

        if (usbManager.hasPermission(device)) {
            pendingPermissionDeviceName = null
            startInterrogation(device, force = force)
        } else {
            val now = System.currentTimeMillis()
            if (!force &&
                pendingPermissionDeviceName == device.deviceName &&
                (now - pendingPermissionTimestampMs) < PERMISSION_COOLDOWN_MS
            ) {
                UsbDebugLogger.log("Permission request already pending for ${device.deviceName}")
                return
            }
            pendingPermissionDeviceName = device.deviceName
            pendingPermissionTimestampMs = now
            _driveStatus.value = DriveStatus.Connecting()
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val permissionIntent = PendingIntent.getBroadcast(
                context, 0, Intent(ACTION_USB_PERMISSION).apply {
                    `package` = context.packageName
                }, flags
            )
            usbManager.requestPermission(device, permissionIntent)
        }
    }

    @Synchronized
    private fun startInterrogation(device: UsbDevice, force: Boolean = false) {
        if (!force && isAlreadyTrackingDevice(device.deviceName)) {
            UsbDebugLogger.log("Ignoring duplicate startInterrogation for ${device.deviceName}")
            return
        }
        targetDeviceName = device.deviceName
        targetVendorId = device.vendorId
        targetProductId = device.productId

        val previousInterrogate = interrogateJob
        pollingJob?.cancel()
        pollingJob = null
        reconnectJob?.cancel()
        reconnectJob = null

        interrogateJob = scope.launch {
            previousInterrogate?.cancelAndJoin()
            connectionLock.withLock {
                interrogateDevice(device)
            }
        }
    }

    private suspend fun interrogateDevice(device: UsbDevice) {
        UsbDebugLogger.log("interrogateDevice for ${device.vendorId}:${device.productId}")
        pollingJob?.cancel()
        pollingJob = null
        cleanupConnection()

        _driveStatus.value = DriveStatus.Connecting()
        var massStorageInterface: UsbInterface? = null
        var inEndpoint: UsbEndpoint? = null
        var outEndpoint: UsbEndpoint? = null

        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            if (intf.interfaceClass == 8 && (intf.interfaceSubclass == 2 || intf.interfaceSubclass == 6)) {
                massStorageInterface = intf
                for (j in 0 until intf.endpointCount) {
                    val ep = intf.getEndpoint(j)
                    if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                        if (ep.direction == UsbConstants.USB_DIR_IN) {
                            inEndpoint = ep
                        } else if (ep.direction == UsbConstants.USB_DIR_OUT) {
                            outEndpoint = ep
                        }
                    }
                }
                break
            }
        }

        if (massStorageInterface == null || inEndpoint == null || outEndpoint == null) {
            AppLogger.e(TAG, "Could not find mass storage interface or endpoints")
            _driveStatus.value = DriveStatus.Error("Could not find mass storage endpoints")
            return
        }

        targetDeviceName = device.deviceName
        targetVendorId = device.vendorId
        targetProductId = device.productId

        var connection: android.hardware.usb.UsbDeviceConnection? = null
        var claimed = false
        for (attempt in 1..3) {
            if (!currentCoroutineContext().isActive) return
            val opened = usbManager.openDevice(device)
            if (opened != null) {
                val claimOk = try {
                    opened.claimInterface(massStorageInterface, true)
                } catch (e: Exception) {
                    AppLogger.e(TAG, "Exception claiming interface on attempt $attempt", e)
                    UsbDebugLogger.log("claimInterface FAILED for ${device.vendorId}:${device.productId} - ${e.message}")
                    false
                }
                if (claimOk) {
                    connection = opened
                    claimed = true
                    break
                } else {
                    try {
                        opened.close()
                    } catch (_: Exception) {}
                }
            }
            if (attempt < 3) {
                AppLogger.w(TAG, "openDevice/claimInterface failed on attempt $attempt, retrying...")
                delay(300)
            }
        }

        if (connection == null || !claimed) {
            AppLogger.e(TAG, "Could not open/claim USB device")
            UsbDebugLogger.log("open/claim FAILED for ${device.vendorId}:${device.productId}")
            _driveStatus.value = DriveStatus.Error("Could not open device")
            return
        }
        UsbDebugLogger.log("claimInterface succeeded for ${device.vendorId}:${device.productId}")

        // Keep local references that will be assigned to class properties
        val transportLocal = transportFactory?.invoke(connection) ?: DefaultUsbTransport(
            connection = connection,
            interfaceNumber = massStorageInterface.id,
            outEndpoint = outEndpoint,
            inEndpoint = inEndpoint
        )

        this.usbConnection = connection
        this.massStorageInterface = massStorageInterface
        this.transport = transportLocal
        this.inEndpoint = inEndpoint
        this.outEndpoint = outEndpoint

        try {
            val inquiryCommand = ScsiInquiryCommand(transportLocal, outEndpoint, inEndpoint)

            var baseInfo: DriveInfo? = null
            for (attempt in 1..5) {
                if (!currentCoroutineContext().isActive) {
                    cleanupConnection()
                    return
                }
                baseInfo = inquiryCommand.execute()
                if (baseInfo != null) break
                if (attempt < 5) {
                    AppLogger.w(TAG, "INQUIRY command failed on attempt $attempt, resetting BOT and retrying...")
                    transportLocal.resetRecovery()
                    delay(500)
                }
            }

            if (baseInfo == null) {
                AppLogger.e(TAG, "INQUIRY command failed after all retries")
                _driveStatus.value = DriveStatus.Error("INQUIRY command failed")
                cleanupConnection()
                return
            }

            if (!baseInfo.isOptical) {
                knownNonOpticalDevices.add(device.deviceName)
                cleanupConnection()
                val nextCandidate = usbManager.deviceList.values.firstOrNull {
                    isMassStorageDevice(it) && it.deviceName != device.deviceName && it.deviceName !in knownNonOpticalDevices
                }
                if (nextCandidate != null) {
                    checkAndRequestPermission(nextCandidate, force = true)
                } else {
                    _driveStatus.value = DriveStatus.NotOptical
                }
                return
            }

            val info = baseInfo.copy(
                vendorId = device.vendorId,
                productId = device.productId,
                devicePath = device.deviceName
            )

            // Single TUR during interrogation — just establish initial state.
            // The polling loop handles spin-up -> DiscReady from here.
            val cbwTag = transportLocal.nextTag()
            when (executeSingleTestUnitReady(transportLocal, outEndpoint, inEndpoint, cbwTag)) {
                TurResult.READY -> {
                    val tocResult = readTocWithRetry(transportLocal, outEndpoint, inEndpoint)
                    if (tocResult != null) {
                        _driveStatus.value = DriveStatus.DiscReady(info, tocResult.first, tocResult.second)
                    } else {
                        _driveStatus.value = DriveStatus.Error("Failed to read disc layout", info)
                    }
                }
                TurResult.SPINNING_UP -> {
                    _driveStatus.value = DriveStatus.SpinningUp(info)
                }
                TurResult.TRAY_OPEN -> {
                    _driveStatus.value = DriveStatus.Open(info)
                }
                TurResult.NOT_READY, TurResult.TRANSFER_ERROR -> {
                    _driveStatus.value = DriveStatus.Empty(info)
                }
                TurResult.CONNECTION_DEAD -> {
                    AppLogger.w(TAG, "Interrogation: USB connection dead")
                    _driveStatus.value = DriveStatus.Error("USB connection dead during interrogation", info)
                    cleanupConnection()
                    return
                }
            }

            // Start polling loop which takes ownership of cleaning up the connection
            startPollingLoop(info)

        } catch (e: CancellationException) {
            cleanupConnection()
            throw e
        } catch (e: Exception) {
            AppLogger.e(TAG, "Error interrogating device", e)
            val currentInfo = _driveStatus.value.info
            _driveStatus.value = DriveStatus.Error(e.message ?: "Unknown error", currentInfo)
            cleanupConnection()
        }
    }

    enum class TurResult {
        READY, SPINNING_UP, NOT_READY, TRAY_OPEN, TRANSFER_ERROR, CONNECTION_DEAD
    }

    enum class SenseResult {
        SPINNING_UP, TRAY_OPEN, NOT_READY
    }

    fun pausePolling() {
        pollingPaused = true
        pollingJob?.cancel()
        pollingJob = null
        // On background threads (e.g. UsbReadSession.open on Dispatchers.IO), wait briefly for any
        // in-flight TUR/READ TOC USB BOT exchange to finish its CSW before issuing session commands.
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            kotlinx.coroutines.runBlocking {
                kotlinx.coroutines.withTimeoutOrNull(3000L) {
                    pollTransferMutex.withLock {}
                }
            }
        }
    }

    fun resumePolling() {
        pollingPaused = false
        val currentStatus = _driveStatus.value
        val info = currentStatus.info ?: return
        // Only restart if we have a connected drive
        startPollingLoop(info)
    }

    fun setEjectingState() {
        val currentStatus = _driveStatus.value
        val info = currentStatus.info ?: return
        _driveStatus.value = DriveStatus.Ejecting(info)
    }

    private fun isTargetDeviceStillAttached(): Boolean {
        if (isVirtualDriveActive) return true
        val activeName = targetDeviceName ?: return true
        return usbManager.deviceList.values.any { it.deviceName == activeName }
    }

    private fun startPollingLoop(info: DriveInfo) {
        pollingPaused = false
        pollingJob?.cancel()
        pollingJob = scope.launch {
            try {
                var consecutiveTransferFailures = 0
                while (isActive && !pollingPaused) {
                    val pollInterval = when (_driveStatus.value) {
                        is DriveStatus.SpinningUp    -> 500L
                        is DriveStatus.DetectingDisc -> 250L
                        else                         -> 2000L
                    }
                    delay(pollInterval)
                    if (!isActive || pollingPaused) break

                    val currentTransport = transport
                    val currentOutEndpoint = outEndpoint
                    val currentInEndpoint = inEndpoint

                    if (currentTransport == null ||
                        (currentTransport !is VirtualEndpointlessTransport &&
                            (currentOutEndpoint == null || currentInEndpoint == null))
                    ) {
                        break
                    }

                    val turResult = pollTransferMutex.withLock {
                        if (!isActive || pollingPaused) return@withLock null
                        val cbwTag = currentTransport.nextTag()
                        executeSingleTestUnitReady(currentTransport, currentOutEndpoint, currentInEndpoint, cbwTag)
                    } ?: break

                    if (turResult == TurResult.TRANSFER_ERROR) {
                        consecutiveTransferFailures++
                        if (consecutiveTransferFailures < 2 && isTargetDeviceStillAttached()) {
                            AppLogger.w(TAG, "TUR transient transfer failure ($consecutiveTransferFailures)")
                            continue
                        }
                    } else {
                        consecutiveTransferFailures = 0
                    }

                    val effectiveResult = if (turResult == TurResult.TRANSFER_ERROR) {
                        TurResult.CONNECTION_DEAD
                    } else {
                        turResult
                    }

                    val currentStatus = _driveStatus.value
                    when (effectiveResult) {
                        TurResult.READY -> {
                            if (currentStatus !is DriveStatus.DiscReady) {
                                val tocResult = readTocWithRetry(currentTransport, currentOutEndpoint, currentInEndpoint)
                                if (tocResult != null) {
                                    val newStatus = DriveStatus.DiscReady(info, tocResult.first, tocResult.second)
                                    UsbDebugLogger.log("State transition: ${_driveStatus.value} -> $newStatus")
                                    _driveStatus.value = newStatus
                                } else {
                                    val newStatus = DriveStatus.Error("Failed to read disc layout", info)
                                    UsbDebugLogger.log("State transition: ${_driveStatus.value} -> $newStatus")
                                    _driveStatus.value = newStatus
                                }
                            }
                        }
                        TurResult.SPINNING_UP -> {
                            if (currentStatus !is DriveStatus.SpinningUp) {
                                val newStatus = DriveStatus.SpinningUp(info)
                                UsbDebugLogger.log("State transition: ${_driveStatus.value} -> $newStatus")
                                _driveStatus.value = newStatus
                            }
                        }
                        TurResult.TRAY_OPEN -> {
                            if (currentStatus !is DriveStatus.Open) {
                                val newStatus = DriveStatus.Open(info)
                                UsbDebugLogger.log("State transition: ${_driveStatus.value} -> $newStatus")
                                _driveStatus.value = newStatus
                            }
                        }
                        TurResult.NOT_READY -> {
                            when (currentStatus) {
                                is DriveStatus.SpinningUp, is DriveStatus.DetectingDisc -> {
                                    if (currentStatus !is DriveStatus.DetectingDisc) {
                                        val newStatus = DriveStatus.DetectingDisc(info)
                                        UsbDebugLogger.log("State transition: ${_driveStatus.value} -> $newStatus")
                                        _driveStatus.value = newStatus
                                    }
                                }
                                else -> {
                                    if (currentStatus !is DriveStatus.Empty) {
                                        val newStatus = DriveStatus.Empty(info)
                                        UsbDebugLogger.log("State transition: ${_driveStatus.value} -> $newStatus")
                                        _driveStatus.value = newStatus
                                    }
                                }
                            }
                        }
                        TurResult.CONNECTION_DEAD, TurResult.TRANSFER_ERROR -> {
                            AppLogger.w(TAG, "USB connection dead, attempting silent reconnect")
                            cleanupConnection()
                            val newStatus = DriveStatus.Connecting()
                            UsbDebugLogger.log("State transition: ${_driveStatus.value} -> $newStatus")
                            _driveStatus.value = newStatus
                            reconnectWithoutPermissionRequest()
                            break
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e(TAG, "Error in polling loop", e)
            }
        }
    }

    private fun reconnectWithoutPermissionRequest() {
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(500)
            repeat(5) { attempt ->
                delay(500L * (attempt + 1)) // 500ms, 1s, 1.5s, 2s, 2.5s backoff
                val device = usbManager.deviceList.values.firstOrNull {
                    usbManager.hasPermission(it) &&
                    isMassStorageDevice(it) &&
                    (it.deviceName == targetDeviceName ||
                        (it.vendorId == targetVendorId && it.productId == targetProductId))
                }
                if (device != null) {
                    UsbDebugLogger.log("Reconnect attempt ${attempt + 1}: reconnected successfully")
                    startInterrogation(device, force = true)
                    return@launch
                }
                AppLogger.w(TAG, "Reconnect attempt ${attempt + 1}: no device with permission yet")
                UsbDebugLogger.log("Reconnect attempt ${attempt + 1}: no device with permission yet")
            }

            val stillPresent = usbManager.deviceList.values.any {
                isMassStorageDevice(it) &&
                    (it.deviceName == targetDeviceName ||
                        (it.vendorId == targetVendorId && it.productId == targetProductId))
            }
            if (!stillPresent) {
                AppLogger.i(TAG, "USB drive detached during reconnect")
                targetDeviceName = null
                _driveStatus.value = DriveStatus.NoDrive
            } else {
                AppLogger.e(TAG, "Could not reconnect after 5 attempts")
                UsbDebugLogger.log("Could not reconnect after 5 attempts")
                _driveStatus.value = DriveStatus.Error("USB reconnect failed — device lost in background")
                scanForDevices()
            }
        }
    }

    private fun executeSingleTestUnitReady(transport: UsbTransport, outEndpoint: UsbEndpoint?, inEndpoint: UsbEndpoint?, tag: Int): TurResult {
        UsbDebugLogger.log("--- TUR poll tag=$tag ---")
        // CBW: 31 bytes
        val cbw = ByteArray(31)
        val buffer = ByteBuffer.wrap(cbw).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(0x43425355) // dCBWSignature
        buffer.putInt(tag)        // dCBWTag (can be anything unique)
        buffer.putInt(0)          // dCBWDataTransferLength (TUR has no data phase)
        buffer.put(0x00.toByte()) // bmCBWFlags: 0x00 for OUT / no data
        buffer.put(0)             // bCBWLUN
        buffer.put(6)             // bCBWCBLength

        // SCSI TEST UNIT READY Command Block (6 bytes)
        buffer.put(0x00)          // Opcode: TEST UNIT READY
        buffer.put(0)
        buffer.put(0)
        buffer.put(0)
        buffer.put(0)
        buffer.put(0)

        // Send CBW
        var transferred = transport.transferOut(outEndpoint, cbw, cbw.size, 15000)
        UsbDebugLogger.log("TUR tag=$tag cbwSent=$transferred")
        if (transferred < 0) {
            val haltCleared = transport.clearStallAfterTransferFailure(outEndpoint, isIn = false)
            AppLogger.e(TAG, "TUR: Failed to send CBW — transfer error (haltCleared=$haltCleared)")
            if (!isTargetDeviceStillAttached()) return TurResult.CONNECTION_DEAD
            if (!haltCleared) transport.resetRecovery()
            return TurResult.TRANSFER_ERROR
        }

        // No Data phase for TUR

        // Read CSW (Command Status Wrapper)
        val csw = ByteArray(13)
        transferred = transport.transferIn(inEndpoint, csw, csw.size, 15000)
        if (transferred < 0) {
            val haltCleared = transport.clearStallAfterTransferFailure(inEndpoint, isIn = true)
            if (haltCleared) {
                transferred = transport.transferIn(inEndpoint, csw, csw.size, 15000)
                if (transferred < 0) {
                    transport.clearStallAfterTransferFailure(inEndpoint, isIn = true)
                }
            }
        }
        UsbDebugLogger.log("TUR tag=$tag cswRead=$transferred")
        if (transferred < 0) {
            AppLogger.e(TAG, "TUR: Failed to read CSW — transfer error")
            if (!isTargetDeviceStillAttached()) return TurResult.CONNECTION_DEAD
            transport.resetRecovery()
            return TurResult.TRANSFER_ERROR
        }

        // Validate CSW
        val cswBuffer = ByteBuffer.wrap(csw).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val cswSignature = cswBuffer.getInt(0)
        if (cswSignature != 0x53425355) {
            AppLogger.e(TAG, "TUR: Invalid CSW signature on tag $tag")
            transport.resetRecovery()
            executeRequestSense(transport, outEndpoint, inEndpoint, transport.nextTag())
            return TurResult.NOT_READY
        }
        val status = csw[12]
        UsbDebugLogger.log("TUR tag=$tag cswStatus=$status")
        if (status == 0x02.toByte()) {
            AppLogger.e(TAG, "TUR: CSW phase error (0x02) on tag $tag, executing BOT reset recovery")
            transport.resetRecovery()
            executeRequestSense(transport, outEndpoint, inEndpoint, transport.nextTag())
            return TurResult.NOT_READY
        }
        if (status != 0.toByte()) {
            AppLogger.d(TAG, "TUR: Drive not ready (status=$status) on tag $tag")
            val senseResult = executeRequestSense(transport, outEndpoint, inEndpoint, transport.nextTag())
            return when (senseResult) {
                SenseResult.SPINNING_UP -> TurResult.SPINNING_UP
                SenseResult.TRAY_OPEN -> TurResult.TRAY_OPEN
                else -> TurResult.NOT_READY
            }
        }

        return TurResult.READY
    }

    private suspend fun readTocWithRetry(transport: UsbTransport, outEndpoint: UsbEndpoint?, inEndpoint: UsbEndpoint?): Pair<com.bitperfect.core.models.DiscToc, ByteArray>? {
        val tocCommand = ReadTocCommand(transport, outEndpoint, inEndpoint)
        var tocResult: Pair<com.bitperfect.core.models.DiscToc, ByteArray>? = null
        for (attempt in 1..3) {
            if (pollingPaused) break
            tocResult = pollTransferMutex.withLock {
                if (pollingPaused) null else tocCommand.execute()
            }
            if (tocResult != null) break
            if (attempt < 3 && !pollingPaused) {
                delay(500)
            }
        }
        if (tocResult == null) {
            AppLogger.w(TAG, "TOC is null after DiscReady")
        }
        return tocResult
    }

    private fun executeRequestSense(transport: UsbTransport, outEndpoint: UsbEndpoint?, inEndpoint: UsbEndpoint?, tag: Int): SenseResult {
        val cbw = ByteArray(31)
        val buffer = ByteBuffer.wrap(cbw).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(0x43425355) // dCBWSignature
        buffer.putInt(tag)        // dCBWTag
        buffer.putInt(18)         // dCBWDataTransferLength (18 bytes for Request Sense)
        buffer.put(0x80.toByte()) // bmCBWFlags: 0x80 for IN
        buffer.put(0)             // bCBWLUN
        buffer.put(6)             // bCBWCBLength

        // SCSI REQUEST SENSE Command Block (6 bytes)
        buffer.put(0x03)          // Opcode: REQUEST SENSE
        buffer.put(0)
        buffer.put(0)
        buffer.put(0)
        buffer.put(18)            // Allocation length
        buffer.put(0)

        // Send CBW
        var transferred = transport.transferOut(outEndpoint, cbw, cbw.size, 15000)
        UsbDebugLogger.log("TUR tag=$tag cbwSent=$transferred")
        if (transferred < 0) return SenseResult.NOT_READY

        // Read Data
        val senseData = ByteArray(18)
        transferred = transport.transferIn(inEndpoint, senseData, senseData.size, 15000)
        if (transferred < 0) return SenseResult.NOT_READY

        // Read CSW
        val csw = ByteArray(13)
        transport.transferIn(inEndpoint, csw, csw.size, 15000)

        val senseKey = senseData[2].toInt() and 0x0F
        val asc = senseData[12].toInt() and 0xFF
        val ascq = senseData[13].toInt() and 0xFF

        UsbDebugLogger.log("SENSE tag=$tag key=$senseKey asc=$asc ascq=$ascq")
        if (senseKey == 0x02 && asc == 0x04 && ascq == 0x01) {
            return SenseResult.SPINNING_UP
        } else if (senseKey == 0x02 && asc == 0x3A && ascq == 0x02) {
            return SenseResult.TRAY_OPEN
        }

        return SenseResult.NOT_READY
    }

    companion object {
        private const val TAG = "UsbDriveDetector"
        private const val PERMISSION_COOLDOWN_MS = 5000L
    }
}

data class DriveInfo(
    val vendor: String,
    val model: String,
    val firmware: String? = null,
    val isOptical: Boolean,
    val vendorId: Int? = null,
    val productId: Int? = null,
    val devicePath: String = ""
) {
    fun driveId(): String {
        return listOfNotNull(vendor, model, firmware)
            .joinToString("_")
            .lowercase()
            .replace(" ", "")
    }
}
