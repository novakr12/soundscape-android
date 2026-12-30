package io.github.novakr12.soundscape

import android.app.Activity
import android.os.Build
import android.view.View
import androidx.core.view.WindowCompat

internal fun Activity.matchBarsToTheme() {
    val dark = AppTheme.isDark(this)
    val page = AppAccent.currentPageColor(this)
    window.decorView.setBackgroundColor(page)
    findViewById<View?>(android.R.id.content)?.setBackgroundColor(page)
    colorSystemBars(page)
    WindowCompat.getInsetsController(window, window.decorView).apply {
        isAppearanceLightStatusBars = !dark
        isAppearanceLightNavigationBars = !dark
    }
}

@Suppress("DEPRECATION")
private fun Activity.colorSystemBars(page: Int) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
        window.statusBarColor = page
        window.navigationBarColor = page
    }
}
