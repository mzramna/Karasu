package eu.kanade.tachiyomi.data.koreader

import android.content.Context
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
import co.touchlab.kermit.Logger
import eu.kanade.tachiyomi.util.system.workManager
import java.util.concurrent.TimeUnit
import karasu.data.koreader.KoreaderApi
import karasu.domain.koreader.KoreaderPreferences
import karasu.domain.koreader.interactor.SyncKoreaderShelf
import karasu.i18n.MR
import karasu.util.lang.getString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * Periodic and manual reconcile of the KOReader shelf. The library sync with Yatagarasu is `ServerSyncJob`, the
 * same job as Suwayomi's.
 *
 * Deliberately not a foreground worker. A first sync of many chapters can outlive WorkManager's
 * execution window, but the run is a reconcile — whatever reached the shelf stays there, and the
 * retry uploads only what is still missing — so being stopped costs time, not correctness, and
 * that is cheaper than a permanent notification channel for a background file copy.
 */
class KoreaderSyncJob(context: Context, workerParams: WorkerParameters) :
    CoroutineWorker(context, workerParams) {

    override suspend fun doWork(): Result {
        val preferences = Injekt.get<KoreaderPreferences>()
        if (!isConfigured()) return Result.success()

        return try {
            val res = Injekt.get<SyncKoreaderShelf>().await()
            Logger.i {
                "KOReader shelf synced: ${res.uploaded} uploaded, ${res.removed} removed, " +
                    "${res.markedRead} marked read, ${res.queuedForDownload} queued"
            }
            record(
                preferences,
                if (isShelfIdle(res)) applicationContext.getString(MR.strings.koreader_sync_nothing_to_do) else describeShelfCounts(res),
            )
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e(e) { "KOReader shelf sync failed" }
            record(preferences, describeFailure(e))
            if (runAttemptCount < MAX_RETRY_ATTEMPTS) Result.retry() else Result.failure()
        }
    }

    private fun record(preferences: KoreaderPreferences, summary: String) {
        preferences.lastSyncSummary().set(summary)
        preferences.lastSyncAt().set(System.currentTimeMillis())
    }

    private fun describeFailure(error: Exception?): String = applicationContext.getString(
        MR.strings.koreader_sync_failed_summary,
        error?.message ?: error?.let { it::class.simpleName }.orEmpty(),
    )

    private fun isShelfIdle(result: SyncKoreaderShelf.Summary): Boolean =
        result.uploaded == 0 && result.removed == 0 &&
            result.markedRead == 0 && result.queuedForDownload == 0

    private fun describeShelfCounts(result: SyncKoreaderShelf.Summary): String =
        applicationContext.getString(
            MR.strings.koreader_sync_counts,
            result.uploaded,
            result.removed,
            result.markedRead,
            result.queuedForDownload,
        )

    companion object {
        private fun isConfigured(): Boolean = Injekt.get<KoreaderApi>().isConfigured

        fun isRunning(context: Context): Boolean {
            val wm = context.workManager
            val manualRunning = wm.getWorkInfosForUniqueWork(TAG_MANUAL).get()
                .any { it.state == WorkInfo.State.RUNNING }
            val autoRunning = wm.getWorkInfosForUniqueWork(TAG_AUTO).get()
                .any { it.state == WorkInfo.State.RUNNING }
            return manualRunning || autoRunning
        }

        fun isRunningFlow(context: Context): Flow<Boolean> {
            val wm = context.workManager
            return combine(
                wm.getWorkInfosForUniqueWorkFlow(TAG_MANUAL),
                wm.getWorkInfosForUniqueWorkFlow(TAG_AUTO),
            ) { manual, auto ->
                manual.any { it.state == WorkInfo.State.RUNNING } ||
                    auto.any { it.state == WorkInfo.State.RUNNING }
            }.distinctUntilChanged()
        }

        fun setupTask(
            context: Context,
            prefInterval: Int? = null,
            prefOnlyOverWifi: Boolean? = null,
            prefConfigured: Boolean? = null,
        ) {
            val preferences = Injekt.get<KoreaderPreferences>()
            val interval = prefInterval ?: preferences.syncInterval().get()
            val configured = prefConfigured ?: isConfigured()
            if (interval <= 0 || !configured) {
                context.workManager.cancelUniqueWork(TAG_AUTO)
                return
            }

            val request = PeriodicWorkRequestBuilder<KoreaderSyncJob>(
                interval.toLong(),
                TimeUnit.HOURS,
                10,
                TimeUnit.MINUTES,
            )
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.MINUTES)
                .addTag(TAG_AUTO)
                .setConstraints(constraints(preferences, prefOnlyOverWifi))
                .build()

            context.workManager.enqueueUniquePeriodicWork(
                TAG_AUTO,
                ExistingPeriodicWorkPolicy.UPDATE,
                request,
            )
        }

        /**
         * Sync because something happened that the shelf or library depends on: chapters finished
         * downloading, the library found new ones, the reader closed, or sync settings were edited.
         *
         * Respects [KoreaderPreferences.onlyOverWifi] and uses [ExistingWorkPolicy.KEEP] so automatic
         * event triggers never use mobile data when Wi-Fi-only is enabled and never interrupt an
         * already running sync. Silent when the interval is Manual.
         */
        fun startIfAutomatic(context: Context) {
            val preferences = Injekt.get<KoreaderPreferences>()
            if (preferences.syncInterval().get() <= 0 || !isConfigured()) return
            val request = OneTimeWorkRequestBuilder<KoreaderSyncJob>()
                .addTag(TAG_MANUAL)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.MINUTES)
                .setConstraints(constraints(preferences))
                .build()
            context.workManager.enqueueUniqueWork(TAG_MANUAL, ExistingWorkPolicy.KEEP, request)
        }

        /**
         * Explicit manual sync requested by the user ("Sync now"): runs immediately over any active
         * network (Wi-Fi or mobile data) and replaces any stuck/waiting work, but never a round that
         * is already running (replacing it would cancel an upload in progress).
         */
        fun startNow(context: Context) {
            if (!isConfigured()) return
            val request = OneTimeWorkRequestBuilder<KoreaderSyncJob>()
                .addTag(TAG_MANUAL)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED))
                .build()
            context.workManager.enqueueUniqueWork(
                TAG_MANUAL,
                if (isRunning(context)) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.REPLACE,
                request,
            )
        }

        private fun constraints(
            preferences: KoreaderPreferences,
            onlyOverWifi: Boolean? = null,
        ) = Constraints(
            requiredNetworkType = if (onlyOverWifi ?: preferences.onlyOverWifi().get()) {
                NetworkType.UNMETERED
            } else {
                NetworkType.CONNECTED
            },
        )

        private const val MAX_RETRY_ATTEMPTS = 3
        private const val TAG_AUTO = "KoreaderSync"
        private const val TAG_MANUAL = "$TAG_AUTO:manual"
    }
}
