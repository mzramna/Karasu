package eu.kanade.tachiyomi.data.sync

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import co.touchlab.kermit.Logger
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.ui.main.MainActivity
import eu.kanade.tachiyomi.util.system.notificationBuilder
import eu.kanade.tachiyomi.util.system.notificationManager
import eu.kanade.tachiyomi.util.system.workManager
import java.util.concurrent.TimeUnit
import karasu.domain.sync.RemovalConfirmation
import karasu.domain.sync.SyncServer
import karasu.domain.sync.SyncServerKind
import karasu.domain.sync.SyncServerSettings
import karasu.domain.sync.SyncServers
import karasu.domain.sync.interactor.SyncLibrary
import karasu.i18n.MR
import karasu.util.lang.getString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * Syncs the library with one server (Yatagarasu or Suwayomi, [KEY_SERVER]): periodically, on demand, and on the
 * events that make the server's copy stale (app start, closing the reader). The same job, the same triggers and the
 * same rules for both servers; only the [SyncServer] differs.
 *
 * A failed run is retried with backoff rather than reported. The usual reason is that the phone is away from both
 * addresses, which the user cannot fix and the next run recovers from by itself — the sync is a reconcile, so
 * nothing is lost by running late.
 */
class ServerSyncJob(context: Context, workerParams: WorkerParameters) :
    CoroutineWorker(context, workerParams) {

    override suspend fun doWork(): Result {
        val kind = inputData.getString(KEY_SERVER)?.let { name -> SyncServerKind.entries.find { it.name == name } }
            ?: return Result.failure()
        val server = Injekt.get<SyncServers>()[kind]
        val settings = server.settings
        if (!settings.isUsable()) return Result.success()
        val state = settings.state

        return try {
            // Two runs against the same server at once would both import the same new works.
            val result = runLock.withLock {
                val confirmation = RemovalConfirmation(state)
                // Removals are done only when the user approved them (or has turned the question off).
                val summary = Injekt.get<SyncLibrary>().await(server, confirmation.approvedForNextRun())
                confirmation.recordRun(summary.heldRemovals)
                if (confirmation.needsAnswer()) notifyRemovalsWaiting(summary.heldRemovals.size)
                summary
            }
            Logger.i { "${kind.displayName} library synced: $result" }
            record(settings, describe(result))
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e(e) { "${kind.displayName} library sync failed" }
            record(settings, applicationContext.getString(MR.strings.koreader_sync_failed_summary, e.message ?: e::class.simpleName.orEmpty()))
            Result.retry()
        }
    }

    /** The sync does not stop on a question nobody can answer in the background: it leaves the removals and says so. */
    private fun notifyRemovalsWaiting(count: Int) {
        val open = PendingIntent.getActivity(
            applicationContext,
            0,
            Intent(applicationContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = applicationContext.notificationBuilder(Notifications.CHANNEL_COMMON) {
            setSmallIcon(android.R.drawable.stat_notify_sync)
            setContentTitle(applicationContext.getString(MR.strings.suwayomi_removals_notification_title))
            setContentText(applicationContext.getString(MR.strings.suwayomi_removals_notification_text, count))
            setContentIntent(open)
            setAutoCancel(true)
        }.build()
        applicationContext.notificationManager.notify(Notifications.ID_SYNC_REMOVALS, notification)
    }

    private fun record(settings: SyncServerSettings, summary: String) {
        settings.state.lastSyncSummary().set(summary)
        settings.state.lastSyncAt().set(System.currentTimeMillis())
    }

    private fun describe(result: SyncLibrary.Summary): String {
        val deltas = buildList {
            if (result.mangaAdded > 0) add(applicationContext.getString(MR.strings.yata_delta_manga_added, result.mangaAdded))
            if (result.mangaRemoved > 0) add(applicationContext.getString(MR.strings.yata_delta_manga_removed, result.mangaRemoved))
            if (result.chaptersUpdated > 0) add(applicationContext.getString(MR.strings.yata_delta_chapters, result.chaptersUpdated))
            if (result.categoryLinksUpdated > 0) add(applicationContext.getString(MR.strings.sync_delta_category_links, result.categoryLinksUpdated))
            if (result.mergedAdded > 0) add(applicationContext.getString(MR.strings.yata_delta_merged, result.mergedAdded))
            if (result.reposAdded > 0) add(applicationContext.getString(MR.strings.yata_delta_repos, result.reposAdded))
            if (result.heldRemovals.isNotEmpty()) {
                add(applicationContext.getString(MR.strings.suwayomi_sync_removals_held, result.heldRemovals.size))
            }
        }
        return if (deltas.isNotEmpty()) {
            deltas.joinToString(", ")
        } else {
            applicationContext.getString(MR.strings.yata_library_up_to_date, result.totalLibraryManga)
        }
    }

    companion object {
        const val KEY_SERVER = "server"

        private val runLock = Mutex()

        private fun tagAuto(kind: SyncServerKind) = "ServerSync:${kind.prefix}"

        private fun tagManual(kind: SyncServerKind) = "${tagAuto(kind)}:manual"

        fun isRunning(context: Context, kind: SyncServerKind): Boolean = context.workManager
            .getWorkInfosByTag(tagManual(kind)).get()
            .any { it.state == WorkInfo.State.RUNNING }

        fun isRunningFlow(context: Context, kind: SyncServerKind): Flow<Boolean> = context.workManager
            .getWorkInfosByTagFlow(tagManual(kind))
            .map { list -> list.any { it.state == WorkInfo.State.RUNNING } }

        /** Registers (or cancels) the periodic run of every server from the current settings. */
        fun setupTasks(context: Context) {
            SyncServerKind.entries.forEach { setupTask(context, it) }
        }

        /** Registers (or cancels) the periodic run of [kind] from the current settings. */
        fun setupTask(context: Context, kind: SyncServerKind, prefInterval: Int? = null) {
            val settings = settings(kind)
            val interval = prefInterval ?: settings.syncInterval().get()
            if (interval <= 0 || !settings.isUsable()) {
                context.workManager.cancelUniqueWork(tagAuto(kind))
                return
            }

            val request = PeriodicWorkRequestBuilder<ServerSyncJob>(interval.toLong(), TimeUnit.HOURS, 10, TimeUnit.MINUTES)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.MINUTES)
                .addTag(tagAuto(kind))
                .setInputData(workDataOf(KEY_SERVER to kind.name))
                .setConstraints(constraints(settings))
                .build()

            context.workManager.enqueueUniquePeriodicWork(tagAuto(kind), ExistingPeriodicWorkPolicy.UPDATE, request)
        }

        /**
         * Sync because something just happened that the servers' copy depends on: the app opened or a chapter was
         * read. Same unique work as the "Sync now" button, so a burst of these is one run per server. Silent for a
         * server that is off or set to Manual — none of these events is a request to be synced. [delaySeconds] gives
         * a write that is still in flight (the reader's last page) time to land before the run reads it.
         */
        fun startIfAutomatic(context: Context, delaySeconds: Long = 0) {
            SyncServerKind.entries
                .filter { settings(it).syncInterval().get() > 0 }
                .forEach { start(context, it, delaySeconds, ExistingWorkPolicy.KEEP) }
        }

        /** "Sync now" for every server in use. */
        fun startNow(context: Context) {
            SyncServerKind.entries.forEach { startNow(context, it) }
        }

        /**
         * Explicit sync asked for by the user: runs now over any network (Wi-Fi or mobile data, the person asked)
         * and replaces a waiting run, but never one that is already running.
         */
        fun startNow(context: Context, kind: SyncServerKind) = start(
            context,
            kind,
            0,
            if (isRunning(context, kind)) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.REPLACE,
            manual = true,
        )

        private fun start(context: Context, kind: SyncServerKind, delaySeconds: Long, policy: ExistingWorkPolicy, manual: Boolean = false) {
            val settings = settings(kind)
            if (!settings.isUsable()) return
            val request = OneTimeWorkRequestBuilder<ServerSyncJob>()
                .addTag(tagManual(kind))
                .setInputData(workDataOf(KEY_SERVER to kind.name))
                .setConstraints(if (manual) Constraints(requiredNetworkType = NetworkType.CONNECTED) else constraints(settings))
                .apply { if (delaySeconds > 0) setInitialDelay(delaySeconds, TimeUnit.SECONDS) }
                .build()
            context.workManager.enqueueUniqueWork(tagManual(kind), policy, request)
        }

        fun anyUsable(): Boolean = Injekt.get<SyncServers>().anyUsable()

        private fun settings(kind: SyncServerKind): SyncServerSettings = Injekt.get<SyncServers>()[kind].settings

        private fun constraints(settings: SyncServerSettings) = Constraints(
            requiredNetworkType = if (settings.onlyOverWifi().get()) NetworkType.UNMETERED else NetworkType.CONNECTED,
        )
    }
}
