package karasu.domain.sync.models

import kotlinx.serialization.Serializable

/*
 * The library as every sync server sees it. The app sends its side as a [SyncPayload] and gets the
 * reconciled one back, whichever server answers: Yatagarasu merges on its side
 * (`POST /api/sync/reconcile`), Suwayomi is merged by the app against its GraphQL API.
 */

@Serializable
data class SyncCategory(
    val name: String,
    val order: Int = 0,
    val flags: Long = 0L,
)

@Serializable
data class SyncMergedSource(
    val sourceId: Long,
    val url: String,
    val priority: Int = 0,
    val updatesEnabled: Boolean = true,
)

@Serializable
data class SyncChapter(
    val url: String,
    val name: String = "",
    val chapterNumber: Double = 0.0,
    val scanlator: String = "",
    val read: Boolean = false,
    val bookmark: Boolean = false,
    val lastPageRead: Int = 0,
    val updatedAt: Long = 0L,
)

@Serializable
data class SyncMangaKey(
    val sourceId: Long,
    val url: String,
)

@Serializable
data class SyncTrack(
    val trackerId: Int,
    val remoteId: Long,
    val libraryId: Long = 0L,
    val title: String = "",
    val lastChapterRead: Double = 0.0,
    val totalChapters: Int = 0,
    val score: Double = 0.0,
    val status: Int = 0,
    val trackingUrl: String = "",
    val startedReadingDate: Long = 0L,
    val finishedReadingDate: Long = 0L,
    val updatedAt: Long = 0L,
)

@Serializable
data class SyncTrackerAccount(
    val trackerId: Int,
    val name: String = "",
    val username: String = "",
    val password: String = "",
    val token: String = "",
    val authExpired: Boolean = false,
    val updatedAt: Long = 0L,
)

@Serializable
data class SyncManga(
    val sourceId: Long,
    val url: String,
    val title: String = "",
    val thumbnailUrl: String = "",
    val favorite: Boolean = true,
    val categories: List<String> = emptyList(),
    /** When the work was added to the library (a removal newer than this wins over it). */
    val updatedAt: Long = 0L,
    /**
     * When its categories were last changed on the side that sent it; 0 when unknown. The newer list wins, an
     * empty one included. A server that does not know the field leaves it out and the app keeps a non-empty list.
     */
    val categoriesUpdatedAt: Long = 0L,
    val mergedSources: List<SyncMergedSource> = emptyList(),
    val chapters: List<SyncChapter> = emptyList(),
    val tracks: List<SyncTrack> = emptyList(),
    /** The user's personal notes; the newer [notesUpdatedAt] wins, a blank one included. */
    val notes: String = "",
    val notesUpdatedAt: Long = 0L,
)

@Serializable
data class SyncExtension(
    val pkgName: String,
    val name: String = "",
    val lang: String = "",
    val versionCode: Long = 0L,
)

@Serializable
data class SyncPayload(
    val deviceId: String = "",
    val lastSyncAt: Long = 0L,
    val serverTime: Long = 0L,
    val categories: List<SyncCategory> = emptyList(),
    val mangas: List<SyncManga> = emptyList(),
    val deletedMangaKeys: List<SyncMangaKey> = emptyList(),
    val extensionRepos: List<String> = emptyList(),
    val installedExtensions: List<SyncExtension> = emptyList(),
    val missingExtensions: List<SyncExtension> = emptyList(),
    val trackerAccounts: List<SyncTrackerAccount> = emptyList(),
)

@Serializable
data class RemoteBackupInfo(
    val id: String,
    val name: String = "",
    val size: Long = 0L,
    val createdAt: Long = 0L,
)

/** What kind of thing a sync would remove. */
enum class RemovalKind {
    /** A work taken out of the library. */
    LIBRARY_WORK,

    /** A work taken out of a category. */
    CATEGORY_LINK,
}

/** Where the removal would happen: on this device (a sync being received) or on the server (a sync being sent). */
enum class RemovalSide { THIS_DEVICE, SERVER }

/**
 * A removal the sync found and did not do because the user has not approved it yet. [key] identifies the thing
 * stably, so an approval given for this list lets exactly these removals through on the next run and nothing else.
 * [label] is what the confirmation shows, in plain words.
 */
@Serializable
data class PlannedRemoval(
    val kind: RemovalKind,
    val side: RemovalSide,
    val key: String,
    val label: String,
)

/** The removals of one kind on one side, with a few of their labels, for the confirmation to show. */
data class RemovalGroup(
    val side: RemovalSide,
    val kind: RemovalKind,
    val count: Int,
    val examples: List<String>,
)

/** Groups [removals] by side and kind, this device first, keeping at most [examples] labels of each group. */
fun groupRemovals(removals: List<PlannedRemoval>, examples: Int = 3): List<RemovalGroup> =
    removals.groupBy { it.side to it.kind }
        .map { (group, list) -> RemovalGroup(group.first, group.second, list.size, list.take(examples).map { it.label }) }
        .sortedWith(compareBy({ it.side.ordinal }, { it.kind.ordinal }))
