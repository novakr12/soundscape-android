package io.github.novakr12.soundscape

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class RemoteTest {
    private val song = BridgeTrack("t1", "nav-1", "Song", "Band", "Record", "/api/cover/t1", 200.0, 0.7)

    @Test
    fun readsTheCommandsMeantForThePhone() {
        val commands = Remote.commands(
            """{"commands":[
                {"do":"pause"},{"do":"next"},{"do":"seek","time":42.5},{"do":"seek","time":-1},
                {"do":"volume","volume":0.4},{"do":"volume","volume":4},{"do":"send","to":"desktop0001"},
                {"do":"send","to":"x"},{"do":"format"},
                {"do":"take","position":1,"time":12,"tracks":[
                    {"trackId":"a","title":"One","artist":"Band"},
                    {"trackId":"b","title":"Two","artist":"Band","songId":"nav-2","duration":180,"level":0.42},
                    {"trackId":"c"}
                ]}
            ]}""",
        )
        assertEquals(RemoteCommand.Pause, commands[0])
        assertEquals(RemoteCommand.Next, commands[1])
        assertEquals(RemoteCommand.Seek(42.5), commands[2])
        assertEquals(RemoteCommand.Volume(0.4), commands[3])
        assertEquals(RemoteCommand.Send("desktop0001"), commands[4])
        val take = commands[5] as RemoteCommand.Take
        assertEquals(6, commands.size)
        assertEquals(listOf("a", "b"), take.tracks.map { it.trackId })
        assertEquals("nav-2", take.tracks[1].songId)
        assertEquals(1.0, take.tracks[0].level, 0.0)
        assertEquals(0.42, take.tracks[1].level, 0.0)
        assertEquals(1, take.position)
        assertEquals(12.0, take.time, 0.0)
        assertTrue(take.playing)
        assertTrue(Remote.commands("not json").isEmpty())
        assertTrue(Remote.commands(null).isEmpty())
        assertNull(Remote.command(JSONObject("""{"do":"take","position":3,"tracks":[{"trackId":"a","title":"One","artist":"Band"}]}""")))
    }

    @Test
    fun takesTheChosenSongWhenAnEarlierOneCannotBeRead() {
        fun chosen(position: Int): String {
            val take = Remote.command(
                JSONObject(
                    """{"do":"take","position":$position,"tracks":[
                        {"trackId":"a","title":"One","artist":"Band"},{"trackId":"b"},
                        {"trackId":"c","title":"Three","artist":"Band"},{"trackId":"d","title":"Four","artist":"Band"}
                    ]}""",
                ),
            ) as RemoteCommand.Take
            return take.tracks[take.position].trackId
        }
        assertEquals("a", chosen(0))
        assertEquals("c", chosen(2))
        assertEquals("d", chosen(3))
    }

    @Test
    fun readsASongToQueueUp() {
        val next = Remote.command(
            JSONObject("""{"do":"enqueue","next":true,"track":{"trackId":"a","title":"One","artist":"Band","songId":"nav-1","level":0.5}}"""),
        ) as RemoteCommand.Enqueue
        assertTrue(next.next)
        assertEquals("nav-1", next.track.songId)
        assertEquals(0.5, next.track.level, 0.0)
        val later = Remote.command(JSONObject("""{"do":"enqueue","track":{"trackId":"a","title":"One","artist":"Band"}}"""))
        assertFalse((later as RemoteCommand.Enqueue).next)
        assertNull(Remote.command(JSONObject("""{"do":"enqueue","track":{"trackId":"a"}}""")))
        assertNull(Remote.command(JSONObject("""{"do":"enqueue"}""")))
    }

    @Test
    fun readsRepeatAndJumps() {
        assertEquals(RemoteCommand.Repeat("one"), Remote.command(JSONObject("""{"do":"repeat","mode":"one"}""")))
        assertNull(Remote.command(JSONObject("""{"do":"repeat","mode":"twice"}""")))
        assertEquals(RemoteCommand.Shuffle(true), Remote.command(JSONObject("""{"do":"shuffle","on":true}""")))
        assertNull(Remote.command(JSONObject("""{"do":"shuffle","on":"yes"}""")))
        assertEquals(RemoteCommand.Jump(2), Remote.command(JSONObject("""{"do":"jump","ahead":2}""")))
        assertNull(Remote.command(JSONObject("""{"do":"jump","ahead":0}""")))
        assertNull(Remote.command(JSONObject("""{"do":"jump","ahead":11}""")))
        assertNull(Remote.command(JSONObject("""{"do":"jump","ahead":2.5}""")))

        assertEquals(RemoteCommand.Remove(3), Remote.command(JSONObject("""{"do":"remove","ahead":3}""")))
        assertNull(Remote.command(JSONObject("""{"do":"remove","ahead":0}""")))
        assertNull(Remote.command(JSONObject("""{"do":"remove","ahead":11}""")))

        assertEquals(RemoteCommand.Move(2, 5), Remote.command(JSONObject("""{"do":"move","from":2,"to":5}""")))
        assertNull(Remote.command(JSONObject("""{"do":"move","from":2,"to":2}""")))
        assertNull(Remote.command(JSONObject("""{"do":"move","from":0,"to":2}""")))
        assertNull(Remote.command(JSONObject("""{"do":"move","from":1,"to":11}""")))

        assertEquals(RemoteCommand.Sleep(SleepMode.Off), Remote.command(JSONObject("""{"do":"sleep","kind":"off"}""")))
        assertEquals(RemoteCommand.Sleep(SleepMode.AfterSong), Remote.command(JSONObject("""{"do":"sleep","kind":"song"}""")))
        assertEquals(RemoteCommand.Sleep(SleepMode.Seconds(120.0)), Remote.command(JSONObject("""{"do":"sleep","kind":"time","seconds":120}""")))
        assertNull(Remote.command(JSONObject("""{"do":"sleep","kind":"time","seconds":0.5}""")))
        assertNull(Remote.command(JSONObject("""{"do":"sleep","kind":"time","seconds":90000}""")))
        assertNull(Remote.command(JSONObject("""{"do":"sleep","kind":"unknown"}""")))
    }

    @Test
    fun reportsWhatPlaysNext() {
        val upNext = (1..12).map { song.copy(trackId = "n$it", title = "Next $it") }
        val state = JSONObject(
            Remote.report(
                "phone000001",
                "x",
                RemoteSnapshot(song, true, 1.0, 200.0, 0.5, "all", upNext, shuffle = true, sleep = SleepSnapshot.Remaining(45.5), transcoding = "FLAC 1024 to Opus 160 kbps"),
            ),
        )
            .getJSONObject("state")
        assertEquals("all", state.getString("repeat"))
        assertTrue(state.getBoolean("shuffle"))
        assertEquals("time", state.getJSONObject("sleep").getString("kind"))
        assertEquals(45.5, state.getJSONObject("sleep").getDouble("left"), 0.0)
        assertEquals("FLAC 1024 to Opus 160 kbps", state.getString("transcoding"))
        assertEquals(10, state.getJSONArray("upNext").length())
        assertEquals("Next 1", state.getJSONArray("upNext").getJSONObject(0).getString("title"))
        assertFalse(state.getJSONArray("upNext").getJSONObject(0).has("cover"))
        val afterSong = JSONObject(
            Remote.report("phone000001", "x", RemoteSnapshot(song, true, 1.0, 200.0, 0.5, sleep = SleepSnapshot.AfterSong)),
        ).getJSONObject("state")
        assertEquals("song", afterSong.getJSONObject("sleep").getString("kind"))
        val plain = JSONObject(Remote.report("phone000001", "x", RemoteSnapshot(song, true, 1.0, 200.0, 0.5))).getJSONObject("state")
        assertTrue(plain.isNull("repeat"))
        assertTrue(plain.isNull("shuffle"))
        assertTrue(plain.isNull("sleep"))
        assertTrue(plain.isNull("transcoding"))
        assertEquals(0, plain.getJSONArray("upNext").length())
    }

    @Test
    fun reportsWhatThePhonePlays() {
        val report = JSONObject(Remote.report("phone000001", "Soundscape on Pixel", RemoteSnapshot(song, true, 30.5, 200.0, 0.6)))
        assertEquals("phone000001", report.getString("id"))
        assertEquals("android", report.getString("kind"))
        val state = report.getJSONObject("state")
        assertTrue(state.getBoolean("playing"))
        assertFalse(state.getBoolean("loading"))
        assertEquals(30.5, state.getDouble("time"), 0.0)
        assertEquals("nav-1", state.getJSONObject("track").getString("songId"))
        val buffering = JSONObject(
            Remote.report("phone000001", "x", RemoteSnapshot(song, true, 0.0, 200.0, 0.6, loading = true)),
        ).getJSONObject("state")
        assertTrue(buffering.getBoolean("playing"))
        assertTrue(buffering.getBoolean("loading"))
        val paused = JSONObject(
            Remote.report("phone000001", "x", RemoteSnapshot(song, false, 0.0, 200.0, 0.6, loading = true)),
        ).getJSONObject("state")
        assertFalse(paused.getBoolean("playing"))
        assertFalse(paused.getBoolean("loading"))
        val idle = JSONObject(
            Remote.report("phone000001", "x", RemoteSnapshot(null, true, -2.0, null, 3.0, loading = true)),
        ).getJSONObject("state")
        assertFalse(idle.getBoolean("playing"))
        assertFalse(idle.getBoolean("loading"))
        assertTrue(idle.isNull("track"))
        assertTrue(idle.isNull("duration"))
        assertEquals(1.0, idle.getDouble("volume"), 0.0)
    }

    @Test
    fun handsTheQueueToAnotherDevice() {
        val tracks = (1..3).map { song.copy(trackId = "t$it", songId = null, album = null) }
        val body = JSONObject(Remote.send("desktop0001", tracks, 2, 15.0)!!)
        assertEquals("desktop0001", body.getString("to"))
        val command = body.getJSONObject("command")
        assertEquals("take", command.getString("do"))
        assertEquals(2, command.getInt("position"))
        assertEquals(3, command.getJSONArray("tracks").length())
        assertFalse(command.getJSONArray("tracks").getJSONObject(0).has("songId"))
        assertEquals(0.7, command.getJSONArray("tracks").getJSONObject(0).getDouble("level"), 0.0)
        assertFalse(Remote.handed(listOf(song.copy(level = 1.0))).getJSONObject(0).has("level"))
        assertNull(Remote.send("desktop0001", emptyList(), 0, 0.0))
        assertNull(Remote.send("bad", tracks, 0, 0.0))
        val many = (1..900).map { song.copy(trackId = "t$it") }
        val cut = JSONObject(Remote.send("desktop0001", many, 800, 0.0)!!).getJSONObject("command")
        val position = cut.getInt("position")
        assertEquals("t801", cut.getJSONArray("tracks").getJSONObject(position).getString("trackId"))
    }

    @Test
    fun skipsLocalTracksWhenHandingOffQueue() {
        val local = song.copy(trackId = LocalLibrary.trackId("content://media/1"))
        val mixed = listOf(local, song.copy(trackId = "t1"), local, song.copy(trackId = "t2"))
        assertNull(Remote.send("desktop0001", mixed, 0, 10.0))
        assertNull(Remote.send("desktop0001", mixed, 2, 10.0))
        val body = JSONObject(Remote.send("desktop0001", mixed, 3, 12.0)!!).getJSONObject("command")
        assertEquals(1, body.getInt("position"))
        val ids = (0 until body.getJSONArray("tracks").length()).map {
            body.getJSONArray("tracks").getJSONObject(it).getString("trackId")
        }
        assertEquals(listOf("t1", "t2"), ids)
    }

    @Test
    fun readsTheLiveStream() {
        val reader = EventReader()
        val lines = listOf(": connected", "", "event: command", "data: {\"to\":\"phone000001\"}", "", "data: x", "")
        val events = lines.mapNotNull { reader.line(it) }
        assertEquals(listOf("command" to "{\"to\":\"phone000001\"}", "message" to "x"), events)
        assertTrue(Remote.isForMe(events[0].second, "phone000001"))
        assertFalse(Remote.isForMe(events[0].second, "other000001"))
        assertFalse(Remote.isForMe("nope", "phone000001"))

        val huge = "a".repeat(300_000)
        assertNull(reader.line("event: command"))
        assertNull(reader.line("data: $huge"))
        assertNull(reader.line(""))
        assertNull(reader.line("data: ok"))
        assertEquals("message" to "ok", reader.line(""))
    }

    @Test
    fun namesThePhoneForThePage() {
        val id = Remote.newDeviceId(Random(1))
        assertTrue(Remote.isDeviceId(id))
        assertFalse(Remote.isDeviceId("short"))
        assertEquals("Soundscape on Pixel 8", Remote.deviceName("Pixel 8"))
        assertEquals("Soundscape on Android", Remote.deviceName(" "))
        val script = Remote.pageScript(id, "Soundscape on \"Test\"</script>")
        assertTrue(script.startsWith("window.soundscapeDeviceId = \"$id\";"))
        assertTrue(script.contains("\\\"Test\\\""))
        assertTrue(script.contains("window.soundscapeBridgeRemote = true;"))
        assertFalse(script.contains("window.soundscapeNativeEq = true;"))
        val fullScript = Remote.pageScript(id, "Soundscape on Pixel 8", nativeReady = true)
        assertTrue(fullScript.contains("window.soundscapeNativeQueueSave = true;"))
        assertTrue(fullScript.contains("window.soundscapeNativeFullscreen = true;"))
        assertTrue(fullScript.contains("window.soundscapeNativeEq = true;"))
        assertTrue(fullScript.contains("soundscape:player-options"))
        assertTrue(fullScript.contains("window.soundscapeApplyNativeEq"))
        assertTrue(fullScript.contains("window.soundscapeSendEq"))
        assertTrue(fullScript.contains("let lastLevelling = null;"))
        assertTrue(script.contains("soundscapeShare"))
        val eqScript = Remote.equalizerScript(EqualizerState(true, DoubleArray(Equalizer.BAND_COUNT) { 3.0 }))
        assertTrue(eqScript.contains("window.soundscapeApplyNativeEq"))
        assertTrue(eqScript.contains("\\\"enabled\\\":true"))
        assertTrue(Remote.holdScript(false).contains("soundscape-device-report"))
        assertEquals("https://music.example.com:8443", Server.origin("https://Music.Example.com:8443/soundscape"))
        assertEquals("http://192.168.1.5", Server.origin("http://192.168.1.5"))
        assertNull(Server.origin("ftp://x"))
    }

    @Test
    fun showsAnotherDevicesSongOnTheLockScreen() {
        val page = Bridge.parse(
            """{"tracks":[{"trackId":"t1","songId":null,"title":"Teardrop","artist":"Massive Attack","album":"Mezzanine",
                "cover":"/api/cover/t1","duration":330,"level":1}],"position":0,"time":32,"duration":330,"playing":true,
                "volume":0.6,"repeat":"off","remote":{"id":"desktop0001","name":"Soundscape desktop"}}""",
        )!!
        assertEquals("Soundscape desktop", page.remote)
        val shown = Bridge.lockScreen(page) { "Playing on $it" }
        assertEquals(3, shown.tracks.size)
        assertEquals(1, shown.position)
        assertEquals("Teardrop", shown.current.title)
        assertEquals("Playing on Soundscape desktop", shown.current.album)
        assertEquals(32.0, shown.time, 0.0)
        val local = page.copy(remote = null)
        assertEquals(local, Bridge.lockScreen(local) { "x" })
        assertNull(Bridge.parse("""{"tracks":[],"position":0}""")?.remote)
    }

    @Test
    fun readsTheFollowedDeviceFromTheList() {
        val json = """
            {"now":10000,"devices":[
              {"id":"other-device-1","name":"Desktop","at":9000},
              {"id":"living-room-1","name":"Living room","at":8000,"state":{
                "track":{"trackId":"t1","title":"Song","artist":"Band","album":null,"cover":null,"songId":"s1"},
                "playing":true,"loading":false,"time":30,"duration":200,"volume":0.5,"repeat":"off"}}
            ]}
        """.trimIndent()
        val state = Remote.watched(json, "living-room-1")!!
        assertEquals("Living room", state.remote)
        assertEquals("t1", state.tracks.single().trackId)
        assertTrue(state.playing)
        assertEquals(32.0, state.time, 0.001)
        assertEquals(200.0, state.duration!!, 0.001)
        val paused = Remote.watched(json.replace("\"playing\":true", "\"playing\":false"), "living-room-1")!!
        assertEquals(30.0, paused.time, 0.001)
        assertNull(Remote.watched(json, "other-device-1"))
        assertNull(Remote.watched(json, "desktop0002"))
        assertNull(Remote.watched(null, "living-room-1"))
    }

    @Test
    fun readsOneDeviceEvent() {
        val json = """
            {"now":10000,"device":{"id":"living-room-1","name":"Living room","at":8000,"state":{
              "track":{"trackId":"t1","title":"Song","artist":"Band","album":null,"cover":null,"songId":"s1"},
              "playing":true,"loading":false,"time":30,"duration":200,"volume":0.5,"repeat":"off"}}}
        """.trimIndent()
        val state = Remote.watched(json, "living-room-1")!!
        assertEquals("Living room", state.remote)
        assertEquals("t1", state.tracks.single().trackId)
        assertTrue(state.playing)
        assertEquals(32.0, state.time, 0.001)
        assertTrue(Remote.isAbout(json, "living-room-1"))
        assertFalse(Remote.isAbout(json, "desktop0002"))
        assertTrue(Remote.isAbout("""{"id":"living-room-1"}""", "living-room-1"))
        assertFalse(Remote.isAbout("nonsense", "x"))
    }

    @Test
    fun steersTheFollowedDevice() {
        val steer = JSONObject(Remote.steer("living-room-1", "seek", 12.5))
        assertEquals("living-room-1", steer.getString("to"))
        val seek = steer.getJSONObject("command")
        assertEquals("seek", seek.getString("do"))
        assertEquals(12.5, seek.getDouble("time"), 0.0)
        val pause = JSONObject(Remote.steer("living-room-1", "pause", null)).getJSONObject("command")
        assertEquals("pause", pause.getString("do"))
        assertFalse(pause.has("time"))
    }
}
