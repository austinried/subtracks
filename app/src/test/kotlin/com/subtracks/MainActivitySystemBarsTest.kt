package com.subtracks

import androidx.core.view.WindowCompat
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class MainActivitySystemBarsTest {
    @Test
    @Config(qualifiers = "notnight")
    fun systemBarIconsStayLightOnTheDarkThemeWhenTheSystemIsInLightMode() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).create().get()
        val insets = WindowCompat.getInsetsController(activity.window, activity.window.decorView)

        assertFalse(insets.isAppearanceLightStatusBars)
        assertFalse(insets.isAppearanceLightNavigationBars)
    }
}
