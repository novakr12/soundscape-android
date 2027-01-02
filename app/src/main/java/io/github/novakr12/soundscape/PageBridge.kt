package io.github.novakr12.soundscape

import android.app.Activity
import android.os.Build
import android.webkit.WebView
import android.widget.Toast
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject
import java.net.URI

internal class PageBridge(
    private val activity: Activity,
    private val settingsActions: AppSettingsActions,
    private val host: Host,
) {
    interface Host {
        fun isWebReady(): Boolean
        fun onRequestTellPage()
        fun onSpectrumWanted(wanted: Boolean)
        fun onSetFullscreen(on: Boolean?)
        fun onSaveQueue(requestId: String, name: String)
        fun onObeyPage(text: String)
        fun onThemeChanged()
        fun onIconAccentChanged(accent: String?)
    }

    var pageNative = false
        private set
    private var listening: String? = null
    private var shareListening: String? = null
    private var settingsShown: Pair<String, String>? = null
    private var downloadsShown: Pair<String, String>? = null
    private var downloadsVersion: DownloadVersion? = null
    private var downloadsPage: String? = null
    private var deviceScript: ScriptHandler? = null
    private val downloadChanges = Pools.serial("soundscape-page-downloads")

    fun resetShown() {
        settingsShown = null
        downloadsShown = null
        downloadsVersion = null
        downloadsPage = null
    }

    fun followVisible(web: WebView, server: String, currentPageUrl: String?) {
        if (!host.isWebReady()) return
        followSettingsPage(web, server, currentPageUrl)
        followDownloads(web, server)
        // Without a listener only a page from before Disconnect can still call itself native.
        if (!pageNative && listening != null) {
            web.evaluateJavascript(Bridge.NATIVE_PAGE) {
                if (!activity.isDestroyed && listening != null && it == "true") pageNative = true
            }
        }
    }

    fun listenToPage(web: WebView, server: String): Boolean {
        if (!host.isWebReady()) return false
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return false
        val origin = Bridge.originRule(server)
        if (origin != shareListening) {
            if (shareListening != null) WebViewCompat.removeWebMessageListener(web, SHARE_CHANNEL)
            if (origin != null) {
                WebViewCompat.addWebMessageListener(web, SHARE_CHANNEL, setOf(origin)) { _, message, _, isMainFrame, _ ->
                    if (isMainFrame) WebDownloads.shareFromPage(activity, message.data)
                }
            }
            shareListening = origin
        }
        val wanted = if (Settings(activity).token != null) origin else null
        if (wanted == listening) return false
        if (listening != null) WebViewCompat.removeWebMessageListener(web, NATIVE_CHANNEL)
        if (wanted != null) {
            WebViewCompat.addWebMessageListener(web, NATIVE_CHANNEL, setOf(wanted)) { _, message, _, isMainFrame, _ ->
                if (isMainFrame) fromPage(message.data)
            }
        }
        listening = wanted
        pageNative = false
        return true
    }

    fun nameThisDevice(web: WebView, server: String) {
        deviceScript?.remove()
        deviceScript = null
        if (!host.isWebReady()) return
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        val origin = Server.origin(server) ?: return
        val settings = Settings(activity)
        val script = Remote.pageScript(
            settings.deviceId,
            Remote.deviceName(Build.MODEL),
            nativeReady = settings.token != null,
        )
        deviceScript = WebViewCompat.addDocumentStartJavaScript(web, script, setOf(origin))
    }

    fun detach(web: WebView) {
        deviceScript?.remove()
        deviceScript = null
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            if (listening != null) {
                runCatching { WebViewCompat.removeWebMessageListener(web, NATIVE_CHANNEL) }
                listening = null
            }
            if (shareListening != null) {
                runCatching { WebViewCompat.removeWebMessageListener(web, SHARE_CHANNEL) }
                shareListening = null
            }
        }
    }

    private fun fromPage(text: String?) {
        if (activity.isDestroyed || text == null) return
        val item = runCatching { JSONObject(text) }.getOrNull() ?: return
        val kind = item.optString("do")
        // The app's own script sends these, also from a page that cannot use the native player.
        if (kind != "levelling" && kind != "equalizer") pageNative = true
        when (kind) {
            "hello" -> host.onRequestTellPage()
            "autoplay" -> Settings(activity).autoplay = item.optBoolean("on")
            "levelling" -> Settings(activity).levelling = item.optBoolean("on", true)
            "icon" -> host.onIconAccentChanged(
                item.optString("accent").takeIf { item.has("accent") && !item.isNull("accent") },
            )
            "accent" -> {
                val accent = item.optString("accent").takeIf { item.has("accent") && !item.isNull("accent") }
                val fallback = item.optString("fallback").takeIf { item.has("fallback") && !item.isNull("fallback") }
                val fromCover = if (item.has("fromCover") && !item.isNull("fromCover")) item.optBoolean("fromCover") else null
                val tinted = if (item.has("tinted") && !item.isNull("tinted")) item.optBoolean("tinted") else null
                AppAccent.applyFromPage(activity, accent, fallback, fromCover, tinted)
                host.onThemeChanged()
            }
            "theme" -> {
                val wanted = item.optString("theme").takeIf { item.has("theme") && !item.isNull("theme") }
                AppTheme.apply(activity, wanted)
                host.onThemeChanged()
            }
            "visualizer" -> host.onSpectrumWanted(item.optBoolean("on"))
            "equalizer" -> {
                val state = Equalizer.decodeObject(item) ?: return
                Settings(activity).equalizer = state
                AppBridgeProvider.applyEqualizer(activity)
            }
            "fullscreen" -> {
                val on = if (item.has("on") && !item.isNull("on") && item.opt("on") is Boolean) {
                    item.optBoolean("on")
                } else {
                    null
                }
                host.onSetFullscreen(on)
            }
            "savequeue" -> {
                val requestId = item.optString("id").takeIf { it.isNotEmpty() } ?: return
                host.onSaveQueue(requestId, item.optString("name"))
            }
            else -> {
                if (Remote.command(item) != null) {
                    host.onObeyPage(text)
                }
            }
        }
    }

    private fun followDownloads(web: WebView, server: String) {
        if (!host.isWebReady()) return
        web.evaluateJavascript(DownloadData.read()) { result ->
            if (!host.isWebReady()) return@evaluateJavascript
            val ask = DownloadData.parse(result) ?: return@evaluateJavascript
            val app = activity.applicationContext
            for (request in ask.requests) {
                when (request.kind) {
                    "download" -> if (Settings(activity).token == null) {
                        Toast.makeText(activity, R.string.downloads_connect_first, Toast.LENGTH_LONG).show()
                    } else {
                        changeDownloads { Downloads.add(app, server, request.tracks) }
                    }
                    "remove" -> changeDownloads { Downloads.remove(app, request.trackIds) }
                }
            }
            val states = if (ask.requests.isEmpty() && downloadsPage == ask.page && downloadsVersion != null) {
                val updated = Downloads.statesIfChanged(activity, downloadsVersion) ?: return@evaluateJavascript
                downloadsVersion = updated.second
                updated.first
            } else {
                val (fresh, latest) = Downloads.statesWithVersion(activity)
                downloadsVersion = latest
                downloadsPage = ask.page
                fresh
            }
            val push = DownloadData.push(BuildConfig.VERSION_NAME, states)
            if (ask.requests.isEmpty() && downloadsShown == ask.page to push) return@evaluateJavascript
            downloadsShown = ask.page to push
            web.evaluateJavascript(push, null)
        }
    }

    private fun changeDownloads(change: () -> Unit) {
        downloadChanges.execute {
            change()
            activity.runOnUiThread {
                downloadsShown = null
                downloadsVersion = null
            }
        }
    }

    private fun followSettingsPage(web: WebView, server: String, currentPageUrl: String?) {
        if (!host.isWebReady()) return
        val path = (currentPageUrl ?: web.url)?.let { runCatching { URI(it).rawPath }.getOrNull() }
        val expected = "${Server.basePath(server)}/settings"
        if (path != expected) {
            settingsShown = null
            return
        }
        web.evaluateJavascript(SettingsPage.read(server)) { result ->
            if (!host.isWebReady()) return@evaluateJavascript
            val ask = SettingsPage.parse(result)
            if (ask == null) {
                settingsShown = null
                return@evaluateJavascript
            }
            var error: String? = null
            for (command in ask.commands) error = settingsActions.obey(command) ?: error
            val payload = SettingsPage.payload(settingsActions.view(), error)
            if (error == null && settingsShown == ask.page to payload) return@evaluateJavascript
            settingsShown = ask.page to payload
            web.evaluateJavascript(SettingsPage.pushScript(payload), null)
        }
    }

    companion object {
        private const val NATIVE_CHANNEL = "soundscapeNative"
        private const val SHARE_CHANNEL = "soundscapeShare"
    }
}
