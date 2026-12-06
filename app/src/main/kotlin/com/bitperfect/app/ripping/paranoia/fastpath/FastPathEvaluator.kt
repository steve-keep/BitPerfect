package com.bitperfect.app.ripping.paranoia.fastpath

import com.bitperfect.core.utils.AppLogger
import com.bitperfect.app.ripping.paranoia.RipConfidence

class FastPathEvaluator(
    initiallyPromoted: Boolean = false,
    private val lockDisabled: Boolean = false
) {
    var state = if (initiallyPromoted && !lockDisabled) {
        FastPathState(
            stableChunkCount = 3,
            consecutiveImmediateMatches = 3,
            hasRecentAnomalies = false,
            eligible = true
        )
    } else {
        FastPathState()
    }
        private set

    fun promoteFromCachedProfile() {
        if (lockDisabled) return
        val wasEligible = state.eligible
        state = state.copy(
            stableChunkCount = maxOf(state.stableChunkCount, 3),
            consecutiveImmediateMatches = maxOf(state.consecutiveImmediateMatches, 3),
            hasRecentAnomalies = false,
            eligible = true
        )
        if (!wasEligible) {
            AppLogger.d("FastPathEvaluator", "[US-022] Fast-path promoted immediately from cached DriveProfile")
        }
    }

    fun reportMatch(confidence: RipConfidence = RipConfidence.HIGH) {
        if (lockDisabled) return
        if (confidence != RipConfidence.HIGH) {
            reportConfidenceDowngrade()
            return
        }

        val newMatches = state.consecutiveImmediateMatches + 1
        val newStableCount = state.stableChunkCount + 1

        // Reset the anomaly quarantine if the drive proves stability over 3 sectors
        val newHasRecentAnomalies = if (newMatches >= 3) false else state.hasRecentAnomalies
        val newEligible = !newHasRecentAnomalies && newMatches >= 3

        val wasEligible = state.eligible

        state = state.copy(
            stableChunkCount = newStableCount,
            consecutiveImmediateMatches = newMatches,
            hasRecentAnomalies = newHasRecentAnomalies,
            eligible = newEligible
        )

        if (!wasEligible && newEligible) {
            AppLogger.d("FastPathEvaluator", "[US-022] Fast-path enabled")
            AppLogger.d("FastPathEvaluator", "[US-022] StableChunkCount=$newStableCount")
        }
    }

    fun reportMismatch() {
        revoke("OverlapMismatch")
    }

    fun reportAnomaly() {
        revoke("AlignmentAnomaly")
    }

    fun reportConfidenceDowngrade() {
        revoke("ConfidenceDowngrade")
    }

    fun reportSenseError() {
        revoke("ScsiSenseError")
    }

    fun reportC2Error() {
        revoke("C2ErrorFlag")
    }

    fun reportAccurateRipMismatch() {
        revoke("AccurateRipMismatch")
    }

    private fun revoke(reason: String) {
        if (state.eligible) {
            AppLogger.d("FastPathEvaluator", "[US-022] Fast-path revoked")
            AppLogger.d("FastPathEvaluator", "[US-022] Reason=$reason")
        }
        state = state.copy(
            consecutiveImmediateMatches = 0,
            hasRecentAnomalies = true,
            eligible = false
        )
    }
}
