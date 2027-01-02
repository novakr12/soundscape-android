package io.github.novakr12.soundscape

import androidx.media3.common.Player
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder

data class BridgeTrack(
    val trackId: String,
    val songId: String?,
    val title: String,
    val artist: String,
    val album: String?,
    val cover: String?,
    val duration: Double?,
    val level: Double,
)

data class PageState(
    val tracks: List<BridgeTrack>,
    val position: Int,
    val time: Double,
    val duration: Double?,
    val playing: Boolean,
    val volume: Double,
    val repeat: String,
    val remote: String? = null,
) {
    val current: BridgeTrack get() = tracks[position]
}

object Bridge {
    const val READ =
        "(() => { const p = window.soundscapePlayer; return p && p.version === 1 ? p.state() : null; })()"

    private const val SHORTEST_SONG_SECONDS = 30.0
    private const val LONGEST_WAIT_SECONDS = 240.0
    private const val LONGEST_STEP_SECONDS = 2.0

    fun command(name: String, value: Double? = null): String {
        val argument = value?.takeIf { it.isFinite() }?.toString() ?: "undefined"
        return "(() => { const p = window.soundscapePlayer; return p ? p.command(${JSONObject.quote(name)}, $argument) : false; })()"
    }

    fun parse(json: String?): PageState? {
        if (json.isNullOrBlank() || json == "null") return null
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return null
        val list = root.optJSONArray("tracks") ?: return null
        val tracks = (0 until list.length()).mapNotNull { index ->
            TrackJson.decode(list.optJSONObject(index))
        }
        if (tracks.size != list.length() || tracks.isEmpty()) return null
        val position = root.optInt("position", -1)
        if (position !in tracks.indices) return null
        return PageState(
            tracks = tracks,
            position = position,
            time = root.optDouble("time", 0.0).takeIf { it.isFinite() && it > 0 } ?: 0.0,
            duration = root.optDouble("duration").takeIf { it.isFinite() && it > 0 },
            playing = root.optBoolean("playing", false),
            volume = root.optDouble("volume", 0.8).takeIf { it.isFinite() }?.coerceIn(0.0, 1.0) ?: 0.8,
            repeat = root.optString("repeat", "off"),
            remote = root.optJSONObject("remote")?.optionalText("name"),
        )
    }

    const val NATIVE_PAGE =
        "(() => { const p = window.soundscapePlayer; return Boolean(p && p.native === true); })()"

    const val FOLLOWED =
        "(() => { const p = window.soundscapePlayer; const s = p && p.version === 1 ? p.state() : null; return s && s.remote ? s.remote.id : null; })()"

    fun followed(result: String?, own: String): String? =
        result?.trim('"')?.takeIf { Remote.isDeviceId(it) && it != own }

    const val OFFLINE_PAGE =
        "document.title === 'Offline · Soundscape' && document.scripts.length === 0"

    const val CLOSE_OVERLAY =
        "(() => { const p = window.soundscapePlayer; if (p && typeof p.closeOverlay === 'function') return Boolean(p.closeOverlay()); const dialogs = document.querySelectorAll('dialog[open]'); const d = dialogs[dialogs.length - 1]; if (d) { window.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true, cancelable: true })); if (d.open) d.close(); return true; } const b = document.querySelector('.theater:not([hidden]) [aria-label=\"Close now playing view\"]'); if (!b) return false; b.click(); return true; })()"

    fun volumeGain(volume: Double): Double {
        if (!volume.isFinite()) return 0.0
        val clamped = volume.coerceIn(0.0, 1.0)
        return clamped * clamped * clamped
    }

    fun spectrum(bins: ByteArray): String =
        bins.joinToString(
            separator = ",",
            prefix = "window.dispatchEvent(new CustomEvent(\"soundscape-spectrum-bins\", { detail: [",
            postfix = "] })), undefined",
        ) { (it.toInt() and 0xff).toString() }

    fun nativeReport(json: String) =
        "(() => { const r = window.soundscapeNativeReport; if (r) r(JSON.parse(${JSONObject.quote(json)})); })()"

    fun queueSaved(json: String) =
        "window.dispatchEvent(new CustomEvent(\"soundscape-queue-saved\", { detail: JSON.parse(${JSONObject.quote(json)}) })), undefined"

    fun fullscreenState(on: Boolean) =
        "window.dispatchEvent(new CustomEvent(\"soundscape-fullscreen\", { detail: $on })), undefined"

    fun originRule(server: String): String? = Server.origin(server)

    fun lockScreen(state: PageState, where: (String) -> String): PageState {
        val elsewhere = state.remote ?: return state
        val track = state.current.copy(album = where(elsewhere))
        return state.copy(tracks = listOf(track, track, track), position = 1, repeat = "off")
    }

    fun streamAddress(server: String, track: BridgeTrack): String = when {
        LocalLibrary.isLocalTrackId(track.trackId) -> LocalLibrary.uriFromTrackId(track.trackId)
        track.songId != null -> "$server/api/full-song/${encodeQueryPart(track.songId)}"
        else -> "$server/api/listen/${encodeQueryPart(track.trackId)}"
    }

    fun isPreviewStream(requestedUri: String, openedUri: String?): Boolean {
        if (openedUri == null) return false
        if (!requestedUri.startsWith("http://", ignoreCase = true) &&
            !requestedUri.startsWith("https://", ignoreCase = true)
        ) {
            return false
        }
        val openedPath = runCatching { URI(openedUri).rawPath }.getOrNull().orEmpty()
        if ("/api/full-song/" in openedPath) return false
        if ("/api/preview/" in openedPath) return true
        val requestedPath = runCatching { URI(requestedUri).rawPath }.getOrNull().orEmpty()
        return "/api/listen/" in requestedPath && Server.origin(openedUri) != Server.origin(requestedUri)
    }

    fun isAllowedOpenPage(page: String?): Boolean {
        if (page == null || !page.startsWith("/") || page.startsWith("//") || page.startsWith("/\\")) return false
        val path = page.substringBefore('#').substringBefore('?')
        val decoded = runCatching { URI("https://example.invalid$path").normalize().path }.getOrNull() ?: return false
        val lower = decoded.lowercase()
        return lower != "/desktop" && !lower.startsWith("/desktop/")
    }

    fun withQuality(address: String, bitRate: Int): String =
        if (bitRate == 0 || !address.startsWith("http")) address else "$address?bitrate=$bitRate"

    fun qualityOf(address: String): Int = address.substringAfter("?bitrate=", "0").toIntOrNull() ?: 0

    fun coverAddress(server: String, cover: String?): String? = when {
        cover == null -> null
        cover.startsWith("https://") || cover.startsWith("http://") -> cover
        cover.startsWith("/") && !cover.startsWith("//") -> {
            val base = Server.basePath(server)
            val origin = Server.origin(server)
            if (base.isNotEmpty() && origin != null && (cover == base || cover.startsWith("$base/"))) {
                "$origin$cover"
            } else {
                "$server$cover"
            }
        }
        else -> null
    }

    fun repeatMode(repeat: String): Int = when (repeat) {
        "all" -> Player.REPEAT_MODE_ALL
        "one" -> Player.REPEAT_MODE_ONE
        else -> Player.REPEAT_MODE_OFF
    }

    fun countsAsPlay(heard: Double, length: Double?): Boolean =
        length != null && length.isFinite() && length >= SHORTEST_SONG_SECONDS &&
            heard >= minOf(length / 2.0, LONGEST_WAIT_SECONDS)

    fun heardStep(before: Double?, now: Double): Double =
        if (before != null && now > before && now - before <= LONGEST_STEP_SECONDS) now - before else 0.0

    fun connectAddress(server: String, device: String) =
        "$server/desktop/connect?device=${encodeQueryPart(device)}&app=android"

    fun readToken(server: String, address: String): Pair<String, String>? {
        val uri = runCatching { URI(address) }.getOrNull() ?: return null
        val connectedPath = "${Server.basePath(server)}/desktop/connected"
        val pairs = when {
            uri.scheme == "soundscape-desktop" && uri.host == "connected" -> uri.rawQuery
            Server.isOwnPage(server, address) && uri.rawPath == connectedPath -> uri.rawFragment
            else -> null
        } ?: return null
        val values = pairs.split("&").mapNotNull { pair ->
            val at = pair.indexOf('=')
            if (at <= 0) {
                null
            } else {
                runCatching { decode(pair.substring(0, at)) to decode(pair.substring(at + 1)) }.getOrNull()
            }
        }.toMap()
        val token = values["token"]?.takeIf { it.isNotBlank() } ?: return null
        val user = values["user"]?.takeIf { it.isNotBlank() } ?: return null
        return token to user
    }

    private fun decode(text: String) = URLDecoder.decode(text, "UTF-8")
}
