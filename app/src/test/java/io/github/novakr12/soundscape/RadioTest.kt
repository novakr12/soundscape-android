package io.github.novakr12.soundscape

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RadioTest {
    @Test
    fun asksForMoreOnlyNearTheEndWithAutoplayOn() {
        assertTrue(Radio.needsMore(autoplay = true, repeatOff = true, left = 0))
        assertTrue(Radio.needsMore(autoplay = true, repeatOff = true, left = 2))
        assertFalse(Radio.needsMore(autoplay = true, repeatOff = true, left = 3))
        assertFalse(Radio.needsMore(autoplay = false, repeatOff = true, left = 0))
        assertFalse(Radio.needsMore(autoplay = true, repeatOff = false, left = 0))
    }

    @Test
    fun sendsTheSongAndWhatIsAlreadyQueued() {
        val seed = Radio.songs("""{"songs":[{"trackId":"band-one","songId":"nd-1","title":"One","artist":"Band"}]}""")[0]
        val body = JSONObject(Radio.body(seed, listOf("nd-1", "nd-2"), listOf("earlier", "band-one")))
        assertEquals("band-one", body.getString("trackId"))
        assertEquals("Band", body.getString("artist"))
        assertEquals("One", body.getString("title"))
        assertTrue(body.getBoolean("continuing"))
        assertEquals(2, body.getJSONArray("exclude").length())
        assertEquals("nd-2", body.getJSONArray("exclude").getString(1))
        assertEquals("earlier", body.getJSONArray("skipTracks").getString(0))
    }

    @Test
    fun readsTheRadioSongs() {
        val songs = Radio.songs(
            """{"songs":[
              {"trackId":"band-two","songId":"nd-2","title":"Two","artist":"Band","album":"Album","duration":90},
              {"title":"No id"}
            ]}""",
        )
        assertEquals(1, songs.size)
        assertEquals("nd-2", songs[0].songId)
        assertEquals("Album", songs[0].album)
        assertEquals(emptyList<BridgeTrack>(), Radio.songs("not json"))
    }

    @Test
    fun levelsRadioSongsFromReplayGain() {
        val json = """{"songs":[
          {"trackId":"t1","songId":"s1","title":"Loud","artist":"Band","gain":{"track":-6.0,"trackPeak":0.95}},
          {"trackId":"t2","songId":"s2","title":"AlbumOnly","artist":"Band","gain":{"album":-4.0}},
          {"trackId":"t3","songId":"s3","title":"HotPeak","artist":"Band","gain":{"track":2.0,"trackPeak":1.25}},
          {"trackId":"t4","songId":"s4","title":"Explicit","artist":"Band","level":0.42,"gain":{"track":-10.0}}
        ]}"""
        val levelled = Radio.songs(json, levelling = true)
        assertEquals(0.501, levelled[0].level, 0.001)
        assertEquals(0.631, levelled[1].level, 0.001)
        assertEquals(0.8, levelled[2].level, 0.001)
        assertEquals(0.42, levelled[3].level, 0.001)

        val unlevelled = Radio.songs(json, levelling = false)
        assertEquals(1.0, unlevelled[0].level, 0.0)
        assertEquals(1.0, unlevelled[1].level, 0.0)
        assertEquals(1.0, unlevelled[2].level, 0.0)
        assertEquals(0.42, unlevelled[3].level, 0.0)
    }
}
