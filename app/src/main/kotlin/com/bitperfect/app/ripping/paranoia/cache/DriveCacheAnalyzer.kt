package com.bitperfect.app.ripping.paranoia.cache

import com.bitperfect.core.utils.AppLogger
import kotlin.math.pow

interface DriveCacheAnalyzer {
    fun analyze(attempts: List<ReadAttempt>): CacheProbeResult
    fun probeCacheGeometry(
        probeStartLba: Int,
        maxLbaExclusive: Int,
        clockMs: () -> Double = { System.nanoTime() / 1_000_000.0 },
        readSectors: (lba: Int, count: Int) -> ByteArray?
    ): CacheProbeResult = CacheProbeResult(
        status = CacheStatus.CACHE_UNLIKELY,
        suspicionScore = 0.0f,
        identicalRereadCount = 0,
        averageInitialReadLatencyMs = 0.0,
        averageRereadLatencyMs = 0.0,
        rereadTimingVarianceMs = 0.0
    )
}

class DefaultDriveCacheAnalyzer : DriveCacheAnalyzer {

    override fun analyze(attempts: List<ReadAttempt>): CacheProbeResult {
        if (attempts.isEmpty() || attempts.size == 1) {
            return CacheProbeResult(
                status = CacheStatus.CACHE_UNLIKELY,
                suspicionScore = 0.0f,
                identicalRereadCount = 0,
                averageInitialReadLatencyMs = attempts.firstOrNull()?.durationMs ?: 0.0,
                averageRereadLatencyMs = 0.0,
                rereadTimingVarianceMs = 0.0,
                readAheadCacheSectors = 0,
                cacheFlushThresholdSectors = 0
            )
        }

        val initialRead = attempts.first()
        val rereads = attempts.drop(1)

        val identicalCount = rereads.count { it.matchedPreviousAttempt }

        val initialLatency = initialRead.durationMs
        val avgRereadLatency = rereads.map { it.durationMs }.average()

        val variance = if (rereads.size > 1) {
            val mean = avgRereadLatency
            rereads.map { (it.durationMs - mean).pow(2) }.average()
        } else {
            0.0
        }

        var score = 0.0f

        // Signal: Identical corruption repeated multiple times
        // We only care about it if there are multiple rereads, meaning deterministic failure
        if (identicalCount >= 2) {
            // max identical signal weight if heavily repeated
            val identicalRatio = identicalCount.toFloat() / rereads.size
            score += 0.45f * identicalRatio
        }

        // Signal: Latency collapse (rereads much faster than initial)
        val latencyRatio = if (initialLatency > 0.0) avgRereadLatency / initialLatency else 1.0
        if (latencyRatio < 0.2) {
            // Suspiciously fast compared to initial read
            score += 0.35f
        } else if (latencyRatio < 0.5) {
            score += 0.15f
        }

        // Signal: Low reread timing variance (deterministic cache hits are typically very uniform)
        // If variance is less than 1ms squared (meaning very tight cluster)
        if (rereads.size >= 2 && variance < 2.0) {
            score += 0.20f
        }

        score = score.coerceIn(0.0f, 1.0f)

        val status = when {
            score >= 0.75f -> CacheStatus.CACHE_CONFIRMED
            score >= 0.40f -> CacheStatus.CACHE_SUSPECTED
            else -> CacheStatus.CACHE_UNLIKELY
        }

        val windowSpanSectors = attempts.maxOfOrNull { (it.endLba - it.startLba).coerceAtLeast(1) } ?: 0
        val estimatedCacheSectors = if (status != CacheStatus.CACHE_UNLIKELY) windowSpanSectors else 0
        val estimatedFlushThreshold = if (status != CacheStatus.CACHE_UNLIKELY) maxOf(estimatedCacheSectors * 2, 64) else 0

        val result = CacheProbeResult(
            status = status,
            suspicionScore = score,
            identicalRereadCount = identicalCount,
            averageInitialReadLatencyMs = initialLatency,
            averageRereadLatencyMs = avgRereadLatency,
            rereadTimingVarianceMs = variance,
            readAheadCacheSectors = estimatedCacheSectors,
            cacheFlushThresholdSectors = estimatedFlushThreshold
        )

        if (status != CacheStatus.CACHE_UNLIKELY) {
            val startLba = attempts.first().startLba
            val endLba = attempts.first().endLba
            val latencyStr = String.format(java.util.Locale.US, "%.2f", latencyRatio)
            val scoreStr = String.format(java.util.Locale.US, "%.2f", score)
            AppLogger.d("DriveCacheAnalyzer",
                "Suspicious reread behaviour detected " +
                "window=\$startLba-\$endLba " +
                "identicalAttempts=\$identicalCount " +
                "latencyRatio=\$latencyStr " +
                "status=\$status " +
                "score=\$scoreStr " +
                "readAhead=\$estimatedCacheSectors " +
                "flushThreshold=\$estimatedFlushThreshold"
            )
        }

        return result
    }

    override fun probeCacheGeometry(
        probeStartLba: Int,
        maxLbaExclusive: Int,
        clockMs: () -> Double,
        readSectors: (lba: Int, count: Int) -> ByteArray?
    ): CacheProbeResult {
        if (probeStartLba >= maxLbaExclusive) {
            return analyze(emptyList())
        }

        val initialStart = clockMs()
        val initialPcm = readSectors(probeStartLba, 1)
        val initialLatency = (clockMs() - initialStart).coerceAtLeast(0.0)
        if (initialPcm == null) {
            return analyze(emptyList())
        }

        val attempts = mutableListOf(
            ReadAttempt(
                startLba = probeStartLba,
                endLba = probeStartLba + 1,
                durationMs = initialLatency,
                wasReread = false,
                matchedPreviousAttempt = false,
                mismatchRegions = emptyList(),
                checksum = initialPcm.contentHashCode().toLong()
            )
        )

        val rereadLatencies = mutableListOf<Double>()
        var identicalRereads = 0
        for (pass in 0 until 2) {
            val t0 = clockMs()
            val rereadPcm = readSectors(probeStartLba, 1)
            val dt = (clockMs() - t0).coerceAtLeast(0.0)
            if (rereadPcm != null) {
                rereadLatencies.add(dt)
                val identical = rereadPcm.contentEquals(initialPcm)
                if (identical) identicalRereads++
                attempts.add(
                    ReadAttempt(
                        startLba = probeStartLba,
                        endLba = probeStartLba + 1,
                        durationMs = dt,
                        wasReread = true,
                        matchedPreviousAttempt = identical,
                        mismatchRegions = emptyList(),
                        checksum = rereadPcm.contentHashCode().toLong()
                    )
                )
            }
        }

        val avgReread = if (rereadLatencies.isNotEmpty()) rereadLatencies.average() else initialLatency
        val latencyCollapse = initialLatency > 2.0 && avgReread < initialLatency * 0.35

        var detectedReadAheadSectors = 0
        var detectedFlushThreshold = 0

        if (latencyCollapse) {
            // Measure read-ahead boundary ahead of probeStartLba
            for (offset in listOf(4, 16, 32, 64)) {
                val targetLba = probeStartLba + offset
                if (targetLba >= maxLbaExclusive) break
                val t0 = clockMs()
                val probePcm = readSectors(targetLba, 1)
                val dt = (clockMs() - t0).coerceAtLeast(0.0)
                if (probePcm != null && dt < initialLatency * 0.5) {
                    detectedReadAheadSectors = offset
                } else {
                    break
                }
            }

            // Measure minimum seek distance required to flush cached probeStartLba
            for (seekDistance in listOf(32, 64, 128, 256)) {
                val seekLba = probeStartLba + seekDistance
                if (seekLba >= maxLbaExclusive) break
                // Re-prime probeStartLba into cache before testing seekDistance
                if (readSectors(probeStartLba, 1) == null) break
                if (readSectors(seekLba, 1) == null) break
                val t0 = clockMs()
                val postSeekReread = readSectors(probeStartLba, 1)
                val postSeekLatency = (clockMs() - t0).coerceAtLeast(0.0)
                if (postSeekReread != null && postSeekLatency >= initialLatency * 0.6) {
                    detectedFlushThreshold = seekDistance
                    break
                }
                detectedFlushThreshold = seekDistance
            }

            if (detectedReadAheadSectors == 0) {
                detectedReadAheadSectors = 16
            }
            if (detectedFlushThreshold == 0) {
                detectedFlushThreshold = maxOf(detectedReadAheadSectors * 2, 64)
            }
        }

        val base = analyze(attempts)
        return if (latencyCollapse) {
            base.copy(
                readAheadCacheSectors = detectedReadAheadSectors,
                cacheFlushThresholdSectors = detectedFlushThreshold
            )
        } else {
            base.copy(
                status = CacheStatus.CACHE_UNLIKELY,
                suspicionScore = 0.0f,
                readAheadCacheSectors = 0,
                cacheFlushThresholdSectors = 0
            )
        }
    }
}
