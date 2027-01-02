package io.github.novakr12.soundscape

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.util.Locale

data class LocalFolder(
    val uri: String,
    val name: String,
)

data class LocalEntry(
    val track: BridgeTrack,
    val folderUri: String,
    val folderName: String,
    val fileName: String,
)

data class LocalAlbum(
    val name: String,
    val artist: String,
    val entries: List<LocalEntry>,
)

enum class LocalGroupMode {
    SONGS,
    ALBUMS,
    FOLDERS,
}

object LocalLibrary {
    const val PREFIX = "local:"
    const val UNKNOWN_ALBUM = "Unknown Album"
    const val UNKNOWN_ARTIST = "Unknown Artist"

    private val SUPPORTED_EXTENSIONS = setOf(
        "mp3",
        "flac",
        "ogg",
        "oga",
        "opus",
        "m4a",
        "m4b",
        "mp4",
        "aac",
        "wav",
        "wave",
        "aif",
        "aiff",
        "wma",
        "wv",
        "ape",
        "alac",
        "mka",
        "webm",
    )

    private val EXCLUDED_MIME_TYPES = setOf(
        "audio/x-mpegurl",
        "audio/mpegurl",
        "audio/x-scpls",
    )

    fun isLocalTrackId(trackId: String): Boolean = trackId.startsWith(PREFIX)

    fun trackId(uriString: String): String = "$PREFIX$uriString"

    fun uriFromTrackId(trackId: String): String = trackId.removePrefix(PREFIX)

    fun isSupportedAudio(mimeType: String?, displayName: String?): Boolean {
        val name = displayName?.trim().orEmpty()
        if (name.startsWith(".")) return false
        val normalizedMime = mimeType?.trim()?.lowercase(Locale.US)
        if (normalizedMime in EXCLUDED_MIME_TYPES) return false
        val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
        if (ext in setOf("m3u", "m3u8", "pls")) return false
        if (normalizedMime != null && normalizedMime.startsWith("audio/")) return true
        return ext.isNotEmpty() && ext in SUPPORTED_EXTENSIONS
    }

    fun titleFromFileName(fileName: String): String {
        val trimmed = fileName.trim()
        if (trimmed.isEmpty()) return "Unknown Title"
        val dot = trimmed.lastIndexOf('.')
        val stem = if (dot > 0) trimmed.substring(0, dot).trim() else trimmed
        return stem.ifEmpty { trimmed }
    }

    fun buildTrack(
        uriString: String,
        fileName: String,
        metaTitle: String?,
        metaArtist: String?,
        metaAlbum: String?,
        durationMs: Long?,
    ): BridgeTrack {
        val title = metaTitle?.trim()?.takeIf { it.isNotEmpty() } ?: titleFromFileName(fileName)
        val artist = metaArtist?.trim()?.takeIf { it.isNotEmpty() } ?: UNKNOWN_ARTIST
        val album = metaAlbum?.trim()?.takeIf { it.isNotEmpty() }
        val duration = durationMs?.takeIf { it > 0L }?.let { it / 1000.0 }
        return BridgeTrack(
            trackId = trackId(uriString),
            songId = null,
            title = title,
            artist = artist,
            album = album,
            cover = null,
            duration = duration,
            level = 1.0,
        )
    }

    fun folderNameFromUri(uriString: String): String {
        val decoded = runCatching { URLDecoder.decode(uriString, "UTF-8") }.getOrDefault(uriString)
        val afterColon = decoded.substringAfterLast(':', decoded)
        val lastSegment = afterColon.trimEnd('/').substringAfterLast('/')
        return lastSegment.ifBlank { decoded.substringAfterLast('/').ifBlank { "Folder" } }
    }

    fun encodeFolders(folders: List<LocalFolder>): String = JSONArray().apply {
        folders.forEach { folder ->
            put(
                JSONObject()
                    .put("uri", folder.uri)
                    .put("name", folder.name),
            )
        }
    }.toString()

    fun decodeFolders(raw: String?): List<LocalFolder> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList(array.length()) {
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    val uri = item.optionalText("uri", trim = true) ?: continue
                    val name = item.optionalText("name", trim = true) ?: folderNameFromUri(uri)
                    add(LocalFolder(uri = uri, name = name))
                }
            }
        }.getOrDefault(emptyList())
    }

    fun addFolder(folders: List<LocalFolder>, folder: LocalFolder): List<LocalFolder> {
        if (folders.any { it.uri == folder.uri }) return folders
        return folders + folder
    }

    // The same file has a different address under every chosen folder that contains it.
    fun distinctFiles(entries: List<LocalEntry>): List<LocalEntry> = entries.distinctBy { entry ->
        val uri = uriFromTrackId(entry.track.trackId)
        uri.substringBefore("/tree/") to uri.substringAfterLast("/document/")
    }

    fun removeFolder(folders: List<LocalFolder>, folderUri: String): List<LocalFolder> =
        folders.filterNot { it.uri == folderUri }

    fun encodeEntries(entries: List<LocalEntry>): String = JSONArray().apply {
        entries.forEach { entry ->
            put(
                JSONObject()
                    .put("trackId", entry.track.trackId)
                    .put("title", entry.track.title)
                    .put("artist", entry.track.artist)
                    .put("album", entry.track.album)
                    .put("duration", entry.track.duration)
                    .put("folderUri", entry.folderUri)
                    .put("folderName", entry.folderName)
                    .put("fileName", entry.fileName),
            )
        }
    }.toString()

    fun decodeEntries(raw: String?): List<LocalEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList(array.length()) {
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    val trackId = item.optionalText("trackId", trim = false) ?: continue
                    if (!isLocalTrackId(trackId)) continue
                    val title = item.optionalText("title", trim = true) ?: "Unknown Title"
                    val artist = item.optionalText("artist", trim = true) ?: UNKNOWN_ARTIST
                    val album = item.optionalText("album", trim = true)
                    val duration = if (item.has("duration") && !item.isNull("duration")) {
                        item.optDouble("duration").takeIf { !it.isNaN() && it > 0.0 }
                    } else {
                        null
                    }
                    val folderUri = item.optionalText("folderUri", trim = false).orEmpty()
                    val folderName = item.optionalText("folderName", trim = true)
                        ?: folderNameFromUri(folderUri)
                    val fileName = item.optionalText("fileName", trim = false) ?: title
                    add(
                        LocalEntry(
                            track = BridgeTrack(
                                trackId = trackId,
                                songId = null,
                                title = title,
                                artist = artist,
                                album = album,
                                cover = null,
                                duration = duration,
                                level = 1.0,
                            ),
                            folderUri = folderUri,
                            folderName = folderName,
                            fileName = fileName,
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun filterEntries(entries: List<LocalEntry>, query: String): List<LocalEntry> {
        val needle = query.trim().lowercase(Locale.ROOT)
        if (needle.isEmpty()) return entries
        return entries.filter { entry ->
            entry.track.title.lowercase(Locale.ROOT).contains(needle) ||
                entry.track.artist.lowercase(Locale.ROOT).contains(needle) ||
                entry.track.album?.lowercase(Locale.ROOT)?.contains(needle) == true ||
                entry.folderName.lowercase(Locale.ROOT).contains(needle) ||
                entry.fileName.lowercase(Locale.ROOT).contains(needle)
        }
    }

    fun groupAlbums(entries: List<LocalEntry>): List<LocalAlbum> {
        val grouped = entries.groupBy { entry ->
            val album = entry.track.album?.trim()?.takeIf { it.isNotEmpty() } ?: UNKNOWN_ALBUM
            album.lowercase(Locale.ROOT)
        }
        return grouped.values.map { group ->
            val albumName = group.firstNotNullOfOrNull {
                it.track.album?.trim()?.takeIf(String::isNotEmpty)
            } ?: UNKNOWN_ALBUM
            val artists = group.map { it.track.artist.trim() }.filter { it.isNotEmpty() }.distinct()
            val albumArtist = when {
                artists.isEmpty() -> UNKNOWN_ARTIST
                artists.size == 1 -> artists.first()
                else -> "Various Artists"
            }
            val sorted = group.sortedWith(
                compareBy<LocalEntry>(
                    { it.track.title.lowercase(Locale.ROOT) },
                    { it.fileName.lowercase(Locale.ROOT) },
                ),
            )
            LocalAlbum(name = albumName, artist = albumArtist, entries = sorted)
        }.sortedWith(
            compareBy<LocalAlbum>(
                { it.name == UNKNOWN_ALBUM },
                { it.name.lowercase(Locale.ROOT) },
            ),
        )
    }
}
