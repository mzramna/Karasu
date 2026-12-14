package eu.kanade.tachiyomi.ui.setting.controllers

import android.view.View
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.data.sync.ServerSyncJob
import eu.kanade.tachiyomi.ui.setting.SettingsLegacyController
import eu.kanade.tachiyomi.ui.setting.bindTo
import eu.kanade.tachiyomi.ui.setting.editTextPreference
import eu.kanade.tachiyomi.ui.setting.infoPreference
import eu.kanade.tachiyomi.ui.setting.onChange
import eu.kanade.tachiyomi.ui.setting.preferenceCategory
import eu.kanade.tachiyomi.ui.setting.switchPreference
import karasu.domain.suwayomi.ServerPreferences
import karasu.domain.sync.SyncServerKind
import karasu.domain.sync.SyncServers
import karasu.i18n.MR
import karasu.util.lang.getString
import uy.kohesive.injekt.injectLazy
import eu.kanade.tachiyomi.ui.setting.summaryMRes as summaryRes
import eu.kanade.tachiyomi.ui.setting.titleMRes as titleRes

/** Suwayomi as a sync server: its address and login, then the settings every sync server has. */
class SettingsSyncController : SettingsLegacyController() {

    private val serverPreferences: ServerPreferences by injectLazy()
    private val servers: SyncServers by injectLazy()

    /** Leaving this screen syncs: every switch here changes what a sync would do, and three changes should cost one run. */
    override fun onDestroyView(view: View) {
        super.onDestroyView(view)
        ServerSyncJob.startIfAutomatic(applicationContext ?: return)
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) = screen.apply {
        titleRes = MR.strings.suwayomi
        val server = servers.get(SyncServerKind.SUWAYOMI)

        switchPreference {
            bindTo(serverPreferences.enabled())
            titleRes = MR.strings.suwayomi_enable
            summaryRes = MR.strings.suwayomi_enable_summary
            onChange {
                // Written before the job is set up: setupTask reads the switch, which the framework stores only after this returns.
                serverPreferences.enabled().set(it as Boolean)
                ServerSyncJob.setupTask(context.applicationContext, SyncServerKind.SUWAYOMI)
                true
            }
        }

        preferenceCategory {
            titleRes = MR.strings.suwayomi_connection

            editTextPreference(activity) {
                bindTo(serverPreferences.primaryUrl())
                titleRes = MR.strings.suwayomi_primary_url
                summary = serverPreferences.primaryUrl().get()
                    .ifBlank { context.getString(MR.strings.suwayomi_primary_url_hint) }
                onChange {
                    summary = (it as String).ifBlank { context.getString(MR.strings.suwayomi_primary_url_hint) }
                    serverPreferences.primaryUrl().set(it)
                    ServerSyncJob.setupTask(context.applicationContext, SyncServerKind.SUWAYOMI)
                    true
                }
            }
            editTextPreference(activity) {
                bindTo(serverPreferences.secondaryUrl())
                titleRes = MR.strings.suwayomi_secondary_url
                summary = serverPreferences.secondaryUrl().get()
                    .ifBlank { context.getString(MR.strings.suwayomi_secondary_url_summary) }
                onChange {
                    summary = (it as String).ifBlank { context.getString(MR.strings.suwayomi_secondary_url_summary) }
                    true
                }
            }
            editTextPreference(activity) {
                bindTo(serverPreferences.username())
                titleRes = MR.strings.suwayomi_username
                summaryRes = MR.strings.suwayomi_username_summary
            }
            editTextPreference(activity) {
                bindTo(serverPreferences.password())
                titleRes = MR.strings.suwayomi_password
                // A fixed text, never the stored value: this field is a password.
                summaryRes = MR.strings.suwayomi_password_summary
            }
            testConnectionPreference(this@SettingsSyncController, server) {
                serverPreferences.primaryUrl().get().isNotBlank()
            }
        }

        librarySyncPreferences(this@SettingsSyncController, server)

        infoPreference(MR.strings.suwayomi_summary)
    }
}
