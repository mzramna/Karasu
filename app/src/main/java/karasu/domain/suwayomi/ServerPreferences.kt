package karasu.domain.suwayomi

import eu.kanade.tachiyomi.core.preference.Preference
import eu.kanade.tachiyomi.core.preference.PreferenceStore
import karasu.domain.sync.SyncServerKind
import karasu.domain.sync.SyncServerSettings
import karasu.domain.sync.SyncState

/**
 * Settings for syncing with a self-hosted Suwayomi-Server (the official one, through its GraphQL API).
 *
 * Nothing runs until [enabled] is on and [primaryUrl] is filled in, so a fresh install never
 * opens a connection. The server can be reached at two addresses — typically the LAN one and a
 * Tailscale/VPN one — which is why there are two URLs and not one, as for Yatagarasu.
 */
class ServerPreferences(private val preferenceStore: PreferenceStore) : SyncServerSettings {

    override val kind = SyncServerKind.SUWAYOMI

    override val state = SyncState(preferenceStore, kind.prefix)

    override fun isUsable(): Boolean = enabled().get() && primaryUrl().get().isNotBlank()

    override fun isConfigured(): Boolean = isUsable()

    /** Master switch. Off means every trigger (app start, reader close, periodic) is a no-op. */
    fun enabled() = preferenceStore.getBoolean("suwayomi_enabled", false)

    /** Address tried first, e.g. `http://192.168.1.10:4567`. Meant to be the LAN address. */
    fun primaryUrl() = preferenceStore.getString("suwayomi_primary_url", "")

    /** Address tried when the primary does not answer, e.g. a Tailscale name. Blank means none. */
    fun secondaryUrl() = preferenceStore.getString("suwayomi_secondary_url", "")

    /** Basic Auth user. Blank means the server has no authentication. */
    fun username() = preferenceStore.getString("suwayomi_username", "")

    /** Basic Auth password. Private: kept out of backups, like the other stored credentials. */
    fun password() = preferenceStore.getString(Preference.privateKey("suwayomi_password"), "")

    override fun preferServerDownloads() = preferenceStore.getBoolean("suwayomi_prefer_server_download", false)

    /** Queue the chapter on the server and wait a little for it, when the server does not have it yet. */
    override fun acquireViaServer() = preferenceStore.getBoolean("suwayomi_acquire_via_server", false)

    override fun syncInterval() = preferenceStore.getInt("suwayomi_sync_interval", 12)

    /** Sync is small JSON, but a first run walks the whole library, so metered data is opt-in. */
    override fun onlyOverWifi() = preferenceStore.getBoolean("suwayomi_only_over_wifi", false)

    /**
     * Suwayomi keeps its own tracker logins; tokens are never stored on it, so this stays off and is not shown.
     */
    override fun syncTrackerTokens() = preferenceStore.getBoolean("suwayomi_sync_tracker_tokens", false)

    /** Suwayomi cannot keep this app's backups (it only makes its own), so this stays off and is not shown. */
    override fun autoUploadBackups() = preferenceStore.getBoolean("suwayomi_upload_auto_backups", false)

    /** Which address answered last (`primary` or `secondary`), so the next run starts there. */
    fun lastGoodOrigin() = preferenceStore.getString(Preference.appStateKey("suwayomi_last_good_origin"), "")
}
