package com.bitperfect.app.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import com.bitperfect.core.output.UacProtocol
import com.bitperfect.core.output.UsbDacState
import com.bitperfect.core.utils.AppLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Monitors USB Audio Class (UAC1/UAC2) DAC devices independently from optical CD drives.
 */
class UsbAudioDacDetector(private val context: Context) {

    companion object {
        private const val TAG = "UsbAudioDacDetector"
        const val ACTION_USB_DAC_PERMISSION = "com.bitperfect.USB_DAC_PERMISSION"
        private const val USB_SUBCLASS_AUDIO_STREAMING = 0x02
        private const val USB_PROTOCOL_UAC2 = 0x20
        private const val USB_PROTOCOL_UAC1 = 0x00

        internal fun detectAudioClass(device: UsbDevice): UacProtocol? {
            var foundUac1 = false
            for (i in 0 until device.interfaceCount) {
                val iface = device.getInterface(i)
                if (iface.interfaceClass == UsbConstants.USB_CLASS_AUDIO &&
                    iface.interfaceSubclass == USB_SUBCLASS_AUDIO_STREAMING
                ) {
                    if (iface.interfaceProtocol == USB_PROTOCOL_UAC2) {
                        return UacProtocol.UAC2
                    }
                    if (iface.interfaceProtocol == USB_PROTOCOL_UAC1) {
                        foundUac1 = true
                    }
                }
            }
            return if (foundUac1) UacProtocol.UAC1 else null
        }

        internal fun resolveProductName(device: UsbDevice): String {
            return device.productName?.trim()?.takeIf { it.isNotEmpty() }
                ?: device.manufacturerName?.trim()?.takeIf { it.isNotEmpty() }?.let { "$it USB DAC" }
                ?: "USB DAC"
        }
    }

    private val usbManager: UsbManager? =
        context.getSystemService(Context.USB_SERVICE) as? UsbManager

    private val _state = MutableStateFlow<UsbDacState>(UsbDacState.Absent)
    val state: StateFlow<UsbDacState> = _state.asStateFlow()

    @Volatile
    private var receiverRegistered = false

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            val device: UsbDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            }

            when (action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    if (device != null && detectAudioClass(device) != null) {
                        checkAndRequestPermission(device)
                    } else {
                        scanForDevices()
                    }
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    if (device == null || matchesActiveDevice(device)) {
                        scanForDevices()
                    }
                }
                ACTION_USB_DAC_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    if (device != null && detectAudioClass(device) != null) {
                        if (granted) {
                            emitConnected(device)
                        } else {
                            AppLogger.w(TAG, "USB DAC permission denied for ${resolveProductName(device)}")
                            _state.value = UsbDacState.Absent
                        }
                    } else {
                        scanForDevices()
                    }
                }
            }
        }
    }

    init {
        registerReceiver()
        scanForDevices()
    }

    private fun registerReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(ACTION_USB_DAC_PERMISSION)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                context.registerReceiver(usbReceiver, filter)
            }
            receiverRegistered = true
        } catch (e: Exception) {
            AppLogger.w(TAG, "Failed to register USB DAC receiver: ${e.message}")
        }
    }

    fun scanForDevices() {
        val manager = usbManager ?: run {
            _state.value = UsbDacState.Absent
            return
        }
        val audioDevice = try {
            manager.deviceList.values.firstOrNull { detectAudioClass(it) != null }
        } catch (e: Exception) {
            AppLogger.w(TAG, "USB scan error: ${e.message}")
            null
        }
        if (audioDevice == null) {
            _state.value = UsbDacState.Absent
            return
        }
        if (manager.hasPermission(audioDevice)) {
            emitConnected(audioDevice)
        } else {
            val current = _state.value
            if (current !is UsbDacState.PermissionPending || current.deviceId != audioDevice.deviceId) {
                checkAndRequestPermission(audioDevice)
            }
        }
    }

    fun onDeviceAttached(device: UsbDevice) {
        if (detectAudioClass(device) != null) {
            checkAndRequestPermission(device)
        }
    }

    fun requestPermissionIfPending() {
        val manager = usbManager ?: return
        val audioDevice = try {
            manager.deviceList.values.firstOrNull { detectAudioClass(it) != null }
        } catch (_: Exception) {
            null
        } ?: return

        if (manager.hasPermission(audioDevice)) {
            emitConnected(audioDevice)
        } else {
            checkAndRequestPermission(audioDevice)
        }
    }

    private fun checkAndRequestPermission(device: UsbDevice) {
        val manager = usbManager ?: return
        if (manager.hasPermission(device)) {
            emitConnected(device)
            return
        }
        val name = resolveProductName(device)
        _state.value = UsbDacState.PermissionPending(
            deviceId = device.deviceId,
            productName = name
        )
        try {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val permissionIntent = PendingIntent.getBroadcast(
                context,
                device.deviceId,
                Intent(ACTION_USB_DAC_PERMISSION).setPackage(context.packageName),
                flags
            )
            manager.requestPermission(device, permissionIntent)
        } catch (e: Exception) {
            AppLogger.w(TAG, "Failed to request USB DAC permission: ${e.message}")
        }
    }

    private fun emitConnected(device: UsbDevice) {
        val protocol = detectAudioClass(device) ?: return
        _state.value = UsbDacState.Connected(
            deviceId = device.deviceId,
            productName = resolveProductName(device),
            vendorName = device.manufacturerName?.trim().orEmpty(),
            protocol = protocol,
            deviceName = device.deviceName
        )
    }

    private fun matchesActiveDevice(device: UsbDevice): Boolean {
        return when (val current = _state.value) {
            is UsbDacState.Connected -> current.deviceId == device.deviceId
            is UsbDacState.PermissionPending -> current.deviceId == device.deviceId
            UsbDacState.Absent -> false
        }
    }

    fun destroy() {
        if (receiverRegistered) {
            try {
                context.unregisterReceiver(usbReceiver)
            } catch (_: Exception) {
            }
            receiverRegistered = false
        }
    }
}
