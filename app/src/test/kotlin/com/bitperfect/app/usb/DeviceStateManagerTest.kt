package com.bitperfect.app.usb

import android.hardware.usb.UsbDevice
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify

class DeviceStateManagerTest {

    private var originalDetector: UsbDriveDetector? = null
    private lateinit var mockDetector: UsbDriveDetector

    @Before
    fun setUp() {
        val field = DeviceStateManager::class.java.getDeclaredField("usbDriveDetector")
        field.isAccessible = true
        originalDetector = field.get(DeviceStateManager) as? UsbDriveDetector
        mockDetector = mock(UsbDriveDetector::class.java)
        field.set(DeviceStateManager, mockDetector)
    }

    @After
    fun tearDown() {
        val field = DeviceStateManager::class.java.getDeclaredField("usbDriveDetector")
        field.isAccessible = true
        field.set(DeviceStateManager, originalDetector)
    }

    @Test
    fun `onDeviceAttached delegates to usbDriveDetector when device is provided`() {
        val device = mock(UsbDevice::class.java)
        DeviceStateManager.onDeviceAttached(device)
        verify(mockDetector).onDeviceAttached(device)
    }

    @Test
    fun `onDeviceAttached falls back to rescanIfNeeded when device is null`() {
        DeviceStateManager.onDeviceAttached(null)
        verify(mockDetector).rescanIfNeeded()
    }

    @Test
    fun `rescanIfNeeded delegates to usbDriveDetector`() {
        DeviceStateManager.rescanIfNeeded()
        verify(mockDetector).rescanIfNeeded()
    }
}
