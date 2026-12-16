package eu.kanade.tachiyomi.ui.setting.controllers

import android.content.Context
import android.text.format.DateUtils
import android.view.View
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.data.koreader.KoreaderSyncJob
import eu.kanade.tachiyomi.data.sync.ServerSyncJob
import eu.kanade.tachiyomi.ui.setting.SettingsLegacyController
import eu.kanade.tachiyomi.ui.setting.bindTo
import eu.kanade.tachiyomi.ui.setting.editTextPreference
import eu.kanade.tachiyomi.ui.setting.infoPreference
import eu.kanade.tachiyomi.ui.setting.intListPreference
import eu.kanade.tachiyomi.ui.setting.onChange
import eu.kanade.tachiyomi.ui.setting.onClick
import eu.kanade.tachiyomi.ui.setting.preference
import eu.kanade.tachiyomi.ui.setting.preferenceCategory
import eu.kanade.tachiyomi.ui.setting.switchPreference
import eu.kanade.tachiyomi.util.system.launchIO
import eu.kanade.tachiyomi.util.system.toast
import eu.kanade.tachiyomi.util.system.withUIContext
import eu.kanade.tachiyomi.util.view.withFadeTransaction
import karasu.data.koreader.KoreaderApi
import karasu.domain.koreader.KoreaderPreferences
import karasu.domain.sync.SyncServerKind
import karasu.domain.sync.SyncServers
import karasu.i18n.MR
import karasu.util.lang.getString
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import uy.kohesive.injekt.injectLazy
import eu.kanade.tachiyomi.ui.setting.summaryMRes as summaryRes
import eu.kanade.tachiyomi.ui.setting.titleMRes as titleRes

class SettingsKoreaderController : SettingsLegacyController() {

    private val koreaderPreferences: KoreaderPreferences by injectLazy()
    private val koreaderApi: KoreaderApi by injectLazy()
    private val servers: SyncServers by injectLazy()
    private val storageManager: karasu.domain.storage.StorageManager by injectLazy()

    /**
     * Leaving this screen syncs.
     *
     * Every setting here changes what belongs on the shelf, and the answer to "what belongs on the
     * shelf" is worth nothing twelve hours later — a category picked or a screen width chosen wants
     * to be acted on now, on chapters that have been downloaded for weeks. Doing it on the way out
     * rather than on each toggle means changing three settings is one sync, not three.
     */
    override fun onDestroyView(view: View) {
        super.onDestroyView(view)
        val context = applicationContext ?: return
        KoreaderSyncJob.startIfAutomatic(context)
        ServerSyncJob.startIfAutomatic(context)
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) = screen.apply {
        titleRes = MR.strings.koreader
        val server = servers.get(SyncServerKind.YATAGARASU)

        preferenceCategory {
            titleRes = MR.strings.yata_connection_section

            editTextPreference(activity) {
                bindTo(koreaderPreferences.serverUrl())
                titleRes = MR.strings.koreader_server_url
                summary = koreaderPreferences.serverUrl().get()
                    .ifBlank { context.getString(MR.strings.koreader_server_url_hint) }
                onChange {
                    koreaderApi.invalidateOriginCache()
                    val newUrl = it as String
                    summary = newUrl.ifBlank {
                        context.getString(MR.strings.koreader_server_url_hint)
                    }
                    // The periodic job's constraints and its very existence come from these settings,
                    // so it is re-registered whenever one of them changes rather than only at startup.
                    val configured = newUrl.isNotBlank() || koreaderPreferences.fallbackServerUrl().get().isNotBlank()
                    KoreaderSyncJob.setupTask(context.applicationContext, prefConfigured = configured)
                    koreaderPreferences.serverUrl().set(newUrl)
                    ServerSyncJob.setupTask(context.applicationContext, SyncServerKind.YATAGARASU)
                    true
                }
            }
            editTextPreference(activity) {
                bindTo(koreaderPreferences.fallbackServerUrl())
                titleRes = MR.strings.koreader_fallback_url
                summary = koreaderPreferences.fallbackServerUrl().get()
                    .ifBlank { context.getString(MR.strings.koreader_fallback_url_hint) }
                onChange {
                    koreaderApi.invalidateOriginCache()
                    val newUrl = it as String
                    summary = newUrl.ifBlank {
                        context.getString(MR.strings.koreader_fallback_url_hint)
                    }
                    val configured = newUrl.isNotBlank() || koreaderPreferences.serverUrl().get().isNotBlank()
                    KoreaderSyncJob.setupTask(context.applicationContext, prefConfigured = configured)
                    koreaderPreferences.fallbackServerUrl().set(newUrl)
                    ServerSyncJob.setupTask(context.applicationContext, SyncServerKind.YATAGARASU)
                    true
                }
            }
            editTextPreference(activity) {
                bindTo(koreaderPreferences.apiKey())
                titleRes = MR.strings.koreader_api_key
                summaryRes = MR.strings.koreader_api_key_summary
                onChange {
                    koreaderApi.invalidateOriginCache()
                    true
                }
            }
            testConnectionPreference(this@SettingsKoreaderController, server) { koreaderApi.isConfigured }
        }

        preferenceCategory {
            titleRes = MR.strings.yata_companion_section

            switchPreference {
                bindTo(koreaderPreferences.syncLibrary())
                titleRes = MR.strings.yata_sync_library
                summaryRes = MR.strings.yata_sync_library_summary
                onChange {
                    // Written before the job is set up: setupTask reads the switch, which the framework stores only after this returns.
                    koreaderPreferences.syncLibrary().set(it as Boolean)
                    ServerSyncJob.setupTask(context.applicationContext, SyncServerKind.YATAGARASU)
                    true
                }
            }
            switchPreference {
                bindTo(koreaderPreferences.syncTrackerTokens())
                titleRes = MR.strings.yata_sync_tracker_tokens
                summaryRes = MR.strings.yata_sync_tracker_tokens_summary
            }
            switchPreference {
                bindTo(koreaderPreferences.autoUploadBackups())
                titleRes = MR.strings.yata_auto_upload_backups
                summaryRes = MR.strings.yata_auto_upload_backups_summary
            }
            preference {
                titleRes = MR.strings.yata_backup_upload_now
                summaryRes = MR.strings.yata_backup_upload_summary
                onClick { uploadLatestBackup() }
            }
            infoPreference(MR.strings.yata_translation_hint)
        }

        // The library sync is the same on every server; the interval and Wi-Fi settings it shows are shared with the shelf.
        librarySyncPreferences(this@SettingsKoreaderController, server) { KoreaderSyncJob.setupTask(it) }

        preferenceCategory {
            titleRes = MR.strings.koreader_what_to_send

            // Which manga get sent is decided one entry at a time from its own page, so all this
            // screen can usefully say is how many are marked.
            val markedCount = koreaderPreferences.shelfManga().get().size
            infoPreference(MR.strings.koreader_marked_manga_empty).apply {
                if (markedCount > 0) {
                    summary = context.getString(MR.strings.koreader_marked_manga_summary, markedCount)
                }
            }
            intListPreference(activity) {
                bindTo(koreaderPreferences.chaptersPerManga())
                titleRes = MR.strings.koreader_chapters_per_manga
                entries = listOf(1, 2, 3, 5, 10).map { it.toString() }
                entryValues = listOf(1, 2, 3, 5, 10)
            }
            intListPreference(activity) {
                bindTo(koreaderPreferences.maxManga())
                titleRes = MR.strings.koreader_max_manga
                entries = listOf(5, 10, 20, 50).map { it.toString() }
                entryValues = listOf(5, 10, 20, 50)
            }
            preference {
                titleRes = MR.strings.koreader_filter
                summaryRes = MR.strings.koreader_filter_summary
                onClick {
                    router.pushController(KoreaderFilterController().withFadeTransaction())
                }
            }
            infoPreference(MR.strings.koreader_needs_cbz)
        }

        preferenceCategory {
            titleRes = MR.strings.koreader_pages

            switchPreference {
                bindTo(koreaderPreferences.optimizePages())
                titleRes = MR.strings.koreader_optimize_pages
                summaryRes = MR.strings.koreader_optimize_pages_summary
            }
            intListPreference(activity) {
                bindTo(koreaderPreferences.deviceScreenWidth())
                titleRes = MR.strings.koreader_device_width
                summaryRes = MR.strings.koreader_device_width_summary
                entriesRes = arrayOf(
                    MR.strings.koreader_device_width_original,
                    MR.strings.koreader_device_width_600,
                    MR.strings.koreader_device_width_758,
                    MR.strings.koreader_device_width_1072,
                    MR.strings.koreader_device_width_1236,
                    MR.strings.koreader_device_width_1264,
                    MR.strings.koreader_device_width_1272,
                    MR.strings.koreader_device_width_1404,
                    MR.strings.koreader_device_width_1440,
                    MR.strings.koreader_device_width_1860,
                    MR.strings.koreader_device_width_1986,
                )
                entryValues = listOf(0, 600, 758, 1072, 1236, 1264, 1272, 1404, 1440, 1860, 1986)
            }
            switchPreference {
                bindTo(koreaderPreferences.grayscalePages())
                titleRes = MR.strings.koreader_grayscale
                summaryRes = MR.strings.koreader_grayscale_summary
            }
            switchPreference {
                bindTo(koreaderPreferences.rightToLeft())
                titleRes = MR.strings.koreader_right_to_left
                summaryRes = MR.strings.koreader_right_to_left_summary
            }
        }

        preferenceCategory {
            titleRes = MR.strings.koreader_reading

            switchPreference {
                bindTo(koreaderPreferences.markReadFromDevice())
                titleRes = MR.strings.koreader_mark_read
                summaryRes = MR.strings.koreader_mark_read_summary
            }
        }

        preferenceCategory {
            titleRes = MR.strings.koreader_sync_section

            preference {
                titleRes = MR.strings.koreader_sync_now
                var isRunning = false
                var pendingManualSyncUntil = 0L
                var observedSyncAt = koreaderPreferences.lastSyncAt().get()

                fun refreshSummary() {
                    val showRunning = isRunning || System.currentTimeMillis() < pendingManualSyncUntil
                    isEnabled = !isRunning
                    summary = if (showRunning) {
                        context.getString(MR.strings.koreader_sync_running)
                    } else {
                        lastSyncSummary(context)
                    }
                }

                refreshSummary()

                KoreaderSyncJob.isRunningFlow(context.applicationContext)
                    .onEach { running ->
                        isRunning = running
                        if (running) pendingManualSyncUntil = 0L
                        refreshSummary()
                    }
                    .launchIn(viewScope)
                koreaderPreferences.lastSyncAt().changes()
                    .onEach { at ->
                        if (at != observedSyncAt) {
                            observedSyncAt = at
                            pendingManualSyncUntil = 0L
                        }
                        refreshSummary()
                    }
                    .launchIn(viewScope)
                koreaderPreferences.lastSyncSummary().changes()
                    .onEach { refreshSummary() }
                    .launchIn(viewScope)

                onClick {
                    if (!koreaderApi.isConfigured) {
                        context.toast(MR.strings.koreader_set_url_first)
                        return@onClick
                    }
                    if (isRunning) return@onClick
                    koreaderApi.invalidateOriginCache()
                    pendingManualSyncUntil = System.currentTimeMillis() + 1_500L
                    summary = context.getString(MR.strings.koreader_sync_running)
                    KoreaderSyncJob.startNow(context.applicationContext)
                    context.toast(MR.strings.koreader_sync_started)
                    viewScope.launch {
                        delay(1_600L)
                        refreshSummary()
                    }
                }
            }
        }
    }

    private fun lastSyncSummary(context: Context): String {
        val at = koreaderPreferences.lastSyncAt().get()
        if (at <= 0L) return context.getString(MR.strings.koreader_never_synced)
        val relative = DateUtils.getRelativeTimeSpanString(
            at,
            System.currentTimeMillis(),
            DateUtils.MINUTE_IN_MILLIS,
        )
        return context.getString(
            MR.strings.koreader_last_sync,
            relative,
            koreaderPreferences.lastSyncSummary().get(),
        )
    }

    private fun uploadLatestBackup() {
        val appCtx = applicationContext ?: return
        if (!koreaderApi.isConfigured) {
            activity?.toast(MR.strings.koreader_set_url_first)
            return
        }
        viewScope.launchIO {
            val message = try {
                val backupsDir = storageManager.getBackupsDirectory()
                val latest = backupsDir?.listFiles()
                    .orEmpty()
                    .filter { it.isFile && (it.name?.endsWith(".tachibk") == true || it.name?.endsWith(".proto.gz") == true) }
                    .maxByOrNull { it.lastModified() }
                if (latest == null) {
                    MR.strings.yata_backup_none_found.getString(appCtx)
                } else {
                    val info = koreaderApi.uploadBackup(latest, latest.name ?: "karasu.tachibk")
                    appCtx.getString(MR.strings.yata_backup_uploaded, info.name)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                appCtx.getString(
                    MR.strings.koreader_connection_failed,
                    e.message ?: e::class.simpleName.orEmpty(),
                )
            }
            withUIContext { activity?.toast(message) }
        }
    }


}
