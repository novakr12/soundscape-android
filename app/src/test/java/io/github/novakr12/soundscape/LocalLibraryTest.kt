package io.github.novakr12.soundscape

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalLibraryTest {
    @Test
    fun trackIdsAndStreamAddressRouteLocalUris() {
        val uri = "content://com.android.externalstorage.documents/tree/primary%3AMusic/document/primary%3AMusic%2Fsong.flac"
        val id = LocalLibrary.trackId(uri)
        assertTrue(LocalLibrary.isLocalTrackId(id))
        assertEquals(uri, LocalLibrary.uriFromTrackId(id))

        val localTrack = LocalLibrary.buildTrack(uri, "song.flac", "Song", "Artist", "Album", 125_500L)
        assertEquals(uri, Bridge.streamAddress("https://music.example.com", localTrack))
        assertEquals(125.5, localTrack.duration!!, 0.001)
        assertEquals(1.0, localTrack.level, 0.0001)

        val remoteTrack = BridgeTrack(
            trackId = "track-1",
            songId = null,
            title = "Remote",
            artist = "Artist",
            album = null,
            cover = null,
            duration = 100.0,
            level = 0.0,
        )
        assertFalse(LocalLibrary.isLocalTrackId(remoteTrack.trackId))
        assertEquals(
            "https://music.example.com/api/listen/track-1",
            Bridge.streamAddress("https://music.example.com", remoteTrack),
        )
    }

    @Test
    fun supportedAudioChecksMimeAndExtensionAndSkipsHiddenOrPlaylists() {
        assertTrue(LocalLibrary.isSupportedAudio("audio/flac", "01.flac"))
        assertTrue(LocalLibrary.isSupportedAudio("application/octet-stream", "track.opus"))
        assertTrue(LocalLibrary.isSupportedAudio(null, "demo.M4A"))
        assertFalse(LocalLibrary.isSupportedAudio("audio/x-mpegurl", "list.m3u"))
        assertFalse(LocalLibrary.isSupportedAudio(null, "list.m3u8"))
        assertFalse(LocalLibrary.isSupportedAudio("image/jpeg", "cover.jpg"))
        assertFalse(LocalLibrary.isSupportedAudio("audio/mpeg", ".hidden.mp3"))
    }

    @Test
    fun buildTrackFallsBackToFileNameAndUnknownArtist() {
        val track = LocalLibrary.buildTrack(
            uriString = "content://doc/1",
            fileName = "02 - Night Drive.flac",
            metaTitle = "  ",
            metaArtist = null,
            metaAlbum = "",
            durationMs = 0L,
        )
        assertEquals("02 - Night Drive", track.title)
        assertEquals(LocalLibrary.UNKNOWN_ARTIST, track.artist)
        assertNull(track.album)
        assertNull(track.duration)
    }

    @Test
    fun foldersSerializeDeduplicateAndRemove() {
        val initial = emptyList<LocalFolder>()
        val a = LocalFolder("content://tree/a", "Music")
        val b = LocalFolder("content://tree/b", "FLAC")
        val added = LocalLibrary.addFolder(LocalLibrary.addFolder(initial, a), a)
        assertEquals(listOf(a), added)
        val both = LocalLibrary.addFolder(added, b)
        assertEquals(both, LocalLibrary.decodeFolders(LocalLibrary.encodeFolders(both)))
        assertEquals(listOf(b), LocalLibrary.removeFolder(both, a.uri))
        assertEquals(emptyList<LocalFolder>(), LocalLibrary.decodeFolders("{invalid"))
    }

    @Test
    fun folderNameFromUriDecodesTreeName() {
        assertEquals(
            "FLAC",
            LocalLibrary.folderNameFromUri("content://com.android.externalstorage.documents/tree/primary%3AMusic%2FFLAC"),
        )
    }

    @Test
    fun entriesRoundTripFilterAndGroupAlbums() {
        val entries = listOf(
            LocalEntry(
                track = LocalLibrary.buildTrack("content://1", "a.flac", "Zebra", "Artist A", "Album One", 10_000L),
                folderUri = "content://tree/1",
                folderName = "Lossless",
                fileName = "a.flac",
            ),
            LocalEntry(
                track = LocalLibrary.buildTrack("content://2", "b.mp3", "Alpha", "Artist B", "Album One", 20_000L),
                folderUri = "content://tree/1",
                folderName = "Lossless",
                fileName = "b.mp3",
            ),
            LocalEntry(
                track = LocalLibrary.buildTrack("content://3", "c.ogg", "Loose Track", "Artist C", null, 30_000L),
                folderUri = "content://tree/2",
                folderName = "Podcasts",
                fileName = "c.ogg",
            ),
        )
        assertEquals(entries, LocalLibrary.decodeEntries(LocalLibrary.encodeEntries(entries)))
        assertEquals(1.0, LocalLibrary.decodeEntries(LocalLibrary.encodeEntries(entries)).first().track.level, 0.0001)
        assertEquals(1, LocalLibrary.filterEntries(entries, "podcasts").size)
        assertEquals(2, LocalLibrary.filterEntries(entries, "album one").size)

        val albums = LocalLibrary.groupAlbums(entries)
        assertEquals(2, albums.size)
        assertEquals("Album One", albums[0].name)
        assertEquals("Various Artists", albums[0].artist)
        assertEquals(listOf("Alpha", "Zebra"), albums[0].entries.map { it.track.title })
        assertEquals(LocalLibrary.UNKNOWN_ALBUM, albums[1].name)
        assertEquals("Artist C", albums[1].artist)
    }

    @Test
    fun carRecognizesLocalNode() {
        assertTrue(Car.isNode(Car.LOCAL))
        assertTrue(Car.isPlayableFolder(Car.LOCAL))
    }
}
