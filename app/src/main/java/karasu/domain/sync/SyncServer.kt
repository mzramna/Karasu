package karasu.domain.sync

import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.core.preference.Preference
import eu.kanade.tachiyomi.core.preference.PreferenceStore
import karasu.domain.sync.models.RemoteBackupInfo
import karasu.domain.sync.models.SyncPayload

/** The servers the library can be synced with. Both work the same way; only how they are reached differs. */
enum class SyncServerKind(
    /** Prefix of the preference keys of this server, and its id in WorkManager tags. */
    val prefix: String,
    val displayName: String,
) {
    YATAGARASU("yata", "Yatagarasu"),
    SUWAYOMI("suwayomi", "Suwayomi"),
}

/**
 * One server the library is synced with.
 *
 * The app always does the same thing, whatever the server: it sends its side of the library as a [SyncPayload],
 * gets the reconciled payload back from [reconcile] and applies it (`SyncLibrary`). Yatagarasu reconciles on its side
 * (`POST /api/sync/reconcile`); Suwayomi has no such endpoint, so its implementation plays that role in the app
 * against the server's own GraphQL API. Everything else here is what both can do for the downloader and the backups.
 */
interface SyncServer {
    val settings: SyncServerSettings

    val kind: SyncServerKind get() = settings.kind

    /** Sends this device's library and returns the reconciled one. */
    suspend fun reconcile(payload: SyncPayload): SyncPayload

    /** Round-trips the server for the "Test connection" line of the settings. */
    suspend fun health(): SyncServerHealth

    /**
     * Writes the chapter as a CBZ into [destFile] when the server has it; false when it does not (the caller then
     * downloads from the source). [acquire] asks the server to fetch it first when it can.
     */
    suspend fun downloadChapterCbz(
        sourceId: Long,
        mangaUrl: String,
        chapterUrl: String,
        acquire: Boolean,
        destFile: UniFile,
    ): Boolean

    /** Whether backups made here can be stored on the server, not only restored from it. */
    val canUploadBackups: Boolean

    suspend fun listBackups(): List<RemoteBackupInfo>

    suspend fun uploadBackup(file: UniFile, filename: String)

    suspend fun downloadBackup(id: String, destFile: UniFile)
}

/** What "Test connection" shows, the same for every server. */
data class SyncServerHealth(
    val name: String,
    val version: String,
    /** The address that answered. */
    val origin: String,
    /** Whether that was the alternative (Tailscale/VPN) address. */
    val isFallback: Boolean,
    val latencyMs: Long,
    /** Server-specific details (modules, database, storage), already readable. */
    val details: String = "",
)

/**
 * What the user chose for one server, read the same way whatever its kind. Each server keeps its own address and
 * login preferences; these are the ones the sync, the job and the downloader need.
 */
interface SyncServerSettings {
    val kind: SyncServerKind

    /** An address is entered and library sync is switched on. */
    fun isUsable(): Boolean

    /** The server's address is set: enough for downloads and backups, which do not need the library sync on. */
    fun isConfigured(): Boolean

    /** Hours between automatic syncs. 0 turns the periodic job off, leaving manual sync. */
    fun syncInterval(): Preference<Int>

    fun onlyOverWifi(): Preference<Boolean>

    /** Copy chapters the server already has instead of downloading them from the source. */
    fun preferServerDownloads(): Preference<Boolean>

    /** Ask the server to fetch a chapter it does not have yet (only where the server can). */
    fun acquireViaServer(): Preference<Boolean>

    /** Also send automatic backups to the server. */
    fun autoUploadBackups(): Preference<Boolean>

    /** Send tracker login tokens and restore them on trackers never logged in here. */
    fun syncTrackerTokens(): Preference<Boolean>

    val state: SyncState
}

/**
 * The part of a server's settings that is the same for every server, and what the last sync left behind.
 * Keys are `<prefix>_<name>`, so Yatagarasu keeps the ones it already had (`yata_synced_manga_keys`, ...).
 */
class SyncState(private val store: PreferenceStore, private val prefix: String) {

    private fun key(name: String) = "${prefix}_$name"

    private fun stateKey(name: String) = Preference.appStateKey(key(name))

    /** Stop and ask before a sync takes works out of the library (here or on the server) or out of categories here (on by default). */
    fun confirmRemovals() = store.getBoolean(key("confirm_removals"), true)

    /** A work taken out of the library here is taken out of the server's library too. */
    fun pushLibraryRemovals() = store.getBoolean(key("push_library_removals"), true)

    /** A work taken out of the server's library is taken out of this one too. */
    fun applyLibraryRemovals() = store.getBoolean(key("apply_library_removals"), true)

    /** `sourceId|url` of the works both sides had at the end of the last sync: how a removal is told from an add. */
    fun syncedMangaKeys() = store.getStringSet(stateKey("synced_manga_keys"), emptySet())

    /**
     * `sourceId|url` of works taken out of the library here and left on the server (removals not sent). The sync does
     * not bring them back; adding one to the library again here makes it a normal work again.
     */
    /** For a server that reconciles in the app: the works in its library when the last sync ended. */
    fun serverLibraryKeys() = store.getStringSet(stateKey("server_library_keys"), emptySet())

    fun keptOnServerKeys() = store.getStringSet(stateKey("kept_on_server_keys"), emptySet())

    /** The server's clock at the end of the last sync, sent back as `lastSyncAt`. */
    fun lastServerSyncAt() = store.getLong(stateKey("last_library_sync_at"), 0L)

    /** When the last sync finished on this device, failed ones included. */
    fun lastSyncAt() = store.getLong(stateKey("last_library_sync_finished_at"), 0L)

    /** Already localised when written, because only the job knows what happened. */
    fun lastSyncSummary() = store.getString(stateKey("last_library_sync_summary"), "")

    /** Extensions the server or the other devices have and this one does not, as labels. */
    fun missingExtensions() = store.getStringSet(stateKey("missing_extensions"), emptySet())

    /** Their package names, for the assisted install. */
    fun missingExtensionPkgs() = store.getStringSet(stateKey("missing_extension_pkgs"), emptySet())

    /** The removals the last sync found and did not do, as JSON, waiting for the user's answer. */
    fun pendingRemovals() = store.getString(stateKey("pending_removals"), "")

    /** The keys of the removals the user approved, as JSON: the next sync does exactly these. */
    fun approvedRemovals() = store.getString(stateKey("approved_removals"), "")

    /** A fingerprint of the pending list the user said "not now" to. */
    fun declinedRemovals() = store.getString(stateKey("declined_removals"), "")
}
