package com.bitperfect.app.usb

import android.hardware.usb.UsbEndpoint
import com.bitperfect.app.ripping.capability.C2CapabilityAnalyzer
import com.bitperfect.app.ripping.profiler.DefaultAtomicReadProfiler
import com.bitperfect.app.ripping.profiler.ReadSizeMetrics
import com.bitperfect.app.ripping.profiler.ReadSizeMetricsCollector
import com.bitperfect.app.ripping.profiler.ReadSizeProfile
import com.bitperfect.core.utils.AppLogger
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class ScsiSenseData(
    val senseKey: Int,
    val asc: Int,
    val ascq: Int
)

data class SectorReadResult(
    val pcm: ByteArray?,
    val c2ErrorData: ByteArray? = null,
    val c2ErrorDetected: Boolean = false,
    val c2Erratic: Boolean = false,
    val scsiSenseError: ScsiSenseData? = null
)

/**
 * Owns the USB transport lifecycle for the duration of a raw sector read operation.
 *
 * Pauses the background polling loop on [open] (preventing BOT transaction corruption)
 * and resumes it on [close]. Callers must use [open] via a try-with-resources block
 * (`use {}`) to guarantee [close] is always called, even on error or cancellation.
 *
 * Usage:
 * ```kotlin
 * UsbReadSession.open().use { session ->
 *     val data = session.readSectors(lba = 1, sectorCount = 8)
 * }
 * ```
 */
class UsbReadSession internal constructor(
    private val readCmd: ReadCdCommand,
    private val speedCmd: SetCdSpeedCommand? = null,
    private val transport: UsbTransport? = null,
    private val outEndpoint: UsbEndpoint? = null,
    private val inEndpoint: UsbEndpoint? = null,
    private val isDiscReadyCheck: () -> Boolean = {
        DeviceStateManager.driveStatus.value is DriveStatus.DiscReady
    },
    private val onCloseAction: () -> Unit = {
        DeviceStateManager.resumePolling()
        AppLogger.d(TAG, "Session closed, polling resumed")
    }
) : Closeable {

    @Volatile
    private var lastReadResult: SectorReadResult? = null

    /**
     * Reads [sectorCount] sectors starting at native LBA [lba].
     *
     * Retries up to [MAX_RETRIES] times. Returns `null` if all retries fail or the
     * drive becomes unready during a retry. When a BOT unrecoverable stall, CSW phase error
     * (`0x02`), or CSW signature/tag mismatch occurs, executes a Bulk-Only Mass Storage Reset
     * followed by `TEST UNIT READY` and `REQUEST SENSE` before retrying `READ CD`.
     */
    fun readSectors(lba: Int, sectorCount: Int): ByteArray? {
        val result = readSectorsInternal(lba, sectorCount, includeC2 = false)
        lastReadResult = result
        return result.pcm
    }

    /**
     * Reads [sectorCount] sectors requesting both 2352-byte PCM and 294-byte C2 error flags,
     * analyzing C2 bitfield sanity and surfacing any SCSI sense errors.
     */
    fun readSectorsWithC2(lba: Int, sectorCount: Int): SectorReadResult? {
        val result = readSectorsInternal(lba, sectorCount, includeC2 = true)
        lastReadResult = result
        return result
    }

    /**
     * Returns and clears the metadata telemetry captured during the most recent [readSectors]
     * or [readSectorsWithC2] call.
     */
    fun consumeLastReadResult(): SectorReadResult? {
        val res = lastReadResult
        lastReadResult = null
        return res
    }

    /**
     * Probes SCSI Mode Page 0x2A and verifies two READ CD (0x12) frames at [probeLba]
     * to determine whether the drive genuinely supports reliable C2 error pointers.
     */
    fun probeC2Capability(probeLba: Int): Boolean? {
        val modeSenseFlag = transport?.let {
            issueModeSensePage2AC2Support(it, outEndpoint, inEndpoint)
        }
        if (modeSenseFlag == false) {
            return false
        }

        val firstOutcome = executeProbeC2Read(probeLba)
        if (firstOutcome !is ReadCdCommand.ReadCdOutcome.Success) {
            return false
        }
        val secondOutcome = executeProbeC2Read(probeLba) as? ReadCdCommand.ReadCdOutcome.Success

        return C2CapabilityAnalyzer.evaluateProbe(
            modeSenseC2Supported = modeSenseFlag,
            pcmRead1 = firstOutcome.data,
            c2Read1 = firstOutcome.c2ErrorData,
            pcmRead2 = secondOutcome?.data,
            c2Read2 = secondOutcome?.c2ErrorData
        )
    }

    private fun executeProbeC2Read(probeLba: Int): ReadCdCommand.ReadCdOutcome {
        val first = readCmd.executeWithOutcome(probeLba, sectorCount = 1, includeC2 = true)
        if (first is ReadCdCommand.ReadCdOutcome.Failed) {
            if (first.needsBotReset) {
                performBotResetRecovery()
                return readCmd.executeWithOutcome(probeLba, sectorCount = 1, includeC2 = true)
            } else if (first.checkCondition && transport != null) {
                issueRequestSense(transport, outEndpoint, inEndpoint)
            }
        }
        return first
    }

    /**
     * Probes ascending atomic READ CD sector counts starting at [probeLba] without exceeding
     * [maxLbaExclusive] to confirm the maximum multi-sector transfer count cleanly handled
     * by the USB bridge.
     */
    fun probeOptimalReadSize(
        probeLba: Int,
        maxLbaExclusive: Int,
        candidates: List<Int> = listOf(16, 26, 32, 48, 64),
        metricsCollector: ReadSizeMetricsCollector? = null
    ): ReadSizeProfile? {
        val availableSectors = (maxLbaExclusive - probeLba).coerceAtLeast(0)
        if (availableSectors <= 0) return null

        val probeMetrics = mutableListOf<ReadSizeMetrics>()
        for (size in candidates) {
            if (size > availableSectors) break
            metricsCollector?.recordAttempt(size)
            val outcome = readCmd.executeWithOutcome(probeLba, size, includeC2 = false)
            when (outcome) {
                is ReadCdCommand.ReadCdOutcome.Success -> {
                    val actualSectors = outcome.data.size / ReadCdCommand.BYTES_PER_SECTOR_AUDIO_ONLY
                    if (actualSectors == size) {
                        metricsCollector?.recordSuccessfulRead(size)
                        probeMetrics.add(
                            ReadSizeMetrics(
                                readSize = size,
                                attempts = 1,
                                successfulReads = 1,
                                overlapFailures = 0,
                                transportFailures = 0,
                                shortReads = 0,
                                rereadEscalations = 0
                            )
                        )
                    } else {
                        metricsCollector?.recordShortRead(size)
                        probeMetrics.add(
                            ReadSizeMetrics(
                                readSize = size,
                                attempts = 1,
                                successfulReads = 0,
                                overlapFailures = 0,
                                transportFailures = 0,
                                shortReads = 1,
                                rereadEscalations = 0
                            )
                        )
                        break
                    }
                }
                is ReadCdCommand.ReadCdOutcome.Failed -> {
                    if (outcome.needsBotReset) {
                        performBotResetRecovery()
                    } else if (outcome.checkCondition && transport != null) {
                        issueRequestSense(transport, outEndpoint, inEndpoint)
                    }
                    metricsCollector?.recordTransportFailure(size)
                    probeMetrics.add(
                        ReadSizeMetrics(
                            readSize = size,
                            attempts = 1,
                            successfulReads = 0,
                            overlapFailures = 0,
                            transportFailures = 1,
                            shortReads = 0,
                            rereadEscalations = 0
                        )
                    )
                    break
                }
            }
        }
        return if (probeMetrics.isNotEmpty()) {
            DefaultAtomicReadProfiler().analyze(probeMetrics)
        } else {
            null
        }
    }

    private fun readSectorsInternal(
        lba: Int,
        sectorCount: Int,
        includeC2: Boolean
    ): SectorReadResult {
        var capturedSense: ScsiSenseData? = null
        for (attempt in 1..MAX_RETRIES) {
            when (val outcome = readCmd.executeWithOutcome(lba, sectorCount, includeC2)) {
                is ReadCdCommand.ReadCdOutcome.Success -> {
                    val c2Data = outcome.c2ErrorData
                    val c2Erratic = c2Data != null && C2CapabilityAnalyzer.isErraticC2Bitfield(c2Data)
                    val c2Detected = c2Data != null && !c2Erratic && C2CapabilityAnalyzer.hasAnyC2Error(c2Data)
                    return SectorReadResult(
                        pcm = outcome.data,
                        c2ErrorData = c2Data,
                        c2ErrorDetected = c2Detected,
                        c2Erratic = c2Erratic,
                        scsiSenseError = capturedSense
                    )
                }
                is ReadCdCommand.ReadCdOutcome.Failed -> {
                    if (outcome.needsBotReset) {
                        performBotResetRecovery()
                    } else if (outcome.checkCondition && transport != null) {
                        val sense = issueRequestSense(transport, outEndpoint, inEndpoint)
                        if (sense != null && sense.first != 0) {
                            capturedSense = ScsiSenseData(sense.first, sense.second, sense.third)
                        }
                    }
                }
            }
            if (!isDiscReadyCheck()) {
                return SectorReadResult(pcm = null, scsiSenseError = capturedSense)
            }
        }
        return SectorReadResult(pcm = null, scsiSenseError = capturedSense)
    }

    /**
     * Executes the standard USB Mass Storage Class Bulk-Only Reset recovery sequence:
     * 1–3. Calls [UsbTransport.resetRecovery] (0x21/0xFF + CLEAR_FEATURE on Bulk-In & Bulk-Out).
     * 4. Re-issues TEST UNIT READY (0x00) and REQUEST SENSE (0x03) to consume any pending
     *    UNIT ATTENTION sense data before resuming READ CD (0xBE).
     */
    internal fun performBotResetRecovery(): Boolean {
        val activeTransport = transport ?: return false
        AppLogger.w(TAG, "Executing BOT Bulk-Only Reset recovery sequence")
        val resetOk = activeTransport.resetRecovery()
        val turStatus = issueTestUnitReady(activeTransport, outEndpoint, inEndpoint)
        val senseInfo = issueRequestSense(activeTransport, outEndpoint, inEndpoint)
        AppLogger.d(
            TAG,
            "BOT reset recovery finished: resetOk=$resetOk, turStatus=$turStatus, sense=$senseInfo"
        )
        return resetOk
    }

    /**
     * Requests a target read speed from the drive (max initial, stepping down on persistent jitter).
     */
    fun setSpeed(speed: DriveSpeed): Boolean = speedCmd?.execute(speed) ?: false

    /** Resumes the background polling loop. Always called, even on exception. */
    override fun close() {
        onCloseAction()
    }

    companion object {
        private const val TAG = "UsbReadSession"
        internal const val MAX_RETRIES = 3
        private const val CBW_SIGNATURE = 0x43425355 // "USBC"
        private const val RECOVERY_CMD_TIMEOUT_MS = 5000

        /**
         * Acquires the USB transport from [DeviceStateManager], pauses the polling loop,
         * and returns a [UsbReadSession] ready for use.
         *
         * @throws IllegalStateException if the transport or endpoints are not available.
         */
        fun open(): UsbReadSession {
            val transport = DeviceStateManager.getTransport()
                ?: throw IllegalStateException("USB transport not available")
            val outEndpoint = DeviceStateManager.getOutEndpoint()
            val inEndpoint = DeviceStateManager.getInEndpoint()
            if (transport !is VirtualEndpointlessTransport) {
                if (outEndpoint == null) throw IllegalStateException("USB out-endpoint not available")
                if (inEndpoint == null) throw IllegalStateException("USB in-endpoint not available")
            }

            DeviceStateManager.pausePolling()
            AppLogger.d(TAG, "Session opened, polling paused")
            return UsbReadSession(
                readCmd = ReadCdCommand(transport, outEndpoint, inEndpoint),
                speedCmd = SetCdSpeedCommand(transport, outEndpoint, inEndpoint),
                transport = transport,
                outEndpoint = outEndpoint,
                inEndpoint = inEndpoint
            )
        }

        internal fun createForTest(
            transport: UsbTransport,
            outEndpoint: UsbEndpoint? = null,
            inEndpoint: UsbEndpoint? = null,
            isDiscReady: () -> Boolean = { true }
        ): UsbReadSession = UsbReadSession(
            readCmd = ReadCdCommand(transport, outEndpoint, inEndpoint),
            speedCmd = SetCdSpeedCommand(transport, outEndpoint, inEndpoint),
            transport = transport,
            outEndpoint = outEndpoint,
            inEndpoint = inEndpoint,
            isDiscReadyCheck = isDiscReady,
            onCloseAction = {}
        )

        private fun issueModeSensePage2AC2Support(
            transport: UsbTransport,
            outEndpoint: UsbEndpoint?,
            inEndpoint: UsbEndpoint?
        ): Boolean? {
            val allocLen = 64
            val tag = transport.nextTag()
            val cbw = ByteArray(31)
            ByteBuffer.wrap(cbw).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(CBW_SIGNATURE)
                putInt(tag)
                putInt(allocLen)
                put(0x80.toByte())
                put(0)
                put(10)
                put(0x5A) // MODE SENSE (10)
                put(0)
                put(0x2A) // Page Code 0x2A (CD/DVD Capabilities & Mechanical Status)
                put(0)
                put(0)
                put(0)
                put(0)
                put((allocLen shr 8).toByte())
                put((allocLen and 0xFF).toByte())
                put(0)
            }
            if (transport.transferOut(outEndpoint, cbw, cbw.size, RECOVERY_CMD_TIMEOUT_MS) < 0) {
                transport.clearStallAfterTransferFailure(outEndpoint, isIn = false)
                return null
            }
            val data = ByteArray(allocLen)
            val dataRead = transport.transferInFully(inEndpoint, data, data.size, RECOVERY_CMD_TIMEOUT_MS)
            if (dataRead < 0) {
                if (transport.clearStallAfterTransferFailure(inEndpoint, isIn = true)) {
                    val csw = ByteArray(13)
                    transport.transferIn(inEndpoint, csw, csw.size, RECOVERY_CMD_TIMEOUT_MS)
                }
                return null
            }
            val csw = ByteArray(13)
            var cswRead = transport.transferIn(inEndpoint, csw, csw.size, RECOVERY_CMD_TIMEOUT_MS)
            if (cswRead < 0 && transport.clearStallAfterTransferFailure(inEndpoint, isIn = true)) {
                cswRead = transport.transferIn(inEndpoint, csw, csw.size, RECOVERY_CMD_TIMEOUT_MS)
            }
            if (cswRead < 13 || csw[12] != ReadCdCommand.CSW_STATUS_SUCCESS) {
                if (cswRead >= 13 && csw[12] == ReadCdCommand.CSW_STATUS_FAILED) {
                    issueRequestSense(transport, outEndpoint, inEndpoint)
                }
                return null
            }
            if (dataRead < 14) return null
            val blockDescLen = ((data[6].toInt() and 0xFF) shl 8) or (data[7].toInt() and 0xFF)
            val pageOffset = 8 + blockDescLen
            if (pageOffset + 5 >= dataRead) return null
            val pageCode = data[pageOffset].toInt() and 0x3F
            if (pageCode != 0x2A) return null
            // MMC-6 Page 0x2A byte 5 bit 4 (0x10) = C2 Pointers Supported
            return (data[pageOffset + 5].toInt() and 0x10) != 0
        }

        private fun issueTestUnitReady(
            transport: UsbTransport,
            outEndpoint: UsbEndpoint?,
            inEndpoint: UsbEndpoint?
        ): Byte? {
            val tag = transport.nextTag()
            val cbw = ByteArray(31)
            ByteBuffer.wrap(cbw).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(CBW_SIGNATURE)
                putInt(tag)
                putInt(0)
                put(0x00.toByte())
                put(0)
                put(6)
                put(0x00) // TEST UNIT READY
            }
            if (transport.transferOut(outEndpoint, cbw, cbw.size, RECOVERY_CMD_TIMEOUT_MS) < 0) {
                transport.clearStallAfterTransferFailure(outEndpoint, isIn = false)
                return null
            }
            val csw = ByteArray(13)
            var read = transport.transferIn(inEndpoint, csw, csw.size, RECOVERY_CMD_TIMEOUT_MS)
            if (read < 0) {
                if (!transport.clearStallAfterTransferFailure(inEndpoint, isIn = true)) {
                    return null
                }
                read = transport.transferIn(inEndpoint, csw, csw.size, RECOVERY_CMD_TIMEOUT_MS)
                if (read < 0) {
                    transport.clearStallAfterTransferFailure(inEndpoint, isIn = true)
                    return null
                }
            }
            return if (read >= 13) csw[12] else null
        }

        private fun issueRequestSense(
            transport: UsbTransport,
            outEndpoint: UsbEndpoint?,
            inEndpoint: UsbEndpoint?
        ): Triple<Int, Int, Int>? {
            val tag = transport.nextTag()
            val cbw = ByteArray(31)
            ByteBuffer.wrap(cbw).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(CBW_SIGNATURE)
                putInt(tag)
                putInt(18)
                put(0x80.toByte())
                put(0)
                put(6)
                put(0x03) // REQUEST SENSE
                put(0)
                put(0)
                put(0)
                put(18)
                put(0)
            }
            if (transport.transferOut(outEndpoint, cbw, cbw.size, RECOVERY_CMD_TIMEOUT_MS) < 0) {
                transport.clearStallAfterTransferFailure(outEndpoint, isIn = false)
                return null
            }
            val senseData = ByteArray(18)
            val dataRead = transport.transferInFully(inEndpoint, senseData, senseData.size, RECOVERY_CMD_TIMEOUT_MS)
            if (dataRead < 0) {
                val cleared = transport.clearStallAfterTransferFailure(inEndpoint, isIn = true)
                if (cleared) {
                    val csw = ByteArray(13)
                    transport.transferIn(inEndpoint, csw, csw.size, RECOVERY_CMD_TIMEOUT_MS)
                }
                return null
            }
            val csw = ByteArray(13)
            var cswRead = transport.transferIn(inEndpoint, csw, csw.size, RECOVERY_CMD_TIMEOUT_MS)
            if (cswRead < 0 && transport.clearStallAfterTransferFailure(inEndpoint, isIn = true)) {
                cswRead = transport.transferIn(inEndpoint, csw, csw.size, RECOVERY_CMD_TIMEOUT_MS)
            }
            if (dataRead < 14 || cswRead < 13) return null
            val senseKey = senseData[2].toInt() and 0x0F
            val asc = senseData[12].toInt() and 0xFF
            val ascq = senseData[13].toInt() and 0xFF
            return Triple(senseKey, asc, ascq)
        }
    }
}

internal fun readWithRetry(
    execute: (lba: Int, count: Int) -> ByteArray?,
    isDiscReady: () -> Boolean,
    lba: Int,
    sectorCount: Int,
    maxRetries: Int = UsbReadSession.MAX_RETRIES
): ByteArray? {
    for (attempt in 1..maxRetries) {
        val data = execute(lba, sectorCount)
        if (data != null) return data
        if (!isDiscReady()) return null
    }
    return null
}
