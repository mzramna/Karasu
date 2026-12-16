package karasu.data.suwayomi

import co.touchlab.kermit.Logger
import com.hippo.unifile.UniFile
import karasu.domain.extension.repo.normalizeRepoUrl
import karasu.domain.suwayomi.ServerPreferences
import karasu.domain.sync.SyncMerge
import karasu.domain.sync.SyncServer
import karasu.domain.sync.SyncServerHealth
import karasu.domain.sync.models.RemoteBackupInfo
import karasu.domain.sync.models.SyncCategory
import karasu.domain.sync.models.SyncChapter
import karasu.domain.sync.models.SyncExtension
import karasu.domain.sync.models.SyncManga
import karasu.domain.sync.models.SyncMergedSource
import karasu.domain.sync.models.SyncPayload
import karasu.domain.sync.models.SyncTrack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.IOException
import java.io.InputStream

/**
 * The official Suwayomi-Server as a [SyncServer].
 *
 * Suwayomi has no reconcile endpoint, so [reconcile] plays that role here, with the same rules Yatagarasu applies
 * ([SyncMerge]): it reads the server's library through GraphQL, merges this device's payload into it, writes what
 * changed back to the server, and returns the merged library for the app to apply exactly as it applies
 * Yatagarasu's answer. What Suwayomi has no field for (merged sources, notes, tracking) is kept in the work's meta,
 * under `karasu.*` keys, so every device reads the same thing.
 */
class SuwayomiSyncServer(
    private val api: ServerSyncApi,
    override val settings: ServerPreferences,
    private val clock: () -> Long = System::currentTimeMillis,
) : SyncServer {

    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun reconcile(payload: SyncPayload): SyncPayload {
        val now = clock()
        val lastSyncAt = payload.lastSyncAt

        // Categories: the union of the names, created on the server where missing. The server's "Default" is not one.
        val serverCategories = api.categories().filterNot { it.isDefault }.toMutableList()
        val known = serverCategories.mapTo(mutableSetOf()) { it.name.trim().lowercase() }
        for (category in payload.categories) {
            val name = category.name.trim()
            if (name.isBlank() || !known.add(name.lowercase())) continue
            serverCategories += api.createCategory(name)
        }
        val categoryIdByName = serverCategories.associate { it.name.trim().lowercase() to it.id }
        val categoryNameById = serverCategories.associate { it.id to it.name }

        val library = mutableMapOf<String, RemoteManga>()
        api.forEachLibraryPage { page -> page.forEach { library[key(it.sourceId, it.url)] = it } }

        // Works taken out of the library on the device: out of the server's library too.
        val deleted = payload.deletedMangaKeys.mapTo(mutableSetOf()) { key(it.sourceId.toString(), it.url) }
        for (key in deleted) {
            library.remove(key)?.let { api.setInLibrary(it.id, false) }
        }

        // What was in the server's library when the last sync ended: only those can have been taken out there.
        val lastServerLibrary = settings.state.serverLibraryKeys().get()
        val merged = mutableListOf<SyncManga>()
        val clientKeys = mutableSetOf<String>()
        val inServerLibrary = library.keys.toMutableSet()
        for (client in payload.mangas) {
            if (!client.favorite) continue
            val key = key(client.sourceId.toString(), client.url)
            clientKeys += key
            val alreadyThere = key in library
            val remote = library[key] ?: when (val found = findMangaOrNull(client.sourceId, client.url)) {
                // Never browsed on the server: it cannot be added there, the device keeps it as it is.
                null -> {
                    Logger.i { "Suwayomi does not know ${client.url}; kept on this device only" }
                    merged += client
                    continue
                }
                else -> if (found.inLibrary || lastSyncAt <= 0L || client.updatedAt > lastSyncAt || key !in lastServerLibrary) {
                    // New on the device since the last sync, the first sync, or never in the server's library (only
                    // browsed there): put it in the server's library.
                    if (!found.inLibrary) api.setInLibrary(found.id, true)
                    inServerLibrary += key
                    api.manga(found.id)
                } else {
                    // Both had it at the last sync and the server took it out: a removal the device applies.
                    continue
                }
            }
            merged += mergeManga(client, remote, alreadyThere, lastSyncAt, now, categoryIdByName, categoryNameById)
        }
        settings.state.serverLibraryKeys().set(inServerLibrary - deleted)

        // Works only the server has: the device imports them.
        for ((key, remote) in library) {
            if (key in clientKeys || key in deleted) continue
            merged += serverView(remote, now, categoryNameById)
        }

        val repos = reconcileRepos(payload.extensionRepos)
        val missing = reconcileExtensions(payload.installedExtensions)

        return SyncPayload(
            deviceId = payload.deviceId,
            lastSyncAt = lastSyncAt,
            serverTime = now,
            categories = serverCategories.map { SyncCategory(name = it.name, order = it.order) },
            mangas = merged,
            extensionRepos = repos,
            missingExtensions = missing,
            // Suwayomi keeps its own tracker logins; tokens are never stored on it.
            trackerAccounts = emptyList(),
        )
    }

    /** Merges one work both sides have, writes the server's side of the result, and returns the result. */
    private suspend fun mergeManga(
        client: SyncManga,
        remote: RemoteManga,
        /** The work was in the server's library before this sync; a work just put there has no categories of its own. */
        serverHadIt: Boolean,
        lastSyncAt: Long,
        now: Long,
        categoryIdByName: Map<String, Int>,
        categoryNameById: Map<Int, String>,
    ): SyncManga {
        // Chapters, matched by url.
        val serverChapters = remote.chapters.associateBy { it.url }
        val patches = mutableListOf<ServerSyncApi.ChapterPatch>()
        val clientUrls = client.chapters.mapTo(mutableSetOf()) { it.url }
        val chapters = client.chapters.map { ch ->
            val serverChapter = serverChapters[ch.url] ?: return@map ch
            val server = serverChapter.toSync()
            val result = SyncMerge.chapter(ch, server)
            if (result.read != server.read || result.bookmark != server.bookmark || result.lastPageRead != server.lastPageRead) {
                patches += ServerSyncApi.ChapterPatch(serverChapter.id, result.read, result.bookmark, result.lastPageRead)
            }
            result
        } + remote.chapters.filter { it.url !in clientUrls }.map { it.toSync() }
        api.updateChapters(patches)

        // Categories: the side that changed them since the last sync wins.
        val serverNames = remote.categoryIds.mapNotNull { categoryNameById[it] }
        val names = if (serverHadIt) {
            SyncMerge.categories(client.categories, client.categoriesUpdatedAt, serverNames, lastSyncAt)
        } else {
            client.categories
        }
        val wanted = names.mapNotNullTo(mutableSetOf()) { categoryIdByName[it.trim().lowercase()] }
        // Only the categories the sync knows: the server's "Default" is never touched.
        val linked = remote.categoryIds.filterTo(mutableSetOf()) { it in categoryNameById }
        api.updateMangaCategories(remote.id, wanted - linked, linked - wanted)
        val clientWon = names == client.categories
        val categoriesUpdatedAt = if (clientWon) client.categoriesUpdatedAt else now

        // What Suwayomi has no field for, in the work's meta.
        val serverMerged = remote.metaList(META_MERGED, SyncMergedSource.serializer())
        val mergedSources = SyncMerge.mergedSources(client.mergedSources, serverMerged)
        if (mergedSources != serverMerged) remote.putMetaList(META_MERGED, SyncMergedSource.serializer(), mergedSources)

        val serverTracks = remote.metaList(META_TRACKS, SyncTrack.serializer())
        val tracks = SyncMerge.tracks(client.tracks, serverTracks)
        if (tracks.toSet() != serverTracks.toSet()) remote.putMetaList(META_TRACKS, SyncTrack.serializer(), tracks)

        val serverNote = remote.note()
        val note = if (client.notesUpdatedAt > serverNote.updatedAt) Note(client.notes, client.notesUpdatedAt) else serverNote
        if (note != serverNote) api.setMangaMeta(remote.id, META_NOTES, json.encodeToString(Note.serializer(), note))

        return client.copy(
            categories = names,
            categoriesUpdatedAt = categoriesUpdatedAt,
            chapters = chapters,
            mergedSources = mergedSources,
            tracks = tracks,
            notes = note.text,
            notesUpdatedAt = note.updatedAt,
        )
    }

    /** A work only the server has, as the device will import it. Its cover is the source's, fetched by the app. */
    private fun serverView(remote: RemoteManga, now: Long, categoryNameById: Map<Int, String>): SyncManga {
        val note = remote.note()
        return SyncManga(
            sourceId = remote.sourceId.toLongOrNull() ?: 0L,
            url = remote.url,
            title = remote.title,
            favorite = true,
            categories = remote.categoryIds.mapNotNull { categoryNameById[it] },
            updatedAt = remote.inLibraryAt * 1000,
            categoriesUpdatedAt = now,
            mergedSources = remote.metaList(META_MERGED, SyncMergedSource.serializer()),
            chapters = remote.chapters.map { it.toSync() },
            tracks = remote.metaList(META_TRACKS, SyncTrack.serializer()),
            notes = note.text,
            notesUpdatedAt = note.updatedAt,
        )
    }

    /** The union of the extension repositories; a repository only the device has is created on the server. */
    private suspend fun reconcileRepos(clientRepos: List<String>): List<String> {
        val serverRepos = api.extensionStores()
        val serverBases = serverRepos.mapTo(mutableSetOf(), ::normalizeRepoUrl)
        val result = serverRepos.toMutableList()
        for (repo in clientRepos) {
            val base = normalizeRepoUrl(repo)
            if (base.isBlank() || !serverBases.add(base)) continue
            try {
                api.addExtensionStore("$base/repo.json")
                result += repo
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.w(e) { "Suwayomi could not add the extension repo $base" }
            }
        }
        return result
    }

    /**
     * Installs on the server the extensions the device has and the server offers; returns the ones the server has
     * and the device does not, which the app offers to install (as Yatagarasu reports them).
     */
    private suspend fun reconcileExtensions(clientInstalled: List<SyncExtension>): List<SyncExtension> {
        val serverInstalled = api.installedExtensions()
        val serverPkgs = serverInstalled.mapTo(mutableSetOf()) { it.pkgName }
        val wanted = clientInstalled.map { it.pkgName }.filter { it !in serverPkgs }
        for (ext in api.extensionsNamed(wanted).filter { !it.isInstalled }) {
            try {
                api.installExtension(ext.pkgName)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.w(e) { "Suwayomi could not install ${ext.pkgName}" }
            }
        }
        val clientPkgs = clientInstalled.mapTo(mutableSetOf()) { it.pkgName }
        return serverInstalled.filter { it.pkgName !in clientPkgs }
            .map { SyncExtension(pkgName = it.pkgName, name = it.name, lang = it.lang, versionCode = it.versionCode) }
    }

    override suspend fun health(): SyncServerHealth {
        val result = api.health()
        return SyncServerHealth(
            name = result.name.ifBlank { kind.displayName },
            version = result.version,
            origin = result.baseUrl,
            isFallback = result.origin == ServerOrigin.SECONDARY,
            latencyMs = result.latencyMs,
            details = result.buildType,
        )
    }

    override suspend fun downloadChapterCbz(
        sourceId: Long,
        mangaUrl: String,
        chapterUrl: String,
        acquire: Boolean,
        destFile: UniFile,
    ): Boolean {
        val chapter = api.findChapter(sourceId, mangaUrl, chapterUrl) ?: return false
        if (!chapter.isDownloaded) {
            if (!acquire) return false
            api.enqueueDownload(chapter.id)
            if (!waitUntilDownloaded(chapter.id)) return false
        }
        return api.download("/api/v1/chapter/${chapter.id}/download") { stream, length ->
            save(stream, length, destFile)
        } == true
    }

    private suspend fun waitUntilDownloaded(chapterId: Int): Boolean {
        repeat(ACQUIRE_POLLS) {
            delay(ACQUIRE_POLL_MS)
            if (api.isChapterDownloaded(chapterId)) return true
        }
        return false
    }

    private fun save(stream: InputStream, length: Long, destFile: UniFile): Boolean {
        val written = destFile.openOutputStream().use { out -> stream.copyTo(out) }
        // A server that announced a length and delivered less was cut off.
        if (written <= 0 || (length >= 0 && written != length)) throw IOException("Incomplete archive: $written of $length bytes")
        return true
    }

    /** Suwayomi only makes backups of its own library (Mihon's format, which the app restores); it keeps none of ours. */
    override val canUploadBackups: Boolean = false

    override suspend fun listBackups(): List<RemoteBackupInfo> =
        listOf(RemoteBackupInfo(id = SERVER_BACKUP_ID, name = "Suwayomi", createdAt = clock() / 1000))

    override suspend fun uploadBackup(file: UniFile, filename: String) {
        throw UnsupportedOperationException("Suwayomi does not store backups made by the app")
    }

    override suspend fun downloadBackup(id: String, destFile: UniFile) {
        val url = api.createBackup()
        api.download(url) { stream, _ -> destFile.openOutputStream().use { stream.copyTo(it) } }
            ?: throw IOException("The server did not hand over the backup")
    }

    // region meta and conversions

    @Serializable
    private data class Note(val text: String = "", val updatedAt: Long = 0L)

    private fun RemoteManga.note(): Note =
        meta[META_NOTES]?.let { runCatching { json.decodeFromString(Note.serializer(), it) }.getOrNull() } ?: Note()

    private fun <T> RemoteManga.metaList(key: String, serializer: kotlinx.serialization.KSerializer<T>): List<T> =
        meta[key]?.let { runCatching { json.decodeFromString(ListSerializer(serializer), it) }.getOrNull() }.orEmpty()

    private suspend fun <T> RemoteManga.putMetaList(key: String, serializer: kotlinx.serialization.KSerializer<T>, value: List<T>) {
        api.setMangaMeta(id, key, json.encodeToString(ListSerializer(serializer), value))
    }

    /** The server dates reading by `lastReadAt` (seconds); an untouched chapter is undated, as on the device. */
    private fun RemoteChapter.toSync(): SyncChapter {
        val hasProgress = isRead || isBookmarked || lastPageRead > 0
        return SyncChapter(
            url = url,
            name = name,
            chapterNumber = chapterNumber.toDouble(),
            scanlator = scanlator.orEmpty(),
            read = isRead,
            bookmark = isBookmarked,
            lastPageRead = lastPageRead,
            updatedAt = if (hasProgress) lastReadAt * 1000 else 0L,
        )
    }

    private fun key(sourceId: String, url: String) = "$sourceId|$url"

    /** The server's row for the work, or null when it has none or the lookup failed (the device then keeps it as is). */
    private suspend fun findMangaOrNull(sourceId: Long, url: String) = try {
        api.findManga(sourceId, url)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Logger.w(e) { "Suwayomi lookup of $url failed" }
        null
    }

    // endregion

    companion object {
        const val SERVER_BACKUP_ID = "suwayomi-export"
        const val META_MERGED = "karasu.mergedSources"
        const val META_TRACKS = "karasu.tracks"
        const val META_NOTES = "karasu.notes"
        private const val ACQUIRE_POLLS = 30
        private const val ACQUIRE_POLL_MS = 2_000L
    }
}
