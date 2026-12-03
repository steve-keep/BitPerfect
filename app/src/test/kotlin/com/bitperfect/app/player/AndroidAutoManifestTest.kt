package com.bitperfect.app.player

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import com.bitperfect.app.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidAutoManifestTest {

    @Test
    fun `manifest declares Android Auto car metadata and audio category`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appInfo = context.packageManager.getApplicationInfo(
            context.packageName,
            PackageManager.GET_META_DATA
        )

        assertEquals(ApplicationInfo.CATEGORY_AUDIO, appInfo.category)
        val metaData = appInfo.metaData
        assertNotNull(metaData)
        assertEquals(
            R.xml.automotive_app_desc,
            metaData.getInt("com.google.android.gms.car.application")
        )
        assertEquals(
            R.drawable.ic_notification,
            metaData.getInt("androidx.car.app.TintableAttributionIcon")
        )
    }

    @Test
    fun `manifest exposes exported PlaybackService for MediaBrowserService and MediaLibraryService`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pm = context.packageManager

        val legacyMatches = pm.queryIntentServices(
            Intent("android.media.browse.MediaBrowserService"),
            PackageManager.GET_RESOLVED_FILTER
        )
        val legacyService = legacyMatches.firstOrNull {
            it.serviceInfo.name == PlaybackService::class.java.name
        }
        assertNotNull("PlaybackService must match MediaBrowserService intent", legacyService)
        assertTrue(legacyService!!.serviceInfo.exported)

        val media3Matches = pm.queryIntentServices(
            Intent("androidx.media3.session.MediaLibraryService"),
            PackageManager.GET_RESOLVED_FILTER
        )
        val media3Service = media3Matches.firstOrNull {
            it.serviceInfo.name == PlaybackService::class.java.name
        }
        assertNotNull("PlaybackService must match MediaLibraryService intent", media3Service)
        assertTrue(media3Service!!.serviceInfo.exported)
    }

    @Test
    fun `automotive_app_desc declares media capability`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val parser = context.resources.getXml(R.xml.automotive_app_desc)
        var foundMediaUses = false
        var event = parser.eventType
        while (event != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
            if (event == org.xmlpull.v1.XmlPullParser.START_TAG && parser.name == "uses") {
                if (parser.getAttributeValue(null, "name") == "media") {
                    foundMediaUses = true
                }
            }
            event = parser.next()
        }
        assertTrue("automotive_app_desc.xml must contain <uses name=\"media\" />", foundMediaUses)
    }
}
