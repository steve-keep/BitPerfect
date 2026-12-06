package com.bitperfect.app.usb

import android.hardware.usb.UsbEndpoint
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ReadCdCommandTest {
    private lateinit var transport: UsbTransport
    private lateinit var inEndpoint: UsbEndpoint
    private lateinit var outEndpoint: UsbEndpoint
    private lateinit var readCdCommand: ReadCdCommand

    @Before
    fun setUp() {
        transport = mock(UsbTransport::class.java)
        `when`(transport.nextTag()).thenReturn(1000)
        inEndpoint = mock(UsbEndpoint::class.java)
        outEndpoint = mock(UsbEndpoint::class.java)

        readCdCommand = ReadCdCommand(transport, outEndpoint, inEndpoint)
    }

    private fun eqEndpoint(ep: UsbEndpoint): UsbEndpoint {
        eq(ep)
        return ep
    }

    private fun anyBytes(): ByteArray {
        any(ByteArray::class.java)
        return ByteArray(0)
    }

    private fun setupMockTransfer(cswTag: Int = 1000) {
        `when`(transport.bulkTransfer(
            any(UsbEndpoint::class.java) ?: inEndpoint,
            anyBytes(),
            anyInt(),
            anyInt()
        )).thenAnswer { invocation ->
            handleMockTransfer(invocation, cswTag)
        }
        `when`(transport.bulkTransferFully(
            any(UsbEndpoint::class.java) ?: inEndpoint,
            anyBytes(),
            anyInt(),
            anyInt()
        )).thenAnswer { invocation ->
            handleMockTransfer(invocation, cswTag)
        }
    }

    private fun handleMockTransfer(invocation: org.mockito.invocation.InvocationOnMock, cswTag: Int): Int {
        val buffer = invocation.arguments[1] as ByteArray
        val length = invocation.arguments[2] as Int

        if (length == 31) {
            // CBW
            return length
        } else if (length == 2352) {
            // Audio Data Single Phase
            val fakeData = ByteArray(2352) { it.toByte() }
            System.arraycopy(fakeData, 0, buffer, 0, 2352)
            return 2352
        } else if (length == 13) {
            // CSW
            val cswBuffer = ByteBuffer.wrap(buffer).order(ByteOrder.LITTLE_ENDIAN)
            cswBuffer.putInt(0x53425355) // CSW_SIGNATURE
            cswBuffer.putInt(cswTag) // tag
            cswBuffer.putInt(0) // data residue
            cswBuffer.put(0.toByte()) // status success
            return length
        } else {
            return -1
        }
    }

    @Test
    fun `test matching tag returns data`() {
        setupMockTransfer(cswTag = 1000)
        val result = readCdCommand.execute(lba = 0, sectorCount = 1)
        assertNotNull(result)
    }

    @Test
    fun `test consecutive calls use different tags`() {
        `when`(transport.nextTag()).thenReturn(1001, 1002)
        val readCdCommand2 = ReadCdCommand(transport, outEndpoint, inEndpoint)

        setupMockTransfer(cswTag = 1001)
        val result1 = readCdCommand2.execute(lba = 0, sectorCount = 1)

        setupMockTransfer(cswTag = 1002)
        val result2 = readCdCommand2.execute(lba = 0, sectorCount = 1)

        assertNotNull(result1)
        assertNotNull(result2)
    }

    @Test
    fun `test mismatched tag returns null and signals BOT reset`() {
        setupMockTransfer(cswTag = 999)
        val result = readCdCommand.execute(lba = 0, sectorCount = 1)
        assertNull(result)
        val outcome = readCdCommand.executeWithOutcome(lba = 0, sectorCount = 1)
        assertTrue(outcome is ReadCdCommand.ReadCdOutcome.Failed && outcome.needsBotReset)
    }

    @Test
    fun `cbw out stall clears endpoint halt and avoids reset when clear succeeds`() {
        `when`(
            transport.bulkTransfer(
                eqEndpoint(outEndpoint),
                anyBytes(),
                eq(31),
                anyInt()
            )
        ).thenReturn(-1)
        `when`(transport.clearStallAfterTransferFailure(outEndpoint, isIn = false)).thenReturn(true)

        val outcome = readCdCommand.executeWithOutcome(lba = 0, sectorCount = 1)

        verify(transport).clearStallAfterTransferFailure(outEndpoint, isIn = false)
        assertTrue(outcome is ReadCdCommand.ReadCdOutcome.Failed && !outcome.needsBotReset)
    }

    @Test
    fun `cbw out stall signals BOT reset when clear halt fails`() {
        `when`(
            transport.bulkTransfer(
                eqEndpoint(outEndpoint),
                anyBytes(),
                eq(31),
                anyInt()
            )
        ).thenReturn(-1)
        `when`(transport.clearStallAfterTransferFailure(outEndpoint, isIn = false)).thenReturn(false)

        val outcome = readCdCommand.executeWithOutcome(lba = 0, sectorCount = 1)

        verify(transport).clearStallAfterTransferFailure(outEndpoint, isIn = false)
        assertTrue(outcome is ReadCdCommand.ReadCdOutcome.Failed && outcome.needsBotReset)
    }

    @Test
    fun `data in stall clears endpoint halt and drains CSW`() {
        `when`(
            transport.bulkTransfer(
                eqEndpoint(outEndpoint),
                anyBytes(),
                eq(31),
                anyInt()
            )
        ).thenReturn(31)
        `when`(
            transport.bulkTransferFully(
                eqEndpoint(inEndpoint),
                anyBytes(),
                eq(2352),
                anyInt()
            )
        ).thenReturn(-1)
        `when`(transport.clearStallAfterTransferFailure(inEndpoint, isIn = true)).thenReturn(true)
        `when`(
            transport.bulkTransfer(
                eqEndpoint(inEndpoint),
                anyBytes(),
                eq(13),
                anyInt()
            )
        ).thenAnswer { invocation ->
            val buf = invocation.arguments[1] as ByteArray
            ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(0x53425355)
                putInt(1000)
                putInt(2352)
                put(0x01.toByte())
            }
            13
        }

        val outcome = readCdCommand.executeWithOutcome(lba = 0, sectorCount = 1)

        verify(transport).clearStallAfterTransferFailure(inEndpoint, isIn = true)
        assertTrue(outcome is ReadCdCommand.ReadCdOutcome.Failed && !outcome.needsBotReset)
    }

    @Test
    fun `csw in stall clears endpoint halt and recovers on CSW retry`() {
        `when`(
            transport.bulkTransfer(
                eqEndpoint(outEndpoint),
                anyBytes(),
                eq(31),
                anyInt()
            )
        ).thenReturn(31)
        `when`(
            transport.bulkTransferFully(
                eqEndpoint(inEndpoint),
                anyBytes(),
                eq(2352),
                anyInt()
            )
        ).thenAnswer { invocation ->
            val buf = invocation.arguments[1] as ByteArray
            buf.fill(0x2A, 0, 2352)
            2352
        }
        var cswCalls = 0
        `when`(
            transport.bulkTransfer(
                eqEndpoint(inEndpoint),
                anyBytes(),
                eq(13),
                anyInt()
            )
        ).thenAnswer { invocation ->
            cswCalls++
            if (cswCalls == 1) {
                -1
            } else {
                val buf = invocation.arguments[1] as ByteArray
                ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN).apply {
                    putInt(0x53425355)
                    putInt(1000)
                    putInt(0)
                    put(0x00.toByte())
                }
                13
            }
        }
        `when`(transport.clearStallAfterTransferFailure(inEndpoint, isIn = true)).thenReturn(true)

        val outcome = readCdCommand.executeWithOutcome(lba = 0, sectorCount = 1)

        verify(transport).clearStallAfterTransferFailure(inEndpoint, isIn = true)
        assertTrue(outcome is ReadCdCommand.ReadCdOutcome.Success)
    }

    @Test
    fun `csw phase error 0x02 signals BOT reset`() {
        `when`(
            transport.bulkTransfer(
                any(UsbEndpoint::class.java) ?: inEndpoint,
                anyBytes(),
                anyInt(),
                anyInt()
            )
        ).thenAnswer { invocation ->
            val length = invocation.arguments[2] as Int
            val buf = invocation.arguments[1] as ByteArray
            if (length == 13) {
                ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN).apply {
                    putInt(0x53425355)
                    putInt(1000)
                    putInt(0)
                    put(0x02.toByte())
                }
                13
            } else {
                length
            }
        }
        `when`(
            transport.bulkTransferFully(
                any(UsbEndpoint::class.java) ?: inEndpoint,
                anyBytes(),
                anyInt(),
                anyInt()
            )
        ).thenReturn(2352)

        val outcome = readCdCommand.executeWithOutcome(lba = 0, sectorCount = 1)
        assertTrue(outcome is ReadCdCommand.ReadCdOutcome.Failed && outcome.needsBotReset)
    }

    @Test
    fun `csw invalid signature signals BOT reset`() {
        `when`(
            transport.bulkTransfer(
                any(UsbEndpoint::class.java) ?: inEndpoint,
                anyBytes(),
                anyInt(),
                anyInt()
            )
        ).thenAnswer { invocation ->
            val length = invocation.arguments[2] as Int
            val buf = invocation.arguments[1] as ByteArray
            if (length == 13) {
                ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN).apply {
                    putInt(0xDEADBEEF.toInt())
                    putInt(1000)
                    putInt(0)
                    put(0x00.toByte())
                }
                13
            } else {
                length
            }
        }
        `when`(
            transport.bulkTransferFully(
                any(UsbEndpoint::class.java) ?: inEndpoint,
                anyBytes(),
                anyInt(),
                anyInt()
            )
        ).thenReturn(2352)

        val outcome = readCdCommand.executeWithOutcome(lba = 0, sectorCount = 1)
        assertTrue(outcome is ReadCdCommand.ReadCdOutcome.Failed && outcome.needsBotReset)
    }
}
