package com.bitperfect.app.ripping.capability

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bitperfect.app.ripping.paranoia.cache.CacheProbeResult
import com.bitperfect.app.ripping.paranoia.cache.CacheStatus
import com.bitperfect.app.ripping.profiler.ReadSizeMetrics
import com.bitperfect.app.ripping.profiler.ReadSizeProfile
import com.bitperfect.app.ripping.streaming.StreamingAnalysisResult
import com.bitperfect.app.ripping.streaming.StreamingClassification
import com.bitperfect.app.ripping.streaming.StreamingMetrics
import com.bitperfect.app.usb.DriveInfo
import com.bitperfect.core.services.DriveOffsetRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DriveProfileRepositoryTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        File(context.filesDir, "drive_profiles").deleteRecursively()
        context.getSharedPreferences("calibrated_offsets_prefs", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @Test
    fun `composite key normalizes vendor product and revision`() {
        val key1 = DriveProfile.buildCompositeKey(" ASUS ", " SDRW-08D2S-U ", " 1.00 ")
        val key2 = DriveProfile.buildCompositeKey("asus", "sdrw-08d2s-u", "1.00")
        assertEquals("asus:sdrw-08d2s-u:1.00", key1)
        assertEquals(key1, key2)

        val noRevKey = DriveProfile.buildCompositeKey("HL-DT-ST", "BD-RE WH16NS40", null)
        assertEquals("hl-dt-st:bd-re wh16ns40:", noRevKey)
    }

    @Test
    fun `saveProfile and getProfile isolate distinct firmware revisions and persist all fields`() {
        val offsetRepo = DriveOffsetRepository(context)
        offsetRepo.saveCalibratedOffset("ASUS", "BW-16D1HT", "3.02", 6)
        offsetRepo.saveCalibratedOffset("ASUS", "BW-16D1HT", "3.10", 48)

        val repo = DefaultDriveProfileRepository(context, offsetRepo)

        val profile302 = DriveProfile(
            vendor = "ASUS",
            model = "BW-16D1HT",
            firmware = "3.02",
            preferredReadSize = 26,
            maxReliableReadSize = 32,
            supportsStreaming = true,
            likelyCachesAudio = true,
            stableLargeReads = true,
            unstableSeeking = false,
            retrySuccessRate = 0.0f,
            overlapInstabilityRate = 0.01f,
            readAheadCacheSectors = 16,
            cacheFlushThresholdSectors = 64,
            c2PointersSupported = true,
            unstableSizes = setOf(48, 64),
            readOffsetSamples = null // populated via DriveOffsetRepository
        )
        val profile310 = profile302.copy(
            firmware = "3.10",
            preferredReadSize = 48,
            maxReliableReadSize = 48,
            c2PointersSupported = false,
            readAheadCacheSectors = 32,
            cacheFlushThresholdSectors = 128
        )

        repo.saveProfile(profile302)
        repo.saveProfile(profile310)

        val loaded302 = repo.getProfile(" asus ", " bw-16d1ht ", " 3.02 ")
        val loaded310 = repo.getProfile(DriveProfile.buildCompositeKey("ASUS", "BW-16D1HT", "3.10"))

        assertNotNull(loaded302)
        assertNotNull(loaded310)
        assertNotEquals(loaded302!!.preferredReadSize, loaded310!!.preferredReadSize)

        assertEquals(26, loaded302.preferredReadSize)
        assertEquals(32, loaded302.maxReliableReadSize)
        assertEquals(16, loaded302.readAheadCacheSectors)
        assertEquals(64, loaded302.cacheFlushThresholdSectors)
        assertTrue(loaded302.c2PointersSupported)
        assertEquals(setOf(48, 64), loaded302.unstableSizes)
        assertEquals(6, loaded302.readOffsetSamples)

        assertEquals(48, loaded310.preferredReadSize)
        assertEquals(48, loaded310.maxReliableReadSize)
        assertEquals(32, loaded310.readAheadCacheSectors)
        assertEquals(128, loaded310.cacheFlushThresholdSectors)
        assertFalse(loaded310.c2PointersSupported)
        assertEquals(48, loaded310.readOffsetSamples)

        assertNull(repo.getProfile("ASUS", "BW-16D1HT", "9.99"))
    }

    @Test
    fun `DefaultDriveProfiler populates cache geometry, C2 capability, unstable sizes, and offset`() {
        val profiler = DefaultDriveProfiler()
        val profile = profiler.buildProfile(
            driveInfo = DriveInfo("PLDS", "DVD+-RW DU-8A5LH", "6D1M", isOptical = true),
            cacheProbeResult = CacheProbeResult(
                status = CacheStatus.CACHE_CONFIRMED,
                suspicionScore = 0.9f,
                identicalRereadCount = 2,
                averageInitialReadLatencyMs = 20.0,
                averageRereadLatencyMs = 0.5,
                rereadTimingVarianceMs = 0.1,
                readAheadCacheSectors = 24,
                cacheFlushThresholdSectors = 96
            ),
            streamingAnalysisResult = StreamingAnalysisResult(
                classification = StreamingClassification.STABLE_STREAMING,
                metrics = StreamingMetrics(
                    sequentialReadCount = 10,
                    stallEvents = 0,
                    longestStallMs = 6.0,
                    stallPercentage = 0.0f
                )
            ),
            readSizeProfile = ReadSizeProfile(
                preferredReadSize = 32,
                maxReliableReadSize = 32,
                unstableSizes = setOf(48, 64),
                metrics = listOf(ReadSizeMetrics(32, 10, 10, 0, 0, 0, 0))
            ),
            c2PointersSupported = true,
            readOffsetSamples = 6
        )

        assertEquals("plds:dvd+-rw du-8a5lh:6d1m", profile.compositeKey)
        assertEquals(24, profile.readAheadCacheSectors)
        assertEquals(96, profile.cacheFlushThresholdSectors)
        assertTrue(profile.c2PointersSupported)
        assertEquals(setOf(48, 64), profile.unstableSizes)
        assertEquals(6, profile.readOffsetSamples)
        assertEquals(2, profile.profileVersion)
    }

    @Test
    fun `C2CapabilityAnalyzer approves clean C2 and rejects zeroed or erratic bitfields`() {
        val cleanPcm = ByteArray(2352) { 0x11 }
        val otherPcm = ByteArray(2352) { 0x22 }
        val zeroC2 = ByteArray(294) { 0x00 }
        val erraticC2 = ByteArray(294) { 0xFF.toByte() }
        val sparseC2 = ByteArray(294).apply { this[0] = 0x01 }

        // Clean matching reads with C2 supported
        assertTrue(C2CapabilityAnalyzer.evaluateProbe(true, cleanPcm, zeroC2, cleanPcm.copyOf(), zeroC2.copyOf()))

        // Mode Page 0x2A explicitly says C2 unsupported
        assertFalse(C2CapabilityAnalyzer.evaluateProbe(false, cleanPcm, zeroC2, cleanPcm.copyOf(), zeroC2.copyOf()))

        // Erratic C2 bitfields (all-0xFF) rejected
        assertFalse(C2CapabilityAnalyzer.evaluateProbe(true, cleanPcm, erraticC2, cleanPcm.copyOf(), erraticC2.copyOf()))

        // Identical clean PCM yet sparse non-zero C2 flagged (false-positive bridge noise) rejected
        assertFalse(C2CapabilityAnalyzer.evaluateProbe(true, cleanPcm, sparseC2, cleanPcm.copyOf(), zeroC2))

        // Different PCM rereads yet zeroed C2 (false-negative silent bridge) rejected
        assertFalse(C2CapabilityAnalyzer.evaluateProbe(true, cleanPcm, zeroC2, otherPcm, zeroC2))
    }

    @Test
    fun `getProfileCount and clearAllProfiles remove cached drive profiles`() {
        val offsetRepo = DriveOffsetRepository(context)
        offsetRepo.saveCalibratedOffset("ASUS", "SDRW-08D2S-U", "A814", 6)
        val repo = DefaultDriveProfileRepository(context, offsetRepo)

        assertEquals(0, repo.getProfileCount())

        val profile1 = DriveProfile(
            vendor = "ASUS",
            model = "SDRW-08D2S-U",
            firmware = "A814",
            preferredReadSize = 26,
            maxReliableReadSize = 26,
            supportsStreaming = true,
            likelyCachesAudio = true,
            stableLargeReads = true,
            unstableSeeking = false,
            retrySuccessRate = 0f,
            overlapInstabilityRate = 0f
        )
        val profile2 = profile1.copy(vendor = "LG", model = "BP60NB10", firmware = "1.02")

        repo.saveProfile(profile1)
        repo.saveProfile(profile2)
        assertEquals(2, repo.getProfileCount())

        val cleared = repo.clearAllProfiles()
        assertEquals(2, cleared)
        assertEquals(0, repo.getProfileCount())
        assertNull(repo.getProfile("ASUS", "SDRW-08D2S-U", "A814"))
        // Manual/calibrated read offsets must remain preserved when clearing drive characterization cache
        assertEquals(6, offsetRepo.findOffset("ASUS", "SDRW-08D2S-U", "A814")?.offset)
    }
}
