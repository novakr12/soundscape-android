package io.github.novakr12.soundscape

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.core.net.toUri
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AppBridgeProvider : ContentProvider() {
    private val main = Handler(Looper.getMainLooper())

    data class PlaybackStatus(
        val running: Boolean,
        val playingNatively: Boolean,
    )

    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val app = context?.applicationContext ?: return null
        return when (method) {
            METHOD_PREF_GET_STRING -> {
                val key = arg ?: return null
                Bundle().apply { putString(KEY_VALUE, Settings.local(app).getRawString(key)) }
            }
            METHOD_PREF_PUT_STRING -> {
                val key = arg ?: return null
                val remove = extras?.getBoolean(KEY_REMOVE, false) ?: false
                Settings.local(app).putRawString(key, if (remove) null else extras?.getString(KEY_VALUE))
                Bundle()
            }
            METHOD_PREF_GET_BOOLEAN -> {
                val key = arg ?: return null
                val default = extras?.getBoolean(KEY_DEFAULT, false) ?: false
                Bundle().apply { putBoolean(KEY_VALUE, Settings.local(app).getRawBoolean(key, default)) }
            }
            METHOD_PREF_PUT_BOOLEAN -> {
                val key = arg ?: return null
                val value = extras?.getBoolean(KEY_VALUE, false) ?: false
                Settings.local(app).putRawBoolean(key, value)
                Bundle()
            }
            METHOD_PREF_GET_LONG -> {
                val key = arg ?: return null
                val settings = Settings.local(app)
                val present = settings.hasRawKey(key)
                val default = extras?.getLong(KEY_DEFAULT, 0L) ?: 0L
                Bundle().apply {
                    putBoolean(KEY_PRESENT, present)
                    putLong(KEY_VALUE, if (present) settings.getRawLong(key, default) else default)
                }
            }
            METHOD_PREF_PUT_LONG -> {
                val key = arg ?: return null
                val remove = extras?.getBoolean(KEY_REMOVE, false) ?: false
                Settings.local(app).putRawLong(key, if (remove) null else extras?.getLong(KEY_VALUE, 0L))
                Bundle()
            }
            METHOD_PREF_DEVICE_ID -> Bundle().apply { putString(KEY_VALUE, Settings.local(app).deviceId) }
            METHOD_PREF_FORGET_CONNECTION -> {
                Settings.local(app).forgetConnection()
                Bundle()
            }
            METHOD_PREF_SETTINGS_SNAPSHOT -> {
                val snap = Settings.local(app).settingsSnapshot()
                Bundle().apply {
                    putBoolean(Settings.TOKEN, snap.connected)
                    putString(Settings.USER, snap.user)
                    putBoolean(Settings.NOTIFICATIONS, snap.notifications)
                    putBoolean(Settings.WIFI_ONLY, snap.downloadsWifiOnly)
                    putBoolean(Settings.WEEKLY_RECAP, snap.weeklyRecap)
                    putBoolean(Settings.STREAK_REMINDER, snap.streakReminder)
                    putBoolean(Settings.UPDATE_NOTICE, snap.updateNotice)
                    putString(Settings.UPDATE_AVAILABLE, snap.updateAvailable)
                    putBoolean(Settings.DISCORD, snap.discord)
                    putString(Settings.DISCORD_APP_ID, snap.discordAppId)
                    putInt(Settings.MOBILE_QUALITY, snap.mobileQuality)
                    putInt(Settings.DOWNLOAD_QUALITY, snap.downloadQuality)
                }
            }

            METHOD_DOWNLOADS_ADD -> {
                val server = extras?.getString(KEY_SERVER) ?: return Bundle()
                val background = extras?.getBoolean(KEY_BACKGROUND, false) ?: false
                val tracks = PlaybackCodecs.decodeTracks(extras.getString(KEY_TRACKS_JSON))
                if (tracks.isNotEmpty()) {
                    onMainOrNull { Downloads.add(app, server, tracks, background = background) } ?: return null
                }
                Bundle()
            }
            METHOD_DOWNLOADS_REMOVE -> {
                val ids = extras?.getStringArrayList(KEY_TRACK_IDS) ?: return Bundle()
                if (ids.isNotEmpty()) {
                    onMainOrNull { Downloads.remove(app, ids) } ?: return null
                }
                Bundle()
            }
            METHOD_DOWNLOADS_REMOVE_ALL -> {
                onMainOrNull { Downloads.removeAll(app) } ?: return null
                Bundle()
            }
            METHOD_DOWNLOADS_RESUME -> {
                val background = extras?.getBoolean(KEY_BACKGROUND, false) ?: false
                onMainOrNull { Downloads.resume(app, background) } ?: return null
                Bundle()
            }
            METHOD_DOWNLOADS_WIFI_ONLY -> {
                val wifiOnly = extras?.getBoolean(KEY_WIFI_ONLY, false) ?: false
                onMainOrNull { Downloads.setWifiOnly(app, wifiOnly) } ?: return null
                Bundle()
            }
            METHOD_DOWNLOADS_STATES -> {
                val current = onDownloadsReady(app) { Downloads.currentVersion(app) } ?: return null
                if (isUnchanged(extras, current)) return unchangedBundle(current)
                val (states, latest) = onDownloadsReady(app) { Downloads.statesWithVersion(app) } ?: return null
                val json = PlaybackCodecs.encodeStringMap(states)
                Bundle().apply {
                    putBoolean(KEY_UNCHANGED, false)
                    putVersion(this, latest ?: current)
                    putPossiblyStagedJson(app, this, json)
                }
            }
            METHOD_DOWNLOADS_SUMMARY -> {
                val current = onDownloadsReady(app) { Downloads.currentVersion(app) } ?: return null
                if (isUnchanged(extras, current)) return unchangedBundle(current)
                val (summary, latest) = onDownloadsReady(app) { Downloads.summaryWithVersion(app) } ?: return null
                Bundle().apply {
                    putBoolean(KEY_UNCHANGED, false)
                    putVersion(this, latest ?: current)
                    putString(KEY_SUMMARY, summary)
                }
            }
            METHOD_DOWNLOADS_STORED -> {
                val current = onDownloadsReady(app) { Downloads.currentVersion(app) } ?: return null
                if (isUnchanged(extras, current)) return unchangedBundle(current)
                val (items, latest) = onDownloadsReady(app) { Downloads.storedWithVersion(app) } ?: return null
                val json = PlaybackCodecs.encodeStoredList(items)
                Bundle().apply {
                    putBoolean(KEY_UNCHANGED, false)
                    putVersion(this, latest ?: current)
                    putPossiblyStagedJson(app, this, json)
                }
            }

            METHOD_OFFLINE_PLAYS_SEND -> {
                Pools.io.execute { OfflinePlays.send(app) }
                Bundle()
            }
            METHOD_OFFLINE_PLAYS_CLEAR -> {
                OfflinePlays.clear(app)
                Bundle()
            }

            METHOD_PLAYBACK_STATUS -> {
                val service = Playback.service
                Bundle().apply {
                    putBoolean(KEY_RUNNING, service != null)
                    putBoolean(KEY_PLAYING_NATIVELY, service?.playingNatively == true)
                }
            }
            METHOD_PLAYBACK_STOP_NATIVE -> {
                val saveQueue = extras?.getBoolean(KEY_SAVE_QUEUE, true) ?: true
                main.post { Playback.service?.stopNative(saveQueue = saveQueue) }
                Bundle()
            }
            METHOD_PLAYBACK_RENEW_NATIVE -> {
                main.post { Playback.service?.renewNative() }
                Bundle()
            }
            METHOD_PLAYBACK_CLEAR_LIBRARY -> {
                main.post { Playback.service?.clearLibrary() }
                Bundle()
            }
            METHOD_PLAYBACK_REFRESH_DISCORD -> {
                main.post { Playback.service?.refreshDiscord() }
                Bundle()
            }
            METHOD_PLAYBACK_CLEAR_PAGE_IF_IDLE -> {
                val server = extras?.getString(KEY_SERVER) ?: ""
                main.post {
                    Playback.service?.let { service ->
                        if (!service.playingNatively) service.showPage(null, server)
                    }
                }
                Bundle()
            }
            METHOD_PLAYBACK_APPLY_EQUALIZER -> {
                main.post {
                    val service = Playback.service
                    if (service != null) {
                        service.applyEqualizer()
                    } else {
                        val settings = Settings.local(app)
                        if (settings.autoSwitchEqByOutput) {
                            AudioOutputEq.currentOutput(app)?.let { settings.setEqualizerForOutput(it.key, settings.equalizer) }
                        }
                    }
                }
                Bundle()
            }
            METHOD_PLAYBACK_CLEAR_SAVED_QUEUE -> {
                QueueOps.clearFile(app.filesDir)
                main.post { Playback.service?.clearSavedQueue() }
                Bundle()
            }

            else -> null
        }
    }

    private fun isUnchanged(extras: Bundle?, current: DownloadVersion): Boolean {
        val sinceVersion = extras?.getLong(KEY_SINCE_VERSION, -1L) ?: -1L
        if (sinceVersion < 0L || sinceVersion != current.version) return false
        val sinceInstance = extras?.getString(KEY_SINCE_INSTANCE) ?: return false
        return sinceInstance == current.token
    }

    private fun unchangedBundle(current: DownloadVersion): Bundle = Bundle().apply {
        putBoolean(KEY_UNCHANGED, true)
        putVersion(this, current)
    }

    private fun putVersion(bundle: Bundle, version: DownloadVersion) {
        bundle.putLong(KEY_VERSION, version.version)
        bundle.putString(KEY_INSTANCE, version.token)
    }

    private fun putPossiblyStagedJson(app: Context, bundle: Bundle, json: String) {
        if (json.toByteArray(Charsets.UTF_8).size > QueueOps.INLINE_TRACKS_LIMIT_BYTES) {
            val staged = QueueOps.stageText(app.filesDir, QueueOps.DOWNLOADS_HANDOFF_PREFIX, json)
            if (staged != null) {
                bundle.putString(KEY_JSON_FILE, staged)
                return
            }
        }
        bundle.putString(KEY_JSON, json)
    }

    private fun <T> onDownloadsReady(app: Context, work: () -> T): T? {
        if (Downloads.isReadyOrEmpty(app) || Looper.myLooper() == Looper.getMainLooper()) {
            return work()
        }
        return onMainOrNull(work)
    }

    private fun <T> onMainOrNull(work: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) return work()
        val latch = CountDownLatch(1)
        var result: T? = null
        var failure: Throwable? = null
        main.post {
            try {
                result = work()
            } catch (error: Throwable) {
                failure = error
            } finally {
                latch.countDown()
            }
        }
        if (!latch.await(MAIN_WAIT_SECONDS, TimeUnit.SECONDS)) return null
        failure?.let { throw it }
        return result
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0

    companion object {
        const val METHOD_PREF_GET_STRING = "pref.get_string"
        const val METHOD_PREF_PUT_STRING = "pref.put_string"
        const val METHOD_PREF_GET_BOOLEAN = "pref.get_boolean"
        const val METHOD_PREF_PUT_BOOLEAN = "pref.put_boolean"
        const val METHOD_PREF_GET_LONG = "pref.get_long"
        const val METHOD_PREF_PUT_LONG = "pref.put_long"
        const val METHOD_PREF_DEVICE_ID = "pref.device_id"
        const val METHOD_PREF_FORGET_CONNECTION = "pref.forget_connection"
        const val METHOD_PREF_SETTINGS_SNAPSHOT = "pref.settings_snapshot"

        const val METHOD_DOWNLOADS_ADD = "downloads.add"
        const val METHOD_DOWNLOADS_REMOVE = "downloads.remove"
        const val METHOD_DOWNLOADS_REMOVE_ALL = "downloads.remove_all"
        const val METHOD_DOWNLOADS_RESUME = "downloads.resume"
        const val METHOD_DOWNLOADS_WIFI_ONLY = "downloads.wifi_only"
        const val METHOD_DOWNLOADS_STATES = "downloads.states"
        const val METHOD_DOWNLOADS_SUMMARY = "downloads.summary"
        const val METHOD_DOWNLOADS_STORED = "downloads.stored"

        const val METHOD_OFFLINE_PLAYS_SEND = "offline_plays.send"
        const val METHOD_OFFLINE_PLAYS_CLEAR = "offline_plays.clear"

        const val METHOD_PLAYBACK_STATUS = "playback.status"
        const val METHOD_PLAYBACK_STOP_NATIVE = "playback.stop_native"
        const val METHOD_PLAYBACK_RENEW_NATIVE = "playback.renew_native"
        const val METHOD_PLAYBACK_CLEAR_LIBRARY = "playback.clear_library"
        const val METHOD_PLAYBACK_REFRESH_DISCORD = "playback.refresh_discord"
        const val METHOD_PLAYBACK_CLEAR_PAGE_IF_IDLE = "playback.clear_page_if_idle"
        const val METHOD_PLAYBACK_APPLY_EQUALIZER = "playback.apply_equalizer"
        const val METHOD_PLAYBACK_CLEAR_SAVED_QUEUE = "playback.clear_saved_queue"

        const val KEY_VALUE = "value"
        const val KEY_DEFAULT = "default"
        const val KEY_PRESENT = "present"
        const val KEY_REMOVE = "remove"
        const val KEY_SERVER = "server"
        const val KEY_TRACKS_JSON = "tracks_json"
        const val KEY_TRACK_IDS = "track_ids"
        const val KEY_WIFI_ONLY = "wifi_only"
        const val KEY_BACKGROUND = "background"
        const val KEY_SINCE_VERSION = "since_version"
        const val KEY_SINCE_INSTANCE = "since_instance"
        const val KEY_VERSION = "version"
        const val KEY_INSTANCE = "instance"
        const val KEY_UNCHANGED = "unchanged"
        const val KEY_JSON = "json"
        const val KEY_JSON_FILE = "json_file"
        const val KEY_SUMMARY = "summary"
        const val KEY_RUNNING = "running"
        const val KEY_PLAYING_NATIVELY = "playing_natively"
        const val KEY_SAVE_QUEUE = "save_queue"

        private const val MAIN_WAIT_SECONDS = 5L

        fun uri(context: Context): Uri = "content://${context.packageName}.bridge".toUri()

        fun downloadsUri(context: Context): Uri = "content://${context.packageName}.bridge/downloads".toUri()

        fun call(context: Context, method: String, arg: String? = null, extras: Bundle? = null): Bundle? =
            runCatching { context.contentResolver.call(uri(context), method, arg, extras) }.getOrNull()

        fun playbackStatus(context: Context): PlaybackStatus {
            val result = call(context, METHOD_PLAYBACK_STATUS)
            return PlaybackStatus(
                running = result?.getBoolean(KEY_RUNNING, false) ?: false,
                playingNatively = result?.getBoolean(KEY_PLAYING_NATIVELY, false) ?: false,
            )
        }

        fun stopNative(context: Context, saveQueue: Boolean = true) {
            call(
                context,
                METHOD_PLAYBACK_STOP_NATIVE,
                extras = Bundle().apply { putBoolean(KEY_SAVE_QUEUE, saveQueue) },
            )
        }

        fun clearLibrary(context: Context) {
            call(context, METHOD_PLAYBACK_CLEAR_LIBRARY)
        }

        fun refreshDiscord(context: Context) {
            call(context, METHOD_PLAYBACK_REFRESH_DISCORD)
        }

        fun clearPageIfIdle(context: Context, server: String) {
            call(context, METHOD_PLAYBACK_CLEAR_PAGE_IF_IDLE, extras = Bundle().apply { putString(KEY_SERVER, server) })
        }

        fun applyEqualizer(context: Context) {
            call(context, METHOD_PLAYBACK_APPLY_EQUALIZER)
        }

        fun clearSavedQueue(context: Context) {
            call(context, METHOD_PLAYBACK_CLEAR_SAVED_QUEUE)
        }
    }
}
