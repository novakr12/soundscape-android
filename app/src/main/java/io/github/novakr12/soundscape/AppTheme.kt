package io.github.novakr12.soundscape

import android.content.Context
import android.content.res.Configuration
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.edit

object AppTheme {
    const val SYSTEM = "system"
    const val LIGHT = "light"
    const val DARK = "dark"

    private const val PREFS = "soundscape_ui"
    private const val KEY = "theme"

    fun normalize(value: String?): String = when (value?.trim()?.lowercase()) {
        LIGHT -> LIGHT
        DARK -> DARK
        else -> SYSTEM
    }

    fun nightMode(value: String?): Int = when (normalize(value)) {
        LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
        DARK -> AppCompatDelegate.MODE_NIGHT_YES
        else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
    }

    fun isDarkFor(choice: String?, uiMode: Int): Boolean = when (normalize(choice)) {
        DARK -> true
        LIGHT -> false
        else -> (uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    }

    fun isDark(context: Context): Boolean = isDarkFor(saved(context), context.resources.configuration.uiMode)

    fun saved(context: Context): String {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, null)
        return normalize(raw)
    }

    fun applySaved(context: Context) {
        applyMode(saved(context))
    }

    fun apply(context: Context, value: String?) {
        val normalized = normalize(value)
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getString(KEY, null) != normalized) {
            prefs.edit { putString(KEY, normalized) }
        }
        applyMode(normalized)
    }

    private fun applyMode(normalized: String) {
        val wanted = nightMode(normalized)
        if (AppCompatDelegate.getDefaultNightMode() != wanted) {
            AppCompatDelegate.setDefaultNightMode(wanted)
        }
    }
}
