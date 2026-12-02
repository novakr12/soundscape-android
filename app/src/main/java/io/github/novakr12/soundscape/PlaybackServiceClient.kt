package io.github.novakr12.soundscape

import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture

@OptIn(UnstableApi::class)
internal class PlaybackServiceClient(
    private val context: Context,
    private val main: Handler,
    private val host: Host,
) {
    interface Host {
        fun isAlive(): Boolean
        fun isVisible(): Boolean
        fun isResumed(): Boolean
        fun isPageNative(): Boolean
        fun isWebReady(): Boolean
        fun currentServer(): String
        fun evalJs(script: String, callback: ((String?) -> Unit)? = null)
        fun onFollowSoon()
        fun onNativePlaying()
        fun onPauseWebIfIdle()
        fun onWaiveRendererIfIdle()
    }

    private data class PendingTakeOver(
        val state: PageState,
        val server: String,
        val token: String,
        val readAt: Long,
    )

    private val waitingForService = mutableListOf<String>()
    private val waitingSaveQueue = mutableListOf<Pair<String, String>>()
    private var controller: ListenableFuture<MediaController>? = null
    private var connectedController: MediaController? = null
    private var pendingTellPage = false
    private var pendingTakeOver: PendingTakeOver? = null
    private var handingBack = false
    private var askingHandBack = false
    var nativePlaying = false
        private set
    var nativeForPage = false
        private set
    private var spectrumWanted = false

    fun syncStatusIfDetached(): Boolean {
        if (connectedController != null) return nativePlaying
        val status = AppBridgeProvider.playbackStatus(context)
        if (status.running) {
            nativePlaying = status.playingNatively
            nativeForPage = status.playingForPage
            if (nativePlaying) connect()
        } else {
            nativePlaying = false
            nativeForPage = false
        }
        return nativePlaying
    }

    fun maybeHandBackIfActive() {
        if (nativePlaying && host.isVisible() && nativeForPage) {
            handBackToPage()
        }
    }

    fun setSpectrumWanted(wanted: Boolean) {
        spectrumWanted = wanted
        watchSpectrum()
    }

    fun watchSpectrum() {
        val active = connectedController?.takeIf { it.isConnected } ?: return
        sendCommand(
            active,
            PlaybackBridge.CMD_WATCH_SPECTRUM,
            Bundle().apply { putBoolean(PlaybackBridge.KEY_ON, host.isVisible() && spectrumWanted) },
        )
    }

    fun connect() {
        if (controller != null || !host.isAlive()) return
        val hints = Bundle().apply { putBoolean(PlaybackBridge.HINT_PAGE_CLIENT, true) }
        val future = MediaController.Builder(
            context,
            SessionToken(context, ComponentName(context, PlaybackService::class.java)),
        )
            .setConnectionHints(hints)
            .setListener(object : MediaController.Listener {
                override fun onCustomCommand(
                    controller: MediaController,
                    command: SessionCommand,
                    args: Bundle,
                ): ListenableFuture<SessionResult> = handleServiceEvent(command, args)

                override fun onDisconnected(c: MediaController) {
                    if (connectedController === c) connectedController = null
                    controller = null
                    nativePlaying = false
                    nativeForPage = false
                    handingBack = false
                    askingHandBack = false
                }
            })
            .buildAsync()
        controller = future
        future.addListener({
            if (!host.isAlive()) return@addListener
            val built = runCatching { future.get() }.getOrNull()
            if (built == null || !built.isConnected) {
                if (controller === future) controller = null
                connectedController = null
                return@addListener
            }
            connectedController = built
            flushWaitingCommands(built)
            watchSpectrum()
            pendingTakeOver?.let { queued ->
                pendingTakeOver = null
                if (!host.isVisible() && !host.isPageNative() && !nativePlaying) {
                    sendTakeOver(queued.state, queued.server, queued.token, queued.readAt)
                }
            }
            if (pendingTellPage) {
                pendingTellPage = false
                sendCommand(built, PlaybackBridge.CMD_TELL_PAGE)
            }
            host.onFollowSoon()
        }, ContextCompat.getMainExecutor(context))
    }

    fun requestTellPage() {
        val active = connectedController?.takeIf { it.isConnected }
        if (active != null) {
            sendCommand(active, PlaybackBridge.CMD_TELL_PAGE)
        } else {
            pendingTellPage = true
            connect()
        }
    }

    fun sendShowPage(state: PageState?) {
        val target = connectedController?.takeIf { it.isConnected } ?: return
        sendCommand(
            target,
            PlaybackBridge.CMD_SHOW_PAGE,
            Bundle().apply {
                putString(PlaybackBridge.KEY_SERVER, host.currentServer())
                state?.let { putString(PlaybackBridge.KEY_STATE_JSON, PlaybackCodecs.encodePageState(it)) }
            },
        )
    }

    fun sendTakeOver(state: PageState, server: String, token: String, readAt: Long) {
        val active = connectedController?.takeIf { it.isConnected }
        if (active == null) {
            pendingTakeOver = PendingTakeOver(state, server, token, readAt)
            connect()
            return
        }
        pendingTakeOver = null
        sendCommand(
            active,
            PlaybackBridge.CMD_TAKE_OVER,
            Bundle().apply {
                putString(PlaybackBridge.KEY_STATE_JSON, PlaybackCodecs.encodePageState(state))
                putString(PlaybackBridge.KEY_SERVER, server)
                putString(PlaybackBridge.KEY_TOKEN, token)
                putLong(PlaybackBridge.KEY_READ_AT, readAt)
            },
        )
    }

    fun queueSaveQueueOrSend(requestId: String, name: String) {
        val active = connectedController?.takeIf { it.isConnected }
        if (active != null) {
            sendSaveQueue(active, requestId, name)
        } else {
            waitingSaveQueue.add(requestId to name)
            connect()
        }
    }

    fun queueObeyPageOrSend(text: String) {
        val active = connectedController?.takeIf { it.isConnected }
        if (active != null) {
            sendCommand(
                active,
                PlaybackBridge.CMD_OBEY_PAGE,
                Bundle().apply { putString(PlaybackBridge.KEY_COMMAND_JSON, text) },
            )
            return
        }
        waitingForService.add(text)
        connect()
    }

    fun handOverToPhone() {
        if (host.isPageNative() || !host.isWebReady()) return
        if (!Settings(context).backgroundPlayback) return
        val token = Settings(context).token ?: return
        if (nativePlaying) return
        if (connectedController == null && !AppBridgeProvider.playbackStatus(context).running) return
        val asked = SystemClock.elapsedRealtime()
        host.evalJs(Bridge.READ) { result ->
            if (!host.isAlive()) return@evalJs
            val state = Bridge.parse(result) ?: return@evalJs
            if (state.playing && state.remote == null && !host.isVisible()) {
                sendTakeOver(state, host.currentServer(), token, asked)
            }
        }
    }

    fun handBackToPage() {
        val active = connectedController?.takeIf { it.isConnected } ?: return
        if (handingBack || askingHandBack || !host.isWebReady()) return
        askingHandBack = true
        val future = active.sendCustomCommand(PlaybackBridge.CMD_HAND_BACK_STATE, Bundle.EMPTY)
        future.addListener({
            askingHandBack = false
            if (!host.isWebReady()) return@addListener
            val backJson = runCatching { future.get().extras.getString(PlaybackBridge.KEY_HAND_BACK_JSON) }.getOrNull()
            val back = PlaybackCodecs.decodeHandBack(backJson) ?: return@addListener
            host.evalJs(Bridge.handBack(back)) { result ->
                if (!host.isAlive() || result != "true") return@evalJs
                if (back.at == null) {
                    sendCommand(active, PlaybackBridge.CMD_HAND_BACK_FINISH)
                    return@evalJs
                }
                handingBack = true
                sendCommand(active, PlaybackBridge.CMD_HAND_BACK_START)
                watchHandBack(SystemClock.elapsedRealtime())
            }
        }, ContextCompat.getMainExecutor(context))
    }

    fun resetState() {
        waitingForService.clear()
        waitingSaveQueue.clear()
        pendingTellPage = false
        pendingTakeOver = null
        nativePlaying = false
        nativeForPage = false
        handingBack = false
        askingHandBack = false
        spectrumWanted = false
        watchSpectrum()
    }

    fun release() {
        waitingForService.clear()
        waitingSaveQueue.clear()
        pendingTakeOver = null
        connectedController = null
        controller?.let { MediaController.releaseFuture(it) }
        controller = null
    }

    private fun watchHandBack(started: Long) {
        main.postDelayed({
            if (!host.isWebReady() || !handingBack) return@postDelayed
            val active = connectedController?.takeIf { it.isConnected }
            if (active == null) {
                handingBack = false
                return@postDelayed
            }
            if (!host.isVisible()) {
                host.evalJs(Bridge.command("pause"))
                handingBack = false
                sendCommand(active, PlaybackBridge.CMD_HAND_BACK_ABANDON)
                return@postDelayed
            }
            host.evalJs(Bridge.READ) { result ->
                if (!host.isAlive() || !handingBack) return@evalJs
                val waited = SystemClock.elapsedRealtime() - started
                if (Bridge.handBackDone(Bridge.parse(result)) || waited > HAND_BACK_WITHIN_MS) {
                    handingBack = false
                    sendCommand(active, PlaybackBridge.CMD_HAND_BACK_FINISH)
                } else {
                    watchHandBack(started)
                }
            }
        }, HAND_BACK_STEP_MS)
    }

    private fun flushWaitingCommands(target: MediaController) {
        if (waitingForService.isNotEmpty()) {
            val waiting = waitingForService.toList()
            waitingForService.clear()
            waiting.forEach { json ->
                sendCommand(
                    target,
                    PlaybackBridge.CMD_OBEY_PAGE,
                    Bundle().apply { putString(PlaybackBridge.KEY_COMMAND_JSON, json) },
                )
            }
        }
        if (waitingSaveQueue.isNotEmpty()) {
            val saves = waitingSaveQueue.toList()
            waitingSaveQueue.clear()
            saves.forEach { (requestId, name) -> sendSaveQueue(target, requestId, name) }
        }
    }

    private fun sendSaveQueue(target: MediaController, requestId: String, name: String) {
        sendCommand(
            target,
            PlaybackBridge.CMD_SAVE_QUEUE,
            Bundle().apply {
                putString(PlaybackBridge.KEY_REQUEST_ID, requestId)
                putString(PlaybackBridge.KEY_NAME, name)
            },
        )
    }

    private fun sendCommand(target: MediaController, command: SessionCommand, args: Bundle = Bundle.EMPTY) {
        target.sendCustomCommand(command, args)
    }

    private fun handleServiceEvent(command: SessionCommand, args: Bundle): ListenableFuture<SessionResult> {
        return when (command.customAction) {
            PlaybackBridge.ACTION_RUN_IN_PAGE -> {
                val script = args.getString(PlaybackBridge.KEY_SCRIPT)
                if (!script.isNullOrEmpty() && host.isWebReady()) {
                    host.evalJs(script)
                    host.onFollowSoon()
                }
                Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            PlaybackBridge.ACTION_REPORT_TO_PAGE -> {
                val json = args.getString(PlaybackBridge.KEY_REPORT_JSON)
                if (!json.isNullOrEmpty() && host.isWebReady() && host.isVisible()) {
                    host.evalJs(Bridge.nativeReport(json))
                }
                Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            PlaybackBridge.ACTION_SPECTRUM -> {
                val bins = args.getByteArray(PlaybackBridge.KEY_BINS)
                if (bins != null && host.isVisible() && host.isWebReady()) {
                    host.evalJs(Bridge.spectrum(bins))
                }
                Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            PlaybackBridge.ACTION_READ_PAGE -> {
                val future = SettableFuture.create<SessionResult>()
                if (!host.isWebReady()) {
                    future.set(SessionResult(SessionResult.RESULT_SUCCESS, Bundle()))
                } else {
                    host.evalJs(Bridge.READ) { raw ->
                        future.set(
                            SessionResult(
                                SessionResult.RESULT_SUCCESS,
                                Bundle().apply { putString(PlaybackBridge.KEY_STATE_JSON, raw) },
                            ),
                        )
                    }
                }
                future
            }
            PlaybackBridge.ACTION_NATIVE_STATE -> {
                nativePlaying = args.getBoolean(PlaybackBridge.KEY_PLAYING_NATIVELY, false)
                nativeForPage = args.getBoolean(PlaybackBridge.KEY_PLAYING_FOR_PAGE, false)
                if (nativePlaying) {
                    host.onNativePlaying()
                    if ((!host.isResumed() || !host.isVisible()) && host.isWebReady()) {
                        host.evalJs("void 0") {
                            if (nativePlaying && host.isWebReady()) {
                                if (!host.isResumed()) host.onPauseWebIfIdle()
                                if (!host.isVisible()) host.onWaiveRendererIfIdle()
                            }
                        }
                    }
                }
                Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            else -> Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
        }
    }

    companion object {
        private const val HAND_BACK_STEP_MS = 50L
        private const val HAND_BACK_WITHIN_MS = 7000L
    }
}
