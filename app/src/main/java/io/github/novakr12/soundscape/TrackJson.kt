package io.github.novakr12.soundscape

import org.json.JSONObject
import java.net.URLEncoder
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.round

internal fun JSONObject.optionalText(name: String, trim: Boolean = false): String? {
    if (isNull(name)) return null
    val raw = optString(name)
    val value = if (trim) raw.trim() else raw
    return value.takeIf { it.isNotEmpty() }
}

internal fun encodeQueryPart(text: String): String =
    URLEncoder.encode(text, "UTF-8").replace("+", "%20")

object TrackJson {
    const val MAX_ID_LENGTH = 300
    private const val LOUDEST_GAIN_DB = 24.0

    fun encode(track: BridgeTrack): JSONObject = JSONObject()
        .put("trackId", track.trackId)
        .put("songId", track.songId ?: JSONObject.NULL)
        .put("title", track.title)
        .put("artist", track.artist)
        .put("album", track.album ?: JSONObject.NULL)
        .put("cover", track.cover ?: JSONObject.NULL)
        .put("duration", track.duration ?: JSONObject.NULL)
        .put("level", track.level)

    internal fun gainLevel(gain: JSONObject?): Double {
        gain ?: return 1.0
        val db = decibels(gain, "track") ?: decibels(gain, "album") ?: return 1.0
        val top = peak(gain, "trackPeak") ?: peak(gain, "albumPeak")
        val linear = 10.0.pow(db / 20.0)
        val peakLimit = if (top != null) 1.0 / top else 1.0
        val level = minOf(linear, peakLimit, 1.0).coerceIn(0.0, 1.0)
        return round(level * 1000.0) / 1000.0
    }

    private fun decibels(gain: JSONObject, key: String): Double? {
        if (!gain.has(key) || gain.isNull(key)) return null
        val value = (gain.opt(key) as? Number)?.toDouble() ?: return null
        return value.takeIf { it.isFinite() && abs(it) <= LOUDEST_GAIN_DB }
    }

    private fun peak(gain: JSONObject, key: String): Double? {
        if (!gain.has(key) || gain.isNull(key)) return null
        val value = (gain.opt(key) as? Number)?.toDouble() ?: return null
        return value.takeIf { it.isFinite() && value > 0.0 && value <= 10.0 }
    }

    fun decode(
        item: JSONObject?,
        requireTitle: Boolean = false,
        requireArtist: Boolean = false,
        trim: Boolean = false,
        maxIdLength: Int = Int.MAX_VALUE,
        useGain: Boolean = true,
    ): BridgeTrack? {
        item ?: return null
        val trackId = item.optionalText("trackId", trim)?.takeIf { it.length <= maxIdLength } ?: return null
        val title = if (requireTitle) {
            item.optionalText("title", trim) ?: return null
        } else {
            item.optString("title").let { if (trim) it.trim() else it }
        }
        val artist = if (requireArtist) {
            item.optionalText("artist", trim) ?: return null
        } else {
            item.optString("artist").let { if (trim) it.trim() else it }
        }
        val level = if (item.has("level") && !item.isNull("level")) {
            item.optDouble("level", 1.0).takeIf { it.isFinite() }?.coerceIn(0.0, 1.0) ?: 1.0
        } else if (useGain) {
            gainLevel(item.optJSONObject("gain"))
        } else {
            1.0
        }
        return BridgeTrack(
            trackId = trackId,
            songId = item.optionalText("songId", trim),
            title = title,
            artist = artist,
            album = item.optionalText("album", trim),
            cover = item.optionalText("cover", trim),
            duration = item.optDouble("duration").takeIf { it.isFinite() && it > 0 },
            level = level,
        )
    }
}
