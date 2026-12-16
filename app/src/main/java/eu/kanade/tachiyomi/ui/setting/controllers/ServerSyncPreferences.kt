package eu.kanade.tachiyomi.ui.setting.controllers

import android.content.Context
import android.text.format.DateUtils
import androidx.preference.PreferenceGroup
import androidx.preference.PreferenceScreen
import co.touchlab.kermit.Logger
import eu.kanade.tachiyomi.data.sync.ServerSyncJob
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.ui.more.SyncRemovalsDialog
import eu.kanade.tachiyomi.ui.setting.SettingsLegacyController
import eu.kanade.tachiyomi.ui.setting.bindTo
import eu.kanade.tachiyomi.ui.setting.intListPreference
import eu.kanade.tachiyomi.ui.setting.onChange
import eu.kanade.tachiyomi.ui.setting.onClick
import eu.kanade.tachiyomi.ui.setting.preference
import eu.kanade.tachiyomi.ui.setting.preferenceCategory
import eu.kanade.tachiyomi.ui.setting.switchPreference
import eu.kanade.tachiyomi.util.system.launchIO
import eu.kanade.tachiyomi.util.system.materialAlertDialog
import eu.kanade.tachiyomi.util.system.toast
import eu.kanade.tachiyomi.util.system.withUIContext
import karasu.domain.sync.RemovalConfirmation
import karasu.domain.sync.SyncServer
import karasu.i18n.MR
import karasu.util.lang.getString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import eu.kanade.tachiyomi.ui.setting.summaryMRes as summaryRes
import eu.kanade.tachiyomi.ui.setting.titleMRes as titleRes

/*
 * The settings every sync server has, built the same way on the Yatagarasu and the Suwayomi screens. Each screen adds
 * what only its server has (its address and login, Yatagarasu's shelf and translation) around these.
 */

/** "Test connection": the same check and the same answer for every server. */
internal fun PreferenceGroup.testConnectionPreference(controller: SettingsLegacyController, server: SyncServer, isConfigured: () -> Boolean) =
    preference {
        titleRes = MR.strings.suwayomi_test_connection
        onClick {
            val context = controller.activity ?: return@onClick
            if (!isConfigured()) {
                context.toast(MR.strings.suwayomi_set_url_first)
                return@onClick
            }
            context.toast(MR.strings.suwayomi_testing)
            controller.viewScope.launchIO {
                val (title, message) = try {
                    val health = server.health()
                    val origin = context.getString(if (health.isFallback) MR.strings.suwayomi_origin_secondary else MR.strings.suwayomi_origin_primary)
                    val lines = listOfNotNull(
                        context.getString(MR.strings.suwayomi_status_latency, health.latencyMs),
                        context.getString(MR.strings.suwayomi_status_origin, origin) + " (${health.origin})",
                        health.version.takeIf { it.isNotBlank() }?.let {
                            context.getString(MR.strings.suwayomi_status_version, "${health.name} $it".trim())
                        },
                        health.details.takeIf { it.isNotBlank() },
                    )
                    context.getString(MR.strings.suwayomi_status_ok) to lines.joinToString("\n")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    context.getString(MR.strings.suwayomi_test_connection) to
                        context.getString(MR.strings.suwayomi_status_failed, e.message ?: e::class.simpleName.orEmpty())
                }
                withUIContext {
                    controller.activity?.materialAlertDialog()
                        ?.setTitle(title)
                        ?.setMessage(message)
                        ?.setPositiveButton(android.R.string.ok, null)
                        ?.show()
                }
            }
        }
    }

/**
 * The library sync: when it runs, what it may remove, downloads from the server, the extensions the server has and
 * this device lacks, and "Sync now" with the result of the last run. [onScheduleChanged] lets a screen re-register
 * another job that shares the interval (Yatagarasu's shelf). It adds its own categories, so it is called on the screen.
 */
internal fun PreferenceScreen.librarySyncPreferences(
    controller: SettingsLegacyController,
    server: SyncServer,
    onScheduleChanged: (Context) -> Unit = {},
) {
    val settings = server.settings
    val state = settings.state
    val kind = server.kind

    preferenceCategory {
        titleRes = MR.strings.suwayomi_sync_section

        intListPreference(controller.activity) {
            bindTo(settings.syncInterval())
            titleRes = MR.strings.suwayomi_sync_interval
            entriesRes = arrayOf(MR.strings.manual, MR.strings.every_6_hours, MR.strings.every_12_hours, MR.strings.daily, MR.strings.weekly)
            entryValues = listOf(0, 6, 12, 24, 168)
            onChange {
                settings.syncInterval().set(it as Int)
                ServerSyncJob.setupTask(context.applicationContext, kind, it)
                onScheduleChanged(context.applicationContext)
                true
            }
        }
        switchPreference {
            bindTo(settings.onlyOverWifi())
            titleRes = MR.strings.suwayomi_only_over_wifi
            onChange {
                settings.onlyOverWifi().set(it as Boolean)
                ServerSyncJob.setupTask(context.applicationContext, kind)
                onScheduleChanged(context.applicationContext)
                true
            }
        }
        preference {
            titleRes = MR.strings.suwayomi_sync_now
            var running = false
            fun refresh() {
                isEnabled = !running
                summary = if (running) context.getString(MR.strings.koreader_sync_running) else lastSyncLine(context, server)
            }
            refresh()
            // The job finishes long after this screen was built, so the line follows the job instead of being a snapshot.
            ServerSyncJob.isRunningFlow(context.applicationContext, kind)
                .onEach { running = it; refresh() }
                .launchIn(controller.viewScope)
            state.lastSyncAt().changes().onEach { refresh() }.launchIn(controller.viewScope)
            onClick {
                if (!settings.isUsable()) {
                    context.toast(MR.strings.suwayomi_set_url_first)
                    return@onClick
                }
                ServerSyncJob.startNow(context.applicationContext, kind)
                context.toast(MR.strings.suwayomi_sync_started)
            }
        }
        preference {
            titleRes = MR.strings.yata_missing_extensions_title
            fun update(missing: Set<String>) {
                isVisible = missing.isNotEmpty()
                if (missing.isNotEmpty()) {
                    val sorted = missing.sorted()
                    summary = context.getString(MR.strings.yata_missing_extensions_info, sorted.size, sorted.joinToString(", "))
                }
            }
            update(state.missingExtensions().get())
            state.missingExtensions().changes().onEach { update(it) }.launchIn(controller.viewScope)
            onClick { installMissingExtensions(controller, state.missingExtensionPkgs().get()) }
        }
    }

    preferenceCategory {
        titleRes = MR.strings.sync_removals_section

        switchPreference {
            bindTo(state.confirmRemovals())
            titleRes = MR.strings.suwayomi_confirm_removals
            summaryRes = MR.strings.suwayomi_confirm_removals_summary
        }
        preference {
            // Removals the sync found and is waiting on: reachable here after "Not now" and in the notification.
            val confirmation = RemovalConfirmation(state)
            fun refresh() {
                val pending = confirmation.pending()
                isVisible = pending.isNotEmpty()
                title = context.getString(MR.strings.suwayomi_removals_pending_row, pending.size)
            }
            refresh()
            state.pendingRemovals().changes().onEach { refresh() }.launchIn(controller.viewScope)
            onClick {
                val host = controller.activity ?: return@onClick
                SyncRemovalsDialog.show(host, kind, confirmation)
            }
        }
        switchPreference {
            bindTo(state.pushLibraryRemovals())
            titleRes = MR.strings.sync_push_library_removals
            summaryRes = MR.strings.sync_push_library_removals_summary
        }
        switchPreference {
            bindTo(state.applyLibraryRemovals())
            titleRes = MR.strings.sync_apply_library_removals
            summaryRes = MR.strings.sync_apply_library_removals_summary
        }
    }

    preferenceCategory {
        titleRes = MR.strings.suwayomi_downloads

        switchPreference {
            bindTo(settings.preferServerDownloads())
            titleRes = MR.strings.yata_prefer_server_downloads
            summaryRes = MR.strings.yata_prefer_server_downloads_summary
        }
        switchPreference {
            bindTo(settings.acquireViaServer())
            titleRes = MR.strings.yata_acquire_via_server
            summaryRes = MR.strings.yata_acquire_via_server_summary
        }
    }
}

private fun lastSyncLine(context: Context, server: SyncServer): String {
    val state = server.settings.state
    val at = state.lastSyncAt().get()
    if (at <= 0L) return context.getString(MR.strings.suwayomi_never_synced)
    val relative = DateUtils.getRelativeTimeSpanString(at, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
    return context.getString(MR.strings.suwayomi_last_sync, relative, state.lastSyncSummary().get())
}

/** Installs the extensions the server reported and this device lacks, from this device's repositories. */
private fun installMissingExtensions(controller: SettingsLegacyController, missingPkgs: Set<String>) {
    val appCtx = controller.applicationContext ?: return
    val extensionManager = Injekt.get<ExtensionManager>()
    val installedPkgs = extensionManager.installedExtensionsFlow.value.mapTo(mutableSetOf()) { it.pkgName }
    val matches = extensionManager.availableExtensionsFlow.value
        .filter { it.pkgName in missingPkgs && it.pkgName !in installedPkgs }
    if (matches.isEmpty()) {
        controller.activity?.toast(MR.strings.yata_missing_extensions_none_available)
        return
    }
    val installScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    installScope.launch {
        matches.forEach { ext ->
            try {
                extensionManager.installExtension(ExtensionManager.ExtensionInfo(ext), installScope)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.w(e) { "Failed to queue install for missing extension ${ext.pkgName}" }
            }
        }
    }
    controller.activity?.toast(appCtx.getString(MR.strings.yata_missing_extensions_installing, matches.size))
}
