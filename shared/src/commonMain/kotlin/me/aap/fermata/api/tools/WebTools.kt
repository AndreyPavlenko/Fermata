package me.aap.fermata.api.tools

import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.URLBuilder
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.http.charset
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import io.ktor.http.isSuccess
import io.ktor.http.parseUrl
import io.ktor.http.takeFrom
import io.ktor.utils.io.charsets.Charsets
import io.ktor.utils.io.core.readText
import io.ktor.utils.io.readBuffer
import kotlin.io.encoding.Base64
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import me.aap.fermata.api.ApiException
import me.aap.fermata.api.Doc
import me.aap.fermata.api.Tool
import me.aap.fermata.api.tool
import me.aap.fermata.api.unsupported
import me.aap.fermata.core.util.http

private const val MAX_TEXT = 6000
private const val MAX_BODY = 2L shl 20
private const val MAX_HOPS = 5
private const val UA =
	"Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0 Safari/537.36"
private val TIMEOUT = 20.seconds
private val LOCAL_SUFFIXES = listOf(".localhost", ".local", ".lan", ".internal", ".home.arpa")
private val IP_LABEL = Regex("""\d+|0x[0-9a-f]*""")
private val DROP =
	Regex(
		"""<!--[\s\S]*?-->|<(script|style|noscript|svg|head|template|iframe|nav|footer)\b[\s\S]*?</\1\s*>""",
		RegexOption.IGNORE_CASE
	)
private val BLOCK =
	Regex(
		"""</?(?:p|div|br|hr|li|ul|ol|dl|dt|dd|tr|td|th|table|h[1-6]|pre|blockquote|section|article|header|main)\b[^>]*>""",
		RegexOption.IGNORE_CASE
	)
private val TAG = Regex("<[^>]*>")
private val ENTITY = Regex("""&(#\d+|#[xX][0-9a-fA-F]+|[a-zA-Z][a-zA-Z0-9]*);""")
private val SPACES = Regex("""[ \t\r\f\x0B\xA0]+""")
private val LINES = Regex("""\s*\n\s*""")
private val TITLE = Regex("""<title\b[^>]*>([\s\S]*?)</title>""", RegexOption.IGNORE_CASE)
private val BING_RESULT = Regex("""<li\b[^>]*\bclass="b_algo\b[\s\S]*?<h2\b[^>]*>\s*<a\b([^>]*)>([\s\S]*?)</a>""")
private val BING_SNIPPET = Regex("""<p\b[^>]*>([\s\S]*?)</p>""")
private val DDG_RESULT = Regex("""<a\b([^>]*\bresult__a\b[^>]*)>([\s\S]*?)</a>""")
private val DDG_SNIPPET = Regex("""\bresult__snippet\b[^>]*>([\s\S]*?)</(?:a|div|td)>""")
private val BASE64 = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL)
private val ENGINES = listOf("Bing" to ::bing, "DuckDuckGo" to ::duckDuckGo)
private val HREF = Regex("""\bhref\s*=\s*"([^"]*)"""")
private val ENTITIES =
	mapOf(
		"amp" to "&",
		"lt" to "<",
		"gt" to ">",
		"quot" to "\"",
		"apos" to "'",
		"nbsp" to " ",
		"ndash" to "–",
		"mdash" to "—",
		"hellip" to "…",
		"laquo" to "«",
		"raquo" to "»",
		"lsquo" to "‘",
		"rsquo" to "’",
		"ldquo" to "“",
		"rdquo" to "”",
		"bull" to "•",
		"middot" to "·",
		"copy" to "©",
		"reg" to "®",
		"trade" to "™",
		"deg" to "°",
		"euro" to "€"
	)
private val noRedirect by lazy { http.config { followRedirects = false } }

fun webTools(): List<Tool<*, *>> = listOf(
	tool<SearchArgs, List<WebResult>>(
		"web_search",
		"Search the internet. Returns titles, urls and snippets; read a result with web_fetch.",
		readOnly = true,
		untrusted = true
	) { a ->
		require(a.query.isNotBlank()) { "query is blank" }
		val limit = a.limit.coerceIn(1, 10)
		withContext(Dispatchers.Default) {
			val errors = ArrayList<String>(ENGINES.size)
			ENGINES.forEach { (name, engine) ->
				try {
					engine(a.query, limit).let { if (it.isNotEmpty()) return@withContext it }
				} catch (e: CancellationException) {
					throw e
				} catch (e: Exception) {
					errors += "$name: ${e.message}"
				}
			}
			if (errors.size == ENGINES.size) failed("Search failed. ${errors.joinToString("; ")}")
			emptyList()
		}
	},
	tool<FetchArgs, WebPage>(
		"web_fetch",
		"Read a web page as plain text. If `more` is true, call again with `offset` advanced by the text length.",
		readOnly = true,
		untrusted = true
	) { a ->
		require(a.offset >= 0) { "offset must be >= 0" }
		val url = parseUrl(a.url)?.takeIf { it.allowed() }
		require(url != null) { "Invalid or forbidden url: ${a.url}" }
		withContext(Dispatchers.Default) {
			val p = load(url)
			val text = if (p.html) toText(p.body) else p.body
			val from = minOf(a.offset, text.length)
			val to = from + minOf(MAX_TEXT, text.length - from)
			val title = if (p.html) TITLE.find(p.body)?.let { toText(it.groupValues[1]) }?.ifEmpty { null } else null
			WebPage(p.url.toString(), title, text.substring(from, to), to < text.length)
		}
	}
)

// shortcut: scraped search pages, may be rate-limited or bot-checked and break on markup changes; upgrade: a configurable search API.
private suspend fun bing(query: String, limit: Int) = scrape(
	load(Url("https://www.bing.com/search?q=" + query.encodeURLParameter())).body,
	limit,
	"bing.com",
	BING_RESULT,
	BING_SNIPPET
) { link ->
	// Click tracker: u=a1<base64url of the target>.
	if (!link.host.endsWith("bing.com")) {
		link.toString()
	} else {
		link.parameters["u"]?.let { runCatching { BASE64.decode(it.removePrefix("a1")).decodeToString() }.getOrNull() }
	}
}

private suspend fun duckDuckGo(query: String, limit: Int): List<WebResult> {
	val html = load(Url("https://html.duckduckgo.com/html/?q=" + query.encodeURLParameter())).body
	if ("challenge-form" in html || "anomaly-modal" in html) failed("blocked by a bot check, try again later")
	return scrape(html, limit, "duckduckgo.com", DDG_RESULT, DDG_SNIPPET) { it.parameters["uddg"] ?: it.toString() }
}

/**
 * [result] captures the title link attributes and the title, [snippet] the snippet after it; [target] maps the link to
 * the result url. Targets on the engine's own [domain] (ads, unresolved trackers) are skipped.
 */
private fun scrape(
	html: String,
	limit: Int,
	domain: String,
	result: Regex,
	snippet: Regex,
	target: (Url) -> String?
): List<WebResult> {
	val found = result.findAll(html).toList()
	return found
		.asSequence()
		.mapIndexedNotNull { i, m ->
			val href = HREF.find(m.groupValues[1])?.let { toText(it.groupValues[1]) } ?: return@mapIndexedNotNull null
			val url =
				parseUrl(if (href.startsWith("//")) "https:$href" else href)
					?.let(target)
					?.takeIf {
						(
							it.startsWith(
								"https://"
							) || it.startsWith("http://")
							) && parseUrl(it)?.host?.endsWith(domain) == false
					}
					?: return@mapIndexedNotNull null
			val end = found.getOrNull(i + 1)?.range?.first ?: html.length
			val s = snippet.find(html, m.range.last)?.takeIf { it.range.first < end }
			WebResult(toText(m.groupValues[2]), url, s?.let { toText(it.groupValues[1]) }.orEmpty())
		}.take(limit)
		.toList()
}

private class Page(val url: Url, val html: Boolean, val body: String)

/** Follows redirects manually, re-validating every hop. */
private suspend fun load(url: Url): Page = try {
	withTimeout(TIMEOUT) {
		var u = url
		repeat(MAX_HOPS + 1) {
			noRedirect
				.prepareGet(u) { header(HttpHeaders.UserAgent, UA) }
				.execute { r ->
					val loc = r.headers[HttpHeaders.Location]
					if (r.status.value in 300..399 && loc != null) {
						u = URLBuilder(u).takeFrom(loc).build()
						if (!u.allowed()) failed("Redirect to a forbidden url: $u")
						return@execute null
					}
					if (!r.status.isSuccess()) failed("HTTP ${r.status.value}: $u")
					val t = r.contentType()
					val html = t == null || t.match(ContentType.Text.Html) || t.contentSubtype == "xhtml+xml"
					if (t != null && !html && t.contentType != "text" && !t.contentSubtype.endsWith("json") &&
						!t.contentSubtype.endsWith("xml")
					) {
						unsupported("content type ${t.contentType}/${t.contentSubtype}")
					}
					// shortcut: a charset given only by <meta> is ignored (UTF-8); upgrade: sniff it when such pages matter.
					Page(u, html, r.bodyAsChannel().readBuffer(MAX_BODY).readText(r.charset() ?: Charsets.UTF_8))
				}?.let { return@withTimeout it }
		}
		failed("Too many redirects: $url")
	}
} catch (_: TimeoutCancellationException) {
	failed("Timed out after $TIMEOUT: $url")
}

// shortcut: DNS names resolving to private addresses pass; upgrade: resolve and check via a platform DNS API.
private fun Url.allowed(): Boolean {
	if ((protocol != URLProtocol.HTTP && protocol != URLProtocol.HTTPS) || user != null || password != null) return false
	val h = host.lowercase().trimEnd('.').removeSurrounding("[", "]")
	// IPv6: global unicast 2000::/3 only, which excludes loopback, ULA, link-local, multicast and IPv4-mapped.
	if (':' in h) return h.substringBefore(':').toIntOrNull(16)?.let { it and 0xe000 == 0x2000 } == true
	if ('.' !in h || LOCAL_SUFFIXES.any(h::endsWith)) return false
	if (!IP_LABEL.matches(h.substringAfterLast('.'))) return true
	val o = h.split('.').mapNotNull { s -> s.toIntOrNull()?.takeIf { it in 0..255 } }
	// Only canonical dotted quads: octal, hex and short forms are resolver-dependent.
	if (o.size != 4 || o.joinToString(".") != h) return false
	val (a, b) = o
	return !(
		a == 0 || a == 10 || a == 127 || a >= 224 || (a == 100 && b in 64..127) || (a == 169 && b == 254) ||
			(a == 172 && b in 16..31) || (a == 192 && b == 168)
		)
}

private fun toText(html: String): String = html
	.replace(DROP, "")
	.replace(BLOCK, "\n")
	.replace(TAG, "")
	.replace(ENTITY) { m ->
		val e = m.groupValues[1]
		if (e[0] != '#') {
			ENTITIES[e] ?: m.value
		} else {
			(if (e[1] == 'x' || e[1] == 'X') e.substring(2).toIntOrNull(16) else e.substring(1).toIntOrNull())
				?.takeIf { it in 1..0x10FFFF && it !in 0xD800..0xDFFF }
				?.let {
					if (it < 0x10000) {
						Char(it).toString()
					} else {
						charArrayOf(Char(0xD7C0 + (it shr 10)), Char(0xDC00 or (it and 0x3FF))).concatToString()
					}
				} ?: m.value
		}
	}.replace(SPACES, " ")
	.replace(LINES, "\n")
	.trim()

private fun failed(msg: String): Nothing = throw ApiException(ApiException.Code.Failed, msg)

@Serializable
private class SearchArgs(
	@Doc("Search query")
	val query: String,
	@Doc("Max results, 1..10")
	val limit: Int = 5
)

@Serializable
private class WebResult(
	val title: String,
	@Doc("Pass it to web_fetch")
	val url: String,
	val snippet: String
)

@Serializable
private class FetchArgs(
	@Doc("http or https url")
	val url: String,
	@Doc("Text offset to continue from")
	val offset: Int = 0
)

@Serializable
private class WebPage(
	@Doc("Final url after redirects")
	val url: String,
	val title: String?,
	val text: String,
	@Doc("More text remains after this part")
	val more: Boolean
)
