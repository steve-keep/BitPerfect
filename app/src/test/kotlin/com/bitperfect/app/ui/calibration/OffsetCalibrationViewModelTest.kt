package com.bitperfect.app.ui.calibration

import com.bitperfect.app.usb.DriveInfo
import com.bitperfect.app.usb.DriveStatus
import com.bitperfect.core.models.DiscToc
import com.bitperfect.core.models.TocEntry
import com.bitperfect.core.services.AccurateRipDiscPressing
import com.bitperfect.core.services.AccurateRipService
import com.bitperfect.core.services.AccurateRipTrackMetadata
import com.bitperfect.core.services.AccurateRipVerifier
import com.bitperfect.core.services.DriveOffsetRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OffsetCalibrationViewModelTest {

    private val testDispatcher = UnconfinedTestDispatcher()
    private val testDriveInfo = DriveInfo(
        vendor = "PIONEER",
        model = "BD-RW BDR-XD08",
        firmware = "1.00",
        isOptical = true
    )

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun buildDeterministicPcm(totalSectors: Int, startLba: Int): ByteArray {
        val pcm = ByteArray(totalSectors * CALIBRATION_SECTOR_BYTES)
        for (s in 0 until totalSectors) {
            val lba = startLba + s
            val sectorOffset = s * CALIBRATION_SECTOR_BYTES
            for (sample in 0 until CALIBRATION_SAMPLES_PER_SECTOR) {
                val g = lba * CALIBRATION_SAMPLES_PER_SECTOR + sample
                val left = ((g * 197 + 13) and 0xFFFF).toShort()
                val right = ((g * 337 + 29) and 0xFFFF).toShort()
                val idx = sectorOffset + sample * 4
                pcm[idx] = (left.toInt() and 0xFF).toByte()
                pcm[idx + 1] = ((left.toInt() ushr 8) and 0xFF).toByte()
                pcm[idx + 2] = (right.toInt() and 0xFF).toByte()
                pcm[idx + 3] = ((right.toInt() ushr 8) and 0xFF).toByte()
            }
        }
        return pcm
    }

    private fun computeTrack2V1ChecksumForOffset(
        fullPcm: ByteArray,
        totalSectors: Int,
        actualPreSectors: Int,
        offsetSamples: Int
    ): Long {
        val startByte = actualPreSectors * CALIBRATION_SECTOR_BYTES + offsetSamples * 4
        val slice = fullPcm.copyOfRange(startByte, startByte + totalSectors * CALIBRATION_SECTOR_BYTES)
        val verifier = AccurateRipVerifier()
        return verifier.finaliseChecksum(
            verifier.computeChecksumChunk(
                pcmData = slice,
                samplePosition = 1L,
                totalSamples = totalSectors.toLong() * CALIBRATION_SAMPLES_PER_SECTOR,
                isFirstTrack = false,
                isLastTrack = false
            ).partialChecksum
        )
    }

    @Test
    fun `auto ejects CD when step scan completes cleanly`() = runTest(testDispatcher) {
        val toc = DiscToc(
            tracks = listOf(TocEntry(1, 150), TocEntry(2, 1000), TocEntry(3, 1020)),
            leadOutLba = 1200
        )
        val sectorsToRead = 6 + 20 + 6
        val fullPcm = buildDeterministicPcm(sectorsToRead, startLba = 994)
        val crc = computeTrack2V1ChecksumForOffset(fullPcm, totalSectors = 20, actualPreSectors = 6, offsetSamples = 667)

        val arService = mockk<AccurateRipService>()
        every { arService.getAccurateRipUrl(toc) } returns "http://www.accuraterip.com/test1.bin"
        coEvery { arService.checkIsKeyDisc(toc) } returns true
        coEvery { arService.getExpectedChecksums(toc) } returns listOf(
            AccurateRipDiscPressing(
                discId1 = 1L,
                discId2 = 2L,
                tracks = mapOf(2 to AccurateRipTrackMetadata(crcV1 = crc, crcV2 = null, confidence = 50))
            )
        )

        val offsetRepo = mockk<DriveOffsetRepository>()
        val driveStatusFlow = MutableStateFlow<DriveStatus>(DriveStatus.Empty(testDriveInfo))
        var ejectCount = 0

        val viewModel = OffsetCalibrationViewModel(
            accurateRipService = arService,
            driveOffsetRepository = offsetRepo,
            injectedDriveStatusFlow = driveStatusFlow,
            ejectDrive = {
                ejectCount++
                driveStatusFlow.value = DriveStatus.Open(testDriveInfo)
                true
            },
            readTrackPcm = { _, _, _ ->
                CalibrationReadResult(
                    pcm = fullPcm,
                    overlapVerifications = 2,
                    overlapFailures = 0,
                    speedReducedTo2x = false
                )
            },
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher,
            confirmationDelayMs = 0L
        )

        driveStatusFlow.value = DriveStatus.DiscReady(testDriveInfo, toc)

        assertEquals(CalibrationStepState.Success, viewModel.uiState.value.steps[0])
        assertEquals(1, ejectCount)
        assertEquals(listOf(setOf(667)), viewModel.uiState.value.candidateSets)
    }

    @Test
    fun `auto ejects CD when disc is not a key disc`() = runTest(testDispatcher) {
        val toc = DiscToc(
            tracks = listOf(TocEntry(1, 150), TocEntry(2, 1000)),
            leadOutLba = 1200
        )
        val arService = mockk<AccurateRipService>()
        every { arService.getAccurateRipUrl(toc) } returns "http://www.accuraterip.com/missing.bin"
        coEvery { arService.checkIsKeyDisc(toc) } returns false

        val offsetRepo = mockk<DriveOffsetRepository>()
        val driveStatusFlow = MutableStateFlow<DriveStatus>(DriveStatus.Empty(testDriveInfo))
        var ejectCount = 0

        val viewModel = OffsetCalibrationViewModel(
            accurateRipService = arService,
            driveOffsetRepository = offsetRepo,
            injectedDriveStatusFlow = driveStatusFlow,
            ejectDrive = {
                ejectCount++
                driveStatusFlow.value = DriveStatus.Open(testDriveInfo)
                true
            },
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher,
            confirmationDelayMs = 0L
        )

        driveStatusFlow.value = DriveStatus.DiscReady(testDriveInfo, toc)

        val step0 = viewModel.uiState.value.steps[0]
        assertTrue(step0 is CalibrationStepState.NotAKeyDisc)
        assertEquals(1, ejectCount)
    }

    @Test
    fun `eject failure does not override scan Success state`() = runTest(testDispatcher) {
        val toc = DiscToc(
            tracks = listOf(TocEntry(1, 150), TocEntry(2, 1000), TocEntry(3, 1020)),
            leadOutLba = 1200
        )
        val sectorsToRead = 6 + 20 + 6
        val fullPcm = buildDeterministicPcm(sectorsToRead, startLba = 994)
        val crc = computeTrack2V1ChecksumForOffset(fullPcm, totalSectors = 20, actualPreSectors = 6, offsetSamples = 48)

        val arService = mockk<AccurateRipService>()
        every { arService.getAccurateRipUrl(toc) } returns "http://www.accuraterip.com/test1.bin"
        coEvery { arService.checkIsKeyDisc(toc) } returns true
        coEvery { arService.getExpectedChecksums(toc) } returns listOf(
            AccurateRipDiscPressing(
                discId1 = 1L,
                discId2 = 2L,
                tracks = mapOf(2 to AccurateRipTrackMetadata(crcV1 = crc, crcV2 = null, confidence = 10))
            )
        )

        val offsetRepo = mockk<DriveOffsetRepository>()
        val driveStatusFlow = MutableStateFlow<DriveStatus>(DriveStatus.Empty(testDriveInfo))

        val viewModel = OffsetCalibrationViewModel(
            accurateRipService = arService,
            driveOffsetRepository = offsetRepo,
            injectedDriveStatusFlow = driveStatusFlow,
            ejectDrive = { throw IllegalStateException("Manual tray") },
            readTrackPcm = { _, _, _ ->
                CalibrationReadResult(fullPcm, 1, 0, false)
            },
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher,
            confirmationDelayMs = 0L
        )

        driveStatusFlow.value = DriveStatus.DiscReady(testDriveInfo, toc)

        assertEquals(CalibrationStepState.Success, viewModel.uiState.value.steps[0])
    }

    @Test
    fun `full 3-disc calibration auto-ejects each disc and saveOffset succeeds while tray is open`() = runTest(testDispatcher) {
        val tocs = listOf(
            DiscToc(listOf(TocEntry(1, 150), TocEntry(2, 1000), TocEntry(3, 1020)), 1200),
            DiscToc(listOf(TocEntry(1, 150), TocEntry(2, 2000), TocEntry(3, 2020)), 2200),
            DiscToc(listOf(TocEntry(1, 150), TocEntry(2, 3000), TocEntry(3, 3020)), 3200)
        )
        val pcms = listOf(
            buildDeterministicPcm(32, startLba = 994),
            buildDeterministicPcm(32, startLba = 1994),
            buildDeterministicPcm(32, startLba = 2994)
        )
        val expectedCrcs = pcms.map { pcm ->
            computeTrack2V1ChecksumForOffset(pcm, totalSectors = 20, actualPreSectors = 6, offsetSamples = 667)
        }

        val arService = mockk<AccurateRipService>()
        tocs.forEachIndexed { i, toc ->
            every { arService.getAccurateRipUrl(toc) } returns "http://www.accuraterip.com/disc$i.bin"
            coEvery { arService.checkIsKeyDisc(toc) } returns true
            coEvery { arService.getExpectedChecksums(toc) } returns listOf(
                AccurateRipDiscPressing(
                    discId1 = i.toLong(),
                    discId2 = i.toLong(),
                    tracks = mapOf(2 to AccurateRipTrackMetadata(crcV1 = expectedCrcs[i], crcV2 = null, confidence = 40))
                )
            )
        }

        val offsetRepo = mockk<DriveOffsetRepository>()
        every { offsetRepo.saveCalibratedOffset("PIONEER", "BD-RW BDR-XD08", 667) } just runs

        val driveStatusFlow = MutableStateFlow<DriveStatus>(DriveStatus.Empty(testDriveInfo))
        var ejectCount = 0
        var scanIndex = 0

        val viewModel = OffsetCalibrationViewModel(
            accurateRipService = arService,
            driveOffsetRepository = offsetRepo,
            injectedDriveStatusFlow = driveStatusFlow,
            ejectDrive = {
                ejectCount++
                driveStatusFlow.value = DriveStatus.Open(testDriveInfo)
                true
            },
            readTrackPcm = { _, _, _ ->
                val pcm = pcms[scanIndex++]
                CalibrationReadResult(pcm, 2, 0, false)
            },
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher,
            confirmationDelayMs = 0L
        )

        // Step 1
        driveStatusFlow.value = DriveStatus.DiscReady(testDriveInfo, tocs[0])
        assertEquals(CalibrationStepState.Success, viewModel.uiState.value.steps[0])
        assertTrue(driveStatusFlow.value is DriveStatus.Open)

        // Step 2
        viewModel.setActiveStepIndex(1)
        driveStatusFlow.value = DriveStatus.DiscReady(testDriveInfo, tocs[1])
        assertEquals(CalibrationStepState.Success, viewModel.uiState.value.steps[1])
        assertTrue(driveStatusFlow.value is DriveStatus.Open)

        // Step 3
        viewModel.setActiveStepIndex(2)
        driveStatusFlow.value = DriveStatus.DiscReady(testDriveInfo, tocs[2])
        assertEquals(CalibrationStepState.Success, viewModel.uiState.value.steps[2])
        assertEquals(3, ejectCount)
        assertTrue(driveStatusFlow.value is DriveStatus.Open)

        val result = viewModel.uiState.value.calibrationResult
        assertEquals(CalibrationResult(offset = 667, passed = true), result)

        // Tray is Open from auto-eject — saving must still succeed!
        viewModel.saveOffset(result!!.offset)
        assertEquals(SaveState.Finished, viewModel.uiState.value.saveState)
        verify(exactly = 1) { offsetRepo.saveCalibratedOffset("PIONEER", "BD-RW BDR-XD08", 667) }
    }

    private fun computeTrackV2ChecksumForOffset(
        fullPcm: ByteArray,
        totalSectors: Int,
        actualPreSectors: Int,
        offsetSamples: Int,
        isFirstTrack: Boolean = false,
        isLastTrack: Boolean = false
    ): Long {
        val startByte = actualPreSectors * CALIBRATION_SECTOR_BYTES + offsetSamples * 4
        val slice = fullPcm.copyOfRange(startByte, startByte + totalSectors * CALIBRATION_SECTOR_BYTES)
        val acc = com.bitperfect.app.usb.ChecksumAccumulator(
            totalSamples = totalSectors.toLong() * CALIBRATION_SAMPLES_PER_SECTOR,
            isFirstTrack = isFirstTrack,
            isLastTrack = isLastTrack
        )
        acc.accumulate(slice)
        return acc.finalise().second
    }

    @Test
    fun `finds +6 offset on V2-only pressing even when unrelated V1 pressings exist`() = runTest(testDispatcher) {
        val toc = DiscToc(
            tracks = listOf(TocEntry(1, 150), TocEntry(2, 1000), TocEntry(3, 1020)),
            leadOutLba = 1200
        )
        val sectorsToRead = 6 + 20 + 6
        val fullPcm = buildDeterministicPcm(sectorsToRead, startLba = 994)
        val crcV2AtPlus6 = computeTrackV2ChecksumForOffset(
            fullPcm = fullPcm,
            totalSectors = 20,
            actualPreSectors = 6,
            offsetSamples = 6
        )

        val arService = mockk<AccurateRipService>()
        every { arService.getAccurateRipUrl(toc) } returns "http://www.accuraterip.com/v2only_mixed.bin"
        coEvery { arService.checkIsKeyDisc(toc) } returns true
        coEvery { arService.getExpectedChecksums(toc) } returns listOf(
            // Non-matching V1 pressings (higher confidence, different pressing)
            AccurateRipDiscPressing(
                discId1 = 1L,
                discId2 = 2L,
                tracks = mapOf(2 to AccurateRipTrackMetadata(crcV1 = 0xDEADBEEFL, crcV2 = 0xCAFEBABEL, confidence = 200))
            ),
            // User's modern V2-only pressing (crcV1 == 0, crcV2 != 0, conf > 0)
            AccurateRipDiscPressing(
                discId1 = 1L,
                discId2 = 2L,
                tracks = mapOf(2 to AccurateRipTrackMetadata(crcV1 = 0L, crcV2 = crcV2AtPlus6, confidence = 5))
            ),
            // True zero-confidence placeholder
            AccurateRipDiscPressing(
                discId1 = 1L,
                discId2 = 2L,
                tracks = mapOf(2 to AccurateRipTrackMetadata(crcV1 = 0L, crcV2 = 0L, confidence = 0))
            )
        )

        val driveStatusFlow = MutableStateFlow<DriveStatus>(DriveStatus.Empty(testDriveInfo))
        val viewModel = OffsetCalibrationViewModel(
            accurateRipService = arService,
            driveOffsetRepository = mockk(),
            injectedDriveStatusFlow = driveStatusFlow,
            ejectDrive = {
                driveStatusFlow.value = DriveStatus.Open(testDriveInfo)
                true
            },
            readTrackPcm = { _, _, _ -> CalibrationReadResult(fullPcm, 2, 0, false) },
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher,
            confirmationDelayMs = 0L
        )

        driveStatusFlow.value = DriveStatus.DiscReady(testDriveInfo, toc)

        assertEquals(CalibrationStepState.Success, viewModel.uiState.value.steps[0])
        assertEquals(listOf(setOf(6)), viewModel.uiState.value.candidateSets)
        val report = viewModel.uiState.value.sessionReport.single()
        assertEquals(setOf(6), report.matchingOffsets)
        assertTrue(report.debugInfo!!.expectedChecksums.any { it.contains("[V2]") && it.contains("conf 5") })
        assertTrue(report.debugInfo!!.expectedChecksums.any { it.contains("1 zero-confidence placeholder(s) filtered") })
    }

    @Test
    fun `full 3-disc calibration at +6 succeeds across mixed V2-only and V1 discs`() = runTest(testDispatcher) {
        val tocs = listOf(
            DiscToc(listOf(TocEntry(1, 150), TocEntry(2, 1000), TocEntry(3, 1020)), 1200),
            DiscToc(listOf(TocEntry(1, 150), TocEntry(2, 2000), TocEntry(3, 2020)), 2200),
            DiscToc(listOf(TocEntry(1, 150), TocEntry(2, 3000), TocEntry(3, 3020)), 3200)
        )
        val pcms = listOf(
            buildDeterministicPcm(32, startLba = 994),
            buildDeterministicPcm(32, startLba = 1994),
            buildDeterministicPcm(32, startLba = 2994)
        )
        val v2Disc0 = computeTrackV2ChecksumForOffset(pcms[0], 20, 6, 6)
        val v2Disc1 = computeTrackV2ChecksumForOffset(pcms[1], 20, 6, 6)
        val v1Disc2 = computeTrack2V1ChecksumForOffset(pcms[2], 20, 6, 6)

        val arService = mockk<AccurateRipService>()
        tocs.forEachIndexed { i, toc ->
            every { arService.getAccurateRipUrl(toc) } returns "http://www.accuraterip.com/disc$i.bin"
            coEvery { arService.checkIsKeyDisc(toc) } returns true
        }
        // Disc 1: unrelated V1 + matching V2-only at +6
        coEvery { arService.getExpectedChecksums(tocs[0]) } returns listOf(
            AccurateRipDiscPressing(1L, 1L, mapOf(2 to AccurateRipTrackMetadata(0x11111111L, 0x22222222L, 120))),
            AccurateRipDiscPressing(1L, 1L, mapOf(2 to AccurateRipTrackMetadata(0L, v2Disc0, 8)))
        )
        // Disc 2: unrelated V1 + matching V2-only at +6
        coEvery { arService.getExpectedChecksums(tocs[1]) } returns listOf(
            AccurateRipDiscPressing(2L, 2L, mapOf(2 to AccurateRipTrackMetadata(0x33333333L, 0x44444444L, 90))),
            AccurateRipDiscPressing(2L, 2L, mapOf(2 to AccurateRipTrackMetadata(0L, v2Disc1, 3)))
        )
        // Disc 3: matching V1 at +6
        coEvery { arService.getExpectedChecksums(tocs[2]) } returns listOf(
            AccurateRipDiscPressing(3L, 3L, mapOf(2 to AccurateRipTrackMetadata(v1Disc2, null, 25)))
        )

        val offsetRepo = mockk<DriveOffsetRepository>()
        every { offsetRepo.saveCalibratedOffset("ASUS", "SDRW-08D2S-U", 6) } just runs
        val asusDrive = DriveInfo("ASUS", "SDRW-08D2S-U", "BA01", isOptical = true)
        val driveStatusFlow = MutableStateFlow<DriveStatus>(DriveStatus.Empty(asusDrive))
        var scanIndex = 0

        val viewModel = OffsetCalibrationViewModel(
            accurateRipService = arService,
            driveOffsetRepository = offsetRepo,
            injectedDriveStatusFlow = driveStatusFlow,
            ejectDrive = {
                driveStatusFlow.value = DriveStatus.Open(asusDrive)
                true
            },
            readTrackPcm = { _, _, _ -> CalibrationReadResult(pcms[scanIndex++], 2, 0, false) },
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher,
            confirmationDelayMs = 0L
        )

        tocs.forEachIndexed { idx, toc ->
            if (idx > 0) viewModel.setActiveStepIndex(idx)
            driveStatusFlow.value = DriveStatus.DiscReady(asusDrive, toc)
            assertEquals(CalibrationStepState.Success, viewModel.uiState.value.steps[idx])
        }

        assertEquals(CalibrationResult(offset = 6, passed = true), viewModel.uiState.value.calibrationResult)
        viewModel.saveOffset(6)
        assertEquals(SaveState.Finished, viewModel.uiState.value.saveState)
        verify(exactly = 1) { offsetRepo.saveCalibratedOffset("ASUS", "SDRW-08D2S-U", 6) }
    }

    @Test
    fun `falls back to Track 3 when Track 2 yields zero matching offsets`() = runTest(testDispatcher) {
        val toc = DiscToc(
            tracks = listOf(TocEntry(1, 150), TocEntry(2, 1000), TocEntry(3, 1020), TocEntry(4, 1040)),
            leadOutLba = 1200
        )
        val fullPcmTrack2 = buildDeterministicPcm(32, startLba = 994)
        val fullPcmTrack3 = buildDeterministicPcm(32, startLba = 1014)
        val track3V1AtPlus6 = computeTrack2V1ChecksumForOffset(fullPcmTrack3, 20, 6, 6)

        val arService = mockk<AccurateRipService>()
        every { arService.getAccurateRipUrl(toc) } returns "http://www.accuraterip.com/fallback.bin"
        coEvery { arService.checkIsKeyDisc(toc) } returns true
        coEvery { arService.getExpectedChecksums(toc) } returns listOf(
            AccurateRipDiscPressing(
                1L,
                2L,
                mapOf(
                    // Track 2 doesn't match this pressing
                    2 to AccurateRipTrackMetadata(0x12345678L, null, 10),
                    // Track 3 matches +6
                    3 to AccurateRipTrackMetadata(track3V1AtPlus6, null, 10)
                )
            )
        )

        val driveStatusFlow = MutableStateFlow<DriveStatus>(DriveStatus.Empty(testDriveInfo))
        val requestedStartLbas = mutableListOf<Int>()
        val viewModel = OffsetCalibrationViewModel(
            accurateRipService = arService,
            driveOffsetRepository = mockk(),
            injectedDriveStatusFlow = driveStatusFlow,
            ejectDrive = {
                driveStatusFlow.value = DriveStatus.Open(testDriveInfo)
                true
            },
            readTrackPcm = { readStartLba, _, _ ->
                requestedStartLbas.add(readStartLba)
                val pcm = if (readStartLba < 860) fullPcmTrack2 else fullPcmTrack3
                CalibrationReadResult(pcm, 2, 0, false)
            },
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher,
            confirmationDelayMs = 0L
        )

        driveStatusFlow.value = DriveStatus.DiscReady(testDriveInfo, toc)

        assertEquals(CalibrationStepState.Success, viewModel.uiState.value.steps[0])
        assertEquals(listOf(setOf(6)), viewModel.uiState.value.candidateSets)
        assertEquals(2, requestedStartLbas.size)
        assertEquals(3, viewModel.uiState.value.sessionReport.single().debugInfo!!.trackUsed)
    }

    @Test
    fun `clamps readSectors at lead-out on last-track scan and still detects +6 offset`() = runTest(testDispatcher) {
        // 2-track disc where only Track 2 (the last track) has valid AR checksums
        val toc = DiscToc(
            tracks = listOf(TocEntry(1, 150), TocEntry(2, 1000)),
            leadOutLba = 1030
        )
        // totalSectors = 30, pre = 6, post = 6 -> buffer sectors = 42, physical readable sectors = 6 + 30 = 36
        val physicalPcm = buildDeterministicPcm(36, startLba = 994)
        val paddedForExpected = physicalPcm.copyOf(42 * CALIBRATION_SECTOR_BYTES)
        val expectedV2AtPlus6 = computeTrackV2ChecksumForOffset(
            fullPcm = paddedForExpected,
            totalSectors = 30,
            actualPreSectors = 6,
            offsetSamples = 6,
            isFirstTrack = false,
            isLastTrack = true
        )

        val arService = mockk<AccurateRipService>()
        every { arService.getAccurateRipUrl(toc) } returns "http://www.accuraterip.com/two_track.bin"
        coEvery { arService.checkIsKeyDisc(toc) } returns true
        coEvery { arService.getExpectedChecksums(toc) } returns listOf(
            AccurateRipDiscPressing(
                1L,
                2L,
                mapOf(2 to AccurateRipTrackMetadata(0L, expectedV2AtPlus6, 12))
            )
        )

        var requestedSectors = -1
        val driveStatusFlow = MutableStateFlow<DriveStatus>(DriveStatus.Empty(testDriveInfo))
        val viewModel = OffsetCalibrationViewModel(
            accurateRipService = arService,
            driveOffsetRepository = mockk(),
            injectedDriveStatusFlow = driveStatusFlow,
            ejectDrive = {
                driveStatusFlow.value = DriveStatus.Open(testDriveInfo)
                true
            },
            readTrackPcm = { _, sectorsToRead, _ ->
                requestedSectors = sectorsToRead
                CalibrationReadResult(physicalPcm, 2, 0, false)
            },
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher,
            confirmationDelayMs = 0L
        )

        driveStatusFlow.value = DriveStatus.DiscReady(testDriveInfo, toc)

        assertEquals(36, requestedSectors)
        assertEquals(CalibrationStepState.Success, viewModel.uiState.value.steps[0])
        assertEquals(listOf(setOf(6)), viewModel.uiState.value.candidateSets)
    }

    @Test
    fun `saveOffset reports error when no drive has ever been connected`() = runTest(testDispatcher) {
        val arService = mockk<AccurateRipService>()
        val offsetRepo = mockk<DriveOffsetRepository>()
        val driveStatusFlow = MutableStateFlow<DriveStatus>(DriveStatus.NoDrive)

        val viewModel = OffsetCalibrationViewModel(
            accurateRipService = arService,
            driveOffsetRepository = offsetRepo,
            injectedDriveStatusFlow = driveStatusFlow,
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher
        )

        viewModel.saveOffset(667)
        assertEquals(SaveState.Error("Drive disconnected"), viewModel.uiState.value.saveState)
    }
}
