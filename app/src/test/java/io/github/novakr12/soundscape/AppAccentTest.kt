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

    @Test
    fun tintedSurfacesKeepHighContrastAndSkipMonochrome() {
        fun luminance(argb: Int): Double {
            fun lin(channel: Int): Double {
                val c = (channel and 0xFF) / 255.0
                return if (c <= 0.04045) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)
            }
            return 0.2126 * lin(argb ushr 16) + 0.7152 * lin(argb ushr 8) + 0.0722 * lin(argb)
        }

        fun contrast(a: Int, b: Int): Double {
            val la = luminance(a)
            val lb = luminance(b)
            val hi = maxOf(la, lb)
            val lo = minOf(la, lb)
            return (hi + 0.05) / (lo + 0.05)
        }

        val presets = listOf(
            "#1db954",
            "#14b8a6",
            "#3b82f6",
            "#8b5cf6",
            "#ec4899",
            "#ef4444",
            "#f97316",
            "#eab308",
        )
        for (hex in presets) {
            for (dark in listOf(true, false)) {
                val tp = AppAccent.tintedSurfaces(hex, dark)
                assertNotNull("expected tinted surfaces for $hex dark=$dark", tp)
                tp!!
                assertTrue(contrast(tp.text, tp.page) >= 10.0)
                assertTrue(contrast(tp.text, tp.surface) >= 10.0)
                assertTrue(contrast(tp.muted, tp.page) >= 4.5)
                assertTrue(contrast(tp.muted, tp.surface) >= 4.5)
            }
        }
        assertNull(AppAccent.tintedSurfaces("#c8c8d0", true))
        assertNull(AppAccent.tintedSurfaces("#52525b", false))
        assertNull(AppAccent.tintedSurfaces("#808080", true))
    }
}
