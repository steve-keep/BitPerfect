package com.bitperfect.app.usb

import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import com.bitperfect.core.output.UacProtocol
import com.bitperfect.core.output.UsbDacState
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class UsbAudioDacDetectorTest {

    private fun mockUsbInterface(cls: Int, subclass: Int, protocol: Int): UsbInterface {
        return mockk {
            every { interfaceClass } returns cls
            every { interfaceSubclass } returns subclass
            every { interfaceProtocol } returns protocol
        }
    }

    private fun mockUsbDevice(
        id: Int,
        product: String?,
        manufacturer: String?,
        interfaces: List<UsbInterface>
    ): UsbDevice {
        return mockk(relaxed = true) {
            every { deviceId } returns id
            every { productName } returns product
            every { manufacturerName } returns manufacturer
            every { deviceName } returns "/dev/bus/usb/001/00$id"
            every { interfaceCount } returns interfaces.size
            interfaces.forEachIndexed { index, usbInterface ->
                every { getInterface(index) } returns usbInterface
            }
        }
    }

    @Test
    fun `detectAudioClass distinguishes UAC2 UAC1 and non-audio mass storage drives`() {
        val uac2Device = mockUsbDevice(
            1, "Chord Mojo 2", "Chord",
            listOf(
                mockUsbInterface(UsbConstants.USB_CLASS_AUDIO, 0x01, 0x20),
                mockUsbInterface(UsbConstants.USB_CLASS_AUDIO, 0x02, 0x20)
            )
        )
        assertEquals(UacProtocol.UAC2, UsbAudioDacDetector.detectAudioClass(uac2Device))

        val uac1Device = mockUsbDevice(
            2, "Legacy DAC", "FiiO",
            listOf(mockUsbInterface(UsbConstants.USB_CLASS_AUDIO, 0x02, 0x00))
        )
        assertEquals(UacProtocol.UAC1, UsbAudioDacDetector.detectAudioClass(uac1Device))

        val cdDrive = mockUsbDevice(
            3, "Pioneer Optical", "Pioneer",
            listOf(mockUsbInterface(UsbConstants.USB_CLASS_MASS_STORAGE, 0x02, 0x50))
        )
        assertNull(UsbAudioDacDetector.detectAudioClass(cdDrive))
    }

    @Test
    fun `scanForDevices transitions through PermissionPending Connected and Absent cleanly`() {
        val dac = mockUsbDevice(
            9, "iFi GO bar", "iFi",
            listOf(mockUsbInterface(UsbConstants.USB_CLASS_AUDIO, 0x02, 0x20))
        )
        val deviceMap = HashMap<String, UsbDevice>()
        val mockUsbManager = mockk<UsbManager>(relaxed = true) {
            every { deviceList } returns deviceMap
            every { hasPermission(dac) } returns false
        }
        val mockContext = mockk<Context>(relaxed = true) {
            every { getSystemService(Context.USB_SERVICE) } returns mockUsbManager
            every { packageName } returns "com.bitperfect.app"
        }

        val detector = UsbAudioDacDetector(mockContext)
        assertEquals(UsbDacState.Absent, detector.state.value)

        // Attach DAC without permission -> PermissionPending
        deviceMap["dac"] = dac
        detector.scanForDevices()
        val pending = detector.state.value
        assertTrue(pending is UsbDacState.PermissionPending)
        assertEquals("iFi GO bar", (pending as UsbDacState.PermissionPending).productName)

        // Grant permission -> Connected
        every { mockUsbManager.hasPermission(dac) } returns true
        detector.scanForDevices()
        val connected = detector.state.value
        assertTrue(connected is UsbDacState.Connected)
        assertEquals(UacProtocol.UAC2, (connected as UsbDacState.Connected).protocol)

        // Unplug DAC -> Absent
        deviceMap.clear()
        detector.scanForDevices()
        assertEquals(UsbDacState.Absent, detector.state.value)

        detector.destroy()
    }
}
