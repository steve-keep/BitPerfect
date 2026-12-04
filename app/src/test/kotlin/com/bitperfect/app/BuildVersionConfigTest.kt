package com.bitperfect.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BuildVersionConfigTest {

    @Test
    fun `applicationId and monotonic versionCode stay upgrade-compatible`() {
        assertEquals("com.bitperfect.app", BuildConfig.APPLICATION_ID)
        assertTrue(
            "Expected monotonic versionCode >= 10000, was ${BuildConfig.VERSION_CODE}",
            BuildConfig.VERSION_CODE >= 10_000
        )
        assertTrue(
            "Expected versionCode < Int.MAX_VALUE, was ${BuildConfig.VERSION_CODE}",
            BuildConfig.VERSION_CODE < Int.MAX_VALUE
        )
    }
}
