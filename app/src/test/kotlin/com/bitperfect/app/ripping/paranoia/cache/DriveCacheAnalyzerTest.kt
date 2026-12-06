package com.bitperfect.app.ripping.paranoia.cache

import org.junit.Assert.assertEquals
import org.junit.Test

class DriveCacheAnalyzerTest {

    private val analyzer = DefaultDriveCacheAnalyzer()

    @Test
    fun `test cache unlikely with single read`() {
        val attempts = listOf(
            ReadAttempt(0, 100, 25.0, false, false, emptyList(), 12345L)
        )
        val result = analyzer.analyze(attempts)
        assertEquals(CacheStatus.CACHE_UNLIKELY, result.status)
        assertEquals(0.0f, result.suspicionScore)
    }

    @Test
    fun `test cache suspected with fast identical rereads`() {
        val attempts = listOf(
            ReadAttempt(0, 100, 30.0, false, false, emptyList(), 12345L),
            ReadAttempt(0, 100, 2.0, true, true, emptyList(), 12345L),
            ReadAttempt(0, 100, 2.1, true, true, emptyList(), 12345L)
        )
        val result = analyzer.analyze(attempts)
        // Ratio < 0.2 (+0.35), 2 identical (+0.45 * 2/2), variance < 2.0 (+0.20) -> sum = 1.0
        assertEquals(CacheStatus.CACHE_CONFIRMED, result.status)
        assertEquals(1.0f, result.suspicionScore, 0.01f)
    }

    @Test
    fun `test cache unlikely with slow non-identical rereads`() {
        val attempts = listOf(
            ReadAttempt(0, 100, 30.0, false, false, emptyList(), 12345L),
            ReadAttempt(0, 100, 25.0, true, false, emptyList(), 12346L),
            ReadAttempt(0, 100, 32.0, true, false, emptyList(), 12347L)
        )
        val result = analyzer.analyze(attempts)
        // Ratio ~ 0.95 (+0.0), 0 identical (+0.0), variance > 2.0 (+0.0) -> sum = 0.0
        assertEquals(CacheStatus.CACHE_UNLIKELY, result.status)
        assertEquals(0.0f, result.suspicionScore, 0.01f)
        assertEquals(0, result.readAheadCacheSectors)
        assertEquals(0, result.cacheFlushThresholdSectors)
    }

    @Test
    fun `probeCacheGeometry measures readAheadCacheSectors and cacheFlushThresholdSectors on latency collapse`() {
        var fakeClockMs = 0.0
        val sectorPcm = ByteArray(2352) { 0x42 }
        var cache150Valid = false

        val result = analyzer.probeCacheGeometry(
            probeStartLba = 150,
            maxLbaExclusive = 500,
            clockMs = { fakeClockMs },
            readSectors = { lba, _ ->
                val dt = when {
                    lba == 150 && !cache150Valid -> {
                        cache150Valid = true
                        20.0 // initial / post-flush read primes cache
                    }
                    lba == 150 -> 0.5 // fast cache hit
                    lba in 151..182 -> 0.5 // read-ahead window covers up to +32
                    lba >= 150 + 64 -> {
                        cache150Valid = false // seek >= 64 flushes cached 150
                        20.0
                    }
                    else -> 20.0
                }
                fakeClockMs += dt
                sectorPcm
            }
        )

        assertEquals(CacheStatus.CACHE_CONFIRMED, result.status)
        assertEquals(32, result.readAheadCacheSectors)
        assertEquals(64, result.cacheFlushThresholdSectors)
    }

    @Test
    fun `probeCacheGeometry reports zero geometry when drive does not cache rereads`() {
        var fakeClockMs = 0.0
        val result = analyzer.probeCacheGeometry(
            probeStartLba = 150,
            maxLbaExclusive = 500,
            clockMs = { fakeClockMs },
            readSectors = { lba, _ ->
                fakeClockMs += 15.0
                ByteArray(2352) { (lba + it).toByte() }
            }
        )

        assertEquals(CacheStatus.CACHE_UNLIKELY, result.status)
        assertEquals(0, result.readAheadCacheSectors)
        assertEquals(0, result.cacheFlushThresholdSectors)
    }
}
