package me.aap.fermata.addons.web.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonTransformingSerializer
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.doubleOrNull
import me.aap.fermata.media.Playable
import me.aap.fermata.media.SubtitleFile
import me.aap.fermata.media.encodeId

/** An external subtitle track of a [WebMedia]. */
@Serializable
data class WebSubtitle(val url: String, val lang: String = "", val label: String? = null)

@Serializable
data class WebSkip(
	@Serializable(MsSerializer::class)
	val startMs: Long,
	@Serializable(MsSerializer::class)
	val endMs: Long
)

/**
 * The JS `Media` of `player.play`, `media.provide`, `search.provide`, `home.set` and `download`; [webMedia] validates it.
 * [id] is unique within the addon, the same media of all of them, see [mediaId]; [kind] is `folder`, `video` or `audio`;
 * [url] null: resolved by the background.
 */
@Serializable
data class WebMedia(
	val id: String,
	val title: String,
	val kind: String = "video",
	val subtitle: String? = null,
	val description: String? = null,
	val artwork: String? = null,
	@Serializable(MsSerializer::class)
	val durationMs: Long = 0,
	@Serializable(MsSerializer::class)
	val positionMs: Long = 0,
	val live: Boolean = false,
	val archived: Boolean = false,
	val url: String? = null,
	val headers: Map<String, String> = emptyMap(),
	val subtitles: List<WebSubtitle> = emptyList(),
	val skip: List<WebSkip> = emptyList(),
	/** Epoch ms a live programme ends at; 0 if unknown. */
	@Serializable(MsSerializer::class)
	val endMs: Long = 0,
	/** A site URL, a `https://<id>.addon/` URL or a [mediaId], opened from a home row. */
	val link: String? = null,
	/** Opaque, echoed back in the `player` events. */
	val data: JsonElement? = null
) {
	val subtitleFiles get() = subtitles.map { SubtitleFile(it.url, it.lang, it.label.orEmpty()) }
}

/** A playable of an addon made of [media]; its `player` events go to the addon of its provider. */
interface WebPlayable : Playable {
	val media: WebMedia
}

/** Of the native media of the addon, `addon-<id>`. */
val WebAddonManifest.mediaScheme get() = "addon-$id"

/** The native id of the [WebMedia.id] [media]. */
fun WebAddonManifest.mediaId(media: String) = "$mediaScheme://${encodeId(media)}"

/** Media, subtitle and download URLs: http(s), LAN hosts included; `file:`, `content:`, `javascript:`, `data:`... are rejected. */
fun isMediaUrl(url: String) = (url.startsWith("https://") || url.startsWith("http://")) &&
	url.length <= MAX_URL &&
	url.substringAfter("://").firstOrNull().let { it != null && it != '/' } &&
	url.none { it <= ' ' || it == '\\' }

/** The validated untrusted JS media [e]; throws [IllegalArgumentException] if invalid, drops an unsupported [WebMedia.artwork]. */
fun webMedia(e: JsonElement): WebMedia {
	val m =
		runCatching {
			mediaJson.decodeFromJsonElement<WebMedia>(e)
		}.getOrElse { throw IllegalArgumentException("Invalid media: ${it.message}") }
	require(m.id.isNotBlank() && m.id.length <= MAX_ID) { "Invalid media id" }
	require(m.kind in kinds) { "Invalid media kind: ${m.kind}" }
	require(m.url == null || isMediaUrl(m.url)) { "Unsupported media url: ${m.url}" }
	require(m.subtitles.all { isMediaUrl(it.url) }) { "Unsupported subtitle url" }
	require(m.skip.size <= MAX_SKIPS && m.skip.all { it.startMs >= 0 && it.startMs < it.endMs }) { "Invalid skip ranges" }
	require(
		m.headers.size <= MAX_HEADERS &&
			m.headers.all { (k, v) -> headerName.matches(k) && v.length <= MAX_URL && v.none { it < ' ' } }
	) { "Invalid media headers" }
	return m.copy(
		title =
			m.title
				.trim()
				.take(MAX_TITLE)
				.ifEmpty { m.id.take(MAX_TITLE) },
		subtitle = m.subtitle?.take(MAX_TITLE),
		description = m.description?.take(MAX_DESCRIPTION),
		artwork = m.artwork?.takeIf(::isMediaUrl),
		durationMs = m.durationMs.coerceAtLeast(0),
		positionMs = m.positionMs.coerceAtLeast(0)
	)
}

/** JS numbers: a fractional ms value is truncated. */
private object MsSerializer : JsonTransformingSerializer<Long>(Long.serializer()) {
	override fun transformDeserialize(element: JsonElement) =
		(element as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull?.let { JsonPrimitive(it.toLong()) } ?: element
}

// JS sends null for absent fields.
private val mediaJson =
	Json {
		ignoreUnknownKeys = true
		coerceInputValues = true
	}
private val kinds = setOf("folder", "video", "audio")
private val headerName = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")
private const val MAX_HEADERS = 32
private const val MAX_SKIPS = 1000
internal const val MAX_ID = 512
internal const val MAX_TITLE = 200
internal const val MAX_DESCRIPTION = 1000
internal const val MAX_URL = 8192
