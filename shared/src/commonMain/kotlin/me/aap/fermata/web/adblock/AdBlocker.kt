package me.aap.fermata.web.adblock

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import fermata.shared.generated.resources.Res
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.utils.io.readAvailable
import kotlin.concurrent.Volatile
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.prefs.PrefStore
import me.aap.fermata.core.prefs.browserPrefs
import me.aap.fermata.core.util.Log
import me.aap.fermata.core.util.http
import me.aap.fermata.web.AdBlockNative
import me.aap.fermata.web.RequestFilter
import me.aap.fermata.web.adBlockNative
import okio.FileSystem
import okio.Path
import okio.buffer
import org.jetbrains.compose.resources.ExperimentalResourceApi

private const val HOUR = 3600 * 1000L
private const val WEEK = 7 * 24 * HOUR
private const val MAX_LIST_SIZE = 32L * 1024 * 1024
private const val CDN = "https://cdn.jsdelivr.net/gh/uBlockOrigin/uAssetsCDN@main"

/** Trusted lists may use the scriptlets uBO marks `requiresTrust`. */
internal class FilterList(val name: String, val url: String, val trusted: Boolean = false)

private val filterLists =
	listOf(
		FilterList("easylist", "$CDN/thirdparties/easylist.txt"),
		FilterList("easyprivacy", "$CDN/thirdparties/easyprivacy.txt"),
		FilterList("ublock", "$CDN/filters/filters.min.txt", trusted = true),
		FilterList("ublock-quick-fixes", "$CDN/filters/quick-fixes.min.txt", trusted = true)
	)

/** A completed download; null [etag] and [modified] mean the server sent none. */
internal sealed interface Fetched {
	data object NotModified : Fetched

	data class Saved(val etag: String?, val modified: String?) : Fetched
}

internal fun interface ListFetcher {
	suspend fun fetch(url: String, etag: String?, modified: String?, target: Path): Fetched
}

private val httpFetcher =
	ListFetcher { url, etag, modified, target ->
		http
			.prepareGet(url) {
				etag?.let { header(HttpHeaders.IfNoneMatch, it) }
				modified?.let { header(HttpHeaders.IfModifiedSince, it) }
			}.execute { r ->
				if (r.status == HttpStatusCode.NotModified) return@execute Fetched.NotModified
				check(r.status == HttpStatusCode.OK) { "HTTP ${r.status}" }
				val channel = r.bodyAsChannel()
				val buf = ByteArray(64 * 1024)
				var total = 0L
				getPlatform().fileSystem.sink(target).buffer().use { out ->
					while (true) {
						val n = channel.readAvailable(buf)
						if (n < 0) break
						total += n
						check(total <= MAX_LIST_SIZE) { "List too large" }
						out.write(buf, 0, n)
					}
				}
				Fetched.Saved(r.headers[HttpHeaders.ETag], r.headers[HttpHeaders.LastModified])
			}
	}

internal class AdBlocker(
	private val native: () -> AdBlockNative,
	private val prefs: PrefStore,
	private val dir: Path,
	private val fs: FileSystem,
	private val fetcher: ListFetcher,
	private val lists: List<FilterList>,
	private val resources: suspend () -> String,
	private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() }
) : RequestFilter {
	private var allowlist by prefs(emptyArray<String>())
	private var updated by prefs(0L)

	// Observable: the UI reads isAllowed in composition.
	private var allowed by mutableStateOf(allowlist.toSet())

	@Volatile
	private var engine: AdBlockNative? = null

	@Volatile
	private var pageMemo: Pair<String, String>? = null
	private var started = false

	private val cache get() = dir / "engine.dat"

	private fun file(list: FilterList) = dir / "${list.name}.txt"

	/** Loads the engine, then refreshes the lists weekly, retrying a failed update hourly. Repeated calls are ignored. */
	fun start(scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)) {
		if (started) return
		started = true
		scope.launch {
			while (true) {
				runCatching { update() }.onFailure { Log.e(it) { "Ad block update failed" } }
				delay((updated + WEEK - now()).coerceAtLeast(HOUR).milliseconds)
			}
		}
	}

	internal suspend fun update() {
		fs.createDirectories(dir)
		val n = native()
		var resCache: String? = null
		suspend fun res() = resCache ?: resources().also { resCache = it }
		if (engine == null && fs.exists(cache) && n.load(cache.toString(), res())) engine = n
		if (engine != null && now() - updated < WEEK && lists.all { fs.exists(file(it)) }) return
		var complete = true
		// Validators are kept only once built: else a failed build is never retried, the server answering NotModified.
		val saved = mutableMapOf<FilterList, Fetched.Saved>()
		lists.forEach { list ->
			val tmp = dir / "${list.name}.tmp"
			try {
				val cached = fs.exists(file(list))
				val r =
					fetcher.fetch(
						list.url,
						if (cached) prefs.get("adblock.etag.${list.name}") { it } else null,
						if (cached) prefs.get("adblock.modified.${list.name}") { it } else null,
						tmp
					)
				if (r is Fetched.Saved) {
					fs.atomicMove(tmp, file(list))
					saved[list] = r
				}
			} catch (err: Exception) {
				if (err is kotlinx.coroutines.CancellationException) throw err
				complete = false
				Log.e(err) { "Failed to download ${list.url}" }
			} finally {
				fs.delete(tmp, mustExist = false)
			}
		}
		if (saved.isNotEmpty() || engine == null) {
			val present = lists.filter { fs.exists(file(it)) }
			if (present.isNotEmpty()) {
				fun paths(trusted: Boolean) = present.filter { it.trusted == trusted }.map { file(it).toString() }.toTypedArray()
				if (n.build(paths(false), paths(true), res())) {
					engine = n
					saved.forEach { (list, r) ->
						prefs.set("adblock.etag.${list.name}", r.etag) { it }
						prefs.set("adblock.modified.${list.name}", r.modified) { it }
					}
					if (!n.save(cache.toString())) Log.w { "Failed to cache the ad block engine" }
				} else {
					complete = false
				}
			}
		}
		if (complete) updated = now()
	}

	private fun host(url: String): String {
		pageMemo?.takeIf { it.first == url }?.let { return it.second }
		return runCatching { Url(url).host }.getOrDefault("").also { pageMemo = url to it }
	}

	fun isAllowed(url: String) = host(url) in allowed

	fun toggleSite(url: String) {
		val h = host(url)
		allowed = if (h in allowed) allowed - h else allowed + h
		allowlist = allowed.toTypedArray()
	}

	private fun active(pageUrl: String) = engine?.takeIf { !isAllowed(pageUrl) }

	override fun allow(url: String, pageUrl: String, type: String, method: String) =
		active(pageUrl)?.blocked(url, pageUrl, type, method) != true

	override fun pageRules(url: String, pageUrl: String) =
		if (url.startsWith("http")) active(pageUrl)?.cosmetics(url) else null

	override fun hiddenSelectors(request: String, pageUrl: String) = active(pageUrl)?.hidden(request)
}

@OptIn(ExperimentalResourceApi::class)
internal val adBlocker by lazy {
	AdBlocker(
		::adBlockNative,
		browserPrefs,
		getPlatform().cacheDirPath / "adblock",
		getPlatform().fileSystem,
		httpFetcher,
		filterLists,
		{ Res.readBytes("files/adblock-resources.json").decodeToString() }
	)
}
