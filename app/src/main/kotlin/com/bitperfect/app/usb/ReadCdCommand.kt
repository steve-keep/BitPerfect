package com.bitperfect.app.usb

import android.hardware.usb.UsbEndpoint
import com.bitperfect.core.utils.AppLogger
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ReadCdCommand(
    private val transport: UsbTransport,
    private val outEndpoint: UsbEndpoint?,
    private val inEndpoint: UsbEndpoint?
) {
    sealed class ReadCdOutcome {
        data class Success(
            val data: ByteArray,
            val c2ErrorData: ByteArray? = null
        ) : ReadCdOutcome()
        data class Failed(
            val needsBotReset: Boolean,
            val checkCondition: Boolean = false
        ) : ReadCdOutcome()
    }

    private sealed class CswOutcome {
        data class Valid(val status: Byte) : CswOutcome()
        object NeedsReset : CswOutcome()
    }

    fun execute(lba: Int, sectorCount: Int = 1): ByteArray? =
        (executeWithOutcome(lba, sectorCount, includeC2 = false) as? ReadCdOutcome.Success)?.data

    fun executeWithOutcome(
        lba: Int,
        sectorCount: Int = 1,
        includeC2: Boolean = false
    ): ReadCdOutcome {
        val tag = transport.nextTag()
        val bytesPerSector = if (includeC2) BYTES_PER_SECTOR_WITH_C2 else BYTES_PER_SECTOR_AUDIO_ONLY
        val transferLength = sectorCount * bytesPerSector

        // CBW: 31 bytes
        val cbw = ByteArray(31)
        val buffer = ByteBuffer.wrap(cbw).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(CBW_SIGNATURE) // dCBWSignature
        buffer.putInt(tag)           // dCBWTag
        buffer.putInt(transferLength) // dCBWDataTransferLength
        buffer.put(0x80.toByte())    // bmCBWFlags: 0x80 for IN
        buffer.put(0)                // bCBWLUN
        buffer.put(12)               // bCBWCBLength (READ CD command length)

        // SCSI READ CD Command Block (12 bytes)
        buffer.put(0xBE.toByte())    // Opcode: READ CD
        buffer.put(0)                // Expected sector type (0=any)

        // Starting LBA (big-endian)
        buffer.put((lba shr 24).toByte())
        buffer.put((lba shr 16).toByte())
        buffer.put((lba shr 8).toByte())
        buffer.put(lba.toByte())

        // Transfer length in sectors (big-endian)
        buffer.put((sectorCount shr 16).toByte())
        buffer.put((sectorCount shr 8).toByte())
        buffer.put(sectorCount.toByte())

        // Sync=0, header=0, user data=1 (0x10), plus C2 error flags (0x02) when enabled -> 0x12
        buffer.put(if (includeC2) 0x12.toByte() else 0x10.toByte())
        buffer.put(0)                // Subchannel: 0x00=none
        buffer.put(0)                // Reserved

        // Phase 1: Send CBW (Bulk-Out)
        val cbwTransferred = transport.transferOut(outEndpoint, cbw, cbw.size, 15000)
        if (cbwTransferred < 0) {
            AppLogger.e(TAG, "Failed to send CBW for READ CD ($cbwTransferred); clearing Bulk-Out halt")
            val haltCleared = transport.clearStallAfterTransferFailure(outEndpoint, isIn = false)
            return ReadCdOutcome.Failed(needsBotReset = !haltCleared)
        }

        // Phase 2: Read Audio (+ optional C2) Data (Bulk-In)
        val rawData = ByteArray(transferLength)
        val totalRead = transport.transferInFully(inEndpoint, rawData, transferLength, 15000)

        if (totalRead < 0) {
            AppLogger.e(TAG, "Data phase failed ($totalRead) for $sectorCount sectors; clearing Bulk-In halt")
            val haltCleared = transport.clearStallAfterTransferFailure(inEndpoint, isIn = true)
            if (!haltCleared) {
                return ReadCdOutcome.Failed(needsBotReset = true)
            }
            // Attempt to drain CSW after clearing Bulk-In stall per BOT spec §6.7.2
            val cswOutcome = readAndValidateCsw(tag)
            val needsReset = when (cswOutcome) {
                is CswOutcome.NeedsReset -> true
                is CswOutcome.Valid -> cswOutcome.status == CSW_STATUS_SUCCESS
            }
            val checkCond = cswOutcome is CswOutcome.Valid && cswOutcome.status == CSW_STATUS_FAILED
            return ReadCdOutcome.Failed(needsBotReset = needsReset, checkCondition = checkCond)
        }

        val remainder = totalRead % bytesPerSector
        if (totalRead == 0 || remainder != 0) {
            AppLogger.e(TAG, "Bad read: totalRead=$totalRead for $sectorCount sectors (stride=$bytesPerSector)")
            val cswOutcome = readAndValidateCsw(tag)
            val checkCond = cswOutcome is CswOutcome.Valid && cswOutcome.status == CSW_STATUS_FAILED
            return ReadCdOutcome.Failed(
                needsBotReset = cswOutcome is CswOutcome.NeedsReset,
                checkCondition = checkCond
            )
        }

        // Phase 3: Read and validate CSW (Bulk-In)
        when (val cswOutcome = readAndValidateCsw(tag)) {
            is CswOutcome.NeedsReset -> return ReadCdOutcome.Failed(needsBotReset = true)
            is CswOutcome.Valid -> {
                if (cswOutcome.status != CSW_STATUS_SUCCESS) {
                    AppLogger.e(TAG, "CSW indicates command failure: status=${cswOutcome.status}")
                    return ReadCdOutcome.Failed(
                        needsBotReset = false,
                        checkCondition = cswOutcome.status == CSW_STATUS_FAILED
                    )
                }
            }
        }

        val sectorsActuallyRead = totalRead / bytesPerSector
        if (sectorsActuallyRead < sectorCount) {
            AppLogger.e(TAG, "Short read: got $sectorsActuallyRead of $sectorCount sectors. Truncated CDDA reads are rejected.")
            return ReadCdOutcome.Failed(needsBotReset = false)
        }

        if (!includeC2) {
            return ReadCdOutcome.Success(rawData)
        }

        val pcmData = ByteArray(sectorCount * BYTES_PER_SECTOR_AUDIO_ONLY)
        val c2Data = ByteArray(sectorCount * C2_BYTES_PER_SECTOR)
        for (s in 0 until sectorCount) {
            val srcOffset = s * BYTES_PER_SECTOR_WITH_C2
            System.arraycopy(rawData, srcOffset, pcmData, s * BYTES_PER_SECTOR_AUDIO_ONLY, BYTES_PER_SECTOR_AUDIO_ONLY)
            System.arraycopy(rawData, srcOffset + BYTES_PER_SECTOR_AUDIO_ONLY, c2Data, s * C2_BYTES_PER_SECTOR, C2_BYTES_PER_SECTOR)
        }
        return ReadCdOutcome.Success(pcmData, c2Data)
    }

    private fun readAndValidateCsw(expectedTag: Int): CswOutcome {
        val csw = ByteArray(13)
        var transferred = transport.transferIn(inEndpoint, csw, csw.size, 15000)
        if (transferred < 0) {
            AppLogger.w(TAG, "CSW transfer stalled ($transferred); clearing Bulk-In halt and retrying CSW")
            val haltCleared = transport.clearStallAfterTransferFailure(inEndpoint, isIn = true)
            if (!haltCleared) {
                return CswOutcome.NeedsReset
            }
            transferred = transport.transferIn(inEndpoint, csw, csw.size, 15000)
            if (transferred < 0) {
                transport.clearStallAfterTransferFailure(inEndpoint, isIn = true)
                AppLogger.e(TAG, "Failed to read CSW for READ CD on retry ($transferred)")
                return CswOutcome.NeedsReset
            }
        }
        if (transferred < 13) {
            AppLogger.e(TAG, "Short CSW for READ CD: $transferred bytes")
            return CswOutcome.NeedsReset
        }

        val cswBuffer = ByteBuffer.wrap(csw).order(ByteOrder.LITTLE_ENDIAN)
        val cswSignature = cswBuffer.getInt(0)
        if (cswSignature != CSW_SIGNATURE) {
            AppLogger.e(TAG, "Invalid CSW signature for READ CD: 0x${cswSignature.toString(16)}")
            return CswOutcome.NeedsReset
        }
        val cswTag = cswBuffer.getInt(4)
        if (cswTag != expectedTag) {
            AppLogger.e(TAG, "CSW tag mismatch: expected $expectedTag, got $cswTag")
            return CswOutcome.NeedsReset
        }
        val status = csw[12]
        if (status == CSW_STATUS_PHASE_ERROR) {
            AppLogger.e(TAG, "CSW indicates BOT Phase Error (0x02)")
            return CswOutcome.NeedsReset
        }

        return CswOutcome.Valid(status)
    }

    companion object {
        private const val TAG = "ReadCdCommand"
        private const val CBW_SIGNATURE = 0x43425355 // "USBC"
        private const val CSW_SIGNATURE = 0x53425355 // "USBS"
        internal const val CSW_STATUS_SUCCESS: Byte = 0x00
        internal const val CSW_STATUS_FAILED: Byte = 0x01
        internal const val CSW_STATUS_PHASE_ERROR: Byte = 0x02
        internal const val BYTES_PER_SECTOR_AUDIO_ONLY = 2352
        internal const val C2_BYTES_PER_SECTOR = 294
        internal const val BYTES_PER_SECTOR_WITH_C2 = BYTES_PER_SECTOR_AUDIO_ONLY + C2_BYTES_PER_SECTOR
    }
}
