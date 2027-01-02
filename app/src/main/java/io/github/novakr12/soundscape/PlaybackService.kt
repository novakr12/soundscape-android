package io.github.novakr12.soundscape

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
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
    private var stopOutputEq: (() -> Unit)? = null
    private var outputDevice: OutputDevice? = null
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
            // Compare by reference so unchanged FFT frames aren't re-sent over MediaSession IPC.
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

    private var followed: RemoteWatch? = null
    private var followedId: String? = null
    private var followedPlays: Boolean? = null
    private val stopFollowing = Runnable { followDevice(null) }

    @Volatile
    internal var native: NativePlayback? = null

    @Volatile
    internal var pageVisible = false
        private set

    @Volatile
    internal var destroyed = false

    val playingNatively: Boolean get() = native?.live == true

    override fun onCreate() {
        super.onCreate()
        equalizer.update(Settings(this).equalizer)
        stopOutputEq = AudioOutputEq.register(this, ::switchEqualizerToOutput)
        pagePlayer = PagePlayer(
            Looper.getMainLooper(),
            send = ::steerPage,
            busy = { native != null && followed == null },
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
        // Only attach the auth token to our own server origin so external artwork URLs never see it.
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
            PlaybackBridge.ACTION_FOLLOW_DEVICE -> {
                followDevice(args.getString(PlaybackBridge.KEY_DEVICE_ID))
                SessionResult(SessionResult.RESULT_SUCCESS)
            }
            PlaybackBridge.ACTION_OBEY_PAGE -> {
                val raw = args.getString(PlaybackBridge.KEY_COMMAND_FILE)
                    ?.let { QueueOps.consumeStagedCommand(cacheDir, it) }
                    ?: args.getString(PlaybackBridge.KEY_COMMAND_JSON)
                val item = raw?.let { runCatching { JSONObject(it) }.getOrNull() }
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
                // A reloaded page has forgotten that the native player speaks for this device.
                native?.takeIf { it.live }?.holdPage()
                val settings = Settings(this)
                if (settings.hasEqualizer) {
                    sendRunInPage(Remote.equalizerScript(settings.equalizer))
                } else {
                    sendRunInPage(Remote.ASK_EQUALIZER)
                }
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
            PlaybackBridge.ACTION_WATCH_SPECTRUM -> {
                pageVisible = args.getBoolean(PlaybackBridge.KEY_VISIBLE)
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
            },
        )
    }

    fun showPage(state: PageState?, server: String) {
        if (destroyed || !::pagePlayer.isInitialized) return
        pagePlayer.show(state, server)
        if (!playingNatively) updateDiscord()
    }

    fun refreshDiscord() {
        updateDiscord(force = true)
    }

    fun stopNative(saveQueue: Boolean = true, leave: Boolean = true) {
        val running = native ?: return
        native = null
        choosePlayer()
        running.release(saveQueue = saveQueue, leave = leave)
        sendNativeState()
    }

    internal fun choosePlayer() {
        if (destroyed || !::session.isInitialized) return
        val phone = native?.player
        val phoneActive = phone != null && phone.playWhenReady && phone.playbackState != Player.STATE_ENDED
        val elsewhere = followed != null && pagePlayer.shown != null && !phoneActive
        val wanted = if (phone == null || elsewhere) pagePlayer else phone
        if (session.player !== wanted) session.player = wanted
    }

    private fun steerPage(name: String, value: Double?) {
        followed?.command(name, value) ?: sendRunInPage(Bridge.command(name, value))
    }

    fun followDevice(id: String?) {
        if (destroyed || id == followedId) return
        main.removeCallbacks(stopFollowing)
        followed?.stop()
        followed = null
        followedId = null
        followedPlays = null
        pagePlayer.show(null, "")
        val settings = Settings(this)
        val server = settings.server
        val token = settings.token
        if (id != null && server != null && token != null) {
            followedId = id
            followed = RemoteWatch(server, token, id) { showFollowed(it, server) }.also { it.start() }
        }
        choosePlayer()
    }

    private fun showFollowed(state: PageState?, server: String) {
        val playing = state?.playing == true
        if (playing || followedPlays != false) {
            main.removeCallbacks(stopFollowing)
            main.postDelayed(stopFollowing, if (playing) FOLLOWED_LOST_AFTER_MS else FOLLOWED_QUIET_FOR_MS)
        }
        followedPlays = playing
        pagePlayer.show(state, server)
        choosePlayer()
    }

    fun trimLibrary() {
        if (::library.isInitialized) library.trim()
    }

    fun clearLibrary() {
        if (::library.isInitialized) library.clear()
    }

    fun applyEqualizer() {
        val settings = Settings(this)
        val state = settings.equalizer
        equalizer.update(state)
        rememberEqualizerForOutput(settings, state)
    }

    private fun switchEqualizerToOutput(device: OutputDevice) {
        outputDevice = device
        val settings = Settings(this)
        if (!settings.autoSwitchEqByOutput) return
        val saved = settings.equalizerForOutput(device.key) ?: return
        equalizer.update(saved)
        settings.equalizer = saved
        sendRunInPage(Remote.equalizerScript(saved))
    }

    private fun rememberEqualizerForOutput(settings: Settings, state: EqualizerState) {
        if (!settings.autoSwitchEqByOutput) return
        val key = currentOutputKey() ?: return
        settings.setEqualizerForOutput(key, state)
    }

    private fun currentOutputKey(): String? {
        outputDevice?.let { return it.key }
        val device = AudioOutputEq.currentOutput(this) ?: return null
        outputDevice = device
        return device.key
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

    internal fun credentialsChanged(running: NativePlayback, settings: Settings = Settings(this)): Boolean {
        val wantedServer = settings.server ?: OFFLINE
        val wantedToken = settings.token.orEmpty()
        return running.server != wantedServer || running.token != wantedToken
    }

    fun obeyPage(command: RemoteCommand) {
        if (destroyed) return
        val settings = Settings(this)
        native?.let { running ->
            if (command is RemoteCommand.Take && credentialsChanged(running, settings)) {
                stopNative(saveQueue = false, leave = false)
            } else {
                renewNative()?.let {
                    it.obeyHere(command)
                    return
                }
            }
        }
        val take = when (command) {
            is RemoteCommand.Take -> command
            is RemoteCommand.Enqueue -> RemoteCommand.Take(listOf(command.track), 0, 0.0, true)
            else -> return
        }
        val server = settings.server ?: return
        val volume = settings.volume ?: pagePlayer.shown?.volume ?: DEFAULT_VOLUME
        val state = PageState(take.tracks, take.position, take.time, null, take.playing, volume, "off")
        start(state, server, settings.token.orEmpty(), playWhenReady = take.playing)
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
        stopNative(leave = false)
        sendRunInPage(Bridge.command("pause"))
        val settings = Settings(this)
        val volume = settings.volume ?: pagePlayer.shown?.volume ?: DEFAULT_VOLUME
        val state = PageState(tracks, at.coerceIn(tracks.indices), 0.0, null, true, volume, "off")
        start(state, settings.server ?: OFFLINE, settings.token.orEmpty())
    }

    /** Goes on with the same music on a player that uses the current server and login. */
    internal fun restartNative(running: NativePlayback): NativePlayback? {
        if (destroyed) return null
        val state = running.pageState()
        val loaded = running.player.playbackState != Player.STATE_IDLE
        stopNative(saveQueue = false, leave = false)
        val settings = Settings(this)
        start(
            state,
            settings.server ?: OFFLINE,
            settings.token.orEmpty(),
            playWhenReady = state.playing,
            restored = true,
            savedUnshuffled = running.unshuffled,
        )
        return native?.also {
            it.continueFrom(running)
            if (loaded) it.player.prepare()
        }
    }

    /** The native player, restarted when it still has an older login, or null when its music is from another server. */
    internal fun renewNative(): NativePlayback? {
        val running = native ?: return null
        val settings = Settings(this)
        if (!credentialsChanged(running, settings)) return running
        if ((running.server != OFFLINE && running.server != settings.server) || running.player.mediaItemCount == 0) {
            stopNative(saveQueue = false)
            return null
        }
        return restartNative(running)
    }

    private fun playFromCar(items: List<MediaItem>, index: Int, positionMs: Long) {
        if (destroyed) return
        val tracks = items.mapNotNull { Car.trackFrom(it.mediaMetadata.extras?.getString(CarLibrary.TRACK)) }
        val at = index.coerceAtLeast(0)
        if (tracks.isEmpty() || tracks.size != items.size || at !in tracks.indices) return
        val time = positionMs.coerceAtLeast(0) / 1000.0
        val settings = Settings(this)
        native?.let { running ->
            if (credentialsChanged(running, settings)) {
                stopNative(saveQueue = false, leave = false)
            } else {
                running.replace(tracks, at, time, true)
                return
            }
        }
        val server = settings.server ?: OFFLINE
        val token = settings.token.orEmpty()
        val volume = settings.volume ?: pagePlayer.shown?.volume ?: DEFAULT_VOLUME
        sendRunInPage(Bridge.command("pause"))
        start(PageState(tracks, at, time, null, true, volume, "off"), server, token)
    }

    private fun start(
        state: PageState,
        server: String,
        token: String,
        playWhenReady: Boolean = true,
        restored: Boolean = false,
        savedUnshuffled: List<BridgeTrack>? = null,
    ) {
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
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(this)
                    .setDataSourceFactory(Downloads.playing(this) { trackId, transcoding, isPreview ->
                        native?.let { running ->
                            running.transcoding.run {
                                if (transcoding == null) remove(trackId) else put(trackId, transcoding)
                            }
                            running.previews[trackId] = isPreview
                            main.post { running.onStreamOpened(trackId) }
                        }
                    })
                    .setLoadErrorHandlingPolicy(
                        PatientRetries({ native?.waitingUntil ?: 0L }) { error ->
                            native?.badStatus = error is HttpDataSource.InvalidResponseCodeException
                        },
                    ),
            )
            .setAudioAttributes(MUSIC, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        player.setMediaItems(itemsFor(server, state.tracks), state.position, (state.time * 1000).toLong())
        player.repeatMode = Bridge.repeatMode(state.repeat)
        val running = NativePlayback(this, player, state, server, token)
        if (restored) {
            running.unshuffled = savedUnshuffled
        }
        native = running
        player.addListener(running)
        player.volume = running.volumeAt(state.position)
        choosePlayer()
        if (!restored) {
            player.prepare()
            if (Settings(this).shuffle) running.setShuffle(true)
        }
        player.playWhenReady = playWhenReady
    }

    internal fun itemsFor(server: String, tracks: List<BridgeTrack>) =
        tracks.map { CarLibrary.playableItem(this, server, it) }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (::pagePlayer.isInitialized) followDevice(null)
        if (!playingNatively || native?.player?.playWhenReady != true) {
            if (::pagePlayer.isInitialized) pagePlayer.show(null, "")
            stopSelf()
        }
    }

    override fun onDestroy() {
        destroyed = true
        spectrum.on = false
        stopOutputEq?.invoke()
        stopOutputEq = null
        outputDevice = null
        main.removeCallbacksAndMessages(null)
        followed?.stop()
        followed = null
        val running = native
        native = null
        running?.release(notify = false, leave = true)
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
            if (kind == "play") {
                val canSend = token.isNotEmpty() && server != OFFLINE
                if (LocalLibrary.isLocalTrackId(track.trackId) && !canSend) return@onReporter
                OfflinePlays.add(app, track, playedAt)
                if (canSend) OfflinePlays.send(app)
                return@onReporter
            }
            if (LocalLibrary.isLocalTrackId(track.trackId) || token.isEmpty() || server == OFFLINE) return@onReporter
            runCatching {
                val body = JSONObject().put("trackId", track.trackId)
                track.songId?.let { body.put("songId", it) }
                Net.postJson(
                    address = "$server/api/$kind",
                    body = body.toString(),
                    token = token,
                    connectTimeoutMs = 10_000,
                    readTimeoutMs = 10_000,
                    readResponse = false,
                )
            }
        }
    }

    companion object {
        private const val SPECTRUM_TICK_MS = 16L
        private const val FOLLOWED_LOST_AFTER_MS = 150_000L
        private const val FOLLOWED_QUIET_FOR_MS = 10 * 60_000L
        private const val MAX_ARTWORK_DIM_PX = 512
        private const val EXO_TARGET_BUFFER_BYTES = 4 * 1024 * 1024
        internal val MUSIC: AudioAttributes =
            AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build()
        private const val OFFLINE = CarLibrary.OFFLINE
        private const val DEFAULT_VOLUME = 0.8
    }
}
