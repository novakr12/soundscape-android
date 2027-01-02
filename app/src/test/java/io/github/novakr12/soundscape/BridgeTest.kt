package io.github.novakr12.soundscape

import androidx.media3.common.Player
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeTest {
    private val server = "https://music.example.com"

    private val page = """
        {"tracks":[
          {"trackId":"band-one","songId":"nd-1","title":"One","artist":"Band","album":"Album","cover":"/api/navidrome/cover/al-1","duration":200,"level":0.5},
          {"trackId":"band-two","songId":null,"title":"Two","artist":"Band","album":null,"cover":null,"duration":null,"level":1}
        ],"position":1,"time":42.5,"duration":180,"playing":true,"volume":0.8,"repeat":"all"}
    """.trimIndent()

    @Test
    fun readsWhatThePageIsPlaying() {
        val state = Bridge.parse(page)
        assertNotNull(state)
        state!!
        assertEquals(2, state.tracks.size)
        assertEquals("band-two", state.current.trackId)
        assertEquals(42.5, state.time, 0.001)
        assertEquals(180.0, state.duration!!, 0.001)
        assertTrue(state.playing)
        assertEquals("nd-1", state.tracks[0].songId)
        assertNull(state.tracks[1].songId)
        assertNull(state.tracks[1].album)
        assertEquals(0.5, state.tracks[0].level, 0.001)
        assertEquals(Player.REPEAT_MODE_ALL, Bridge.repeatMode(state.repeat))
    }

    @Test
    fun refusesAPageItCannotTrust() {
        assertNull(Bridge.parse(null))
        assertNull(Bridge.parse("null"))
        assertNull(Bridge.parse("not json"))
        assertNull(Bridge.parse("""{"tracks":[],"position":0}"""))
        assertNull(Bridge.parse("""{"tracks":[{"trackId":"a","title":"A","artist":"B"}],"position":3}"""))
        assertNull(Bridge.parse("""{"tracks":[{"title":"No id"}],"position":0}"""))
    }

    @Test
    fun keepsLevelsAndVolumeInRange() {
        val loud = Bridge.parse("""{"tracks":[{"trackId":"a","title":"A","artist":"B","level":7}],"position":0,"volume":3}""")!!
        assertEquals(1.0, loud.tracks[0].level, 0.001)
        assertEquals(1.0, loud.volume, 0.001)
    }

    @Test
    fun streamsFullSongsAndLooksUpTheRest() {
        val state = Bridge.parse(page)!!
        assertEquals("$server/api/full-song/nd-1", Bridge.streamAddress(server, state.tracks[0]))
        assertEquals("$server/api/listen/band-two", Bridge.streamAddress(server, state.tracks[1]))
        val odd = state.tracks[1].copy(trackId = "a b/c")
        assertEquals("$server/api/listen/a%20b%2Fc", Bridge.streamAddress(server, odd))
        assertEquals("$server/api/full-song/nd-1?bitrate=160", Bridge.withQuality("$server/api/full-song/nd-1", 160))
        assertEquals("$server/api/full-song/nd-1", Bridge.withQuality("$server/api/full-song/nd-1", 0))
        assertEquals("content://media/1", Bridge.withQuality("content://media/1", 160))
        assertEquals(160, Bridge.qualityOf("$server/api/full-song/nd-1?bitrate=160"))
        assertEquals(0, Bridge.qualityOf("$server/api/full-song/nd-1"))
    }

    @Test
    fun findsCoversOnTheServerOrElsewhere() {
        assertEquals("$server/api/cover/x", Bridge.coverAddress(server, "/api/cover/x"))
        assertEquals("https://cdn.example/a.jpg", Bridge.coverAddress(server, "https://cdn.example/a.jpg"))
        val subpath = "https://example.com/soundscape"
        assertEquals("$subpath/api/cover/x", Bridge.coverAddress(subpath, "/api/cover/x"))
        assertEquals("$subpath/api/cover/x", Bridge.coverAddress(subpath, "/soundscape/api/cover/x"))
        assertNull(Bridge.coverAddress(server, "//evil.example/a.jpg"))
        assertNull(Bridge.coverAddress(server, "javascript:alert(1)"))
        assertNull(Bridge.coverAddress(server, null))
    }

    @Test
    fun countsAPlayLikeTheRestOfSoundscape() {
        assertTrue(Bridge.countsAsPlay(100.0, 200.0))
        assertFalse(Bridge.countsAsPlay(99.0, 200.0))
        assertTrue(Bridge.countsAsPlay(240.0, 1200.0))
        assertFalse(Bridge.countsAsPlay(20.0, 25.0))
        assertFalse(Bridge.countsAsPlay(500.0, null))
        assertEquals(1.0, Bridge.heardStep(10.0, 11.0), 0.001)
        assertEquals(0.0, Bridge.heardStep(10.0, 40.0), 0.001)
        assertEquals(0.0, Bridge.heardStep(10.0, 5.0), 0.001)
        assertEquals(0.0, Bridge.heardStep(null, 5.0), 0.001)
    }

    @Test
    fun picksUpTheTokenOnlyFromItsOwnServer() {
        assertEquals(
            "abc" to "listener",
            Bridge.readToken(server, "$server/desktop/connected#token=abc&user=listener"),
        )
        val subpath = "https://example.com/soundscape"
        assertEquals(
            "abc" to "listener",
            Bridge.readToken(subpath, "$subpath/desktop/connected#token=abc&user=listener"),
        )
        assertNull(Bridge.readToken(subpath, "https://example.com/desktop/connected#token=abc&user=listener"))
        assertEquals(
            "a+b" to "ana",
            Bridge.readToken(server, "soundscape-desktop://connected?token=a%2Bb&user=ana"),
        )
        assertNull(Bridge.readToken(server, "https://evil.example/desktop/connected#token=abc&user=x"))
        assertNull(Bridge.readToken(server, "$server/desktop/connected#token=&user=x"))
        assertNull(Bridge.readToken(server, "$server/stats#token=abc&user=x"))
        assertNull(Bridge.readToken(server, "$server/desktop/connected#token=%ZZ&user=x"))
    }

    @Test
    fun writesScriptsThePageUnderstands() {
        assertTrue(Bridge.command("next").contains("p.command(\"next\", undefined)"))
        assertTrue(Bridge.command("seek", 12.5).contains("p.command(\"seek\", 12.5)"))
        assertEquals(
            "$server/desktop/connect?device=Android%20%28Pixel%207%29&app=android",
            Bridge.connectAddress(server, "Android (Pixel 7)"),
        )
    }

    @Test
    fun opensTheLocalChannelOnlyToTheServer() {
        assertEquals("https://music.example.com", Bridge.originRule("https://music.example.com/"))
        assertEquals("https://music.example.com:8443", Bridge.originRule("https://music.example.com:8443/app"))
        assertEquals("http://192.168.1.5:3000", Bridge.originRule(" http://192.168.1.5:3000 "))
        assertNull(Bridge.originRule("ftp://music.example.com"))
        assertNull(Bridge.originRule("not a server"))
    }

    @Test
    fun tellsThePageWhatThePhonesPlayerIsDoing() {
        val script = Bridge.nativeReport("""{"id":"phone0001","state":{"playing":true,"title":"</script>"}}""")
        assertTrue(script.contains("window.soundscapeNativeReport"))
        assertTrue(script.contains("r(JSON.parse("))
        assertFalse(script.contains("</script>"))
        val parsed = parseQuotedJson(script)
        assertEquals("phone0001", parsed.getString("id"))
        assertTrue(parsed.getJSONObject("state").getBoolean("playing"))
    }

    @Test
    fun scalesVolumeCubicallyAndBuildsControlScripts() {
        assertEquals(0.0, Bridge.volumeGain(0.0), 0.0)
        assertEquals(1.0, Bridge.volumeGain(1.0), 0.0)
        assertEquals(0.125, Bridge.volumeGain(0.5), 1e-12)
        assertEquals(0.512, Bridge.volumeGain(0.8), 1e-12)
        assertEquals(0.0, Bridge.volumeGain(-0.2), 0.0)
        assertEquals(1.0, Bridge.volumeGain(1.5), 0.0)
        assertEquals(0.0, Bridge.volumeGain(Double.NaN), 0.0)

        val savedScript = Bridge.queueSaved("""{"id":"q1","ok":true,"name":"</script>"}""")
        assertTrue(savedScript.contains("soundscape-queue-saved"))
        assertFalse(savedScript.contains("</script>"))
        val quoted = savedScript.substringAfter("JSON.parse(").substringBefore(") })")
        val parsed = org.json.JSONObject(org.json.JSONObject("{\"v\":$quoted}").getString("v"))
        assertEquals("q1", parsed.getString("id"))
        assertTrue(parsed.getBoolean("ok"))

        assertTrue(Bridge.fullscreenState(true).contains("soundscape-fullscreen"))
        assertTrue(Bridge.fullscreenState(true).contains("detail: true"))
        assertTrue(Bridge.fullscreenState(false).contains("detail: false"))
    }

    @Test
    fun closesOpenDialogBeforeTheaterOnBack() {
        assertTrue(Bridge.CLOSE_OVERLAY.contains("p.closeOverlay"))
        assertTrue(Bridge.CLOSE_OVERLAY.contains("dialog[open]"))
        assertTrue(Bridge.CLOSE_OVERLAY.contains("key: 'Escape'"))
        assertTrue(Bridge.CLOSE_OVERLAY.contains("d.close()"))
        assertTrue(Bridge.CLOSE_OVERLAY.contains(".theater:not([hidden]) [aria-label=\"Close now playing view\"]"))
    }

    @Test
    fun followsOnlyAnotherDevice() {
        assertEquals("living-room-1", Bridge.followed("\"living-room-1\"", "this-phone-01"))
        assertNull(Bridge.followed("\"this-phone-01\"", "this-phone-01"))
        assertNull(Bridge.followed("null", "this-phone-01"))
        assertNull(Bridge.followed(null, "this-phone-01"))
    }

    @Test
    fun tellsPreviewsApartFromFullSongs() {
        assertFalse(Bridge.isPreviewStream("$server/api/full-song/nd-1", "$server/api/full-song/nd-1"))
        assertFalse(Bridge.isPreviewStream("$server/api/listen/t1", "$server/api/full-song/nd-1"))
        assertFalse(Bridge.isPreviewStream("http://music.example/api/listen/t1", "https://music.example/api/full-song/nd-1"))
        assertTrue(Bridge.isPreviewStream("$server/api/listen/t1", "$server/api/preview/t1"))
        assertTrue(Bridge.isPreviewStream("$server/api/listen/t1", "https://cdns-preview.dzcdn.net/stream/t1.mp3"))
        assertFalse(Bridge.isPreviewStream("$server/api/listen/t1", "$server/api/listen/t1"))
        assertFalse(Bridge.isPreviewStream("content://media/1", "content://media/1"))
        assertFalse(Bridge.isPreviewStream("$server/api/listen/t1", null))
    }

    @Test
    fun refusesConnectPathsInOpenIntentExtra() {
        assertTrue(Bridge.isAllowedOpenPage("/settings#this-app"))
        assertTrue(Bridge.isAllowedOpenPage("/notifications"))
        assertTrue(Bridge.isAllowedOpenPage("/album/123?play=1"))
        assertFalse(Bridge.isAllowedOpenPage(null))
        assertFalse(Bridge.isAllowedOpenPage("https://evil.example/"))
        assertFalse(Bridge.isAllowedOpenPage("//evil.example/settings"))
        assertFalse(Bridge.isAllowedOpenPage("/desktop/connected#token=x&user=y"))
        assertFalse(Bridge.isAllowedOpenPage("/desktop"))
        assertFalse(Bridge.isAllowedOpenPage("/DESKTOP/connect"))
        assertFalse(Bridge.isAllowedOpenPage("/foo/../desktop/connected#token=x&user=y"))
        assertFalse(Bridge.isAllowedOpenPage("/%64esktop/connected#token=x&user=y"))
    }

    private fun parseQuotedJson(script: String): org.json.JSONObject {
        val quoted = script.substringAfter("JSON.parse(").substringBefore("))")
        return org.json.JSONObject(org.json.JSONObject("{\"v\":$quoted}").getString("v"))
    }
}
