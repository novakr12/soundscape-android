package io.github.novakr12.soundscape

import android.content.Context
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheKeyFactory
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.offline.DownloadService
import androidx.media3.exoplayer.scheduler.Requirements
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

data class Stored(val track: BridgeTrack, val state: Int, val bytes: Long, val percent: Float)

internal data class DownloadVersion(val token: String, val version: Long)

@OptIn(UnstableApi::class)
object Downloads {
    private const val ADD_CHUNK_SIZE = 200
    private const val REMOVE_CHUNK_SIZE = 500
    private const val STREAMED = "streamed:"
    private const val TRANSCODING = "x-soundscape-transcoding"
    private val lock = Any()
    @Volatile
    internal var instanceToken: String = UUID.randomUUID().toString()
    private val version = AtomicLong(1L)
    private var appContext: Context? = null
    private var database: StandaloneDatabaseProvider? = null
    private var cache: SimpleCache? = null
    private var manager: DownloadManager? = null
    private val known = linkedMapOf<String, Download>()
    private val watchers = mutableSetOf<() -> Unit>()
    private var cachedStored: List<Stored>? = null
    private var cachedStates: Map<String, String>? = null
    private var cachedSummary: String? = null
    private var summaryCached = false

    private val remoteLock = Any()
    private var remoteStatesVersion: DownloadVersion? = null
    private var remoteStates = emptyMap<String, String>()
    private var remoteSummaryVersion: DownloadVersion? = null
    private var remoteSummary: String? = null
    private var remoteStoredVersion: DownloadVersion? = null
    private var remoteStored = emptyList<Stored>()
    private var observer: ContentObserver? = null

    fun cache(context: Context): SimpleCache = synchronized(lock) {
        cache ?: run {
            val app = context.applicationContext
            SimpleCache(File(app.filesDir, "downloads"), NoOpCacheEvictor(), databaseOf(app)).also { cache = it }
        }
    }

    private fun databaseOf(context: Context): StandaloneDatabaseProvider = synchronized(lock) {
        database ?: StandaloneDatabaseProvider(context.applicationContext).also { database = it }
    }

    private fun hasDownloadStore(context: Context): Boolean {
        synchronized(lock) {
            if (cache != null || manager != null) return true
        }
        val app = context.applicationContext
        val dir = File(app.filesDir, "downloads")
        if (dir.isDirectory && dir.list()?.isNotEmpty() == true) return true
        return app.getDatabasePath("exoplayer_internal.db").exists()
    }

    internal fun isReadyOrEmpty(context: Context): Boolean {
        synchronized(lock) {
            if (manager != null) return true
        }
        return !hasDownloadStore(context)
    }

    internal fun currentVersion(context: Context): DownloadVersion {
        val token = instanceToken
        if (!hasDownloadStore(context)) return DownloadVersion(token, 0L)
        manager(context)
        return DownloadVersion(token, version.get())
    }

    internal fun shouldAttachToken(uri: String, server: String?): Boolean {
        val expectedOrigin = server?.let(Server::origin) ?: return false
        return Server.origin(uri) == expectedOrigin
    }

    fun withToken(context: Context): DataSource.Factory {
        val app = context.applicationContext
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(Net.userAgent)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(60_000)
        val own = ResolvingDataSource.Factory(http) { dataSpec ->
            val settings = Settings(app)
            val token = settings.token
            val headers = HashMap(dataSpec.httpRequestHeaders)
            if (!headers.containsKey("Range")) {
                headers["Range"] = "bytes=0-"
            }
            if (!token.isNullOrEmpty() && shouldAttachToken(dataSpec.uri.toString(), settings.server)) {
                headers["Authorization"] = "Token $token"
            }
            dataSpec.buildUpon().setHttpRequestHeaders(headers).build()
        }
        return DataSource.Factory { HttpsRedirects(own.createDataSource()) }
    }

    // setAllowCrossProtocolRedirects would send the token to the other host, so the new address is opened afresh.
    internal class HttpsRedirects(private val source: DataSource) : DataSource by source {
        override fun getResponseHeaders(): Map<String, List<String>> = source.responseHeaders

        override fun open(dataSpec: DataSpec): Long = try {
            source.open(dataSpec)
        } catch (error: HttpDataSource.InvalidResponseCodeException) {
            val target = error.headerFields.entries
                .firstOrNull { it.key.equals("Location", ignoreCase = true) }?.value?.firstOrNull()
            if (error.responseCode !in 300..399 || target?.startsWith("https://", ignoreCase = true) != true) throw error
            source.close()
            source.open(dataSpec.withUri(target.toUri()))
        }
    }

    fun playing(context: Context, onOpened: (String, String?, Boolean) -> Unit): DataSource.Factory {
        val app = context.applicationContext
        val server = withToken(app)
        val downstream = DataSource.Factory {
            val quality by lazy { streamQuality(app) }
            val upstream = ResolvingDataSource.Factory(server) { spec ->
                spec.withUri(Bridge.withQuality(spec.uri.toString(), quality).toUri())
            }
            if (!hasDownloadStore(app)) {
                upstream.createDataSource()
            } else {
                downloadedFirst(cache(app), upstream).createDataSource()
            }
        }
        val source = androidx.media3.datasource.DefaultDataSource.Factory(app, downstream)
        return DataSource.Factory { Transcoded(source.createDataSource(), onOpened) }
    }

    internal class Transcoded(
        private val source: DataSource,
        private val onOpened: (String, String?, Boolean) -> Unit,
    ) : DataSource by source {
        constructor(source: DataSource, onOpened: (String, String?) -> Unit) :
            this(source, { trackId, transcoding, _ -> onOpened(trackId, transcoding) })

        override fun getResponseHeaders(): Map<String, List<String>> = source.responseHeaders

        override fun open(dataSpec: DataSpec): Long {
            val length = source.open(dataSpec)
            dataSpec.key?.let { trackId ->
                val header = source.responseHeaders.entries.firstOrNull { it.key.equals(TRANSCODING, ignoreCase = true) }
                val isPreview = Bridge.isPreviewStream(dataSpec.uri.toString(), source.uri?.toString())
                onOpened(trackId, header?.value?.firstOrNull(), isPreview)
            }
            return length
        }
    }

    internal fun downloadedFirst(cache: Cache, upstream: DataSource.Factory): CacheDataSource.Factory {
        var downloaded: Boolean? = null
        return CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(upstream)
            .setCacheWriteDataSinkFactory(null)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
            .setCacheKeyFactory { spec ->
                val key = CacheKeyFactory.DEFAULT.buildCacheKey(spec)
                val whole = downloaded ?: isWhole(cache, key).also { downloaded = it }
                if (whole) key else "$STREAMED$key"
            }
    }

    private fun isWhole(cache: Cache, key: String): Boolean {
        val length = ContentMetadata.getContentLength(cache.getContentMetadata(key))
        return length > 0 && cache.isCached(key, 0, length)
    }

    internal fun isOnPhone(context: Context, track: BridgeTrack): Boolean {
        val app = context.applicationContext
        return LocalLibrary.isLocalTrackId(track.trackId) ||
            (hasDownloadStore(app) && isWhole(cache(app), track.trackId))
    }

    private fun streamQuality(context: Context): Int {
        val network = context.getSystemService(ConnectivityManager::class.java)
        return if (network.isActiveNetworkMetered) Settings(context).mobileQuality else 0
    }

    fun prepareNext(context: Context, server: String, track: BridgeTrack, token: String?) {
        val app = context.applicationContext
        if (LocalLibrary.isLocalTrackId(track.trackId)) return
        Pools.io.execute {
            val quality = streamQuality(app)
            if (quality == 0 || isOnPhone(app, track)) return@execute
            runCatching {
                val connection = Net.open(
                    Bridge.withQuality(Bridge.streamAddress(server, track), quality),
                    token = token,
                    readTimeoutMs = 60_000,
                )
                try {
                    connection.setRequestProperty("Range", "bytes=0-0")
                    connection.responseCode
                } finally {
                    connection.disconnect()
                }
            }
        }
    }

    fun manager(context: Context): DownloadManager {
        synchronized(lock) {
            manager?.let { return it }
            val app = context.applicationContext
            appContext = app
            val made = DownloadManager(
                app,
                databaseOf(app),
                cache(app),
                withToken(app),
                Pools.bounded("soundscape-dl", 2),
            )
            made.maxParallelDownloads = 2
            made.requirements = requirements(Settings(app).downloadsWifiOnly)
            made.addListener(object : DownloadManager.Listener {
                override fun onInitialized(downloadManager: DownloadManager) {
                    reload(downloadManager)
                }

                override fun onDownloadChanged(
                    downloadManager: DownloadManager,
                    download: Download,
                    finalException: Exception?,
                ) {
                    synchronized(lock) {
                        known[download.request.id] = download
                        invalidateLocked()
                    }
                    tell()
                }

                override fun onDownloadRemoved(downloadManager: DownloadManager, download: Download) {
                    synchronized(lock) {
                        known.remove(download.request.id)
                        invalidateLocked()
                    }
                    tell()
                }
            })
            loadIndexLocked(made)
            manager = made
            return made
        }
    }

    private fun loadIndexLocked(downloadManager: DownloadManager) {
        known.clear()
        runCatching {
            downloadManager.downloadIndex.getDownloads().use { cursor ->
                while (cursor.moveToNext()) known[cursor.download.request.id] = cursor.download
            }
        }
        invalidateLocked()
    }

    private fun reload(downloadManager: DownloadManager) {
        val loaded = linkedMapOf<String, Download>()
        runCatching {
            downloadManager.downloadIndex.getDownloads().use { cursor ->
                while (cursor.moveToNext()) loaded[cursor.download.request.id] = cursor.download
            }
        }
        synchronized(lock) {
            known.clear()
            known.putAll(loaded)
            invalidateLocked()
        }
        tell()
    }

    private fun invalidateLocked() {
        cachedStored = null
        cachedStates = null
        cachedSummary = null
        summaryCached = false
        version.incrementAndGet()
    }

    private fun invalidateRemoteCache() {
        synchronized(remoteLock) {
            remoteStatesVersion = null
            remoteSummaryVersion = null
            remoteStoredVersion = null
        }
    }

    private fun storedLocked(): List<Stored> = cachedStored ?: known.values.mapNotNull { download ->
        val track = DownloadData.decode(download.request.data) ?: return@mapNotNull null
        Stored(track, download.state, download.bytesDownloaded, download.percentDownloaded)
    }.also { items -> if (!isDownloading(items)) cachedStored = items }

    fun isDownloading(items: List<Stored>) = items.any { it.state == Download.STATE_DOWNLOADING }

    private fun tell() {
        val current = synchronized(lock) { watchers.toList() }
        current.forEach { it() }
        appContext?.let { app ->
            runCatching { app.contentResolver.notifyChange(AppBridgeProvider.downloadsUri(app), null) }
        }
    }

    fun watch(context: Context, watcher: () -> Unit) {
        val app = context.applicationContext
        if (SoundscapeApp.isPlaybackProcess(app)) {
            synchronized(lock) { watchers += watcher }
            return
        }
        val register = synchronized(remoteLock) {
            val wasEmpty = watchers.isEmpty()
            synchronized(lock) { watchers += watcher }
            wasEmpty && observer == null
        }
        if (register) {
            val created = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) {
                    invalidateRemoteCache()
                    val current = synchronized(lock) { watchers.toList() }
                    current.forEach { it() }
                }
            }
            val registered = runCatching {
                app.contentResolver.registerContentObserver(AppBridgeProvider.downloadsUri(app), false, created)
                true
            }.getOrDefault(false)
            if (registered) {
                synchronized(remoteLock) {
                    if (watchers.isEmpty()) {
                        runCatching { app.contentResolver.unregisterContentObserver(created) }
                    } else {
                        observer = created
                    }
                }
            }
        }
    }

    fun unwatch(context: Context, watcher: () -> Unit) {
        val app = context.applicationContext
        if (SoundscapeApp.isPlaybackProcess(app)) {
            synchronized(lock) { watchers -= watcher }
            return
        }
        val toUnregister = synchronized(remoteLock) {
            synchronized(lock) { watchers -= watcher }
            if (watchers.isEmpty()) observer.also { observer = null } else null
        }
        toUnregister?.let { runCatching { app.contentResolver.unregisterContentObserver(it) } }
    }

    fun requirements(wifiOnly: Boolean) =
        Requirements(if (wifiOnly) Requirements.NETWORK_UNMETERED else Requirements.NETWORK)

    fun setWifiOnly(context: Context, wifiOnly: Boolean) {
        val app = context.applicationContext
        if (!SoundscapeApp.isPlaybackProcess(app)) {
            AppBridgeProvider.call(
                app,
                AppBridgeProvider.METHOD_DOWNLOADS_WIFI_ONLY,
                extras = Bundle().apply { putBoolean(AppBridgeProvider.KEY_WIFI_ONLY, wifiOnly) },
            )
            DownloadSyncWorker.refreshSchedule(app)
            return
        }
        Settings(app).downloadsWifiOnly = wifiOnly
        if (hasDownloadStore(app)) {
            try {
                DownloadService.sendSetRequirements(app, SongDownloadService::class.java, requirements(wifiOnly), false)
            } catch (_: IllegalStateException) {
                manager(app).requirements = requirements(wifiOnly)
            }
        }
    }

    internal fun shouldAddDownload(existingState: Int?): Boolean =
        existingState == null ||
            existingState == Download.STATE_FAILED ||
            existingState == Download.STATE_REMOVING

    fun add(context: Context, server: String, tracks: List<BridgeTrack>, background: Boolean = false) {
        if (tracks.isEmpty()) return
        val app = context.applicationContext
        if (!SoundscapeApp.isPlaybackProcess(app)) {
            tracks.chunked(ADD_CHUNK_SIZE).forEach { chunk ->
                AppBridgeProvider.call(
                    app,
                    AppBridgeProvider.METHOD_DOWNLOADS_ADD,
                    extras = Bundle().apply {
                        putString(AppBridgeProvider.KEY_SERVER, server)
                        putBoolean(AppBridgeProvider.KEY_BACKGROUND, background)
                        putString(AppBridgeProvider.KEY_TRACKS_JSON, PlaybackCodecs.encodeTracks(chunk))
                    },
                )
            }
            invalidateRemoteCache()
            return
        }
        val dm = manager(app)
        val quality = Settings(app).downloadQuality
        var added = false
        for (track in tracks) {
            val existing = synchronized(lock) { known[track.trackId] }
            if (!shouldAddDownload(existing?.state)) continue
            val startedAs = existing?.takeIf { it.state == Download.STATE_FAILED }
                ?.let { Bridge.qualityOf(it.request.uri.toString()) }
            val address = Bridge.withQuality(Bridge.streamAddress(server, track), startedAs ?: quality)
            val request = DownloadRequest.Builder(track.trackId, address.toUri())
                .setCustomCacheKey(track.trackId)
                .setData(DownloadData.encode(track))
                .build()
            dm.addDownload(request)
            added = true
        }
        if (!added) return
        if (background) dm.resumeDownloads() else startQueue(app)
    }

    fun resume(context: Context, background: Boolean = false) {
        val app = context.applicationContext
        if (!SoundscapeApp.isPlaybackProcess(app)) {
            AppBridgeProvider.call(
                app,
                AppBridgeProvider.METHOD_DOWNLOADS_RESUME,
                extras = Bundle().apply { putBoolean(AppBridgeProvider.KEY_BACKGROUND, background) },
            )
            return
        }
        if (!hasDownloadStore(app)) return
        val dm = manager(app)
        if (synchronized(lock) { known.values.none { !it.isTerminalState } }) return
        if (background) dm.resumeDownloads() else startQueue(app)
    }

    private fun startQueue(app: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && manager(app).notMetRequirements != 0) {
            manager(app).resumeDownloads()
            return
        }
        try {
            DownloadService.start(app, SongDownloadService::class.java)
        } catch (_: IllegalStateException) {
            manager(app).resumeDownloads()
        }
    }

    fun remove(context: Context, trackIds: List<String>) {
        if (trackIds.isEmpty()) return
        val app = context.applicationContext
        if (!SoundscapeApp.isPlaybackProcess(app)) {
            trackIds.chunked(REMOVE_CHUNK_SIZE).forEach { chunk ->
                AppBridgeProvider.call(
                    app,
                    AppBridgeProvider.METHOD_DOWNLOADS_REMOVE,
                    extras = Bundle().apply { putStringArrayList(AppBridgeProvider.KEY_TRACK_IDS, ArrayList(chunk)) },
                )
            }
            invalidateRemoteCache()
            return
        }
        if (!hasDownloadStore(app)) return
        manager(app)
        for (id in trackIds) {
            if (synchronized(lock) { known.containsKey(id) }) {
                DownloadService.sendRemoveDownload(app, SongDownloadService::class.java, id, false)
            }
        }
    }

    fun removeAll(context: Context) {
        val app = context.applicationContext
        if (!SoundscapeApp.isPlaybackProcess(app)) {
            AppBridgeProvider.call(app, AppBridgeProvider.METHOD_DOWNLOADS_REMOVE_ALL)
            invalidateRemoteCache()
            return
        }
        if (!hasDownloadStore(app)) return
        DownloadService.sendRemoveAllDownloads(app, SongDownloadService::class.java, false)
    }

    private fun sinceBundle(since: DownloadVersion?): Bundle = Bundle().apply {
        if (since != null) {
            putLong(AppBridgeProvider.KEY_SINCE_VERSION, since.version)
            putString(AppBridgeProvider.KEY_SINCE_INSTANCE, since.token)
        } else {
            putLong(AppBridgeProvider.KEY_SINCE_VERSION, -1L)
        }
    }

    private fun readVersion(result: Bundle): DownloadVersion? {
        val next = result.getLong(AppBridgeProvider.KEY_VERSION, -1L)
        val token = result.getString(AppBridgeProvider.KEY_INSTANCE)
        return if (next >= 0L && !token.isNullOrEmpty()) DownloadVersion(token, next) else null
    }

    fun stored(context: Context): List<Stored> = storedWithVersion(context).first

    internal fun storedWithVersion(context: Context): Pair<List<Stored>, DownloadVersion?> {
        val app = context.applicationContext
        if (!SoundscapeApp.isPlaybackProcess(app)) {
            val since = synchronized(remoteLock) { if (isDownloading(remoteStored)) null else remoteStoredVersion }
            val result = AppBridgeProvider.call(
                app,
                AppBridgeProvider.METHOD_DOWNLOADS_STORED,
                extras = sinceBundle(since),
            ) ?: return synchronized(remoteLock) { remoteStored to remoteStoredVersion }
            if (result.getBoolean(AppBridgeProvider.KEY_UNCHANGED, false)) {
                return synchronized(remoteLock) { remoteStored to remoteStoredVersion }
            }
            val json = result.getString(AppBridgeProvider.KEY_JSON_FILE)
                ?.let { QueueOps.consumeStagedText(app.filesDir, QueueOps.DOWNLOADS_HANDOFF_PREFIX, it) }
                ?: result.getString(AppBridgeProvider.KEY_JSON)
            val parsed = PlaybackCodecs.decodeStoredList(json)
            val nextVersion = readVersion(result)
            synchronized(remoteLock) {
                remoteStored = parsed
                remoteStoredVersion = nextVersion
            }
            return parsed to nextVersion
        }
        val token = instanceToken
        if (!hasDownloadStore(app)) return emptyList<Stored>() to DownloadVersion(token, 0L)
        manager(app)
        return synchronized(lock) { storedLocked() to DownloadVersion(instanceToken, version.get()) }
    }

    fun states(context: Context): Map<String, String> = statesWithVersion(context).first

    internal fun statesIfChanged(
        context: Context,
        since: DownloadVersion?,
    ): Pair<Map<String, String>, DownloadVersion?>? {
        val app = context.applicationContext
        if (SoundscapeApp.isPlaybackProcess(app) && since != null && currentVersion(app) == since) {
            return null
        }
        val (map, latest) = statesWithVersion(app)
        return if (since != null && latest == since) null else map to latest
    }

    internal fun statesWithVersion(context: Context): Pair<Map<String, String>, DownloadVersion?> {
        val app = context.applicationContext
        if (!SoundscapeApp.isPlaybackProcess(app)) {
            val since = synchronized(remoteLock) { remoteStatesVersion }
            val result = AppBridgeProvider.call(
                app,
                AppBridgeProvider.METHOD_DOWNLOADS_STATES,
                extras = sinceBundle(since),
            ) ?: return synchronized(remoteLock) { remoteStates to remoteStatesVersion }
            if (result.getBoolean(AppBridgeProvider.KEY_UNCHANGED, false)) {
                return synchronized(remoteLock) { remoteStates to remoteStatesVersion }
            }
            val json = result.getString(AppBridgeProvider.KEY_JSON_FILE)
                ?.let { QueueOps.consumeStagedText(app.filesDir, QueueOps.DOWNLOADS_HANDOFF_PREFIX, it) }
                ?: result.getString(AppBridgeProvider.KEY_JSON)
            val parsed = PlaybackCodecs.decodeStringMap(json)
            val nextVersion = readVersion(result)
            synchronized(remoteLock) {
                remoteStates = parsed
                remoteStatesVersion = nextVersion
            }
            return parsed to nextVersion
        }
        val token = instanceToken
        if (!hasDownloadStore(app)) return emptyMap<String, String>() to DownloadVersion(token, 0L)
        manager(app)
        return synchronized(lock) {
            val map = cachedStates ?: storedLocked().mapNotNull { item ->
                when (item.state) {
                    Download.STATE_COMPLETED -> item.track.trackId to "done"
                    Download.STATE_FAILED -> item.track.trackId to "failed"
                    Download.STATE_REMOVING -> null
                    else -> item.track.trackId to "waiting"
                }
            }.toMap().also { cachedStates = it }
            map to DownloadVersion(instanceToken, version.get())
        }
    }

    fun summary(context: Context): String? = summaryWithVersion(context).first

    internal fun summaryWithVersion(context: Context): Pair<String?, DownloadVersion?> {
        val app = context.applicationContext
        if (!SoundscapeApp.isPlaybackProcess(app)) {
            val since = synchronized(remoteLock) { remoteSummaryVersion }
            val result = AppBridgeProvider.call(
                app,
                AppBridgeProvider.METHOD_DOWNLOADS_SUMMARY,
                extras = sinceBundle(since),
            ) ?: return synchronized(remoteLock) { remoteSummary to remoteSummaryVersion }
            if (result.getBoolean(AppBridgeProvider.KEY_UNCHANGED, false)) {
                return synchronized(remoteLock) { remoteSummary to remoteSummaryVersion }
            }
            val parsed = result.getString(AppBridgeProvider.KEY_SUMMARY)
            val nextVersion = readVersion(result)
            synchronized(remoteLock) {
                remoteSummary = parsed
                remoteSummaryVersion = nextVersion
            }
            return parsed to nextVersion
        }
        val token = instanceToken
        if (!hasDownloadStore(app)) return null to DownloadVersion(token, 0L)
        manager(app)
        return synchronized(lock) {
            val text = if (summaryCached) {
                cachedSummary
            } else {
                val done = storedLocked().filter { it.state == Download.STATE_COMPLETED }
                DownloadData.summary(done.size, done.sumOf { it.bytes }).also {
                    cachedSummary = it
                    summaryCached = true
                }
            }
            text to DownloadVersion(instanceToken, version.get())
        }
    }

    fun playable(context: Context): List<BridgeTrack> =
        stored(context).filter { it.state == Download.STATE_COMPLETED }.map { it.track }
}
