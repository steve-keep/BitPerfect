package com.bitperfect.app.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import com.bitperfect.core.utils.AppLogger
import java.util.concurrent.atomic.AtomicInteger

class DefaultUsbTransport(
    private val connection: UsbDeviceConnection,
    private val interfaceNumber: Int = 0,
    outEndpoint: UsbEndpoint? = null,
    inEndpoint: UsbEndpoint? = null
) : UsbTransport {
    private val tagCounter = AtomicInteger(1)

    @Volatile
    private var trackedOutEndpoint: UsbEndpoint? = outEndpoint

    @Volatile
    private var trackedInEndpoint: UsbEndpoint? = inEndpoint

    @Volatile
    private var lastHaltClearResult: Boolean? = null

    private fun recordEndpoint(endpoint: UsbEndpoint) {
        val isIn = endpoint.direction == UsbConstants.USB_DIR_IN ||
            (endpoint.address and UsbConstants.USB_ENDPOINT_DIR_MASK) == UsbConstants.USB_DIR_IN
        if (isIn) {
            if (trackedInEndpoint == null) trackedInEndpoint = endpoint
        } else {
            if (trackedOutEndpoint == null && endpoint != trackedInEndpoint) {
                trackedOutEndpoint = endpoint
            }
        }
    }

    override fun bulkTransfer(endpoint: UsbEndpoint, buffer: ByteArray, length: Int, timeout: Int): Int {
        recordEndpoint(endpoint)
        val result = connection.bulkTransfer(endpoint, buffer, length, timeout)
        if (result < 0) {
            val cleared = clearEndpointHalt(endpoint)
            lastHaltClearResult = cleared
            AppLogger.w(TAG, "bulkTransfer failed ($result) on ep=0x${endpoint.address.toString(16)}, haltCleared=$cleared")
        } else {
            lastHaltClearResult = null
        }
        return result
    }

    override fun bulkTransfer(endpoint: UsbEndpoint, buffer: ByteArray, offset: Int, length: Int, timeout: Int): Int {
        recordEndpoint(endpoint)
        val result = connection.bulkTransfer(endpoint, buffer, offset, length, timeout)
        if (result < 0) {
            val cleared = clearEndpointHalt(endpoint)
            lastHaltClearResult = cleared
            AppLogger.w(
                TAG,
                "bulkTransfer(offset=$offset) failed ($result) on ep=0x${endpoint.address.toString(16)}, haltCleared=$cleared"
            )
        } else {
            lastHaltClearResult = null
        }
        return result
    }

    override fun clearEndpointHalt(endpoint: UsbEndpoint?): Boolean {
        val target = endpoint ?: return false
        return try {
            val result = connection.controlTransfer(
                USB_REQ_TYPE_CLEAR_FEATURE_ENDPOINT,
                USB_REQ_CLEAR_FEATURE,
                USB_FEATURE_ENDPOINT_HALT,
                target.address,
                null,
                0,
                CONTROL_TIMEOUT_MS
            )
            result >= 0
        } catch (e: Exception) {
            AppLogger.e(TAG, "CLEAR_FEATURE(ENDPOINT_HALT) failed on ep=0x${target.address.toString(16)}", e)
            false
        }
    }

    override fun clearStallAfterTransferFailure(endpoint: UsbEndpoint?, isIn: Boolean): Boolean {
        val recorded = lastHaltClearResult
        lastHaltClearResult = null
        if (recorded != null) return recorded
        val fallback = endpoint ?: if (isIn) trackedInEndpoint else trackedOutEndpoint
        return clearEndpointHalt(fallback)
    }

    override fun resetRecovery(): Boolean {
        lastHaltClearResult = null
        val resetStatus = try {
            connection.controlTransfer(
                USB_REQ_TYPE_BOT_RESET,
                USB_REQ_BOT_RESET,
                0,
                interfaceNumber,
                null,
                0,
                CONTROL_TIMEOUT_MS
            )
        } catch (e: Exception) {
            AppLogger.e(TAG, "Bulk-Only Mass Storage Reset failed on iface=$interfaceNumber", e)
            -1
        }
        val inCleared = clearEndpointHalt(trackedInEndpoint)
        val outCleared = clearEndpointHalt(trackedOutEndpoint)
        val ok = resetStatus >= 0 && inCleared && outCleared
        AppLogger.w(
            TAG,
            "BOT resetRecovery(iface=$interfaceNumber): resetStatus=$resetStatus, inCleared=$inCleared, outCleared=$outCleared"
        )
        return ok
    }

    override fun nextTag(): Int {
        return tagCounter.getAndIncrement()
    }

    companion object {
        private const val TAG = "DefaultUsbTransport"
        internal const val CONTROL_TIMEOUT_MS = 5000
        internal const val USB_REQ_TYPE_CLEAR_FEATURE_ENDPOINT = 0x02 // USB_DIR_OUT | USB_TYPE_STANDARD | USB_RECIP_ENDPOINT
        internal const val USB_REQ_CLEAR_FEATURE = 0x01
        internal const val USB_FEATURE_ENDPOINT_HALT = 0x00
        internal const val USB_REQ_TYPE_BOT_RESET = 0x21 // USB_DIR_OUT | USB_TYPE_CLASS | USB_RECIP_INTERFACE
        internal const val USB_REQ_BOT_RESET = 0xFF
    }
}
