package io.github.novakr12.soundscape

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.webkit.ValueCallback
import android.webkit.WebResourceRequest
import android.webkit.WebView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.work.Configuration
import androidx.work.WorkManager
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
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowApplication
import org.robolectric.shadows.ShadowToast
import org.robolectric.shadows.ShadowWebView
import java.io.File
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlayerActivityTest {
    @Before
    fun setUpWorkManager() {
        val app = RuntimeEnvironment.getApplication()
        if (!WorkManager.isInitialized()) {
            WorkManager.initialize(app, Configuration.Builder().build())
        }
    }
    @Test
    fun backFromTheTroubleScreenShowsTheEarlierPage() {
        Settings.local(RuntimeEnvironment.getApplication()).server = "https://a.b"
        val controller = Robolectric.buildActivity(PlayerActivity::class.java).create().start()
        val activity = controller.get()
        val trouble = activity.findViewById<View>(R.id.trouble)
        val web = shadowOf(activity.findViewById<WebView>(R.id.web))
        web.pushEntryToHistory("https://a.b/music")
        web.pushEntryToHistory("https://a.b/feed")
        trouble.visibility = View.VISIBLE
        activity.onBackPressedDispatcher.onBackPressed()
        web.lastEvaluatedJavascriptCallback.onReceiveValue("false")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(View.GONE, trouble.visibility)
        assertEquals(1, web.goBackInvocations)
        controller.stop().destroy()
    }

    @Test
    fun ignoresUnsolicitedTokenIntentAndDesktopOpenExtra() {
        val app = RuntimeEnvironment.getApplication()
        val settings = Settings(app)
        settings.server = "https://a.b"
        settings.token = "real-token"
        settings.user = "alice"
        settings.askedToConnect = true

        val attackIntent = Intent(app, PlayerActivity::class.java)
            .setAction(PlayerActivity.ACTION_OPEN)
            .putExtra(PlayerActivity.EXTRA_PAGE, "/desktop/connected#token=evil&user=mallory")
        val controller = Robolectric.buildActivity(PlayerActivity::class.java, attackIntent).create().start().resume()
        val activity = controller.get()
        val webView = activity.findViewById<WebView>(R.id.web)
        val shadowWeb = shadowOf(webView)
        // /desktop/ path is refused and falls back to the home URL.
        assertEquals("https://a.b", shadowWeb.lastLoadedUrl)

        // Unsolicited handoff redirect is blocked when the app did not start connecting.
        val request = object : WebResourceRequest {
            override fun getUrl(): Uri = Uri.parse("soundscape-desktop://connected?token=evil&user=mallory")
            override fun isForMainFrame() = true
            override fun isRedirect() = false
            override fun hasGesture() = false
            override fun getMethod() = "GET"
            override fun getRequestHeaders(): MutableMap<String, String> = mutableMapOf()
        }
        assertTrue(shadowWeb.webViewClient.shouldOverrideUrlLoading(webView, request))
        assertEquals("real-token", settings.token)
        assertEquals("alice", settings.user)
        controller.pause().stop().destroy()
    }

    @Test
    fun clearsHistoryOnlyAfterNewServerLoads() {
        val app = RuntimeEnvironment.getApplication()
        val settings = Settings(app)
        settings.server = "https://a.b"
        settings.token = null
        settings.askedToConnect = true
        val controller = Robolectric.buildActivity(PlayerActivity::class.java).create().start().resume()
        val activity = controller.get()
        val webView = activity.findViewById<WebView>(R.id.web)
        val shadowWeb = shadowOf(webView)
        shadowWeb.pushEntryToHistory("https://a.b/music")
        shadowWeb.pushEntryToHistory("https://a.b/settings")

        controller.pause()
        settings.server = "https://c.d"
        controller.resume()
        assertEquals("https://c.d", shadowWeb.lastLoadedUrl)
        // Before the new server finishes loading, Back must not return to the old server.
        val fallbackBack = PlayerActivity::class.java.getDeclaredMethod("fallbackBack").apply { isAccessible = true }
        fallbackBack.invoke(activity)
        assertEquals(0, shadowWeb.goBackInvocations)

        // Once the new server finishes loading, history is cleared.
        shadowWeb.webViewClient.onPageFinished(webView, "https://c.d/")
        assertFalse(webView.canGoBack())
        controller.pause().stop().destroy()
    }

    @Test
    fun webDownloadsSanitizesAndPrunesSharedFilesAndWarnsOnBlob() {
        val app = RuntimeEnvironment.getApplication()
        assertEquals("viewpoint-2026.png", WebDownloads.sanitizeFileName("../dir/viewpoint-2026.png", "image/png"))
        assertEquals("soundscape-share.png", WebDownloads.sanitizeFileName("...", "image/png"))

        val tempDir = File(app.cacheDir, "test-share-${System.nanoTime()}")
        try {
            repeat(7) { index ->
                val f = WebDownloads.writeSharedFile(tempDir, "card-$index.png", byteArrayOf(1, 2, 3))
                f.setLastModified(1_000L + index * 100L)
            }
            val remaining = File(tempDir, "shared").listFiles().orEmpty()
            assertTrue(remaining.size <= 5)
        } finally {
            tempDir.deleteRecursively()
        }

        ShadowToast.reset()
        WebDownloads.enqueue(app, "blob:https://a.b/1234", null, null, "image/png")
        assertEquals(app.getString(R.string.download_unsupported), ShadowToast.getTextOfLatestToast())
    }

    @Test
    @Config(sdk = [28])
    fun legacyAndroidUsesAppExternalDirWhenStoragePermissionMissing() {
        val app = RuntimeEnvironment.getApplication()
        assertTrue(WebDownloads.needsLegacyStoragePermission(app))
        assertNull(
            runCatching {
                WebDownloads.enqueue(app, "https://a.b/api/export", "UA", "attachment; filename=export.json", "application/json")
            }.exceptionOrNull(),
        )
    }

    @Test
    fun reconnectingWithNotificationsOffRestoresDownloadSyncSchedule() {
        val app = RuntimeEnvironment.getApplication()
        val settings = Settings(app)
        settings.server = "https://a.b"
        settings.token = null
        settings.user = null
        settings.notifications = false
        settings.autoSyncLoved = true
        settings.askedToConnect = false

        val controller = Robolectric.buildActivity(PlayerActivity::class.java).create().start().resume()
        val activity = controller.get()
        val webView = activity.findViewById<WebView>(R.id.web)
        val shadowWeb = shadowOf(webView)
        // Auto-connect flow sets awaitingConnect = true and loads the connect page.
        assertTrue(shadowWeb.lastLoadedUrl.startsWith("https://a.b/desktop/connect"))
        shadowWeb.webViewClient.onPageFinished(webView, shadowWeb.lastLoadedUrl)
        val request = object : WebResourceRequest {
            override fun getUrl(): Uri = Uri.parse("soundscape-desktop://connected?token=tok123&user=alice")
            override fun isForMainFrame() = true
            override fun isRedirect() = false
            override fun hasGesture() = false
            override fun getMethod() = "GET"
            override fun getRequestHeaders(): MutableMap<String, String> = mutableMapOf()
        }
        assertTrue(shadowWeb.webViewClient.shouldOverrideUrlLoading(webView, request))
        assertEquals("tok123", settings.token)
        assertEquals("alice", settings.user)
        val workInfos = WorkManager.getInstance(app)
            .getWorkInfosForUniqueWork("download-sync")
            .get(5, TimeUnit.SECONDS)
        assertTrue(workInfos.isNotEmpty())
        controller.pause().stop().destroy()
    }

    @Test
    @Config(
        shadows = [ListeningFeature::class, ListeningCompat::class, NativePageWebView::class],
        instrumentedPackages = ["androidx.webkit"],
    )
    fun disconnectReloadsThePageAndForgetsItsNativePlayer() {
        val app = RuntimeEnvironment.getApplication()
        val settings = Settings(app)
        settings.server = "https://a.b"
        settings.token = "secret"
        val controller = Robolectric.buildActivity(PlayerActivity::class.java).create().start().resume()
        val activity = controller.get()
        val web = shadowOf(activity.findViewById<WebView>(R.id.web))
        val bridge = PlayerActivity::class.java.getDeclaredField("pageBridge").apply { isAccessible = true }
            .get(activity) as PageBridge
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(bridge.pageNative)
        val reloads = web.reloadInvocations
        PlayerActivity::class.java.getDeclaredMethod("disconnect").apply { isAccessible = true }.invoke(activity)
        assertEquals(reloads + 1, web.reloadInvocations)
        // The old page is still there and says it is native until the reload is done.
        shadowOf(Looper.getMainLooper()).idleFor(3, TimeUnit.SECONDS)
        assertFalse(bridge.pageNative)
        controller.pause().stop().destroy()
    }

    @Test
    fun aRestoredScreenDoesNotShowThePageOfTheServerBefore() {
        val app = RuntimeEnvironment.getApplication()
        val settings = Settings(app)
        settings.server = "https://a.b"
        settings.askedToConnect = true
        val saved = Bundle()
        val first = Robolectric.buildActivity(PlayerActivity::class.java).create().start().resume()
        shadowOf(first.get().findViewById<WebView>(R.id.web)).pushEntryToHistory("https://a.b/music")
        first.pause().stop().saveInstanceState(saved).destroy()
        fun restored(): String? {
            val next = Robolectric.buildActivity(PlayerActivity::class.java).create(saved)
            return shadowOf(next.get().findViewById<WebView>(R.id.web)).lastLoadedUrl.also { next.destroy() }
        }
        assertEquals("https://a.b/music", restored())
        settings.server = "https://c.d"
        assertEquals("https://c.d", restored())
    }

    @Test
    @Config(shadows = [TimerTrackingWebView::class])
    fun recreatingActivityAfterPauseResumesProcessWideWebTimers() {
        TimerTrackingWebView.reset()
        val app = RuntimeEnvironment.getApplication()
        val settings = Settings(app)
        settings.server = "https://a.b"
        settings.askedToConnect = true

        val first = Robolectric.buildActivity(PlayerActivity::class.java).create().start().resume()
        assertFalse(TimerTrackingWebView.timersPaused)
        first.pause()
        assertTrue(TimerTrackingWebView.timersPaused)

        // Destroying the paused activity resumes timers during tearDownWeb().
        first.stop().destroy()
        assertFalse(TimerTrackingWebView.timersPaused)

        // Even if timers are paused when a recreated activity starts fresh, onResume() resumes them.
        TimerTrackingWebView.timersPaused = true
        val recreated = Robolectric.buildActivity(PlayerActivity::class.java).create().start().resume()
        assertFalse(TimerTrackingWebView.timersPaused)
        recreated.pause().stop().destroy()
    }

    @Test
    fun concurrentNoticeChecksSerializeAndNeverPostDuplicates() {
        val app = RuntimeEnvironment.getApplication()
        ShadowApplication.setProcessName("${app.packageName}:playback")
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val inFlight = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val requests = AtomicInteger(0)
        val socket = ServerSocket(0)
        val server = "http://127.0.0.1:${socket.localPort}"
        val serverThread = thread(isDaemon = true) {
            while (!socket.isClosed) {
                runCatching {
                    socket.accept().use { client ->
                        val input = client.getInputStream().bufferedReader()
                        val path = input.readLine().split(" ")[1]
                        generateSequence { input.readLine().ifEmpty { null } }.toList()
                        val active = inFlight.incrementAndGet()
                        maxConcurrent.accumulateAndGet(active, Math::max)
                        try {
                            if (requests.incrementAndGet() == 1) {
                                firstEntered.countDown()
                                releaseFirst.await(5, TimeUnit.SECONDS)
                            }
                            val body = if ("after=1" in path) {
                                """{"notifications":[{"id":7,"read":false,"title":"New follower","body":"bo followed you","url":"/u/bo"}]}"""
                            } else {
                                """{"notifications":[]}"""
                            }
                            client.getOutputStream().write(
                                "HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body".toByteArray(),
                            )
                        } finally {
                            inFlight.decrementAndGet()
                        }
                    }
                }
            }
        }
        try {
            val settings = Settings.local(app)
            settings.server = server
            settings.token = "secret"
            settings.notifications = true
            settings.lastNotification = 1L
            settings.weeklyRecap = false
            settings.streakReminder = false
            settings.updateNotice = false

            val t1 = thread(isDaemon = true) { NoticeWorker.runCheck(app) }
            assertTrue(firstEntered.await(5, TimeUnit.SECONDS))
            val t2 = thread(isDaemon = true) { NoticeWorker.runCheck(app) }
            Thread.sleep(50)
            releaseFirst.countDown()
            t1.join(5_000)
            t2.join(5_000)

            assertEquals(1, maxConcurrent.get())
            assertEquals(7L, settings.lastNotification)
            val nm = shadowOf(app.getSystemService(NotificationManager::class.java))
            assertEquals(1, nm.allNotifications.size)
        } finally {
            releaseFirst.countDown()
            socket.close()
            serverThread.join(2_000)
            ShadowApplication.setProcessName(null)
        }
    }

    @Test
    fun startNotificationsDelaysPeriodicWorkAlongsideImmediateCheck() {
        val app = RuntimeEnvironment.getApplication()
        val settings = Settings(app)
        settings.server = "http://127.0.0.1:1"
        settings.token = "secret"
        settings.notifications = true
        settings.updateNotice = false
        settings.askedToConnect = true

        val controller = Robolectric.buildActivity(PlayerActivity::class.java).create().start().resume()
        try {
            val activity = controller.get()
            NoticeWorker.stop(app)
            PlayerActivity::class.java.getDeclaredMethod("startNotifications").apply { isAccessible = true }.invoke(activity)

            val periodic = WorkManager.getInstance(app)
                .getWorkInfosForUniqueWork(NoticeWorker.EVERY)
                .get(5, TimeUnit.SECONDS)
            val immediate = WorkManager.getInstance(app)
                .getWorkInfosForUniqueWork(NoticeWorker.NOW)
                .get(5, TimeUnit.SECONDS)
            assertTrue(periodic.isNotEmpty())
            assertTrue(immediate.isNotEmpty())
            assertTrue(periodic.first().initialDelayMillis >= TimeUnit.MINUTES.toMillis(NoticeWorker.INTERVAL_MINUTES))
        } finally {
            NoticeWorker.stop(app)
            controller.pause().stop().destroy()
        }
    }
}

@Implements(WebView::class)
class TimerTrackingWebView : ShadowWebView() {
    @Implementation
    fun pauseTimers() {
        timersPaused = true
    }

    @Implementation
    fun resumeTimers() {
        timersPaused = false
    }

    companion object {
        var timersPaused = false

        fun reset() {
            timersPaused = false
        }
    }
}

@Implements(WebViewFeature::class)
class ListeningFeature {
    companion object {
        @JvmStatic
        @Implementation
        fun isFeatureSupported(feature: String): Boolean = feature == WebViewFeature.WEB_MESSAGE_LISTENER
    }
}

@Implements(WebViewCompat::class)
class ListeningCompat {
    companion object {
        @JvmStatic
        @Implementation
        fun addWebMessageListener(
            web: WebView,
            name: String,
            origins: Set<String>,
            listener: WebViewCompat.WebMessageListener,
        ) = Unit

        @JvmStatic
        @Implementation
        fun removeWebMessageListener(web: WebView, name: String) = Unit
    }
}

@Implements(WebView::class)
class NativePageWebView : ShadowWebView() {
    @Implementation
    override fun evaluateJavascript(script: String, callback: ValueCallback<String>?) {
        super.evaluateJavascript(script, callback)
        if (script == Bridge.NATIVE_PAGE) callback?.onReceiveValue("true")
    }
}
