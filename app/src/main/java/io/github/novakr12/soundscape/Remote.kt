package io.github.novakr12.soundscape

import org.json.JSONArray
import org.json.JSONObject
import kotlin.random.Random

sealed class RemoteCommand {
    data object Play : RemoteCommand()
    data object Pause : RemoteCommand()
    data object Toggle : RemoteCommand()
    data object Next : RemoteCommand()
    data object Previous : RemoteCommand()
    data class Seek(val seconds: Double) : RemoteCommand()
    data class Volume(val volume: Double) : RemoteCommand()
    data class Take(val tracks: List<BridgeTrack>, val position: Int, val time: Double, val playing: Boolean) :
        RemoteCommand()
    data class Send(val to: String) : RemoteCommand()
    data class Enqueue(val track: BridgeTrack, val next: Boolean) : RemoteCommand()
    data class Repeat(val mode: String) : RemoteCommand()
    data class Shuffle(val on: Boolean) : RemoteCommand()
    data class Jump(val ahead: Int) : RemoteCommand()
    data class Remove(val ahead: Int) : RemoteCommand()
    data class Move(val from: Int, val to: Int) : RemoteCommand()
    data class Sleep(val mode: SleepMode) : RemoteCommand()
}

data class RemoteSnapshot(
    val track: BridgeTrack?,
    val playing: Boolean,
    val time: Double,
    val duration: Double?,
    val volume: Double,
    val repeat: String? = null,
    val upNext: List<BridgeTrack> = emptyList(),
    val shuffle: Boolean? = null,
    val sleep: SleepSnapshot? = null,
    val loading: Boolean = false,
    val transcoding: String? = null,
)

class EventReader {
    private var event = "message"
    private val data = StringBuilder()
    private var dropped = false

    fun line(text: String): Pair<String, String>? {
        if (text.isEmpty()) {
            val done = if (dropped || data.isEmpty()) null else event to data.toString()
            event = "message"
            dropped = false
            data.setLength(0)
            if (data.capacity() > TRIM_BUFFER_ABOVE) data.trimToSize()
            return done
        }
        if (dropped || text.startsWith(":")) return null
        val at = text.indexOf(':')
        val field = if (at == -1) text else text.substring(0, at)
        val value = if (at == -1) "" else text.substring(at + 1).removePrefix(" ")
        when (field) {
            "event" -> event = value
            "data" -> {
                val extra = if (data.isEmpty()) value.length else value.length + 1
                if (data.length + extra > MAX_EVENT_CHARS) {
                    dropped = true
                    data.setLength(0)
                    if (data.capacity() > TRIM_BUFFER_ABOVE) data.trimToSize()
                    return null
                }
                if (data.isNotEmpty()) data.append('\n')
                data.append(value)
            }
        }
        return null
    }

    private companion object {
        const val MAX_EVENT_CHARS = 256 * 1024
        const val TRIM_BUFFER_ABOVE = 4096
    }
}

object Remote {
    const val KIND = "android"
    const val HEARTBEAT_MS = 30_000L
    const val RESTART_AFTER_SECONDS = 3.0
    const val MOST_TRACKS = 500
    const val MOST_UP_NEXT = 10
    const val MAX_SLEEP_SECONDS = 86_400.0
    private val REPEAT_MODES = setOf("off", "all", "one")
    private const val LETTERS = "abcdefghijklmnopqrstuvwxyz0123456789"
    private val DEVICE_ID = Regex("^[A-Za-z0-9_-]{8,64}$")

    fun isDeviceId(text: String?) = text != null && DEVICE_ID.matches(text)

    fun newDeviceId(random: Random = Random.Default) = (1..20).map { LETTERS[random.nextInt(LETTERS.length)] }.joinToString("")

    fun deviceName(model: String): String {
        val plain = model.trim().take(40)
        return if (plain.isEmpty()) "Soundscape on Android" else "Soundscape on $plain"
    }

    fun pageScript(id: String, name: String, nativeReady: Boolean = false): String {
        val base = "window.soundscapeDeviceId = ${JSONObject.quote(id)}; " +
            "window.soundscapeDeviceName = ${JSONObject.quote(name)}; " +
            "window.soundscapeBridgeRemote = true;"
        if (!nativeReady) return base
        return base +
            "window.soundscapeNativeQueueSave = true;" +
            "window.soundscapeNativeFullscreen = true;" +
            "window.soundscapeNativeEq = true;" +
            "(() => {" +
            "const sendEq = () => {" +
            "try {" +
            "const raw = localStorage.getItem(\"soundscape:player-options\");" +
            "if (!raw) return;" +
            "const eq = JSON.parse(raw)?.equalizer;" +
            "if (!eq || typeof eq !== \"object\") return;" +
            "window.soundscapeNative?.postMessage?.(JSON.stringify({" +
            "do: \"equalizer\", enabled: eq.enabled === true, bands: Array.isArray(eq.bands) ? eq.bands : []" +
            "}));" +
            "} catch {}" +
            "};" +
            "window.addEventListener(\"soundscape:player-options\", sendEq);" +
            "if (document.readyState === \"loading\") { window.addEventListener(\"DOMContentLoaded\", sendEq, { once: true }); } else { sendEq(); }" +
            "})();"
    }

    fun holdScript(held: Boolean) = if (held) {
        "(() => { window.soundscapeDeviceHeld = true; })()"
    } else {
        "(() => { window.soundscapeDeviceHeld = false; window.dispatchEvent(new Event(\"soundscape-device-report\")); })()"
    }

    private fun sleepJson(sleep: SleepSnapshot?): Any = when (sleep) {
        SleepSnapshot.AfterSong -> JSONObject().put("kind", "song")
        is SleepSnapshot.Remaining -> JSONObject().put("kind", "time").put("left", sleep.left.coerceAtLeast(0.0))
        null -> JSONObject.NULL
    }

    fun report(id: String, name: String, snapshot: RemoteSnapshot): String {
        val state = JSONObject()
            .put("playing", snapshot.track != null && snapshot.playing)
            .put("loading", snapshot.track != null && snapshot.playing && snapshot.loading)
            .put("time", snapshot.time.takeIf { it.isFinite() && it > 0 } ?: 0.0)
            .put("duration", snapshot.duration?.takeIf { it.isFinite() && it > 0 } ?: JSONObject.NULL)
            .put("volume", snapshot.volume.coerceIn(0.0, 1.0))
            .put("blocked", false)
            .put("repeat", snapshot.repeat?.takeIf { it in REPEAT_MODES } ?: JSONObject.NULL)
            .put("shuffle", snapshot.shuffle ?: JSONObject.NULL)
            .put("sleep", sleepJson(snapshot.sleep))
            .put("transcoding", snapshot.transcoding ?: JSONObject.NULL)
            .put(
                "upNext",
                JSONArray().apply {
                    snapshot.upNext.take(MOST_UP_NEXT).forEach { next ->
                        put(JSONObject().put("trackId", next.trackId).put("title", next.title).put("artist", next.artist))
                    }
                },
            )
            .put("track", snapshot.track?.let { track ->
                JSONObject()
                    .put("trackId", track.trackId)
                    .put("title", track.title)
                    .put("artist", track.artist)
                    .put("album", track.album ?: JSONObject.NULL)
                    .put("cover", track.cover ?: JSONObject.NULL)
                    .put("songId", track.songId ?: JSONObject.NULL)
            } ?: JSONObject.NULL)
        return JSONObject().put("id", id).put("name", name).put("kind", KIND).put("state", state).toString()
    }

    fun handed(tracks: List<BridgeTrack>): JSONArray = JSONArray().apply {
        tracks.take(MOST_TRACKS).forEach { track ->
            val item = JSONObject().put("trackId", track.trackId).put("title", track.title).put("artist", track.artist)
            track.album?.let { item.put("album", it) }
            track.cover?.let { item.put("cover", it) }
            track.songId?.let { item.put("songId", it) }
            track.duration?.let { item.put("duration", it) }
            if (track.level < 1.0) item.put("level", track.level)
            put(item)
        }
    }

    fun send(to: String, tracks: List<BridgeTrack>, position: Int, time: Double): String? {
        if (tracks.isEmpty() || position !in tracks.indices || !isDeviceId(to)) return null
        val from = (position - MOST_TRACKS / 2).coerceAtLeast(0)
        val part = tracks.subList(from, minOf(tracks.size, from + MOST_TRACKS))
        val command = JSONObject()
            .put("do", "take")
            .put("tracks", handed(part))
            .put("position", position - from)
            .put("time", time.takeIf { it.isFinite() && it > 0 } ?: 0.0)
            .put("playing", true)
        return JSONObject().put("to", to).put("command", command).toString()
    }

    fun commands(json: String?): List<RemoteCommand> {
        val list = runCatching { JSONObject(json ?: return emptyList()) }.getOrNull()?.optJSONArray("commands")
            ?: return emptyList()
        return (0 until list.length()).mapNotNull { index -> command(list.optJSONObject(index)) }
    }

    fun command(item: JSONObject?): RemoteCommand? {
        item ?: return null
        return when (item.optString("do")) {
            "play" -> RemoteCommand.Play
            "pause" -> RemoteCommand.Pause
            "toggle" -> RemoteCommand.Toggle
            "next" -> RemoteCommand.Next
            "previous" -> RemoteCommand.Previous
            "seek" -> item.optDouble("time").takeIf { it.isFinite() && it >= 0 }?.let { RemoteCommand.Seek(it) }
            "volume" -> item.optDouble("volume").takeIf { it.isFinite() && it in 0.0..1.0 }?.let { RemoteCommand.Volume(it) }
            "send" -> item.optString("to").takeIf { isDeviceId(it) }?.let { RemoteCommand.Send(it) }
            "take" -> take(item)
            "repeat" -> item.optString("mode").takeIf { it in REPEAT_MODES }?.let { RemoteCommand.Repeat(it) }
            "shuffle" -> when (item.optString("on")) {
                "true" -> RemoteCommand.Shuffle(true)
                "false" -> RemoteCommand.Shuffle(false)
                else -> null
            }
            "jump" -> positiveInt(item, "ahead", MOST_UP_NEXT)?.let { RemoteCommand.Jump(it) }
            "remove" -> positiveInt(item, "ahead", MOST_UP_NEXT)?.let { RemoteCommand.Remove(it) }
            "move" -> {
                val from = positiveInt(item, "from", MOST_UP_NEXT) ?: return null
                val to = positiveInt(item, "to", MOST_UP_NEXT) ?: return null
                if (from != to) RemoteCommand.Move(from, to) else null
            }
            "sleep" -> when (item.optString("kind")) {
                "off" -> RemoteCommand.Sleep(SleepMode.Off)
                "song" -> RemoteCommand.Sleep(SleepMode.AfterSong)
                "time" -> {
                    val seconds = (item.opt("seconds") as? Number)?.toDouble()
                    if (seconds != null && seconds.isFinite() && seconds >= 1.0 && seconds <= MAX_SLEEP_SECONDS) {
                        RemoteCommand.Sleep(SleepMode.Seconds(seconds))
                    } else {
                        null
                    }
                }
                else -> null
            }
            "enqueue" -> item.optJSONObject("track")?.let(::track)?.let {
                RemoteCommand.Enqueue(it, item.optBoolean("next", false))
            }
            else -> null
        }
    }

    private fun positiveInt(item: JSONObject, key: String, max: Int): Int? {
        val raw = item.opt(key) as? Number ?: return null
        val doubleVal = raw.toDouble()
        if (!doubleVal.isFinite() || doubleVal % 1.0 != 0.0) return null
        val value = raw.toLong()
        return if (value in 1L..max.toLong()) value.toInt() else null
    }

    private fun take(item: JSONObject): RemoteCommand? {
        val list = item.optJSONArray("tracks") ?: return null
        val read = (0 until minOf(list.length(), MOST_TRACKS)).map { index -> list.optJSONObject(index)?.let(::track) }
        val tracks = read.filterNotNull()
        val asked = item.optInt("position", -1)
        if (asked !in read.indices) return null
        val position = read.take(asked).count { it != null }
        if (position !in tracks.indices) return null
        return RemoteCommand.Take(
            tracks,
            position,
            item.optDouble("time", 0.0).takeIf { it.isFinite() && it > 0 } ?: 0.0,
            item.optBoolean("playing", true),
        )
    }

    private fun track(item: JSONObject): BridgeTrack? =
        TrackJson.decode(item, requireTitle = true, requireArtist = true, trim = true)

    fun steer(to: String, name: String, value: Double?): String {
        val command = JSONObject().put("do", name)
        value?.takeIf { it.isFinite() }?.let { command.put("time", it) }
        return JSONObject().put("to", to).put("command", command).toString()
    }

    fun watched(json: String?, id: String): PageState? {
        val root = runCatching { JSONObject(json ?: return null) }.getOrNull() ?: return null
        val list = root.optJSONArray("devices") ?: JSONArray().put(root.optJSONObject("device"))
        val device = (0 until list.length()).firstNotNullOfOrNull { index ->
            list.optJSONObject(index)?.takeIf { it.optString("id") == id }
        } ?: return null
        val state = device.optJSONObject("state") ?: return null
        val track = TrackJson.decode(state.optJSONObject("track"), trim = true) ?: return null
        val playing = state.optBoolean("playing")
        val late = root.optLong("now") - device.optLong("at")
        val moved = if (playing && !state.optBoolean("loading")) late.coerceAtLeast(0L) / 1000.0 else 0.0
        return PageState(
            tracks = listOf(track),
            position = 0,
            time = (state.optDouble("time", 0.0).takeIf { it.isFinite() && it > 0 } ?: 0.0) + moved,
            duration = state.optDouble("duration").takeIf { it.isFinite() && it > 0 },
            playing = playing,
            volume = state.optDouble("volume", 0.8),
            repeat = state.optString("repeat", "off"),
            remote = device.optionalText("name") ?: "Soundscape",
        )
    }

    fun isAbout(json: String, id: String) = runCatching {
        val root = JSONObject(json)
        (root.optJSONObject("device") ?: root).optString("id") == id
    }.getOrDefault(false)

    fun isForMe(json: String, id: String) = runCatching { JSONObject(json).optString("to") == id }.getOrDefault(false)
}
