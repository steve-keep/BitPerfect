package com.bitperfect.app.usb

import android.content.Context
import androidx.documentfile.provider.DocumentFile
import androidx.test.core.app.ApplicationProvider
import com.bitperfect.app.ripping.logging.DefaultForensicRipLogger
import com.bitperfect.app.ripping.profiler.ReadSizeMetricsCollector
import com.bitperfect.core.models.DiscMetadata
import com.bitperfect.core.models.DiscToc
import com.bitperfect.core.models.TocEntry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RipManagerImprovementsTest {

    private fun deterministicPcm(startLba: Int, sectors: Int, overrideFirstBytes: Byte? = null): ByteArray {
        val pcm = ByteArray(sectors * 2352)
        for (s in 0 until sectors) {
            val lba = startLba + s
            val value = overrideFirstBytes ?: ((lba % 120) + 1).toByte()
            val offset = s * 2352
            for (i in 0 until 2352) {
                pcm[offset + i] = if (i % 2 == 0) value else ((value + i) and 0x7F).toByte()
            }
        }
        return pcm
    }

    @Test
    fun ripTrack_reducedChunkMidTrackRecovery_doesNotTerminateEarlyAndPopulatesStreamingReads() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val totalSectors = 90
        val toc = DiscToc(
            tracks = listOf(TocEntry(trackNumber = 1, lba = 0)),
            pregapOffset = 0,
            leadOutLba = totalSectors
        )
        val metadata = DiscMetadata(
            artistName = "Artist",
            albumTitle = "Album",
            trackTitles = listOf("Track 1"),
            discNumber = 1,
            totalDiscs = 1,
            mbReleaseId = ""
        )
        val ripManager = RipManager(
            context = context,
            outputFolderUriString = "content://test",
            toc = toc,
            metadata = metadata,
            expectedChecksums = emptyList(),
            artworkBytes = null,
            driveVendor = "TEST",
            driveProduct = "TEST",
            initialTracks = listOf(1)
        )

        val config = RipConfig.from(0) // chunkSize = 16, overlapSize = 6
        val targetLba = 1 + (config.chunkSize - config.overlapSize)
        val session = mock(UsbReadSession::class.java)
        var midTrackInjected = false
        var overlapAttemptCount = 0

        `when`(session.readSectors(anyInt(), anyInt())).thenAnswer { invocation ->
            val lba = invocation.getArgument<Int>(0)
            val sectors = invocation.getArgument<Int>(1)

            // On the second full chunk mid-track, inject an overlap mismatch then oscillating
            // overlap retries so RecoveryCoordinator escalates to ReducedChunkRereadStrategy
            // which recovers cleanly with sectors < config.chunkSize (e.g. 8 sectors).
            if (lba == targetLba && sectors == config.chunkSize && !midTrackInjected) {
                midTrackInjected = true
                deterministicPcm(lba, sectors, overrideFirstBytes = 99)
            } else if (lba == targetLba && sectors == config.overlapSize) {
                overlapAttemptCount++
                val badMarker = if (overlapAttemptCount % 2 == 0) 97.toByte() else 98.toByte()
                deterministicPcm(lba, sectors, overrideFirstBytes = badMarker)
            } else {
                deterministicPcm(lba, sectors)
            }
        }

        val destFile = mock(DocumentFile::class.java)
        `when`(destFile.uri).thenReturn(android.net.Uri.parse("content://test/dest.flac"))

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
            currentDriveSpeedParam = DriveSpeed.SPEED_4X,
            onSpeedReduced = {},
            incomingOverreadBuffer = null,
            isCancelled = { false },
            trackStartTimeMs = 0L,
            onProgress = { _, _, _ -> }
        )

        assertTrue("Expected Success, got $result", result is TrackRipResult.Success)
        val success = result as TrackRipResult.Success
        // Track starts at LBA 0 -> clamped to LBA 1 -> effectiveTotalSectors = 89
        assertEquals("Mid-track reduced-chunk recovery must not halt track early", 89, success.sectorsRead)
        assertTrue("streamingReads must be populated on TrackRipResult.Success", success.streamingReads.isNotEmpty())
        assertTrue("Should have recorded suspicious region for escalated recovery", success.suspiciousRegions.isNotEmpty())
        assertTrue("Escalated ReducedChunkRereadStrategy should recover cleanly", success.suspiciousRegions[0].recovered)
    }

    @Test
    fun ripTrack_fastPathEngagesFewerReadsAndProducesBitIdenticalChecksums() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val totalSectors = 220
        val toc = DiscToc(
            tracks = listOf(TocEntry(trackNumber = 1, lba = 0)),
            pregapOffset = 0,
            leadOutLba = totalSectors
        )
        val metadata = DiscMetadata(
            artistName = "Artist",
            albumTitle = "Album",
            trackTitles = listOf("Track 1"),
            discNumber = 1,
            totalDiscs = 1,
            mbReleaseId = ""
        )
        val config = RipConfig.from(0)
        val destFile = mock(DocumentFile::class.java)
        `when`(destFile.uri).thenReturn(android.net.Uri.parse("content://test/dest.flac"))

        val baselineSizes = mutableListOf<Int>()
        val baselineSession = mock(UsbReadSession::class.java)
        `when`(baselineSession.readSectors(anyInt(), anyInt())).thenAnswer { invocation ->
            val lba = invocation.getArgument<Int>(0)
            val sectors = invocation.getArgument<Int>(1)
            baselineSizes.add(sectors)
            deterministicPcm(lba, sectors)
        }

        val baselineManager = RipManager(
            context = context,
            outputFolderUriString = "content://test",
            toc = toc,
            metadata = metadata,
            expectedChecksums = emptyList(),
            artworkBytes = null,
            driveVendor = "TEST",
            driveProduct = "TEST",
            initialTracks = listOf(1)
        )
        val baselineResult = baselineManager.ripTrack(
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
            session = baselineSession,
            metricsCollector = ReadSizeMetricsCollector(),
            logger = DefaultForensicRipLogger(),
            currentDriveSpeedParam = DriveSpeed.SPEED_MAX,
            onSpeedReduced = {},
            incomingOverreadBuffer = null,
            isCancelled = { false },
            trackStartTimeMs = 0L,
            onProgress = { _, _, _ -> },
            fastPathChunkSize = config.chunkSize,
            fastPathOverlapSize = config.overlapSize
        ) as TrackRipResult.Success

        val fastSizes = mutableListOf<Int>()
        val fastSession = mock(UsbReadSession::class.java)
        `when`(fastSession.readSectors(anyInt(), anyInt())).thenAnswer { invocation ->
            val lba = invocation.getArgument<Int>(0)
            val sectors = invocation.getArgument<Int>(1)
            fastSizes.add(sectors)
            deterministicPcm(lba, sectors)
        }

        val fastManager = RipManager(
            context = context,
            outputFolderUriString = "content://test",
            toc = toc,
            metadata = metadata,
            expectedChecksums = emptyList(),
            artworkBytes = null,
            driveVendor = "TEST",
            driveProduct = "TEST",
            initialTracks = listOf(1)
        )
        val fastResult = fastManager.ripTrack(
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
            session = fastSession,
            metricsCollector = ReadSizeMetricsCollector(),
            logger = DefaultForensicRipLogger(),
            currentDriveSpeedParam = DriveSpeed.SPEED_MAX,
            onSpeedReduced = {},
            incomingOverreadBuffer = null,
            isCancelled = { false },
            trackStartTimeMs = 0L,
            onProgress = { _, _, _ -> }
        ) as TrackRipResult.Success

        assertTrue("Expected Fast-Path to issue 26-sector reads, got $fastSizes", fastSizes.contains(FAST_PATH_CHUNK_SIZE_SECTORS))
        assertTrue("Expected Fast-Path to require fewer reads (${fastSizes.size} vs ${baselineSizes.size})", fastSizes.size < baselineSizes.size)
        assertEquals("Sectors read must remain identical", baselineResult.sectorsRead, fastResult.sectorsRead)
        assertEquals("AccurateRip V1 checksum must be bit-identical", baselineResult.checksumV1, fastResult.checksumV1)
        assertEquals("AccurateRip V2 checksum must be bit-identical", baselineResult.checksumV2, fastResult.checksumV2)
    }

    @Test
    fun ripTrack_fastPathRevertsToBaseOnOverlapMismatchAndRecovers() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val totalSectors = 160
        val toc = DiscToc(
            tracks = listOf(TocEntry(trackNumber = 1, lba = 0)),
            pregapOffset = 0,
            leadOutLba = totalSectors
        )
        val metadata = DiscMetadata(
            artistName = "Artist",
            albumTitle = "Album",
            trackTitles = listOf("Track 1"),
            discNumber = 1,
            totalDiscs = 1,
            mbReleaseId = ""
        )
        val ripManager = RipManager(
            context = context,
            outputFolderUriString = "content://test",
            toc = toc,
            metadata = metadata,
            expectedChecksums = emptyList(),
            artworkBytes = null,
            driveVendor = "TEST",
            driveProduct = "TEST",
            initialTracks = listOf(1)
        )

        val config = RipConfig.from(0)
        val requestedSizes = mutableListOf<Int>()
        var injectedOnFastPath = false
        var overlapAttempt = 0
        var injectedLba = -1

        val session = mock(UsbReadSession::class.java)
        `when`(session.readSectors(anyInt(), anyInt())).thenAnswer { invocation ->
            val lba = invocation.getArgument<Int>(0)
            val sectors = invocation.getArgument<Int>(1)
            requestedSizes.add(sectors)

            if (!injectedOnFastPath && sectors == FAST_PATH_CHUNK_SIZE_SECTORS) {
                injectedOnFastPath = true
                injectedLba = lba
                val pcm = deterministicPcm(lba, sectors)
                val badHead = deterministicPcm(lba, FAST_PATH_OVERLAP_SIZE_SECTORS, overrideFirstBytes = 101)
                System.arraycopy(badHead, 0, pcm, 0, badHead.size)
                pcm
            } else if (lba == injectedLba && sectors == FAST_PATH_OVERLAP_SIZE_SECTORS) {
                overlapAttempt++
                if (overlapAttempt == 1) {
                    deterministicPcm(lba, sectors, overrideFirstBytes = 102)
                } else {
                    deterministicPcm(lba, sectors)
                }
            } else {
                deterministicPcm(lba, sectors)
            }
        }

        val destFile = mock(DocumentFile::class.java)
        `when`(destFile.uri).thenReturn(android.net.Uri.parse("content://test/dest.flac"))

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
            onProgress = { _, _, _ -> }
        )

        assertTrue("Expected Success, got $result", result is TrackRipResult.Success)
        val success = result as TrackRipResult.Success
        assertEquals(159, success.sectorsRead)
        assertTrue("Expected Fast-Path mismatch to trigger recovery", success.suspiciousRegions.isNotEmpty())
        assertTrue("Expected recovery to succeed", success.suspiciousRegions.all { it.recovered })
        val firstFastIdx = requestedSizes.indexOf(FAST_PATH_CHUNK_SIZE_SECTORS)
        assertTrue(firstFastIdx >= 0)
        assertTrue("Expected revert to base 16-sector reads after mismatch", requestedSizes.drop(firstFastIdx + 1).contains(config.chunkSize))
    }

    @Test
    fun ripTrack_fastPathOversizedReadReturnsNull_fallsBackToBaseChunkSizeAndSucceeds() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        DeviceStateManager.initialize(context)
        DeviceStateManager.selectVirtualDiscPreset(VirtualDiscPreset.QUICK_TEST_DISC)
        DeviceStateManager.setVirtualDriveEnabled(true)
        try {
            kotlinx.coroutines.withTimeout(5000) {
                while (DeviceStateManager.driveStatus.value !is DriveStatus.DiscReady) {
                    kotlinx.coroutines.delay(20)
                }
            }

            val totalSectors = 140
            val toc = DiscToc(
                tracks = listOf(TocEntry(trackNumber = 1, lba = 0)),
                pregapOffset = 0,
                leadOutLba = totalSectors
            )
            val metadata = DiscMetadata(
                artistName = "Artist",
                albumTitle = "Album",
                trackTitles = listOf("Track 1"),
                discNumber = 1,
                totalDiscs = 1,
                mbReleaseId = ""
            )
            val ripManager = RipManager(
                context = context,
                outputFolderUriString = "content://test",
                toc = toc,
                metadata = metadata,
                expectedChecksums = emptyList(),
                artworkBytes = null,
                driveVendor = "TEST",
                driveProduct = "TEST",
                initialTracks = listOf(1)
            )
            val config = RipConfig.from(0)
            val requestedSizes = mutableListOf<Int>()
            val session = mock(UsbReadSession::class.java)
            `when`(session.readSectors(anyInt(), anyInt())).thenAnswer { invocation ->
                val lba = invocation.getArgument<Int>(0)
                val sectors = invocation.getArgument<Int>(1)
                requestedSizes.add(sectors)
                if (sectors > config.chunkSize) {
                    null
                } else {
                    deterministicPcm(lba, sectors)
                }
            }

            val destFile = mock(DocumentFile::class.java)
            `when`(destFile.uri).thenReturn(android.net.Uri.parse("content://test/dest.flac"))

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
                onProgress = { _, _, _ -> }
            )

            assertTrue("Expected Success after fallback, got $result", result is TrackRipResult.Success)
            val success = result as TrackRipResult.Success
            assertEquals(139, success.sectorsRead)
            assertEquals("Should only attempt oversized fast-path read once before capping", 1, requestedSizes.count { it > config.chunkSize })
        } finally {
            DeviceStateManager.setVirtualDriveEnabled(false)
        }
    }

    @Test
    fun ripTrack_persistentFailureStepsDownDriveSpeedFromMax() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val totalSectors = 60
        val toc = DiscToc(
            tracks = listOf(TocEntry(trackNumber = 1, lba = 0)),
            pregapOffset = 0,
            leadOutLba = totalSectors
        )
        val metadata = DiscMetadata(
            artistName = "Artist",
            albumTitle = "Album",
            trackTitles = listOf("Track 1"),
            discNumber = 1,
            totalDiscs = 1,
            mbReleaseId = ""
        )
        val ripManager = RipManager(
            context = context,
            outputFolderUriString = "content://test",
            toc = toc,
            metadata = metadata,
            expectedChecksums = emptyList(),
            artworkBytes = null,
            driveVendor = "TEST",
            driveProduct = "TEST",
            initialTracks = listOf(1)
        )
        val config = RipConfig.from(0)
        var counter = 0
        val session = mock(UsbReadSession::class.java)
        `when`(session.readSectors(anyInt(), anyInt())).thenAnswer { invocation ->
            val lba = invocation.getArgument<Int>(0)
            val sectors = invocation.getArgument<Int>(1)
            counter++
            if (lba == 1 && counter == 1) {
                deterministicPcm(lba, sectors)
            } else {
                // Every subsequent read differs on byte 0 so overlap & stability recovery fail
                deterministicPcm(lba, sectors, overrideFirstBytes = ((counter % 100) + 10).toByte())
            }
        }

        val speedChanges = mutableListOf<DriveSpeed>()
        val destFile = mock(DocumentFile::class.java)
        `when`(destFile.uri).thenReturn(android.net.Uri.parse("content://test/dest.flac"))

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
            onSpeedReduced = { speedChanges.add(it) },
            incomingOverreadBuffer = null,
            isCancelled = { false },
            trackStartTimeMs = 0L,
            onProgress = { _, _, _ -> }
        )

        assertTrue("Expected completion (Success with degraded confidence)", result is TrackRipResult.Success)
        assertTrue("Expected step-down from SPEED_MAX to start with SPEED_8X", speedChanges.isNotEmpty())
        assertEquals(listOf(DriveSpeed.SPEED_8X, DriveSpeed.SPEED_4X, DriveSpeed.SPEED_2X).take(speedChanges.size), speedChanges)
    }
}
