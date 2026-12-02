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
}
