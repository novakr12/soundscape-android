package io.github.novakr12.soundscape

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppAccentTest {
    @Test
    fun normalizesAndParsesHexColors() {
        assertEquals("#3b82f6", AppAccent.normalize(" #3B82F6 "))
        assertEquals(AppAccent.DEFAULT, AppAccent.normalize(null))
        assertEquals(AppAccent.DEFAULT, AppAccent.normalize("blue"))
        assertEquals(0xFF3B82F6.toInt(), AppAccent.parseColor("#3B82F6"))
        assertEquals(AppAccent.DEFAULT_COLOR, AppAccent.parseColor("bad"))
    }

    @Test
    fun extractsVibrantOrMonochromeAmbientColorAndIgnoresTransparentPixels() {
        val transparent = IntArray(8) { 0x00FF0000 }
        assertNull(AppAccent.extractAmbientColor(transparent))

        val grayAndTransparent = IntArray(8) { index ->
            if (index < 4) 0x00FF0000 else 0xFF808080.toInt()
        }
        assertEquals(AppAccent.MONOCHROME_DARK, AppAccent.extractAmbientColor(grayAndTransparent))
        assertEquals(AppAccent.MONOCHROME_DARK, AppAccent.resolveForTheme(AppAccent.MONOCHROME_DARK, true))
        assertEquals(AppAccent.MONOCHROME_LIGHT, AppAccent.resolveForTheme(AppAccent.MONOCHROME_DARK, false))

        val bluePixels = IntArray(8) { index ->
            if (index < 2) 0x0000FF00 else 0xFF2563EB.toInt()
        }
        val extracted = AppAccent.extractAmbientColor(bluePixels)
        assertNotNull(extracted)
        val parsed = AppAccent.parseColor(extracted)
        val blueChannel = parsed and 0xFF
        val redChannel = (parsed ushr 16) and 0xFF
        assertTrue(blueChannel > redChannel)
    }
}
