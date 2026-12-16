package karasu.domain.sync

import karasu.domain.sync.models.SyncChapter
import karasu.domain.sync.models.SyncMergedSource
import karasu.domain.sync.models.SyncTrack

/**
 * The reconcile rules of the sync servers, for a server that does not reconcile by itself (Suwayomi). They are the
 * rules Yatagarasu applies on its side (`docs/yatagarasu-companion.md`), so both servers end in the same place.
 */
object SyncMerge {

    /**
     * One chapter. When both sides dated their change, the newer one wins (marking unread included). When either
     * did not (0: untouched, or changed somewhere that keeps no date), nothing read is lost: read and bookmark win
     * and the furthest page is kept.
     */
    fun chapter(client: SyncChapter, server: SyncChapter): SyncChapter = when {
        client.updatedAt > 0 && server.updatedAt > 0 && client.updatedAt != server.updatedAt ->
            if (client.updatedAt > server.updatedAt) client else server
        else -> client.copy(
            read = client.read || server.read,
            bookmark = client.bookmark || server.bookmark,
            lastPageRead = maxOf(client.lastPageRead, server.lastPageRead),
            updatedAt = maxOf(client.updatedAt, server.updatedAt),
        )
    }

    /** Merged sources are only ever added: the union, this side's order first. */
    fun mergedSources(client: List<SyncMergedSource>, server: List<SyncMergedSource>): List<SyncMergedSource> {
        val seen = client.mapTo(mutableSetOf()) { it.sourceId to it.url }
        return client + server.filter { seen.add(it.sourceId to it.url) }
    }

    /** One link per tracker; the one that read further wins. */
    fun tracks(client: List<SyncTrack>, server: List<SyncTrack>): List<SyncTrack> =
        (client + server).groupBy { it.trackerId }.values.map { links -> links.maxBy { it.lastChapterRead } }

    /**
     * The category names of a work. The side that changed them since the last sync wins; on the first sync (or
     * when this side does not know) nothing is taken away: the union.
     */
    fun categories(client: List<String>, clientChangedAt: Long, server: List<String>, lastSyncAt: Long): List<String> = when {
        lastSyncAt <= 0L -> union(client, server)
        clientChangedAt > lastSyncAt -> client
        else -> server
    }

    private fun union(a: List<String>, b: List<String>): List<String> {
        val seen = a.mapTo(mutableSetOf()) { it.trim().lowercase() }
        return a + b.filter { seen.add(it.trim().lowercase()) }
    }
}
