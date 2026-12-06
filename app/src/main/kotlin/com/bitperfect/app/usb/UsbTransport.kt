package com.bitperfect.app.usb

import android.hardware.usb.UsbEndpoint

interface UsbTransport {
    fun bulkTransfer(endpoint: UsbEndpoint, buffer: ByteArray, length: Int, timeout: Int): Int

    fun bulkTransfer(endpoint: UsbEndpoint, buffer: ByteArray, offset: Int, length: Int, timeout: Int): Int

    fun nextTag(): Int

    /**
     * Issues a standard USB CLEAR_FEATURE(ENDPOINT_HALT) control transfer on [endpoint].
     * Returns `true` if the halt was cleared successfully, or `false` if clearing failed.
     */
    fun clearEndpointHalt(endpoint: UsbEndpoint?): Boolean = true

    /**
     * Clears a stalled bulk endpoint following a negative bulk transfer result.
     * Implementations that clear synchronously inside [bulkTransfer] return that recorded status
     * without issuing a duplicate control transfer.
     */
    fun clearStallAfterTransferFailure(endpoint: UsbEndpoint?, isIn: Boolean): Boolean =
        clearEndpointHalt(endpoint)

    /**
     * Executes the USB Mass Storage Class Bulk-Only Reset sequence (class request 0x21/0xFF,
     * followed by CLEAR_FEATURE(ENDPOINT_HALT) on Bulk-In and Bulk-Out endpoints).
     * Returns `true` if the reset sequence succeeded.
     */
    fun resetRecovery(): Boolean = true

    fun bulkTransferFully(endpoint: UsbEndpoint, buffer: ByteArray, maxLength: Int, timeout: Int): Int {
        var totalRead = 0
        while (totalRead < maxLength) {
            val n = bulkTransfer(endpoint, buffer, totalRead, maxLength - totalRead, timeout)
            if (n < 0) {
                return if (totalRead == 0) n else -1
            }
            if (n == 0) {
                break
            }
            totalRead += n
        }
        return totalRead
    }
}

interface VirtualEndpointlessTransport : UsbTransport {
    fun bulkTransferOut(buffer: ByteArray, length: Int, timeout: Int): Int
    fun bulkTransferIn(buffer: ByteArray, length: Int, timeout: Int): Int
    fun bulkTransferIn(buffer: ByteArray, offset: Int, length: Int, timeout: Int): Int

    fun bulkTransferFullyVirtual(buffer: ByteArray, maxLength: Int, timeout: Int): Int {
        var totalRead = 0
        while (totalRead < maxLength) {
            val n = bulkTransferIn(buffer, totalRead, maxLength - totalRead, timeout)
            if (n < 0) {
                return if (totalRead == 0) n else -1
            }
            if (n == 0) {
                break
            }
            totalRead += n
        }
        return totalRead
    }
}

internal fun UsbTransport.transferOut(
    endpoint: UsbEndpoint?,
    buffer: ByteArray,
    length: Int,
    timeout: Int
): Int = if (this is VirtualEndpointlessTransport) {
    bulkTransferOut(buffer, length, timeout)
} else {
    bulkTransfer(requireNotNull(endpoint) { "USB out-endpoint required" }, buffer, length, timeout)
}

internal fun UsbTransport.transferIn(
    endpoint: UsbEndpoint?,
    buffer: ByteArray,
    length: Int,
    timeout: Int
): Int = if (this is VirtualEndpointlessTransport) {
    bulkTransferIn(buffer, length, timeout)
} else {
    bulkTransfer(requireNotNull(endpoint) { "USB in-endpoint required" }, buffer, length, timeout)
}

internal fun UsbTransport.transferInFully(
    endpoint: UsbEndpoint?,
    buffer: ByteArray,
    maxLength: Int,
    timeout: Int
): Int = if (this is VirtualEndpointlessTransport) {
    bulkTransferFullyVirtual(buffer, maxLength, timeout)
} else {
    bulkTransferFully(requireNotNull(endpoint) { "USB in-endpoint required" }, buffer, maxLength, timeout)
}
