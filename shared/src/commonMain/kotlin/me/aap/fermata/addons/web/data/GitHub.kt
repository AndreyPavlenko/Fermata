package me.aap.fermata.addons.web.data

import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.encodeURLPath
import io.ktor.http.isSuccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import me.aap.fermata.core.util.http

internal class RepoFile(val sha: String, val size: Long)

/** The addon folder [path] `<category>/<id>` of [repo] at [commit]; [sha] changes iff any of its [files] changes. */
internal class RepoAddon(
	val repo: String,
	val commit: String,
	val path: String,
	val sha: String,
	/** By the path relative to the folder. */
	val files: Map<String, RepoFile>
) {
	val category get() = path.substringBefore('/')
	val id get() = path.substringAfter('/')
}

/** Larger blobs are not cached by [GitHub.read]. */
internal const val MAX_CACHED = 256 * 1024L

/** Fails every request until the quota resets, so a listing fails as a whole. */
internal class RateLimitException : IllegalStateException("GitHub rate limit, try later")

/** GitHub repositories `owner/name`, each read pinned to one commit, so a concurrent push cannot mix versions. */
internal object GitHub {
	private const val API = "https://api.github.com/repos"
	private val repoRegex = Regex("[A-Za-z0-9][A-Za-z0-9-]{0,38}/[A-Za-z0-9._-]{1,100}")
	private val tokenRegex = Regex("[A-Za-z0-9_:]+")

	private class Cached(val etag: String, val commit: String, val addons: List<RepoAddon>)

	/** Duplicate fetches by concurrent callers are harmless, the last one wins. */
	private val indexes = MutableStateFlow(emptyMap<String, Cached>())
	private val blobs = MutableStateFlow(emptyMap<String, ByteArray>())

	/** `owner/name` of `owner/name` or `https://github.com/owner/name[.git][/]`. */
	fun repoOf(input: String): String {
		val r =
			input
				.trim()
				.removePrefix("https://github.com/")
				.removeSuffix("/")
				.removeSuffix(".git")
		require(repoRegex.matches(r) && r.substringAfter('/') !in setOf(".", "..")) { "Not a GitHub repository: $input" }
		return r
	}

	/** Null if [input] is blank; else a token that is safe to put in a URL. */
	fun tokenOf(input: String?): String? {
		val t = input?.trim()?.ifEmpty { null } ?: return null
		require(tokenRegex.matches(t)) { "Invalid token" }
		return t
	}

	/** The addon folders of [repo] at its HEAD, read with [token] if any; the conditional request of an unchanged HEAD costs no API quota. */
	suspend fun addons(repo: String, token: String?): List<RepoAddon> = withContext(Dispatchers.Default) {
		val c = indexes.value[repo]
		val r =
			get("$API/$repo/commits/HEAD", token, HttpStatusCode.NotModified, HttpStatusCode.Conflict) {
				c?.let { header(HttpHeaders.IfNoneMatch, it.etag) }
			}
		// 409: an empty repository.
		if (r.status == HttpStatusCode.Conflict) return@withContext emptyList()
		if (r.status == HttpStatusCode.NotModified && c != null) return@withContext c.addons
		val head = json.decodeFromString<Commit>(r.bodyAsText())
		val addons = c?.takeIf { it.commit == head.sha }?.addons ?: index(repo, head, token)
		r.headers[HttpHeaders.ETag]?.let { e -> indexes.update { it + (repo to Cached(e, head.sha, addons)) } }
		addons
	}

	/** The file [path] of [a]; [token] is for private repositories; [cache] keeps it in memory by the blob sha. */
	suspend fun read(a: RepoAddon, path: String, token: String?, cache: Boolean = false): ByteArray {
		val f = requireNotNull(a.files[path]) { "No file $path in ${a.path}" }
		blobs.value[f.sha]?.let { return it }
		val b =
			get(
				"https://raw.githubusercontent.com/${a.repo}/${a.commit}/${"${a.path}/$path".encodeURLPath()}",
				token
			).readRawBytes()
		require(b.size.toLong() == f.size) { "Unexpected size of $path in ${a.path}" }
		if (cache && f.size <= MAX_CACHED) blobs.update { it + (f.sha to b) }
		return b
	}

	/** Groups the blobs `<category>/<id>/<file>` by the folder, keeping the ones with a [MANIFEST]. */
	private suspend fun index(repo: String, head: Commit, token: String?): List<RepoAddon> {
		val t =
			json.decodeFromString<Tree>(
				get("$API/$repo/git/trees/${head.commit.tree.sha}?recursive=1", token).bodyAsText()
			)
		require(!t.truncated) { "The repository $repo is too big" }
		val trees = t.tree.filter { it.type == "tree" }.associate { it.path to it.sha }
		val folders = mutableMapOf<String, MutableMap<String, RepoFile>>()
		t.tree.forEach { e ->
			val i = e.path.indexOf('/')
			val j = e.path.indexOf('/', i + 1)
			if (e.type == "blob" && i > 0 && j > i + 1 && !e.path.startsWith('.')) {
				folders.getOrPut(e.path.substring(0, j)) { mutableMapOf() }[e.path.substring(j + 1)] = RepoFile(e.sha, e.size)
			}
		}
		return folders.mapNotNull { (p, f) ->
			trees[p]?.takeIf { MANIFEST in f }?.let { RepoAddon(repo, head.sha, p, it, f) }
		}
	}

	private suspend fun get(
		url: String,
		token: String?,
		vararg also: HttpStatusCode,
		block: HttpRequestBuilder.() -> Unit = {}
	): HttpResponse {
		val r =
			http.get(url) {
				token?.let { header(HttpHeaders.Authorization, "token $it") }
				block()
			}
		if (r.status.value == 403 || r.status.value == 429) throw RateLimitException()
		check(r.status.isSuccess() || r.status in also) { "HTTP ${r.status.value}: ${Url(url).encodedPath}" }
		return r
	}

	@Serializable
	private class Commit(val sha: String, val commit: Body) {
		@Serializable
		class Body(val tree: Ref)

		@Serializable
		class Ref(val sha: String)
	}

	@Serializable
	private class Tree(val tree: List<Entry>, val truncated: Boolean) {
		@Serializable
		class Entry(val path: String, val type: String, val sha: String, val size: Long = 0)
	}
}
