package karasu.domain.sync.interactor

import android.os.Build
import co.touchlab.kermit.Logger
import eu.kanade.tachiyomi.data.database.models.Category
import eu.kanade.tachiyomi.data.database.models.Track
import eu.kanade.tachiyomi.data.database.models.create
import eu.kanade.tachiyomi.data.track.TrackManager
import eu.kanade.tachiyomi.data.track.TrackPreferences
import eu.kanade.tachiyomi.domain.manga.models.Manga
import eu.kanade.tachiyomi.extension.ExtensionManager
import karasu.data.manga.MangaNotes
import karasu.domain.category.interactor.GetCategories
import karasu.domain.category.interactor.InsertCategories
import karasu.domain.category.interactor.SetMangaCategories
import karasu.domain.chapter.interactor.GetChapter
import karasu.domain.chapter.interactor.UpdateChapter
import karasu.domain.chapter.models.ChapterUpdate
import karasu.domain.extension.repo.interactor.CreateExtensionRepo
import karasu.domain.extension.repo.interactor.GetExtensionRepo
import karasu.domain.extension.repo.normalizeRepoUrl
import karasu.domain.manga.interactor.GetLibraryManga
import karasu.domain.manga.interactor.GetManga
import karasu.domain.manga.interactor.InsertManga
import karasu.domain.manga.interactor.UpdateManga
import karasu.domain.manga.merged.interactor.MergedSources
import karasu.domain.manga.models.MangaUpdate
import karasu.domain.operations.LocalOp
import karasu.domain.operations.OpEntity
import karasu.domain.operations.OperationLog
import karasu.domain.operations.SyncOrigin
import karasu.domain.sync.SyncServer
import karasu.domain.sync.models.PlannedRemoval
import karasu.domain.sync.models.RemovalKind
import karasu.domain.sync.models.RemovalSide
import karasu.domain.sync.models.SyncCategory
import karasu.domain.sync.models.SyncChapter
import karasu.domain.sync.models.SyncExtension
import karasu.domain.sync.models.SyncManga
import karasu.domain.sync.models.SyncMangaKey
import karasu.domain.sync.models.SyncMergedSource
import karasu.domain.sync.models.SyncPayload
import karasu.domain.sync.models.SyncTrack
import karasu.domain.sync.models.SyncTrackerAccount
import karasu.domain.track.interactor.GetTrack
import karasu.domain.track.interactor.InsertTrack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

/**
 * Bidirectional library sync with a [SyncServer], the same for every server.
 *
 * 1. Builds this device's side of the library as a [SyncPayload]: favorites, categories, chapter read/bookmark/page
 *    state, merged sources, tracking, notes, extension repos and installed extensions, and the works taken out of the
 *    library since the last sync. Changes are dated by when the user made them ([OperationLog]).
 * 2. Sends it to [SyncServer.reconcile] and gets the reconciled library back.
 * 3. Applies it: new categories and works, newer chapter state (marking unread included), category links, merged
 *    sources, tracking, notes, extension repos, and works removed on the server.
 *
 * Nothing is removed without approval while "Confirm removals" is on: a removal found by the run is held (left as
 * it is, and found again on the next run) and returned in [Summary.heldRemovals] for the user to answer.
 */
class SyncLibrary(
    private val getLibraryManga: GetLibraryManga,
    private val getManga: GetManga,
    private val insertManga: InsertManga,
    private val updateManga: UpdateManga,
    private val getCategories: GetCategories,
    private val insertCategories: InsertCategories,
    private val setMangaCategories: SetMangaCategories,
    private val getChapter: GetChapter,
    private val updateChapter: UpdateChapter,
    private val mergedSources: MergedSources,
    private val getExtensionRepo: GetExtensionRepo,
    private val createExtensionRepo: CreateExtensionRepo,
    private val extensionManager: ExtensionManager,
    private val getTrack: GetTrack,
    private val insertTrack: InsertTrack,
    private val trackManager: TrackManager,
    private val trackPreferences: TrackPreferences,
    private val mangaNotes: MangaNotes,
    private val operations: OperationLog,
) {

    data class Summary(
        val mangaAdded: Int = 0,
        val mangaRemoved: Int = 0,
        val chaptersUpdated: Int = 0,
        val categoryLinksUpdated: Int = 0,
        val mergedAdded: Int = 0,
        val reposAdded: Int = 0,
        val missingExtensions: Int = 0,
        val totalLibraryManga: Int = 0,
        /** Removals found and not done, waiting for the user (see `RemovalConfirmation`). */
        val heldRemovals: List<PlannedRemoval> = emptyList(),
    ) {
        val isIdle: Boolean
            get() = mangaAdded == 0 && mangaRemoved == 0 && chaptersUpdated == 0 && categoryLinksUpdated == 0 &&
                mergedAdded == 0 && reposAdded == 0
    }

    /**
     * Runs one sync with [server]. [approvedRemovals] is what may be removed: `null` lets every removal through
     * (confirmation off), a set only the removals with those keys.
     */
    suspend fun await(server: SyncServer, approvedRemovals: Set<String>?): Summary {
        if (!server.settings.isUsable()) return Summary()
        // What the sync writes is the other side's change arriving, not something the user did here.
        return withContext(SyncOrigin()) { Run(server, approvedRemovals).run() }
    }

    private inner class Run(private val server: SyncServer, private val approved: Set<String>?) {
        private val state = server.settings.state
        private val held = mutableListOf<PlannedRemoval>()

        // The operation log read once per run: the last change of each chapter and of each work's categories.
        private val userOps = operations.all().filterNot { it.fromSync }
        private val progressTs = userOps.latestBy(OpEntity.PROGRESS) { it.chapterId }
        private val categoryLinkTs = userOps.latestBy(OpEntity.CATEGORY_LINK) { it.mangaId }

        private fun List<LocalOp>.latestBy(entity: String, id: (LocalOp) -> Long?): Map<Long, Long> =
            filter { it.entity == entity }
                .mapNotNull { op -> id(op)?.let { it to op.ts } }
                .groupBy({ it.first }, { it.second })
                .mapValues { (_, times) -> times.max() }

        /**
         * When the chapter's reading state last changed here: the user's last change on record, or, for a chapter read
         * before the log existed, the best guess the chapter row has. 0 for an untouched chapter, so a fresh chapter
         * list never overrides progress recorded elsewhere.
         */
        private fun chapterTimestamp(id: Long?, read: Boolean, bookmark: Boolean, page: Int, dateFetch: Long, dateUpload: Long): Long {
            id?.let { progressTs[it] }?.let { return it }
            val hasProgress = read || bookmark || page > 0
            return if (hasProgress) maxOf(dateFetch, dateUpload) else 0L
        }

        private fun allowRemoval(kind: RemovalKind, side: RemovalSide, key: String, label: String): Boolean {
            if (approved == null || key in approved) return true
            held += PlannedRemoval(kind, side, key, label)
            return false
        }

        suspend fun run(): Summary {
            val library = getLibraryManga.await()
            val categories = getCategories.await()
            val categoryById = categories.associateBy { it.id }

            // A manga in several categories is one row per category.
            val grouped = library.groupBy { it.manga.id!! }
            val localKeys = mutableSetOf<String>()
            val localCategoryIds = mutableMapOf<Long, Set<Long>>()
            val sentChapterTs = mutableMapOf<Long, Long>()
            val sentCategoriesTs = mutableMapOf<Long, Long>()
            val syncMangas = mutableListOf<SyncManga>()

            for ((mangaId, entries) in grouped) {
                val manga = entries.first().manga
                localKeys += naturalKey(manga.source, manga.url)

                val mangaCategories = entries.mapNotNull { categoryById[it.category] }.filter { (it.id ?: 0) > 0 }
                localCategoryIds[mangaId] = mangaCategories.mapNotNullTo(mutableSetOf()) { it.id?.toLong() }
                val categoriesTs = categoryLinkTs[mangaId] ?: 0L
                sentCategoriesTs[mangaId] = categoriesTs

                val merges = mergedSources.await(mangaId).map {
                    SyncMergedSource(sourceId = it.source, url = it.url, priority = it.priority, updatesEnabled = it.updatesEnabled)
                }
                val chapters = getChapter.awaitAllRaw(mangaId, filterScanlators = false).map { ch ->
                    val ts = chapterTimestamp(ch.id, ch.read, ch.bookmark, ch.last_page_read, ch.date_fetch, ch.date_upload)
                    sentChapterTs[ch.id!!] = ts
                    SyncChapter(
                        url = ch.url,
                        name = ch.name,
                        chapterNumber = ch.chapter_number.toDouble(),
                        scanlator = ch.scanlator.orEmpty(),
                        read = ch.read,
                        bookmark = ch.bookmark,
                        lastPageRead = ch.last_page_read,
                        updatedAt = ts,
                    )
                }
                val tracks = getTrack.awaitAllByMangaId(mangaId).map { tr ->
                    SyncTrack(
                        trackerId = tr.sync_id.toInt(),
                        remoteId = tr.media_id,
                        libraryId = tr.library_id ?: 0L,
                        title = tr.title,
                        lastChapterRead = tr.last_chapter_read.toDouble(),
                        totalChapters = tr.total_chapters.toInt(),
                        score = tr.score.toDouble(),
                        status = tr.status,
                        trackingUrl = tr.tracking_url,
                        startedReadingDate = tr.started_reading_date,
                        finishedReadingDate = tr.finished_reading_date,
                        updatedAt = manga.last_update,
                    )
                }
                val note = mangaNotes.get(mangaId)
                syncMangas += SyncManga(
                    sourceId = manga.source,
                    url = manga.url,
                    title = manga.title,
                    thumbnailUrl = manga.thumbnail_url.orEmpty(),
                    favorite = manga.favorite,
                    categories = mangaCategories.map { it.name }.distinct(),
                    updatedAt = manga.date_added,
                    categoriesUpdatedAt = categoriesTs,
                    mergedSources = merges,
                    chapters = chapters,
                    tracks = tracks,
                    notes = note.text,
                    notesUpdatedAt = note.updatedAt,
                )
            }

            // Works taken out of the library here since the last sync.
            val previousKeys = state.syncedMangaKeys().get()
            val keptOnServer = state.keptOnServerKeys().get() - localKeys // added again here: a normal work again
            val newlyKept = mutableSetOf<String>()
            val heldLocalRemovals = mutableSetOf<String>()
            val deletedKeys = mutableListOf<SyncMangaKey>()
            for (key in previousKeys - localKeys - keptOnServer) {
                val parsed = parseKey(key) ?: continue
                when {
                    !state.pushLibraryRemovals().get() -> newlyKept += key
                    allowRemoval(RemovalKind.LIBRARY_WORK, RemovalSide.SERVER, "library:server:$key", titleOf(parsed)) ->
                        deletedKeys += parsed
                    else -> heldLocalRemovals += key
                }
            }
            val notImported = keptOnServer + newlyKept + heldLocalRemovals

            val localRepos = getExtensionRepo.getAll()
            val installedExts = extensionManager.installedExtensionsFlow.value.map {
                SyncExtension(pkgName = it.pkgName, name = it.name, lang = it.lang, versionCode = it.versionCode)
            }
            val sendTokens = server.settings.syncTrackerTokens().get()
            val logged = trackManager.services.filter { it.isLogged }
            // Remembers accounts that were already here, so logging out later is never undone by a restore.
            trackPreferences.everLoggedTrackers().let { it.set(it.get() + logged.map { svc -> svc.id.toString() }) }
            val nowMs = System.currentTimeMillis()
            val loggedTrackers = logged.map { svc ->
                SyncTrackerAccount(
                    trackerId = svc.id.toInt(),
                    name = svc::class.simpleName.orEmpty(),
                    username = svc.getUsername(),
                    // The server is usually plain http on the LAN: never the password, the token only on opt-in.
                    password = "",
                    token = if (sendTokens) trackPreferences.trackToken(svc).get() else "",
                    authExpired = trackPreferences.trackAuthExpired(svc).get(),
                    updatedAt = nowMs,
                )
            }

            val payload = SyncPayload(
                deviceId = "${Build.MANUFACTURER}-${Build.MODEL}",
                lastSyncAt = state.lastServerSyncAt().get(),
                categories = categories.filter { (it.id ?: 0) > 0 }
                    .map { SyncCategory(name = it.name, order = it.order, flags = it.flags.toLong()) },
                mangas = syncMangas,
                deletedMangaKeys = deletedKeys,
                extensionRepos = localRepos.map { it.baseUrl },
                installedExtensions = installedExts,
                trackerAccounts = loggedTrackers,
            )

            val merged = server.reconcile(payload)

            // 1. New categories.
            val catByName = categories.associateBy { it.name.trim().lowercase() }.toMutableMap()
            var categoriesChanged = false
            for (remoteCat in merged.categories) {
                val name = remoteCat.name.trim()
                if (name.isBlank() || name.lowercase() in catByName) continue
                try {
                    val created = Category.create(name).apply {
                        order = remoteCat.order
                        flags = remoteCat.flags.toInt()
                    }
                    insertCategories.awaitOne(created)
                    categoriesChanged = true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Logger.w(e) { "Failed to create synced category $name" }
                }
            }
            val refreshedCatByName = if (categoriesChanged) {
                getCategories.await().associateBy { it.name.trim().lowercase() }
            } else {
                catByName
            }
            val categoryNameById = refreshedCatByName.values.associate { (it.id ?: 0).toLong() to it.name }

            // 2. Works: new ones, then each work's state.
            var mangaAdded = 0
            var chaptersUpdated = 0
            var linksUpdated = 0
            var mergedAdded = 0
            val localMangaByKey = grouped.values.associate { list ->
                val m = list.first().manga
                naturalKey(m.source, m.url) to m
            }.toMutableMap()
            val remoteKeys = mutableSetOf<String>()

            for (remoteManga in merged.mangas) {
                if (!remoteManga.favorite) continue
                val key = naturalKey(remoteManga.sourceId, remoteManga.url)
                if (key in notImported && key !in localKeys) continue
                remoteKeys += key

                var localManga = localMangaByKey[key]
                if (localManga == null) {
                    localManga = importManga(remoteManga) ?: continue
                    localMangaByKey[key] = localManga
                    mangaAdded++
                } else if (localManga.thumbnail_url.isNullOrBlank() && remoteManga.thumbnailUrl.isNotBlank()) {
                    val id = localManga.id
                    if (id != null) {
                        updateManga.await(MangaUpdate(id = id, thumbnailUrl = remoteManga.thumbnailUrl))
                        localManga.thumbnail_url = remoteManga.thumbnailUrl
                    }
                }

                val mangaId = localManga.id ?: continue

                if (remoteManga.notesUpdatedAt > mangaNotes.get(mangaId).updatedAt) {
                    mangaNotes.set(mangaId, remoteManga.notes, remoteManga.notesUpdatedAt)
                }

                if (applyCategories(key, localManga, mangaId, remoteManga, localCategoryIds[mangaId].orEmpty(), sentCategoriesTs[mangaId] ?: 0L, refreshedCatByName, categoryNameById)) {
                    linksUpdated++
                }

                chaptersUpdated += applyChapters(mangaId, remoteManga, sentChapterTs)

                for (ms in remoteManga.mergedSources) {
                    if (mergedSources.addAtEnd(mangaId, ms.sourceId, ms.url, localManga.source)) mergedAdded++
                }

                applyTracks(mangaId, localManga, remoteManga)
            }

            // 3. Works the server no longer has, that both sides had at the last sync.
            var mangaRemoved = 0
            val notApplied = mutableSetOf<String>()
            val remotelyDeleted = (previousKeys intersect localKeys) - remoteKeys
            for (delKey in remotelyDeleted) {
                val localManga = localMangaByKey[delKey] ?: continue
                val mangaId = localManga.id ?: continue
                when {
                    !state.applyLibraryRemovals().get() -> notApplied += delKey
                    allowRemoval(RemovalKind.LIBRARY_WORK, RemovalSide.THIS_DEVICE, "library:device:$delKey", localManga.title) -> {
                        updateManga.await(MangaUpdate(id = mangaId, favorite = false))
                        mangaRemoved++
                    }
                    // Held: still a work of both sides for the next run, which finds the same removal again.
                    else -> Unit
                }
            }

            // 4. Extension repositories the server has and this device does not.
            var reposAdded = 0
            val existingRepos = localRepos.mapTo(mutableSetOf()) { normalizeRepoUrl(it.baseUrl) }
            for (repoUrl in merged.extensionRepos) {
                val normalized = repoUrl.trimEnd('/')
                if (normalized.isBlank() || normalizeRepoUrl(normalized) in existingRepos) continue
                try {
                    if (createExtensionRepo.await(normalized) is CreateExtensionRepo.Result.Success) {
                        reposAdded++
                        existingRepos += normalizeRepoUrl(normalized)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Logger.w(e) { "Failed to add synced extension repo $normalized" }
                }
            }

            // 5. Tracker accounts, only on opt-in and only for trackers never logged in here.
            val everLogged = trackPreferences.everLoggedTrackers().get()
            for (acc in merged.trackerAccounts) {
                if (acc.authExpired) continue
                if (acc.token.isBlank() && acc.username.isBlank()) continue
                val service = trackManager.getService(acc.trackerId.toLong()) ?: continue
                if (!canRestoreTracker(sendTokens, everLogged, service.isLogged, service.id)) continue
                if (acc.username.isNotBlank()) trackPreferences.trackUsername(service).set(acc.username)
                if (acc.token.isNotBlank()) trackPreferences.trackToken(service).set(acc.token)
                trackPreferences.trackAuthExpired(service).set(false)
            }

            // 6. Extensions the other side has: shown in the settings, installed only when the user asks.
            val missingLabels = merged.missingExtensions.mapNotNull { ext ->
                val displayName = ext.name.ifBlank { ext.pkgName }.trim()
                when {
                    displayName.isBlank() -> null
                    ext.lang.isBlank() -> displayName
                    else -> "$displayName (${ext.lang})"
                }
            }.toSet()
            state.missingExtensions().set(missingLabels)
            state.missingExtensionPkgs().set(merged.missingExtensions.map { it.pkgName }.filter { it.isNotBlank() }.toSet())

            val finalKeys = (localKeys - remotelyDeleted) + remoteKeys + heldLocalRemovals +
                (remotelyDeleted - notApplied).filter { key -> held.any { it.key == "library:device:$key" } }
            state.syncedMangaKeys().set(finalKeys)
            state.keptOnServerKeys().set(keptOnServer + newlyKept)
            state.lastServerSyncAt().set(merged.serverTime.takeIf { it > 0 } ?: System.currentTimeMillis())
            operations.prune() // a month back is more than any conflict can reach

            return Summary(
                mangaAdded = mangaAdded,
                mangaRemoved = mangaRemoved,
                chaptersUpdated = chaptersUpdated,
                categoryLinksUpdated = linksUpdated,
                mergedAdded = mergedAdded,
                reposAdded = reposAdded,
                missingExtensions = missingLabels.size,
                totalLibraryManga = finalKeys.size,
                heldRemovals = held.toList(),
            )
        }

        private suspend fun titleOf(key: SyncMangaKey): String =
            runCatching { getManga.awaitByUrlAndSource(key.url, key.sourceId)?.title }.getOrNull()?.takeIf { it.isNotBlank() }
                ?: key.url

        /** A work the server has and this library does not: favourited if the row exists, created otherwise. */
        private suspend fun importManga(remote: SyncManga): Manga? {
            val now = System.currentTimeMillis()
            val existing = getManga.awaitByUrlAndSource(remote.url, remote.sourceId)
            if (existing != null) {
                val id = existing.id ?: return null
                val newThumb = remote.thumbnailUrl.takeIf { existing.thumbnail_url.isNullOrBlank() && it.isNotBlank() }
                updateManga.await(
                    MangaUpdate(
                        id = id,
                        favorite = if (!existing.favorite) true else null,
                        dateAdded = if (!existing.favorite) now else null,
                        thumbnailUrl = newThumb,
                    ),
                )
                if (newThumb != null) existing.thumbnail_url = newThumb
                existing.favorite = true
                return existing
            }
            val created = Manga.create(remote.url, remote.title.ifBlank { remote.url }, remote.sourceId).apply {
                favorite = true
                date_added = now
                thumbnail_url = remote.thumbnailUrl.takeIf { it.isNotBlank() }
            }
            val insertedId = insertManga.await(created) ?: return null
            created.id = insertedId
            return created
        }

        /**
         * The newer category list wins. A server that does not date the list ([SyncManga.categoriesUpdatedAt] 0)
         * only adds a non-empty one, as before. Taking a work out of a category asks first.
         */
        private suspend fun applyCategories(
            key: String,
            manga: Manga,
            mangaId: Long,
            remote: SyncManga,
            localIds: Set<Long>,
            sentTs: Long,
            catByName: Map<String, Category>,
            nameById: Map<Long, String>,
        ): Boolean {
            if (remote.categoriesUpdatedAt == 0L && remote.categories.isEmpty()) return false
            if (remote.categoriesUpdatedAt in 1..sentTs) return false // this side's list is the newer one
            val wanted = remote.categories.mapNotNullTo(mutableSetOf()) { catByName[it.trim().lowercase()]?.id?.toLong() }
            if (remote.categories.isNotEmpty() && wanted.isEmpty()) return false
            val kept = (localIds - wanted).filterTo(mutableSetOf()) { id ->
                val name = nameById[id].orEmpty()
                !allowRemoval(RemovalKind.CATEGORY_LINK, RemovalSide.THIS_DEVICE, "category_link:$key|${name.lowercase()}", "${manga.title} · $name")
            }
            val final = wanted + kept
            if (final == localIds) return false
            setMangaCategories.await(mangaId, final.toList())
            return true
        }

        /**
         * The newer chapter state wins, marking unread included. When the server's is not newer, read and bookmark
         * are kept if either side has them and the furthest page is kept, so nothing read is lost.
         */
        private suspend fun applyChapters(mangaId: Long, remote: SyncManga, sentTs: Map<Long, Long>): Int {
            if (remote.chapters.isEmpty()) return 0
            val remoteByUrl = remote.chapters.associateBy { it.url }
            val updates = getChapter.awaitAllRaw(mangaId, filterScanlators = false).mapNotNull { ch ->
                val remoteCh = remoteByUrl[ch.url] ?: return@mapNotNull null
                val localTs = sentTs[ch.id] ?: chapterTimestamp(ch.id, ch.read, ch.bookmark, ch.last_page_read, ch.date_fetch, ch.date_upload)
                val target = mergeChapter(ch.read, ch.bookmark, ch.last_page_read, localTs, remoteCh)
                if (target == Triple(ch.read, ch.bookmark, ch.last_page_read)) return@mapNotNull null
                ChapterUpdate(id = ch.id!!, read = target.first, bookmark = target.second, lastPageRead = target.third.toLong())
            }
            if (updates.isNotEmpty()) updateChapter.awaitAll(updates)
            return updates.size
        }

        private suspend fun applyTracks(mangaId: Long, localManga: Manga, remoteManga: SyncManga) {
            if (remoteManga.tracks.isEmpty()) return
            val localTracks = getTrack.awaitAllByMangaId(mangaId)
            for (remoteTrack in remoteManga.tracks) {
                if (remoteTrack.trackerId <= 0 || remoteTrack.remoteId <= 0L) continue
                val existingTrack = localTrackFor(localTracks, remoteTrack)
                try {
                    if (existingTrack == null) {
                        val createdTrack = Track.create(remoteTrack.trackerId.toLong()).apply {
                            manga_id = mangaId
                            media_id = remoteTrack.remoteId
                            library_id = remoteTrack.libraryId.takeIf { it > 0L }
                            title = remoteTrack.title.ifBlank { remoteManga.title.ifBlank { localManga.title } }
                            last_chapter_read = remoteTrack.lastChapterRead.toFloat()
                            total_chapters = remoteTrack.totalChapters.toLong()
                            score = remoteTrack.score.toFloat()
                            status = remoteTrack.status
                            tracking_url = remoteTrack.trackingUrl
                            started_reading_date = remoteTrack.startedReadingDate
                            finished_reading_date = remoteTrack.finishedReadingDate
                        }
                        insertTrack.await(createdTrack)
                    } else if (advancesTrack(existingTrack, remoteTrack)) {
                        existingTrack.last_chapter_read = remoteTrack.lastChapterRead.toFloat()
                        if (remoteTrack.totalChapters > 0) {
                            existingTrack.total_chapters = maxOf(existingTrack.total_chapters, remoteTrack.totalChapters.toLong())
                        }
                        if (remoteTrack.score > 0.0) existingTrack.score = remoteTrack.score.toFloat()
                        if (remoteTrack.status > 0) existingTrack.status = remoteTrack.status
                        if (remoteTrack.trackingUrl.isNotBlank() && existingTrack.tracking_url.isBlank()) {
                            existingTrack.tracking_url = remoteTrack.trackingUrl
                        }
                        if (remoteTrack.startedReadingDate > 0L && existingTrack.started_reading_date == 0L) {
                            existingTrack.started_reading_date = remoteTrack.startedReadingDate
                        }
                        if (remoteTrack.finishedReadingDate > 0L && existingTrack.finished_reading_date == 0L) {
                            existingTrack.finished_reading_date = remoteTrack.finishedReadingDate
                        }
                        insertTrack.await(existingTrack)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Logger.w(e) { "Failed to apply synced track ${remoteTrack.trackerId}/${remoteTrack.remoteId}" }
                }
            }
        }
    }

    companion object {
        /** Unique per (manga, tracker): matching on media_id too would let the insert replace the local link. */
        internal fun localTrackFor(local: List<Track>, remote: SyncTrack) =
            local.firstOrNull { it.sync_id.toInt() == remote.trackerId }

        /** A local link to a different media wins: the server's progress is about another entry. */
        internal fun advancesTrack(local: Track, remote: SyncTrack) =
            local.media_id == remote.remoteId && remote.lastChapterRead.toFloat() > local.last_chapter_read

        internal fun canRestoreTracker(optIn: Boolean, everLogged: Set<String>, isLogged: Boolean, trackerId: Long) =
            optIn && !isLogged && trackerId.toString() !in everLogged

        /**
         * The chapter state to keep, as (read, bookmark, page): the server's when it is newer than this side's change
         * ([localTs]), otherwise the union (read or bookmarked on either side, the furthest page).
         */
        internal fun mergeChapter(read: Boolean, bookmark: Boolean, page: Int, localTs: Long, remote: SyncChapter): Triple<Boolean, Boolean, Int> =
            if (remote.updatedAt > localTs) {
                Triple(remote.read, remote.bookmark, remote.lastPageRead)
            } else {
                Triple(read || remote.read, bookmark || remote.bookmark, maxOf(page, remote.lastPageRead))
            }

        fun naturalKey(sourceId: Long, url: String) = "$sourceId|$url"

        fun parseKey(raw: String): SyncMangaKey? {
            val idx = raw.indexOf('|')
            if (idx <= 0) return null
            val sid = raw.substring(0, idx).toLongOrNull() ?: return null
            return SyncMangaKey(sid, raw.substring(idx + 1))
        }
    }
}
