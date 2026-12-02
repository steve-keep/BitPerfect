package com.bitperfect.app

import android.Manifest
import android.content.ContentResolver
import android.content.Context
import android.content.UriPermission
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import com.bitperfect.core.utils.SettingsManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StartupStateHelperTest {

    @Test
    fun `buildMissingStartupPermissions returns both audio and notification permissions on API 33+ when ungranted`() {
        val context = RuntimeEnvironment.getApplication()
        val missing = buildMissingStartupPermissions(context, Build.VERSION_CODES.TIRAMISU)

        assertEquals(
            listOf(Manifest.permission.READ_MEDIA_AUDIO, Manifest.permission.POST_NOTIFICATIONS),
            missing
        )
    }

    @Test
    fun `buildMissingStartupPermissions returns only legacy storage permission below API 33`() {
        val context = RuntimeEnvironment.getApplication()
        val missing = buildMissingStartupPermissions(context, Build.VERSION_CODES.S)

        assertEquals(listOf(Manifest.permission.READ_EXTERNAL_STORAGE), missing)
    }

    @Test
    fun `buildMissingStartupPermissions omits granted permissions`() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_AUDIO)

        val missing = buildMissingStartupPermissions(app, Build.VERSION_CODES.UPSIDE_DOWN_CAKE)

        assertEquals(listOf(Manifest.permission.POST_NOTIFICATIONS), missing)

        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertTrue(buildMissingStartupPermissions(app, Build.VERSION_CODES.UPSIDE_DOWN_CAKE).isEmpty())
    }

    @Test
    fun `clearStaleOutputFolderUriIfUnpermitted clears restored SAF URI without persisted permission`() {
        val context = RuntimeEnvironment.getApplication()
        val settingsManager = SettingsManager(context)
        val restoredUri = "content://com.android.externalstorage.documents/tree/primary%3AMusic"
        settingsManager.outputFolderUri = restoredUri

        val mockContext = mock(Context::class.java)
        val mockResolver = mock(ContentResolver::class.java)
        `when`(mockContext.contentResolver).thenReturn(mockResolver)
        `when`(mockResolver.persistedUriPermissions).thenReturn(emptyList())

        val cleared = clearStaleOutputFolderUriIfUnpermitted(mockContext, settingsManager)

        assertTrue(cleared)
        assertNull(settingsManager.outputFolderUri)
    }

    @Test
    fun `clearStaleOutputFolderUriIfUnpermitted preserves SAF URI when read permission is persisted`() {
        val context = RuntimeEnvironment.getApplication()
        val settingsManager = SettingsManager(context)
        val validUri = "content://com.android.externalstorage.documents/tree/primary%3AMusic"
        settingsManager.outputFolderUri = validUri

        val perm = mock(UriPermission::class.java)
        `when`(perm.uri).thenReturn(Uri.parse(validUri))
        `when`(perm.isReadPermission).thenReturn(true)

        val mockContext = mock(Context::class.java)
        val mockResolver = mock(ContentResolver::class.java)
        `when`(mockContext.contentResolver).thenReturn(mockResolver)
        `when`(mockResolver.persistedUriPermissions).thenReturn(listOf(perm))

        val cleared = clearStaleOutputFolderUriIfUnpermitted(mockContext, settingsManager)

        assertFalse(cleared)
        assertEquals(validUri, settingsManager.outputFolderUri)
    }
}
