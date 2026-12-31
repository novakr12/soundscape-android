package io.github.novakr12.soundscape

import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlin.math.abs

// Bridges WebView or remote playback state into a Media3 player so lock screen controls,
// notifications, and Android Auto stay in sync without owning the audio stream directly.
@OptIn(UnstableApi::class)
class PagePlayer(
    looper: Looper,
    private val send: (String, Double?) -> Unit,
    private val busy: () -> Boolean,
    private val onItems: (List<MediaItem>, Int, Long) -> Unit,
    private val where: (String) -> String,
) : SimpleBasePlayer(looper) {
    private var page: PageState? = null
    private var server = ""
    private var updatedAtMs = 0L
    private var readAtMs = 0L

    fun show(state: PageState?, server: String) {
        val next = state?.let { Bridge.lockScreen(it, where) }
        val prev = page
        if (next == null && prev == null && this.server == server) return
        val now = SystemClock.elapsedRealtime()
        val notify = !(next == null && prev == null) &&
            !(next != null && prev != null && this.server == server && sameSessionState(prev, next, now))
        page = next
        readAtMs = now
        this.server = server
        if (!notify) return
        updatedAtMs = now
        invalidateState()
    }

    // Skip MediaSession invalidation when only the playback clock moved within tolerance.
    private fun sameSessionState(prev: PageState, next: PageState, now: Long): Boolean {
        if (prev.playing != next.playing ||
            prev.position != next.position ||
            prev.repeat != next.repeat ||
            prev.duration != next.duration ||
            prev.remote != next.remote ||
            prev.tracks != next.tracks
        ) {
            return false
        }
        val expectedTime = if (next.playing) {
            prev.time + (now - updatedAtMs).coerceAtLeast(0L) / 1000.0
        } else {
            prev.time
        }
        val tolerance = if (next.playing) PLAYING_TIME_DRIFT_S else PAUSED_TIME_DRIFT_S
        return abs(next.time - expectedTime) < tolerance
    }

    val shown: PageState? get() = page

    private fun timeNow(state: PageState): Double {
        if (!state.playing) return state.time
        val moved = state.time + (SystemClock.elapsedRealtime() - readAtMs).coerceAtLeast(0L) / 1000.0
        return state.duration?.let { minOf(moved, maxOf(it, state.time)) } ?: moved
    }

    override fun getState(): State {
        val commands = Player.Commands.Builder()
            .addAll(
                Player.COMMAND_PLAY_PAUSE,
                Player.COMMAND_SEEK_TO_NEXT,
                Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_PREVIOUS,
                Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                Player.COMMAND_GET_TIMELINE,
                Player.COMMAND_GET_METADATA,
                Player.COMMAND_SET_MEDIA_ITEM,
                Player.COMMAND_CHANGE_MEDIA_ITEMS,
                Player.COMMAND_PREPARE,
            )
            .build()
        val state = page
        if (state == null) {
            return State.Builder().setAvailableCommands(commands).setPlaybackState(Player.STATE_IDLE).build()
        }
        val items = state.tracks.mapIndexed { index, track ->
            val length = if (index == state.position) state.duration ?: track.duration else track.duration
            MediaItemData.Builder("$index:${track.trackId}")
                .setMediaItem(mediaItemFor(server, track))
                .setDurationUs(length?.let { (it * 1_000_000).toLong() } ?: C.TIME_UNSET)
                .setIsSeekable(length != null)
                .build()
        }
        val positionMs = (timeNow(state) * 1000).toLong()
        return State.Builder()
            .setAvailableCommands(commands)
            .setPlaylist(items)
            .setCurrentMediaItemIndex(state.position)
            .setContentPositionMs(
                if (state.playing) {
                    PositionSupplier.getExtrapolating(positionMs, 1f)
                } else {
                    PositionSupplier.getConstant(positionMs)
                },
            )
            .setPlayWhenReady(state.playing, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(Player.STATE_READY)
            .setRepeatMode(Bridge.repeatMode(state.repeat))
            .build()
    }

    override fun handleSetMediaItems(
        mediaItems: MutableList<MediaItem>,
        startIndex: Int,
        startPositionMs: Long,
    ): ListenableFuture<*> {
        onItems(mediaItems, startIndex, if (startPositionMs == C.TIME_UNSET) 0 else startPositionMs)
        return Futures.immediateVoidFuture()
    }

    override fun handlePrepare(): ListenableFuture<*> = Futures.immediateVoidFuture()

    override fun handleAddMediaItems(index: Int, mediaItems: MutableList<MediaItem>): ListenableFuture<*> =
        Futures.immediateVoidFuture()

    override fun handleRemoveMediaItems(fromIndex: Int, toIndex: Int): ListenableFuture<*> = Futures.immediateVoidFuture()

    override fun handleMoveMediaItems(fromIndex: Int, toIndex: Int, newIndex: Int): ListenableFuture<*> =
        Futures.immediateVoidFuture()

    override fun handleReplaceMediaItems(
        fromIndex: Int,
        toIndex: Int,
        mediaItems: MutableList<MediaItem>,
    ): ListenableFuture<*> = Futures.immediateVoidFuture()

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        if (busy()) return Futures.immediateVoidFuture()
        send(if (playWhenReady) "play" else "pause", null)
        page = page?.let { it.copy(time = timeNow(it), playing = playWhenReady) }
        readAtMs = SystemClock.elapsedRealtime()
        return Futures.immediateVoidFuture()
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        val state = page ?: return Futures.immediateVoidFuture()
        if (state.remote == null && mediaItemIndex in state.tracks.indices) {
            page = state.copy(position = mediaItemIndex, time = positionMs.coerceAtLeast(0) / 1000.0, duration = null)
            readAtMs = SystemClock.elapsedRealtime()
        } else if (state.remote != null && mediaItemIndex == state.position) {
            page = state.copy(time = positionMs.coerceAtLeast(0) / 1000.0)
            updatedAtMs = SystemClock.elapsedRealtime()
            readAtMs = updatedAtMs
        }
        when {
            seekCommand == Player.COMMAND_SEEK_TO_NEXT || seekCommand == Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM ->
                send("next", null)
            mediaItemIndex != state.position &&
                (seekCommand == Player.COMMAND_SEEK_TO_PREVIOUS || seekCommand == Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM) ->
                send("previous", null)
            mediaItemIndex == state.position -> send("seek", positionMs.coerceAtLeast(0) / 1000.0)
        }
        return Futures.immediateVoidFuture()
    }

    companion object {
        private const val PAUSED_TIME_DRIFT_S = 0.5
        private const val PLAYING_TIME_DRIFT_S = 1.5

        fun mediaItemFor(server: String, track: BridgeTrack): MediaItem {
            val metadata = MediaMetadata.Builder()
                .setTitle(track.title)
                .setArtist(track.artist)
                .setAlbumTitle(track.album)
                .setArtworkUri(Bridge.coverAddress(server, track.cover)?.let(Uri::parse))
                .setIsPlayable(true)
                .setIsBrowsable(false)
                .build()
            return MediaItem.Builder().setMediaId(track.trackId).setMediaMetadata(metadata).build()
        }
    }
}
