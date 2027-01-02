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
        internal const val MOST_SONGS = 20_000
        private const val MOST_BYTES = 16 * 1024 * 1024

        data class SyncOutcome(
            val queued: Int,
            val fetchedTargets: Int,
            val unauthorized: Boolean = false,
            val unreachable: Boolean = false,
            val unchecked: Int = 0,
            val gone: Int = 0,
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
            val failed = ArrayList<String>()
            for (node in nodes) {
                if (isStoppedCheck()) break
                val answer = NoticeWorker.fetch(Car.address(server, node), token, MOST_BYTES)
                if (answer == null) {
                    anyUnreachable = true
                    failed.add(node)
                    continue
                }
                val (status, body) = answer
                if (status == 401) {
                    settings.forgetConnection()
                    stop(app)
                    return SyncOutcome(0, fetchedTargets, unauthorized = true)
                }
                val page = if (status == 200) Car.page(body, MOST_SONGS) else null
                if (page != null && page.connected) {
                    fetchedTargets++
                    collected.addAll(page.songs)
                } else {
                    failed.add(node)
                }
            }

            if (isStoppedCheck()) {
                return SyncOutcome(0, fetchedTargets, unreachable = anyUnreachable && fetchedTargets == 0)
            }

            val unchecked = PinnedSync.unchecked(
                failed,
                if (!anyUnreachable && failed.any(PinnedSync::isPlaylistNode)) playlistNodes(server, token) else null,
            )
            Downloads.resume(app, background)
            val states = Downloads.states(app)
            val missing = PinnedSync.missingTracks(collected, states)
            if (missing.isNotEmpty()) Downloads.add(app, server, missing, background = background)
            if (background && (missing.isNotEmpty() || "waiting" in states.values)) {
                val deadline = System.currentTimeMillis() + MAX_WAIT_MS
                while (!isStoppedCheck() && System.currentTimeMillis() < deadline) {
                    try {
                        Thread.sleep(POLL_INTERVAL_MS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                    if ("waiting" !in Downloads.states(app).values) break
                }
            }

            return SyncOutcome(
                queued = missing.size,
                fetchedTargets = fetchedTargets,
                unreachable = anyUnreachable && fetchedTargets == 0,
                unchecked = unchecked.size,
                gone = failed.size - unchecked.size,
            )
        }

        private fun playlistNodes(server: String, token: String): Set<String>? {
            val (status, body) = NoticeWorker.fetch(Car.address(server, "playlists"), token) ?: return null
            val page = if (status == 200) Car.page(body, MOST_SONGS) else null
            if (page == null || !page.connected) return null
            return page.items.mapNotNullTo(HashSet()) { (it as? CarEntry.Folder)?.node }
        }
    }
}
