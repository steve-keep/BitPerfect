package com.bitperfect.app.ui.calibration

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bitperfect.app.usb.DeviceStateManager
import com.bitperfect.app.usb.DriveInfo
import com.bitperfect.app.usb.DriveStatus
import com.bitperfect.core.models.DiscToc
import com.bitperfect.core.services.AccurateRipService
import com.bitperfect.core.services.DriveOffsetRepository
import com.bitperfect.core.utils.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class OffsetCalibrationViewModel(
    private val accurateRipService: AccurateRipService = AccurateRipService(),
    private val driveOffsetRepository: DriveOffsetRepository,
    private val injectedDriveStatusFlow: StateFlow<DriveStatus>? = null,
    private val ejectDrive: suspend () -> Boolean = {
        withContext(Dispatchers.IO) { DeviceStateManager.ejectDrive() }
    },
    private val readTrackPcm: suspend (
        readStartLba: Int,
        sectorsToRead: Int,
        onProgress: (Float) -> Unit
    ) -> CalibrationReadResult = { readStartLba, sectorsToRead, onProgress ->
        withContext(Dispatchers.IO) {
            com.bitperfect.app.usb.UsbReadSession.open().use { session ->
                readCalibrationPcmWithParanoia(
                    readStartLba = readStartLba,
                    sectorsToRead = sectorsToRead,
                    setDriveSpeed = { speed -> session.setSpeed(speed) },
                    readSectors = { lba, count -> session.readSectors(lba, count) },
                    isCancelled = { !isActive },
                    onProgress = onProgress
                )
            }
        }
    },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val confirmationDelayMs: Long = 2000L
) : ViewModel() {

    private val _uiState = MutableStateFlow(OffsetCalibrationUiState())
    val uiState: StateFlow<OffsetCalibrationUiState> = _uiState.asStateFlow()

    private val driveStatusFlow: StateFlow<DriveStatus>
        get() = injectedDriveStatusFlow ?: DeviceStateManager.driveStatus

    private var lastConnectedDriveInfo: DriveInfo? = null
    private var activeCheckJob: Job? = null
    private var activeScanJob: Job? = null

    init {
        viewModelScope.launch {
            driveStatusFlow.collect { driveStatus ->
                driveStatus.info?.let { lastConnectedDriveInfo = it }
                handleDriveStatus(driveStatus)
            }
        }
    }

    private fun handleDriveStatus(driveStatus: DriveStatus) {
        val state = _uiState.value
        val activeStepIndex = state.activeStepIndex

        // If we have already finished all steps or this step is not WaitingForDisc, do nothing automatically.
        if (activeStepIndex >= 3 || state.steps[activeStepIndex] !is CalibrationStepState.WaitingForDisc) {
            return
        }

        if (driveStatus is DriveStatus.DiscReady) {
            lastConnectedDriveInfo = driveStatus.info
            val toc = driveStatus.toc
            if (toc == null) {
                AppLogger.w("OffsetCalibration", "DiscReady but TOC is null")
                return
            }

            updateStepState(activeStepIndex, CalibrationStepState.CheckingDisc)

            activeCheckJob?.cancel()
            activeCheckJob = viewModelScope.launch {
                var attemptedUrl: String? = null
                try {
                    attemptedUrl = accurateRipService.getAccurateRipUrl(toc)
                    val isKeyDisc = withContext(ioDispatcher) {
                        accurateRipService.checkIsKeyDisc(toc)
                    }
                    if (isKeyDisc) {
                        updateStepState(activeStepIndex, CalibrationStepState.KeyDiscConfirmed(null))
                        delay(confirmationDelayMs)
                        startScan(activeStepIndex)
                    } else {
                        updateStepState(activeStepIndex, CalibrationStepState.NotAKeyDisc(null, attemptedUrl))
                        autoEjectDisc()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    updateStepState(activeStepIndex, CalibrationStepState.Error(e.message ?: "Unknown error", attemptedUrl))
                }
            }
        }
    }

    private suspend fun autoEjectDisc() {
        try {
            val ejected = ejectDrive()
            if (!ejected) {
                AppLogger.w("OffsetCalibration", "Auto-eject command returned false")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w("OffsetCalibration", "Auto-eject failed: ${e.message}")
        }
    }

    private fun updateStepState(index: Int, newState: CalibrationStepState) {
        _uiState.update { current ->
            val newSteps = current.steps.toMutableList()
            if (index in newSteps.indices) {
                newSteps[index] = newState
            }
            current.copy(steps = newSteps)
        }
    }

    private fun appendStepReport(report: CalibrationStepReport) {
        _uiState.update { current ->
            current.copy(sessionReport = current.sessionReport + report)
        }
    }

    fun startScan(stepIndex: Int) {
        val state = _uiState.value
        if (state.steps.getOrNull(stepIndex) !is CalibrationStepState.KeyDiscConfirmed) {
            return
        }

        updateStepState(stepIndex, CalibrationStepState.Scanning(0f, "Preparing..."))

        activeScanJob?.cancel()
        activeScanJob = viewModelScope.launch {
            var completedSuccessfully = false
            try {
                val driveStatus = driveStatusFlow.value as? DriveStatus.DiscReady
                    ?: throw IllegalStateException("Drive not ready")
                lastConnectedDriveInfo = driveStatus.info
                val toc: DiscToc = driveStatus.toc ?: throw IllegalStateException("TOC not available")

                // Prefer Track 2: it has no isFirstTrack exclusion window and its native LBA
                // is well above 0, giving full ±MAX_OFFSET_SAMPLES headroom in both directions.
                // Fall back to Track 1 only if the disc has fewer than 2 tracks.
                val useTrack2 = toc.tracks.size >= 2
                val trackIndex = if (useTrack2) 1 else 0   // 0-based index into toc.tracks
                val arTrackNumber = trackIndex + 1   // AccurateRip track numbers are 1-based
                var expectedChecksums: List<com.bitperfect.core.services.AccurateRipTrackMetadata>? = null
                var allChecksums: List<com.bitperfect.core.services.AccurateRipDiscPressing> = emptyList()

                withContext(ioDispatcher) {
                    allChecksums = accurateRipService.getExpectedChecksums(toc)
                    expectedChecksums = allChecksums.mapNotNull { it.tracks[arTrackNumber] }.distinct()
                }

                // If Track 2 has no AR entry for this pressing, fall back to Track 1.
                // This can happen on discs where only the first track was submitted.
                val (resolvedTrackIndex, resolvedArTrackNumber) = if (expectedChecksums.isNullOrEmpty() && useTrack2) {
                    expectedChecksums = allChecksums.mapNotNull { it.tracks[1] }.distinct()
                    Pair(0, 1)
                } else {
                    Pair(trackIndex, arTrackNumber)
                }

                if (expectedChecksums.isNullOrEmpty()) {
                    throw IllegalStateException("No AccurateRip checksums found for track $resolvedArTrackNumber")
                }

                // Strip placeholder entries (checksum=0, confidence=0) that AccurateRip inserts for
                // unverified submissions. Matching against these produces false positives because the
                // inter-track gap before the scan window is silence, which also checksums to 0x00000000.
                val validV1Checksums = expectedChecksums!!.filter { it.crcV1 != 0L && it.confidence > 0 }
                val validV2OnlyChecksums = if (validV1Checksums.isEmpty()) {
                    expectedChecksums!!.filter { (it.crcV2 ?: 0L) != 0L && it.confidence > 0 }
                } else {
                    emptyList()
                }
                val useV2Fallback = validV1Checksums.isEmpty() && validV2OnlyChecksums.isNotEmpty()
                val validChecksums = if (useV2Fallback) validV2OnlyChecksums else validV1Checksums

                if (validChecksums.isEmpty()) {
                    throw IllegalStateException(
                        "No valid AccurateRip checksums for track $resolvedArTrackNumber " +
                        "(all ${expectedChecksums!!.size} entries are zero-confidence placeholders)"
                    )
                }

                val resolvedTrack = toc.tracks[resolvedTrackIndex]
                val resolvedNextLba = if (resolvedTrackIndex + 1 < toc.tracks.size)
                    toc.tracks[resolvedTrackIndex + 1].lba else toc.effectiveAudioLeadOutLba
                val totalSectors = resolvedNextLba - resolvedTrack.lba
                val nativeTrackStart = resolvedTrack.lba   // normalised LBA (pregap-adjusted, 150-based)

                val MAX_OFFSET_SAMPLES  = 3000
                val MAX_OFFSET_SECTORS  = (MAX_OFFSET_SAMPLES + 587) / 588   // = 6, ceiling division
                val sectorsToRead       = MAX_OFFSET_SECTORS + totalSectors + MAX_OFFSET_SECTORS

                // Compute headroom in normalised space — this is purely about how many pre-track
                // sectors exist on the disc, independent of how the drive numbers its LBAs.
                val normalisedReadStart = maxOf(0, nativeTrackStart - MAX_OFFSET_SECTORS)
                val actualPreSectors    = nativeTrackStart - normalisedReadStart   // 0..MAX_OFFSET_SECTORS

                // Convert to the physical LBA the drive expects, the same way RipManager does.
                // pregapOffset is subtracted to undo the normalisation stored in DiscToc.
                // On a 150-based drive pregapOffset=0 (no-op). On a 0-based drive pregapOffset=150.
                val readStartLba = normalisedReadStart - toc.pregapOffset

                val readResult = readTrackPcm(readStartLba, sectorsToRead) { fraction ->
                    updateStepState(
                        stepIndex,
                        CalibrationStepState.Scanning(fraction, "Reading audio data...")
                    )
                }

                val scanResult = withContext(defaultDispatcher) {
                    if (useV2Fallback) {
                        val expectedV2 = validChecksums.mapNotNull { it.crcV2 }.toSet()
                        scanAccurateRipV2Offsets(
                            fullPcm = readResult.pcm,
                            totalSectors = totalSectors,
                            actualPreSectors = actualPreSectors,
                            expectedV2Checksums = expectedV2,
                            isFirstTrack = (resolvedTrackIndex == 0),
                            isLastTrack = (resolvedTrackIndex == toc.tracks.size - 1),
                            maxOffsetSamples = MAX_OFFSET_SAMPLES,
                            isActive = { isActive },
                            onProgress = { offset, fraction ->
                                updateStepState(
                                    stepIndex,
                                    CalibrationStepState.Scanning(fraction, "Verifying offset $offset...")
                                )
                            }
                        )
                    } else {
                        val expectedV1 = validChecksums.map { it.crcV1 }.toSet()
                        scanAccurateRipV1Offsets(
                            fullPcm = readResult.pcm,
                            totalSectors = totalSectors,
                            actualPreSectors = actualPreSectors,
                            expectedV1Checksums = expectedV1,
                            isFirstTrack = (resolvedTrackIndex == 0),
                            isLastTrack = (resolvedTrackIndex == toc.tracks.size - 1),
                            maxOffsetSamples = MAX_OFFSET_SAMPLES,
                            isActive = { isActive },
                            onProgress = { offset, fraction ->
                                updateStepState(
                                    stepIndex,
                                    CalibrationStepState.Scanning(fraction, "Verifying offset $offset...")
                                )
                            }
                        )
                    }
                }

                val discIdUrl = try { accurateRipService.getAccurateRipUrl(toc) } catch (e: Exception) { "Unknown" }

                val stepDebugInfo = CalibrationDebugInfo(
                    discId               = discIdUrl,
                    trackUsed            = resolvedTrackIndex + 1,
                    arTrackNumber        = resolvedArTrackNumber,
                    nativeTrackStart     = nativeTrackStart,
                    normalisedReadStart  = normalisedReadStart,
                    physicalReadStartLba = readStartLba,
                    actualPreSectors     = actualPreSectors,
                    sectorsToRead        = sectorsToRead,
                    totalSectors         = totalSectors,
                    expectedChecksums    = buildList {
                        addAll(validChecksums.map {
                            val crc = if (useV2Fallback) (it.crcV2 ?: 0L) else it.crcV1
                            val v2Tag = if (useV2Fallback) " [V2]" else ""
                            "0x${crc.toString(16).uppercase().padStart(8, '0')}$v2Tag (conf ${it.confidence})"
                        })
                        val filteredCount = expectedChecksums!!.size - validChecksums.size
                        if (filteredCount > 0) add("[$filteredCount zero-confidence placeholder(s) filtered]")
                    },
                    sampledComputedChecksums = scanResult.sampledChecksums,
                    overlapVerifications = readResult.overlapVerifications,
                    overlapFailures      = readResult.overlapFailures,
                    speedReducedTo2x     = readResult.speedReducedTo2x
                )

                appendStepReport(CalibrationStepReport(
                    stepNumber      = stepIndex + 1,
                    discId          = discIdUrl,
                    matchingOffsets = scanResult.matchingOffsets,
                    debugInfo       = stepDebugInfo
                ))

                // Record this step's candidate set and transition to Success regardless of
                // whether matchingOffsets is empty — the intersection decides the final result.
                _uiState.update { current ->
                    current.copy(candidateSets = current.candidateSets + listOf(scanResult.matchingOffsets))
                }
                updateStepState(stepIndex, CalibrationStepState.Success)
                completedSuccessfully = true

            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e("OffsetCalibration", "Calibration error", e)

                val discIdUrl = try {
                    accurateRipService.getAccurateRipUrl(
                        (driveStatusFlow.value as? DriveStatus.DiscReady)?.toc
                            ?: throw IllegalStateException("TOC unavailable")
                    )
                } catch (ex: Exception) { "Unknown" }
                appendStepReport(CalibrationStepReport(
                    stepNumber      = stepIndex + 1,
                    discId          = discIdUrl,
                    matchingOffsets = emptySet(),
                    debugInfo       = null
                ))
                updateStepState(stepIndex, CalibrationStepState.Error(e.message ?: "Unknown error", null))
            }

            checkCalibrationComplete()
            if (completedSuccessfully) {
                autoEjectDisc()
            }
        }
    }

    fun saveOffset(offset: Int) {
        val driveInfo = driveStatusFlow.value.info ?: lastConnectedDriveInfo
        if (driveInfo == null) {
            _uiState.update { it.copy(saveState = SaveState.Error("Drive disconnected")) }
            return
        }

        val vendorId = driveInfo.vendor
        val productId = driveInfo.model

        _uiState.update { it.copy(saveState = SaveState.Saving) }
        viewModelScope.launch {
            try {
                driveOffsetRepository.saveCalibratedOffset(vendorId, productId, offset)
                _uiState.update { it.copy(saveState = SaveState.Finished) }
            } catch (e: Exception) {
                _uiState.update { it.copy(saveState = SaveState.Error(e.message ?: "Failed to save offset")) }
            }
        }
    }

    fun resetSaveState() {
        _uiState.update { it.copy(saveState = SaveState.Idle) }
    }

    fun setActiveStepIndex(index: Int) {
        _uiState.update { it.copy(activeStepIndex = index) }
    }

    fun resetStep(index: Int) {
        if (index == _uiState.value.activeStepIndex) {
            activeCheckJob?.cancel()
            activeScanJob?.cancel()
        }
        _uiState.update { current ->
            val newSets = current.candidateSets.toMutableList()
            if (index < newSets.size) newSets.removeAt(index)
            current.copy(candidateSets = newSets)
        }
        updateStepState(index, CalibrationStepState.WaitingForDisc)
    }

    private fun checkCalibrationComplete() {
        val state = _uiState.value

        // Wait until all 3 steps are in a terminal state (Success or Error).
        // A step in Error contributes an empty set which will make the intersection empty.
        val allTerminal = state.steps.all {
            it is CalibrationStepState.Success || it is CalibrationStepState.Error
        }
        if (!allTerminal) return

        // Only compute result once all 3 candidate sets are recorded.
        // candidateSets may have fewer than 3 entries if some steps errored before
        // appending their set — treat missing sets as empty.
        val sets = List(3) { i -> state.candidateSets.getOrElse(i) { emptySet() } }

        val intersection = sets[0]
            .intersect(sets[1])
            .intersect(sets[2])

        val finalOffset: Int
        val passed: Boolean

        when {
            intersection.size == 1 -> {
                finalOffset = intersection.first()
                passed = true
            }
            intersection.size > 1 -> {
                // Multiple offsets agreed across all 3 discs — extremely unlikely.
                // Pick the one closest to 0 as a tiebreak; flag as low confidence.
                finalOffset = intersection.minByOrNull { kotlin.math.abs(it) } ?: 0
                passed = false
            }
            else -> {
                // Empty intersection — discs don't agree on any single offset.
                finalOffset = 0
                passed = false
            }
        }

        _uiState.update {
            it.copy(calibrationResult = CalibrationResult(offset = finalOffset, passed = passed))
        }
    }
}
