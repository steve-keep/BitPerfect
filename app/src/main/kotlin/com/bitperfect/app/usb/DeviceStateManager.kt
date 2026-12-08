package com.bitperfect.app.usb

import android.content.Context
import android.hardware.usb.UsbEndpoint
import com.bitperfect.core.output.UsbDacState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class VirtualDriveState(
    val enabled: Boolean = false,
    val selectedPreset: VirtualDiscPreset = VirtualDiscPreset.KYUSS_BLUES_FOR_THE_RED_SUN,
    val simulateTransientJitter: Boolean = false
)

object DeviceStateManager {
    private var usbDriveDetector: UsbDriveDetector? = null
    private var usbAudioDacDetector: UsbAudioDacDetector? = null

    lateinit var driveStatus: StateFlow<DriveStatus>
        private set

    private val fallbackDacState = MutableStateFlow<UsbDacState>(UsbDacState.Absent)
    val dacState: StateFlow<UsbDacState>
        get() = usbAudioDacDetector?.state ?: fallbackDacState.asStateFlow()

    private val _virtualDriveState = MutableStateFlow(VirtualDriveState())
    val virtualDriveState: StateFlow<VirtualDriveState> = _virtualDriveState.asStateFlow()

    fun initialize(context: Context) {
        val appContext = context.applicationContext
        if (usbDriveDetector == null) {
            val detector = UsbDriveDetector(appContext)
            usbDriveDetector = detector
            driveStatus = detector.driveStatus
        }
        if (usbAudioDacDetector == null) {
            usbAudioDacDetector = UsbAudioDacDetector(appContext)
        }
    }

    fun rescan() {
        usbDriveDetector?.scanForDevices()
        usbAudioDacDetector?.scanForDevices()
    }

    fun rescanIfNeeded() {
        usbDriveDetector?.rescanIfNeeded()
        usbAudioDacDetector?.scanForDevices()
    }

    fun requestDacPermissionIfPending() {
        usbAudioDacDetector?.requestPermissionIfPending()
    }

    fun onDeviceAttached(device: android.hardware.usb.UsbDevice?) {
        if (device != null) {
            usbDriveDetector?.onDeviceAttached(device)
            usbAudioDacDetector?.onDeviceAttached(device)
        } else {
            usbDriveDetector?.rescanIfNeeded()
            usbAudioDacDetector?.scanForDevices()
        }
    }

    fun reportError(message: String) {
        usbDriveDetector?.reportError(message)
    }

    fun pausePolling() {
        usbDriveDetector?.pausePolling()
    }

    fun resumePolling() {
        usbDriveDetector?.resumePolling()
    }

    fun setVirtualDriveEnabled(enabled: Boolean) {
        val current = _virtualDriveState.value
        _virtualDriveState.value = current.copy(enabled = enabled)
        if (enabled) {
            usbDriveDetector?.attachVirtualDrive(
                preset = current.selectedPreset,
                simulateSpinUp = true,
                simulateTransientJitter = current.simulateTransientJitter
            )
        } else {
            usbDriveDetector?.detachVirtualDrive()
        }
    }

    fun selectVirtualDiscPreset(preset: VirtualDiscPreset) {
        val current = _virtualDriveState.value
        _virtualDriveState.value = current.copy(selectedPreset = preset)
        if (current.enabled) {
            usbDriveDetector?.swapVirtualDisc(preset)
        }
    }

    fun setVirtualJitterEnabled(enabled: Boolean) {
        val current = _virtualDriveState.value
        _virtualDriveState.value = current.copy(simulateTransientJitter = enabled)
        usbDriveDetector?.setVirtualJitterSimulation(enabled)
    }

    fun reloadVirtualTray() {
        if (_virtualDriveState.value.enabled) {
            usbDriveDetector?.reloadVirtualTray()
        }
    }

    fun ejectDrive(): Boolean {
        val transport = getTransport() ?: return false
        val outEndpoint = getOutEndpoint()
        val inEndpoint = getInEndpoint()
        if (transport !is VirtualEndpointlessTransport && (outEndpoint == null || inEndpoint == null)) {
            return false
        }
        usbDriveDetector?.setEjectingState()
        pausePolling()
        var result = false
        try {
            result = EjectCommand(transport, outEndpoint, inEndpoint).execute()
        } finally {
            resumePolling()
        }
        return result
    }

    fun getTransport(): UsbTransport? = usbDriveDetector?.transport
    fun getInEndpoint(): UsbEndpoint? = usbDriveDetector?.inEndpoint
    fun getOutEndpoint(): UsbEndpoint? = usbDriveDetector?.outEndpoint
}
