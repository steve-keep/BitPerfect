package com.bitperfect.app.ripping.capability

import com.bitperfect.app.usb.DriveInfo
import com.bitperfect.app.ripping.paranoia.cache.CacheProbeResult
import com.bitperfect.app.ripping.paranoia.cache.CacheStatus
import com.bitperfect.app.ripping.streaming.StreamingAnalysisResult
import com.bitperfect.app.ripping.streaming.StreamingClassification
import com.bitperfect.app.ripping.profiler.ReadSizeProfile
import com.bitperfect.core.utils.AppLogger

interface DriveProfiler {
    fun buildProfile(
        driveInfo: DriveInfo,
        cacheProbeResult: CacheProbeResult?,
        streamingAnalysisResult: StreamingAnalysisResult?,
        readSizeProfile: ReadSizeProfile?
    ): DriveProfile = buildProfile(
        driveInfo = driveInfo,
        cacheProbeResult = cacheProbeResult,
        streamingAnalysisResult = streamingAnalysisResult,
        readSizeProfile = readSizeProfile,
        c2PointersSupported = false,
        readOffsetSamples = null
    )

    fun buildProfile(
        driveInfo: DriveInfo,
        cacheProbeResult: CacheProbeResult?,
        streamingAnalysisResult: StreamingAnalysisResult?,
        readSizeProfile: ReadSizeProfile?,
        c2PointersSupported: Boolean = false,
        readOffsetSamples: Int? = null
    ): DriveProfile
}

object C2CapabilityAnalyzer {
    private const val ERRATIC_NONZERO_BYTE_RATIO = 0.25f

    /**
     * Verifies whether a drive's C2 pointer reporting is trustworthy during probing.
     * Rejects drives whose Mode Page 0x2A explicitly disables C2, whose READ CD (0x12)
     * C2 frames fail or are truncated, or that return erratic non-zero C2 bitfields
     * on bit-identical clean rereads, or return zeroed C2 despite mismatched PCM rereads.
     */
    fun evaluateProbe(
        modeSenseC2Supported: Boolean?,
        pcmRead1: ByteArray?,
        c2Read1: ByteArray?,
        pcmRead2: ByteArray?,
        c2Read2: ByteArray?
    ): Boolean {
        if (modeSenseC2Supported == false) return false
        if (pcmRead1 == null || c2Read1 == null || c2Read1.isEmpty()) return false
        if (c2Read1.size % 294 != 0) return false

        val erratic1 = isErraticC2Bitfield(c2Read1)
        val erratic2 = c2Read2 != null && (c2Read2.size % 294 != 0 || isErraticC2Bitfield(c2Read2))
        if (erratic1 || erratic2) return false

        if (pcmRead2 != null && c2Read2 != null) {
            val pcmIdentical = pcmRead1.contentEquals(pcmRead2)
            val c2HasErrors1 = hasAnyC2Error(c2Read1)
            val c2HasErrors2 = hasAnyC2Error(c2Read2)
            if (!pcmIdentical && !c2HasErrors1 && !c2HasErrors2) {
                // Zeroed C2 despite actual PCM mismatch across identical LBA rereads -> false-negative risk
                return false
            }
            if (pcmIdentical && (c2HasErrors1 != c2HasErrors2 || (c2HasErrors1 && c2HasErrors2))) {
                // Identical clean PCM rereads flagged with inconsistent/erratic C2 bits -> false-positive risk
                return false
            }
        }
        return true
    }

    fun hasAnyC2Error(c2Bytes: ByteArray): Boolean = c2Bytes.any { it.toInt() != 0 }

    fun isErraticC2Bitfield(c2Bytes: ByteArray): Boolean {
        if (c2Bytes.isEmpty()) return false
        val nonZeroCount = c2Bytes.count { it.toInt() != 0 }
        val ratio = nonZeroCount.toFloat() / c2Bytes.size.toFloat()
        return ratio >= ERRATIC_NONZERO_BYTE_RATIO
    }
}

class DefaultDriveProfiler : DriveProfiler {
    override fun buildProfile(
        driveInfo: DriveInfo,
        cacheProbeResult: CacheProbeResult?,
        streamingAnalysisResult: StreamingAnalysisResult?,
        readSizeProfile: ReadSizeProfile?,
        c2PointersSupported: Boolean,
        readOffsetSamples: Int?
    ): DriveProfile {

        // 1. likelyCachesAudio
        val likelyCachesAudio = cacheProbeResult != null &&
            (cacheProbeResult.status == CacheStatus.CACHE_SUSPECTED || cacheProbeResult.status == CacheStatus.CACHE_CONFIRMED)

        // 2. supportsStreaming
        val supportsStreaming = streamingAnalysisResult != null &&
            streamingAnalysisResult.classification == StreamingClassification.STABLE_STREAMING

        // 3. unstableSeeking
        val unstableSeeking = streamingAnalysisResult != null && streamingAnalysisResult.metrics.stallPercentage > 5.0f

        // 4. stableLargeReads
        val stableLargeReads = readSizeProfile != null && readSizeProfile.maxReliableReadSize > 16

        val preferredReadSize = readSizeProfile?.preferredReadSize ?: 26
        val maxReliableReadSize = readSizeProfile?.maxReliableReadSize ?: 26

        // Calculate simple telemetry ratios
        var retrySuccessRate = 0f
        var overlapInstabilityRate = 0f

        if (readSizeProfile != null && readSizeProfile.metrics.isNotEmpty()) {
            var totalAttempts = 0
            var totalOverlapFailures = 0

            for (metric in readSizeProfile.metrics) {
                totalAttempts += metric.attempts
                totalOverlapFailures += metric.overlapFailures
            }

            if (totalAttempts > 0) {
                overlapInstabilityRate = totalOverlapFailures.toFloat() / totalAttempts.toFloat()
            }
        }

        val profile = DriveProfile(
            vendor = driveInfo.vendor,
            model = driveInfo.model,
            firmware = driveInfo.firmware,
            preferredReadSize = preferredReadSize,
            maxReliableReadSize = maxReliableReadSize,
            supportsStreaming = supportsStreaming,
            likelyCachesAudio = likelyCachesAudio,
            stableLargeReads = stableLargeReads,
            unstableSeeking = unstableSeeking,
            retrySuccessRate = retrySuccessRate,
            overlapInstabilityRate = overlapInstabilityRate,
            profileVersion = 2,
            readAheadCacheSectors = cacheProbeResult?.readAheadCacheSectors ?: 0,
            cacheFlushThresholdSectors = cacheProbeResult?.cacheFlushThresholdSectors ?: 0,
            c2PointersSupported = c2PointersSupported,
            unstableSizes = readSizeProfile?.unstableSizes ?: emptySet(),
            readOffsetSamples = readOffsetSamples
        )

        AppLogger.d(TAG, "Drive profile created\n" +
            "driveKey=${profile.compositeKey}\n" +
            "vendor=${profile.vendor}\n" +
            "model=${profile.model}\n" +
            "preferredReadSize=${profile.preferredReadSize}\n" +
            "maxReliableReadSize=${profile.maxReliableReadSize}\n" +
            "readAheadCacheSectors=${profile.readAheadCacheSectors}\n" +
            "cacheFlushThresholdSectors=${profile.cacheFlushThresholdSectors}\n" +
            "c2PointersSupported=${profile.c2PointersSupported}\n" +
            "supportsStreaming=${profile.supportsStreaming}\n" +
            "likelyCachesAudio=${profile.likelyCachesAudio}")

        return profile
    }

    companion object {
        private const val TAG = "DriveProfiler"
    }
}
