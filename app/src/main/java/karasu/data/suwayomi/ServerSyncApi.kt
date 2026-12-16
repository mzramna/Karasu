package karasu.data.suwayomi

import eu.kanade.tachiyomi.network.NetworkHelper
import karasu.domain.suwayomi.ServerPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.io.InputStream

/** The server answered, but not with what was asked for. [code] is the HTTP status. */
class ServerApiException(val code: Int, message: String) : IOException(message)

/** What "Test connection" shows: the server's own name and version plus what the app measured. */
data class HealthResult(
    val name: String,
    val version: String,
    val buildType: String,
    val latencyMs: Long,
    val origin: ServerOrigin,
    val baseUrl: String,
)

/**
 * Client for the official Suwayomi-Server: its GraphQL API (`/api/graphql`) and the chapter CBZ route
 * (`/api/v1/chapter/{id}/download`). Nothing here needs a modified server.
 *
 * Every call goes through [ServerTransport], so each one gets the LAN-first/fallback behaviour
 * and the Basic Auth header without knowing about either. Two kinds of failure are told apart:
 * an [IOException] that is *not* a [ServerApiException] means nothing answered (the caller should
 * treat the server as unreachable), while a [ServerApiException] means the server answered "no".
 */
class ServerSyncApi(
    private val transport: ServerTransport,
    val reachability: ServerReachability,
    /** The master switch, read on every use so flipping it takes effect without restarting anything. */
    private val isSwitchedOn: () -> Boolean = { true },
) {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /** Switched on and an address entered: the condition under which background work is allowed to run. */
    val isEnabled: Boolean get() = isSwitchedOn() && isConfigured

    /** An address is entered. "Test connection" only needs this, not the master switch. */
    val isConfigured: Boolean get() = transport.isConfigured

    suspend fun health(): HealthResult {
        val started = System.nanoTime()
        try {
            val (data, answer) = graphqlWithOrigin(ServerGraphQl.ABOUT_SERVER, JsonObject(emptyMap()))
            val elapsed = (System.nanoTime() - started) / 1_000_000
            val about = json.decodeFromJsonElement<AboutServerData>(data).aboutServer
            return HealthResult(about.name, about.version, about.buildType, elapsed, answer.origin, answer.base.toString())
        } catch (e: ServerApiException) {
            // Suwayomi answers 401 to missing credentials and 404 when the address is not a Suwayomi server.
            if (e.code in AUTH_OR_MISSING) {
                throw ServerApiException(e.code, "${e.message} - check the username and password, and that the address is a Suwayomi server")
            }
            throw e
        }
    }

    // region GraphQL

    /** Runs one operation and returns its `data`, failing on a GraphQL `errors` array. */
    suspend fun graphql(query: String, variables: JsonObject = JsonObject(emptyMap())): JsonObject =
        graphqlWithOrigin(query, variables).first

    private suspend fun graphqlWithOrigin(query: String, variables: JsonObject): Pair<JsonObject, ServerResponse> {
        val payload = buildJsonObject {
            put("query", query)
            put("variables", variables)
        }
        val body = json.encodeToString(JsonElement.serializer(), payload)
        val answer = transport.execute { base ->
            Request.Builder().url(base.graphqlEndpoint()).post(body.toRequestBody(JSON_MEDIA)).build()
        }
        val root = answer.response.use { response ->
            response.requireSuccess()
            json.parseToJsonElement(response.body.string()).jsonObject
        }
        val errors = root["errors"]?.takeIf { it !is JsonNull }?.jsonArray
        if (errors != null && errors.isNotEmpty()) {
            val message = errors.joinToString("; ") {
                (it.jsonObject["message"] as? JsonPrimitive)?.content ?: it.toString()
            }
            throw ServerApiException(200, "GraphQL: $message")
        }
        val data = root["data"]?.jsonObject ?: throw ServerApiException(200, "GraphQL: empty response")
        return data to answer
    }

    suspend fun categories(): List<RemoteCategory> =
        json.decodeFromJsonElement<CategoriesData>(graphql(ServerGraphQl.CATEGORIES)).categories.nodes

    suspend fun createCategory(name: String): RemoteCategory {
        val data = graphql(ServerGraphQl.CREATE_CATEGORY, buildJsonObject { put("name", name) })
        return json.decodeFromJsonElement<CreateCategoryData>(data).createCategory.category
    }

    /** The index urls of the extension repositories the server has, as it stores them. */
    suspend fun extensionStores(): List<String> =
        json.decodeFromJsonElement<ExtensionStoresData>(graphql(ServerGraphQl.EXTENSION_STORES)).extensionStores.nodes.map { it.indexUrl }

    suspend fun addExtensionStore(indexUrl: String) {
        graphql(ServerGraphQl.ADD_EXTENSION_STORE, buildJsonObject { put("indexUrl", indexUrl) })
    }

    /** The extensions the server has installed. */
    internal suspend fun installedExtensions(): List<RemoteExtension> =
        json.decodeFromJsonElement<ExtensionsData>(graphql(ServerGraphQl.INSTALLED_EXTENSIONS)).extensions.nodes
            .filter { it.isInstalled }

    /** What the server knows about just these extensions (an extension its repositories do not offer is absent). */
    internal suspend fun extensionsNamed(pkgNames: Collection<String>): List<RemoteExtension> =
        if (pkgNames.isEmpty()) {
            emptyList()
        } else {
            json.decodeFromJsonElement<ExtensionsData>(
                graphql(ServerGraphQl.EXTENSIONS_BY_PKG, buildJsonObject { put("pkgNames", JsonArray(pkgNames.map { JsonPrimitive(it) })) }),
            ).extensions.nodes
        }

    suspend fun installExtension(pkgName: String) {
        graphql(ServerGraphQl.INSTALL_EXTENSION, buildJsonObject { put("id", pkgName) })
    }

    suspend fun updateMangaCategories(mangaId: Int, toAdd: Collection<Int>, toRemove: Collection<Int>) {
        if (toAdd.isEmpty() && toRemove.isEmpty()) return
        graphql(
            ServerGraphQl.UPDATE_MANGA_CATEGORIES,
            buildJsonObject {
                put("id", mangaId)
                if (toAdd.isNotEmpty()) putJsonArray("add") { toAdd.forEach { id -> add(JsonPrimitive(id)) } }
                if (toRemove.isNotEmpty()) putJsonArray("remove") { toRemove.forEach { id -> add(JsonPrimitive(id)) } }
            },
        )
    }

    suspend fun setInLibrary(mangaId: Int, inLibrary: Boolean) {
        graphql(ServerGraphQl.SET_IN_LIBRARY, buildJsonObject { put("id", mangaId); put("inLibrary", inLibrary) })
    }

    /** The server's row for the work (in its library or not), or null when the server has never seen it. */
    internal suspend fun findManga(sourceId: Long, url: String): FoundMangaData.FoundManga? =
        json.decodeFromJsonElement<FoundMangaData>(
            graphql(ServerGraphQl.FIND_MANGA, buildJsonObject { put("sourceId", sourceId.toString()); put("url", url) }),
        ).mangas.nodes.firstOrNull()

    internal suspend fun findChapter(sourceId: Long, mangaUrl: String, chapterUrl: String): FoundChapter? =
        json.decodeFromJsonElement<FoundChapterData>(
            graphql(
                ServerGraphQl.FIND_CHAPTER,
                buildJsonObject {
                    put("sourceId", sourceId.toString())
                    put("url", mangaUrl)
                    put("chapterUrl", chapterUrl)
                },
            ),
        ).mangas.nodes.firstNotNullOfOrNull { it.chapters.nodes.firstOrNull() }

    internal suspend fun isChapterDownloaded(chapterId: Int): Boolean =
        json.decodeFromJsonElement<ChapterDownloadedData>(
            graphql(ServerGraphQl.CHAPTER_DOWNLOADED, buildJsonObject { put("id", chapterId) }),
        ).chapter?.isDownloaded == true

    suspend fun enqueueDownload(chapterId: Int) {
        graphql(ServerGraphQl.ENQUEUE_DOWNLOAD, buildJsonObject { put("id", chapterId) })
    }

    suspend fun setMangaMeta(mangaId: Int, key: String, value: String) {
        graphql(ServerGraphQl.SET_MANGA_META, buildJsonObject { put("mangaId", mangaId); put("key", key); put("value", value) })
    }

    /**
     * Walks the server's library page by page, handing each page to [onPage].
     *
     * A page at a time keeps memory flat for a big library.
     */
    suspend fun forEachLibraryPage(pageSize: Int = LIBRARY_PAGE_SIZE, onPage: suspend (List<RemoteManga>) -> Unit) {
        var offset = 0
        while (true) {
            val data = graphql(
                ServerGraphQl.LIBRARY,
                buildJsonObject {
                    put("first", pageSize)
                    put("offset", offset)
                },
            )
            val page = json.decodeFromJsonElement<LibraryData>(data).mangas
            if (page.nodes.isNotEmpty()) onPage(page.nodes.map { it.toRemote() })
            if (!page.pageInfo.hasNextPage || page.nodes.isEmpty()) return
            offset += page.nodes.size
        }
    }

    suspend fun manga(id: Int): RemoteManga =
        json.decodeFromJsonElement<MangaData>(graphql(ServerGraphQl.MANGA, buildJsonObject { put("id", id) })).manga.toRemote()

    /** One chapter's new state on the server. [lastPageRead] is the 0-based page the reader stopped on. */
    data class ChapterPatch(val chapterId: Int, val isRead: Boolean, val isBookmarked: Boolean, val lastPageRead: Int)

    suspend fun updateChapters(patches: List<ChapterPatch>) {
        patches.chunked(CHAPTER_UPDATE_BATCH).forEach { batch ->
            val variables = buildJsonObject {
                batch.forEachIndexed { index, patch ->
                    put("id$index", patch.chapterId)
                    putJsonObject("patch$index") {
                        put("isRead", patch.isRead)
                        put("isBookmarked", patch.isBookmarked)
                        put("lastPageRead", patch.lastPageRead)
                    }
                }
            }
            graphql(ServerGraphQl.updateChaptersDocument(batch.size), variables)
        }
    }

    /** Asks the server for a backup of its library and returns where to download it from. */
    suspend fun createBackup(): String =
        json.decodeFromJsonElement<CreateBackupData>(graphql(ServerGraphQl.CREATE_BACKUP)).createBackup.url

    // endregion

    /**
     * Streams a server file into [block], which must consume it before returning. [path] is a server path (the
     * chapter CBZ route, a backup url). Null when the server answers 404.
     */
    suspend fun <T> download(path: String, block: suspend (InputStream, Long) -> T): T? {
        val answer = transport.execute { base -> Request.Builder().url(base.resolvePath(path)).get().build() }
        return answer.response.use { response ->
            if (response.code == 404) return null
            response.requireSuccess()
            val length = response.body.contentLength()
            withContext(Dispatchers.IO) { response.body.byteStream().use { block(it, length) } }
        }
    }

    // region plumbing

    /** Turns a non-2xx answer into [ServerApiException]. */
    private fun Response.requireSuccess() {
        if (isSuccessful) return
        val text = runCatching { peekBody(ERROR_BODY_BYTES).string() }.getOrDefault("")
        val detail = text.take(ERROR_SNIPPET).ifBlank { message }
        throw ServerApiException(code, "HTTP $code: $detail".trimEnd(' ', ':'))
    }

    companion object {
        private val AUTH_OR_MISSING = setOf(401, 403, 404)

        /** Wires the transport to the user's settings and the app's shared HTTP client. */
        fun create(
            preferences: ServerPreferences,
            network: NetworkHelper,
            reachability: ServerReachability,
        ) = ServerSyncApi(
            transport = ServerTransport(
                config = {
                    ServerConfig(
                        primaryUrl = preferences.primaryUrl().get(),
                        secondaryUrl = preferences.secondaryUrl().get(),
                        username = preferences.username().get(),
                        password = preferences.password().get(),
                    )
                },
                baseClient = network.client,
                reachability = reachability,
                onGoodOrigin = { preferences.lastGoodOrigin().set(it.name.lowercase()) },
            ),
            reachability = reachability,
            isSwitchedOn = { preferences.enabled().get() },
        )

        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private const val ERROR_BODY_BYTES = 1024L
        private const val ERROR_SNIPPET = 200
        private const val LIBRARY_PAGE_SIZE = 20
        private const val CHAPTER_UPDATE_BATCH = 50
    }

    // endregion
}

internal fun HttpUrl.graphqlEndpoint(): HttpUrl = newBuilder().addPathSegments("api/graphql").build()

/** `{base}/{path}`, keeping any subpath the server is mounted under (a server path starts with `/`). */
internal fun HttpUrl.resolvePath(path: String): HttpUrl {
    val trimmed = path.trim()
    trimmed.toHttpUrlOrNull()?.let { return it } // already absolute: the server said where
    val (pathPart, query) = trimmed.removePrefix("/").split('?', limit = 2).let { it[0] to it.getOrNull(1) }
    return newBuilder().addPathSegments(pathPart).apply { if (query != null) encodedQuery(query) }.build()
}
