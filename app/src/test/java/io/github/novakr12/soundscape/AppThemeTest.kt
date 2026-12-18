package io.github.novakr12.soundscape

import android.content.res.Configuration
import androidx.appcompat.app.AppCompatDelegate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppThemeTest {
    @Test
    fun normalizesThemeChoices() {
        assertEquals(AppTheme.LIGHT, AppTheme.normalize("light"))
        assertEquals(AppTheme.LIGHT, AppTheme.normalize(" LIGHT "))
        assertEquals(AppTheme.DARK, AppTheme.normalize("dark"))
        assertEquals(AppTheme.DARK, AppTheme.normalize(" Dark "))
        assertEquals(AppTheme.SYSTEM, AppTheme.normalize("system"))
        assertEquals(AppTheme.SYSTEM, AppTheme.normalize(null))
        assertEquals(AppTheme.SYSTEM, AppTheme.normalize("sepia"))
    }

    @Test
    fun mapsThemeChoicesToNightModes() {
        assertEquals(AppCompatDelegate.MODE_NIGHT_NO, AppTheme.nightMode("light"))
        assertEquals(AppCompatDelegate.MODE_NIGHT_YES, AppTheme.nightMode("dark"))
        assertEquals(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM, AppTheme.nightMode("system"))
        assertEquals(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM, AppTheme.nightMode(null))
        assertEquals(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM, AppTheme.nightMode("other"))
    }

    @Test
    fun resolvesDarkModeRespectingExplicitThemeOverride() {
        assertTrue(AppTheme.isDarkFor("dark", Configuration.UI_MODE_NIGHT_NO))
        assertFalse(AppTheme.isDarkFor("light", Configuration.UI_MODE_NIGHT_YES))
        assertTrue(AppTheme.isDarkFor("system", Configuration.UI_MODE_NIGHT_YES))
        assertFalse(AppTheme.isDarkFor("system", Configuration.UI_MODE_NIGHT_NO))
    }
}
