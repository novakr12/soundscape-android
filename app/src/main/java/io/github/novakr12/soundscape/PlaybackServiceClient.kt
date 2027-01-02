package io.github.novakr12.soundscape

import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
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

@OptIn(UnstableApi::class)
internal class PlaybackServiceClient(
    private val context: Context,
    private val host: Host,
) {
    interface Host {
        fun isAlive(): Boolean
        fun isVisible(): Boolean
        fun isResumed(): Boolean
        fun isWebReady(): Boolean
        fun currentServer(): String
        fun evalJs(script: String, callback: ((String?) -> Unit)? = null)
        fun onFollowSoon()
        fun onNativePlaying()
        fun onPauseWebIfIdle()
        fun onWaiveRendererIfIdle()
        fun onCommandFailed(action: String, code: Int) = Unit
    }

    private val main = Handler(Looper.getMainLooper())
    private val waitingForService = mutableListOf<String>()
    private val waitingSaveQueue = mutableListOf<Pair<String, String>>()
    private var controller: ListenableFuture<MediaController>? = null
    private var connectedController: MediaController? = null
    private var pendingTellPage = false
    private var followed: String? = null
    var nativePlaying = false
        private set
    private var spectrumWanted = false

    fun syncStatusIfDetached(): Boolean {
        if (connectedController != null) return nativePlaying
        val status = AppBridgeProvider.playbackStatus(context)
        if (status.running) {
            nativePlaying = status.playingNatively
            if (nativePlaying) connect()
        } else {
            nativePlaying = false
        }
        return nativePlaying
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
            Bundle().apply {
                putBoolean(PlaybackBridge.KEY_ON, host.isVisible() && spectrumWanted)
                putBoolean(PlaybackBridge.KEY_VISIBLE, host.isVisible())
            },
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
                    if (connectedController !== c) return
                    connectedController = null
                    controller = null
                    nativePlaying = false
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

    fun followDevice(id: String?) {
        if (id == null && followed == null) return
        val active = connectedController?.takeIf { it.isConnected }
        if (active == null) {
            if (id != null) connect()
            return
        }
        followed = id
        sendCommand(
            active,
            PlaybackBridge.CMD_FOLLOW_DEVICE,
            Bundle().apply { putString(PlaybackBridge.KEY_DEVICE_ID, id) },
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
            sendObeyPage(active, text)
            return
        }
        waitingForService.add(text)
        connect()
    }

    fun resetState() {
        waitingForService.clear()
        waitingSaveQueue.clear()
        pendingTellPage = false
        followDevice(null)
        nativePlaying = false
        spectrumWanted = false
        watchSpectrum()
    }

    fun release() {
        waitingForService.clear()
        waitingSaveQueue.clear()
        followDevice(null)
        connectedController = null
        controller?.let { MediaController.releaseFuture(it) }
        controller = null
    }

    private fun flushWaitingCommands(target: MediaController) {
        if (waitingForService.isNotEmpty()) {
            val waiting = waitingForService.toList()
            waitingForService.clear()
            waiting.forEach { json -> sendObeyPage(target, json) }
        }
        if (waitingSaveQueue.isNotEmpty()) {
            val saves = waitingSaveQueue.toList()
            waitingSaveQueue.clear()
            saves.forEach { (requestId, name) -> sendSaveQueue(target, requestId, name) }
        }
    }

    private fun sendObeyPage(target: MediaController, text: String) {
        val args = PlaybackBridge.buildObeyPageBundle(context.cacheDir, text)
        val staged = args.getString(PlaybackBridge.KEY_COMMAND_FILE)
        sendCommand(target, PlaybackBridge.CMD_OBEY_PAGE, args) {
            if (staged != null) QueueOps.consumeStagedCommand(context.cacheDir, staged)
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

    private fun sendCommand(
        target: MediaController,
        command: SessionCommand,
        args: Bundle = Bundle.EMPTY,
        onFailure: ((Int) -> Unit)? = null,
    ) {
        val answer = target.sendCustomCommand(command, args)
        val timeout = Runnable { if (!answer.isDone && connectedController === target) reconnect() }
        main.postDelayed(timeout, ANSWER_WITHIN_MS)
        answer.addListener({
            main.removeCallbacks(timeout)
            val result = runCatching { answer.get() }.getOrElse { error ->
                Log.w(TAG, "Playback command ${command.customAction} failed", error)
                onFailure?.invoke(SessionError.ERROR_UNKNOWN)
                host.onCommandFailed(command.customAction, SessionError.ERROR_UNKNOWN)
                return@addListener
            }
            if (result.resultCode != SessionResult.RESULT_SUCCESS) {
                Log.w(TAG, "Playback command ${command.customAction} failed (${result.resultCode})")
                onFailure?.invoke(result.resultCode)
                host.onCommandFailed(command.customAction, result.resultCode)
                if (result.resultCode == SessionError.ERROR_SESSION_DISCONNECTED && connectedController === target) {
                    reconnect()
                }
            }
        }, ContextCompat.getMainExecutor(context))
    }

    private fun reconnect() {
        val lost = controller
        connectedController = null
        controller = null
        pendingTellPage = true
        lost?.let { MediaController.releaseFuture(it) }
        connect()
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
            PlaybackBridge.ACTION_NATIVE_STATE -> {
                nativePlaying = args.getBoolean(PlaybackBridge.KEY_PLAYING_NATIVELY, false)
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

    private companion object {
        const val TAG = "PlaybackServiceClient"
        const val ANSWER_WITHIN_MS = 2_000L
    }
}
