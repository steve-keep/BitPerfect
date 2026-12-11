package com.bitperfect.app

import android.content.Context
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import androidx.core.content.ContextCompat
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LauncherIconResourceTest {

    @Test
    fun `adaptive launcher icons scale foreground and background identically across bounds`() {
        val context = ApplicationProvider.getApplicationContext<Context>()

        listOf(R.mipmap.ic_launcher, R.mipmap.ic_launcher_round).forEach { iconRes ->
            val drawable = ContextCompat.getDrawable(context, iconRes)
            assertTrue("Expected AdaptiveIconDrawable for $iconRes", drawable is AdaptiveIconDrawable)
            val adaptive = drawable as AdaptiveIconDrawable

            val foreground = adaptive.foreground
            val background = adaptive.background
            assertTrue(
                "Foreground should be a BitmapDrawable so it scales with setBounds rather than locking to a fixed layer size",
                foreground is BitmapDrawable
            )

            assertEquals(
                "Foreground and background intrinsic widths must match (108dp)",
                background.intrinsicWidth,
                foreground.intrinsicWidth
            )
            assertEquals(
                "Foreground and background intrinsic heights must match (108dp)",
                background.intrinsicHeight,
                foreground.intrinsicHeight
            )

            // Verify proportional scaling across resting home-screen bounds and transition bounds
            listOf(96, 144, 192, 432).forEach { size ->
                adaptive.setBounds(0, 0, size, size)
                assertEquals(
                    "Foreground and background bounds must match at size=$size",
                    background.bounds,
                    foreground.bounds
                )
            }
        }
    }

    @Test
    fun `updated launcher foreground and splash logo have opaque center and matching dark backdrop`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertEquals(0xFF08110D.toInt(), ContextCompat.getColor(context, R.color.splashscreen_background))

        val adaptive = ContextCompat.getDrawable(context, R.mipmap.ic_launcher) as AdaptiveIconDrawable
        val fgBitmap = (adaptive.foreground as BitmapDrawable).bitmap
        assertEquals("Top-left corner of adaptive foreground should be transparent", 0, android.graphics.Color.alpha(fgBitmap.getPixel(0, 0)))
        assertTrue(
            "Center of adaptive foreground should be opaque",
            android.graphics.Color.alpha(fgBitmap.getPixel(fgBitmap.width / 2, fgBitmap.height / 2)) > 200
        )

        val splashLogo = ContextCompat.getDrawable(context, R.drawable.app_logo) as BitmapDrawable
        val logoBitmap = splashLogo.bitmap
        assertEquals("Top-left corner of splash logo should be transparent", 0, android.graphics.Color.alpha(logoBitmap.getPixel(0, 0)))
        assertTrue(
            "Center of splash logo should be opaque",
            android.graphics.Color.alpha(logoBitmap.getPixel(logoBitmap.width / 2, logoBitmap.height / 2)) > 200
        )
    }
}
