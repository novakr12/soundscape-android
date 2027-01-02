package io.github.novakr12.soundscape

import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.net.HttpURLConnection
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

abstract class DeviceLink(protected val server: String, protected val token: String) {
    protected val main = Handler(Looper.getMainLooper())
    private val posts = Pools.serial("soundscape-remote-posts")

    @Volatile
    protected var running = false
        private set

    @Volatile
    private var connection: HttpURLConnection? = null

    @Volatile
    private var listener: Thread? = null

    protected abstract fun onOpen()

    protected abstract fun onEvent(name: String, data: String)

    open fun start() {
        if (running) return
        running = true
        listener = thread(name = "soundscape-devices", isDaemon = true) { listen() }
    }

    fun stop() {
        running = false
        main.removeCallbacksAndMessages(null)
        val active = connection
        connection = null
        listener?.interrupt()
        if (active != null) disconnectOffMain(active)
        posts.shutdown()
    }

    fun send(body: String, done: (Boolean) -> Unit) {
        later {
            val answer = post("/api/devices/command", body)
            val ok = answer != null && answer.status in 200..299
            main.post {
                if (running) done(ok)
            }
        }
    }

    protected fun later(work: () -> Unit) {
        if (!running) return
        try {
            posts.execute(work)
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun stopOnUnauthorized() {
        if (!running) return
        stop()
    }

    private fun disconnectOffMain(active: HttpURLConnection) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Pools.io.execute {
                runCatching { active.disconnect() }
            }
        } else {
            runCatching { active.disconnect() }
        }
    }

    protected fun post(path: String, body: String): HttpAnswer? = ask {
        Net.postJson(
            address = "$server$path",
            body = body,
            token = token,
            connectTimeoutMs = 10_000,
            readTimeoutMs = 10_000,
        )
    }

    protected fun get(path: String): HttpAnswer? = ask { Net.get("$server$path", token) }

    private fun ask(request: () -> HttpAnswer): HttpAnswer? = runCatching {
        val answer = request()
        if (answer.status == 401) {
            stopOnUnauthorized()
            return@runCatching null
        }
        answer
    }.getOrNull()

    private fun listen() {
        while (running) {
            runCatching {
                val live = Net.open(
                    address = "$server/api/devices/live",
                    method = "GET",
                    token = token,
                    connectTimeoutMs = 15_000,
                    readTimeoutMs = READ_TIMEOUT_MS,
                    accept = "text/event-stream",
                )
                connection = live
                if (!running) {
                    disconnectOffMain(live)
                    return
                }
                try {
                    val status = live.responseCode
                    if (status == 401) {
                        stopOnUnauthorized()
                        return
                    }
                    if (status == 200) {
                        onOpen()
                        val reader = EventReader()
                        live.inputStream.bufferedReader().use { input ->
                            while (running) {
                                val line = input.readLine() ?: break
                                val event = reader.line(line) ?: continue
                                onEvent(event.first, event.second)
                            }
                        }
                    }
                } finally {
                    if (connection === live) connection = null
                    live.disconnect()
                }
            }
            if (!running) break
            try {
                Thread.sleep(RETRY_AFTER_MS)
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    private companion object {
        const val READ_TIMEOUT_MS = 60_000
        const val RETRY_AFTER_MS = 5_000L
    }
}

class RemoteLink(
    server: String,
    token: String,
    private val id: String,
    private val name: String,
    private val snapshot: () -> RemoteSnapshot,
    private val obey: (RemoteCommand) -> Unit,
) : DeviceLink(server, token) {
    private val reportSeq = AtomicLong(0)

    private val heartbeat = object : Runnable {
        override fun run() {
            reportNow()
        }
    }
    private val soon = Runnable { reportNow() }

    override fun start() {
        if (running) return
        super.start()
        main.post(heartbeat)
    }

    override fun onOpen() = take()

    override fun onEvent(name: String, data: String) {
        if (name == "command" && Remote.isForMe(data, id)) take()
    }

    fun reportSoon() {
        if (!running) return
        main.removeCallbacks(soon)
        main.postDelayed(soon, REPORT_AFTER_MS)
    }

    fun leave() {
        if (!running) return
        reportSeq.incrementAndGet()
        val payload = JSONObject().put("id", id).toString()
        later {
            runCatching {
                Net.postJson(
                    address = "$server/api/devices/leave",
                    body = payload,
                    token = token,
                    connectTimeoutMs = LEAVE_TIMEOUT_MS,
                    readTimeoutMs = LEAVE_TIMEOUT_MS,
                    readResponse = false,
                )
            }
        }
        stop()
    }

    private fun reportNow() {
        if (!running) return
        main.removeCallbacks(heartbeat)
        main.postDelayed(heartbeat, Remote.HEARTBEAT_MS)
        val seq = reportSeq.incrementAndGet()
        val body = Remote.report(id, name, snapshot())
        later {
            if (reportSeq.get() != seq) return@later
            post("/api/devices", body)
        }
    }

    private fun take() {
        later {
            val payload = JSONObject().put("id", id).toString()
            val answer = post("/api/devices/take", payload) ?: return@later
            val commands = Remote.commands(answer.body)
            if (commands.isEmpty()) return@later
            main.post {
                if (!running) return@post
                commands.forEach(obey)
                reportSoon()
            }
        }
    }

    private companion object {
        const val REPORT_AFTER_MS = 150L
        const val LEAVE_TIMEOUT_MS = 2_000
    }
}

class RemoteWatch(
    server: String,
    token: String,
    private val id: String,
    private val show: (PageState?) -> Unit,
) : DeviceLink(server, token) {
    fun command(name: String, value: Double?) = send(Remote.steer(id, name, value)) {}

    override fun onOpen() = later {
        val answer = get("/api/devices") ?: return@later
        if (answer.status == 200) tell(Remote.watched(answer.body, id))
    }

    override fun onEvent(name: String, data: String) {
        if (name == "device" && Remote.isAbout(data, id)) tell(Remote.watched(data, id))
        if (name == "gone" && Remote.isAbout(data, id)) tell(null)
    }

    private fun tell(state: PageState?) {
        main.post { if (running) show(state) }
    }
}
