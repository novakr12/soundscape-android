package io.github.novakr12.soundscape

import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import androidx.core.content.edit
import kotlin.math.roundToLong

data class SettingsSnapshot(
    val connected: Boolean,
    val user: String?,
    val notifications: Boolean,
    val downloadsWifiOnly: Boolean,
    val weeklyRecap: Boolean,
    val streakReminder: Boolean,
    val updateNotice: Boolean,
    val updateAvailable: String?,
    val discord: Boolean,
    val discordAppId: String?,
    val mobileQuality: Int,
    val downloadQuality: Int,
)

class Settings private constructor(context: Context, private val local: Boolean) {
    constructor(context: Context) : this(context, SoundscapeApp.isPlaybackProcess(context.applicationContext))

    private val app = context.applicationContext
    private val stored: SharedPreferences by lazy { app.getSharedPreferences("soundscape", Context.MODE_PRIVATE) }

    var server: String?
        get() = getString(SERVER)
        set(value) = putString(SERVER, value)

    var token: String?
        get() = getString(TOKEN)
        set(value) = putString(TOKEN, value)

    var user: String?
        get() = getString(USER)
        set(value) = putString(USER, value)

    var autoplay: Boolean
        get() = getBoolean(AUTOPLAY, false)
        set(value) = putBoolean(AUTOPLAY, value)

    var levelling: Boolean
        get() = getBoolean(LEVELLING, true)
        set(value) = putBoolean(LEVELLING, value)

    var shuffle: Boolean
        get() = getBoolean(SHUFFLE, false)
        set(value) = putBoolean(SHUFFLE, value)

    var volume: Double?
        get() = getNullableLong(VOLUME)?.let { it.coerceIn(0L, 100L) / 100.0 }
        set(value) = putNullableLong(
            VOLUME,
            value?.takeIf { it.isFinite() }?.let { (it.coerceIn(0.0, 1.0) * 100.0).roundToLong() },
        )

    var equalizer: EqualizerState
        get() = Equalizer.decode(getString(EQUALIZER)) ?: Equalizer.DEFAULT
        set(value) = putString(EQUALIZER, Equalizer.encode(value))

    val hasEqualizer: Boolean
        get() = getString(EQUALIZER) != null

    var autoSwitchEqByOutput: Boolean
        get() = getBoolean(AUTO_SWITCH_EQ_BY_OUTPUT, true)
        set(value) = putBoolean(AUTO_SWITCH_EQ_BY_OUTPUT, value)

    fun equalizerForOutput(outputKey: String): EqualizerState? {
        val key = outputKey.trim()
        if (key.isEmpty()) return null
        return Equalizer.decode(getString(EQUALIZER_OUTPUT + key))
    }

    fun setEqualizerForOutput(outputKey: String, state: EqualizerState) {
        val key = outputKey.trim()
        if (key.isEmpty()) return
        putString(EQUALIZER_OUTPUT + key, Equalizer.encode(state))
    }

    val deviceId: String
        get() {
            if (!local) {
                AppBridgeProvider.call(app, AppBridgeProvider.METHOD_PREF_DEVICE_ID)
                    ?.getString(AppBridgeProvider.KEY_VALUE)
                    ?.takeIf { Remote.isDeviceId(it) }
                    ?.let { return it }
            }
            return stored.getString(DEVICE_ID, null)?.takeIf { Remote.isDeviceId(it) }
                ?: Remote.newDeviceId().also { made -> stored.edit { putString(DEVICE_ID, made) } }
        }

    var weeklyRecap: Boolean
        get() = getBoolean(WEEKLY_RECAP, true)
        set(value) = putBoolean(WEEKLY_RECAP, value)

    var streakReminder: Boolean
        get() = getBoolean(STREAK_REMINDER, false)
        set(value) = putBoolean(STREAK_REMINDER, value)

    var updateNotice: Boolean
        get() = getBoolean(UPDATE_NOTICE, true)
        set(value) = putBoolean(UPDATE_NOTICE, value)

    var discord: Boolean
        get() = getBoolean(DISCORD, false)
        set(value) = putBoolean(DISCORD, value)

    var discordAppId: String?
        get() = getString(DISCORD_APP_ID)
        set(value) = putString(DISCORD_APP_ID, value)

    var lastRecap: String?
        get() = getString(LAST_RECAP)
        set(value) = putString(LAST_RECAP, value)

    var lastReminder: String?
        get() = getString(LAST_REMINDER)
        set(value) = putString(LAST_REMINDER, value)

    var toldUpdate: String?
        get() = getString(TOLD_UPDATE)
        set(value) = putString(TOLD_UPDATE, value)

    var updateAvailable: String?
        get() = getString(UPDATE_AVAILABLE)
        set(value) = putString(UPDATE_AVAILABLE, value)

    var updateCheckedAt: Long
        get() = getLong(UPDATE_CHECKED_AT, 0L)
        set(value) = putLong(UPDATE_CHECKED_AT, value)

    var downloadsWifiOnly: Boolean
        get() = getBoolean(WIFI_ONLY, false)
        set(value) = putBoolean(WIFI_ONLY, value)

    var mobileQuality: Int
        get() = getLong(MOBILE_QUALITY, 0L).toInt().takeIf { it in QUALITIES } ?: 0
        set(value) = putLong(MOBILE_QUALITY, value.toLong())

    var downloadQuality: Int
        get() = getLong(DOWNLOAD_QUALITY, 0L).toInt().takeIf { it in QUALITIES } ?: 0
        set(value) = putLong(DOWNLOAD_QUALITY, value.toLong())

    var autoSyncLoved: Boolean
        get() = getBoolean(AUTO_SYNC_LOVED, false)
        set(value) = putBoolean(AUTO_SYNC_LOVED, value)

    var pinnedDownloads: List<PinnedTarget>
        get() = PinnedSync.decode(getString(PINNED_DOWNLOADS))
        set(value) = putString(PINNED_DOWNLOADS, PinnedSync.encode(value))

    var localFolders: String?
        get() = getString(LOCAL_FOLDERS)
        set(value) = putString(LOCAL_FOLDERS, value)

    var notifications: Boolean
        get() = getBoolean(NOTIFICATIONS, true)
        set(value) = putBoolean(NOTIFICATIONS, value)

    var lastNotification: Long?
        get() = getNullableLong(LAST_NOTIFICATION)
        set(value) = putNullableLong(LAST_NOTIFICATION, value)

    var askedForNotifications: Boolean
        get() = getBoolean(ASKED_NOTIFICATIONS, false)
        set(value) = putBoolean(ASKED_NOTIFICATIONS, value)

    var askedToConnect: Boolean
        get() = getBoolean(ASKED, false)
        set(value) = putBoolean(ASKED, value)

    fun connectAs(newToken: String, newUser: String) {
        val before = user?.let { "$it@$server" } ?: getString(DOWNLOADS_OWNER)
        if (before != null && before != "$newUser@$server") {
            pinnedDownloads = emptyList()
            autoSyncLoved = false
            AppBridgeProvider.stopNative(app, saveQueue = false)
            AppBridgeProvider.clearSavedQueue(app)
            AppBridgeProvider.call(app, AppBridgeProvider.METHOD_OFFLINE_PLAYS_CLEAR)
        }
        token = newToken
        user = newUser
        lastNotification = null
        AppBridgeProvider.call(app, AppBridgeProvider.METHOD_PLAYBACK_RENEW_NATIVE)
    }

    fun forgetConnection() {
        if (!local && AppBridgeProvider.call(app, AppBridgeProvider.METHOD_PREF_FORGET_CONNECTION) != null) return
        val owner = user?.let { "$it@$server" }
        stored.edit {
            owner?.let { putString(DOWNLOADS_OWNER, it) }
            remove(TOKEN)
            remove(USER)
            remove(ASKED)
            remove(LAST_NOTIFICATION)
        }
    }

    internal fun getRawString(key: String): String? = stored.getString(key, null)

    internal fun putRawString(key: String, value: String?) {
        stored.edit { if (value == null) remove(key) else putString(key, value) }
    }

    internal fun getRawBoolean(key: String, default: Boolean): Boolean = stored.getBoolean(key, default)

    internal fun putRawBoolean(key: String, value: Boolean) {
        stored.edit { putBoolean(key, value) }
    }

    internal fun hasRawKey(key: String): Boolean = stored.contains(key)

    internal fun getRawLong(key: String, default: Long): Long = stored.getLong(key, default)

    internal fun putRawLong(key: String, value: Long?) {
        stored.edit { if (value == null) remove(key) else putLong(key, value) }
    }

    private fun getString(key: String): String? {
        if (!local) {
            AppBridgeProvider.call(app, AppBridgeProvider.METHOD_PREF_GET_STRING, key)?.let { bundle ->
                return bundle.getString(AppBridgeProvider.KEY_VALUE)
            }
        }
        return stored.getString(key, null)
    }

    private fun putString(key: String, value: String?) {
        if (!local) {
            val args = Bundle().apply {
                if (value == null) {
                    putBoolean(AppBridgeProvider.KEY_REMOVE, true)
                } else {
                    putBoolean(AppBridgeProvider.KEY_REMOVE, false)
                    putString(AppBridgeProvider.KEY_VALUE, value)
                }
            }
            if (AppBridgeProvider.call(app, AppBridgeProvider.METHOD_PREF_PUT_STRING, key, args) != null) return
        }
        stored.edit { if (value == null) remove(key) else putString(key, value) }
    }

    private fun getBoolean(key: String, default: Boolean): Boolean {
        if (!local) {
            val args = Bundle().apply { putBoolean(AppBridgeProvider.KEY_DEFAULT, default) }
            AppBridgeProvider.call(app, AppBridgeProvider.METHOD_PREF_GET_BOOLEAN, key, args)?.let { bundle ->
                return bundle.getBoolean(AppBridgeProvider.KEY_VALUE, default)
            }
        }
        return stored.getBoolean(key, default)
    }

    private fun putBoolean(key: String, value: Boolean) {
        if (!local) {
            val args = Bundle().apply { putBoolean(AppBridgeProvider.KEY_VALUE, value) }
            if (AppBridgeProvider.call(app, AppBridgeProvider.METHOD_PREF_PUT_BOOLEAN, key, args) != null) return
        }
        stored.edit { putBoolean(key, value) }
    }

    private fun getLong(key: String, default: Long): Long {
        if (!local) {
            val args = Bundle().apply { putLong(AppBridgeProvider.KEY_DEFAULT, default) }
            AppBridgeProvider.call(app, AppBridgeProvider.METHOD_PREF_GET_LONG, key, args)?.let { bundle ->
                return bundle.getLong(AppBridgeProvider.KEY_VALUE, default)
            }
        }
        return stored.getLong(key, default)
    }

    private fun putLong(key: String, value: Long) {
        if (!local) {
            val args = Bundle().apply {
                putBoolean(AppBridgeProvider.KEY_REMOVE, false)
                putLong(AppBridgeProvider.KEY_VALUE, value)
            }
            if (AppBridgeProvider.call(app, AppBridgeProvider.METHOD_PREF_PUT_LONG, key, args) != null) return
        }
        stored.edit { putLong(key, value) }
    }

    private fun getNullableLong(key: String): Long? {
        if (!local) {
            val args = Bundle().apply { putLong(AppBridgeProvider.KEY_DEFAULT, 0L) }
            AppBridgeProvider.call(app, AppBridgeProvider.METHOD_PREF_GET_LONG, key, args)?.let { bundle ->
                return if (bundle.getBoolean(AppBridgeProvider.KEY_PRESENT, false)) {
                    bundle.getLong(AppBridgeProvider.KEY_VALUE, 0L)
                } else {
                    null
                }
            }
        }
        return if (stored.contains(key)) stored.getLong(key, 0L) else null
    }

    private fun putNullableLong(key: String, value: Long?) {
        if (!local) {
            val args = Bundle().apply {
                if (value == null) {
                    putBoolean(AppBridgeProvider.KEY_REMOVE, true)
                } else {
                    putBoolean(AppBridgeProvider.KEY_REMOVE, false)
                    putLong(AppBridgeProvider.KEY_VALUE, value)
                }
            }
            if (AppBridgeProvider.call(app, AppBridgeProvider.METHOD_PREF_PUT_LONG, key, args) != null) return
        }
        stored.edit { if (value == null) remove(key) else putLong(key, value) }
    }

    fun settingsSnapshot(): SettingsSnapshot {
        if (!local) {
            AppBridgeProvider.call(app, AppBridgeProvider.METHOD_PREF_SETTINGS_SNAPSHOT)?.let { bundle ->
                return SettingsSnapshot(
                    connected = bundle.getBoolean(TOKEN, false),
                    user = bundle.getString(USER),
                    notifications = bundle.getBoolean(NOTIFICATIONS, true),
                    downloadsWifiOnly = bundle.getBoolean(WIFI_ONLY, false),
                    weeklyRecap = bundle.getBoolean(WEEKLY_RECAP, true),
                    streakReminder = bundle.getBoolean(STREAK_REMINDER, false),
                    updateNotice = bundle.getBoolean(UPDATE_NOTICE, true),
                    updateAvailable = bundle.getString(UPDATE_AVAILABLE),
                    discord = bundle.getBoolean(DISCORD, false),
                    discordAppId = bundle.getString(DISCORD_APP_ID),
                    mobileQuality = bundle.getInt(MOBILE_QUALITY, 0),
                    downloadQuality = bundle.getInt(DOWNLOAD_QUALITY, 0),
                )
            }
        }
        return SettingsSnapshot(
            connected = token != null,
            user = user,
            notifications = notifications,
            downloadsWifiOnly = downloadsWifiOnly,
            weeklyRecap = weeklyRecap,
            streakReminder = streakReminder,
            updateNotice = updateNotice,
            updateAvailable = updateAvailable,
            discord = discord,
            discordAppId = discordAppId,
            mobileQuality = mobileQuality,
            downloadQuality = downloadQuality,
        )
    }

    companion object {
        internal fun local(context: Context): Settings = Settings(context, local = true)

        internal const val SERVER = "server"
        internal const val TOKEN = "token"
        internal const val USER = "user"
        private const val ASKED = "asked_to_connect"
        internal const val NOTIFICATIONS = "notifications"
        private const val AUTOPLAY = "autoplay"
        private const val LEVELLING = "levelling"
        private const val SHUFFLE = "shuffle"
        private const val VOLUME = "volume"
        private const val EQUALIZER = "equalizer"
        private const val EQUALIZER_OUTPUT = "eq_output_"
        private const val AUTO_SWITCH_EQ_BY_OUTPUT = "auto_switch_eq_by_output"
        internal const val WIFI_ONLY = "downloads_wifi_only"
        internal const val MOBILE_QUALITY = "mobile_quality"
        internal const val DOWNLOAD_QUALITY = "download_quality"
        internal val QUALITIES = setOf(0, 160, 128)
        private const val AUTO_SYNC_LOVED = "auto_sync_loved"
        private const val PINNED_DOWNLOADS = "pinned_downloads"
        private const val DOWNLOADS_OWNER = "downloads_owner"
        private const val LOCAL_FOLDERS = "local_folders"
        private const val DEVICE_ID = "device_id"
        internal const val WEEKLY_RECAP = "weekly_recap"
        internal const val STREAK_REMINDER = "streak_reminder"
        internal const val UPDATE_NOTICE = "update_notice"
        internal const val DISCORD = "discord"
        internal const val DISCORD_APP_ID = "discord_app_id"
        private const val LAST_RECAP = "last_recap"
        private const val LAST_REMINDER = "last_reminder"
        private const val TOLD_UPDATE = "told_update"
        internal const val UPDATE_AVAILABLE = "update_available"
        private const val UPDATE_CHECKED_AT = "update_checked_at"
        private const val LAST_NOTIFICATION = "last_notification"
        private const val ASKED_NOTIFICATIONS = "asked_for_notifications"
    }
}
