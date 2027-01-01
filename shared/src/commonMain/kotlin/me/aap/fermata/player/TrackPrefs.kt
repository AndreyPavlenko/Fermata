package me.aap.fermata.player

import kotlin.jvm.JvmName
import me.aap.fermata.core.prefs.Codec
import me.aap.fermata.core.prefs.Level
import me.aap.fermata.core.prefs.Setting
import me.aap.fermata.core.prefs.setting

/** A track choice: [id] (null = off; audio tracks are [TrackId.embedded]) and [sig] to find it again if the layout changes. */
data class TrackRef(val id: TrackId?, val sig: String = "")

// "id|sig". Before TrackIds the id was an index: -1 off, -2 generated, embedded >= 0; the translation (-3) and
// external (>= 1000) ones are not found again.
private val trackCodec =
	Codec<TrackRef?>(
		{ s ->
			val id = s.substringBefore('|')
			val sig = s.substringAfter('|', "")
			when (val index = id.toIntOrNull()) {
				null -> TrackRef(id.takeIf(String::isNotEmpty)?.let(::TrackId), sig)
				-1 -> TrackRef(null, sig)
				-2 -> TrackRef(TrackId.Generated, sig)
				in 0..<1_000 -> TrackRef(TrackId.embedded(index), sig)
				else -> null
			}
		},
		{ it?.let { "${it.id?.value.orEmpty()}|${it.sig}" }.orEmpty() }
	)

/** Preferred track languages, empty = none. */
val AudioLang = setting("audioLang", "")
val SubLang = setting("subLang", "")
val AudioSelector = setting("audioSelector", "")
val SubSelector = setting("subSelector", "")

/** Non-blank patterns in priority order, with null for each invalid pattern. */
internal fun selectorPatterns(selector: String): Sequence<Regex?> =
	selector.lineSequence().filterNot(String::isBlank).map {
		runCatching { Regex(it, RegexOption.IGNORE_CASE) }.getOrNull()
	}

/** Subtitle size, percent of the default. */
val SubtitleScale = setting("subtitleScale", 100)
val SubtitleScales = listOf(50, 75, 100, 125, 150, 200)
val VideoScalePref = Setting("videoScale", VideoScale.BestFit, Codec.enum<VideoScale>())
val AudioTrackPref = Setting("audioTrack", null, trackCodec, Level.Item)
val SubTrackPref = Setting("subTrack", null, trackCodec, Level.Item)
val SubTrack2Pref = Setting("subTrack2", null, trackCodec, Level.Item)

val AudioTrack.sig get() = "$lang|$codec|$name"
val SubTrack.sig get() = "$lang|$isText"

val AudioTrack.text get() = buildString {
	append(lang)
	if (name.isNotEmpty()) append(" $name")
	if (codec.isNotEmpty()) append(" ($codec)")
}.trim()

val SubTrack.text get() = if (lang == name || name.isEmpty()) {
	lang
} else if (lang.isEmpty()) {
	name
} else {
	"$lang $name"
}

internal fun List<AudioTrack>.restore(ref: TrackRef?) =
	restoreTrack(this, ref, { TrackId.embedded(it.index) }, AudioTrack::sig)?.index

@JvmName("restoreSub")
internal fun List<SubTrack>.restore(ref: TrackRef?) = restoreTrack(this, ref, SubTrack::id, SubTrack::sig)?.id

/** The saved track if its signature matches, else the first track with it, else null. */
private fun <T> restoreTrack(tracks: List<T>, ref: TrackRef?, id: (T) -> TrackId, sig: (T) -> String): T? =
	ref?.let { r ->
		tracks.firstOrNull { id(it) == r.id && sig(it) == r.sig } ?: tracks.firstOrNull { sig(it) == r.sig }
	}
