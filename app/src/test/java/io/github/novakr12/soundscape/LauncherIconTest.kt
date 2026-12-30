package io.github.novakr12.soundscape

import org.junit.Assert.assertEquals
import org.junit.Test

class LauncherIconTest {
    @Test
    fun picksTheNearestPresetIcon() {
        assertEquals("MainActivity", LauncherIcon.nearest(null))
        assertEquals("MainActivity", LauncherIcon.nearest("green"))
        assertEquals("MainActivity", LauncherIcon.nearest("#1db954"))
        assertEquals("IconPurple", LauncherIcon.nearest("#8B5CF6"))
        assertEquals("IconBlue", LauncherIcon.nearest("#2563eb"))
        assertEquals("IconRed", LauncherIcon.nearest("#cc0000"))
        assertEquals("IconYellow", LauncherIcon.nearest("#ffd700"))
    }

    @Test
    fun defersIconSwapsUntilThePendingAccentIsConsumed() {
        val nothing: Pair<Boolean, String?> = false to null
        LauncherIcon.consumePending()
        assertEquals(nothing, LauncherIcon.consumePending())
        LauncherIcon.schedule("#8B5CF6")
        LauncherIcon.schedule("#3B82F6")
        assertEquals(true to "#3B82F6", LauncherIcon.consumePending())
        assertEquals(nothing, LauncherIcon.consumePending())
        LauncherIcon.schedule(null)
        assertEquals(true to null, LauncherIcon.consumePending())
    }
}
