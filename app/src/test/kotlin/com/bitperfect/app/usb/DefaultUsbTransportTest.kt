package com.bitperfect.app.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`

class DefaultUsbTransportTest {

    private fun mockEndpoint(address: Int, direction: Int): UsbEndpoint {
        val ep = mock(UsbEndpoint::class.java)
        `when`(ep.address).thenReturn(address)
        `when`(ep.direction).thenReturn(direction)
        return ep
    }

    @Test
    fun `nextTag increments successfully`() {
        val mockConnection = mock(UsbDeviceConnection::class.java)
        val transport = DefaultUsbTransport(mockConnection)

        val t1 = transport.nextTag()
        val t2 = transport.nextTag()
        val t3 = transport.nextTag()

        assertNotEquals(t1, t2)
        assertNotEquals(t2, t3)
        assertTrue(t2 > t1)
        assertTrue(t3 > t2)
    }

    @Test
    fun `negative bulkTransfer on OUT endpoint issues CLEAR_FEATURE ENDPOINT_HALT`() {
        val mockConnection = mock(UsbDeviceConnection::class.java)
        val outEp = mockEndpoint(address = 0x02, direction = UsbConstants.USB_DIR_OUT)
        val inEp = mockEndpoint(address = 0x81, direction = UsbConstants.USB_DIR_IN)
        val cbw = ByteArray(31)

        `when`(mockConnection.bulkTransfer(outEp, cbw, cbw.size, 15000)).thenReturn(-1)
        `when`(
            mockConnection.controlTransfer(
                eq(0x02),
                eq(0x01),
                eq(0x00),
                eq(0x02),
                eq(null),
                eq(0),
                anyInt()
            )
        ).thenReturn(0)

        val transport = DefaultUsbTransport(mockConnection, interfaceNumber = 1, outEndpoint = outEp, inEndpoint = inEp)
        val res = transport.bulkTransfer(outEp, cbw, cbw.size, 15000)

        assertEquals(-1, res)
        verify(mockConnection, times(1)).controlTransfer(
            0x02,
            0x01,
            0x00,
            0x02,
            null,
            0,
            DefaultUsbTransport.CONTROL_TIMEOUT_MS
        )
        // clearStallAfterTransferFailure consumes recorded clear result without duplicate control transfer
        assertTrue(transport.clearStallAfterTransferFailure(outEp, isIn = false))
        verify(mockConnection, times(1)).controlTransfer(
            anyInt(), anyInt(), anyInt(), anyInt(), any(), anyInt(), anyInt()
        )
    }

    @Test
    fun `negative offset bulkTransfer on IN endpoint issues CLEAR_FEATURE and reports failure when controlTransfer fails`() {
        val mockConnection = mock(UsbDeviceConnection::class.java)
        val outEp = mockEndpoint(address = 0x02, direction = UsbConstants.USB_DIR_OUT)
        val inEp = mockEndpoint(address = 0x81, direction = UsbConstants.USB_DIR_IN)
        val data = ByteArray(2352)

        `when`(mockConnection.bulkTransfer(inEp, data, 0, data.size, 15000)).thenReturn(-1)
        `when`(
            mockConnection.controlTransfer(
                eq(0x02),
                eq(0x01),
                eq(0x00),
                eq(0x81),
                eq(null),
                eq(0),
                anyInt()
            )
        ).thenReturn(-1)

        val transport = DefaultUsbTransport(mockConnection, interfaceNumber = 1, outEndpoint = outEp, inEndpoint = inEp)
        val res = transport.bulkTransfer(inEp, data, 0, data.size, 15000)

        assertEquals(-1, res)
        verify(mockConnection, times(1)).controlTransfer(
            0x02,
            0x01,
            0x00,
            0x81,
            null,
            0,
            DefaultUsbTransport.CONTROL_TIMEOUT_MS
        )
        assertFalse(transport.clearStallAfterTransferFailure(inEp, isIn = true))
    }

    @Test
    fun `successful bulkTransfer does not issue controlTransfer`() {
        val mockConnection = mock(UsbDeviceConnection::class.java)
        val inEp = mockEndpoint(address = 0x81, direction = UsbConstants.USB_DIR_IN)
        val csw = ByteArray(13)

        `when`(mockConnection.bulkTransfer(inEp, csw, 13, 15000)).thenReturn(13)

        val transport = DefaultUsbTransport(mockConnection, interfaceNumber = 0, inEndpoint = inEp)
        assertEquals(13, transport.bulkTransfer(inEp, csw, 13, 15000))

        verify(mockConnection, never()).controlTransfer(
            anyInt(), anyInt(), anyInt(), anyInt(), any(), anyInt(), anyInt()
        )
    }

    @Test
    fun `resetRecovery executes BOT class reset then clears Bulk-In and Bulk-Out halt in order`() {
        val mockConnection = mock(UsbDeviceConnection::class.java)
        val outEp = mockEndpoint(address = 0x02, direction = UsbConstants.USB_DIR_OUT)
        val inEp = mockEndpoint(address = 0x81, direction = UsbConstants.USB_DIR_IN)

        `when`(
            mockConnection.controlTransfer(
                anyInt(), anyInt(), anyInt(), anyInt(), eq(null), anyInt(), anyInt()
            )
        ).thenReturn(0)

        val transport = DefaultUsbTransport(
            connection = mockConnection,
            interfaceNumber = 3,
            outEndpoint = outEp,
            inEndpoint = inEp
        )

        assertTrue(transport.resetRecovery())

        val order = inOrder(mockConnection)
        order.verify(mockConnection).controlTransfer(
            0x21, 0xFF, 0, 3, null, 0, DefaultUsbTransport.CONTROL_TIMEOUT_MS
        )
        order.verify(mockConnection).controlTransfer(
            0x02, 0x01, 0x00, 0x81, null, 0, DefaultUsbTransport.CONTROL_TIMEOUT_MS
        )
        order.verify(mockConnection).controlTransfer(
            0x02, 0x01, 0x00, 0x02, null, 0, DefaultUsbTransport.CONTROL_TIMEOUT_MS
        )
    }

    @Test
    fun `resetRecovery returns false when BOT reset controlTransfer fails`() {
        val mockConnection = mock(UsbDeviceConnection::class.java)
        val outEp = mockEndpoint(address = 0x02, direction = UsbConstants.USB_DIR_OUT)
        val inEp = mockEndpoint(address = 0x81, direction = UsbConstants.USB_DIR_IN)

        `when`(
            mockConnection.controlTransfer(
                eq(0x21), eq(0xFF), eq(0), eq(0), eq(null), eq(0), anyInt()
            )
        ).thenReturn(-1)
        `when`(
            mockConnection.controlTransfer(
                eq(0x02), eq(0x01), eq(0x00), anyInt(), eq(null), eq(0), anyInt()
            )
        ).thenReturn(0)

        val transport = DefaultUsbTransport(
            connection = mockConnection,
            interfaceNumber = 0,
            outEndpoint = outEp,
            inEndpoint = inEp
        )

        assertFalse(transport.resetRecovery())
    }
}
