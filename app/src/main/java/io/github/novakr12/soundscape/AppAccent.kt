package io.github.novakr12.soundscape

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.graphics.scale
import androidx.core.net.toUri
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

object AppAccent {
    const val DEFAULT = "#1db954"
    const val DEFAULT_COLOR = 0xFF1DB954.toInt()
    const val MONOCHROME_DARK = "#c8c8d0"
    const val MONOCHROME_LIGHT = "#52525b"

    data class SurfacePalette(val page: Int, val surface: Int, val text: Int, val muted: Int)

    private const val PREFS = "soundscape_ui"
    private const val KEY_ACCENT = "accent"
    private const val KEY_FALLBACK = "accent_fallback"
    private const val KEY_FROM_COVER = "accent_from_cover"
    private const val KEY_TINTED = "accent_tinted"
    private const val SAMPLE_SIZE = 24
    private val HEX_COLOR = Regex("^#[0-9a-fA-F]{6}$")

    fun isValidHex(value: String?): Boolean = value != null && HEX_COLOR.matches(value.trim())

    fun normalize(value: String?): String {
        val trimmed = value?.trim() ?: return DEFAULT
        return if (HEX_COLOR.matches(trimmed)) trimmed.lowercase() else DEFAULT
    }

    fun parseColor(value: String?): Int {
        val normalized = normalize(value)
        val rgb = normalized.substring(1).toInt(16)
        return 0xFF000000.toInt() or rgb
    }

    fun extractAmbientColor(argbPixels: IntArray): String? {
        val bucketWeight = DoubleArray(12)
        val bucketR = DoubleArray(12)
        val bucketG = DoubleArray(12)
        val bucketB = DoubleArray(12)
        var opaqueCount = 0

        for (pixel in argbPixels) {
            val alpha = (pixel ushr 24) and 0xFF
            if (alpha < 128) continue
            opaqueCount++
            val r = ((pixel ushr 16) and 0xFF) / 255.0
            val g = ((pixel ushr 8) and 0xFF) / 255.0
            val b = (pixel and 0xFF) / 255.0
            val maxC = max(r, max(g, b))
            val minC = min(r, min(g, b))
            val delta = maxC - minC
            if (maxC < 0.11 || minC > 0.92 || delta < 0.08) continue

            val (hue, sat, lightness) = rgbToHsl(r, g, b)
            if (sat < 0.14) continue

            val weight = sat * (0.4 + 0.6 * (1.0 - abs(2.0 * lightness - 1.0)))
            val index = ((hue / 30.0).toInt().coerceAtLeast(0)) % 12
            bucketWeight[index] += weight
            bucketR[index] += r * weight
            bucketG[index] += g * weight
            bucketB[index] += b * weight
        }

        if (opaqueCount == 0) return null

        var bestIndex = 0
        for (i in 1 until 12) {
            if (bucketWeight[i] > bucketWeight[bestIndex]) {
                bestIndex = i
            }
        }
        val bestWeight = bucketWeight[bestIndex]
        if (bestWeight <= 0.0 || bestWeight < opaqueCount * 0.002) return MONOCHROME_DARK

        val (hue, sat, lightness) = rgbToHsl(
            bucketR[bestIndex] / bestWeight,
            bucketG[bestIndex] / bestWeight,
            bucketB[bestIndex] / bestWeight,
        )
        val balancedSat = sat.coerceIn(0.38, 0.72)
        val balancedLight = lightness.coerceIn(0.42, 0.56)
        val (red, green, blue) = hslToRgb(hue, balancedSat, balancedLight)
        return "#%02x%02x%02x".format(red, green, blue)
    }

    fun currentHex(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return normalize(prefs.getString(KEY_ACCENT, null) ?: prefs.getString(KEY_FALLBACK, null))
    }

    fun currentColor(context: Context): Int = parseColor(currentHex(context))

    fun isFromCover(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_FROM_COVER, false)

    fun isTinted(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_TINTED, false)

    fun tintedSurfaces(accentHex: String?, dark: Boolean): SurfacePalette? {
        if (!isValidHex(accentHex)) return null
        val normalized = normalize(accentHex)
        val rgb = normalized.substring(1).toInt(16)
        val r = ((rgb ushr 16) and 0xFF) / 255.0
        val g = ((rgb ushr 8) and 0xFF) / 255.0
        val b = (rgb and 0xFF) / 255.0
        val (h, s, _) = rgbToHsl(r, g, b)
        if (s < 0.10) return null
        fun pack(sat: Double, lightness: Double): Int {
            val (cr, cg, cb) = hslToRgb(h, sat, lightness)
            return 0xFF000000.toInt() or (cr shl 16) or (cg shl 8) or cb
        }
        return if (dark) {
            SurfacePalette(
                page = pack(min(s * 0.42, 0.30), 0.075),
                surface = pack(min(s * 0.36, 0.26), 0.108),
                text = pack(min(s * 0.14, 0.10), 0.94),
                muted = pack(min(s * 0.18, 0.14), 0.66),
            )
        } else {
            SurfacePalette(
                page = pack(min(s * 0.45, 0.36), 0.965),
                surface = pack(min(s * 0.40, 0.30), 0.935),
                text = pack(min(s * 0.20, 0.16), 0.085),
                muted = pack(min(s * 0.22, 0.18), 0.34),
            )
        }
    }

    fun currentSurfaces(context: Context): SurfacePalette? =
        if (isTinted(context)) tintedSurfaces(currentHex(context), AppTheme.isDark(context)) else null

    fun currentPageColor(context: Context): Int =
        currentSurfaces(context)?.page ?: ContextCompat.getColor(context, R.color.page)

    fun currentTextColor(context: Context): Int =
        currentSurfaces(context)?.text ?: ContextCompat.getColor(context, R.color.text)

    fun currentMutedColor(context: Context): Int =
        currentSurfaces(context)?.muted ?: ContextCompat.getColor(context, R.color.muted)

    fun applyFromPage(
        context: Context,
        accent: String?,
        fallback: String?,
        fromCover: Boolean?,
        tinted: Boolean? = null,
    ) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val normalizedAccent = accent?.takeIf { isValidHex(it) }?.lowercase()
        val normalizedFallback = fallback?.takeIf { isValidHex(it) }?.lowercase()
        prefs.edit {
            if (normalizedAccent != null) putString(KEY_ACCENT, normalizedAccent)
            if (normalizedFallback != null) putString(KEY_FALLBACK, normalizedFallback)
            if (fromCover != null) putBoolean(KEY_FROM_COVER, fromCover)
            if (tinted != null) putBoolean(KEY_TINTED, tinted)
        }
    }

    fun resolveForTheme(color: String?, dark: Boolean): String? {
        if (!isValidHex(color)) return null
        val normalized = normalize(color)
        return if (!dark && normalized == MONOCHROME_DARK) MONOCHROME_LIGHT else normalized
    }

    fun applyCoverColor(context: Context, color: String?): Int {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val fallback = prefs.getString(KEY_FALLBACK, DEFAULT)
        val dark = AppTheme.isDark(context)
        val themed = resolveForTheme(color, dark)
        val next = if (prefs.getBoolean(KEY_FROM_COVER, false) && themed != null) {
            themed
        } else {
            normalize(fallback)
        }
        if (prefs.getString(KEY_ACCENT, null) != next) {
            prefs.edit { putString(KEY_ACCENT, next) }
        }
        return parseColor(next)
    }

    fun extractFromMediaUri(context: Context, uriString: String): String? {
        val retriever = MediaMetadataRetriever()
        val art = try {
            retriever.setDataSource(context, uriString.toUri())
            retriever.embeddedPicture
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        } ?: return null

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(art, 0, art.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sampleSize = 1
        while (bounds.outWidth / (sampleSize * 2) >= SAMPLE_SIZE &&
            bounds.outHeight / (sampleSize * 2) >= SAMPLE_SIZE
        ) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeByteArray(art, 0, art.size, decodeOpts) ?: return null
        val sampled = if (decoded.width > SAMPLE_SIZE || decoded.height > SAMPLE_SIZE) {
            decoded.scale(SAMPLE_SIZE, SAMPLE_SIZE, true)
        } else {
            decoded
        }
        return try {
            val w = sampled.width
            val h = sampled.height
            val pixels = IntArray(w * h)
            sampled.getPixels(pixels, 0, w, 0, 0, w, h)
            extractAmbientColor(pixels)
        } finally {
            if (sampled !== decoded) sampled.recycle()
            decoded.recycle()
        }
    }

    private fun rgbToHsl(r: Double, g: Double, b: Double): Triple<Double, Double, Double> {
        val maxC = max(r, max(g, b))
        val minC = min(r, min(g, b))
        val delta = maxC - minC
        val lightness = (maxC + minC) / 2.0
        if (delta == 0.0) return Triple(0.0, 0.0, lightness)
        val sat = delta / (1.0 - abs(2.0 * lightness - 1.0))
        val hue = when (maxC) {
            r -> ((g - b) / delta + if (g < b) 6.0 else 0.0) * 60.0
            g -> ((b - r) / delta + 2.0) * 60.0
            else -> ((r - g) / delta + 4.0) * 60.0
        }
        return Triple(hue, sat, lightness)
    }

    private fun hslToRgb(hue: Double, sat: Double, lightness: Double): Triple<Int, Int, Int> {
        val chroma = (1.0 - abs(2.0 * lightness - 1.0)) * sat
        val sector = (hue % 360.0) / 60.0
        val second = chroma * (1.0 - abs((sector % 2.0) - 1.0))
        var red = 0.0
        var green = 0.0
        var blue = 0.0
        when {
            sector < 1.0 -> {
                red = chroma
                green = second
            }
            sector < 2.0 -> {
                red = second
                green = chroma
            }
            sector < 3.0 -> {
                green = chroma
                blue = second
            }
            sector < 4.0 -> {
                green = second
                blue = chroma
            }
            sector < 5.0 -> {
                red = second
                blue = chroma
            }
            else -> {
                red = chroma
                blue = second
            }
        }
        val match = lightness - chroma / 2.0
        return Triple(
            ((red + match).coerceIn(0.0, 1.0) * 255.0).roundToInt(),
            ((green + match).coerceIn(0.0, 1.0) * 255.0).roundToInt(),
            ((blue + match).coerceIn(0.0, 1.0) * 255.0).roundToInt(),
        )
    }
}
