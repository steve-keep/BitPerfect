package com.bitperfect.app.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(AndroidJUnit4::class)
@Config(manifest=Config.NONE)
class UsbReadSessionTest {

    private val fakeSector = ByteArray(2352) { it.toByte() }

    @Test
    fun `readWithRetry returns data on first success`() {
        var calls = 0
        val result = readWithRetry(
            execute     = { _, _ -> calls++; fakeSector },
            isDiscReady = { true },
            lba = 1, sectorCount = 1
        )
        assertEquals(fakeSector, result)
        assertEquals(1, calls)
    }

    @Test
    fun `readWithRetry retries on null and returns data on second attempt`() {
        var calls = 0
        val result = readWithRetry(
            execute     = { _, _ -> calls++; if (calls < 2) null else fakeSector },
            isDiscReady = { true },
            lba = 1, sectorCount = 1
        )
        assertEquals(fakeSector, result)
        assertEquals(2, calls)
    }

    @Test
    fun `readWithRetry returns null after maxRetries all fail`() {
        var calls = 0
        val result = readWithRetry(
            execute     = { _, _ -> calls++; null },
            isDiscReady = { true },
            lba = 1, sectorCount = 1,
            maxRetries  = 3
        )
        assertNull(result)
        assertEquals(3, calls)
    }

    @Test
    fun `readWithRetry returns null immediately when drive becomes unready`() {
        var calls = 0
        val result = readWithRetry(
            execute     = { _, _ -> calls++; null },
            isDiscReady = { false },   // drive not ready from the start
            lba = 1, sectorCount = 1
        )
        assertNull(result)
        assertEquals(1, calls)   // first attempt fires, then isDiscReady() → false → stop
    }

    @Test
    fun `readWithRetry passes lba and sectorCount through to execute`() {
        var capturedLba = -1
        var capturedCount = -1
        readWithRetry(
            execute     = { lba, count -> capturedLba = lba; capturedCount = count; fakeSector },
            isDiscReady = { true },
            lba = 42, sectorCount = 8
        )
        assertEquals(42, capturedLba)
        assertEquals(8, capturedCount)
    }

    @Test
    fun `readSectors recovers from transient CBW out stall via CLEAR_FEATURE without BOT reset`() {
        val transport = VirtualCdTransport(VirtualDiscPreset.QUICK_TEST_DISC)
        transport.injectBulkOutStall(count = 1, persistent = false)

        val session = UsbReadSession.createForTest(transport)
        val data = session.readSectors(lba = 150, sectorCount = 2)

        assertNotNull(data)
        assertEquals(2 * 2352, data!!.size)
        assertEquals(1, transport.clearOutHaltCount)
        assertEquals(0, transport.resetRecoveryCount)
        assertFalse(transport.outEndpointHalted)
    }

    @Test
    fun `readSectors executes full BOT reset + TUR + REQUEST SENSE when CBW halt clear fails`() {
        val transport = VirtualCdTransport(VirtualDiscPreset.QUICK_TEST_DISC)
        transport.injectBulkOutStall(count = 1, persistent = true)

        val session = UsbReadSession.createForTest(transport)
        val data = session.readSectors(lba = 150, sectorCount = 2)

        assertNotNull(data)
        assertEquals(2 * 2352, data!!.size)
        assertEquals(1, transport.clearOutHaltCount)
        assertEquals(1, transport.resetRecoveryCount)
        assertEquals(1, transport.turCommandCount)
        assertEquals(1, transport.requestSenseCommandCount)
        assertFalse(transport.unitAttentionPending)
        assertEquals(1, transport.readCdCommandCount)
    }

    @Test
    fun `readSectors clears Bulk-In halt and drains CSW after transient data-in stall`() {
        val transport = VirtualCdTransport(VirtualDiscPreset.QUICK_TEST_DISC)
        transport.injectDataInStall(count = 1, persistent = false, cswStatusAfterClear = 0x01)

        val session = UsbReadSession.createForTest(transport)
        val data = session.readSectors(lba = 150, sectorCount = 2)

        assertNotNull(data)
        assertEquals(2 * 2352, data!!.size)
        assertEquals(1, transport.clearInHaltCount)
        assertEquals(0, transport.resetRecoveryCount)
        assertEquals(2, transport.readCdCommandCount)
    }

    @Test
    fun `readSectors recovers from transient CSW stall on retry within single READ CD`() {
        val transport = VirtualCdTransport(VirtualDiscPreset.QUICK_TEST_DISC)
        transport.injectCswInStall(count = 1, persistent = false)

        val session = UsbReadSession.createForTest(transport)
        val data = session.readSectors(lba = 150, sectorCount = 2)

        assertNotNull(data)
        assertEquals(2 * 2352, data!!.size)
        assertEquals(1, transport.clearInHaltCount)
        assertEquals(0, transport.resetRecoveryCount)
        assertEquals(1, transport.readCdCommandCount)
    }

    @Test
    fun `readSectors executes full BOT reset on CSW phase error 0x02 before retrying`() {
        val transport = VirtualCdTransport(VirtualDiscPreset.QUICK_TEST_DISC)
        transport.injectCswPhaseError(count = 1)

        val session = UsbReadSession.createForTest(transport)
        val data = session.readSectors(lba = 150, sectorCount = 1)

        assertNotNull(data)
        assertEquals(2352, data!!.size)
        assertEquals(1, transport.resetRecoveryCount)
        assertEquals(1, transport.turCommandCount)
        assertEquals(1, transport.requestSenseCommandCount)
        assertFalse(transport.unitAttentionPending)
        assertEquals(2, transport.readCdCommandCount)
    }

    @Test
    fun `readSectors executes full BOT reset on CSW tag mismatch before retrying`() {
        val transport = VirtualCdTransport(VirtualDiscPreset.QUICK_TEST_DISC)
        transport.injectCswTagMismatch(badTag = 999999)

        val session = UsbReadSession.createForTest(transport)
        val data = session.readSectors(lba = 150, sectorCount = 1)

        assertNotNull(data)
        assertEquals(2352, data!!.size)
        assertEquals(1, transport.resetRecoveryCount)
        assertEquals(1, transport.turCommandCount)
        assertEquals(1, transport.requestSenseCommandCount)
        assertFalse(transport.unitAttentionPending)
    }

    @Test
    fun `readSectors executes full BOT reset on CSW signature mismatch before retrying`() {
        val transport = VirtualCdTransport(VirtualDiscPreset.QUICK_TEST_DISC)
        transport.injectCswSignatureMismatch(badSignature = 0x0BADC0DE)

        val session = UsbReadSession.createForTest(transport)
        val data = session.readSectors(lba = 150, sectorCount = 1)

        assertNotNull(data)
        assertEquals(2352, data!!.size)
        assertEquals(1, transport.resetRecoveryCount)
        assertEquals(1, transport.turCommandCount)
        assertEquals(1, transport.requestSenseCommandCount)
        assertFalse(transport.unitAttentionPending)
    }

    @Test
    fun `DefaultUsbTransport BOT reset sends 0x21 reset, clears In and Out halts, then issues TUR and REQUEST SENSE before retrying READ CD`() {
        val connection = mock(UsbDeviceConnection::class.java)
        val outEp = mock(UsbEndpoint::class.java).apply {
            `when`(address).thenReturn(0x02)
            `when`(direction).thenReturn(UsbConstants.USB_DIR_OUT)
        }
        val inEp = mock(UsbEndpoint::class.java).apply {
            `when`(address).thenReturn(0x81)
            `when`(direction).thenReturn(UsbConstants.USB_DIR_IN)
        }

        val transport = DefaultUsbTransport(
            connection = connection,
            interfaceNumber = 2,
            outEndpoint = outEp,
            inEndpoint = inEp
        )
        val session = UsbReadSession.createForTest(transport, outEp, inEp)

        val observedOpcodes = mutableListOf<Int>()
        var lastTag = 0
        var lastOpcode = 0
        var readCdAttempt = 0
        var expectSenseData = false

        `when`(
            connection.controlTransfer(
                anyInt(), anyInt(), anyInt(), anyInt(), eq(null), anyInt(), anyInt()
            )
        ).thenReturn(0)

        `when`(
            connection.bulkTransfer(
                eq(outEp),
                any(ByteArray::class.java) ?: ByteArray(0),
                anyInt(),
                anyInt()
            )
        ).thenAnswer { inv ->
            val buf = inv.arguments[1] as ByteArray
            val len = inv.arguments[2] as Int
            val bb = ByteBuffer.wrap(buf, 0, len).order(ByteOrder.LITTLE_ENDIAN)
            lastTag = bb.getInt(4)
            lastOpcode = buf[15].toInt() and 0xFF
            observedOpcodes.add(lastOpcode)
            if (lastOpcode == 0xBE) readCdAttempt++
            expectSenseData = (lastOpcode == 0x03)
            len
        }

        `when`(
            connection.bulkTransfer(
                eq(inEp),
                any(ByteArray::class.java) ?: ByteArray(0),
                anyInt(),
                anyInt(),
                anyInt()
            )
        ).thenAnswer { inv ->
            val buf = inv.arguments[1] as ByteArray
            val off = inv.arguments[2] as Int
            val len = inv.arguments[3] as Int
            if (expectSenseData) {
                buf.fill(0, off, off + len)
                buf[off + 2] = 0x06
                buf[off + 12] = 0x29
                expectSenseData = false
            } else {
                buf.fill(0x55, off, off + len)
            }
            len
        }

        `when`(
            connection.bulkTransfer(
                eq(inEp),
                any(ByteArray::class.java) ?: ByteArray(0),
                anyInt(),
                anyInt()
            )
        ).thenAnswer { inv ->
            val buf = inv.arguments[1] as ByteArray
            val status: Byte = if (lastOpcode == 0xBE && readCdAttempt == 1) 0x02 else 0x00
            ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(0x53425355)
                putInt(lastTag)
                putInt(0)
                put(status)
            }
            13
        }

        val data = session.readSectors(lba = 150, sectorCount = 1)
        assertNotNull(data)
        assertEquals(listOf(0xBE, 0x00, 0x03, 0xBE), observedOpcodes)

        val order = inOrder(connection)
        order.verify(connection).controlTransfer(
            0x21, 0xFF, 0, 2, null, 0, DefaultUsbTransport.CONTROL_TIMEOUT_MS
        )
        order.verify(connection).controlTransfer(
            0x02, 0x01, 0x00, 0x81, null, 0, DefaultUsbTransport.CONTROL_TIMEOUT_MS
        )
        order.verify(connection).controlTransfer(
            0x02, 0x01, 0x00, 0x02, null, 0, DefaultUsbTransport.CONTROL_TIMEOUT_MS
        )
    }

    @Test
    fun `probeC2Capability detects normal vs unsupported vs erratic C2 reporting`() {
        val normalTransport = VirtualCdTransport(VirtualDiscPreset.QUICK_TEST_DISC)
        val normalSession = UsbReadSession.createForTest(normalTransport)
        assertEquals(true, normalSession.probeC2Capability(150))

        val unsupportedTransport = VirtualCdTransport(VirtualDiscPreset.QUICK_TEST_DISC).apply {
            modeSenseReportsC2 = false
        }
        assertEquals(false, UsbReadSession.createForTest(unsupportedTransport).probeC2Capability(150))

        val erraticTransport = VirtualCdTransport(VirtualDiscPreset.QUICK_TEST_DISC).apply {
            c2SimulationMode = VirtualCdTransport.C2SimulationMode.ERRATIC
        }
        assertEquals(false, UsbReadSession.createForTest(erraticTransport).probeC2Capability(150))
    }

    @Test
    fun `readSectorsWithC2 surfaces injected C2 error flags and SCSI sense errors`() {
        val transport = VirtualCdTransport(VirtualDiscPreset.QUICK_TEST_DISC)
        transport.injectC2ErrorAtLba(151)
        transport.injectSenseErrorAtLba(160, senseKey = 0x03, asc = 0x11, ascq = 0x05, count = 1)
        val session = UsbReadSession.createForTest(transport)

        val clean = session.readSectorsWithC2(150, 1)
        assertNotNull(clean?.pcm)
        assertFalse(clean!!.c2ErrorDetected)

        val c2Err = session.readSectorsWithC2(151, 2)
        assertNotNull(c2Err?.pcm)
        assertTrue(c2Err!!.c2ErrorDetected)

        val senseErrRead = session.readSectorsWithC2(160, 1)
        assertNotNull(senseErrRead?.pcm)
        assertNotNull(senseErrRead?.scsiSenseError)
        assertEquals(0x03, senseErrRead!!.scsiSenseError!!.senseKey)
        assertEquals(0x11, senseErrRead.scsiSenseError!!.asc)
    }

    @Test
    fun `probeOptimalReadSize identifies max reliable sector count`() {
        val transport = VirtualCdTransport(VirtualDiscPreset.QUICK_TEST_DISC)
        val session = UsbReadSession.createForTest(transport)
        val profile = session.probeOptimalReadSize(probeLba = 150, maxLbaExclusive = 300)

        assertNotNull(profile)
        assertEquals(64, profile!!.maxReliableReadSize)
        assertEquals(64, profile.preferredReadSize)
    }
}
