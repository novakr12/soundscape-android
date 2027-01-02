package io.github.novakr12.soundscape

import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.SystemClock
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

@OptIn(UnstableApi::class)
internal class NativePlayback(
    private val service: PlaybackService,
    val player: ExoPlayer,
    state: PageState,
    val server: String,
    val token: String,
) : Player.Listener {
    @Volatile
    var live = false
    var tracks = state.tracks
    private var volume = state.volume
    private var link: RemoteLink? = null
    private var heard = 0.0
    private var before: Double? = null
    private var counted = false
    private var announced = -1
    private var refilledAfter: String? = null
    private var refillingFor: String? = null
    private var refillRetryAt = 0L
    var unshuffled: List<BridgeTrack>? = null
    private var mutatingTimeline = false
    private var consecutiveErrors = 0

    @Volatile
    var waitingUntil = 0L
        private set

    @Volatile
    var badStatus = false
    val transcoding = ConcurrentHashMap<String, String>()
    val previews = ConcurrentHashMap<String, Boolean>()
    private var answersSince = 0L
    private var songIsBroken = false
    private val askAgain = Runnable { askServer() }
    private val network = service.getSystemService(ConnectivityManager::class.java)
    private var networkBack: ConnectivityManager.NetworkCallback? = null
    private var sleep = SleepClock()
    private var restoreVolumeOnResume = false
    private var lastQueueSaveAt = 0L
    private val sleepWake = object : Runnable {
        override fun run() {
            if (service.native !== this@NativePlayback) return
            val now = SystemClock.elapsedRealtime()
            val res = sleep.step(now, player.isPlaying)
            if (res.fading) {
                service.main.removeCallbacks(sleepFadeTick)
                service.main.post(sleepFadeTick)
            }
            if (res.changed) {
                if (!res.fading) player.pause()
                changed()
                return
            }
            sleep.remainingMs(now)?.let { delay ->
                if (delay > 0L) service.main.postDelayed(this, delay)
            }
        }
    }
    private val sleepFadeTick = object : Runnable {
        override fun run() {
            if (service.native !== this@NativePlayback) return
            val res = sleep.step(SystemClock.elapsedRealtime(), player.isPlaying)
            player.volume = volumeAt(player.currentMediaItemIndex)
            if (res.shouldPause) {
                player.volume = 0f
                player.pause()
                sleep.cancelFade()
                restoreVolumeOnResume = true
                changed()
                service.main.removeCallbacks(restoreVolumeLater)
                service.main.postDelayed(restoreVolumeLater, RESTORE_VOLUME_DELAY_MS)
                return
            }
            if (res.fading) {
                service.main.postDelayed(this, SleepClock.FADE_STEP_MS)
            }
        }
    }
    private val restoreVolumeLater = Runnable {
        if (service.native !== this@NativePlayback) return@Runnable
        if (restoreVolumeOnResume && !player.isPlaying) {
            restoreVolumeOnResume = false
            player.volume = volumeAt(player.currentMediaItemIndex)
        }
    }
    private val saveVolume = Runnable {
        if (service.native !== this@NativePlayback) return@Runnable
        Settings(service).volume = volume
    }
    private val saveQueueLater = Runnable {
        if (service.native !== this@NativePlayback) return@Runnable
        flushQueueSave(async = true)
    }
    private val tick = object : Runnable {
        override fun run() {
            if (service.native !== this@NativePlayback) return
            follow()
            keepGoing()
            service.updateDiscord()
            if (SystemClock.elapsedRealtime() - lastQueueSaveAt >= SAVE_QUEUE_EVERY_MS) {
                flushQueueSave(async = true)
            }
            if (player.isPlaying) {
                service.main.postDelayed(this, TICK_MS)
            }
        }
    }

    private fun keepGoing() {
        if (sleep.isAfterSong) return
        val index = player.currentMediaItemIndex
        if (index !in tracks.indices) return
        val left = player.mediaItemCount - index - 1
        val autoplay = Settings(service).autoplay
        if (!Radio.needsMore(autoplay, player.repeatMode == Player.REPEAT_MODE_OFF, left)) return
        val seed = tracks.getOrNull(index) ?: return
        val now = SystemClock.elapsedRealtime()
        if (seed.trackId == refilledAfter ||
            seed.trackId == refillingFor ||
            now < refillRetryAt ||
            token.isEmpty() ||
            server == CarLibrary.OFFLINE ||
            LocalLibrary.isLocalTrackId(seed.trackId)
        ) {
            return
        }
        refillingFor = seed.trackId
        val exclude = tracks.subList(index, tracks.size).mapNotNull { it.songId }
        val skipStart = (tracks.size - Radio.REMEMBERS).coerceAtLeast(0)
        val skipIds = tracks.subList(skipStart, tracks.size).map { it.trackId }
        val body = Radio.body(seed, exclude, skipIds)
        val levelling = Settings(service).levelling
        service.onReporter {
            val songs = runCatching { Radio.fetch(server, token, body, levelling) }.getOrNull()
            service.main.post {
                if (service.native !== this@NativePlayback) return@post
                if (refillingFor == seed.trackId) refillingFor = null
                if (songs.isNullOrEmpty()) {
                    refillRetryAt = SystemClock.elapsedRealtime() + REFILL_RETRY_MS
                    return@post
                }
                if (tracks.getOrNull(player.currentMediaItemIndex)?.trackId != seed.trackId) return@post
                refilledAfter = seed.trackId
                refillRetryAt = 0L
                enqueueAll(songs)
                changed()
            }
        }
    }

    private fun enqueueAll(songs: List<BridgeTrack>) {
        if (songs.isEmpty()) return
        val updated = ArrayList<BridgeTrack>(tracks.size + songs.size).apply {
            addAll(tracks)
            addAll(songs)
        }
        tracks = updated
        unshuffled = unshuffled?.let { it + songs }
        addToPlayer(player.mediaItemCount, service.itemsFor(server, songs))
        pruneHistory()
        scheduleSaveQueue()
    }

    private fun addToPlayer(at: Int, items: List<MediaItem>) {
        val ended = player.playbackState == Player.STATE_ENDED
        mutatingTimeline = true
        try {
            player.addMediaItems(at, items)
        } finally {
            mutatingTimeline = false
        }
        // An ended player stays on the finished song when songs are added.
        if (ended && player.hasNextMediaItem()) player.seekToNextMediaItem()
    }

    private fun pruneHistory() {
        val index = player.currentMediaItemIndex
        if (index <= MAX_HISTORY) return
        val drop = minOf(index - MAX_HISTORY, tracks.size, player.mediaItemCount)
        if (drop <= 0) return
        tracks = tracks.subList(drop, tracks.size).toList()
        announced = if (announced >= drop) announced - drop else -1
        mutatingTimeline = true
        try {
            player.removeMediaItems(0, drop)
        } finally {
            mutatingTimeline = false
        }
    }

    private fun goLive() {
        if (live || service.native !== this) return
        live = true
        service.choosePlayer()
        holdPage()
        service.sendNativeState()
        connect()
        announce()
        service.updateDiscord()
        service.main.post(tick)
    }

    fun holdPage() {
        service.sendRunInPage(Remote.holdScript(true))
        link?.reportSoon()
    }

    fun volumeAt(index: Int) =
        (Bridge.volumeGain(volume) * (tracks.getOrNull(index)?.level ?: 1.0) * sleep.fadeGain)
            .toFloat()
            .coerceIn(0f, 1f)

    private fun syncSleepOnResume() {
        service.main.removeCallbacks(sleepWake)
        val remaining = sleep.onResume(SystemClock.elapsedRealtime())
        if (remaining != null) {
            service.main.postDelayed(sleepWake, remaining)
        }
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        if (playWhenReady) {
            syncSleepOnResume()
            service.followDevice(null)
        }
        service.choosePlayer()
        if (!playWhenReady) stopWaiting()
        if (playWhenReady && player.playbackState == Player.STATE_IDLE) {
            player.prepare()
        }
        if (playWhenReady && restoreVolumeOnResume) {
            service.main.removeCallbacks(restoreVolumeLater)
            restoreVolumeOnResume = false
            player.volume = volumeAt(player.currentMediaItemIndex)
        }
        if (!playWhenReady && sleep.cancelFade()) {
            service.main.removeCallbacks(sleepFadeTick)
            player.volume = volumeAt(player.currentMediaItemIndex)
        }
        changed()
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        if (isPlaying) {
            consecutiveErrors = 0
            stopWaiting()
        }
        changed()
        if (live) {
            service.main.removeCallbacks(tick)
            if (isPlaying) {
                service.main.post(tick)
            } else {
                before = null
                service.updateDiscord()
                scheduleSaveQueue()
            }
            return
        }
        if (isPlaying) goLive()
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        stopWaiting()
        player.volume = volumeAt(player.currentMediaItemIndex)
        heard = 0.0
        before = null
        counted = false
        if ((reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ||
                reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) &&
            sleep.onSongFinished()
        ) {
            player.pause()
            player.seekTo(player.currentMediaItemIndex, 0L)
            changed()
            scheduleSaveQueue()
            return
        }
        // New items set from outside, such as the car, replace the song that was playing.
        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED &&
            !mutatingTimeline &&
            tracks.size == player.mediaItemCount &&
            Settings(service).shuffle
        ) {
            // The same songs in the same order count as no change, so an older shuffle may still be set.
            unshuffled = null
            setShuffle(true)
        }
        if (live) announce()
        changed()
        scheduleSaveQueue()
    }

    override fun onPositionDiscontinuity(
        oldPosition: Player.PositionInfo,
        newPosition: Player.PositionInfo,
        reason: Int,
    ) {
        changed()
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        if (playbackState == Player.STATE_ENDED && sleep.onSongFinished()) {
            player.pause()
        }
        service.choosePlayer()
        changed()
    }

    override fun onRepeatModeChanged(repeatMode: Int) {
        changed()
        scheduleSaveQueue()
    }

    override fun onTimelineChanged(timeline: Timeline, reason: Int) {
        if (mutatingTimeline || reason != Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) return
        if (player.playWhenReady) service.followDevice(null)
        val now = (0 until player.mediaItemCount).map {
            Car.trackFrom(player.getMediaItemAt(it).mediaMetadata.extras?.getString(CarLibrary.TRACK))
        }
        if (now.isEmpty() || now.any { it == null }) {
            changed()
            return
        }
        val known = now.filterNotNull()
        if (service.credentialsChanged(this)) {
            // Posted because the car calls play() on this player right after it set the songs.
            service.main.post {
                if (service.native === this) service.restartNative(this)
            }
        }
        if (known.map { it.trackId } == tracks.map { it.trackId }) {
            changed()
            return
        }
        tracks = known
        announced = -1
        unshuffled = null
        refilledAfter = null
        refillingFor = null
        refillRetryAt = 0L
        consecutiveErrors = 0
        if (Settings(service).shuffle) {
            service.main.post {
                if (service.native === this && unshuffled == null && Settings(service).shuffle) {
                    setShuffle(true)
                }
            }
        }
        changed()
        scheduleSaveQueue()
    }

    fun replace(next: List<BridgeTrack>, position: Int, time: Double, playing: Boolean) {
        if (playing) {
            syncSleepOnResume()
            service.followDevice(null)
        }
        service.main.removeCallbacks(sleepFadeTick)
        service.main.removeCallbacks(restoreVolumeLater)
        restoreVolumeOnResume = false
        sleep.cancelFade()
        tracks = next
        announced = -1
        unshuffled = null
        refilledAfter = null
        refillingFor = null
        refillRetryAt = 0L
        consecutiveErrors = 0
        mutatingTimeline = true
        try {
            player.setMediaItems(service.itemsFor(server, next), position, (time * 1000).toLong())
        } finally {
            mutatingTimeline = false
        }
        player.volume = volumeAt(position)
        player.prepare()
        player.playWhenReady = playing
        if (Settings(service).shuffle) setShuffle(true)
        scheduleSaveQueue()
    }

    fun pageState() = PageState(
        tracks = tracks,
        position = player.currentMediaItemIndex.coerceIn(tracks.indices),
        time = player.currentPosition.coerceAtLeast(0L) / 1000.0,
        duration = null,
        playing = player.playWhenReady,
        volume = volume,
        repeat = player.repeatName,
    )

    fun continueFrom(old: NativePlayback) {
        heard = old.heard
        counted = old.counted
        sleep = old.sleep
        if (player.playWhenReady) {
            sleep.remainingMs(SystemClock.elapsedRealtime())?.let { delay ->
                service.main.postDelayed(sleepWake, delay)
            }
        } else {
            syncSleepOnResume()
        }
        service.main.post(sleepFadeTick)
        scheduleSaveQueue()
    }

    fun setShuffle(on: Boolean) {
        val from = player.currentMediaItemIndex + 1
        if (from > tracks.size) return
        val original = unshuffled
        val wanted = when {
            on && original == null -> {
                val upcoming = tracks.subList(from, tracks.size).toList()
                unshuffled = upcoming
                Shuffle.shuffled(upcoming)
            }
            !on && original != null -> {
                unshuffled = null
                Shuffle.restored(original, tracks.subList(from, tracks.size))
            }
            else -> return
        }
        val order = ArrayList<BridgeTrack>(tracks.size).apply {
            addAll(tracks.subList(0, from))
            addAll(wanted)
        }
        if (from < tracks.size) {
            mutatingTimeline = true
            try {
                player.replaceMediaItems(from, player.mediaItemCount, service.itemsFor(server, wanted))
            } finally {
                mutatingTimeline = false
            }
        }
        tracks = order
        changed()
        scheduleSaveQueue()
    }

    override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
        if (!shuffleModeEnabled) return
        player.shuffleModeEnabled = false
        val on = unshuffled == null
        Settings(service).shuffle = on
        setShuffle(on)
    }

    fun obeyHere(command: RemoteCommand) {
        obey(command)
        changed()
    }

    fun report(): String =
        Remote.report(Settings(service).deviceId, Remote.deviceName(Build.MODEL), snapshot())

    fun discordSource(): DiscordSource? {
        val snap = snapshot()
        val track = snap.track ?: return null
        if (!snap.playing || snap.loading) return null
        return DiscordSource(
            playing = DiscordPlaying(
                song = DiscordSong(track.title, track.artist, track.album),
                position = snap.time,
                length = snap.duration,
                art = track.cover,
            ),
            server = server,
            token = token,
        )
    }

    private fun changed() {
        if (service.native !== this) return
        link?.reportSoon()
        if (service.pageVisible) service.sendReportToPage(report())
        if (live) service.updateDiscord()
    }

    private fun connect() {
        if (link != null || token.isEmpty() || server == CarLibrary.OFFLINE) return
        val settings = Settings(service)
        link = RemoteLink(server, token, settings.deviceId, Remote.deviceName(Build.MODEL), ::snapshot, ::obeyHere)
            .also { it.start() }
    }

    private fun snapshot(): RemoteSnapshot {
        val index = player.currentMediaItemIndex
        val track = tracks.getOrNull(index)
        val length = player.duration.takeIf { it != C.TIME_UNSET && it > 0 }?.let { it / 1000.0 } ?: track?.duration
        val going = player.isGoing
        val loading = going && player.playbackState == Player.STATE_BUFFERING
        val upNext = if (index >= 0 && index + 1 < tracks.size) {
            tracks.subList(index + 1, minOf(tracks.size, index + 1 + Remote.MOST_UP_NEXT)).toList()
        } else {
            emptyList()
        }
        return RemoteSnapshot(
            track = track,
            playing = going,
            time = player.currentPosition / 1000.0,
            duration = length,
            volume = volume,
            repeat = player.repeatName,
            upNext = upNext,
            shuffle = unshuffled != null,
            sleep = sleep.snapshot(SystemClock.elapsedRealtime()),
            loading = loading,
            transcoding = track?.let { transcoding[it.trackId] },
        )
    }

    private fun currentSavedQueue(): SavedQueue? {
        if (server == CarLibrary.OFFLINE || tracks.isEmpty() || tracks.any { LocalLibrary.isLocalTrackId(it.trackId) }) return null
        val index = player.currentMediaItemIndex
        if (index !in tracks.indices) return null
        val time = if (player.playbackState == Player.STATE_ENDED) {
            0.0
        } else {
            player.currentPosition.coerceAtLeast(0L) / 1000.0
        }
        return SavedQueue(
            server = server,
            tracks = tracks.toList(),
            position = index,
            time = time,
            repeat = player.repeatName,
            shuffle = unshuffled != null,
            unshuffled = unshuffled?.toList(),
        )
    }

    private fun scheduleSaveQueue(delayMs: Long = SAVE_QUEUE_DEBOUNCE_MS) {
        if (server == CarLibrary.OFFLINE || tracks.isEmpty() || tracks.any { LocalLibrary.isLocalTrackId(it.trackId) }) return
        service.main.removeCallbacks(saveQueueLater)
        service.main.postDelayed(saveQueueLater, delayMs)
    }

    private fun flushQueueSave(async: Boolean) {
        lastQueueSaveAt = SystemClock.elapsedRealtime()
        val snap = currentSavedQueue() ?: return
        if (async) {
            service.onReporter { QueueOps.saveFile(service.filesDir, snap) }
        } else {
            QueueOps.saveFile(service.filesDir, snap)
        }
    }

    private fun obey(command: RemoteCommand) {
        when (command) {
            RemoteCommand.Play -> {
                service.main.removeCallbacks(restoreVolumeLater)
                restoreVolumeOnResume = false
                if (sleep.cancelFade()) service.main.removeCallbacks(sleepFadeTick)
                syncSleepOnResume()
                player.volume = volumeAt(player.currentMediaItemIndex)
                player.playOrRestart()
            }
            RemoteCommand.Pause -> {
                if (sleep.cancelFade()) {
                    service.main.removeCallbacks(sleepFadeTick)
                    player.volume = volumeAt(player.currentMediaItemIndex)
                }
                player.pause()
            }
            RemoteCommand.Toggle -> obey(if (player.isGoing) RemoteCommand.Pause else RemoteCommand.Play)
            RemoteCommand.Next -> if (player.hasNextMediaItem()) {
                if (player.playbackState == Player.STATE_IDLE) player.prepare()
                player.seekToNextMediaItem()
            }
            RemoteCommand.Previous -> {
                if (player.playbackState == Player.STATE_IDLE) player.prepare()
                if (player.currentPosition / 1000.0 > Remote.RESTART_AFTER_SECONDS || !player.hasPreviousMediaItem()) {
                    player.seekTo(0)
                } else {
                    player.seekToPreviousMediaItem()
                }
            }
            is RemoteCommand.Seek -> {
                if (player.playbackState == Player.STATE_IDLE) player.prepare()
                player.seekTo((command.seconds * 1000).toLong())
                scheduleSaveQueue()
            }
            is RemoteCommand.Volume -> {
                volume = command.volume
                service.main.removeCallbacks(restoreVolumeLater)
                restoreVolumeOnResume = false
                if (sleep.cancelFade()) service.main.removeCallbacks(sleepFadeTick)
                player.volume = volumeAt(player.currentMediaItemIndex)
                service.main.removeCallbacks(saveVolume)
                service.main.postDelayed(saveVolume, SAVE_VOLUME_DEBOUNCE_MS)
            }
            is RemoteCommand.Take -> replace(command.tracks, command.position, command.time, command.playing)
            is RemoteCommand.Repeat -> {
                player.repeatMode = Bridge.repeatMode(command.mode)
                scheduleSaveQueue()
            }
            is RemoteCommand.Shuffle -> {
                Settings(service).shuffle = command.on
                setShuffle(command.on)
            }
            is RemoteCommand.Jump -> {
                val target = player.currentMediaItemIndex + command.ahead
                if (target < player.mediaItemCount) {
                    if (player.playbackState == Player.STATE_IDLE) player.prepare()
                    player.seekTo(target, 0)
                }
            }
            is RemoteCommand.Remove -> {
                val removed = QueueOps.removeUpcoming(tracks, player.currentMediaItemIndex, command.ahead, unshuffled)
                if (removed != null) {
                    tracks = removed.tracks
                    unshuffled = removed.unshuffled
                    mutatingTimeline = true
                    try {
                        player.removeMediaItem(removed.targetIndex)
                    } finally {
                        mutatingTimeline = false
                    }
                    scheduleSaveQueue()
                }
            }
            is RemoteCommand.Move -> {
                val moved = QueueOps.moveUpcoming(tracks, player.currentMediaItemIndex, command.from, command.to)
                if (moved != null) {
                    tracks = moved.tracks
                    mutatingTimeline = true
                    try {
                        player.moveMediaItem(moved.fromIndex, moved.toIndex)
                    } finally {
                        mutatingTimeline = false
                    }
                    scheduleSaveQueue()
                }
            }
            is RemoteCommand.Sleep -> {
                service.main.removeCallbacks(sleepWake)
                service.main.removeCallbacks(sleepFadeTick)
                service.main.removeCallbacks(restoreVolumeLater)
                restoreVolumeOnResume = false
                val now = SystemClock.elapsedRealtime()
                sleep.set(command.mode, now)
                player.volume = volumeAt(player.currentMediaItemIndex)
                sleep.remainingMs(now)?.let { delay -> service.main.postDelayed(sleepWake, delay) }
            }
            is RemoteCommand.Enqueue -> {
                val count = player.mediaItemCount
                val at = if (command.next) (player.currentMediaItemIndex + 1).coerceIn(0, count) else count
                tracks = tracks.toMutableList().apply { add(at.coerceAtMost(size), command.track) }
                unshuffled = unshuffled?.let { if (command.next) listOf(command.track) + it else it + command.track }
                addToPlayer(at, service.itemsFor(server, listOf(command.track)))
                scheduleSaveQueue()
            }
            is RemoteCommand.Send -> {
                val current = tracks.getOrNull(player.currentMediaItemIndex)
                if (current != null && LocalLibrary.isLocalTrackId(current.trackId)) {
                    Toast.makeText(service, R.string.local_cannot_move, Toast.LENGTH_SHORT).show()
                    return
                }
                val body = Remote.send(
                    command.to,
                    tracks,
                    player.currentMediaItemIndex,
                    player.currentPosition / 1000.0,
                ) ?: return
                link?.send(body) { sent ->
                    if (sent && service.native === this) player.pause()
                }
            }
        }
    }

    override fun onPlayerError(error: PlaybackException) {
        val serverAway = server != CarLibrary.OFFLINE && !(songIsBroken && network.activeNetwork != null) && serverIsAway(error)
        val step = QueueOps.afterError(
            serverAway = serverAway,
            wantsToPlay = player.playWhenReady,
            nextOnPhone = tracks.getOrNull(player.nextMediaItemIndex)?.let { Downloads.isOnPhone(service, it) } == true,
            hasNext = player.hasNextMediaItem(),
            errorsInARow = consecutiveErrors,
        )
        when (step) {
            AfterError.WAIT -> if (player.playWhenReady) waitForServer()
            AfterError.SKIP -> {
                consecutiveErrors++
                player.seekToNextMediaItem()
                player.prepare()
            }
            AfterError.STOP -> player.pause()
        }
        changed()
    }

    private fun waitForServer() {
        val now = SystemClock.elapsedRealtime()
        if (waitingUntil == 0L) {
            stopWaiting()
            waitingUntil = now + RETRY_FOR_MS
            player.prepare()
            askServer()
            return
        }
        if (now < waitingUntil) {
            player.prepare()
            return
        }
        stopWaiting()
        if (network.activeNetwork == null) prepareWhenOnline(now + OFFLINE_FOR_MS) else player.pause()
    }

    private fun askServer() {
        val waiting = waitingUntil
        service.onReporter {
            val answers = runCatching {
                Net.get("$server/health", connectTimeoutMs = 5_000, readTimeoutMs = 5_000).status < 500
            }.getOrDefault(false)
            service.main.post {
                if (service.native !== this || waitingUntil != waiting) return@post
                val now = SystemClock.elapsedRealtime()
                when {
                    !answers -> answersSince = 0L
                    answersSince == 0L -> answersSince = now
                    now - answersSince >= if (badStatus) BAD_STATUS_FOR_MS else BROKEN_AFTER_MS -> {
                        songIsBroken = true
                        waitingUntil = now
                        player.stop()
                        player.prepare()
                        return@post
                    }
                }
                service.main.postDelayed(askAgain, BROKEN_AFTER_MS)
            }
        }
    }

    private fun prepareWhenOnline(until: Long) {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(available: Network) {
                if (networkBack !== this) return
                stopWaiting()
                if (player.playbackState != Player.STATE_IDLE) return
                if (SystemClock.elapsedRealtime() < until) player.prepare() else player.pause()
            }
        }
        networkBack = callback
        network.registerDefaultNetworkCallback(callback, service.main)
    }

    private fun stopWaiting() {
        waitingUntil = 0L
        answersSince = 0L
        songIsBroken = false
        service.main.removeCallbacks(askAgain)
        val callback = networkBack ?: return
        networkBack = null
        network.unregisterNetworkCallback(callback)
    }

    internal fun onStreamOpened(trackId: String) {
        if (service.native !== this || !live) return
        if (tracks.getOrNull(player.currentMediaItemIndex)?.trackId == trackId) {
            announce()
        }
    }

    private fun isPreviewTrack(track: BridgeTrack): Boolean {
        if (track.songId != null || LocalLibrary.isLocalTrackId(track.trackId)) return false
        return previews[track.trackId] == true
    }

    private fun announce() {
        val index = player.currentMediaItemIndex
        if (index == announced && player.repeatMode != Player.REPEAT_MODE_ONE) return
        val track = tracks.getOrNull(index)
        if (track != null) {
            val needsCheck = track.songId == null &&
                !LocalLibrary.isLocalTrackId(track.trackId) &&
                !Downloads.isOnPhone(service, track)
            if (needsCheck) {
                val preview = previews[track.trackId] ?: return
                announced = index
                if (!preview) service.report("now-playing", track, server, token)
            } else {
                announced = index
                service.report("now-playing", track, server, token)
            }
        } else {
            announced = index
        }
        val next = tracks.getOrNull(player.nextMediaItemIndex)
        if (next != null && server != CarLibrary.OFFLINE) Downloads.prepareNext(service, server, next, token)
    }

    private fun follow() {
        if (!player.isPlaying) {
            before = null
            return
        }
        val now = player.currentPosition / 1000.0
        heard += Bridge.heardStep(before, now)
        before = now
        val track = tracks.getOrNull(player.currentMediaItemIndex) ?: return
        if (isPreviewTrack(track)) return
        val length = player.duration.takeIf { it != C.TIME_UNSET && it > 0 }?.let { it / 1000.0 } ?: track.duration
        if (!counted && Bridge.countsAsPlay(heard, length)) {
            counted = true
            service.report("play", track, server, token)
        }
    }

    fun release(notify: Boolean = true, saveQueue: Boolean = true, leave: Boolean = true) {
        if (saveQueue) flushQueueSave(async = notify)
        if (leave) link?.leave() else link?.stop()
        link = null
        if (live) service.sendRunInPage(Remote.holdScript(false))
        service.main.removeCallbacks(tick)
        stopWaiting()
        service.main.removeCallbacks(sleepWake)
        service.main.removeCallbacks(sleepFadeTick)
        service.main.removeCallbacks(restoreVolumeLater)
        service.main.removeCallbacks(saveVolume)
        service.main.removeCallbacks(saveQueueLater)
        player.removeListener(this)
        player.release()
        if (notify && !service.destroyed) {
            service.main.post {
                if (service.destroyed) return@post
                service.tellPage()
                service.updateDiscord()
            }
        }
    }

    private companion object {
        const val TICK_MS = 1000L
        const val SAVE_VOLUME_DEBOUNCE_MS = 300L
        const val SAVE_QUEUE_DEBOUNCE_MS = 2_000L
        const val SAVE_QUEUE_EVERY_MS = 15_000L
        const val RESTORE_VOLUME_DELAY_MS = 150L
        const val REFILL_RETRY_MS = 15_000L
        const val RETRY_FOR_MS = 9 * 60_000L
        const val OFFLINE_FOR_MS = 10 * 60_000L
        const val BROKEN_AFTER_MS = 30_000L
        const val BAD_STATUS_FOR_MS = 60_000L
        const val MAX_HISTORY = 100
    }
}

@OptIn(UnstableApi::class)
internal fun serverIsAway(error: Throwable?): Boolean = generateSequence(error) { it.cause }.any {
    when (it) {
        is HttpDataSource.InvalidResponseCodeException -> Server.isAway(it.responseCode)
        is HttpDataSource.HttpDataSourceException ->
            it.reason == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                it.reason == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
        else -> false
    }
}

@OptIn(UnstableApi::class)
internal class PatientRetries(
    private val waitingUntil: () -> Long,
    private val failed: (IOException) -> Unit,
) : DefaultLoadErrorHandlingPolicy() {
    private val waiting get() = SystemClock.elapsedRealtime() < waitingUntil()

    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        failed(loadErrorInfo.exception)
        return if (waiting && !serverIsAway(loadErrorInfo.exception)) C.TIME_UNSET else super.getRetryDelayMsFor(loadErrorInfo)
    }

    override fun getMinimumLoadableRetryCount(dataType: Int): Int =
        if (waiting) Int.MAX_VALUE else super.getMinimumLoadableRetryCount(dataType)
}

internal val Player.isGoing: Boolean
    get() = playWhenReady && playbackState != Player.STATE_ENDED && playbackState != Player.STATE_IDLE

private val Player.repeatName: String
    get() = when (repeatMode) {
        Player.REPEAT_MODE_ALL -> "all"
        Player.REPEAT_MODE_ONE -> "one"
        else -> "off"
    }

internal fun Player.playOrRestart() {
    when (playbackState) {
        Player.STATE_IDLE -> prepare()
        Player.STATE_ENDED -> seekToDefaultPosition()
        Player.STATE_BUFFERING, Player.STATE_READY -> Unit
    }
    play()
}
