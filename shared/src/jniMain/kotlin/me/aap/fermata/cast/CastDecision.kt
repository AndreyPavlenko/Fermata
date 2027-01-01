package me.aap.fermata.cast

import me.aap.fermata.player.SubTrack
import me.aap.fermata.player.TrackSelection

/** How the receiver gets the media. */
internal sealed interface CastMode {
	/** As is (the URL or the shared file), with a [sidecar] WebVTT of the shown external tracks. */
	data class Direct(val sidecar: Boolean) : CastMode

	/** Streamed as HLS: text subtitles as a WebVTT rendition, or [burnIn] with the video transcoded. */
	data class Hls(val burnIn: Boolean) : CastMode
}

/**
 * The first matching row: HLS when the media needs [headers], is neither a [shareable] regular file nor [http], has no
 * receiver [contentType] (called only then), [failed] directly before, plays a non-default video or audio track, shows a
 * bitmap or a growing (not external) text track; else as is, with the shown external tracks as a sidecar.
 * Bitmaps are always burnt in, text tracks only with [burnIn] ([S1] fallback).
 */
internal inline fun castMode(
	headers: Boolean,
	shareable: Boolean,
	http: Boolean,
	failed: Boolean,
	selection: TrackSelection,
	subTracks: List<SubTrack>,
	burnIn: Boolean,
	contentType: () -> String?
): CastMode {
	val shown = listOfNotNull(selection.subPrimary, selection.subSecondary)
	val bitmap = shown.any { id -> subTracks.any { it.id == id && !it.isText } }
	val hls = CastMode.Hls(burnIn = bitmap || (burnIn && shown.isNotEmpty()))
	return when {
		failed || headers || (!shareable && !http) -> hls
		contentType() == null -> hls
		selection.videoTrack != 0 || (selection.audioTrack ?: 0) != 0 -> hls
		bitmap || shown.any { !it.isExternal } -> hls
		else -> CastMode.Direct(sidecar = shown.isNotEmpty())
	}
}
