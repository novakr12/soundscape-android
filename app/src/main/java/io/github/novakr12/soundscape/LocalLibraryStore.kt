package io.github.novakr12.soundscape

import android.content.Context
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.net.toUri
import java.io.File
import java.util.Locale

object LocalLibraryStore {
    private const val CACHE_FILE = "local_library.json"
    private val lock = Any()

    private fun cacheFile(context: Context): File = File(context.applicationContext.filesDir, CACHE_FILE)

    fun folders(context: Context): List<LocalFolder> =
        LocalLibrary.decodeFolders(Settings(context.applicationContext).localFolders)

    fun addFolder(context: Context, treeUri: Uri): List<LocalFolder> {
        val app = context.applicationContext
        runCatching {
            app.contentResolver.takePersistableUriPermission(
                treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        }
        val name = resolveTreeDisplayName(app, treeUri)
        val updated = LocalLibrary.addFolder(folders(app), LocalFolder(treeUri.toString(), name))
        Settings(app).localFolders = LocalLibrary.encodeFolders(updated)
        return updated
    }

    fun removeFolder(context: Context, folderUri: String): List<LocalFolder> {
        val app = context.applicationContext
        runCatching {
            app.contentResolver.releasePersistableUriPermission(
                folderUri.toUri(),
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        }
        val updated = LocalLibrary.removeFolder(folders(app), folderUri)
        Settings(app).localFolders = LocalLibrary.encodeFolders(updated)
        val filtered = readCache(app).filterNot { it.folderUri == folderUri }
        writeCache(app, filtered)
        return updated
    }

    fun loadCached(context: Context): List<LocalEntry> = LocalLibrary.distinctFiles(readCache(context))

    // Keeps a file once per folder, so removing one folder leaves it listed under the other.
    private fun readCache(context: Context): List<LocalEntry> = synchronized(lock) {
        val target = cacheFile(context)
        if (!target.exists()) return emptyList()
        return runCatching { LocalLibrary.decodeEntries(target.readText()) }.getOrDefault(emptyList())
    }

    fun tracksForPlayback(context: Context): List<BridgeTrack> {
        val app = context.applicationContext
        val cached = loadCached(app)
        if (cached.isNotEmpty() || folders(app).isEmpty()) {
            return cached.map { it.track }
        }
        return scan(app).map { it.track }
    }

    fun scan(context: Context): List<LocalEntry> {
        val app = context.applicationContext
        val activeFolders = folders(app)
        if (activeFolders.isEmpty()) {
            writeCache(app, emptyList())
            return emptyList()
        }
        val collected = mutableListOf<LocalEntry>()
        val seenTrackIds = HashSet<String>()
        val retriever = MediaMetadataRetriever()
        try {
            for (folder in activeFolders) {
                scanFolder(app, folder, retriever, seenTrackIds, collected)
            }
        } finally {
            runCatching { retriever.release() }
        }
        if (folders(app) != activeFolders) return scan(app)
        val sorted = collected.sortedWith(
            compareBy<LocalEntry>(
                { it.track.artist.lowercase(Locale.ROOT) },
                { (it.track.album ?: "").lowercase(Locale.ROOT) },
                { it.track.title.lowercase(Locale.ROOT) },
                { it.fileName.lowercase(Locale.ROOT) },
            ),
        )
        writeCache(app, sorted)
        return LocalLibrary.distinctFiles(sorted)
    }

    private fun scanFolder(
        context: Context,
        folder: LocalFolder,
        retriever: MediaMetadataRetriever,
        seenTrackIds: MutableSet<String>,
        out: MutableList<LocalEntry>,
    ) {
        val treeUri = runCatching { folder.uri.toUri() }.getOrNull() ?: return
        val rootDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: return
        val queue = ArrayDeque<String>()
        val visitedDirs = HashSet<String>()
        queue.add(rootDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        while (queue.isNotEmpty()) {
            val dirDocId = queue.removeFirst()
            if (!visitedDirs.add(dirDocId)) continue
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, dirDocId)
            runCatching {
                context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                    val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                    if (idIdx < 0) return@use
                    while (cursor.moveToNext()) {
                        val docId = cursor.getString(idIdx) ?: continue
                        val displayName = if (nameIdx >= 0) cursor.getString(nameIdx) else null
                        if (displayName?.startsWith(".") == true) continue
                        val mimeType = if (mimeIdx >= 0) cursor.getString(mimeIdx) else null
                        if (mimeType == DocumentsContract.Document.MIME_TYPE_DIR) {
                            queue.addLast(docId)
                            continue
                        }
                        val fileName = displayName?.takeIf { it.isNotBlank() } ?: docId.substringAfterLast('/')
                        if (!LocalLibrary.isSupportedAudio(mimeType, fileName)) continue
                        val fileUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                        val trackId = LocalLibrary.trackId(fileUri.toString())
                        if (!seenTrackIds.add(trackId)) continue
                        val track = extractTrack(context, retriever, fileUri, fileName)
                        out.add(
                            LocalEntry(
                                track = track,
                                folderUri = folder.uri,
                                folderName = folder.name,
                                fileName = fileName,
                            ),
                        )
                    }
                }
            }
        }
    }

    private fun extractTrack(
        context: Context,
        retriever: MediaMetadataRetriever,
        fileUri: Uri,
        fileName: String,
    ): BridgeTrack {
        var title: String? = null
        var artist: String? = null
        var album: String? = null
        var durationMs: Long? = null
        runCatching {
            retriever.setDataSource(context, fileUri)
            title = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
            artist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                ?: retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST)
            album = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
            durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
        }
        return LocalLibrary.buildTrack(
            uriString = fileUri.toString(),
            fileName = fileName,
            metaTitle = title,
            metaArtist = artist,
            metaAlbum = album,
            durationMs = durationMs,
        )
    }

    private fun resolveTreeDisplayName(context: Context, treeUri: Uri): String {
        val docUri = runCatching {
            DocumentsContract.buildDocumentUriUsingTree(
                treeUri,
                DocumentsContract.getTreeDocumentId(treeUri),
            )
        }.getOrNull()
        if (docUri != null) {
            val queried = runCatching {
                context.contentResolver.query(
                    docUri,
                    arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                    null,
                    null,
                    null,
                )?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0)?.trim()?.takeIf { it.isNotEmpty() } else null
                }
            }.getOrNull()
            if (queried != null) return queried
        }
        return LocalLibrary.folderNameFromUri(treeUri.toString())
    }

    private fun writeCache(context: Context, entries: List<LocalEntry>) = synchronized(lock) {
        val target = cacheFile(context)
        val temp = File(target.parentFile, "$CACHE_FILE.${System.nanoTime()}.tmp")
        val encoded = LocalLibrary.encodeEntries(entries)
        runCatching {
            temp.writeText(encoded)
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
        }.onFailure {
            runCatching { temp.delete() }
        }
    }
}
