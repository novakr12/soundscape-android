package io.github.novakr12.soundscape

import android.Manifest
import android.annotation.SuppressLint
import android.app.SearchManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import java.util.concurrent.RejectedExecutionException

class PlayerActivity : AppCompatActivity() {
    private lateinit var web: WebView
    private lateinit var trouble: View
    private lateinit var server: String
    private lateinit var serviceClient: PlaybackServiceClient
    private lateinit var pageBridge: PageBridge
    private var picking: ValueCallback<Array<Uri>>? = null
    private val main = Handler(Looper.getMainLooper())
    private var visible = false
    private var resumed = false
    private var webPaused = false
    private var webDestroyed = false
    private var renderGonePending = false
    private var pagePlaying = false
    private var currentPageUrl: String? = null
    private var immersiveFullscreen = false
    private var awaitingConnect = false
    private var clearHistoryAfterLoad = false
    private var pendingDownload: PendingDownload? = null

    private data class PendingDownload(
        val address: String,
        val agent: String?,
        val disposition: String?,
        val kind: String?,
    )

    private val settingsActions = AppSettingsActions(
        activity = this,
        connect = {
            awaitingConnect = true
            web.loadUrl(Bridge.connectAddress(server, "Android (${Build.MODEL})"))
        },
        disconnect = ::disconnect,
        startNotifications = ::startNotifications,
        onWorker = ::onWorker,
    )

    private val tick = object : Runnable {
        override fun run() {
            if (isDestroyed) return
            followPage()
            if (visible || (!pageBridge.pageNative && pagePlaying)) {
                main.postDelayed(this, PAGE_TICK_MS)
            }
        }
    }

    private val ownDeviceId by lazy { Settings(this).deviceId }

    private fun isWebReady() = !isDestroyed && !webDestroyed && ::web.isInitialized

    private fun evalJs(script: String, callback: ((String?) -> Unit)? = null) {
        if (!isWebReady()) return
        if (callback == null) {
            web.evaluateJavascript(script, null)
        } else {
            web.evaluateJavascript(script) { callback(it) }
        }
    }

    private fun onWorker(work: () -> Unit) {
        try {
            Pools.io.execute(work)
        } catch (_: RejectedExecutionException) {
        }
    }

    private val askToNotify = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    private val askForStorage = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        val pending = pendingDownload ?: return@registerForActivityResult
        pendingDownload = null
        if (!isDestroyed) {
            WebDownloads.enqueue(this, pending.address, pending.agent, pending.disposition, pending.kind)
        }
    }

    private val pickFiles = registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { chosen ->
        picking?.onReceiveValue(chosen.toTypedArray())
        picking = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val saved = Settings(this).server
        if (saved == null) {
            startActivity(Intent(this, SetupActivity::class.java))
            finish()
            return
        }
        server = saved
        serviceClient = PlaybackServiceClient(
            context = this,
            host = object : PlaybackServiceClient.Host {
                override fun isAlive() = !isDestroyed
                override fun isVisible() = visible
                override fun isResumed() = resumed
                override fun isWebReady() = this@PlayerActivity.isWebReady()
                override fun currentServer() = server
                override fun evalJs(script: String, callback: ((String?) -> Unit)?) =
                    this@PlayerActivity.evalJs(script, callback)
                override fun onFollowSoon() = followSoon()
                override fun onNativePlaying() {
                    pagePlaying = false
                }
                override fun onPauseWebIfIdle() = pauseWebIfIdle()
                override fun onWaiveRendererIfIdle() = waiveRendererIfIdle()
            },
        )
        pageBridge = PageBridge(
            activity = this,
            settingsActions = settingsActions,
            host = object : PageBridge.Host {
                override fun isWebReady() = this@PlayerActivity.isWebReady()
                override fun onRequestTellPage() = serviceClient.requestTellPage()
                override fun onSpectrumWanted(wanted: Boolean) = serviceClient.setSpectrumWanted(wanted)
                override fun onSetFullscreen(on: Boolean?) = setFullscreen(on)
                override fun onSaveQueue(requestId: String, name: String) =
                    serviceClient.queueSaveQueueOrSend(requestId, name)
                override fun onObeyPage(text: String) = serviceClient.queueObeyPageOrSend(text)
                override fun onThemeChanged() = applyThemeColors()
                override fun onIconAccentChanged(accent: String?) {
                    if (visible) {
                        LauncherIcon.schedule(accent)
                    } else {
                        LauncherIcon.show(this@PlayerActivity, accent)
                    }
                }
            },
        )
        setContentView(R.layout.activity_main)
        web = findViewById(R.id.web)
        trouble = findViewById(R.id.trouble)
        val root = findViewById<View>(R.id.main_root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val mask = if (immersiveFullscreen) {
                WindowInsetsCompat.Type.ime() or WindowInsetsCompat.Type.displayCutout()
            } else {
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime() or
                    WindowInsetsCompat.Type.displayCutout()
            }
            val bars = insets.getInsets(mask)
            view.updatePadding(top = bars.top, bottom = bars.bottom, left = bars.left, right = bars.right)
            WindowInsetsCompat.CONSUMED
        }
        applyThemeColors()
        setUpWeb()
        findViewById<Button>(R.id.retry).setOnClickListener {
            if (!webDestroyed && ::web.isInitialized) retry()
        }
        findViewById<Button>(R.id.play_downloads).setOnClickListener {
            startActivity(Intent(this, DownloadsActivity::class.java))
        }
        findViewById<Button>(R.id.play_local).setOnClickListener {
            startActivity(Intent(this, LocalMusicActivity::class.java))
        }
        findViewById<Button>(R.id.change_server).setOnClickListener {
            startActivity(Intent(this, SetupActivity::class.java))
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!webDestroyed && ::web.isInitialized) {
                    web.evaluateJavascript(Bridge.CLOSE_OVERLAY) { closed ->
                        if (isDestroyed) return@evaluateJavascript
                        if (closed == "true") return@evaluateJavascript
                        fallbackBack()
                    }
                } else {
                    fallbackBack()
                }
            }
        })
        val settings = Settings(this)
        if (settings.token != null && settings.notifications) NoticeWorker.start(this)
        if (settings.token != null) DownloadSyncWorker.refreshSchedule(this)
        val app = applicationContext
        onWorker {
            OfflinePlays.send(app)
            NoticeWorker.checkForUpdate(app, Settings(app))
        }
        val savedServer = savedInstanceState?.getString(STATE_SERVER)
        val serverChanged = savedServer != null && savedServer != server
        if (serverChanged) stopOldServer()
        if (savedInstanceState == null || savedServer != server || web.restoreState(savedInstanceState) == null) {
            web.loadUrl(firstPage(intent.takeUnless { serverChanged }))
        } else {
            awaitingConnect = savedInstanceState.getBoolean(STATE_AWAITING_CONNECT, false)
        }
    }

    private fun retry() {
        trouble.visibility = View.GONE
        web.reload()
    }

    private fun applyThemeColors() {
        matchBarsToTheme()
        val page = AppAccent.currentPageColor(this)
        val text = AppAccent.currentTextColor(this)
        val muted = AppAccent.currentMutedColor(this)
        val accent = AppAccent.currentColor(this)
        findViewById<View>(R.id.main_root).setBackgroundColor(page)
        trouble.setBackgroundColor(page)
        if (!webDestroyed && ::web.isInitialized) web.setBackgroundColor(page)
        findViewById<TextView>(R.id.trouble_heading).setTextColor(text)
        findViewById<TextView>(R.id.trouble_detail).setTextColor(muted)
        val tint = ColorStateList.valueOf(accent)
        for (id in intArrayOf(R.id.retry, R.id.play_downloads, R.id.play_local)) {
            findViewById<Button>(id).backgroundTintList = tint
        }
        findViewById<Button>(R.id.change_server).setTextColor(accent)
    }

    private fun showTrouble(problem: CharSequence) {
        findViewById<TextView>(R.id.trouble_detail).text = getString(R.string.trouble_detail, server, problem)
        trouble.visibility = View.VISIBLE
    }

    private fun firstPage(intent: Intent?): String {
        val settings = Settings(this)
        if (intent?.action == MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH) {
            awaitingConnect = false
            val query = intent.getStringExtra(SearchManager.QUERY)?.trim().orEmpty()
            return if (query.isEmpty()) "$server/music" else "$server/music?q=${Uri.encode(query)}"
        }
        val page = intent?.takeIf { it.action == ACTION_OPEN }?.getStringExtra(EXTRA_PAGE)
        if (Bridge.isAllowedOpenPage(page)) {
            awaitingConnect = false
            return "$server$page"
        }
        if (settings.token == null && !settings.askedToConnect) {
            settings.askedToConnect = true
            awaitingConnect = true
            return Bridge.connectAddress(server, "Android (${Build.MODEL})")
        }
        awaitingConnect = false
        return server
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val known = intent.action == ACTION_OPEN ||
            intent.action == MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH
        if (!::web.isInitialized || webDestroyed) return
        if (known) {
            trouble.visibility = View.GONE
            web.loadUrl(firstPage(intent))
        } else if (trouble.isVisible && Settings(this).server == server) {
            retry()
        }
    }

    override fun onStart() {
        super.onStart()
        visible = true
        val app = applicationContext
        onWorker { Downloads.resume(app) }
        if (!webDestroyed && ::web.isInitialized) {
            web.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
        }
        serviceClient.watchSpectrum()
        if (pageBridge.pageNative) serviceClient.requestTellPage()
        main.removeCallbacks(tick)
        main.post(tick)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        if (renderGonePending) {
            renderGonePending = false
            recreate()
            return
        }
        resumeWeb()
        if (webDestroyed || !::web.isInitialized) return
        val now = Settings(this).server
        if (now != null && now != server) {
            server = now
            awaitingConnect = false
            trouble.visibility = View.GONE
            serviceClient.resetState()
            pageBridge.resetShown()
            if (immersiveFullscreen) setFullscreen(false)
            stopOldServer()
            pageBridge.nameThisDevice(web, server)
            pageBridge.listenToPage(web, server)
            clearHistoryAfterLoad = true
            web.loadUrl(server)
        } else if (pageBridge.listenToPage(web, server)) {
            web.reload()
        }
    }

    override fun onPause() {
        resumed = false
        pauseWebIfIdle()
        super.onPause()
    }

    override fun onStop() {
        visible = false
        LauncherIcon.applyPending(this)
        serviceClient.watchSpectrum()
        waiveRendererIfIdle()
        super.onStop()
    }

    private fun pauseWebIfIdle() {
        if (webPaused || isDestroyed || webDestroyed || !::web.isInitialized) return
        if (pageBridge.pageNative || !pagePlaying) {
            webPaused = true
            web.onPause()
            web.pauseTimers()
        }
    }

    private fun resumeWeb() {
        if (isDestroyed || webDestroyed || !::web.isInitialized) return
        // WebView timers are process-wide, so always resume them even after recreation.
        web.resumeTimers()
        if (!webPaused) return
        webPaused = false
        web.onResume()
    }

    private fun waiveRendererIfIdle() {
        if (isDestroyed || webDestroyed || !::web.isInitialized) return
        if (pageBridge.pageNative || !pagePlaying) {
            web.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_WAIVED, true)
        }
    }

    private fun followPage() {
        if (!isWebReady()) return
        if (visible) {
            pageBridge.followVisible(web, server, currentPageUrl)
        }
        if (pageBridge.pageNative) {
            if (visible) followDevice()
            return
        }
        if (serviceClient.syncStatusIfDetached()) {
            pagePlaying = false
            return
        }
        web.evaluateJavascript(Bridge.READ) { result ->
            if (!isWebReady()) return@evaluateJavascript
            val state = Bridge.parse(result)
            val wasPlaying = pagePlaying
            pagePlaying = state?.playing == true
            serviceClient.sendShowPage(state)
            if (pagePlaying) serviceClient.connect()
            if (pagePlaying && !wasPlaying && !visible) {
                main.removeCallbacks(tick)
                main.postDelayed(tick, PAGE_TICK_MS)
            }
        }
    }

    private fun followDevice() {
        web.evaluateJavascript(Bridge.FOLLOWED) { result ->
            if (isWebReady() && visible) serviceClient.followDevice(Bridge.followed(result, ownDeviceId))
        }
    }

    private fun followSoon() {
        if (isDestroyed) return
        main.removeCallbacks(tick)
        main.postDelayed(tick, FOLLOW_SOON_MS)
    }

    private fun stopOldServer() {
        AppBridgeProvider.stopNative(this, saveQueue = false)
        AppBridgeProvider.clearSavedQueue(this)
        AppBridgeProvider.clearLibrary(this)
    }

    private fun disconnect() {
        awaitingConnect = false
        val settings = Settings(this)
        val token = settings.token ?: return
        val home = server
        onWorker {
            runCatching { Net.delete("$home/api/token", token = token) }
        }
        NoticeWorker.stop(this)
        DownloadSyncWorker.stop(this)
        settings.forgetConnection()
        settings.askedToConnect = true
        serviceClient.resetState()
        if (immersiveFullscreen) setFullscreen(false)
        stopOldServer()
        AppBridgeProvider.refreshDiscord(this)
        if (!webDestroyed && ::web.isInitialized) {
            pageBridge.nameThisDevice(web, server)
            if (pageBridge.listenToPage(web, server)) {
                web.reload()
            }
        }
    }

    private fun startNotifications() {
        NoticeWorker.start(this, initialDelayMinutes = NoticeWorker.INTERVAL_MINUTES)
        NoticeWorker.checkNow(this)
        DownloadSyncWorker.refreshSchedule(this)
        val settings = Settings(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !NoticeWorker.allowed(this) &&
            !settings.askedForNotifications
        ) {
            settings.askedForNotifications = true
            askToNotify.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun fallbackBack() {
        if (immersiveFullscreen) {
            setFullscreen(false)
        } else if (!clearHistoryAfterLoad && !webDestroyed && ::web.isInitialized && web.canGoBack()) {
            trouble.visibility = View.GONE
            web.goBack()
        } else {
            moveTaskToBack(true)
        }
    }

    private fun setFullscreen(on: Boolean?) {
        val next = on ?: !immersiveFullscreen
        immersiveFullscreen = next
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (next) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
        findViewById<View>(R.id.main_root)?.let(ViewCompat::requestApplyInsets)
        if (!webDestroyed && ::web.isInitialized) {
            web.evaluateJavascript(Bridge.fullscreenState(next), null)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && immersiveFullscreen) {
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setUpWeb() {
        CookieManager.getInstance().setAcceptCookie(true)
        web.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            setSupportMultipleWindows(false)
            userAgentString = "$userAgentString ${Net.userAgent}"
        }
        pageBridge.nameThisDevice(web, server)
        pageBridge.listenToPage(web, server)
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val address = request.url.toString()
                val currentUrl = currentPageUrl ?: view.url
                if (request.isForMainFrame && (currentUrl == null || Server.isOwnPage(server, currentUrl))) {
                    val tokenPair = Bridge.readToken(server, address)
                    if (tokenPair != null) {
                        if (!awaitingConnect) return true
                        awaitingConnect = false
                        val (token, user) = tokenPair
                        val settings = Settings(this@PlayerActivity)
                        settings.connectAs(token, user)
                        DownloadSyncWorker.refreshSchedule(this@PlayerActivity)
                        if (settings.notifications) startNotifications()
                        pageBridge.nameThisDevice(web, server)
                        pageBridge.listenToPage(web, server)
                        Toast.makeText(this@PlayerActivity, R.string.connected, Toast.LENGTH_SHORT).show()
                        view.loadUrl(server)
                        return true
                    }
                }
                if (address.startsWith("soundscape-desktop:", ignoreCase = true)) return true
                if (Server.isOwnPage(server, address)) return false
                openOutside(request.url)
                return true
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                if (!webDestroyed && view === web && url != null) {
                    currentPageUrl = url
                }
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (!webDestroyed && view === web) {
                    currentPageUrl = url
                    if (clearHistoryAfterLoad && Server.isOwnPage(server, url)) {
                        clearHistoryAfterLoad = false
                        view.clearHistory()
                    }
                    view.evaluateJavascript(Bridge.OFFLINE_PAGE) {
                        if (isWebReady() && it == "true") showTrouble("HTTP 503")
                    }
                }
                CookieManager.getInstance().flush()
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (view == web && !webDestroyed) {
                    tearDownWeb()
                    if (resumed) {
                        recreate()
                    } else {
                        renderGonePending = true
                    }
                }
                return true
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) showTrouble(error.description)
            }

            override fun onReceivedHttpError(
                view: WebView,
                request: WebResourceRequest,
                response: WebResourceResponse,
            ) {
                if (request.isForMainFrame && Server.isAway(response.statusCode)) showTrouble("HTTP ${response.statusCode}")
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams,
            ): Boolean {
                picking?.onReceiveValue(null)
                picking = callback
                val kind = params.acceptTypes.firstOrNull { it.isNotBlank() && !it.startsWith(".") } ?: "*/*"
                return try {
                    pickFiles.launch(kind)
                    true
                } catch (_: ActivityNotFoundException) {
                    picking = null
                    false
                }
            }
        }
        web.setDownloadListener { address, agent, disposition, kind, _ ->
            if (WebDownloads.isHttpAddress(address) && WebDownloads.needsLegacyStoragePermission(this)) {
                pendingDownload = PendingDownload(address, agent, disposition, kind)
                askForStorage.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            } else {
                WebDownloads.enqueue(this, address, agent, disposition, kind)
            }
        }
    }

    private fun openOutside(address: Uri) {
        if (!Server.opensOutside(address.toString())) return
        try {
            startActivity(Intent(Intent.ACTION_VIEW, address))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.no_app_for_link, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyThemeColors()
    }

    private fun tearDownWeb() {
        if (webDestroyed || !::web.isInitialized) return
        if (webPaused) {
            webPaused = false
            web.resumeTimers()
        }
        webDestroyed = true
        if (::pageBridge.isInitialized) {
            pageBridge.detach(web)
        }
        web.webChromeClient = null
        web.webViewClient = object : WebViewClient() {
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail) = true
        }
        web.setDownloadListener(null)
        web.stopLoading()
        web.loadUrl("about:blank")
        (web.parent as? ViewGroup)?.removeView(web)
        web.destroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_AWAITING_CONNECT, awaitingConnect)
        if (::server.isInitialized) outState.putString(STATE_SERVER, server)
        if (!webDestroyed && ::web.isInitialized) web.saveState(outState)
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        if (::serviceClient.isInitialized) {
            if (!serviceClient.nativePlaying && ::server.isInitialized) {
                AppBridgeProvider.clearPageIfIdle(this, server)
            }
            serviceClient.release()
        } else if (::server.isInitialized) {
            AppBridgeProvider.clearPageIfIdle(this, server)
        }
        tearDownWeb()
        super.onDestroy()
    }

    companion object {
        const val ACTION_OPEN = "io.github.novakr12.soundscape.OPEN"
        const val EXTRA_PAGE = "page"
        private const val STATE_SERVER = "server"
        private const val STATE_AWAITING_CONNECT = "awaiting_connect"
        private const val PAGE_TICK_MS = 1000L
        private const val FOLLOW_SOON_MS = 500L
    }
}
