package io.github.novakr12.soundscape

import android.content.ComponentName
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.Player
import androidx.media3.exoplayer.scheduler.Requirements
import androidx.media3.session.MediaSession
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
import java.lang.reflect.Method
import java.net.ServerSocket
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlaybackServiceTest {
    private lateinit var controller: ServiceController<PlaybackService>
    private lateinit var service: PlaybackService
    private var web: ServerSocket? = null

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
                        while (input.readLine().isNotEmpty()) Unit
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

        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(
            ComponentName(service, PlaybackService::class.java),
            service.onBind(Intent("androidx.media3.session.MediaSessionService")),
        )
        val told = CopyOnWriteArrayList<String>()
        val client = PlaybackServiceClient(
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
            },
        )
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
}
