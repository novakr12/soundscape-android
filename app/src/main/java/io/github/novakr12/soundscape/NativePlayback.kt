package io.github.novakr12.soundscape

import android.os.Build
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer

@OptIn(UnstableApi::class)
internal class NativePlayback(
    private val service: PlaybackService,
    val player: ExoPlayer,
    val state: PageState,
    val server: String,
    val token: String,
    val fromPage: Boolean,
) : Player.Listener {
    @Volatile
    var live = false
    var syncing = false
    var since = 0L
    private var pageTime = state.time
    private var refined = false
    private var refining = false
    private var settledSince: Long? = null
    var tracks = state.tracks
    var replaced = false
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
    private val sleep = SleepClock()
    private var restoreVolumeOnResume = false
    private var lastQueueSaveAt = 0L
    private val sleepWake = object : Runnable {
        override fun run() {
            if (service.native !== this@NativePlayback) return
            val res = sleep.step(SystemClock.elapsedRealtime(), player.isPlaying)
            if (res.fading) {
                service.main.removeCallbacks(sleepFadeTick)
                service.main.post(sleepFadeTick)
            }
            if (res.changed) changed()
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
        service.onReporter {
            val songs = runCatching { Radio.fetch(server, token, body) }.getOrNull()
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
        replaced = true
        mutatingTimeline = true
        try {
            player.addMediaItems(service.itemsFor(server, songs))
        } finally {
            mutatingTimeline = false
        }
        pruneHistory()
        scheduleSaveQueue()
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

    private var syncStarted = 0L
    private val sync = object : Runnable {
        override fun run() {
            keepInStep()
        }
    }

    private fun keepInStep() {
        if (!syncing || service.native !== this) return
        val now = SystemClock.elapsedRealtime()
        if (player.currentMediaItemIndex != state.position || now - syncStarted > SYNC_WITHIN_MS) {
            finishSync()
            return
        }
        val known = player.duration.takeIf { it != C.TIME_UNSET && it > 0 }?.let { it / 1000.0 }
        val page = Bridge.catchUp(pageTime, now - since, known ?: state.current.duration)
        val behind = page - player.currentPosition / 1000.0
        when {
            Bridge.jumpNeeded(behind) -> {
                player.seekTo(player.currentMediaItemIndex, (page * 1000).toLong())
                settledSince = null
            }
            Bridge.inStep(behind) -> {
                val settled = settledSince
                when {
                    player.playbackParameters.speed != 1f -> {
                        player.playbackParameters = PlaybackParameters.DEFAULT
                        settledSince = now
                    }
                    settled == null -> settledSince = now
                    !refined -> askPageAgain()
                    now - settled >= SETTLE_MS -> {
                        finishSync()
                        return
                    }
                }
            }
            else -> {
                player.playbackParameters = PlaybackParameters(Bridge.nudge(behind))
                settledSince = null
            }
        }
        service.main.postDelayed(sync, SYNC_STEP_MS)
    }

    private fun askPageAgain() {
        if (refining) return
        refining = true
        val asked = SystemClock.elapsedRealtime()
        service.requestReadPage { fresh ->
            if (service.native === this && syncing) {
                val answered = SystemClock.elapsedRealtime()
                if (fresh != null &&
                    fresh.playing &&
                    fresh.current.trackId == state.current.trackId &&
                    answered - asked <= TRUSTED_READ_MS
                ) {
                    pageTime = fresh.time
                    since = Bridge.readMoment(asked, answered)
                }
                refined = true
                refining = false
            }
        }
    }

    private fun finishSync() {
        syncing = false
        service.main.removeCallbacks(sync)
        player.playbackParameters = PlaybackParameters.DEFAULT
        player.volume = volumeAt(player.currentMediaItemIndex)
        player.setAudioAttributes(PlaybackService.MUSIC, true)
        goLive()
    }

    private fun goLive() {
        if (live || service.native !== this) return
        live = true
        service.session.player = player
        if (fromPage) service.sendRunInPage(Bridge.command("pause"))
        service.sendRunInPage(Remote.holdScript(true))
        service.sendNativeState()
        connect()
        announce()
        service.updateDiscord()
        service.main.post(tick)
    }

    fun volumeAt(index: Int) =
        (Bridge.volumeGain(volume) * (tracks.getOrNull(index)?.level ?: 1.0) * sleep.fadeGain)
            .toFloat()
            .coerceIn(0f, 1f)

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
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
        if (isPlaying) consecutiveErrors = 0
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
        if (!isPlaying) return
        if (!syncing) {
            goLive()
            return
        }
        if (syncStarted == 0L) {
            syncStarted = SystemClock.elapsedRealtime()
            service.main.post(sync)
        }
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        pruneHistory()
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
        changed()
    }

    override fun onRepeatModeChanged(repeatMode: Int) {
        changed()
        scheduleSaveQueue()
    }

    override fun onTimelineChanged(timeline: Timeline, reason: Int) {
        if (mutatingTimeline || reason != Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) return
        changed()
        val now = (0 until player.mediaItemCount).map {
            Car.trackFrom(player.getMediaItemAt(it).mediaMetadata.extras?.getString(CarLibrary.TRACK))
        }
        if (now.isEmpty() || now.any { it == null }) return
        val known = now.filterNotNull()
        if (known.map { it.trackId } == tracks.map { it.trackId }) return
        tracks = known
        replaced = true
        announced = -1
        scheduleSaveQueue()
    }

    fun replace(next: List<BridgeTrack>, position: Int, time: Double, playing: Boolean) {
        service.main.removeCallbacks(sleepFadeTick)
        service.main.removeCallbacks(restoreVolumeLater)
        restoreVolumeOnResume = false
        sleep.cancelFade()
        tracks = next
        replaced = true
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
        val order = tracks.toMutableList()
        val moves = Shuffle.moves(order, wanted, from)
        mutatingTimeline = true
        try {
            for ((at, to) in moves) {
                order.add(to, order.removeAt(at))
                player.moveMediaItem(at, to)
            }
        } finally {
            mutatingTimeline = false
        }
        tracks = order
        replaced = true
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
        service.sendReportToPage(report())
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
        val going = player.playWhenReady &&
            player.playbackState != Player.STATE_ENDED &&
            player.playbackState != Player.STATE_IDLE
        val loading = going && player.playbackState == Player.STATE_BUFFERING
        val repeat = when (player.repeatMode) {
            Player.REPEAT_MODE_ALL -> "all"
            Player.REPEAT_MODE_ONE -> "one"
            else -> "off"
        }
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
            repeat = repeat,
            upNext = upNext,
            shuffle = unshuffled != null,
            sleep = sleep.snapshot(SystemClock.elapsedRealtime()),
            loading = loading,
        )
    }

    private fun currentSavedQueue(): SavedQueue? {
        if (server == CarLibrary.OFFLINE || tracks.isEmpty() || tracks.any { LocalLibrary.isLocalTrackId(it.trackId) }) return null
        val index = player.currentMediaItemIndex
        if (index !in tracks.indices) return null
        val repeat = when (player.repeatMode) {
            Player.REPEAT_MODE_ALL -> "all"
            Player.REPEAT_MODE_ONE -> "one"
            else -> "off"
        }
        return SavedQueue(
            server = server,
            tracks = tracks.toList(),
            position = index,
            time = player.currentPosition.coerceAtLeast(0L) / 1000.0,
            repeat = repeat,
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
                player.volume = volumeAt(player.currentMediaItemIndex)
                if (player.playbackState == Player.STATE_IDLE) player.prepare()
                player.play()
            }
            RemoteCommand.Pause -> {
                if (sleep.cancelFade()) {
                    service.main.removeCallbacks(sleepFadeTick)
                    player.volume = volumeAt(player.currentMediaItemIndex)
                }
                player.pause()
            }
            RemoteCommand.Toggle -> if (player.playWhenReady) {
                if (sleep.cancelFade()) {
                    service.main.removeCallbacks(sleepFadeTick)
                    player.volume = volumeAt(player.currentMediaItemIndex)
                }
                player.pause()
            } else {
                service.main.removeCallbacks(restoreVolumeLater)
                restoreVolumeOnResume = false
                if (sleep.cancelFade()) service.main.removeCallbacks(sleepFadeTick)
                player.volume = volumeAt(player.currentMediaItemIndex)
                if (player.playbackState == Player.STATE_IDLE) player.prepare()
                player.play()
            }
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
                    replaced = true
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
                    replaced = true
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
                replaced = true
                mutatingTimeline = true
                try {
                    player.addMediaItem(at, CarLibrary.playableItem(service, server, command.track))
                } finally {
                    mutatingTimeline = false
                }
                scheduleSaveQueue()
            }
            is RemoteCommand.Send -> {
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
        if (!live && fromPage) {
            service.giveUp(this)
            return
        }
        if (player.hasNextMediaItem() && consecutiveErrors < MAX_CONSECUTIVE_ERRORS) {
            consecutiveErrors++
            player.seekToNextMediaItem()
            player.prepare()
            player.play()
        } else {
            player.pause()
            changed()
        }
    }

    private fun announce() {
        val index = player.currentMediaItemIndex
        if (index == announced && player.repeatMode != Player.REPEAT_MODE_ONE) return
        announced = index
        tracks.getOrNull(index)?.let { service.report("now-playing", it, server, token) }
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
        val length = player.duration.takeIf { it != C.TIME_UNSET && it > 0 }?.let { it / 1000.0 } ?: track.duration
        if (!counted && Bridge.countsAsPlay(heard, length)) {
            counted = true
            service.report("play", track, server, token)
        }
    }

    fun release(notify: Boolean = true) {
        flushQueueSave(async = notify)
        link?.stop()
        link = null
        if (live) service.sendRunInPage(Remote.holdScript(false))
        service.main.removeCallbacks(tick)
        service.main.removeCallbacks(sync)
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
        const val SYNC_WITHIN_MS = 6_000L
        const val SYNC_STEP_MS = 50L
        const val TRUSTED_READ_MS = 150L
        const val SETTLE_MS = 300L
        const val REFILL_RETRY_MS = 15_000L
        const val MAX_CONSECUTIVE_ERRORS = 3
        const val MAX_HISTORY = 100
    }
}
