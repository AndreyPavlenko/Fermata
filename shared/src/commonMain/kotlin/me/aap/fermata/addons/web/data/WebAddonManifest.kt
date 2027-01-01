package me.aap.fermata.addons.web.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonTransformingSerializer
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.aap.fermata.web.originMatches
import me.aap.fermata.web.originOf

/** The oldest manifest `api` this host runs. */
const val WEB_ADDON_API_MIN = 1

/** The newest manifest `api` this host runs. */
const val WEB_ADDON_API = 1

/** `addon.json` of a JS addon; [parseManifest] validates it. */
@Serializable
data class WebAddonManifest(
	val id: String,
	val api: Int,
	val name: String,
	val description: String = "",
	val version: String = "",
	val homepage: String? = null,
	val icon: String? = null,
	val site: WebAddonSite? = null,
	val app: WebAddonApp? = null,
	/** The scripts of the hidden background page, in order; a string in `addon.json` is a single script. */
	@Serializable(PathsSerializer::class)
	val background: List<String> = emptyList(),
	/** `host`, `*.domain` (https), either prefixed by `http://` for http, with an optional `:port`: the `fetch` allowlist. */
	val hosts: List<String> = emptyList(),
	/** Only `microphone`. */
	val permissions: List<String> = emptyList(),
	val media: WebAddonMediaConfig? = null,
	val search: WebAddonSearchConfig? = null,
	val home: WebAddonHomeConfig? = null,
	/** http(s) URL patterns the addon opens: the origin as in [hosts], then `*` matches any characters. */
	val links: List<String> = emptyList(),
	val settings: List<WebAddonSetting> = emptyList(),
	val tools: List<WebAddonTool> = emptyList()
) {
	/** The bundle files the manifest refers to. */
	@Transient
	val paths = listOfNotNull(icon, app?.entry) + site?.scripts.orEmpty() + background

	/** [hosts] and the [site] origins: what `fetch` may request. */
	@Transient
	val effectiveHosts = hosts + site?.origins.orEmpty()

	/** The [site] origins as [originMatches] patterns. */
	@Transient
	val originPatterns = site?.origins.orEmpty().map(::hostPattern)

	@Transient
	private val hostPatterns = effectiveHosts.map(::hostPattern)

	/** The [links] as their [originMatches] pattern and the regex of the rest. */
	@Transient
	private val linkPatterns =
		links.map { l ->
			splitOrigin(l).let { (o, r) -> o to Regex(r.split('*').joinToString(".*", transform = Regex::escape)) }
		}

	/** An http(s) [url] of the [links]; a `*` never crosses the origin. */
	fun opens(url: String) = url.none { it == '\\' || it <= ' ' } &&
		originOf(url)?.let { o ->
			splitOrigin(url).second.let { r ->
				linkPatterns.any { (p, rx) ->
					originMatches(p, o) &&
						rx.matches(r)
				}
			}
		} ==
		true

	/** An https [url] of the [site] origins. */
	fun inOrigins(url: String) = url.startsWith("https://") && matches(originPatterns, url)

	/** An http(s) [url] of the [effectiveHosts]. */
	fun allowsHost(url: String) = (url.startsWith("https://") || url.startsWith("http://")) && matches(hostPatterns, url)

	/** The [SecretStore][me.aap.fermata.core.secrets.SecretStore] id of the `secret` setting [key]. */
	fun secretId(key: String) = "addon.$id.$key"
}

/** A remote site the [scripts] are injected in. */
@Serializable
data class WebAddonSite(
	/** An https URL of the [origins]. */
	val entry: String,
	/** `host` or `*.domain`, with an optional `:port`; https is implied. */
	val origins: List<String>,
	val scripts: List<String> = emptyList()
)

/** A bundled UI at `https://<id>.addon/<entry>`. */
@Serializable
data class WebAddonApp(
	val entry: String,
	/** `app` (minimal) or `browser` (with the browser toolbar). */
	val chrome: String = "app"
)

/** A media provider of the background scripts. */
@Serializable
data class WebAddonMediaConfig(
	/** Null for the addon name. */
	val title: String? = null,
	/** Shown in the media library roots. */
	val listed: Boolean = true
)

/** A search provider of the background scripts. */
@Serializable
data class WebAddonSearchConfig(
	/** Null for the addon name. */
	val title: String? = null
)

/** Home rows, set by the page at [refresh] loaded headless, or by the background `home.onRefresh` if null. */
@Serializable
data class WebAddonHomeConfig(val refresh: String? = null)

/**
 * [type] is `bool`, `string`, `number`, `secret`, `choice` or `multi`; the last two pick from [options].
 * A `number` with [min] and [max] is picked by [step]s, default 1; a `secret` has no [default] and is kept in the secret store.
 */
@Serializable
data class WebAddonSetting(
	val key: String,
	val type: String,
	val title: String,
	val description: String? = null,
	val default: JsonElement = JsonNull,
	val options: List<
		@Serializable(OptionSerializer::class)
		WebAddonOption
		> = emptyList(),
	val min: Double? = null,
	val max: Double? = null,
	val step: Double? = null
)

/** A string in `addon.json` is the shorthand of `{"value": string}`. */
@Serializable
data class WebAddonOption(val value: String, val title: String = value)

/** An AI agent tool, exposed as `<id with - replaced by _>_<name>`; see [parseManifest] for the constraints. */
@Serializable
data class WebAddonTool(
	val name: String,
	val description: String,
	/** JSON Schema of the arguments object, passed to the LLM as is. */
	val parameters: JsonObject = NO_PARAMETERS,
	val confirm: Boolean = false,
	/** https URL template of the site; `{param}` is replaced by the URL-encoded top-level primitive argument `param`, or "". */
	val url: String? = null,
	/** Null: only opens [url]; `page`: the visible page computes the result; `background`: the background page, or [url] headless. */
	val handler: String? = null
)

/** The `api` of a manifest is outside [WEB_ADDON_API_MIN]..[WEB_ADDON_API]. */
class IncompatibleAddonException(message: String) : IllegalArgumentException(message)

internal object OptionSerializer : JsonTransformingSerializer<WebAddonOption>(WebAddonOption.serializer()) {
	override fun transformDeserialize(element: JsonElement) =
		if (element is JsonPrimitive) buildJsonObject { put("value", element) } else element
}

private object PathsSerializer : JsonTransformingSerializer<List<String>>(ListSerializer(String.serializer())) {
	override fun transformDeserialize(element: JsonElement) =
		if (element is JsonPrimitive) JsonArray(listOf(element)) else element
}

private val NO_PARAMETERS =
	buildJsonObject {
		put("type", "object")
		put("properties", JsonObject(emptyMap()))
	}
internal const val MANIFEST = "addon.json"
internal val json = Json { ignoreUnknownKeys = true }

/** The installed folder, the `<id>.addon` host and, with `-` replaced by `_`, the tool name prefix. */
private val idRegex = Regex("[a-z]([a-z0-9-]{0,61}[a-z0-9])?")
private val toolRegex = Regex("[a-z][a-z0-9_]*")
private val pathRegex = Regex("[A-Za-z0-9_-][A-Za-z0-9_.-]*(/[A-Za-z0-9_-][A-Za-z0-9_.-]*)*")
private val originRegex = Regex("(\\*\\.)?[a-z0-9-]+(\\.[a-z0-9-]+)+(:\\d{1,5})?")

/** An `http://` host may also be a single-label LAN name. */
private val lanRegex = Regex("(\\*\\.)?[a-z0-9-]+(:\\d{1,5})?")
private val iconExts = setOf("png", "jpg", "jpeg", "webp", "xml")
private val types = setOf("bool", "string", "number", "secret", "choice", "multi")
private val handlers = setOf(null, "page", "background")

/** Of a slider: the steps of a bounded `number` setting. */
private const val MAX_POSITIONS = 1000.0

private fun hostPattern(p: String) = if (p.startsWith("http://")) p else "https://$p"

/** `scheme://authority` of [url] and the rest: the path, query and fragment. */
private fun splitOrigin(url: String) = url.indexOfAny(charArrayOf('/', '?', '#'), url.indexOf("://") + 3).let { i ->
	if (i <
		0
	) {
		url to ""
	} else {
		url.substring(0, i) to url.substring(i)
	}
}

/** Browsers read `\` as `/`, so it would hide the real host from [originOf]. */
private fun matches(patterns: List<String>, url: String) =
	url.none { it == '\\' || it <= ' ' } && originOf(url).let { o -> o != null && patterns.any { originMatches(it, o) } }

fun isValidAddonId(id: String) = idRegex.matches(id)

/** A relative path without `..`, safe to resolve in the addon folder. */
fun isSafePath(path: String) = pathRegex.matches(path) && path.split('/').none { it == ".." }

/**
 * Throws [IncompatibleAddonException] for an `api` this host does not run, else [IllegalArgumentException] for an invalid manifest.
 * The existence of [WebAddonManifest.paths] in the bundle is checked by the caller.
 */
fun parseManifest(text: String): WebAddonManifest {
	val invalid = { e: Throwable -> throw IllegalArgumentException("Invalid addon.json: ${e.message}") }
	val o = runCatching { json.parseToJsonElement(text).jsonObject }.getOrElse(invalid)
	// Before decoding the rest: another api may change what the fields mean.
	val api = (o["api"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
	require(api != null && api >= 1) { "Invalid api" }
	if (api !in WEB_ADDON_API_MIN..WEB_ADDON_API) {
		val name = (o["name"] as? JsonPrimitive)?.content ?: "The addon"
		throw IncompatibleAddonException(
			if (api >
				WEB_ADDON_API
			) {
				"$name requires a newer Fermata"
			} else {
				"$name is too old for this Fermata"
			}
		)
	}
	val m = runCatching { json.decodeFromJsonElement<WebAddonManifest>(o) }.getOrElse(invalid)
	require(isValidAddonId(m.id)) { "Invalid addon id: ${m.id}" }
	require(m.name.isNotBlank()) { "No addon name" }
	require(m.homepage == null || m.homepage.startsWith("https://")) { "Homepage must be https" }
	require(m.site != null || m.app != null || m.background.isNotEmpty()) { "No site, app or background" }
	require(m.site == null || m.app == null) { "Addon cannot have both site and app" }
	m.site?.let { s ->
		require(s.origins.isNotEmpty() && s.origins.all(originRegex::matches)) { "Invalid site origins" }
		require(m.inOrigins(s.entry)) { "Not in the origins: ${s.entry}" }
	}
	require(m.app == null || m.app.chrome == "app" || m.app.chrome == "browser") { "Invalid app chrome: ${m.app?.chrome}" }
	require(m.paths.all(::isSafePath)) { "Invalid file path" }
	require(m.icon == null || m.icon.substringAfterLast('.').lowercase() in iconExts) { "Unsupported icon: ${m.icon}" }
	require(
		m.hosts.all { h ->
			h.removePrefix("http://").let { originRegex.matches(it) || (it != h && lanRegex.matches(it)) }
		}
	) { "Invalid hosts" }
	require(m.permissions.all { it == "microphone" }) { "Unknown permission" }
	require(m.background.isNotEmpty() || (m.media == null && m.search == null)) { "Media and search need a background" }
	m.home?.let { h ->
		require(if (h.refresh == null) m.background.isNotEmpty() else m.inOrigins(h.refresh)) { "Invalid home refresh" }
	}
	require(
		m.links.all { l ->
			val h = splitOrigin(l).first.substringAfter("://")
			l.none { c -> c == '\\' || c <= ' ' } &&
				(
					(l.startsWith("https://") && originRegex.matches(h)) ||
						(l.startsWith("http://") && (originRegex.matches(h) || lanRegex.matches(h)))
					)
		}
	) { "Invalid links" }
	require(m.settings.distinctBy { it.key }.size == m.settings.size) { "Duplicate setting" }
	m.settings.forEach { s ->
		require(s.type in types && s.key.isNotBlank()) { "Invalid setting ${s.key}" }
		val lo = s.min
		val hi = s.max
		val d = s.default
		when (s.type) {
			"secret" -> {
				require(d is JsonNull) { "The secret ${s.key} has a default" }
			}

			"number" -> {
				require(
					(s.step == null || s.step > 0) && (lo == null || hi == null || (hi - lo) / (s.step ?: 1.0) in 1.0..MAX_POSITIONS)
				) { "Invalid range of ${s.key}" }
				require(
					d is JsonNull ||
						(d as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull?.let {
							(lo == null || it >= lo) && (hi == null || it <= hi)
						} == true
				) { "Invalid default of ${s.key}" }
			}
		}
	}
	require(m.tools.size <= 16 && m.tools.distinctBy { it.name }.size == m.tools.size) { "Too many or duplicate tools" }
	m.tools.forEach { t ->
		// Exposed as `<id>_<name>`: a valid AppApi tool name, at most 64 chars for the LLM APIs.
		require(toolRegex.matches(t.name) && m.id.length + t.name.length < 64) { "Invalid tool name: ${t.name}" }
		require(t.description.isNotBlank() && t.description.length <= 1024) { "Invalid description of the tool ${t.name}" }
		require(
			t.parameters["type"] == JsonPrimitive("object") && t.parameters
				.toString()
				.encodeToByteArray()
				.size <= 8192
		) {
			"Invalid parameters of the tool ${t.name}"
		}
		require(
			t.handler in handlers &&
				when (t.handler) {
					null -> t.url != null
					"page" -> m.site != null || m.app != null
					else -> t.url != null || m.background.isNotEmpty()
				}
		) { "Invalid handler of the tool ${t.name}" }
		require(t.url == null || m.inOrigins(t.url)) { "Not in the origins: ${t.url}" }
		// After the origin, so the arguments cannot change it.
		require(
			t.url == null || t.url.indexOf('{').let { i -> i < 0 || t.url.indexOfAny(charArrayOf('/', '?', '#'), 8) in 1..<i }
		) {
			"A placeholder in the origin of the tool ${t.name}"
		}
	}
	return m
}
