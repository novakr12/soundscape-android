package io.github.novakr12.soundscape

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

class NoticeWorker(context: Context, parameters: WorkerParameters) : Worker(context, parameters) {
    override fun doWork(): Result = runCheck(applicationContext)

    companion object {
        private const val CHANNEL = "notifications"
        internal const val EVERY = "notifications"
        internal const val NOW = "notifications-now"
        internal const val INTERVAL_MINUTES = 15L
        private val workLock = Any()
        private val updateLock = Any()

        internal fun runCheck(context: Context): Result = synchronized(workLock) {
            val app = context.applicationContext
            val settings = Settings(app)
            checkForUpdate(app, settings)
            val server = settings.server ?: return Result.success()
            val token = settings.token ?: return Result.success()
            OfflinePlays.send(app)
            if (!settings.notifications) return Result.success()
            val (status, body) = fetch(Notices.address(server, settings.lastNotification), token) ?: return Result.success()
            if (status == 401) {
                settings.forgetConnection()
                stop(app)
                return Result.success()
            }
            if (status == 200 && body != null) {
                Notices.parse(body)?.let { items ->
                    val (show, last) = Notices.fresh(items, settings.lastNotification)
                    settings.lastNotification = last
                    Notices.summary(show).forEach { post(app, it) }
                }
            }
            if (settings.weeklyRecap) checkRecap(app, settings, server, token)
            if (settings.streakReminder) checkStreak(app, settings, server, token)
            Result.success()
        }

        private fun checkRecap(context: Context, settings: Settings, server: String, token: String) {
            if (!Extras.shouldCheckRecap(java.time.LocalDate.now(), settings.lastRecap)) return
            val (status, body) = fetch("$server/api/recap/week", token) ?: return
            if (status != 200 || body == null) return
            val (show, recap) = Extras.recap(body) ?: return
            if (!Extras.recapDue(show, recap, settings.lastRecap) || recap == null) return
            settings.lastRecap = recap.from
            post(
                context,
                Shown(context.getString(R.string.recap_title), Extras.recapBody(recap), "/", key = "recap:${recap.from}"),
            )
        }

        private fun checkStreak(context: Context, settings: Settings, server: String, token: String) {
            val now = java.util.Calendar.getInstance()
            val date = String.format(
                java.util.Locale.US,
                "%04d-%02d-%02d",
                now.get(java.util.Calendar.YEAR),
                now.get(java.util.Calendar.MONTH) + 1,
                now.get(java.util.Calendar.DAY_OF_MONTH),
            )
            val hour = now.get(java.util.Calendar.HOUR_OF_DAY)
            if (!Extras.shouldCheckStreak(hour, date, settings.lastReminder)) return
            val (status, body) = fetch("$server/api/today", token) ?: return
            if (status != 200 || body == null) return
            val today = Extras.today(body) ?: return
            if (!Extras.remind(today, hour, date, true, settings.lastReminder)) return
            settings.lastReminder = date
            post(context, Shown(Extras.reminderTitle(today), Extras.REMINDER_BODY, "/", key = "streak:$date"))
        }

        fun checkForUpdate(context: Context, settings: Settings) = synchronized(updateLock) {
            if (!settings.updateNotice) return
            val now = System.currentTimeMillis()
            if (now - settings.updateCheckedAt < Extras.UPDATE_EVERY_MS) return
            val (status, body) = fetch(Extras.LATEST, null) ?: return
            settings.updateCheckedAt = now
            if (status != 200 || body == null) return
            val latest = Extras.releaseVersion(body) ?: return
            if (!Extras.newer(BuildConfig.VERSION_NAME, latest)) {
                settings.updateAvailable = null
                return
            }
            settings.updateAvailable = latest
            if (!Extras.shouldTell(latest, settings.updateNotice, settings.toldUpdate)) return
            settings.toldUpdate = latest
            post(
                context,
                Shown(
                    context.getString(R.string.update_title, latest),
                    context.getString(R.string.update_body, BuildConfig.VERSION_NAME),
                    Extras.RELEASES,
                    outside = true,
                    key = "update:$latest",
                ),
            )
        }

        fun checkForUpdateNow(context: Context, settings: Settings): String {
            val (status, body) = fetch(Extras.LATEST, null) ?: return "error"
            if (status != 200 || body == null) return "error"
            val latest = Extras.releaseVersion(body) ?: return "error"
            settings.updateCheckedAt = System.currentTimeMillis()
            return if (Extras.newer(BuildConfig.VERSION_NAME, latest)) {
                settings.updateAvailable = latest
                "available"
            } else {
                settings.updateAvailable = null
                "up-to-date"
            }
        }

        fun fetch(
            address: String,
            token: String?,
            maxBytes: Int = Net.DEFAULT_MAX_BYTES,
        ): Pair<Int, String?>? = runCatching {
            val answer = Net.get(
                address = address,
                token = token,
                connectTimeoutMs = 15_000,
                readTimeoutMs = 15_000,
                accept = "application/json",
                maxBytes = maxBytes,
            )
            answer.status to answer.body
        }.getOrNull()

        private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        fun start(context: Context, initialDelayMinutes: Long = 0L) {
            val request = PeriodicWorkRequestBuilder<NoticeWorker>(INTERVAL_MINUTES, TimeUnit.MINUTES)
                .setConstraints(online)
                .apply {
                    if (initialDelayMinutes > 0L) setInitialDelay(initialDelayMinutes, TimeUnit.MINUTES)
                }
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                EVERY,
                ExistingPeriodicWorkPolicy.KEEP,
                request,
            )
        }

        fun checkNow(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                NOW,
                ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<NoticeWorker>().setConstraints(online).build(),
            )
        }

        fun stop(context: Context) {
            val manager = WorkManager.getInstance(context)
            manager.cancelUniqueWork(EVERY)
            manager.cancelUniqueWork(NOW)
        }

        internal fun notificationId(shown: Shown): Int =
            (shown.key ?: "${shown.title}\u0000${shown.body}\u0000${shown.url.orEmpty()}").hashCode()

        fun allowed(context: Context) = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

        private fun post(context: Context, shown: Shown) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL,
                    context.getString(R.string.notifications_channel),
                    NotificationManager.IMPORTANCE_DEFAULT,
                ),
            )
            val id = notificationId(shown)
            val open = if (shown.outside && shown.url != null) {
                Intent(Intent.ACTION_VIEW, shown.url.toUri())
            } else {
                Intent(context, PlayerActivity::class.java)
                    .setAction(PlayerActivity.ACTION_OPEN)
                    .putExtra(PlayerActivity.EXTRA_PAGE, shown.url ?: "/notifications")
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            val tap = PendingIntent.getActivity(
                context,
                id,
                open,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val notification = NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(shown.title)
                .setContentText(shown.body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(shown.body))
                .setContentIntent(tap)
                .setAutoCancel(true)
                .build()
            runCatching { NotificationManagerCompat.from(context).notify(id, notification) }
        }
    }
}
