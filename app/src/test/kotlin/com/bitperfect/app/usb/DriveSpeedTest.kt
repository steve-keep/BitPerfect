package com.bitperfect.app.usb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DriveSpeedTest {

    @Test
    fun `drive speed constants match MMC-6 values and labels`() {
        assertEquals(0xFFFF, DriveSpeed.SPEED_MAX.kbps)
        assertEquals("max", DriveSpeed.SPEED_MAX.label)

        assertEquals(2822, DriveSpeed.SPEED_16X.kbps)
        assertEquals("16x", DriveSpeed.SPEED_16X.label)

        assertEquals(1411, DriveSpeed.SPEED_8X.kbps)
        assertEquals("8x", DriveSpeed.SPEED_8X.label)

        assertEquals(705, DriveSpeed.SPEED_4X.kbps)
        assertEquals("4x", DriveSpeed.SPEED_4X.label)

        assertEquals(352, DriveSpeed.SPEED_2X.kbps)
        assertEquals("2x", DriveSpeed.SPEED_2X.label)
    }

    @Test
    fun `nextSlowerOrNull steps down smoothly across speed ladder`() {
        assertEquals(DriveSpeed.SPEED_8X, DriveSpeed.SPEED_MAX.nextSlowerOrNull())
        assertEquals(DriveSpeed.SPEED_8X, DriveSpeed.SPEED_16X.nextSlowerOrNull())
        assertEquals(DriveSpeed.SPEED_4X, DriveSpeed.SPEED_8X.nextSlowerOrNull())
        assertEquals(DriveSpeed.SPEED_2X, DriveSpeed.SPEED_4X.nextSlowerOrNull())
        assertNull(DriveSpeed.SPEED_2X.nextSlowerOrNull())
    }

    @Test
    fun `setCdSpeedCommand sends 0xFFFF for SPEED_MAX on virtual transport`() {
        val transport = VirtualCdTransport(VirtualDiscPreset.QUICK_TEST_DISC)
        val ok = SetCdSpeedCommand(transport, null, null).execute(DriveSpeed.SPEED_MAX)
        assertTrue(ok)
        assertEquals(0xFFFF, transport.requestedSpeedKbps)
    }
}
