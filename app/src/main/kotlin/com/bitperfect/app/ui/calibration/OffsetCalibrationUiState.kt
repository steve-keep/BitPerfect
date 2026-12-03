package com.bitperfect.app.ui.calibration

data class CalibrationDebugInfo(
    val discId: String,
    val trackUsed: Int,
    val arTrackNumber: Int,
    val nativeTrackStart: Int,
    val normalisedReadStart: Int,
    val physicalReadStartLba: Int,
    val actualPreSectors: Int,
    val sectorsToRead: Int,
    val totalSectors: Int,
    val expectedChecksums: List<String>,
    val sampledComputedChecksums: List<String>,
    val overlapVerifications: Int = 0,
    val overlapFailures: Int = 0,
    val speedReducedTo2x: Boolean = false
) {
    fun toShareableText(): String {
        return """
            Calibration Diagnostics

            Disc
            AccurateRip URL: $discId

            Read Geometry
            Track scanned: $trackUsed
            AR track number: $arTrackNumber
            nativeTrackStart: $nativeTrackStart
            normalisedReadStart: $normalisedReadStart
            physicalReadStartLba: $physicalReadStartLba
            actualPreSectors: $actualPreSectors
            sectorsToRead: $sectorsToRead
            totalSectors: $totalSectors
            overlapVerifications: $overlapVerifications
            overlapFailures: $overlapFailures
            speedReducedTo2x: $speedReducedTo2x

            Expected AR Checksums (${expectedChecksums.size})
${expectedChecksums.joinToString("\n") { "            $it" }}

            Computed Checksums (sampled every 100 offsets)
${sampledComputedChecksums.joinToString("\n") { "            $it" }}
        """.trimIndent()
    }
}

data class CalibrationStepReport(
    val stepNumber: Int,
    val discId: String,
    val matchingOffsets: Set<Int>,
    val debugInfo: CalibrationDebugInfo?
) {
    fun toShareableText(): String = buildString {
        appendLine("Step $stepNumber")
        appendLine("  Disc:         $discId")
        appendLine("  Matching offsets (${matchingOffsets.size}): ${
            if (matchingOffsets.isEmpty()) "none"
            else matchingOffsets.sorted().joinToString(", ") { "${if (it >= 0) "+" else ""}$it" }
        }")
        if (debugInfo != null) {
            appendLine("  Track scanned:        ${debugInfo.trackUsed}")
            appendLine("  AR track number:      ${debugInfo.arTrackNumber}")
            appendLine("  nativeTrackStart:     ${debugInfo.nativeTrackStart}")
            appendLine("  normalisedReadStart:  ${debugInfo.normalisedReadStart}")
            appendLine("  physicalReadStartLba: ${debugInfo.physicalReadStartLba}")
            appendLine("  actualPreSectors:     ${debugInfo.actualPreSectors}")
            appendLine("  sectorsToRead:        ${debugInfo.sectorsToRead}")
            appendLine("  totalSectors:         ${debugInfo.totalSectors}")
            appendLine("  overlapVerifications: ${debugInfo.overlapVerifications}")
            appendLine("  overlapFailures:      ${debugInfo.overlapFailures}")
            appendLine("  speedReducedTo2x:     ${debugInfo.speedReducedTo2x}")
            appendLine("  Expected AR Checksums (${debugInfo.expectedChecksums.size}):")
            debugInfo.expectedChecksums.forEach { appendLine("    $it") }
            appendLine("  Computed Checksums (sampled every 100 offsets):")
            debugInfo.sampledComputedChecksums.forEach { appendLine("    $it") }
        }
    }
}

sealed class SaveState {
    data object Idle : SaveState()
    data object Saving : SaveState()
    data object Finished : SaveState()
    data class Error(val message: String) : SaveState()
}

data class OffsetCalibrationUiState(
    val steps: List<CalibrationStepState> = listOf(
        CalibrationStepState.WaitingForDisc,
        CalibrationStepState.WaitingForDisc,
        CalibrationStepState.WaitingForDisc
    ),
    val activeStepIndex: Int = 0,
    val calibrationResult: CalibrationResult? = null,
    val saveState: SaveState = SaveState.Idle,
    val sessionReport: List<CalibrationStepReport> = emptyList(),
    val candidateSets: List<Set<Int>> = emptyList()
)
