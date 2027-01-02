package io.github.novakr12.soundscape

import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlayerControlsTest {
    private class FakePlayer(private var state: Int) : SimpleBasePlayer(Looper.getMainLooper()) {
        private var wantsToPlay = true
        var positionMs = 5_000L

        override fun getState(): State = State.Builder()
            .setAvailableCommands(Player.Commands.Builder().addAllCommands().build())
            .setPlaylist(
                listOf(MediaItemData.Builder("song").setMediaItem(MediaItem.EMPTY).setDurationUs(5_000_000).build()),
            )
            .setPlaybackState(state)
            .setPlayWhenReady(wantsToPlay, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setContentPositionMs(positionMs)
            .build()

        override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
            this.positionMs = if (positionMs == C.TIME_UNSET) 0L else positionMs
            state = Player.STATE_READY
            return Futures.immediateVoidFuture()
        }

        override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
            wantsToPlay = playWhenReady
            return Futures.immediateVoidFuture()
        }
    }

    @Test
    fun playingAgainAfterTheQueueEndsRestartsTheLastSong() {
        val player = FakePlayer(Player.STATE_ENDED)
        assertTrue(player.playWhenReady)
        assertFalse(player.isGoing)
        player.playOrRestart()
        assertTrue(player.isGoing)
        assertEquals(0L, player.positionMs)
    }

    @Test
    fun resumingAPausedSongKeepsItsPlace() {
        val player = FakePlayer(Player.STATE_READY)
        player.pause()
        player.playOrRestart()
        assertTrue(player.isGoing)
        assertEquals(5_000L, player.positionMs)
    }

    @Test
    fun pagePlayerDoesNotDriftOnSteadyTicksAndDetectsSmallForwardSeek() {
        var invalidations = 0
        val player = PagePlayer(
            Looper.getMainLooper(),
            send = { _, _ -> },
            busy = { false },
            onItems = { _, _, _ -> },
            where = { it },
        )
        player.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                invalidations++
            }
        })
        val track = BridgeTrack("t1", "s1", "Song", "Band", null, null, 200.0, 1.0)
        fun stateAt(seconds: Double) = PageState(listOf(track), 0, seconds, 200.0, true, 0.8, "off")
        player.show(stateAt(10.0), "https://music.example")
        shadowOf(Looper.getMainLooper()).idle()
        val baseline = invalidations
        repeat(5) { step ->
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            player.show(stateAt(11.0 + step), "https://music.example")
            shadowOf(Looper.getMainLooper()).idle()
        }
        assertEquals(baseline, invalidations)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        // Seek forward by 2 seconds beyond the 1 second tick.
        player.show(stateAt(18.0), "https://music.example")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(invalidations > baseline)
        assertTrue(SystemClock.elapsedRealtime() > 0L)
        player.release()
    }
}
