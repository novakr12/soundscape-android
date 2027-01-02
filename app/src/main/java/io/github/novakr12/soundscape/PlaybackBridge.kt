package io.github.novakr12.soundscape

import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.SessionCommand
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

object PlaybackCodecs {
    fun encodePageState(state: PageState): String {
        val obj = JSONObject()
            .put("tracks", JSONArray().apply { state.tracks.forEach { put(TrackJson.encode(it)) } })
            .put("position", state.position)
            .put("time", state.time)
            .put("playing", state.playing)
            .put("volume", state.volume)
            .put("repeat", state.repeat)
        state.duration?.takeIf { it.isFinite() && it > 0 }?.let { obj.put("duration", it) }
        state.remote?.takeIf { it.isNotEmpty() }?.let { obj.put("remote", JSONObject().put("name", it)) }
        return obj.toString()
    }

    fun encodeTracks(tracks: List<BridgeTrack>): String = JSONArray().apply {
        tracks.forEach { put(TrackJson.encode(it)) }
    }.toString()

    fun decodeTracks(json: String?): List<BridgeTrack> {
        if (json.isNullOrBlank()) return emptyList()
        val array = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            TrackJson.decode(array.optJSONObject(index), requireTitle = false, requireArtist = false, trim = false)
        }
    }

    fun encodeStoredList(items: List<Stored>): String = JSONArray().apply {
        for (item in items) {
            put(
                JSONObject()
                    .put("track", TrackJson.encode(item.track))
                    .put("state", item.state)
                    .put("bytes", item.bytes)
                    .put("percent", if (item.percent.isFinite()) item.percent.toDouble() else -1.0),
            )
        }
    }.toString()

    fun decodeStoredList(json: String?): List<Stored> {
        if (json.isNullOrBlank()) return emptyList()
        val array = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            val obj = array.optJSONObject(index) ?: return@mapNotNull null
            val track = TrackJson.decode(obj.optJSONObject("track"), requireTitle = false, requireArtist = false)
                ?: return@mapNotNull null
            Stored(
                track = track,
                state = obj.optInt("state", 0),
                bytes = obj.optLong("bytes", 0L),
                percent = obj.optDouble("percent", -1.0).toFloat(),
            )
        }
    }

    fun encodeStringMap(map: Map<String, String>): String = JSONObject().apply {
        for ((key, value) in map) put(key, value)
    }.toString()

    fun decodeStringMap(json: String?): Map<String, String> {
        if (json.isNullOrBlank()) return emptyMap()
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return emptyMap()
        val out = LinkedHashMap<String, String>(obj.length())
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            out[key] = obj.optString(key)
        }
        return out
    }
}

@OptIn(UnstableApi::class)
object PlaybackBridge {
    const val HINT_PAGE_CLIENT = "soundscape.page_client"

    const val ACTION_SHOW_PAGE = "soundscape.cmd.show_page"
    const val ACTION_FOLLOW_DEVICE = "soundscape.cmd.follow_device"
    const val ACTION_OBEY_PAGE = "soundscape.cmd.obey_page"
    const val ACTION_TELL_PAGE = "soundscape.cmd.tell_page"
    const val ACTION_PLAY_DOWNLOADS = "soundscape.cmd.play_downloads"
    const val ACTION_WATCH_SPECTRUM = "soundscape.cmd.watch_spectrum"
    const val ACTION_SAVE_QUEUE = "soundscape.cmd.save_queue"

    const val ACTION_RUN_IN_PAGE = "soundscape.event.run_in_page"
    const val ACTION_REPORT_TO_PAGE = "soundscape.event.report_to_page"
    const val ACTION_NATIVE_STATE = "soundscape.event.native_state"
    const val ACTION_SPECTRUM = "soundscape.event.spectrum"

    const val KEY_STATE_JSON = "state_json"
    const val KEY_SERVER = "server"
    const val KEY_DEVICE_ID = "device_id"
    const val KEY_COMMAND_JSON = "command_json"
    const val KEY_COMMAND_FILE = "command_file"
    const val KEY_REPORT_JSON = "report_json"
    const val KEY_TRACKS_JSON = "tracks_json"
    const val KEY_TRACKS_FILE = "tracks_file"
    const val KEY_INDEX = "index"
    const val KEY_SCRIPT = "script"
    const val KEY_ON = "on"
    const val KEY_VISIBLE = "visible"
    const val KEY_BINS = "bins"
    const val KEY_PLAYING_NATIVELY = "playing_natively"
    const val KEY_REQUEST_ID = "request_id"
    const val KEY_NAME = "name"

    val CMD_SHOW_PAGE = SessionCommand(ACTION_SHOW_PAGE, Bundle.EMPTY)
    val CMD_FOLLOW_DEVICE = SessionCommand(ACTION_FOLLOW_DEVICE, Bundle.EMPTY)
    val CMD_OBEY_PAGE = SessionCommand(ACTION_OBEY_PAGE, Bundle.EMPTY)
    val CMD_TELL_PAGE = SessionCommand(ACTION_TELL_PAGE, Bundle.EMPTY)
    val CMD_PLAY_DOWNLOADS = SessionCommand(ACTION_PLAY_DOWNLOADS, Bundle.EMPTY)
    val CMD_WATCH_SPECTRUM = SessionCommand(ACTION_WATCH_SPECTRUM, Bundle.EMPTY)
    val CMD_SAVE_QUEUE = SessionCommand(ACTION_SAVE_QUEUE, Bundle.EMPTY)

    fun buildObeyPageBundle(cacheDir: File, commandJson: String): Bundle {
        val oversized = commandJson.length > QueueOps.INLINE_TRACKS_LIMIT_BYTES / 4 &&
            commandJson.toByteArray(Charsets.UTF_8).size > QueueOps.INLINE_TRACKS_LIMIT_BYTES
        val fileName = if (oversized) QueueOps.stageCommand(cacheDir, commandJson) else null
        return Bundle().apply {
            if (fileName != null) {
                putString(KEY_COMMAND_FILE, fileName)
            } else {
                putString(KEY_COMMAND_JSON, commandJson)
            }
        }
    }

    fun buildPlayDownloadsBundle(filesDir: File, tracks: List<BridgeTrack>, index: Int): Bundle {
        val encoded = PlaybackCodecs.encodeTracks(tracks)
        val fileName = if (encoded.toByteArray(Charsets.UTF_8).size > QueueOps.INLINE_TRACKS_LIMIT_BYTES) {
            QueueOps.stagePlayTracks(filesDir, encoded)
        } else {
            null
        }
        return Bundle().apply {
            if (fileName != null) {
                putString(KEY_TRACKS_FILE, fileName)
            } else {
                putString(KEY_TRACKS_JSON, encoded)
            }
            putInt(KEY_INDEX, index)
        }
    }

    val ALL_COMMANDS: List<SessionCommand> = listOf(
        CMD_SHOW_PAGE,
        CMD_FOLLOW_DEVICE,
        CMD_OBEY_PAGE,
        CMD_TELL_PAGE,
        CMD_PLAY_DOWNLOADS,
        CMD_WATCH_SPECTRUM,
        CMD_SAVE_QUEUE,
    )

    val EVENT_RUN_IN_PAGE = SessionCommand(ACTION_RUN_IN_PAGE, Bundle.EMPTY)
    val EVENT_REPORT_TO_PAGE = SessionCommand(ACTION_REPORT_TO_PAGE, Bundle.EMPTY)
    val EVENT_SPECTRUM = SessionCommand(ACTION_SPECTRUM, Bundle.EMPTY)
    val EVENT_NATIVE_STATE = SessionCommand(ACTION_NATIVE_STATE, Bundle.EMPTY)
}
