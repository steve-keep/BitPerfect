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
