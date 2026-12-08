package com.bitperfect.app.output

import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class UpnpManagerTest {

    @Test
    fun `mergeDeviceJson combines LinkPlay metadata cleanly`() {
        val playerStatus = JSONObject().apply {
            put("DeviceName", "Fallback Name")
            put("uuid", "uuid-player-1")
        }
        val status = JSONObject().apply {
            put("DeviceName", "Living Room WiiM")
            put("hardware", "WiiM Pro Plus")
        }

        val device = UpnpManager.mergeDeviceJson(
            ip = "192.168.1.45",
            baseUrl = "https://192.168.1.45:443",
            playerStatusJson = playerStatus,
            statusJson = status
        )

        assertNotNull(device)
        assertEquals("Living Room WiiM", device!!.friendlyName)
        assertEquals("uuid-player-1", device.udn)
        assertEquals("WiiM Pro Plus", device.modelName)
        assertEquals("https://192.168.1.45:443", device.baseUrl)
        assertTrue(device.supportsLinkPlay)
    }

    @Test
    fun `mergeDeviceJson returns null when both payloads null`() {
        assertNull(UpnpManager.mergeDeviceJson("192.168.1.45", "http://192.168.1.45", null, null))
    }

    @Test
    fun `mergeDeviceJson preserves AVTransport control URLs from UPnP fallback XML`() {
        val fallback = com.bitperfect.core.output.OutputDevice.Upnp(
            udn = "xml-udn",
            friendlyName = "XML Name",
            ipAddress = "192.168.1.60",
            baseUrl = "http://192.168.1.60:49152",
            avTransportControlUrl = "http://192.168.1.60:49152/upnp/control/AVTransport1",
            renderingControlUrl = "http://192.168.1.60:49152/upnp/control/RenderingControl1",
            modelName = "WiiM Amp",
            supportsLinkPlay = false
        )
        val merged = UpnpManager.mergeDeviceJson(
            ip = "192.168.1.60",
            baseUrl = "https://192.168.1.60:443",
            playerStatusJson = JSONObject().put("DeviceName", "Living Room"),
            statusJson = null,
            upnpFallback = fallback
        )!!

        assertEquals("http://192.168.1.60:49152/upnp/control/AVTransport1", merged.avTransportControlUrl)
        assertEquals("http://192.168.1.60:49152/upnp/control/RenderingControl1", merged.renderingControlUrl)
        assertEquals("xml-udn", merged.udn)
        assertEquals("WiiM Amp", merged.modelName)
    }

    @Test
    fun `parseUpnpDescriptionXml extracts AVTransport and RenderingControl endpoints`() {
        val xml = """
            <?xml version="1.0"?>
            <root xmlns="urn:schemas-upnp-org:device-1-0">
              <device>
                <friendlyName>KEF LSX II</friendlyName>
                <modelName>LSX II</modelName>
                <UDN>uuid:kef-12345</UDN>
                <serviceList>
                  <service>
                    <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
                    <controlURL>/upnp/AVTransport/control</controlURL>
                  </service>
                  <service>
                    <serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType>
                    <controlURL>upnp/RenderingControl/control</controlURL>
                  </service>
                </serviceList>
              </device>
            </root>
        """.trimIndent()

        val parsed = UpnpManager.parseUpnpDescriptionXml("http://192.168.1.88:8080/description.xml", xml)

        assertNotNull(parsed)
        assertEquals("kef-12345", parsed!!.udn)
        assertEquals("KEF LSX II", parsed.friendlyName)
        assertEquals("LSX II", parsed.modelName)
        assertEquals("192.168.1.88", parsed.ipAddress)
        assertEquals("http://192.168.1.88:8080/upnp/AVTransport/control", parsed.avTransportControlUrl)
        assertEquals("http://192.168.1.88:8080/upnp/RenderingControl/control", parsed.renderingControlUrl)
        assertFalse(parsed.supportsLinkPlay)
    }

    @Test
    fun `extractLocationHeader parses case-insensitive SSDP LOCATION`() {
        val ssdp = "HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=1800\r\nlocation: http://10.0.0.12:49152/description.xml\r\nST: upnp:rootdevice\r\n"
        assertEquals("http://10.0.0.12:49152/description.xml", UpnpManager.extractLocationHeader(ssdp))
    }

    @Test
    fun `removeDevice removes matching speaker from discovered flow`() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val speaker = UpnpManager.mergeDeviceJson(
            ip = "192.168.1.50",
            baseUrl = "https://192.168.1.50:443",
            playerStatusJson = JSONObject().put("uuid", "dev-1").put("DeviceName", "Bedroom"),
            statusJson = null
        )!!
        val testIoDispatcher = kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)
        val manager = object : UpnpManager(context, backgroundScope, testIoDispatcher) {
            override suspend fun discoverDevices() = listOf(speaker)
        }
        manager.start()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(speaker), manager.devices.value)

        manager.removeDevice("dev-1")
        assertTrue(manager.devices.value.isEmpty())
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
    }
}
