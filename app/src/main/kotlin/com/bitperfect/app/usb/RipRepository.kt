package com.bitperfect.app.usb

import com.bitperfect.core.models.DiscMetadata
import com.bitperfect.core.models.DiscToc
import com.bitperfect.core.services.AccurateRipDiscPressing
import com.bitperfect.core.models.LyricsFetchResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class RipParameters(
    val outputFolderUriString: String,
    val toc: DiscToc,
    val metadata: DiscMetadata,
    val expectedChecksums: List<AccurateRipDiscPressing>,
    val artworkBytes: ByteArray?,
    val lyricsMap: Map<Int, LyricsFetchResult>,
    val tracksToRip: List<Int>?
)

class RipRepository private constructor() {

    private val _ripStates = MutableStateFlow<Map<Int, TrackRipState>>(emptyMap())
    val ripStates: StateFlow<Map<Int, TrackRipState>> = _ripStates.asStateFlow()

    private val _isRipping = MutableStateFlow(false)
    val isRipping: StateFlow<Boolean> = _isRipping.asStateFlow()

    private val _ripStatusMessage = MutableStateFlow<String?>(null)
    val ripStatusMessage: StateFlow<String?> = _ripStatusMessage.asStateFlow()

    var pendingRipParameters: RipParameters? = null

    // For queueing new tracks if already ripping
    private val _queueTrackEvent = MutableStateFlow<Int?>(null)
    val queueTrackEvent: StateFlow<Int?> = _queueTrackEvent.asStateFlow()

    // For cancelling rip
    private val _cancelEvent = MutableStateFlow<Boolean?>(null)
    val cancelEvent: StateFlow<Boolean?> = _cancelEvent.asStateFlow()

    fun updateRipStates(states: Map<Int, TrackRipState>) {
        _ripStates.value = states
    }

    fun updateRipStatusMessage(message: String?) {
        _ripStatusMessage.value = message
    }

    fun setIsRipping(isRipping: Boolean) {
        _isRipping.value = isRipping
        if (!isRipping) {
            _ripStatusMessage.value = null
        }
    }

    fun queueTrack(trackNumber: Int) {
        _queueTrackEvent.value = trackNumber
    }

    fun clearQueueTrackEvent() {
        _queueTrackEvent.value = null
    }

    fun cancelRip(deleteFiles: Boolean = false) {
        _cancelEvent.value = deleteFiles
    }

    fun clearCancelEvent() {
        _cancelEvent.value = null
    }

    fun clearResults() {
        if (_isRipping.value) return
        _ripStates.value = emptyMap()
        _ripStatusMessage.value = null
    }

    companion object {
        @Volatile
        private var instance: RipRepository? = null

        fun getInstance(): RipRepository {
            return instance ?: synchronized(this) {
                instance ?: RipRepository().also { instance = it }
            }
        }
    }
}
