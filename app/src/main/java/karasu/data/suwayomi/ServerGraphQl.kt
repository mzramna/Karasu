package karasu.data.suwayomi

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.jsonPrimitive

/**
 * The few GraphQL operations of Suwayomi's own `/api/graphql` that the sync needs, written out by
 * hand. Field and argument names follow the server's schema (as used by Suwayomi-Bunko's
 * `Category.graphql`, `Chapter.graphql` and `Manga.graphql`); there is deliberately no codegen.
 */
internal object ServerGraphQl {

    const val CATEGORIES = """
        query KarasuCategories {
          categories(orderBy: ORDER, orderByType: ASC) {
            nodes { id name order default }
          }
        }
    """

    const val CREATE_CATEGORY = """
        mutation KarasuCreateCategory(${'$'}name: String!) {
          createCategory(input: {name: ${'$'}name}) {
            category { id name order default }
          }
        }
    """

    /** The extensions the server has installed: a short list, not the ~1700 the repositories offer. */
    const val INSTALLED_EXTENSIONS = """
        query KarasuInstalledExtensions {
          extensions(condition: {isInstalled: true}) { nodes { pkgName name lang versionCode isInstalled } }
        }
    """

    /** Only the extensions with these package names, with whether the server has each one installed. */
    const val EXTENSIONS_BY_PKG = """
        query KarasuExtensionsByPkg(${'$'}pkgNames: [String!]) {
          extensions(filter: {pkgName: {in: ${'$'}pkgNames}}) { nodes { pkgName name lang versionCode isInstalled } }
        }
    """

    /** The server's id for an extension is its package name (`ExtensionMutation.updateExtensions` selects by `pkgName`). */
    const val INSTALL_EXTENSION = """
        mutation KarasuInstallExtension(${'$'}id: String!) {
          updateExtension(input: {id: ${'$'}id, patch: {install: true}}) {
            extension { pkgName }
          }
        }
    """

    const val EXTENSION_STORES = """
        query KarasuExtensionStores {
          extensionStores { nodes { indexUrl } }
        }
    """

    const val ADD_EXTENSION_STORE = """
        mutation KarasuAddExtensionStore(${'$'}indexUrl: String!) {
          addExtensionStore(input: {indexUrl: ${'$'}indexUrl}) {
            extensionStore { indexUrl }
          }
        }
    """

    const val UPDATE_MANGA_CATEGORIES = """
        mutation KarasuUpdateMangaCategories(${'$'}id: Int!, ${'$'}add: [Int!], ${'$'}remove: [Int!]) {
          updateMangaCategories(
            input: {id: ${'$'}id, patch: {addToCategories: ${'$'}add, removeFromCategories: ${'$'}remove}}
          ) {
            clientMutationId
          }
        }
    """

    /** Puts a manga in or takes it out of the server's library; the server keeps the manga and its chapters. */
    const val SET_IN_LIBRARY = """
        mutation KarasuSetInLibrary(${'$'}id: Int!, ${'$'}inLibrary: Boolean!) {
          updateManga(input: {id: ${'$'}id, patch: {inLibrary: ${'$'}inLibrary}}) {
            clientMutationId
          }
        }
    """

    /** The server's row for a work, in its library or not: how a work is found by source and url. */
    const val FIND_MANGA = """
        query KarasuFindManga(${'$'}sourceId: LongString!, ${'$'}url: String!) {
          mangas(condition: {sourceId: ${'$'}sourceId, url: ${'$'}url}) {
            nodes { id inLibrary }
          }
        }
    """

    /** One chapter of a work, by source, work url and chapter url. */
    const val FIND_CHAPTER = """
        query KarasuFindChapter(${'$'}sourceId: LongString!, ${'$'}url: String!, ${'$'}chapterUrl: String!) {
          mangas(condition: {sourceId: ${'$'}sourceId, url: ${'$'}url}) {
            nodes { chapters(condition: {url: ${'$'}chapterUrl}) { nodes { id isDownloaded } } }
          }
        }
    """

    const val CHAPTER_DOWNLOADED = """
        query KarasuChapterDownloaded(${'$'}id: Int!) {
          chapter(id: ${'$'}id) { id isDownloaded }
        }
    """

    const val ENQUEUE_DOWNLOAD = """
        mutation KarasuEnqueueDownload(${'$'}id: Int!) {
          enqueueChapterDownload(input: {id: ${'$'}id}) { clientMutationId }
        }
    """

    /** Karasu's own data on a work that Suwayomi has no field for (merged sources, notes, tracking), as meta. */
    const val SET_MANGA_META = """
        mutation KarasuSetMangaMeta(${'$'}mangaId: Int!, ${'$'}key: String!, ${'$'}value: String!) {
          setMangaMeta(input: {meta: {mangaId: ${'$'}mangaId, key: ${'$'}key, value: ${'$'}value}}) { clientMutationId }
        }
    """

    const val ABOUT_SERVER = """
        query KarasuAboutServer {
          aboutServer { name version buildType }
        }
    """

    /** A backup made by the server (Mihon's format, which the app restores); the answer is where to download it. */
    const val CREATE_BACKUP = """
        mutation KarasuCreateBackup {
          createBackup(input: {}) { url }
        }
    """

    /**
     * The server's library with the two things the sync compares: category links and per-chapter
     * read state. Paged because a chapter list is the heavy part and a large library would
     * otherwise be one enormous response.
     */
    const val LIBRARY = """
        query KarasuLibrary(${'$'}first: Int!, ${'$'}offset: Int!) {
          mangas(
            filter: {inLibrary: {equalTo: true}}
            orderBy: ID
            orderByType: ASC
            first: ${'$'}first
            offset: ${'$'}offset
          ) {
            nodes {
              id
              sourceId
              url
              title
              thumbnailUrl
              author
              artist
              description
              genre
              status
              inLibraryAt
              categories { nodes { id } }
              meta { key value }
              chapters { nodes { id url name chapterNumber scanlator isRead isBookmarked lastPageRead lastReadAt } }
            }
            pageInfo { hasNextPage }
          }
        }
    """

    /** One work of the server, with what [LIBRARY] reads of each: for a work just put in the server's library. */
    const val MANGA = """
        query KarasuManga(${'$'}id: Int!) {
          manga(id: ${'$'}id) {
            id
            sourceId
            url
            title
            thumbnailUrl
            author
            artist
            description
            genre
            status
            inLibraryAt
            categories { nodes { id } }
            meta { key value }
            chapters { nodes { id url name chapterNumber scanlator isRead isBookmarked lastPageRead lastReadAt } }
          }
        }
    """

    /**
     * Builds one request that updates many chapters, each with its own patch.
     *
     * `updateChapters` applies a single patch to a list of ids, which is no use when every
     * chapter has its own `lastPageRead`; aliased `updateChapter` calls in one document are.
     */
    fun updateChaptersDocument(count: Int): String {
        val variables = (0 until count).joinToString(", ") { "\$id$it: Int!, \$patch$it: UpdateChapterPatchInput!" }
        val calls = (0 until count).joinToString("\n") {
            "  c$it: updateChapter(input: {id: \$id$it, patch: \$patch$it}) { clientMutationId }"
        }
        return "mutation KarasuUpdateChapters($variables) {\n$calls\n}"
    }
}

@Serializable
data class RemoteCategory(
    val id: Int,
    val name: String,
    val order: Int = 0,
    /** The server's built-in "Default" category; it is not a real group and is never synced. */
    @SerialName("default") val isDefault: Boolean = false,
)

@Serializable
data class RemoteChapter(
    val id: Int,
    val url: String,
    val isRead: Boolean = false,
    val isBookmarked: Boolean = false,
    val lastPageRead: Int = 0,
    /** When the chapter was last read, in epoch seconds; 0 when it is not in the history. */
    val lastReadAt: Long = 0,
    val name: String = "",
    val chapterNumber: Float = -1f,
    val scanlator: String? = null,
)

/** A manga of the server's library, identified for matching by [sourceId] + [url], never by [id]. */
data class RemoteManga(
    val id: Int,
    val sourceId: String,
    val url: String,
    val categoryIds: Set<Int>,
    val chapters: List<RemoteChapter>,
    /** When the work entered the server's library, in epoch seconds. */
    val inLibraryAt: Long = 0,
    /** The work's meta entries (`key -> value`). */
    val meta: Map<String, String> = emptyMap(),
    val title: String = "",
    val thumbnailUrl: String? = null,
    val author: String? = null,
    val artist: String? = null,
    val description: String? = null,
    val genres: List<String> = emptyList(),
    /** The server's enum name, e.g. ONGOING. */
    val status: String = "UNKNOWN",
)

@Serializable
internal data class Nodes<T>(val nodes: List<T> = emptyList())

@Serializable
internal data class ExtensionStoresData(val extensionStores: Nodes<RemoteExtensionStore>)

@Serializable
internal data class RemoteExtensionStore(val indexUrl: String)

@Serializable
internal data class ExtensionsData(val extensions: Nodes<RemoteExtension>)

@Serializable
internal data class RemoteExtension(
    val pkgName: String,
    val isInstalled: Boolean,
    val name: String = "",
    val lang: String = "",
    val versionCode: Long = 0,
)

@Serializable
internal data class CategoriesData(val categories: Nodes<RemoteCategory>)

@Serializable
internal data class CreateCategoryData(val createCategory: CreatedCategory) {
    @Serializable
    data class CreatedCategory(val category: RemoteCategory)
}

@Serializable
internal data class MetaEntry(val key: String, val value: String)

@Serializable
internal data class FoundMangaData(val mangas: Nodes<FoundManga>) {
    @Serializable
    data class FoundManga(val id: Int, val inLibrary: Boolean = false)
}

@Serializable
internal data class FoundChapterData(val mangas: Nodes<MangaChapters>) {
    @Serializable
    data class MangaChapters(val chapters: Nodes<FoundChapter> = Nodes())
}

@Serializable
internal data class FoundChapter(val id: Int, val isDownloaded: Boolean = false)

@Serializable
internal data class ChapterDownloadedData(val chapter: FoundChapter? = null)

@Serializable
internal data class AboutServerData(val aboutServer: AboutServer) {
    @Serializable
    data class AboutServer(val name: String = "Suwayomi", val version: String = "", val buildType: String = "")
}

@Serializable
internal data class CreateBackupData(val createBackup: CreatedBackup) {
    @Serializable
    data class CreatedBackup(val url: String)
}

@Serializable
internal data class LibraryData(val mangas: MangaPage)

@Serializable
internal data class MangaData(val manga: MangaNode)

@Serializable
internal data class MangaPage(val nodes: List<MangaNode> = emptyList(), val pageInfo: PageInfo = PageInfo())

@Serializable
internal data class PageInfo(val hasNextPage: Boolean = false)

@Serializable
internal data class MangaNode(
    val id: Int,
    @Serializable(with = LenientIdSerializer::class) val sourceId: String,
    val url: String,
    val title: String = "",
    val thumbnailUrl: String? = null,
    val author: String? = null,
    val artist: String? = null,
    val description: String? = null,
    val genre: List<String> = emptyList(),
    val status: String = "UNKNOWN",
    val inLibraryAt: Long = 0,
    val categories: Nodes<CategoryId> = Nodes(),
    val meta: List<MetaEntry> = emptyList(),
    val chapters: Nodes<RemoteChapter> = Nodes(),
) {
    @Serializable
    data class CategoryId(val id: Int)

    fun toRemote() = RemoteManga(
        id = id,
        sourceId = sourceId,
        url = url,
        categoryIds = categories.nodes.mapTo(mutableSetOf()) { it.id },
        chapters = chapters.nodes,
        inLibraryAt = inLibraryAt,
        meta = meta.associate { it.key to it.value },
        title = title,
        thumbnailUrl = thumbnailUrl,
        author = author,
        artist = artist,
        description = description,
        genres = genre,
        status = status,
    )
}

/**
 * A source id travels as a string because a 64-bit id does not fit in a JavaScript number; GraphQL
 * sends it as a `LongString`. Accepting a bare number too costs nothing and survives a server that
 * forgets, so the model always holds a string and callers convert with `toLongOrNull()`.
 */
object LenientIdSerializer : KSerializer<String> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("LenientId", PrimitiveKind.STRING)

    override fun deserialize(decoder: Decoder): String =
        (decoder as? JsonDecoder)?.decodeJsonElement()?.jsonPrimitive?.content ?: decoder.decodeString()

    override fun serialize(encoder: Encoder, value: String) = encoder.encodeString(value)
}
