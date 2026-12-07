package com.bitperfect.app.ripping.capability

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.test.core.app.ApplicationProvider
import com.bitperfect.app.ripping.logging.DefaultForensicRipLogger
import com.bitperfect.app.ripping.profiler.ReadSizeMetricsCollector
import com.bitperfect.app.usb.DirectoryResolver
import com.bitperfect.app.usb.DriveSpeed
import com.bitperfect.app.usb.RipConfig
import com.bitperfect.app.usb.RipManager
import com.bitperfect.app.usb.RipStatus
import com.bitperfect.app.usb.ScsiSenseData
import com.bitperfect.app.usb.SectorReadResult
import com.bitperfect.app.usb.TrackRipResult
import com.bitperfect.app.usb.UsbReadSession
import com.bitperfect.app.usb.VirtualCdTransport
import com.bitperfect.app.usb.VirtualDiscPreset
import com.bitperfect.core.models.DiscMetadata
import com.bitperfect.core.models.DiscToc
import com.bitperfect.core.models.TocEntry
import com.bitperfect.core.services.AccurateRipDiscPressing
import com.bitperfect.core.services.AccurateRipTrackMetadata
import com.bitperfect.core.services.DriveOffsetRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PersistentDriveCharacterizationRipManagerTest {

    private lateinit var context: Context
    private lateinit var tempOutputRoot: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        File(context.filesDir, "drive_profiles").deleteRecursively()
        context.getSharedPreferences("calibrated_offsets_prefs", Context.MODE_PRIVATE)
            .edit().clear().commit()
        tempOutputRoot = File(context.cacheDir, "rip_profile_test_out").apply {
            deleteRecursively()
            mkdirs()
        }
    }

    private fun deterministicPcm(startLba: Int, sectors: Int, byteOverride: Byte? = null): ByteArray {
        val pcm = ByteArray(sectors * 2352)
        for (s in 0 until sectors) {
            val lba = startLba + s
            val value = byteOverride ?: ((lba % 120) + 1).toByte()
            val offset = s * 2352
            for (i in 0 until 2352) {
                pcm[offset + i] = if (i % 2 == 0) value else ((value + i) and 0x7F).toByte()
            }
        }
        return pcm
    }

    @Test
    fun `startRipping persists characterization on miss and bypasses probes with immediate fast-path on cached hit`() = runBlocking {
        val toc = DiscToc(
            tracks = listOf(TocEntry(trackNumber = 1, lba = 150)),
            pregapOffset = 0,
            leadOutLba = 270
        )
        val metadata = DiscMetadata(
            artistName = "Test Artist",
            albumTitle = "Test Album",
            trackTitles = listOf("Track 1"),
            discNumber = 1,
            totalDiscs = 1,
            mbReleaseId = ""
        )
        val offsetRepo = DriveOffsetRepository(context)
        offsetRepo.saveCalibratedOffset("VIRTUAL", "CD-ROM SIMULATOR", "1.00", 12)
        val profileRepo = DefaultDriveProfileRepository(context, offsetRepo)

        // First rip: no cached profile -> runs upfront probes and persists profile
        val transport1 = VirtualCdTransport(VirtualDiscPreset.QUICK_TEST_DISC)
        val session1 = UsbReadSession.createForTest(transport1)
        val manager1 = RipManager(
            context = context,
            outputFolderUriString = Uri.fromFile(tempOutputRoot).toString(),
            toc = toc,
            metadata = metadata,
            expectedChecksums = emptyList(),
            artworkBytes = null,
            driveVendor = "VIRTUAL",
            driveProduct = "CD-ROM SIMULATOR",
            initialTracks = listOf(1),
            driveFirmware = "1.00",
            driveProfileRepository = profileRepo
        ).apply {
            directoryResolver = DirectoryResolver { _, _ -> DocumentFile.fromFile(tempOutputRoot) }
        }

        manager1.startRipping(session1)

        assertEquals(1, manager1.upfrontProbesExecutedCount)
        assertFalse(manager1.fastPathPromotedFromCache)
        val saved = profileRepo.getProfile("VIRTUAL", "CD-ROM SIMULATOR", "1.00")
        assertNotNull("Expected DriveProfile to be persisted after first rip", saved)
        assertTrue(saved!!.c2PointersSupported)
        assertEquals(12, saved.readOffsetSamples)
        assertTrue(saved.maxReliableReadSize >= 32)

        // Second rip: matching cached profile -> bypasses upfront probes and starts directly on fast-path
        val transport2 = VirtualCdTransport(VirtualDiscPreset.QUICK_TEST_DISC)
        val session2 = UsbReadSession.createForTest(transport2)
        val manager2 = RipManager(
            context = context,
            outputFolderUriString = Uri.fromFile(tempOutputRoot).toString(),
            toc = toc,
            metadata = metadata,
            expectedChecksums = emptyList(),
            artworkBytes = null,
            driveVendor = "VIRTUAL",
            driveProduct = "CD-ROM SIMULATOR",
            initialTracks = listOf(1),
            driveFirmware = "1.00",
            driveProfileRepository = profileRepo
        ).apply {
            directoryResolver = DirectoryResolver { _, _ -> DocumentFile.fromFile(tempOutputRoot) }
        }

        manager2.startRipping(session2)

        assertEquals(0, manager2.upfrontProbesExecutedCount)
        assertTrue(manager2.fastPathPromotedFromCache)
    }

    @Test
    fun `ripTrack starts promoted fast-path at optimal size and downgrades to RecoveryCoordinator on C2 error flag`() = runBlocking {
        val totalSectors = 180
        val toc = DiscToc(
            tracks = listOf(TocEntry(trackNumber = 1, lba = 0)),
            pregapOffset = 0,
            leadOutLba = totalSectors
        )
        val metadata = DiscMetadata(albumTitle = "Album", artistName = "Artist", trackTitles = listOf("Track 1"), mbReleaseId = "")
        val ripManager = RipManager(
            context = context,
            outputFolderUriString = "content://test",
            toc = toc,
            metadata = metadata,
            expectedChecksums = emptyList(),
            artworkBytes = null,
            driveVendor = "ASUS",
            driveProduct = "BW-16D1HT",
            initialTracks = listOf(1)
        )
        val config = RipConfig.from(0)
        val destFile = mock(DocumentFile::class.java).apply {
            `when`(uri).thenReturn(Uri.fromFile(File(tempOutputRoot, "c2_downgrade.flac")))
        }

        val c2SizesRequested = mutableListOf<Int>()
        val session = mock(UsbReadSession::class.java)
        var injectedC2Once = false
        `when`(session.readSectorsWithC2(anyInt(), anyInt())).thenAnswer { inv ->
            val lba = inv.getArgument<Int>(0)
            val sectors = inv.getArgument<Int>(1)
            c2SizesRequested.add(sectors)
            val triggerC2 = (lba > 20 && !injectedC2Once)
            if (triggerC2) injectedC2Once = true
            SectorReadResult(
                pcm = deterministicPcm(lba, sectors),
                c2ErrorData = ByteArray(sectors * 294),
                c2ErrorDetected = triggerC2
            )
        }
        `when`(session.readSectors(anyInt(), anyInt())).thenAnswer { inv ->
            deterministicPcm(inv.getArgument(0), inv.getArgument(1))
        }

        val result = ripManager.ripTrack(
            context = context,
            trackNumber = 1,
            i = 0,
            entry = toc.tracks[0],
            nextLba = totalSectors,
            totalSectors = totalSectors,
            totalSamples = totalSectors * 588L,
            trackTitle = "Track 1",
            lyricsResult = null,
            destFile = destFile,
            config = config,
            toc = toc,
            metadata = metadata,
            accurateRipUrl = null,
            artworkBytes = null,
            expectedChecksums = emptyList(),
            activePressingCandidates = emptySet(),
            session = session,
            metricsCollector = ReadSizeMetricsCollector(),
            logger = DefaultForensicRipLogger(),
            currentDriveSpeedParam = DriveSpeed.SPEED_MAX,
            onSpeedReduced = {},
            incomingOverreadBuffer = null,
            isCancelled = { false },
            trackStartTimeMs = 0L,
            onProgress = { _, _, _ -> },
            fastPathChunkSize = 32,
            fastPathOverlapSize = 2,
            promoteFastPathImmediately = true,
            useC2Pointers = true
        )

        assertTrue("Expected Success, got $result", result is TrackRipResult.Success)
        val success = result as TrackRipResult.Success
        assertEquals("First read must immediately start at promoted 32-sector size", 32, c2SizesRequested.first())
        assertTrue("C2 error flag must trigger RecoveryCoordinator", success.stats.recoveryWindows > 0)
        assertTrue("Chunk size must downgrade to base 16 sectors after C2 error", c2SizesRequested.contains(config.chunkSize))
    }

    @Test
    fun `ripTrack downgrades promoted fast-path to RecoveryCoordinator on SCSI sense error`() = runBlocking {
        val totalSectors = 160
        val toc = DiscToc(
            tracks = listOf(TocEntry(trackNumber = 1, lba = 0)),
            pregapOffset = 0,
            leadOutLba = totalSectors
        )
        val metadata = DiscMetadata(albumTitle = "Album", artistName = "Artist", trackTitles = listOf("Track 1"), mbReleaseId = "")
        val ripManager = RipManager(
            context = context,
            outputFolderUriString = "content://test",
            toc = toc,
            metadata = metadata,
            expectedChecksums = emptyList(),
            artworkBytes = null,
            driveVendor = "ASUS",
            driveProduct = "BW-16D1HT",
            initialTracks = listOf(1)
        )
        val config = RipConfig.from(0)
        val destFile = mock(DocumentFile::class.java).apply {
            `when`(uri).thenReturn(Uri.fromFile(File(tempOutputRoot, "sense_downgrade.flac")))
        }

        val sizesRequested = mutableListOf<Int>()
        val session = mock(UsbReadSession::class.java)
        var injectedSense = false
        `when`(session.readSectors(anyInt(), anyInt())).thenAnswer { inv ->
            val lba = inv.getArgument<Int>(0)
            val sectors = inv.getArgument<Int>(1)
            sizesRequested.add(sectors)
            deterministicPcm(lba, sectors)
        }
        `when`(session.consumeLastReadResult()).thenAnswer {
            if (!injectedSense && sizesRequested.size >= 2) {
                injectedSense = true
                SectorReadResult(
                    pcm = null,
                    scsiSenseError = ScsiSenseData(senseKey = 0x03, asc = 0x11, ascq = 0x05)
                )
            } else {
                null
            }
        }

        val result = ripManager.ripTrack(
            context = context,
            trackNumber = 1,
            i = 0,
            entry = toc.tracks[0],
            nextLba = totalSectors,
            totalSectors = totalSectors,
            totalSamples = totalSectors * 588L,
            trackTitle = "Track 1",
            lyricsResult = null,
            destFile = destFile,
            config = config,
            toc = toc,
            metadata = metadata,
            accurateRipUrl = null,
            artworkBytes = null,
            expectedChecksums = emptyList(),
            activePressingCandidates = emptySet(),
            session = session,
            metricsCollector = ReadSizeMetricsCollector(),
            logger = DefaultForensicRipLogger(),
            currentDriveSpeedParam = DriveSpeed.SPEED_MAX,
            onSpeedReduced = {},
            incomingOverreadBuffer = null,
            isCancelled = { false },
            trackStartTimeMs = 0L,
            onProgress = { _, _, _ -> },
            fastPathChunkSize = 32,
            fastPathOverlapSize = 2,
            promoteFastPathImmediately = true,
            useC2Pointers = false
        )

        assertTrue(result is TrackRipResult.Success)
        val success = result as TrackRipResult.Success
        assertEquals(32, sizesRequested.first())
        assertTrue("SCSI sense error must trigger RecoveryCoordinator", success.stats.recoveryWindows > 0)
        assertTrue("Chunk size must downgrade to base 16 sectors after SCSI sense error", sizesRequested.contains(config.chunkSize))
    }

    @Test
    fun `startRipping re-rips with paranoia locked off on AccurateRip DB mismatch without poisoning healthy profile or double-counting reads`() = runBlocking {
        val toc = DiscToc(
            tracks = listOf(TocEntry(trackNumber = 1, lba = 150)),
            pregapOffset = 0,
            leadOutLba = 270
        )
        val metadata = DiscMetadata(albumTitle = "Album", artistName = "Artist", trackTitles = listOf("Track 1"), mbReleaseId = "")
        val profileRepo = DefaultDriveProfileRepository(context)
        profileRepo.saveProfile(
            DriveProfile(
                vendor = "VIRTUAL",
                model = "CD-ROM SIMULATOR",
                firmware = "1.00",
                preferredReadSize = 32,
                maxReliableReadSize = 32,
                supportsStreaming = true,
                likelyCachesAudio = false,
                stableLargeReads = true,
                unstableSeeking = false,
                retrySuccessRate = 0.0f,
                overlapInstabilityRate = 0.0f,
                c2PointersSupported = false
            )
        )

        val mismatchPressing = AccurateRipDiscPressing(
            discId1 = 111L,
            discId2 = 222L,
            tracks = mapOf(
                1 to AccurateRipTrackMetadata(
                    crcV1 = 0xDEADBEEFL,
                    crcV2 = 0xCAFEBABEL,
                    confidence = 5
                )
            )
        )

        val transport = VirtualCdTransport(VirtualDiscPreset.QUICK_TEST_DISC)
        val session = UsbReadSession.createForTest(transport)
        val manager = RipManager(
            context = context,
            outputFolderUriString = Uri.fromFile(tempOutputRoot).toString(),
            toc = toc,
            metadata = metadata,
            expectedChecksums = listOf(mismatchPressing),
            artworkBytes = null,
            driveVendor = "VIRTUAL",
            driveProduct = "CD-ROM SIMULATOR",
            initialTracks = listOf(1),
            driveFirmware = "1.00",
            driveProfileRepository = profileRepo
        ).apply {
            directoryResolver = DirectoryResolver { _, _ -> DocumentFile.fromFile(tempOutputRoot) }
        }

        val baselineReadCallsPerSinglePass = 6 // 120 sectors with 32-sector chunks takes ~4 reads; re-rip with 16 adds more
        manager.startRipping(session)

        val trackState = manager.trackStates.value[1]
        assertNotNull(trackState)
        assertEquals(RipStatus.WARNING, trackState!!.status)
        assertTrue(
            "Expected re-rip after AccurateRip mismatch (readCdCount=${transport.readCdCommandCount})",
            transport.readCdCommandCount > baselineReadCallsPerSinglePass
        )

        // Check rip log to confirm fast-path stayed disabled during paranoia retry (1 revocation, 0 fast-path chunks)
        // and streamingReads were not double-counted.
        val logFile = File(File(File(tempOutputRoot, "Artist"), "Album"), "bitperfect-rip-log.txt")
        assertTrue("Expected forensic rip log to be written", logFile.exists())
        val logText = logFile.readText()
        assertTrue("Expected exactly 1 revocation in paranoia retry log:\n$logText", logText.contains("Revocations: 1"))
        assertTrue("Expected 0 fast-path chunks during paranoia retry:\n$logText", logText.contains("Fast-Path Chunks: 0"))
        assertTrue("Expected single-pass read count (<= 13) in Reads Analysed:\n$logText", logText.contains("Reads Analysed: 12") || logText.contains("Reads Analysed: 13"))

        // Pass 1 & Pass 2 produced identical checksums with zero hardware errors -> healthy profile must not be poisoned
        val updatedProfile = profileRepo.getProfile("VIRTUAL", "CD-ROM SIMULATOR", "1.00")
        assertNotNull(updatedProfile)
        assertFalse("Clean AccurateRip DB mismatch must not poison drive profile as unstableSeeking", updatedProfile!!.unstableSeeking)
        assertEquals(32, updatedProfile.preferredReadSize)
    }

    @Test
    fun `startRipping downgrades cached profile when paranoia retry detects different checksum from fast-path`() = runBlocking {
        val totalSectors = 120
        val toc = DiscToc(
            tracks = listOf(TocEntry(trackNumber = 1, lba = 150)),
            pregapOffset = 0,
            leadOutLba = 150 + totalSectors
        )
        val metadata = DiscMetadata(albumTitle = "Album", artistName = "Artist", trackTitles = listOf("Track 1"), mbReleaseId = "")
        val profileRepo = DefaultDriveProfileRepository(context)
        profileRepo.saveProfile(
            DriveProfile(
                vendor = "ASUS",
                model = "BW-16D1HT",
                firmware = "3.10",
                preferredReadSize = 32,
                maxReliableReadSize = 32,
                supportsStreaming = true,
                likelyCachesAudio = false,
                stableLargeReads = true,
                unstableSeeking = false,
                retrySuccessRate = 0.0f,
                overlapInstabilityRate = 0.0f,
                c2PointersSupported = false
            )
        )

        val mismatchPressing = AccurateRipDiscPressing(
            discId1 = 111L,
            discId2 = 222L,
            tracks = mapOf(
                1 to AccurateRipTrackMetadata(
                    crcV1 = 0xDEADBEEFL,
                    crcV2 = 0xCAFEBABEL,
                    confidence = 5
                )
            )
        )

        val session = mock(UsbReadSession::class.java)
        `when`(session.readSectors(anyInt(), anyInt())).thenAnswer { inv ->
            val lba = inv.getArgument<Int>(0)
            val sectors = inv.getArgument<Int>(1)
            // Simulate fast-path >16 sector read returning silently altered byte vs 16-sector paranoia read
            val overrideByte = if (sectors > 16) 0x55.toByte() else null
            deterministicPcm(lba, sectors, overrideByte)
        }

        val manager = RipManager(
            context = context,
            outputFolderUriString = Uri.fromFile(tempOutputRoot).toString(),
            toc = toc,
            metadata = metadata,
            expectedChecksums = listOf(mismatchPressing),
            artworkBytes = null,
            driveVendor = "ASUS",
            driveProduct = "BW-16D1HT",
            initialTracks = listOf(1),
            driveFirmware = "3.10",
            driveProfileRepository = profileRepo
        ).apply {
            directoryResolver = DirectoryResolver { _, _ -> DocumentFile.fromFile(tempOutputRoot) }
        }

        manager.startRipping(session)

        val updatedProfile = profileRepo.getProfile("ASUS", "BW-16D1HT", "3.10")
        assertNotNull(updatedProfile)
        assertTrue("Checksum discrepancy between fast-path and paranoia must downgrade profile", updatedProfile!!.unstableSeeking)
        assertEquals(16, updatedProfile.preferredReadSize)
    }

    @Test
    fun `FastPathEvaluator lockDisabled prevents promotion even after repeated overlap matches`() {
        val evaluator = com.bitperfect.app.ripping.paranoia.fastpath.FastPathEvaluator(
            initiallyPromoted = true,
            lockDisabled = true
        )
        assertFalse(evaluator.state.eligible)
        evaluator.promoteFromCachedProfile()
        assertFalse(evaluator.state.eligible)
        repeat(10) { evaluator.reportMatch() }
        assertFalse(evaluator.state.eligible)
    }
}
