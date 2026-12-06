package com.bitperfect.app.usb

import android.hardware.usb.UsbEndpoint
import com.bitperfect.core.utils.AppLogger
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder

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

    /**
     * Reads [sectorCount] sectors starting at native LBA [lba].
     *
     * Retries up to [MAX_RETRIES] times. Returns `null` if all retries fail or the
     * drive becomes unready during a retry. When a BOT unrecoverable stall, CSW phase error
     * (`0x02`), or CSW signature/tag mismatch occurs, executes a Bulk-Only Mass Storage Reset
     * followed by `TEST UNIT READY` and `REQUEST SENSE` before retrying `READ CD`.
     */
    fun readSectors(lba: Int, sectorCount: Int): ByteArray? = readWithRetry(
        execute = { l, n ->
            when (val outcome = readCmd.executeWithOutcome(l, n)) {
                is ReadCdCommand.ReadCdOutcome.Success -> outcome.data
                is ReadCdCommand.ReadCdOutcome.Failed -> {
                    if (outcome.needsBotReset) {
                        performBotResetRecovery()
                    }
                    null
                }
            }
        },
        isDiscReady = isDiscReadyCheck,
        lba = lba,
        sectorCount = sectorCount
    )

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
