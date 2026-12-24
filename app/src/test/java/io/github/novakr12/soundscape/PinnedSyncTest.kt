package io.github.novakr12.soundscape

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PinnedSyncTest {
    private fun track(id: String, songId: String? = "s-$id") = BridgeTrack(
        trackId = id,
        songId = songId,
        title = "Title $id",
        artist = "Artist",
        album = "Album",
        cover = null,
        duration = 180.0,
        level = 1.0,
    )

    @Test
    fun roundTripsAndSanitizesPinnedTargets() {
        val raw = listOf(
            PinnedTarget("playlist:pl-1", "  Road Trip  "),
            PinnedTarget("playlist:pl-1", "Duplicate"),
            PinnedTarget("playlist:pl-2", "   "),
            PinnedTarget("album:al-1", "Not a playlist"),
            PinnedTarget("playlist:../bad", "Traversal"),
            PinnedTarget("loved", "Loved node"),
            PinnedTarget("playlist:pl-3", "x".repeat(PinnedSync.MAX_TITLE + 25)),
        )
        val encoded = PinnedSync.encode(raw)
        val decoded = PinnedSync.decode(encoded)
        assertEquals(
            listOf(
                PinnedTarget("playlist:pl-1", "Road Trip"),
                PinnedTarget("playlist:pl-2", "pl-2"),
                PinnedTarget("playlist:pl-3", "x".repeat(PinnedSync.MAX_TITLE)),
            ),
            decoded,
        )
        assertTrue(PinnedSync.decode(null).isEmpty())
        assertTrue(PinnedSync.decode("  ").isEmpty())
        assertTrue(PinnedSync.decode("not-json").isEmpty())
        assertTrue(PinnedSync.decode("""{"node":"playlist:pl-1"}""").isEmpty())
    }

    @Test
    fun tellsADeletedPlaylistFromAFailedOne() {
        val failed = listOf("playlist:pl-gone", "playlist:pl-here", Car.LOVED)
        val unchecked = PinnedSync.unchecked(failed, setOf("playlist:pl-here"))
        assertFalse(unchecked.contains("playlist:pl-gone"))
        assertEquals(listOf("playlist:pl-here", Car.LOVED), unchecked)
        assertEquals(failed, PinnedSync.unchecked(failed, null))
    }

    @Test
    fun capsPinnedTargetsAtMax() {
        val many = (1..(PinnedSync.MAX_PINNED + 10)).map { PinnedTarget("playlist:p$it", "Playlist $it") }
        val sanitized = PinnedSync.sanitize(many)
        assertEquals(PinnedSync.MAX_PINNED, sanitized.size)
        assertEquals("playlist:p1", sanitized.first().node)
        assertEquals("playlist:p${PinnedSync.MAX_PINNED}", sanitized.last().node)
    }

    @Test
    fun togglesAndBuildsTargetNodes() {
        val pl1 = PinnedTarget("playlist:pl-1", "One")
        val pl2 = PinnedTarget("playlist:pl-2", "Two")
        val added1 = PinnedSync.toggle(emptyList(), pl1)
        assertEquals(listOf(pl1), added1)
        val added2 = PinnedSync.toggle(added1, pl2)
        assertEquals(listOf(pl1, pl2), added2)
        val removed1 = PinnedSync.toggle(added2, pl1)
        assertEquals(listOf(pl2), removed1)

        assertEquals(listOf(Car.LOVED, "playlist:pl-2"), PinnedSync.targetNodes(removed1, autoSyncLoved = true))
        assertEquals(listOf("playlist:pl-2"), PinnedSync.targetNodes(removed1, autoSyncLoved = false))
        assertEquals(listOf(Car.LOVED), PinnedSync.targetNodes(emptyList(), autoSyncLoved = true))
        assertTrue(PinnedSync.targetNodes(emptyList(), autoSyncLoved = false).isEmpty())

        assertTrue(PinnedSync.hasWork(removed1, autoSyncLoved = false))
        assertTrue(PinnedSync.hasWork(emptyList(), autoSyncLoved = true))
        assertFalse(PinnedSync.hasWork(emptyList(), autoSyncLoved = false))
    }

    @Test
    fun selectsOnlyMissingOrFailedPlayableTracksWithoutDuplicates() {
        val fetched = listOf(
            track("done-1"),
            track("waiting-1"),
            track("failed-1"),
            track("missing-1"),
            track("missing-1"),
            track("no-song", songId = null),
            track("missing-2"),
        )
        val existing = mapOf(
            "done-1" to "done",
            "waiting-1" to "waiting",
            "failed-1" to "failed",
        )
        val missing = PinnedSync.missingTracks(fetched, existing)
        assertEquals(listOf("failed-1", "missing-1", "missing-2"), missing.map { it.trackId })
    }
}
