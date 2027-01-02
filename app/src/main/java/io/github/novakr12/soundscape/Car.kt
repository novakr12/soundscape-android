package io.github.novakr12.soundscape

import org.json.JSONObject
import java.net.URLDecoder

sealed class CarEntry {
    data class Folder(
        val node: String,
        val title: String,
        val subtitle: String?,
        val cover: String?,
        val playable: Boolean,
    ) : CarEntry()

    data class Song(val track: BridgeTrack) : CarEntry()
}

data class CarPage(val connected: Boolean, val title: String, val items: List<CarEntry>) {
    val songs: List<BridgeTrack> get() = items.mapNotNull { (it as? CarEntry.Song)?.track }
}

data class CarSong(val parent: String, val index: Int, val trackId: String) {
    fun findIn(songs: List<BridgeTrack>): Int =
        if (songs.getOrNull(index)?.trackId == trackId) index else songs.indexOfFirst { it.trackId == trackId }
}

object Car {
    const val ROOT = "root"
    const val LOVED = "loved"
    const val SHUFFLE = "shuffle"
    const val DOWNLOADS = "downloads"
    const val LOCAL = "local"
    private const val SONG = "song|"
    private const val SEARCH = "search:"
    private const val MOST_ITEMS = 500
    private val NODE = Regex("^(root|playlists|loved|shuffle|downloads|local|albums:(added|played|album)|(album|playlist):[A-Za-z0-9_-]{1,64})$")
    private val COVER = Regex("^/api/navidrome/cover/[A-Za-z0-9_-]{1,64}$")

    fun isNode(text: String) = NODE.matches(text) || isSearch(text)

    fun isSearch(text: String) = text.startsWith(SEARCH) && text.length > SEARCH.length

    fun searchNode(query: String) = SEARCH + query.trim().take(200)

    fun queryOf(node: String) = node.removePrefix(SEARCH)

    fun isPlayableFolder(node: String) =
        node == LOVED || node == SHUFFLE || node == DOWNLOADS || node == LOCAL || node.startsWith("album:") || node.startsWith("playlist:")

    fun songId(parent: String, index: Int, trackId: String) = "$SONG$parent|$index|${encodeQueryPart(trackId)}"

    fun readSongId(id: String): CarSong? {
        if (!id.startsWith(SONG)) return null
        // A search node may contain "|" itself, so the fixed parts are read from the end.
        val rest = id.removePrefix(SONG)
        val trackAt = rest.lastIndexOf('|')
        val indexAt = rest.lastIndexOf('|', trackAt - 1)
        if (indexAt <= 0) return null
        val parent = rest.substring(0, indexAt)
        val index = rest.substring(indexAt + 1, trackAt).toIntOrNull() ?: return null
        val trackId = runCatching { URLDecoder.decode(rest.substring(trackAt + 1), "UTF-8") }.getOrNull()
        return if (index >= 0 && isNode(parent) && !trackId.isNullOrEmpty()) CarSong(parent, index, trackId) else null
    }

    fun address(server: String, node: String): String = if (isSearch(node)) {
        "$server/api/app/library?search=${encodeQueryPart(queryOf(node))}"
    } else {
        "$server/api/app/library?node=${encodeQueryPart(node)}"
    }

    fun isCoverPath(path: String?) = path != null && COVER.matches(path)

    fun coverUri(authority: String, cover: String?): String? =
        cover?.takeIf(::isCoverPath)?.let { "content://$authority/cover?path=${encodeQueryPart(it)}" }

    fun page(json: String?, most: Int = MOST_ITEMS): CarPage? {
        val root = runCatching { JSONObject(json ?: return null) }.getOrNull() ?: return null
        val list = root.optJSONArray("items") ?: return null
        val items = (0 until minOf(list.length(), most)).mapNotNull { index ->
            val item = list.optJSONObject(index) ?: return@mapNotNull null
            when (item.optString("kind")) {
                "folder" -> {
                    val node = item.optionalText("node", trim = true)?.takeIf { isNode(it) } ?: return@mapNotNull null
                    CarEntry.Folder(
                        node = node,
                        title = item.optionalText("title", trim = true) ?: return@mapNotNull null,
                        subtitle = item.optionalText("subtitle", trim = true),
                        cover = item.optionalText("cover", trim = true),
                        playable = item.optBoolean("playable", false),
                    )
                }
                "song" -> trackFrom(item.optJSONObject("track"))?.let { CarEntry.Song(it) }
                else -> null
            }
        }
        return CarPage(root.optBoolean("connected", true), root.optionalText("title", trim = true) ?: "Soundscape", items)
    }

    fun trackJson(track: BridgeTrack): String = TrackJson.encode(track).toString()

    fun trackFrom(json: String?): BridgeTrack? = trackFrom(runCatching { JSONObject(json ?: return null) }.getOrNull())

    private fun trackFrom(item: JSONObject?): BridgeTrack? =
        TrackJson.decode(item, requireTitle = true, requireArtist = false, trim = true)
}
