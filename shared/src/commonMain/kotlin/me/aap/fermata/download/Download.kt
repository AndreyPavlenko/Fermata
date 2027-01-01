package me.aap.fermata.download

import kotlinx.coroutines.Job
import kotlinx.serialization.Serializable
import me.aap.fermata.media.Cue
import me.aap.fermata.media.SubtitleFile

@Serializable
data class DownloadSource(
	val url: String,
	val title: String,
	/** Subtitle files known to the caller, downloadable over HTTP. */
	val subtitles: List<SubtitleFile> = emptyList(),
	/** Epoch ms the live programme ends at; 0 if unknown. */
	val endMs: Long = 0,
	/** HTTP headers of the media and subtitle requests. */
	val headers: Map<String, String> = emptyMap()
)

enum class StreamKind { Video, Audio, Subtitle }

/** [id] is opaque and unique within a [StreamInfo]. */
data class StreamDesc(
	val id: String,
	val kind: StreamKind,
	val lang: String = "",
	val codec: String = "",
	val name: String = "",
	val width: Int = 0,
	val height: Int = 0,
	val bitrate: Long = 0,
	/** Text subtitle: saved as a separate file. Other subtitles are muxed into the MKV. */
	val text: Boolean = false
)

class StreamInfo(
	val streams: List<StreamDesc>,
	/** 0 if unknown. */
	val durationMs: Long = 0,
	val live: Boolean = false,
	/** Extension of the plain HTTP file; null if the source is not one. */
	val fileExt: String? = null,
	val size: Long = 0
)

interface DownloadEngine {
	/** Streams of [url], requested with [headers]; HLS variants are separate Video entries. Leaves fileExt/size default. */
	suspend fun probe(url: String, headers: Map<String, String>): StreamInfo

	/**
	 * Remuxes the [streams] (from [probe] of [url], at most one HLS variant) of [url], requested with [headers], into the
	 * Matroska file [mkv]. Text subtitle streams are written as SubRip to [subFile] instead. Completing [stop] finalizes the
	 * files (live recording); cancellation aborts. [onProgress]: percent or -1 if unknown, bytes written. Files are
	 * locations of [me.aap.fermata.core.fs.Vfs], all of one file system; a text subtitle file is empty or missing if its
	 * stream got no data.
	 */
	suspend fun remux(
		url: String,
		headers: Map<String, String>,
		streams: List<StreamDesc>,
		mkv: String,
		subFile: (StreamDesc) -> String,
		stop: Job,
		onProgress: (Int, Long) -> Unit
	)

	/** Recognizes the speech of the first audio stream of [file], a location of [me.aap.fermata.core.fs.Vfs]. */
	suspend fun transcribe(
		file: String,
		modelPath: String,
		vadModelPath: String,
		lang: String,
		useGpu: Boolean,
		onProgress: (Int) -> Unit
	): List<Cue>

	/**
	 * Translates consecutive [texts] from [src] to [tgt] (ISO 639-1), one result per text. [translator] and [modelsDir]:
	 * `impl` and `path` of a [me.aap.fermata.player.subtitles.TranslatorEngine]. [before]: the preceding
	 * (source, translation) pairs, oldest first.
	 */
	suspend fun translate(
		translator: String,
		modelsDir: String,
		texts: List<String>,
		src: String,
		tgt: String,
		before: List<Pair<String, String>>
	): List<String>

	/**
	 * Re-encodes the video of [file] to H.264 with the text subtitle files [subs] (1 or 2, SubRip or WebVTT; the second is
	 * the secondary one, as in the player) burnt in at [scale] percent of the default size, into the Matroska file [out];
	 * the other streams are copied. [onProgress]: percent or -1 if unknown. Files are locations of
	 * [me.aap.fermata.core.fs.Vfs]; [file] and [subs] are of one file system.
	 */
	suspend fun burn(file: String, subs: List<String>, scale: Int, out: String, onProgress: (Int) -> Unit)
}

lateinit var downloadEngine: DownloadEngine

fun installDownloadEngine(e: DownloadEngine) {
	downloadEngine = e
}

class DownloadSpec(
	val source: DownloadSource,
	val info: StreamInfo,
	/** A location of [me.aap.fermata.core.fs.Vfs]. */
	val dir: String,
	/** File name without extension. */
	val name: String,
	/** Selected [StreamDesc.id]s. */
	val streams: Set<String>,
	/** Speech recognition language, "auto" to detect; null: no recognition. */
	val generate: String? = null,
	/** Target languages to translate the subtitles to. */
	val translate: List<String> = emptyList(),
	/** Live recording time; 0: unlimited. */
	val limitMs: Long = 0,
	/** Burn the text subtitles, at most 2, into the video instead of saving them as files. */
	val burn: Boolean = false
)

enum class DownloadPhase { Downloading, Recognizing, Translating, Burning, Done, Failed, Cancelled }

data class DownloadState(
	val phase: DownloadPhase = DownloadPhase.Downloading,
	/** -1 if unknown. */
	val percent: Int = -1,
	val bytes: Long = 0,
	/** With [DownloadPhase.Done]: the video is saved, the subtitles step failed. */
	val error: String? = null
)
