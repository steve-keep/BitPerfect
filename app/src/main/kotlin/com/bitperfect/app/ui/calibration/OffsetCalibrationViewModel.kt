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

                // Build candidate track indices in priority order:
                // 1. Track 2 (index 1): no isFirstTrack exclusion, full ±3000 headroom
                // 2. Other middle tracks (index 2..N-2)
                // 3. Track 1 (index 0) and finally last track (index N-1)
                val candidateTrackIndices = buildList {
                    if (toc.tracks.size >= 2) add(1)
                    for (idx in 2 until toc.tracks.size - 1) add(idx)
                    if (toc.tracks.isNotEmpty() && 0 !in this) add(0)
                    if (toc.tracks.size >= 2 && (toc.tracks.size - 1) !in this) add(toc.tracks.size - 1)
                }

                val allChecksums = withContext(ioDispatcher) {
                    accurateRipService.getExpectedChecksums(toc)
                }

                data class EligibleTrack(
                    val trackIndex: Int,
                    val arTrackNumber: Int,
                    val rawChecksums: List<com.bitperfect.core.services.AccurateRipTrackMetadata>,
                    val validV1: List<com.bitperfect.core.services.AccurateRipTrackMetadata>,
                    val validV2: List<com.bitperfect.core.services.AccurateRipTrackMetadata>
                )

                val eligibleTracks = candidateTrackIndices.mapNotNull { idx ->
                    val arNum = idx + 1 // AccurateRip track numbers are 1-based positional indices
                    val raw = allChecksums.mapNotNull { it.tracks[arNum] }.distinct()
                    if (raw.isEmpty()) return@mapNotNull null
                    // Strip placeholder entries (checksum=0 or confidence=0).
                    // Modern V2-only pressings legitimately set crcV1=0 and carry a non-zero crcV2;
                    // filter V1 and V2 independently so V2-only pressings are never dropped when
                    // V1 entries are also present in the same .bin file.
                    val validV1 = raw.filter { it.crcV1 != 0L && it.confidence > 0 }
                    val validV2 = raw.filter { (it.crcV2 ?: 0L) != 0L && it.confidence > 0 }
                    if (validV1.isEmpty() && validV2.isEmpty()) return@mapNotNull null
                    EligibleTrack(
                        trackIndex = idx,
                        arTrackNumber = arNum,
                        rawChecksums = raw,
                        validV1 = validV1,
                        validV2 = validV2
                    )
                }

                if (eligibleTracks.isEmpty()) {
                    val primaryArTrack = (candidateTrackIndices.firstOrNull() ?: 0) + 1
                    val rawPrimary = allChecksums.mapNotNull { it.tracks[primaryArTrack] }.distinct()
                    if (rawPrimary.isEmpty()) {
                        throw IllegalStateException("No AccurateRip checksums found for track $primaryArTrack")
                    } else {
                        throw IllegalStateException(
                            "No valid AccurateRip checksums for track $primaryArTrack " +
                            "(all ${rawPrimary.size} entries are zero-confidence placeholders)"
                        )
                    }
                }

                val MAX_OFFSET_SAMPLES = 3000
                val MAX_OFFSET_SECTORS = (MAX_OFFSET_SAMPLES + 587) / 588 // = 6, ceiling division
                val discIdUrl = try { accurateRipService.getAccurateRipUrl(toc) } catch (e: Exception) { "Unknown" }
                val priorityOffsets = _uiState.value.candidateSets.flatten().distinct()

                data class TrackScanOutcome(
                    val matchingOffsets: Set<Int>,
                    val debugInfo: CalibrationDebugInfo
                )

                suspend fun scanEligibleTrack(candidate: EligibleTrack): TrackScanOutcome {
                    val resolvedTrackIndex = candidate.trackIndex
                    val resolvedArTrackNumber = candidate.arTrackNumber
                    val resolvedTrack = toc.tracks[resolvedTrackIndex]
                    val resolvedNextLba = if (resolvedTrackIndex + 1 < toc.tracks.size)
                        toc.tracks[resolvedTrackIndex + 1].lba else toc.effectiveAudioLeadOutLba
                    val totalSectors = resolvedNextLba - resolvedTrack.lba
                    val nativeTrackStart = resolvedTrack.lba // normalised LBA (pregap-adjusted, 150-based)
                    val sectorsToRead = MAX_OFFSET_SECTORS + totalSectors + MAX_OFFSET_SECTORS

                    val normalisedReadStart = maxOf(0, nativeTrackStart - MAX_OFFSET_SECTORS)
                    val actualPreSectors = nativeTrackStart - normalisedReadStart // 0..MAX_OFFSET_SECTORS
                    val readStartLba = normalisedReadStart - toc.pregapOffset

                    // Never ask the optical drive to read sectors at or beyond the audio lead-out;
                    // pad any trailing headroom beyond lead-out with digital silence.
                    val trailingSilenceSectors = maxOf(0, (normalisedReadStart + sectorsToRead) - toc.effectiveAudioLeadOutLba)
                    val sectorsToReadFromDrive = (sectorsToRead - trailingSilenceSectors).coerceAtLeast(0)

                    val rawReadResult = readTrackPcm(readStartLba, sectorsToReadFromDrive) { fraction ->
                        updateStepState(
                            stepIndex,
                            CalibrationStepState.Scanning(fraction.coerceIn(0f, 1f), "Reading audio data...")
                        )
                    }

                    val expectedTotalBytes = sectorsToRead * CALIBRATION_SECTOR_BYTES
                    val fullPcm = if (rawReadResult.pcm.size < expectedTotalBytes) {
                        rawReadResult.pcm.copyOf(expectedTotalBytes)
                    } else {
                        rawReadResult.pcm
                    }

                    val isFirstTrack = (resolvedTrackIndex == 0)
                    val isLastTrack = (resolvedTrackIndex == toc.tracks.size - 1)

                    val v1Result: CalibrationOffsetScanResult? = if (candidate.validV1.isNotEmpty()) {
                        val expectedV1 = candidate.validV1.map { it.crcV1 }.toSet()
                        withContext(defaultDispatcher) {
                            scanAccurateRipV1Offsets(
                                fullPcm = fullPcm,
                                totalSectors = totalSectors,
                                actualPreSectors = actualPreSectors,
                                expectedV1Checksums = expectedV1,
                                isFirstTrack = isFirstTrack,
                                isLastTrack = isLastTrack,
                                maxOffsetSamples = MAX_OFFSET_SAMPLES,
                                isActive = { isActive },
                                onProgress = { offset, fraction ->
                                    updateStepState(
                                        stepIndex,
                                        CalibrationStepState.Scanning(fraction.coerceIn(0f, 1f), "Verifying offset $offset...")
                                    )
                                }
                            )
                        }
                    } else {
                        null
                    }

                    // If V1 matched nothing (or only V2 checksums exist), run the fast concurrent V2 scan
                    // against all valid V2 entries — including V2-only pressings where crcV1 == 0.
                    val v2Result: CalibrationOffsetScanResult? = if (
                        (v1Result == null || v1Result.matchingOffsets.isEmpty()) &&
                        candidate.validV2.isNotEmpty()
                    ) {
                        val expectedV2 = candidate.validV2.mapNotNull { it.crcV2 }.toSet()
                        scanAccurateRipV2OffsetsConcurrent(
                            fullPcm = fullPcm,
                            totalSectors = totalSectors,
                            actualPreSectors = actualPreSectors,
                            expectedV2Checksums = expectedV2,
                            isFirstTrack = isFirstTrack,
                            isLastTrack = isLastTrack,
                            maxOffsetSamples = MAX_OFFSET_SAMPLES,
                            priorityOffsets = priorityOffsets,
                            dispatcher = defaultDispatcher,
                            isActive = { isActive },
                            onProgress = { offset, fraction ->
                                updateStepState(
                                    stepIndex,
                                    CalibrationStepState.Scanning(fraction.coerceIn(0f, 1f), "Verifying V2 offset $offset...")
                                )
                            }
                        )
                    } else {
                        null
                    }

                    val matchingOffsets = (v1Result?.matchingOffsets.orEmpty() + v2Result?.matchingOffsets.orEmpty()).toSet()
                    val validEntries = candidate.rawChecksums.filter {
                        it.confidence > 0 && (it.crcV1 != 0L || (it.crcV2 ?: 0L) != 0L)
                    }
                    val filteredCount = candidate.rawChecksums.size - validEntries.size

                    val stepDebugInfo = CalibrationDebugInfo(
                        discId = discIdUrl,
                        trackUsed = resolvedTrackIndex + 1,
                        arTrackNumber = resolvedArTrackNumber,
                        nativeTrackStart = nativeTrackStart,
                        normalisedReadStart = normalisedReadStart,
                        physicalReadStartLba = readStartLba,
                        actualPreSectors = actualPreSectors,
                        sectorsToRead = sectorsToRead,
                        totalSectors = totalSectors,
                        expectedChecksums = buildList {
                            addAll(validEntries.map { meta ->
                                val v1Hex = meta.crcV1.toString(16).uppercase().padStart(8, '0')
                                val v2 = meta.crcV2 ?: 0L
                                val v2Hex = v2.toString(16).uppercase().padStart(8, '0')
                                when {
                                    meta.crcV1 != 0L && v2 != 0L && meta.crcV1 != v2 -> "0x$v1Hex [V2:0x$v2Hex] (conf ${meta.confidence})"
                                    v2 != 0L && meta.crcV1 == 0L -> "0x$v2Hex [V2] (conf ${meta.confidence})"
                                    else -> "0x$v1Hex (conf ${meta.confidence})"
                                }
                            })
                            if (filteredCount > 0) add("[$filteredCount zero-confidence placeholder(s) filtered]")
                        },
                        sampledComputedChecksums = buildList {
                            v1Result?.let { addAll(it.sampledChecksums) }
                            v2Result?.let { addAll(it.sampledChecksums) }
                        },
                        overlapVerifications = rawReadResult.overlapVerifications,
                        overlapFailures = rawReadResult.overlapFailures,
                        speedReducedTo2x = rawReadResult.speedReducedTo2x
                    )

                    return TrackScanOutcome(
                        matchingOffsets = matchingOffsets,
                        debugInfo = stepDebugInfo
                    )
                }

                var outcome = scanEligibleTrack(eligibleTracks[0])

                // If primary track yielded no matching offsets across both V1 and V2, try one alternate
                // eligible track on the disc (e.g. partial submission or scratched primary track).
                if (outcome.matchingOffsets.isEmpty() && eligibleTracks.size >= 2 && isActive) {
                    val fallbackOutcome = try {
                        scanEligibleTrack(eligibleTracks[1])
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        AppLogger.w("OffsetCalibration", "Fallback track ${eligibleTracks[1].arTrackNumber} failed: ${e.message}")
                        null
                    }
                    if (fallbackOutcome != null && fallbackOutcome.matchingOffsets.isNotEmpty()) {
                        outcome = fallbackOutcome
                    }
                }

                appendStepReport(CalibrationStepReport(
                    stepNumber = stepIndex + 1,
                    discId = discIdUrl,
                    matchingOffsets = outcome.matchingOffsets,
                    debugInfo = outcome.debugInfo
                ))

                // Record this step's candidate set and transition to Success regardless of
                // whether matchingOffsets is empty — the intersection decides the final result.
                _uiState.update { current ->
                    current.copy(candidateSets = current.candidateSets + listOf(outcome.matchingOffsets))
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
