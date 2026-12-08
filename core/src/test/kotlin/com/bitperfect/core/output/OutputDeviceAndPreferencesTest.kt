package com.bitperfect.core.output

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class OutputDeviceAndPreferencesTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("bitperfect_speaker_preferences", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @Test
    fun `output devices expose expected ids names and categories`() {
        assertEquals("this_phone", OutputDevice.ThisPhone.id)
        assertEquals("This phone", OutputDevice.ThisPhone.displayName)
        assertEquals(OutputCategory.LOCAL_AND_BLUETOOTH, OutputDevice.ThisPhone.category)

        val bt = OutputDevice.Bluetooth("AA:BB:CC:DD", "Sony WH-1000XM5", batteryPercent = 80)
        assertEquals("AA:BB:CC:DD", bt.id)
        assertEquals(OutputCategory.LOCAL_AND_BLUETOOTH, bt.category)

        val dac = OutputDevice.UsbDac(deviceId = 42, productName = "Chord Mojo 2", protocol = UacProtocol.UAC2)
        assertEquals("usb_dac_42", dac.id)
        assertEquals("Chord Mojo 2", dac.displayName)
        assertEquals(OutputCategory.USB_DAC, dac.category)

        val blankDac = OutputDevice.UsbDac(deviceId = 7, productName = "")
        assertEquals("USB DAC", blankDac.displayName)

        val wifi = OutputDevice.Upnp(udn = "wiim-1", friendlyName = "Living Room WiiM", ipAddress = "192.168.1.50")
        assertEquals("wiim-1", wifi.id)
        assertEquals("Living Room WiiM", wifi.displayName)
        assertEquals(OutputCategory.WIFI_SPEAKERS, wifi.category)
        assertTrue(wifi.supportsLinkPlay)
    }

    @Test
    fun `speaker preferences persist custom names delays and groups`() {
        val repo = SpeakerPreferencesRepository(context)
        val speaker = OutputDevice.Upnp(udn = "wiim-1", friendlyName = "WiiM Pro", ipAddress = "192.168.1.50")

        assertEquals("WiiM Pro", repo.resolveDisplayName(speaker))
        assertEquals(0, repo.getAudioDelayMs(speaker.id))

        repo.setCustomName(speaker.id, "  Studio Monitor  ")
        repo.setAudioDelayMs(speaker.id, 120)
        repo.setPreferredGroupId(speaker.id, "downstairs")

        assertEquals("Studio Monitor", repo.resolveDisplayName(speaker))
        assertEquals(120, repo.getAudioDelayMs(speaker.id))
        assertEquals("downstairs", repo.getPreferences(speaker.id).preferredGroupId)

        // New instance reads persisted preferences
        val reloaded = SpeakerPreferencesRepository(context)
        assertEquals("Studio Monitor", reloaded.resolveDisplayName(speaker))
        assertEquals(120, reloaded.getAudioDelayMs(speaker.id))
        assertEquals("downstairs", reloaded.getPreferences(speaker.id).preferredGroupId)
    }

    @Test
    fun `speaker delay clamps to bounds and reset clears entry`() {
        val repo = SpeakerPreferencesRepository(context)
        repo.setAudioDelayMs("dac_1", 1200)
        assertEquals(SpeakerPreferencesRepository.MAX_AUDIO_DELAY_MS, repo.getAudioDelayMs("dac_1"))

        repo.setAudioDelayMs("dac_1", -999)
        assertEquals(SpeakerPreferencesRepository.MIN_AUDIO_DELAY_MS, repo.getAudioDelayMs("dac_1"))

        repo.setCustomName("dac_1", "Desktop DAC")
        repo.resetDevicePreferences("dac_1")

        assertNull(repo.getPreferences("dac_1").customName)
        assertEquals(0, repo.getAudioDelayMs("dac_1"))
        assertFalse(repo.preferences.value.containsKey("dac_1"))
    }
}
