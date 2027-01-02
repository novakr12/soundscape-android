package io.github.novakr12.soundscape

import android.content.ComponentName
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.scheduler.Requirements
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionError
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowApplication
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowPausedSystemClock
import java.lang.reflect.Method
import java.net.ServerSocket
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlaybackServiceTest {
    private lateinit var controller: ServiceController<PlaybackService>
    private lateinit var service: PlaybackService
    private var web: ServerSocket? = null
    private val bodies = CopyOnWriteArrayList<String>()

    private fun tracks(count: Int) = (0 until count).map {
        BridgeTrack("t$it", "s$it", "Song $it", "Band", null, null, 200.0, 1.0)
    }

    private fun serve(port: Int = 0, answer: (String) -> Pair<Int, String>): String {
        val socket = ServerSocket(port)
        web = socket
        thread(isDaemon = true) {
            while (!socket.isClosed) {
                runCatching {
                    socket.accept().use { client ->
                        val input = client.getInputStream().bufferedReader()
                        val path = input.readLine().split(" ")[1]
                        val headers = generateSequence { input.readLine().ifEmpty { null } }.toList()
                        val length = headers.firstNotNullOfOrNull { it.substringAfter("Content-Length: ", "").toIntOrNull() }
                        if (length != null) bodies.add((1..length).map { input.read().toChar() }.joinToString(""))
                        val (status, body) = answer(path)
                        client.getOutputStream().write(
                            "HTTP/1.1 $status X\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body".toByteArray(),
                        )
                    }
                }
            }
        }
        return "http://127.0.0.1:${socket.localPort}"
    }

    private fun waitFor(stepMs: Long = 100, condition: () -> Boolean) {
        repeat(600) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(stepMs))
            if (condition()) return
            Thread.sleep(5)
        }
        throw AssertionError("It never happened")
    }

    private fun play(server: String, position: Int = 1, time: Double = 42.0): NativePlayback {
        Settings.local(service).server = server
        service.obeyPage(RemoteCommand.Take(tracks(6), position, time, true))
        return service.native!!
    }

    private fun follow(sent: MutableList<String>): String {
        val device = """{"id":"living-room-1","name":"Living room","at":1000,"state":{"track":""" +
            """{"trackId":"far","title":"Far","artist":"Band"},"playing":true,"time":30,"duration":200}}"""
        val server = serve { path ->
            sent.add(path)
            when (path) {
                "/api/devices" -> 200 to """{"now":1000,"devices":[$device]}"""
                "/api/devices/live", "/api/devices/command" -> 200 to ""
                else -> 502 to ""
            }
        }
        Settings.local(service).server = server
        Settings.local(service).token = "secret"
        service.followDevice("living-room-1")
        waitFor { service.session.player.currentMediaItem?.mediaId == "far" }
        return server
    }

    private fun assertPhoneKeepsTheControls(sent: List<String>) {
        val phone = service.native!!.player
        assertEquals(phone, service.session.player)
        service.session.player.pause()
        repeat(20) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertEquals(phone, service.session.player)
        assertFalse("/api/devices/command" in sent)
    }

    private fun pageClient(
        told: MutableList<String>,
        failed: MutableList<Pair<String, Int>> = CopyOnWriteArrayList(),
    ): PlaybackServiceClient {
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(
            ComponentName(service, PlaybackService::class.java),
            service.onBind(Intent("androidx.media3.session.MediaSessionService")),
        )
        return PlaybackServiceClient(
            service,
            object : PlaybackServiceClient.Host {
                override fun isAlive(): Boolean = true
                override fun isVisible(): Boolean = true
                override fun isResumed(): Boolean = true
                override fun isWebReady(): Boolean = true
                override fun currentServer(): String = ""
                override fun evalJs(script: String, callback: ((String?) -> Unit)?) {
                    told.add(script)
                }
                override fun onFollowSoon() = Unit
                override fun onNativePlaying() = Unit
                override fun onPauseWebIfIdle() = Unit
                override fun onWaiveRendererIfIdle() = Unit
                override fun onCommandFailed(action: String, code: Int) {
                    failed.add(action to code)
                }
            },
        )
    }

    private fun shortSong(): String {
        fun number(value: Int, bytes: Int) = (0 until bytes).map { (value shr (8 * it) and 0xff).toChar() }.joinToString("")
        val format = number(1, 2) + number(1, 2) + number(8_000, 4) + number(8_000, 4) + number(1, 2) + number(8, 2)
        return "RIFF" + number(8_036, 4) + "WAVEfmt " + number(16, 4) + format + "data" + number(8_000, 4) + "0".repeat(8_000)
    }

    private fun forget(vararg fields: String) = fields.forEach {
        Downloads::class.java.getDeclaredField(it).apply { isAccessible = true }.set(null, null)
    }

    @Before
    fun setUp() {
        forget("manager", "cache", "database")
        ShadowApplication.setProcessName("${RuntimeEnvironment.getApplication().packageName}:playback")
        controller = Robolectric.buildService(PlaybackService::class.java).create()
        service = controller.get()
    }

    @After
    fun tearDown() {
        controller.destroy()
        web?.close()
        ShadowApplication.setProcessName(null)
    }

    @Test
    fun keepsTheSongAndPlaceWhileTheServerIsDown() {
        val closed = ServerSocket(0).use { it.localPort }
        val playback = play("http://127.0.0.1:$closed")
        waitFor { playback.waitingUntil != 0L }
        assertTrue(playback.player.playWhenReady)
        waitFor(5_000) { !playback.player.playWhenReady }
        assertEquals(1, playback.player.currentMediaItemIndex)
        assertEquals(42_000L, playback.player.currentPosition)
    }

    @Test
    fun asksForTheSameSongAgainWhenTheServerIsBack() {
        val closed = ServerSocket(0).use { it.localPort }
        val playback = play("http://127.0.0.1:$closed")
        waitFor { playback.waitingUntil != 0L }
        val asked = CopyOnWriteArrayList<String>()
        serve(closed) { path -> asked.add(path).let { 404 to "" } }
        waitFor(1_000) { asked.any { it != "/health" } }
        assertEquals("/api/full-song/s1", asked.first { it != "/health" })
    }

    @Test
    fun waitsForTheConnectionAndGoesOnWhenItIsBack() {
        val closed = ServerSocket(0).use { it.localPort }
        val playback = play("http://127.0.0.1:$closed")
        waitFor { playback.waitingUntil != 0L }
        val network = shadowOf(service.getSystemService(ConnectivityManager::class.java))
        network.setActiveNetworkInfo(null)
        waitFor(5_000) { playback.player.playbackState == Player.STATE_IDLE }
        assertTrue(playback.player.playWhenReady)
        assertEquals(42_000L, playback.player.currentPosition)
        val callback = network.networkCallbacks.single()
        callback.onAvailable(ShadowNetwork.newInstance(1))
        assertEquals(Player.STATE_BUFFERING, playback.player.playbackState)
        assertEquals(1, playback.player.currentMediaItemIndex)
        assertTrue(network.networkCallbacks.isEmpty())
    }

    @Test
    fun aPauseWhileWaitingWins() {
        val closed = ServerSocket(0).use { it.localPort }
        val playback = play("http://127.0.0.1:$closed")
        waitFor { playback.waitingUntil != 0L }
        playback.obeyHere(RemoteCommand.Pause)
        assertEquals(0L, playback.waitingUntil)
        waitFor { playback.player.playbackState == Player.STATE_IDLE }
        assertFalse(playback.player.playWhenReady)
        assertEquals(1, playback.player.currentMediaItemIndex)
        assertEquals(42_000L, playback.player.currentPosition)
    }

    @Test
    fun skipsBrokenSongs() {
        val playback = play(serve { 404 to "" })
        waitFor { playback.player.currentMediaItemIndex == 4 && !playback.player.playWhenReady }
        assertEquals(0L, playback.waitingUntil)
    }

    @Test
    fun skipsASongThatKeepsFailingWhileTheServerAnswers() {
        val playback = play(serve { path -> if (path == "/health") 200 to "" else 502 to "" })
        waitFor { playback.waitingUntil != 0L }
        val since = SystemClock.elapsedRealtime()
        waitFor(1_000) { playback.player.currentMediaItemIndex == 2 }
        assertTrue(SystemClock.elapsedRealtime() - since in 60_000L..150_000L)
    }

    @Test
    fun skipsASongThatKeepsBreakingOffAfterHalfAMinute() {
        val playback = play(serve { path -> if (path == "/health") 200 to "" else error("The song breaks off") })
        waitFor { playback.waitingUntil != 0L }
        val since = SystemClock.elapsedRealtime()
        waitFor(1_000) { playback.player.currentMediaItemIndex == 2 }
        assertTrue(SystemClock.elapsedRealtime() - since in 30_000L..59_000L)
    }

    @Test
    fun keepsTheSongWhenTheServerAnswersOnlyOnce() {
        val asked = AtomicInteger()
        val playback = play(serve { path ->
            if (path == "/health" && asked.getAndIncrement() == 0) 200 to "" else error("The connection is gone")
        })
        waitFor(500) { asked.get() >= 4 }
        assertEquals(1, playback.player.currentMediaItemIndex)
        assertEquals(42_000L, playback.player.currentPosition)
        assertTrue(playback.player.playWhenReady)
    }

    @Test
    fun showsAndSteersTheFollowedDeviceUntilThePhonePlays() {
        val sent = CopyOnWriteArrayList<String>()
        val server = follow(sent)
        assertTrue(service.session.player.isPlaying)
        service.session.player.pause()
        waitFor { "/api/devices/command" in sent }
        val playback = play(server)
        assertEquals(playback.player, service.session.player)
        playback.obeyHere(RemoteCommand.Pause)
        assertEquals(playback.player, service.session.player)
        service.followDevice("living-room-1")
        waitFor { service.session.player.currentMediaItem?.mediaId == "far" }
        service.followDevice(null)
        assertEquals(playback.player, service.session.player)
    }

    @Test
    fun seekingOnTheFollowedDeviceMovesTheShownPlaceAndTellsItOnce() {
        val sent = CopyOnWriteArrayList<String>()
        follow(sent)
        bodies.clear()
        service.session.player.seekTo(90_000L)
        assertTrue(service.session.player.currentPosition in 90_000L..95_000L)
        waitFor { "/api/devices/command" in sent }
        repeat(20) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertEquals(1, sent.count { it == "/api/devices/command" })
        val body = JSONObject(bodies.single { "living-room-1" in it })
        assertEquals("living-room-1", body.getString("to"))
        assertEquals("seek", body.getJSONObject("command").getString("do"))
        assertEquals(90.0, body.getJSONObject("command").getDouble("time"), 0.0)
        assertEquals("far", service.session.player.currentMediaItem?.mediaId)
    }

    @Test
    fun aSongChosenInTheCarLeavesTheFollowedDeviceAlone() {
        val sent = CopyOnWriteArrayList<String>()
        val server = follow(sent)
        val car = service.session.player
        car.setMediaItems(service.itemsFor(server, tracks(3)), 1, 0L)
        car.play()
        assertPhoneKeepsTheControls(sent)
    }

    @Test
    fun downloadsKeepTheControlsAfterAPause() {
        val sent = CopyOnWriteArrayList<String>()
        follow(sent)
        service.playDownloads(tracks(3), 1)
        assertPhoneKeepsTheControls(sent)
    }

    @Test
    fun newMusicOnAPlayingPhoneKeepsTheControlsAfterAPause() {
        val sent = CopyOnWriteArrayList<String>()
        val server = follow(sent)
        val playback = play(server)
        val fromOutside = listOf(
            { service.session.player.setMediaItems(service.itemsFor(server, tracks(2)), 0, 0L) },
            { playback.obeyHere(RemoteCommand.Take(tracks(3), 1, 0.0, true)) },
        )
        for (start in fromOutside) {
            service.session.player.play()
            service.followDevice("living-room-1")
            waitFor { "/api/devices" in sent }
            shadowOf(Looper.getMainLooper()).idle()
            start()
            assertPhoneKeepsTheControls(sent)
            sent.clear()
        }
    }

    @Test
    fun goesOnWithDownloadsThatWereCutOff() {
        Downloads.add(service, "http://127.0.0.1:1", tracks(1), background = true)
        waitFor { Downloads.states(service).isNotEmpty() }
        forget("manager")
        Downloads.manager(service).requirements = Requirements(0)
        val app = shadowOf(RuntimeEnvironment.getApplication())
        while (app.nextStartedService != null) Unit
        Downloads.resume(service)
        assertEquals(SongDownloadService::class.java.name, app.nextStartedService?.component?.className)
    }

    @Test
    fun startsNoDownloadServiceWhileWaitingForWifi() {
        Downloads.add(service, "http://127.0.0.1:1", tracks(1), background = true)
        waitFor { Downloads.states(service).isNotEmpty() }
        forget("manager")
        shadowOf(service.getSystemService(ConnectivityManager::class.java)).setActiveNetworkInfo(null)
        val app = shadowOf(RuntimeEnvironment.getApplication())
        while (app.nextStartedService != null) Unit
        Downloads.resume(service)
        assertNull(app.nextStartedService)
        assertFalse(Downloads.manager(service).downloadsPaused)
    }

    @Test
    fun goesOnWithWaitingSongsInTheBackground() {
        val body = """{"connected":true,"title":"Loved","items":[{"kind":"song","track":${Car.trackJson(tracks(1).single())}}]}"""
        Settings.local(service).server = serve { 200 to body }
        Settings.local(service).token = "secret"
        Settings.local(service).autoSyncLoved = true
        Downloads.add(service, "http://127.0.0.1:1", tracks(1), background = true)
        waitFor { Downloads.states(service).isNotEmpty() }
        forget("manager")
        var checks = 0
        val outcome = DownloadSyncWorker.sync(service, background = true, isStoppedCheck = { ++checks > 2 })
        assertEquals(0, outcome.queued)
        assertEquals(3, checks)
        assertFalse(Downloads.manager(service).downloadsPaused)
    }

    @Test
    fun keepsEverySongOfALongQueue() {
        val playback = play(CarLibrary.OFFLINE)
        playback.replace(tracks(300), 0, 0.0, false)
        playback.player.seekTo(250, 0L)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(250, playback.player.currentMediaItemIndex)
        assertEquals(300, playback.tracks.size)
        assertEquals(300, playback.player.mediaItemCount)
    }

    @Test
    fun theAppConnectsAgainWhenThePlayerLostIt() {
        fun fieldOf(target: Any, name: String): Any {
            var type: Class<*>? = target.javaClass
            while (type != null) {
                val owner = type
                val found = runCatching { owner.getDeclaredField(name) }.getOrNull()
                if (found != null) {
                    found.isAccessible = true
                    found.get(target)?.let { return it }
                }
                type = owner.superclass
            }
            throw AssertionError("There is no field $name")
        }

        fun methodOf(target: Any, name: String, parameter: Class<*>? = null): Method {
            var type: Class<*>? = target.javaClass
            while (type != null) {
                val owner = type
                val found = if (parameter == null) {
                    runCatching { owner.getDeclaredMethod(name) }.getOrNull()
                } else {
                    runCatching { owner.getDeclaredMethod(name, parameter) }.getOrNull()
                }
                if (found != null) {
                    found.isAccessible = true
                    return found
                }
                type = owner.superclass
            }
            throw AssertionError("There is no method $name")
        }

        fun pageClients() = service.session.connectedControllers.filter {
            it.connectionHints.getBoolean(PlaybackBridge.HINT_PAGE_CLIENT, false)
        }

        val told = CopyOnWriteArrayList<String>()
        val client = pageClient(told)
        client.requestTellPage()
        waitFor { told.isNotEmpty() }
        val page = pageClients().single()
        val stub = fieldOf(fieldOf(service.session, "impl"), "sessionStub")
        val manager = methodOf(stub, "getConnectedControllersManager").invoke(stub)!!
        methodOf(manager, "removeController", MediaSession.ControllerInfo::class.java).invoke(manager, page)
        assertTrue(pageClients().isEmpty())
        told.clear()
        client.requestTellPage()
        waitFor { told.isNotEmpty() }
        client.release()
    }

    @Test
    fun keepsAPlayTheServerMissedAndSendsItLater() {
        val down = AtomicBoolean(true)
        val attempts = AtomicInteger(0)
        val server = serve {
            attempts.incrementAndGet()
            if (down.get()) 502 to "" else 200 to """{"status":"ok"}"""
        }
        Settings.local(service).server = server
        Settings.local(service).token = "secret"
        OfflinePlays.clear(service)
        service.report("play", tracks(3)[0], server, "secret")
        service.report("play", tracks(3)[1], server, "secret")
        val reported = CountDownLatch(1)
        service.onReporter { reported.countDown() }
        assertTrue(reported.await(20, TimeUnit.SECONDS))
        assertEquals(2, attempts.get())
        assertEquals(listOf("Song 0", "Song 1"), OfflinePlays.waiting(service).map { it.title })
        OfflinePlays.send(service)
        assertEquals(3, attempts.get())
        assertEquals(2, OfflinePlays.waiting(service).size)
        bodies.clear()
        down.set(false)
        service.report("play", tracks(3)[2], server, "secret")
        waitFor { OfflinePlays.waiting(service).isEmpty() }
        val sentNames = bodies.filter { "listen_type" in it }.flatMap { raw ->
            val payload = JSONObject(raw).getJSONArray("payload")
            (0 until payload.length()).map {
                payload.getJSONObject(it).getJSONObject("track_metadata").getString("track_name")
            }
        }
        assertEquals(listOf("Song 0", "Song 1", "Song 2"), sentNames)
    }

    @Test
    fun captivePortal200DoesNotDropOfflinePlays() {
        val server = serve { 200 to "<html><body>Hotel Wi-Fi Login</body></html>" }
        Settings.local(service).server = server
        Settings.local(service).token = "secret"
        OfflinePlays.clear(service)
        OfflinePlays.add(service, tracks(1)[0], 1_700_000_000)
        OfflinePlays.send(service)
        assertEquals(1, OfflinePlays.waiting(service).size)
    }

    @Test
    fun queueChangesReachThePlayerAndTheListAlike() {
        val playback = play(CarLibrary.OFFLINE)
        fun ids() = (0 until playback.player.mediaItemCount).map { playback.player.getMediaItemAt(it).mediaId }
        val extra = BridgeTrack("extra", "s-extra", "Extra", "Band", null, null, 200.0, 1.0)
        playback.obeyHere(RemoteCommand.Enqueue(extra, true))
        assertEquals(listOf("t0", "t1", "extra", "t2", "t3", "t4", "t5"), ids())
        playback.obeyHere(RemoteCommand.Remove(2))
        assertEquals(listOf("t0", "t1", "extra", "t3", "t4", "t5"), ids())
        playback.obeyHere(RemoteCommand.Move(1, 3))
        assertEquals(listOf("t0", "t1", "t3", "t4", "extra", "t5"), ids())
        assertEquals(ids(), playback.tracks.map { it.trackId })
        assertEquals("t1", playback.player.currentMediaItem?.mediaId)
        playback.obeyHere(RemoteCommand.Jump(3))
        assertEquals("extra", playback.player.currentMediaItem?.mediaId)
    }

    @Test
    fun theQueueComesBackPausedAfterTheServiceWasClosed() {
        val closed = ServerSocket(0).use { it.localPort }
        val server = "http://127.0.0.1:$closed"
        Settings.local(service).token = "secret"
        play(server, position = 3, time = 42.0)
        controller.destroy()
        controller = Robolectric.buildService(PlaybackService::class.java).create()
        service = controller.get()
        assertNull(service.native)
        PlaybackService::class.java.getDeclaredMethod("maybeRestoreQueue").apply { isAccessible = true }.invoke(service)
        val player = service.native!!.player
        assertEquals("t3", player.currentMediaItem?.mediaId)
        assertEquals(6, player.mediaItemCount)
        assertEquals(42_000L, player.currentPosition)
        assertFalse(player.playWhenReady)
    }

    @Test
    fun songsAddedAfterTheEndStartPlaying() {
        val song = shortSong()
        Settings.local(service).server = serve { 200 to song }
        service.obeyPage(RemoteCommand.Take(tracks(1), 0, 0.0, true))
        val playback = service.native!!
        waitFor { playback.player.playbackState == Player.STATE_ENDED }
        playback.obeyHere(RemoteCommand.Enqueue(tracks(2)[1], false))
        assertEquals(1, playback.player.currentMediaItemIndex)
        waitFor { playback.player.playbackState == Player.STATE_ENDED }
        NativePlayback::class.java.getDeclaredMethod("enqueueAll", List::class.java)
            .apply { isAccessible = true }
            .invoke(playback, tracks(4).drop(2))
        assertEquals(2, playback.player.currentMediaItemIndex)
        waitFor { playback.player.currentMediaItemIndex == 3 }
    }

    @Test
    fun theSleepTimerStopsASongThatIsStillLoading() {
        val loading = CountDownLatch(1)
        val playback = play(serve { loading.await().let { 404 to "" } })
        playback.obeyHere(RemoteCommand.Sleep(SleepMode.Seconds(5.0)))
        assertEquals(Player.STATE_BUFFERING, playback.player.playbackState)
        try {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(6))
            assertEquals(0L, playback.waitingUntil)
            assertFalse(playback.player.playWhenReady)
        } finally {
            loading.countDown()
        }
    }

    @Test
    fun aReloadedPageStaysQuietWhileThePhonePlays() {
        val song = shortSong()
        Settings.local(service).server = serve { 200 to song }
        service.obeyPage(RemoteCommand.Take(tracks(1), 0, 0.0, true))
        waitFor { service.playingNatively }
        val told = CopyOnWriteArrayList<String>()
        val client = pageClient(told)
        client.requestTellPage()
        waitFor { Remote.holdScript(true) in told }
        client.release()
    }

    @Test
    fun musicChosenInTheCarFollowsTheShuffleSetting() {
        val playback = play(CarLibrary.OFFLINE)
        Settings.local(service).shuffle = true
        val album = (0 until 40).map { tracks(1).single().copy(trackId = "car$it") }
        service.session.player.setMediaItems(service.itemsFor(CarLibrary.OFFLINE, album), 2, 0L)
        shadowOf(Looper.getMainLooper()).idle()
        val order = playback.tracks.map { it.trackId }
        assertEquals(listOf("car0", "car1", "car2"), order.take(3))
        assertNotEquals(album.map { it.trackId }, order)
        assertEquals(album.map { it.trackId }.toSet(), order.toSet())
        assertEquals(order, (0 until playback.player.mediaItemCount).map { playback.player.getMediaItemAt(it).mediaId })
        playback.obeyHere(RemoteCommand.Shuffle(false))
        assertEquals(album.map { it.trackId }, playback.tracks.map { it.trackId })
    }

    @Test
    fun theSameAlbumChosenAgainInTheCarIsShuffled() {
        val playback = play(CarLibrary.OFFLINE)
        Settings.local(service).shuffle = true
        val album = (0 until 40).map { tracks(1).single().copy(trackId = "car$it") }
        for (start in listOf(39, 0)) {
            service.session.player.setMediaItems(service.itemsFor(CarLibrary.OFFLINE, album), start, 0L)
            shadowOf(Looper.getMainLooper()).idle()
        }
        val order = playback.tracks.map { it.trackId }
        assertEquals("car0", order.first())
        assertNotEquals(album.map { it.trackId }, order)
        assertEquals(album.map { it.trackId }.toSet(), order.toSet())
    }

    @Test
    fun aTapInTheShuffleListPlaysThatSongFromTheListOnScreen() {
        val asked = AtomicInteger()
        Settings.local(service).server = serve {
            val round = asked.incrementAndGet()
            val items = (0 until 3).joinToString(",") { """{"kind":"song","track":{"trackId":"r$round-$it","title":"Song"}}""" }
            200 to """{"connected":true,"title":"Shuffle","items":[$items]}"""
        }
        Settings.local(service).token = "secret"
        val library = CarLibrary(service)
        val browser = MediaSession.ControllerInfo.createTestOnlyControllerInfo("car", 1, 1, 1, 1, true, Bundle.EMPTY, false)
        fun choose(id: String): MediaSession.MediaItemsWithStartPosition {
            val item = MediaItem.Builder().setMediaId(id).build()
            return library.onSetMediaItems(service.session, browser, mutableListOf(item), 0, 0L).get(10, TimeUnit.SECONDS)
        }
        val shown = library.onGetChildren(service.session, browser, Car.SHUFFLE, 0, 100, null).get(10, TimeUnit.SECONDS).value!!
        choose(Car.SHUFFLE)
        library.trim()
        val chosen = choose(shown[1].mediaId)
        assertEquals(listOf("r1-0", "r1-1", "r1-2"), chosen.mediaItems.map { it.mediaId })
        assertEquals(1, chosen.startIndex)
        library.release()
    }

    @Test
    fun pinsSavedDuringASyncAreSyncedAfterIt() {
        val first = CountDownLatch(1)
        val asked = CopyOnWriteArrayList<String>()
        Settings.local(service).server = serve { path ->
            asked.add(path)
            first.await()
            200 to """{"connected":true,"title":"List","items":[]}"""
        }
        Settings.local(service).token = "secret"
        Settings.local(service).autoSyncLoved = true
        val screen = Robolectric.buildActivity(DownloadsActivity::class.java).setup()
        val sync = DownloadsActivity::class.java.getDeclaredMethod("runSyncNow").apply { isAccessible = true }
        sync.invoke(screen.get())
        waitFor { asked.isNotEmpty() }
        Settings.local(service).pinnedDownloads = listOf(PinnedTarget("playlist:road", "Road"))
        sync.invoke(screen.get())
        first.countDown()
        waitFor { asked.any { "playlist" in it } }
        screen.pause().stop().destroy()
    }

    @Test
    fun followsARedirectToHttpsAsANewRequest() {
        val opened = mutableListOf<DataSpec>()
        fun sourceTo(target: String) = Downloads.HttpsRedirects(object : DataSource {
            override fun open(dataSpec: DataSpec): Long {
                opened.add(dataSpec)
                if (dataSpec.uri.scheme == "https") return 7L
                throw HttpDataSource.InvalidResponseCodeException(
                    307, null, null, mapOf("location" to listOf(target)), dataSpec, ByteArray(0),
                )
            }
            override fun read(buffer: ByteArray, offset: Int, length: Int) = 0
            override fun addTransferListener(transferListener: TransferListener) = Unit
            override fun getUri(): Uri? = null
            override fun close() = Unit
        })
        val spec = DataSpec(Uri.parse("http://music.example/api/preview/t1"))
        assertEquals(7L, sourceTo("https://previews.example/t1.mp3").open(spec))
        assertEquals("https://previews.example/t1.mp3", opened.last().uri.toString())
        assertThrows(HttpDataSource.InvalidResponseCodeException::class.java) { sourceTo("http://elsewhere.example/").open(spec) }
    }

    @Test
    fun switchesToFollowedDeviceAfterPhonesQueueEnds() {
        val song = shortSong()
        val device = """{"id":"living-room-1","name":"Living room","at":1000,"state":{"track":""" +
            """{"trackId":"far","title":"Far","artist":"Band"},"playing":true,"time":30,"duration":200}}"""
        val server = serve { path ->
            when (path) {
                "/api/devices" -> 200 to """{"now":1000,"devices":[$device]}"""
                "/api/devices/live", "/api/devices/command", "/api/devices/take", "/api/devices/leave", "/api/now-playing" -> 200 to "{}"
                else -> 200 to song
            }
        }
        Settings.local(service).server = server
        Settings.local(service).token = "secret"
        service.obeyPage(RemoteCommand.Take(tracks(1), 0, 0.0, true))
        val playback = service.native!!
        waitFor { playback.player.playbackState == Player.STATE_ENDED }
        assertTrue(playback.player.playWhenReady)
        service.followDevice("living-room-1")
        waitFor { service.session.player.currentMediaItem?.mediaId == "far" }
        assertNotEquals(playback.player, service.session.player)
    }

    @Test
    fun savesEndedQueueAtZeroInsteadOfSongEnd() {
        val song = shortSong()
        val server = serve { 200 to song }
        Settings.local(service).server = server
        Settings.local(service).token = "secret"
        service.obeyPage(RemoteCommand.Take(tracks(1), 0, 0.0, true))
        val playback = service.native!!
        waitFor { playback.player.playbackState == Player.STATE_ENDED }
        val savedMethod = NativePlayback::class.java.getDeclaredMethod("currentSavedQueue").apply { isAccessible = true }
        val saved = savedMethod.invoke(playback) as SavedQueue
        assertEquals(0.0, saved.time, 0.0)
    }

    @Test
    fun replacesStalePlayerCredentialsAfterLogin() {
        Settings.local(service).server = null
        Settings.local(service).token = null
        service.playDownloads(tracks(1), 0)
        val before = service.native!!
        assertEquals(CarLibrary.OFFLINE, before.server)
        assertEquals("", before.token)

        val server = "http://127.0.0.1:1"
        Settings.local(service).server = server
        Settings.local(service).token = "fresh-token"
        service.obeyPage(RemoteCommand.Take(tracks(2), 0, 0.0, false))
        val after = service.native!!
        assertNotEquals(before, after)
        assertEquals(server, after.server)
        assertEquals("fresh-token", after.token)
    }

    private fun playBeforeLogin(): NativePlayback {
        Settings.local(service).server = "http://127.0.0.1:1"
        Settings.local(service).token = null
        service.playDownloads(tracks(4), 2)
        return service.native!!
    }

    @Test
    fun theMusicGoesOnWithTheNewLoginAfterConnecting() {
        val before = playBeforeLogin()
        before.player.seekTo(42_000L)
        before.obeyHere(RemoteCommand.Repeat("all"))
        before.obeyHere(RemoteCommand.Volume(0.5))
        before.obeyHere(RemoteCommand.Sleep(SleepMode.AfterSong))
        Settings.local(service).connectAs("fresh-token", "ana")
        waitFor { service.native !== before }
        val after = service.native!!
        assertEquals("fresh-token", after.token)
        assertEquals(before.tracks, after.tracks)
        assertEquals(2, after.player.currentMediaItemIndex)
        assertEquals(42_000L, after.player.currentPosition)
        assertTrue(after.player.playWhenReady)
        assertNotEquals(Player.STATE_IDLE, after.player.playbackState)
        assertEquals(after.player, service.session.player)
        val state = JSONObject(after.report()).getJSONObject("state")
        assertEquals("all", state.getString("repeat"))
        assertEquals(0.5, state.getDouble("volume"), 0.0)
        assertEquals("song", state.getJSONObject("sleep").getString("kind"))
    }

    @Test
    fun addingASongAfterConnectingKeepsTheQueue() {
        val before = playBeforeLogin()
        Settings.local(service).token = "fresh-token"
        val extra = tracks(1).single().copy(trackId = "extra")
        service.obeyPage(RemoteCommand.Enqueue(extra, true))
        val after = service.native!!
        assertNotEquals(before, after)
        assertEquals(listOf("t0", "t1", "t2", "extra", "t3"), after.tracks.map { it.trackId })
        assertEquals("t2", after.player.currentMediaItem?.mediaId)
        assertTrue(after.player.playWhenReady)
    }

    @Test
    fun aCommandNeverBringsMusicOfAnotherServerAlong() {
        playBeforeLogin()
        Settings.local(service).server = "http://127.0.0.1:2"
        service.obeyPage(RemoteCommand.Play)
        assertNull(service.native)
    }

    @Test
    fun aSongChosenInTheCarAfterConnectingPlays() {
        val before = playBeforeLogin()
        before.player.pause()
        Settings.local(service).token = "fresh-token"
        val car = service.session.player
        car.setMediaItems(service.itemsFor("http://127.0.0.1:1", tracks(3)), 1, 0L)
        car.prepare()
        car.play()
        shadowOf(Looper.getMainLooper()).idle()
        val after = service.native!!
        assertEquals("fresh-token", after.token)
        assertEquals(3, after.tracks.size)
        assertEquals("t1", after.player.currentMediaItem?.mediaId)
        assertTrue(after.player.playWhenReady)
    }

    @Test
    fun takesThePagesEqualizerOnlyWhenThereIsNoneYet() {
        val told = CopyOnWriteArrayList<String>()
        val client = pageClient(told)
        client.requestTellPage()
        waitFor { Remote.ASK_EQUALIZER in told }
        told.clear()
        val preset = EqualizerState(true, DoubleArray(Equalizer.BAND_COUNT) { 2.0 })
        Settings.local(service).equalizer = preset
        client.requestTellPage()
        waitFor { Remote.equalizerScript(preset) in told }
        assertFalse(Remote.ASK_EQUALIZER in told)
        client.release()
    }

    @Test
    fun signsOffWhenNativePlayerStops() {
        val song = shortSong()
        val left = CopyOnWriteArrayList<String>()
        val server = serve { path ->
            if (path == "/api/devices/leave") left.add(path)
            when (path) {
                "/api/devices/live", "/api/devices", "/api/devices/take", "/api/devices/leave", "/api/now-playing" -> 200 to "{}"
                else -> 200 to song
            }
        }
        Settings.local(service).server = server
        Settings.local(service).token = "secret"
        service.obeyPage(RemoteCommand.Take(tracks(1), 0, 0.0, true))
        waitFor { service.playingNatively }
        service.stopNative(saveQueue = false)
        waitFor { "/api/devices/leave" in left }
    }

    @Test
    fun pushesOutputSwitchedEqualizerToPage() {
        val btPreset = EqualizerState(true, DoubleArray(Equalizer.BAND_COUNT) { 4.0 })
        Settings.local(service).setEqualizerForOutput("bt:headphones", btPreset)
        val told = CopyOnWriteArrayList<String>()
        val client = pageClient(told)
        client.requestTellPage()
        waitFor { told.isNotEmpty() }
        told.clear()
        val switchEq = PlaybackService::class.java
            .getDeclaredMethod("switchEqualizerToOutput", OutputDevice::class.java)
            .apply { isAccessible = true }
        switchEq.invoke(service, OutputDevice("bt:headphones", "Headphones"))
        waitFor { told.any { "window.soundscapeApplyNativeEq" in it } }
        assertEquals(btPreset, Settings.local(service).equalizer)
        client.release()
    }

    @Test
    fun doesNotAnnounceOrCountPreviewStreams() {
        val song = shortSong()
        val asked = CopyOnWriteArrayList<String>()
        val socket = ServerSocket(0)
        web = socket
        val server = "http://127.0.0.1:${socket.localPort}"
        thread(isDaemon = true) {
            while (!socket.isClosed) {
                runCatching {
                    socket.accept().use { client ->
                        val input = client.getInputStream().bufferedReader()
                        val path = input.readLine().split(" ")[1]
                        val headers = generateSequence { input.readLine().ifEmpty { null } }.toList()
                        val length = headers.firstNotNullOfOrNull { it.substringAfter("Content-Length: ", "").toIntOrNull() }
                        if (length != null) (1..length).forEach { input.read() }
                        asked.add(path)
                        val response = when {
                            path.startsWith("/api/listen/") ->
                                "HTTP/1.1 307 Temporary Redirect\r\nLocation: $server/api/preview/chart-1\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            path.startsWith("/api/preview/") ->
                                "HTTP/1.1 200 OK\r\nContent-Length: ${song.length}\r\nConnection: close\r\n\r\n$song"
                            path.startsWith("/1/submit-listens") ->
                                "HTTP/1.1 200 OK\r\nContent-Length: 15\r\nConnection: close\r\n\r\n{\"status\":\"ok\"}"
                            else ->
                                "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}"
                        }
                        client.getOutputStream().write(response.toByteArray())
                    }
                }
            }
        }
        Settings.local(service).server = server
        Settings.local(service).token = "secret"
        val previewTrack = BridgeTrack("chart-1", null, "Preview Song", "Band", null, null, 30.0, 1.0)
        service.obeyPage(RemoteCommand.Take(listOf(previewTrack), 0, 0.0, true))
        val playback = service.native!!
        waitFor { service.playingNatively }
        waitFor { playback.previews["chart-1"] == true }
        repeat(10) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            Thread.sleep(5)
        }
        assertTrue(asked.any { it.startsWith("/api/preview/") })
        assertFalse(asked.any { it.startsWith("/api/now-playing") })
        assertFalse(asked.any { it.startsWith("/1/submit-listens") })
    }

    @Test
    fun doesNotPauseOrSendWhenMovingLocalTrackToAnotherDevice() {
        val song = shortSong()
        val sent = CopyOnWriteArrayList<String>()
        val server = serve { path ->
            sent.add(path)
            when (path) {
                "/api/devices/live", "/api/devices", "/api/devices/take", "/api/devices/command", "/api/devices/leave" -> 200 to "{}"
                else -> 200 to song
            }
        }
        Settings.local(service).server = server
        Settings.local(service).token = "secret"
        val localTrack = LocalLibrary.buildTrack("content://com.android.externalstorage.documents/tree/p/document/a.mp3", "a.mp3", "Local", "Band", null, 200_000L)
        service.obeyPage(RemoteCommand.Take(listOf(localTrack), 0, 0.0, true))
        val playback = service.native!!
        playback.obeyHere(RemoteCommand.Send("desktop0001"))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(playback.player.playWhenReady)
        assertFalse("/api/devices/command" in sent)
    }

    @Test
    fun largeObeyPageCommandStagesThroughCacheAndSurfacesFailures() {
        Settings.local(service).server = CarLibrary.OFFLINE
        val told = CopyOnWriteArrayList<String>()
        val failed = CopyOnWriteArrayList<Pair<String, Int>>()
        val client = pageClient(told, failed)

        val longTitle = "Berliner Philharmoniker, Herbert von Karajan - Symphony No. 9 in D Minor, Op. 125"
        val bigTracks = (0 until 500).joinToString(",") { i ->
            """{"trackId":"big-$i","songId":"s-$i","title":"$longTitle ($i)","artist":"Berliner Philharmoniker","album":"Complete Symphonies","cover":"/api/cover/big-$i","duration":240,"level":1.0}"""
        }
        val hugeTake = """{"do":"take","position":3,"time":0,"playing":false,"tracks":[$bigTracks]}"""
        assertTrue(hugeTake.toByteArray(Charsets.UTF_8).size > QueueOps.INLINE_TRACKS_LIMIT_BYTES)

        client.queueObeyPageOrSend(hugeTake)
        waitFor { service.native?.tracks?.size == 500 }
        assertEquals("big-3", service.native!!.player.currentMediaItem?.mediaId)
        val leftover = service.cacheDir.listFiles { file ->
            file.name.startsWith(QueueOps.COMMAND_HANDOFF_PREFIX)
        }.orEmpty()
        assertTrue(leftover.isEmpty())

        // An invalid command returns ERROR_BAD_VALUE and is surfaced to the host instead of dropped.
        client.queueObeyPageOrSend("""{"do":"not-a-real-command"}""")
        waitFor { failed.isNotEmpty() }
        assertEquals(PlaybackBridge.ACTION_OBEY_PAGE to SessionError.ERROR_BAD_VALUE, failed.first())
        client.release()
    }

    @Test
    fun downloadsStatesIfChangedDetectsInstanceTokenChangeAtSameVersion() {
        val originalToken = Downloads.instanceToken
        try {
            Downloads.instanceToken = "instance-a"
            val (_, firstVersion) = Downloads.statesWithVersion(service)
            assertNotNull(firstVersion)
            assertNull(Downloads.statesIfChanged(service, firstVersion))

            // Changing the process instance token invalidates even when the numeric version matches.
            Downloads.instanceToken = "instance-b"
            val refreshed = Downloads.statesIfChanged(service, firstVersion)
            assertNotNull(refreshed)
            assertEquals("instance-b", refreshed!!.second?.token)
        } finally {
            Downloads.instanceToken = originalToken
        }
    }

    @Test
    fun reAddingDownloadInRemovingStateQueuesRestart() {
        assertTrue(Downloads.shouldAddDownload(null))
        assertTrue(Downloads.shouldAddDownload(Download.STATE_FAILED))
        assertTrue(Downloads.shouldAddDownload(Download.STATE_REMOVING))
        assertFalse(Downloads.shouldAddDownload(Download.STATE_QUEUED))
        assertFalse(Downloads.shouldAddDownload(Download.STATE_STOPPED))
        assertFalse(Downloads.shouldAddDownload(Download.STATE_DOWNLOADING))
        assertFalse(Downloads.shouldAddDownload(Download.STATE_COMPLETED))
        assertFalse(Downloads.shouldAddDownload(Download.STATE_RESTARTING))

        val item = tracks(1).single()
        val dm = Downloads.manager(service)
        dm.requirements = Requirements(Requirements.NETWORK_UNMETERED)
        shadowOf(service.getSystemService(ConnectivityManager::class.java)).setActiveNetworkInfo(null)
        Downloads.add(service, "http://127.0.0.1:1", listOf(item), background = true)
        waitFor { Downloads.states(service)[item.trackId] == "waiting" }

        // Put a STATE_REMOVING entry in Downloads.known to simulate a removal still in progress.
        val knownField = Downloads::class.java.getDeclaredField("known").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val known = knownField.get(Downloads) as MutableMap<String, Download>
        val existing = known[item.trackId]!!
        val removing = Download(
            DownloadRequest.Builder(item.trackId, existing.request.uri)
                .setCustomCacheKey(item.trackId)
                .setData(existing.request.data)
                .build(),
            Download.STATE_REMOVING,
            existing.startTimeMs,
            existing.updateTimeMs,
            existing.contentLength,
            existing.stopReason,
            Download.FAILURE_REASON_NONE,
        )
        known[item.trackId] = removing
        // Also transition the DownloadManager record so mergeRequest observes STATE_REMOVING.
        dm.removeDownload(item.trackId)
        Downloads.add(service, "http://127.0.0.1:1", listOf(item), background = true)
        waitFor {
            val state = known[item.trackId]?.state
            state == Download.STATE_QUEUED || state == Download.STATE_RESTARTING
        }
    }

    private fun deepSleep(ms: Long) {
        ShadowPausedSystemClock::class.java
            .getDeclaredMethod("deepSleep", Long::class.javaPrimitiveType)
            .apply { isAccessible = true }
            .invoke(null, ms)
    }

    @Test
    fun sleepTimerExpiredWhilePausedInDeepSleepDoesNotStopResumedMusic() {
        val song = shortSong()
        Settings.local(service).server = serve { 200 to song }
        service.obeyPage(RemoteCommand.Take(tracks(2), 0, 0.0, true))
        val playback = service.native!!
        playback.obeyHere(RemoteCommand.Sleep(SleepMode.Seconds(30.0)))
        playback.obeyHere(RemoteCommand.Pause)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(playback.player.playWhenReady)

        // Advance elapsedRealtime past the 30s deadline without advancing uptimeMillis (deep sleep).
        deepSleep(60_000L)

        playback.obeyHere(RemoteCommand.Play)
        assertTrue(playback.player.playWhenReady)
        val report = JSONObject(playback.report()).getJSONObject("state")
        assertTrue(report.isNull("sleep"))

        // Even after 40s of awake time, the old timer must not fade out or stop playback.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(40))
        assertTrue(playback.player.playWhenReady)
        assertTrue(playback.player.volume > 0.1f)
    }

    @Test
    fun sleepTimerShortensRemainingWaitAfterDeepSleepWhilePaused() {
        val loading = CountDownLatch(1)
        val playback = play(serve { loading.await().let { 404 to "" } })
        try {
            playback.obeyHere(RemoteCommand.Sleep(SleepMode.Seconds(30.0)))
            playback.obeyHere(RemoteCommand.Pause)
            shadowOf(Looper.getMainLooper()).idle()

            // Sleep 20s in deep sleep so only 10s remain on the 30s timer.
            deepSleep(20_000L)
            playback.obeyHere(RemoteCommand.Play)
            assertTrue(playback.player.playWhenReady)

            // Advancing 11s of awake time must expire the rescheduled timer (not wait 30s).
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(11))
            assertFalse(playback.player.playWhenReady)
        } finally {
            loading.countDown()
        }
    }
}
