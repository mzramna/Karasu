package karasu.data.sync

import co.touchlab.kermit.Logger
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.database.models.Chapter
import eu.kanade.tachiyomi.domain.manga.models.Manga
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipInputStream
import karasu.domain.sync.SyncServer
import karasu.domain.sync.SyncServerKind
import karasu.domain.sync.SyncServers
import kotlinx.coroutines.CancellationException

/**
 * Copies a chapter a sync server (Yatagarasu or Suwayomi) already has instead of fetching it from the source.
 *
 * This is an optimisation that must never be a failure mode: every problem — server off, address
 * wrong, chapter not there, a transfer cut short — comes back as `false` and the caller downloads
 * from the source exactly as it would have without this. Only cancellation is rethrown.
 */
class ServerChapterDownloader(
    private val servers: SyncServers,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    /** When each server last failed: skipped for a moment, so a chapter queue does not pay its timeout every time. */
    private val failedAt = mutableMapOf<SyncServerKind, Long>()

    /** The servers a download should ask first: in use, with "prefer the server's copy" on, and not failing just now. */
    private fun candidates(): List<SyncServer> = servers.configured().filter { server ->
        server.settings.preferServerDownloads().get() &&
            clock() - (synchronized(failedAt) { failedAt[server.kind] } ?: 0L) > FAILURE_BACKOFF_MS
    }

    fun isActive(): Boolean = candidates().isNotEmpty()

    /**
     * Tries to put the chapter into [mangaDir] under [dirName], in the layout the user chose:
     * a `.cbz` file, or a folder of page images. Each server is asked in turn.
     *
     * @return true when the chapter is on disk and complete, false when the caller must download it.
     */
    suspend fun tryFetch(manga: Manga, chapter: Chapter, mangaDir: UniFile, dirName: String, asCbz: Boolean): Boolean {
        for (server in candidates()) {
            val tmp = mangaDir.createFile("$dirName.cbz$TMP_SUFFIX") ?: return false
            var done = false
            try {
                val fetched = server.downloadChapterCbz(
                    sourceId = manga.source,
                    mangaUrl = manga.url,
                    chapterUrl = chapter.url,
                    acquire = server.settings.acquireViaServer().get(),
                    destFile = tmp,
                )
                if (fetched) {
                    done = if (asCbz) {
                        mangaDir.findFile("$dirName.cbz")?.delete()
                        tmp.renameTo("$dirName.cbz")
                    } else {
                        tmp.openInputStream().use { saveAsFolder(it, mangaDir, dirName) }
                    }
                    if (done) {
                        Logger.i { "Copied ${chapter.url} from ${server.kind.displayName}" }
                        return true
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                synchronized(failedAt) { failedAt[server.kind] = clock() }
                Logger.i(e) { "${server.kind.displayName} download of ${chapter.url} failed" }
            } finally {
                if (!done || !asCbz) tmp.delete()
            }
        }
        return false
    }

    /** "Save as CBZ" off: unpack the archive into a page folder, the layout the downloader itself makes. */
    private fun saveAsFolder(stream: InputStream, mangaDir: UniFile, dirName: String): Boolean {
        val tmp = mangaDir.createDirectory("$dirName$TMP_SUFFIX") ?: throw IOException("Could not create $dirName")
        var complete = false
        try {
            var pages = 0
            ZipInputStream(stream).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (entry.isDirectory) continue
                    // Flattened: the downloader's own folders have no subdirectories, and an entry
                    // name is untrusted input that must not be able to climb out of the folder.
                    val name = entry.name.substringAfterLast('/').substringAfterLast('\\')
                    if (name.isBlank() || name == "." || name == "..") continue
                    val file = tmp.createFile(name) ?: throw IOException("Could not create $name")
                    file.openOutputStream().use { out -> zip.copyTo(out) }
                    pages++
                }
            }
            if (pages == 0) throw IOException("Empty archive")
            complete = tmp.renameTo(dirName)
            return complete
        } finally {
            if (!complete) tmp.delete()
        }
    }

    private companion object {
        const val FAILURE_BACKOFF_MS = 30_000L

        /** Same suffix the downloader uses for unfinished work, so a crash leaves what it already cleans up. */
        const val TMP_SUFFIX = "_tmp"
    }
}
