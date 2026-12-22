package io.github.novakr12.soundscape

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.core.net.toUri

internal class AppSettingsActions(
    private val activity: Activity,
    private val connect: () -> Unit,
    private val disconnect: () -> Unit,
    private val startNotifications: () -> Unit,
    private val onWorker: (() -> Unit) -> Unit,
) {
    @Volatile
    private var updateStatus: String? = null

    fun view(): AppSettingsView {
        val snap = Settings(activity).settingsSnapshot()
        return AppSettingsView(
            version = BuildConfig.VERSION_NAME,
            connected = snap.connected,
            user = snap.user,
            backgroundPlayback = snap.backgroundPlayback,
            notifications = snap.notifications,
            notificationsAllowed = NoticeWorker.allowed(activity),
            downloadsWifiOnly = snap.downloadsWifiOnly,
            downloads = Downloads.summary(activity),
            weeklyRecap = snap.weeklyRecap,
            streakReminder = snap.streakReminder,
            updateNotice = snap.updateNotice,
            update = snap.updateAvailable?.takeIf { Extras.newer(BuildConfig.VERSION_NAME, it) },
            updateStatus = updateStatus,
            discord = snap.discord,
            discordAppId = snap.discordAppId,
            mobileQuality = snap.mobileQuality,
            downloadQuality = snap.downloadQuality,
        )
    }

    fun obey(command: SettingsCommand): String? {
        val settings = Settings(activity)
        when (command) {
            is SettingsCommand.Option -> when (command.name) {
                SettingsPage.OPTION_BACKGROUND -> settings.backgroundPlayback = command.value
                SettingsPage.OPTION_WIFI -> Downloads.setWifiOnly(activity, command.value)
                SettingsPage.OPTION_RECAP -> settings.weeklyRecap = command.value
                SettingsPage.OPTION_STREAK -> settings.streakReminder = command.value
                SettingsPage.OPTION_UPDATE -> {
                    settings.updateNotice = command.value
                    if (command.value) {
                        settings.updateCheckedAt = 0
                        val app = activity.applicationContext
                        onWorker { NoticeWorker.checkForUpdate(app, Settings(app)) }
                    }
                }
                SettingsPage.OPTION_DISCORD -> {
                    settings.discord = command.value
                    AppBridgeProvider.refreshDiscord(activity)
                }
                SettingsPage.OPTION_NOTIFICATIONS -> {
                    settings.notifications = command.value
                    if (!command.value) {
                        NoticeWorker.stop(activity)
                    } else if (settings.token != null) {
                        settings.askedForNotifications = false
                        startNotifications()
                    }
                }
            }
            is SettingsCommand.Quality -> when (command.name) {
                SettingsPage.QUALITY_MOBILE -> settings.mobileQuality = command.value
                SettingsPage.QUALITY_DOWNLOADS -> settings.downloadQuality = command.value
            }
            is SettingsCommand.DiscordApp -> {
                val id = command.id.trim()
                if (id.isNotEmpty() && !Discord.validAppId(id)) {
                    return activity.getString(R.string.discord_bad_app_id)
                }
                settings.discordAppId = id.ifEmpty { null }
                AppBridgeProvider.refreshDiscord(activity)
            }
            SettingsCommand.Connect -> connect()
            SettingsCommand.Disconnect -> disconnect()
            SettingsCommand.ChangeServer -> activity.startActivity(Intent(activity, SetupActivity::class.java))
            SettingsCommand.OpenDownloads -> activity.startActivity(Intent(activity, DownloadsActivity::class.java))
            SettingsCommand.CheckUpdate -> {
                if (updateStatus == "checking") return null
                updateStatus = "checking"
                val app = activity.applicationContext
                onWorker { updateStatus = NoticeWorker.checkForUpdateNow(app, Settings(app)) }
            }
            SettingsCommand.DownloadUpdate -> try {
                activity.startActivity(Intent(Intent.ACTION_VIEW, Extras.RELEASES.toUri()))
            } catch (_: ActivityNotFoundException) {
                return activity.getString(R.string.no_browser)
            }
            SettingsCommand.NotificationSettings -> {
                val open = Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, activity.packageName)
                try {
                    activity.startActivity(open)
                } catch (_: ActivityNotFoundException) {
                    return activity.getString(R.string.no_notification_settings)
                }
            }
        }
        return null
    }
}
