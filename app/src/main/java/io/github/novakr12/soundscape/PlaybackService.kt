package io.github.novakr12.soundscape

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.CacheBitmapLoader
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import org.json.JSONObject
import java.util.concurrent.RejectedExecutionException

object Playback {
    @Volatile
    var service: PlaybackService? = null
}

@OptIn(UnstableApi::class)
class PlaybackService : MediaLibraryService() {
    private lateinit var pagePlayer: PagePlayer
    internal lateinit var session: MediaLibrarySession
    private lateinit var library: CarLibrary
    internal val main = Handler(Looper.getMainLooper())
    private val reporter = Pools.serial("soundscape-report")
    private var discord: DiscordLink? = null
    private val equalizer = EqualizerAudioProcessor()
    private val spectrum = Spectrum()
    private var spectrumSent: ByteArray? = null
    private val showSpectrum = object : Runnable {
        override fun run() {
            if (!spectrum.on) return
            val target = pageController()
            if (target == null) {
                spectrum.on = false
                return
            }
            val bins = spectrum.latest.takeIf { native?.player?.isPlaying == true }
            if (bins != null && bins !== spectrumSent) {
                spectrumSent = bins
                session.sendCustomCommand(
                    target,
                    PlaybackBridge.EVENT_SPECTRUM,
                    Bundle().apply { putByteArray(PlaybackBridge.KEY_BINS, bins) },
                )
            }
            main.postDelayed(this, SPECTRUM_TICK_MS)
        }
    }

    @Volatile
    internal var native: NativePlayback? = null

    @Volatile
    internal var destroyed = false

    val playingNatively: Boolean get() = native?.live == true
    val playingForPage: Boolean
        get() {
            val running = native ?: return false
            return running.live && running.fromPage
        }

    override fun onCreate() {
        super.onCreate()
        equalizer.update(Settings(this).equalizer)
        pagePlayer = PagePlayer(
            Looper.getMainLooper(),
            send = ::sendRunInPage,
            busy = { native != null },
            onItems = ::playFromCar,
            where = { name -> getString(R.string.playing_on, name) },
        )
        library = CarLibrary(this, ::handleCustomCommand)
        val opens = PendingIntent.getActivity(
            this,
            0,
            Intent(this, PlayerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val bitmapLoader = CacheBitmapLoader(
            DataSourceBitmapLoader.Builder(this)
                .setDataSourceFactory(DefaultDataSource.Factory(this, withTokenForOwnOrigin()))
                .setMaximumOutputDimension(MAX_ARTWORK_DIM_PX)
                .build(),
        )
        session = MediaLibrarySession.Builder(this, pagePlayer, library)
            .setSessionActivity(opens)
            .setBitmapLoader(bitmapLoader)
            .build()
        Playback.service = this
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession = session

    private fun handleCustomCommand(command: SessionCommand, args: Bundle): ListenableFuture<SessionResult>? {
        val result = when (command.customAction) {
            PlaybackBridge.ACTION_SHOW_PAGE -> {
                val state = args.getString(PlaybackBridge.KEY_STATE_JSON)?.let(Bridge::parse)
                val server = args.getString(PlaybackBridge.KEY_SERVER) ?: ""
                showPage(state, server)
                SessionResult(SessionResult.RESULT_SUCCESS)
            }
            PlaybackBridge.ACTION_TAKE_OVER -> {
                val state = Bridge.parse(args.getString(PlaybackBridge.KEY_STATE_JSON))
                val server = args.getString(PlaybackBridge.KEY_SERVER)
                if (state == null || server.isNullOrEmpty()) {
                    SessionResult(SessionError.ERROR_BAD_VALUE)
                } else {
                    val token = args.getString(PlaybackBridge.KEY_TOKEN) ?: ""
                    val readAt = args.getLong(PlaybackBridge.KEY_READ_AT, SystemClock.elapsedRealtime())
                    takeOver(state, server, token, readAt)
                    SessionResult(SessionResult.RESULT_SUCCESS)
                }
            }
            PlaybackBridge.ACTION_OBEY_PAGE -> {
                val item = args.getString(PlaybackBridge.KEY_COMMAND_JSON)
                    ?.let { raw -> runCatching { JSONObject(raw) }.getOrNull() }
                val parsed = Remote.command(item)
                if (parsed == null) {
                    SessionResult(SessionError.ERROR_BAD_VALUE)
                } else {
                    obeyPage(parsed)
                    SessionResult(SessionResult.RESULT_SUCCESS)
                }
            }
            PlaybackBridge.ACTION_TELL_PAGE -> {
                maybeRestoreQueue()
                val report = currentReportJson()
                tellPage()
                SessionResult(
                    SessionResult.RESULT_SUCCESS,
                    Bundle().apply { report?.let { putString(PlaybackBridge.KEY_REPORT_JSON, it) } },
                )
            }
            PlaybackBridge.ACTION_PLAY_DOWNLOADS -> {
                val json = args.getString(PlaybackBridge.KEY_TRACKS_FILE)
                    ?.let { QueueOps.consumeStagedTracks(filesDir, it) }
                    ?: args.getString(PlaybackBridge.KEY_TRACKS_JSON)
                val tracks = PlaybackCodecs.decodeTracks(json)
                val index = args.getInt(PlaybackBridge.KEY_INDEX, 0)
                if (tracks.isEmpty()) {
                    SessionResult(SessionError.ERROR_BAD_VALUE)
                } else {
                    playDownloads(tracks, index)
                    SessionResult(SessionResult.RESULT_SUCCESS)
                }
            }
            PlaybackBridge.ACTION_HAND_BACK_STATE -> {
                val back = handBackState()
                SessionResult(
                    SessionResult.RESULT_SUCCESS,
                    Bundle().apply {
                        back?.let { putString(PlaybackBridge.KEY_HAND_BACK_JSON, PlaybackCodecs.encodeHandBack(it)) }
                    },
                )
            }
            PlaybackBridge.ACTION_HAND_BACK_START -> {
                startHandBack()
                SessionResult(SessionResult.RESULT_SUCCESS)
            }
            PlaybackBridge.ACTION_HAND_BACK_ABANDON -> {
                abandonHandBack()
                SessionResult(SessionResult.RESULT_SUCCESS)
            }
            PlaybackBridge.ACTION_HAND_BACK_FINISH -> {
                finishHandBack()
                SessionResult(SessionResult.RESULT_SUCCESS)
            }
            PlaybackBridge.ACTION_WATCH_SPECTRUM -> {
                watchSpectrum(args.getBoolean(PlaybackBridge.KEY_ON))
                SessionResult(SessionResult.RESULT_SUCCESS)
            }
            PlaybackBridge.ACTION_SAVE_QUEUE -> {
                val id = args.getString(PlaybackBridge.KEY_REQUEST_ID) ?: ""
                val name = args.getString(PlaybackBridge.KEY_NAME) ?: ""
                saveQueueAsPlaylist(id, name)
                SessionResult(SessionResult.RESULT_SUCCESS)
            }
            else -> return null
        }
        return Futures.immediateFuture(result)
    }

    private fun pageController(): MediaSession.ControllerInfo? {
        if (!::session.isInitialized) return null
        return session.connectedControllers.lastOrNull { controller ->
            controller.packageName == packageName &&
                controller.connectionHints.getBoolean(PlaybackBridge.HINT_PAGE_CLIENT, false)
        }
    }

    internal fun sendRunInPage(script: String) {
        if (destroyed) return
        val target = pageController() ?: return
        session.sendCustomCommand(
            target,
            PlaybackBridge.EVENT_RUN_IN_PAGE,
            Bundle().apply { putString(PlaybackBridge.KEY_SCRIPT, script) },
        )
    }

    internal fun sendReportToPage(json: String) {
        if (destroyed) return
        val target = pageController() ?: return
        session.sendCustomCommand(
            target,
            PlaybackBridge.EVENT_REPORT_TO_PAGE,
            Bundle().apply { putString(PlaybackBridge.KEY_REPORT_JSON, json) },
        )
    }

    private fun watchSpectrum(on: Boolean) {
        main.removeCallbacks(showSpectrum)
        spectrum.on = on && !destroyed
        spectrumSent = null
        if (spectrum.on) main.post(showSpectrum)
    }

    internal fun sendNativeState() {
        if (destroyed) return
        val target = pageController() ?: return
        session.sendCustomCommand(
            target,
            PlaybackBridge.EVENT_NATIVE_STATE,
            Bundle().apply {
                putBoolean(PlaybackBridge.KEY_PLAYING_NATIVELY, playingNatively)
                putBoolean(PlaybackBridge.KEY_PLAYING_FOR_PAGE, playingForPage)
            },
        )
    }

    internal fun requestReadPage(reply: (PageState?) -> Unit) {
        if (destroyed) {
            reply(null)
            return
        }
        val target = pageController()
        if (target == null) {
            reply(null)
            return
        }
        val future = session.sendCustomCommand(target, PlaybackBridge.EVENT_READ_PAGE, Bundle.EMPTY)
        future.addListener({
            val raw = runCatching { future.get().extras.getString(PlaybackBridge.KEY_STATE_JSON) }.getOrNull()
            reply(Bridge.parse(raw))
        }, ContextCompat.getMainExecutor(this))
    }

    fun showPage(state: PageState?, server: String) {
        if (destroyed || !::pagePlayer.isInitialized) return
        pagePlayer.show(state, server)
        if (!playingNatively) updateDiscord()
    }

    fun refreshDiscord() {
        updateDiscord(force = true)
    }

    fun stopNative(saveQueue: Boolean = true) {
        handingBack = false
        val running = native ?: return
        native = null
        if (::session.isInitialized && ::pagePlayer.isInitialized && session.player === running.player) {
            session.player = pagePlayer
        }
        running.release(saveQueue = saveQueue)
        sendNativeState()
    }

    fun clearLibrary() {
        if (::library.isInitialized) library.clear()
    }

    fun applyEqualizer() {
        equalizer.update(Settings(this).equalizer)
    }

    fun clearSavedQueue() {
        QueueOps.clearFile(filesDir)
        onReporter { QueueOps.clearFile(filesDir) }
    }

    private fun maybeRestoreQueue() {
        if (destroyed || native != null) return
        val settings = Settings(this)
        val token = settings.token?.takeIf { it.isNotEmpty() } ?: return
        val server = settings.server?.takeIf { it.isNotEmpty() } ?: return
        val saved = QueueOps.loadFile(filesDir, server) ?: return
        settings.shuffle = saved.shuffle
        val volume = settings.volume ?: DEFAULT_VOLUME
        start(
            state = PageState(
                tracks = saved.tracks,
                position = saved.position,
                time = saved.time,
                duration = null,
                playing = false,
                volume = volume,
                repeat = saved.repeat,
            ),
            server = server,
            token = token,
            fromPage = false,
            catchUp = false,
            playWhenReady = false,
            restored = true,
            savedUnshuffled = saved.unshuffled,
        )
    }

    private fun saveQueueAsPlaylist(id: String, name: String) {
        if (destroyed || id.isEmpty()) return
        val trimmed = name.trim()
        if (trimmed.isEmpty()) {
            sendRunInPage(Bridge.queueSaved(QueueOps.playlistErrorDetail(id, "Give the playlist a name.")))
            return
        }
        val running = native
        val queueTracks = running?.tracks?.toList().orEmpty()
        if (queueTracks.isEmpty()) {
            sendRunInPage(Bridge.queueSaved(QueueOps.playlistErrorDetail(id, "The queue is empty.")))
            return
        }
        val settings = Settings(this)
        val targetServer = running?.server?.takeIf { it != OFFLINE } ?: settings.server?.takeIf { it.isNotEmpty() }
        val targetToken = running?.token?.takeIf { it.isNotEmpty() } ?: settings.token
        if (targetServer == null || targetToken.isNullOrEmpty()) {
            sendRunInPage(Bridge.queueSaved(QueueOps.playlistErrorDetail(id, "Log in to save playlists.")))
            return
        }
        val body = QueueOps.playlistRequestBody(trimmed, queueTracks)
        try {
            Pools.io.execute {
                val answer = runCatching {
                    Net.postJson(
                        address = "$targetServer/api/music/queue-playlist",
                        body = body,
                        token = targetToken,
                        connectTimeoutMs = 10_000,
                        readTimeoutMs = 30_000,
                        readResponse = true,
                        readError = true,
                    )
                }.getOrNull()
                val detail = QueueOps.playlistResultDetail(id, trimmed, answer)
                main.post {
                    if (!destroyed) sendRunInPage(Bridge.queueSaved(detail))
                }
            }
        } catch (_: RejectedExecutionException) {
            sendRunInPage(Bridge.queueSaved(QueueOps.playlistErrorDetail(id, "Could not save playlist.")))
        }
    }

    internal fun updateDiscord(force: Boolean = false) {
        if (destroyed) return
        val settings = Settings(this)
        val wanted = settings.discord && settings.discordAppId?.let(Discord::validAppId) == true
        if (!wanted) {
            discord?.stop()
            discord = null
            return
        }
        val link = discord ?: DiscordLink(this).also { discord = it }
        link.update(currentDiscord(), force = force)
    }

    private fun currentDiscord(): DiscordSource? {
        val running = native
        if (running != null && running.live) return running.discordSource()
        if (!::pagePlayer.isInitialized) return null
        val state = pagePlayer.shown
        if (state != null && state.remote == null && state.playing) {
            val track = state.current
            val settings = Settings(this)
            return DiscordSource(
                playing = DiscordPlaying(
                    song = DiscordSong(track.title, track.artist, track.album),
                    position = state.time,
                    length = state.duration ?: track.duration,
                    art = track.cover,
                ),
                server = settings.server,
                token = settings.token,
            )
        }
        return null
    }

    fun takeOver(state: PageState, server: String, token: String, readAt: Long) {
        if (destroyed || state.remote != null) return
        native?.let {
            if (it.live || it.fromPage || it.player.playbackState != Player.STATE_IDLE) return
            stopNative(saveQueue = false)
        }
        start(state, server, token, fromPage = true, catchUp = state.playing).since =
            Bridge.readMoment(readAt, SystemClock.elapsedRealtime())
    }

    fun obeyPage(command: RemoteCommand) {
        if (destroyed) return
        native?.let {
            it.obeyHere(command)
            return
        }
        val take = when (command) {
            is RemoteCommand.Take -> command
            is RemoteCommand.Enqueue -> RemoteCommand.Take(listOf(command.track), 0, 0.0, true)
            else -> return
        }
        val settings = Settings(this)
        val server = settings.server ?: return
        val volume = settings.volume ?: pagePlayer.shown?.volume ?: DEFAULT_VOLUME
        val state = PageState(take.tracks, take.position, take.time, null, take.playing, volume, "off")
        start(state, server, settings.token.orEmpty(), fromPage = false, playWhenReady = take.playing)
        tellPage()
    }

    private fun currentReportJson(): String? {
        if (destroyed || !::pagePlayer.isInitialized) return null
        return native?.report() ?: Remote.report(
            Settings(this).deviceId,
            Remote.deviceName(Build.MODEL),
            RemoteSnapshot(
                null,
                false,
                0.0,
                null,
                Settings(this).volume ?: pagePlayer.shown?.volume ?: DEFAULT_VOLUME,
            ),
        )
    }

    fun tellPage() {
        val json = currentReportJson() ?: return
        sendReportToPage(json)
    }

    fun playDownloads(tracks: List<BridgeTrack>, at: Int) {
        if (destroyed || tracks.isEmpty()) return
        stopNative()
        sendRunInPage(Bridge.command("pause"))
        val settings = Settings(this)
        val volume = settings.volume ?: pagePlayer.shown?.volume ?: DEFAULT_VOLUME
        val state = PageState(tracks, at.coerceIn(tracks.indices), 0.0, null, true, volume, "off")
        start(state, settings.server ?: OFFLINE, settings.token.orEmpty(), fromPage = false)
    }

    private fun playFromCar(items: List<MediaItem>, index: Int, positionMs: Long) {
        if (destroyed) return
        val tracks = items.mapNotNull { Car.trackFrom(it.mediaMetadata.extras?.getString(CarLibrary.TRACK)) }
        val at = index.coerceAtLeast(0)
        if (tracks.isEmpty() || tracks.size != items.size || at !in tracks.indices) return
        val time = positionMs.coerceAtLeast(0) / 1000.0
        native?.let {
            it.replace(tracks, at, time, true)
            return
        }
        val settings = Settings(this)
        val server = settings.server ?: OFFLINE
        val token = settings.token.orEmpty()
        val volume = settings.volume ?: pagePlayer.shown?.volume ?: DEFAULT_VOLUME
        sendRunInPage(Bridge.command("pause"))
        start(PageState(tracks, at, time, null, true, volume, "off"), server, token, fromPage = false).replaced = true
    }

    private fun start(
        state: PageState,
        server: String,
        token: String,
        fromPage: Boolean,
        catchUp: Boolean = false,
        playWhenReady: Boolean = true,
        restored: Boolean = false,
        savedUnshuffled: List<BridgeTrack>? = null,
    ): NativePlayback {
        val sink = DefaultAudioSink.Builder(this)
            .setAudioProcessors(arrayOf(equalizer))
            .build()
        val renderersFactory = RenderersFactory { eventHandler, _, audioListener, _, _ ->
            arrayOf(
                object : MediaCodecAudioRenderer(
                    this,
                    MediaCodecSelector.DEFAULT,
                    true,
                    eventHandler,
                    audioListener,
                    SpectrumSink(sink, spectrum),
                ) {
                    override fun getDurationToProgressUs(
                        positionUs: Long,
                        elapsedRealtimeUs: Long,
                        isOnBufferAvailableListenerRegistered: Boolean,
                    ): Long {
                        val wait = super.getDurationToProgressUs(
                            positionUs,
                            elapsedRealtimeUs,
                            isOnBufferAvailableListenerRegistered,
                        )
                        return if (getState() == Renderer.STATE_STARTED) spectrum.wakeWithinUs(wait) else wait
                    }
                },
            )
        }
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15_000, 30_000, 2_500, 5_000)
            .setTargetBufferBytes(EXO_TARGET_BUFFER_BYTES)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()
        val player = ExoPlayer.Builder(this, renderersFactory)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(DefaultMediaSourceFactory(this).setDataSourceFactory(Downloads.playing(this)))
            .setAudioAttributes(MUSIC, !catchUp)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        player.setMediaItems(itemsFor(server, state.tracks), state.position, (state.time * 1000).toLong())
        player.repeatMode = Bridge.repeatMode(state.repeat)
        val running = NativePlayback(this, player, state, server, token, fromPage)
        if (restored) {
            running.unshuffled = savedUnshuffled
        }
        native = running
        player.addListener(running)
        player.volume = if (catchUp) 0f else running.volumeAt(state.position)
        if (!fromPage) session.player = player
        if (!restored) {
            player.prepare()
            if (Settings(this).shuffle) running.setShuffle(true)
        }
        running.syncing = catchUp
        running.since = SystemClock.elapsedRealtime()
        player.playWhenReady = playWhenReady
        if (fromPage) main.postDelayed({ if (native === running && !running.live) giveUp(running) }, TAKE_OVER_WITHIN_MS)
        return running
    }

    @Volatile
    var handingBack = false
        private set

    fun handBackState(): HandBack? {
        if (handingBack) return null
        val running = native?.takeIf { it.live } ?: return null
        val player = running.player
        return HandBack(
            player.currentMediaItemIndex,
            player.currentPosition / 1000.0,
            player.playWhenReady,
            running.tracks.takeIf { running.replaced },
            System.currentTimeMillis().takeIf { player.isPlaying },
        )
    }

    fun startHandBack() {
        handingBack = true
    }

    fun abandonHandBack() {
        handingBack = false
    }

    fun finishHandBack() {
        stopNative()
    }

    internal fun itemsFor(server: String, tracks: List<BridgeTrack>) =
        tracks.map { CarLibrary.playableItem(this, server, it) }

    internal fun giveUp(running: NativePlayback) {
        if (native !== running) return
        stopNative()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!playingNatively || native?.player?.playWhenReady != true) {
            if (::pagePlayer.isInitialized) pagePlayer.show(null, "")
            stopSelf()
        }
    }

    override fun onDestroy() {
        destroyed = true
        spectrum.on = false
        main.removeCallbacksAndMessages(null)
        val running = native
        native = null
        running?.release(notify = false)
        discord?.stop()
        discord = null
        if (::session.isInitialized) session.release()
        if (::library.isInitialized) library.release()
        if (::pagePlayer.isInitialized) pagePlayer.release()
        reporter.shutdown()
        if (Playback.service === this) Playback.service = null
        super.onDestroy()
    }

    private fun withTokenForOwnOrigin(): DataSource.Factory {
        val app = applicationContext
        val http = DefaultHttpDataSource.Factory().setUserAgent(Net.userAgent)
        return ResolvingDataSource.Factory(http) { dataSpec ->
            val settings = Settings(app)
            val token = settings.token
            val expectedOrigin = settings.server?.let(Server::origin)
            val requestOrigin = Server.origin(dataSpec.uri.toString())
            if (!token.isNullOrEmpty() && expectedOrigin != null && requestOrigin == expectedOrigin) {
                val headers = HashMap(dataSpec.httpRequestHeaders)
                headers["Authorization"] = "Token $token"
                dataSpec.buildUpon().setHttpRequestHeaders(headers).build()
            } else {
                dataSpec
            }
        }
    }

    internal fun onReporter(work: () -> Unit) {
        if (destroyed) return
        try {
            reporter.execute(work)
        } catch (_: RejectedExecutionException) {
        }
    }

    internal fun report(kind: String, track: BridgeTrack, server: String, token: String) {
        val app = applicationContext
        val playedAt = System.currentTimeMillis() / 1000
        onReporter {
            if (LocalLibrary.isLocalTrackId(track.trackId)) {
                if (kind == "play" && token.isNotEmpty() && server != OFFLINE) {
                    OfflinePlays.add(app, track, playedAt)
                    OfflinePlays.send(app)
                }
                return@onReporter
            }
            val sent = token.isNotEmpty() && server != OFFLINE && runCatching {
                val body = JSONObject().put("trackId", track.trackId)
                track.songId?.let { body.put("songId", it) }
                val status = Net.postJson(
                    address = "$server/api/$kind",
                    body = body.toString(),
                    token = token,
                    connectTimeoutMs = 10_000,
                    readTimeoutMs = 10_000,
                    readResponse = false,
                ).status
                status in 200..299 || status == 404
            }.getOrDefault(false)
            if (kind != "play") return@onReporter
            if (sent) {
                OfflinePlays.send(app)
            } else {
                OfflinePlays.add(app, track, playedAt)
            }
        }
    }

    companion object {
        private const val SPECTRUM_TICK_MS = 16L
        private const val TAKE_OVER_WITHIN_MS = 12_000L
        private const val MAX_ARTWORK_DIM_PX = 512
        private const val EXO_TARGET_BUFFER_BYTES = 4 * 1024 * 1024
        internal val MUSIC: AudioAttributes =
            AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build()
        private const val OFFLINE = CarLibrary.OFFLINE
        private const val DEFAULT_VOLUME = 0.8
    }
}
