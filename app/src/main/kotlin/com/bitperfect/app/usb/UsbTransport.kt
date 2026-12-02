package com.bitperfect.app.usb

import android.hardware.usb.UsbEndpoint

interface UsbTransport {
    fun bulkTransfer(endpoint: UsbEndpoint, buffer: ByteArray, length: Int, timeout: Int): Int

    fun bulkTransfer(endpoint: UsbEndpoint, buffer: ByteArray, offset: Int, length: Int, timeout: Int): Int

    fun nextTag(): Int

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
