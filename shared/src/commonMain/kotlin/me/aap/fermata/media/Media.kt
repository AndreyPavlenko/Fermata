package me.aap.fermata.media

import androidx.compose.ui.graphics.vector.ImageVector
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.playlist_add
import fermata.shared.generated.resources.settings_title
import me.aap.fermata.core.service.MediaMeta
import me.aap.fermata.player.Player
import org.jetbrains.compose.resources.StringResource

/**
 * Id format: `<scheme>://<seg>/<seg>/...`, segments encoded with [encodeId].
 * Children don't store the id, it's computed from the parent chain.
 */
interface Media {
	val name: String

	/** Shown until the metadata is loaded, or if it has no title. */
	val title: String get() = name
	val parent: Browsable?
	val provider: MediaProvider get() = parent!!.provider
	val id: String
		get() =
			parent!!.let { p ->
				if (p.parent ==
					null
				) {
					p.id + encodeId(name)
				} else {
					p.id + "/" + encodeId(name)
				}
			}

	/** List icon if there is no cover, null for the default one of the media kind. */
	val listIcon: ImageVector? get() = null

	/** Long-press menu. Override to contribute items, keeping or replacing the default ones. */
	fun menu(host: MediaMenuHost): List<MediaMenuItem> = listOfNotNull(
		MediaMenuItem(Res.string.playlist_add) { host.select(this) },
		// MediaPrefs drops the writes of non-persistent providers.
		if (provider.persistent) MediaMenuItem(Res.string.settings_title) { host.settings(this) } else null
	)
}

class MediaMenuItem(val label: StringResource, val onClick: () -> Unit)

/** The list showing the long-pressed media. */
interface MediaMenuHost {
	/** Starts the multi-selection with [m] selected. */
	fun select(m: Media)

	/** Opens the [MediaPrefs] of [m]. */
	fun settings(m: Media)

	/** Opens the download setup of [m]. */
	fun download(m: Media)
}

interface Browsable : Media {
	suspend fun children(): List<Media>
}

interface Playable : Media {
	suspend fun url(): String

	/** HTTP headers of the playback and download requests. */
	suspend fun headers(): Map<String, String> = emptyMap()

	/** External subtitle tracks, selectable along with the embedded ones. */
	suspend fun subtitles(): List<SubtitleFile> = emptyList()

	/** Ranges in ms, sorted by start, jumped over once per opening. */
	suspend fun skips(): List<LongRange> = emptyList()

	/** Live media has no position, only the last played state is persisted. */
	val live: Boolean get() = false

	/** Plays this media instead of the default player, [url] is not used then. Must be the same instance while active. */
	val player: Player? get() = null

	/** Shown by its own screen; no player route. */
	val ownUi: Boolean get() = false
}

/** Live media with an archive. All times are real epoch ms. */
interface Archived : Playable {
	/** 0 = no archive. */
	suspend fun archiveWindow(): Long

	/** The EPG program containing [time]. */
	suspend fun program(time: Long): Span?

	/** The caller guarantees [start] < now. */
	suspend fun archive(start: Long): Segment
}

class Span(val start: Long, val end: Long, val title: String)

class Segment(val url: String, val start: Long, val end: Long)

/** The provider is the root of its media tree. */
interface MediaProvider : Browsable {
	val scheme: String

	/** If false, [MediaLib.setPosition] persists neither positions nor last played state. */
	val persistent: Boolean get() = true
	override val parent: Browsable? get() = null
	override val provider: MediaProvider get() = this
	override val id: String get() = "$scheme://"

	/** Resolves a non-root [id] of this provider. */
	suspend fun get(id: String): Media?

	suspend fun meta(m: Media): MediaMeta?
}

private const val ID_RESERVED = "%/=\n\r"

fun encodeId(s: String): String = if (s.none { it in ID_RESERVED }) {
	s
} else {
	buildString {
		s.forEach { c ->
			if (c in
				ID_RESERVED
			) {
				append('%').append(
					c.code
						.toString(16)
						.uppercase()
						.padStart(2, '0')
				)
			} else {
				append(c)
			}
		}
	}
}

fun decodeId(s: String): String = if ('%' !in s) {
	s
} else {
	buildString {
		var i = 0
		while (i < s.length) {
			val code = if (s[i] == '%' && i + 3 <= s.length) s.substring(i + 1, i + 3).toIntOrNull(16) else null
			if (code != null) {
				append(code.toChar())
				i += 3
			} else {
				append(s[i++])
			}
		}
	}
}

/** Decoded path segments of [id], excluding the scheme. */
fun idSegments(id: String): List<String> = id
	.substringAfter("://")
	.takeIf(String::isNotEmpty)
	?.split('/')
	?.map(::decodeId)
	.orEmpty()

enum class MediaKind { Audio, Video }

private val audioExt =
	setOf(
		"mp3",
		"flac",
		"ogg",
		"oga",
		"opus",
		"m4a",
		"m4b",
		"aac",
		"wav",
		"wma",
		"ape",
		"wv",
		"mka",
		"ac3",
		"amr",
		"aif",
		"aiff",
		"mpc",
		"dsf"
	)
private val videoExt =
	setOf(
		"mp4",
		"m4v",
		"mkv",
		"webm",
		"avi",
		"mov",
		"flv",
		"ts",
		"m2ts",
		"mts",
		"mpg",
		"mpeg",
		"wmv",
		"3gp",
		"ogv",
		"vob"
	)

fun mediaKind(name: String): MediaKind? = when (name.substringAfterLast('.', "").lowercase()) {
	in audioExt -> MediaKind.Audio
	in videoExt -> MediaKind.Video
	else -> null
}

/** mm:ss, or h:mm:ss when at least one hour. */
fun formatDuration(ms: Long): String {
	val s = ms / 1000
	val mmss = "${(s / 60 % 60).toString().padStart(2, '0')}:${(s % 60).toString().padStart(2, '0')}"
	return if (s >= 3600) "${s / 3600}:$mmss" else mmss
}
