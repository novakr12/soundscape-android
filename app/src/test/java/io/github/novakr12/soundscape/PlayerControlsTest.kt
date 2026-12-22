package io.github.novakr12.soundscape

import android.os.Looper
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
import org.robolectric.annotation.Config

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
}
