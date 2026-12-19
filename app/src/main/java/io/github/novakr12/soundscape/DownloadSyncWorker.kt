package io.github.novakr12.soundscape

import android.content.Context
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

class DownloadSyncWorker(context: Context, parameters: WorkerParameters) : Worker(context, parameters) {
    override fun doWork(): Result {
        sync(applicationContext, background = true, isStoppedCheck = { isStopped })
        return Result.success()
    }

    companion object {
        private const val PERIODIC_WORK = "download-sync"
        private const val IMMEDIATE_WORK = "download-sync-now"
        private const val SYNC_HOURS = 6L
        private const val MAX_WAIT_MS = 5 * 60 * 1000L
        private const val POLL_INTERVAL_MS = 2_000L

        data class SyncOutcome(
            val queued: Int,
            val fetchedTargets: Int,
            val unauthorized: Boolean = false,
            val unreachable: Boolean = false,
        )

        fun constraints(wifiOnly: Boolean): Constraints =
            Constraints.Builder()
                .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                .build()

        fun refreshSchedule(context: Context) {
            val app = context.applicationContext
            val settings = Settings(app)
            if (settings.token != null && PinnedSync.hasWork(settings.pinnedDownloads, settings.autoSyncLoved)) {
                WorkManager.getInstance(app).enqueueUniquePeriodicWork(
                    PERIODIC_WORK,
                    ExistingPeriodicWorkPolicy.UPDATE,
                    PeriodicWorkRequestBuilder<DownloadSyncWorker>(SYNC_HOURS, TimeUnit.HOURS)
                        .setConstraints(constraints(settings.downloadsWifiOnly))
                        .build(),
                )
            } else {
                stop(app)
            }
        }

        fun syncNow(context: Context) {
            val app = context.applicationContext
            val settings = Settings(app)
            if (settings.token == null || !PinnedSync.hasWork(settings.pinnedDownloads, settings.autoSyncLoved)) {
                return
            }
            WorkManager.getInstance(app).enqueueUniqueWork(
                IMMEDIATE_WORK,
                ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<DownloadSyncWorker>()
                    .setConstraints(constraints(settings.downloadsWifiOnly))
                    .build(),
            )
        }

        fun stop(context: Context) {
            val wm = WorkManager.getInstance(context.applicationContext)
            wm.cancelUniqueWork(PERIODIC_WORK)
            wm.cancelUniqueWork(IMMEDIATE_WORK)
        }

        fun sync(
            context: Context,
            background: Boolean,
            isStoppedCheck: () -> Boolean = { false },
        ): SyncOutcome {
            val app = context.applicationContext
            val settings = Settings(app)
            val server = settings.server ?: return SyncOutcome(0, 0)
            val token = settings.token ?: return SyncOutcome(0, 0)
            val nodes = PinnedSync.targetNodes(settings.pinnedDownloads, settings.autoSyncLoved)
            if (nodes.isEmpty()) return SyncOutcome(0, 0)

            val collected = ArrayList<BridgeTrack>()
            var fetchedTargets = 0
            var anyUnreachable = false
            for (node in nodes) {
                if (isStoppedCheck()) break
                val answer = NoticeWorker.fetch(Car.address(server, node), token)
                if (answer == null) {
                    anyUnreachable = true
                    continue
                }
                val (status, body) = answer
                if (status == 401) {
                    settings.forgetConnection()
                    stop(app)
                    return SyncOutcome(0, fetchedTargets, unauthorized = true)
                }
                if (status == 200 && body != null) {
                    val page = Car.page(body)
                    if (page != null && page.connected) {
                        fetchedTargets++
                        collected.addAll(page.songs)
                    }
                }
            }

            if (isStoppedCheck()) {
                return SyncOutcome(0, fetchedTargets, unreachable = anyUnreachable && fetchedTargets == 0)
            }

            val missing = PinnedSync.missingTracks(collected, Downloads.states(app))
            if (missing.isNotEmpty()) {
                Downloads.add(app, server, missing, background = background)
                if (background) {
                    val missingIds = missing.mapTo(HashSet()) { it.trackId }
                    val deadline = System.currentTimeMillis() + MAX_WAIT_MS
                    while (!isStoppedCheck() && System.currentTimeMillis() < deadline) {
                        try {
                            Thread.sleep(POLL_INTERVAL_MS)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            break
                        }
                        val states = Downloads.states(app)
                        if (missingIds.none { states[it] == "waiting" }) break
                    }
                }
            }

            settings.lastDownloadSync = System.currentTimeMillis()
            return SyncOutcome(
                queued = missing.size,
                fetchedTargets = fetchedTargets,
                unreachable = anyUnreachable && fetchedTargets == 0,
            )
        }
    }
}
