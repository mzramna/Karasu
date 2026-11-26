package karasu.domain.extension.repo

private val GITHUB_RAW = Regex("""^https://github\.com/([^/]+)/([^/]+)/raw/([^/]+)""")
private val INDEX_FILES = listOf("index.min.json", "index.json", "index.pb", "repo.json")

/**
 * The one spelling a repository is stored and compared by: its base url, without the index file, and
 * with `https://github.com/{owner}/{repo}/raw/{ref}` as `https://raw.githubusercontent.com/{owner}/{repo}/{ref}`.
 */
fun normalizeRepoUrl(url: String): String {
    val raw = url.trim().trimEnd('/').replace(GITHUB_RAW, "https://raw.githubusercontent.com/$1/$2/$3")
    return INDEX_FILES.fold(raw) { base, file -> base.removeSuffix("/$file") }.trimEnd('/')
}
