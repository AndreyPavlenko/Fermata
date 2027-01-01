package me.aap.fermata.player

import kotlin.jvm.JvmInline
import kotlinx.coroutines.flow.StateFlow
import me.aap.fermata.core.service.MediaMeta
import me.aap.fermata.core.util.monotonicNanos

interface Player {
	val state: StateFlow<State>

	/** Requests the audio focus itself, so the app must not compete for it. */
	val ownFocus: Boolean get() = false

	data class State(
		val status: Status = Status.Idle,
		val uri: String = "",
		val title: String = "",
		/** Shown under [title], set by custom (non-media) players only. */
		val subtitle: String = "",
		val durationMs: Long = 0L,
		val positionMs: Long = 0L,
		val seekTargetMs: Long? = null,
		val videoTracks: List<String> = emptyList(),
		val videoTrack: Int = 0,
		val audioTracks: List<AudioTrack> = emptyList(),
		val audioTrack: Int = 0,
		val audioDelayMs: Long = 0L,
		val speed: Float = 1f,
		val subTracks: List<SubTrack> = emptyList(),
		/** Shown subtitle tracks, null = none; [subTrack2] is the secondary (yellow, above). */
		val subTrack: TrackId? = null,
		val subTrack2: TrackId? = null,
		val volume: Float = 1f,
		val error: String? = null,
		val subtitleError: String? = null,
		/** Language of the generated subtitles [Player.translateSubtitles] has no model for. */
		val translationMissing: String? = null,
		/** Recording from the microphone, the transient audio focus loss is expected. */
		val listening: Boolean = false,
		/** A new media session: bumped by every open, stop and replay after the end. */
		val epoch: Long = 0L,
		/** [monotonicNanos] when [positionMs] was sampled; 0 if the player does not support extrapolation. */
		val positionAtNanos: Long = 0L,
		val seekable: Boolean = false,
		val live: Boolean = false,
		val bufferingPct: Int = 100,
		/** The player is stuck in a native call (e.g. a wedged decoder); it is not unblocked. */
		val stalled: Boolean = false,
		/** Bumped when any subtitle track's cues change; read them by [Player.cues]. */
		val cuesVersion: Long = 0L,
		/** Display size of the video, 0 if unknown. */
		val videoWidth: Int = 0,
		val videoHeight: Int = 0,
		/** Non-null iff [status] is Error; [error] carries its message. */
		val errorInfo: PlayerError? = null
	) {
		val isPlaying get() = status == Status.Playing

		/** [positionMs] extrapolated to [nowNanos] while playing. */
		fun currentPositionMs(nowNanos: Long = monotonicNanos()): Long {
			if (status != Status.Playing || positionAtNanos == 0L || seekTargetMs != null) return positionMs
			val pos = positionMs + ((nowNanos - positionAtNanos).coerceAtLeast(0L) * speed.toDouble() / 1_000_000).toLong()
			return if (durationMs > 0L) pos.coerceAtMost(durationMs) else pos
		}

		enum class Status { Idle, Buffering, Playing, Paused, Ended, Error }
	}

	/** Plays [item] as a new epoch, prerolled at its start position and selection. */
	fun open(item: MediaItem)

	fun play()

	fun pause()

	fun stop()

	fun seekTo(posMs: Long)

	/** Replaces the selection of the opened media; reported back by [State]. */
	fun select(selection: TrackSelection) {}

	/** Caps adaptive streams at [bps] (0 = unlimited), e.g. for a preview. */
	fun setMaxBitrate(bps: Int) {}

	/**
	 * Caps adaptive video variants at a [width] x [height] display in landscape (0 = unlimited per axis); an explicit
	 * track pick wins.
	 */
	fun setMaxVideoSize(width: Int, height: Int) {}

	fun setAudioDelay(delayMs: Long)

	fun setSpeed(speed: Float)

	fun setVolume(volume: Float)

	/** A native window bound to the video sink by [attach]. */
	interface Attachment {
		/** Redraws the last frame, e.g. after a resize while paused. */
		fun expose() = Unit

		/** Unbinds the window; false if the renderer did not let go within [timeoutMs] (released later). */
		fun detach(timeoutMs: Long = 1000L): Boolean
	}

	/**
	 * Binds the native window [handle] (the player takes its own reference); null if unsupported or released.
	 * [parkingHandle] replaces it on detach where the renderer cannot take 0 (X11).
	 */
	fun attach(handle: Long, parkingHandle: Long = 0L): Attachment? = null

	/** Subtitle font size in percent of the default. */
	fun setSubtitleScale(scale: Int) {}

	/** Video scaling mode. */
	fun setVideoScale(scale: VideoScale) {}

	fun generateSubtitles(modelPath: String, vadModelPath: String, lang: String, useGpu: Boolean, lookaheadMs: Int)

	/** Adds the external subtitle file [uri] as the text track [TrackId.external] of it; null if unsupported. */
	fun addSubTrack(
		uri: String,
		lang: String = "",
		headers: Map<String, String> = emptyMap(),
		name: String = ""
	): TrackId? = null

	/**
	 * Translates the subtitle track [src] (in [srcLang], empty = detected) to [lang] (empty = off) as
	 * [TrackId.translated] by [translator] with its models in [modelsDir].
	 */
	fun translateSubtitles(
		translator: String,
		modelsDir: String,
		lang: String,
		src: TrackId = TrackId.Generated,
		srcLang: String = ""
	) {}

	/** Appends [cues] to the track [trackId] of the opened media, e.g. a translation. */
	fun addCues(trackId: TrackId, cues: List<SubCue>) {}

	/** Replaces the cues of [trackId] by the complete subtitle file [uri]. */
	fun setTrackFile(trackId: TrackId, uri: String) {}

	/**
	 * Append log of a subtitle track's cues, in arrival order: [cues] from [fromIndex] up to [CueSlice.nextIndex].
	 * A [CueSlice.generation] other than the known [generation] (0 = any) means the track was replaced, read from 0.
	 */
	data class CueSlice(val generation: Long, val nextIndex: Int, val cues: List<SubCue>)

	/** Cues of [trackId] of the opened media from [fromIndex] on; any thread. */
	fun cues(trackId: TrackId, fromIndex: Int, generation: Long = 0L): CueSlice =
		CueSlice(generation, fromIndex, emptyList())

	fun release()

	/** Moves to the next/previous part of the opened media; false if unsupported. */
	fun skip(forward: Boolean): Boolean = false
}

/**
 * A subtitle track: `emb:<n>` (embedded stream n), `ext:<hash of the uri>` (external file), `gen` (Whisper) or
 * `tr:<source id>:<lang>` (translation of the source).
 */
@JvmInline
value class TrackId(val value: String) {
	val isEmbedded get() = value.startsWith("emb:")
	val isExternal get() = value.startsWith("ext:")
	val isGenerated get() = value == "gen"
	val isTranslated get() = value.startsWith("tr:")

	/** Source of a translated track, else null. */
	val source get() = if (isTranslated) TrackId(value.substring(3, value.lastIndexOf(':'))) else null

	/** The generated track or its translation: Whisper runs for them. */
	val fromGenerated get() = isGenerated || source?.isGenerated == true

	/** Target language of a translated track, else empty. */
	val lang get() = if (isTranslated) value.substringAfterLast(':') else ""

	companion object {
		val Generated = TrackId("gen")

		fun embedded(index: Int) = TrackId("emb:$index")

		fun external(uri: String): TrackId {
			// Deterministic 64-bit FNV-1a hex hash so same-language external files never collide.
			var h = -0x340d631b7bdddcdbL // 0xcbf29ce484222325UL
			for (b in uri.encodeToByteArray()) {
				h = (h xor (b.toLong() and 0xffL)) * 0x100000001b3L
			}
			return TrackId("ext:${h.toULong().toString(16).padStart(16, '0')}")
		}

		fun translated(source: TrackId, lang: String) = TrackId("tr:${source.value}:$lang")
	}
}

/** Streams of a media: -1 deselects video or audio (e.g. a muted preview); null subtitles are off. */
data class TrackSelection(
	val videoTrack: Int = 0,
	/** null uses the player's default; -1 deselects audio; otherwise the track index. */
	val audioTrack: Int? = null,
	val subPrimary: TrackId? = null,
	val subSecondary: TrackId? = null
) {
	val fromGenerated get() = subPrimary?.fromGenerated == true || subSecondary?.fromGenerated == true
}

/** What [Player.open] plays: [headers] go with every HTTP request; [cuesKey] is the stable media identity of its cues. */
data class MediaItem(
	val uri: String,
	val headers: Map<String, String> = emptyMap(),
	val startMs: Long = 0L,
	val selection: TrackSelection = TrackSelection(),
	/** Metadata, for remote receivers. */
	val meta: MediaMeta? = null,
	val cuesKey: String = uri
)

/** Plain text cue; [slot] 0 is the primary track, 1 the secondary (0 when read by [Player.cues]). Times are stream-time ms. */
data class SubCue(val slot: Int, val startMs: Long, val endMs: Long, val text: String)

data class AudioTrack(val index: Int, val lang: String, val codec: String, val name: String) {
	val label get() = name.ifEmpty { lang } + if (codec.isNotEmpty()) " ($codec)" else ""
}

data class SubTrack(val id: TrackId, val lang: String, val isText: Boolean = false, val name: String = "")

/** Why playback failed; a [recoverable] one (e.g. a network error) may succeed on retry. */
data class PlayerError(val domain: Domain, val code: Int = 0, val recoverable: Boolean = false, val message: String) {
	enum class Domain { Network, Codec, Source, Pipeline, Released }
}

fun interface PlayerFactory {
	fun create(): Player
}
