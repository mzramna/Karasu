package karasu.data.koreader

import com.hippo.unifile.UniFile
import karasu.domain.koreader.KoreaderPreferences
import karasu.domain.sync.SyncServer
import karasu.domain.sync.SyncServerHealth
import karasu.domain.sync.models.RemoteBackupInfo
import karasu.domain.sync.models.SyncPayload

/** The Yatagarasu companion as a [SyncServer]: it reconciles the library on its side, so this only forwards. */
class YatagarasuSyncServer(
    private val api: KoreaderApi,
    override val settings: KoreaderPreferences,
) : SyncServer {

    override suspend fun reconcile(payload: SyncPayload): SyncPayload = api.reconcileSync(payload)

    override suspend fun health(): SyncServerHealth {
        val result = api.checkHealth()
        val health = result.health
        return SyncServerHealth(
            name = health.name.ifBlank { kind.displayName },
            version = health.version,
            origin = result.origin,
            isFallback = result.isFallback,
            latencyMs = result.latencyMs,
            details = health.capabilities.joinToString(", "),
        )
    }

    override suspend fun downloadChapterCbz(
        sourceId: Long,
        mangaUrl: String,
        chapterUrl: String,
        acquire: Boolean,
        destFile: UniFile,
    ): Boolean = api.downloadChapterCbz(sourceId, mangaUrl, chapterUrl, acquire, destFile)

    override val canUploadBackups: Boolean = true

    override suspend fun listBackups(): List<RemoteBackupInfo> = api.listBackups()

    override suspend fun uploadBackup(file: UniFile, filename: String) {
        api.uploadBackup(file, filename)
    }

    override suspend fun downloadBackup(id: String, destFile: UniFile) = api.downloadBackup(id, destFile)
}
