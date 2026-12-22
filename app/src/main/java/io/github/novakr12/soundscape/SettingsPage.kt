package io.github.novakr12.soundscape

import org.json.JSONObject

sealed class SettingsCommand {
    data class Option(val name: String, val value: Boolean) : SettingsCommand()
    data class Quality(val name: String, val value: Int) : SettingsCommand()
    data class DiscordApp(val id: String) : SettingsCommand()
    data object Connect : SettingsCommand()
    data object Disconnect : SettingsCommand()
    data object ChangeServer : SettingsCommand()
    data object NotificationSettings : SettingsCommand()
    data object OpenDownloads : SettingsCommand()
    data object CheckUpdate : SettingsCommand()
    data object DownloadUpdate : SettingsCommand()
}

data class SettingsAsk(val page: String, val commands: List<SettingsCommand>)

data class AppSettingsView(
    val version: String,
    val connected: Boolean,
    val user: String?,
    val backgroundPlayback: Boolean,
    val notifications: Boolean,
    val notificationsAllowed: Boolean,
    val downloadsWifiOnly: Boolean = false,
    val downloads: String? = null,
    val weeklyRecap: Boolean = true,
    val streakReminder: Boolean = false,
    val updateNotice: Boolean = true,
    val update: String? = null,
    val updateStatus: String? = null,
    val discord: Boolean = false,
    val discordAppId: String? = null,
    val mobileQuality: Int = 0,
    val downloadQuality: Int = 0,
)

object SettingsPage {
    const val OPTION_BACKGROUND = "background_playback"
    const val OPTION_NOTIFICATIONS = "notifications"
    const val OPTION_WIFI = "downloads_wifi_only"
    const val OPTION_RECAP = "weekly_recap"
    const val OPTION_STREAK = "streak_reminder"
    const val OPTION_UPDATE = "update_notice"
    const val OPTION_DISCORD = "discord"
    const val QUALITY_MOBILE = "mobile_quality"
    const val QUALITY_DOWNLOADS = "download_quality"
    private val OPTIONS = setOf(
        OPTION_BACKGROUND,
        OPTION_NOTIFICATIONS,
        OPTION_WIFI,
        OPTION_RECAP,
        OPTION_STREAK,
        OPTION_UPDATE,
        OPTION_DISCORD,
    )
    private val QUALITY_NAMES = setOf(QUALITY_MOBILE, QUALITY_DOWNLOADS)
    private const val MOST_AT_ONCE = 20

    const val READ = """(() => {
  if (location.pathname !== "/settings") return null;
  window.soundscapeAppPage ??= String(Math.random()).slice(2);
  const queued = Array.isArray(window.soundscapeAppCommands) ? window.soundscapeAppCommands.splice(0, 20) : [];
  return { page: window.soundscapeAppPage, commands: queued };
})()"""

    fun read(server: String): String {
        val expected = "${Server.basePath(server)}/settings"
        return """(() => {
  if (location.pathname !== ${JSONObject.quote(expected)}) return null;
  window.soundscapeAppPage ??= String(Math.random()).slice(2);
  const queued = Array.isArray(window.soundscapeAppCommands) ? window.soundscapeAppCommands.splice(0, $MOST_AT_ONCE) : [];
  return { page: window.soundscapeAppPage, commands: queued };
})()"""
    }

    fun parse(json: String?): SettingsAsk? {
        if (json.isNullOrBlank() || json == "null") return null
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return null
        val page = root.optString("page").takeIf { it.isNotEmpty() } ?: return null
        val list = root.optJSONArray("commands")
        val commands = (0 until minOf(list?.length() ?: 0, MOST_AT_ONCE)).mapNotNull { index ->
            val item = list?.optJSONObject(index) ?: return@mapNotNull null
            when (item.optString("do")) {
                "option" -> {
                    val name = item.optString("name")
                    val value = item.opt("value")
                    if (name in OPTIONS && value is Boolean) {
                        SettingsCommand.Option(name, value)
                    } else {
                        null
                    }
                }
                "quality" -> {
                    val name = item.optString("name")
                    val value = item.opt("value")
                    if (name in QUALITY_NAMES && value is Int && value in Settings.QUALITIES) {
                        SettingsCommand.Quality(name, value)
                    } else {
                        null
                    }
                }
                "discord-app" -> (item.opt("id") as? String)?.let(SettingsCommand::DiscordApp)
                "connect" -> SettingsCommand.Connect
                "disconnect" -> SettingsCommand.Disconnect
                "change-server" -> SettingsCommand.ChangeServer
                "notification-settings" -> SettingsCommand.NotificationSettings
                "open-downloads" -> SettingsCommand.OpenDownloads
                "check-update" -> SettingsCommand.CheckUpdate
                "download-update" -> SettingsCommand.DownloadUpdate
                else -> null
            }
        }
        return SettingsAsk(page, commands)
    }

    fun payload(view: AppSettingsView, error: String?): String = JSONObject()
        .put(
            "settings",
            JSONObject()
                .put("app", "android")
                .put("version", view.version)
                .put("connected", view.connected)
                .put("user", view.user ?: JSONObject.NULL)
                .put(OPTION_BACKGROUND, view.backgroundPlayback)
                .put(OPTION_NOTIFICATIONS, view.notifications)
                .put("notifications_allowed", view.notificationsAllowed)
                .put(OPTION_WIFI, view.downloadsWifiOnly)
                .put("downloads", view.downloads ?: JSONObject.NULL)
                .put(OPTION_RECAP, view.weeklyRecap)
                .put(OPTION_STREAK, view.streakReminder)
                .put(OPTION_UPDATE, view.updateNotice)
                .put("update", view.update ?: JSONObject.NULL)
                .put("update_status", view.updateStatus ?: JSONObject.NULL)
                .put(OPTION_DISCORD, view.discord)
                .put("discord_app_id", view.discordAppId ?: JSONObject.NULL)
                .put(QUALITY_MOBILE, view.mobileQuality)
                .put(QUALITY_DOWNLOADS, view.downloadQuality),
        )
        .put("error", error ?: JSONObject.NULL)
        .toString()

    fun pushScript(payload: String) =
        "(() => { const detail = JSON.parse(${JSONObject.quote(payload)}); window.soundscapeAppSettings = detail; window.dispatchEvent(new CustomEvent(\"soundscape-app-settings\", { detail })); })()"
}
