package me.aap.fermata.download

import java.util.concurrent.atomic.AtomicLongArray
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import me.aap.fermata.core.fs.Vfs
import me.aap.fermata.media.Cue
import me.aap.fermata.player.GstPlayer
import me.aap.fermata.player.fetchHlsVariants
import me.aap.fermata.player.toNativeHeaders

private const val HLS = "hls:"
private const val PROGRESS_MS = 500L
private const val TRANSLATOR_IDLE_MS = 60_000L

/**
 * Native calls poll Thread.isInterrupted, so runInterruptible cancellation aborts them. They exchange the stop request
 * and progress through an AtomicLongArray: [0] stop, [1] percent, [2] bytes.
 */
object GstDownloadEngine : DownloadEngine {
	private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
	private var idle: Job? = null // guarded by this

	init {
		GstPlayer.preload()
	}

	override suspend fun probe(url: String, headers: Map<String, String>): StreamInfo = runInterruptible(Dispatchers.IO) {
		val a = nativeProbe(url, headers.toNativeHeaders())
		val streams =
			a.asList().drop(3).chunked(9) { f ->
				StreamDesc(
					f[0],
					when (f[1]) {
						"V" -> StreamKind.Video
						"A" -> StreamKind.Audio
						else -> StreamKind.Subtitle
					},
					f[2],
					f[3],
					f[4],
					f[5].toInt(),
					f[6].toInt(),
					f[7].toLong(),
					f[8] == "1"
				)
			}
		// hlsdemux2 only reports the current variant; the master playlist lists all.
		val variants =
			if (a[2] == "1") {
				fetchHlsVariants(url, headers)
					.map { v ->
						val size =
							v.label
								.split('x')
								.mapNotNull { it.toIntOrNull() }
								.takeIf { it.size == 2 }
						StreamDesc(
							HLS + v.bitrate,
							StreamKind.Video,
							name = v.label,
							width = size?.get(0) ?: 0,
							height = size?.get(1) ?: 0,
							bitrate = v.bitrate
						)
					}.distinctBy { it.id }
			} else {
				emptyList()
			}
		StreamInfo(
			if (variants.isEmpty()) streams else variants + streams.filter { it.kind != StreamKind.Video },
			a[0].toLong(),
			a[1] == "1"
		)
	}

	override suspend fun remux(
		url: String,
		headers: Map<String, String>,
		streams: List<StreamDesc>,
		mkv: String,
		subFile: (StreamDesc) -> String,
		stop: Job,
		onProgress: (Int, Long) -> Unit
	) {
		val (variants, other) = streams.partition { it.id.startsWith(HLS) }
		require(variants.size <= 1) { "Only one HLS variant can be remuxed" }
		val ids = other.map { it.id }.toTypedArray()
		val bitrate =
			variants
				.firstOrNull()
				?.id
				?.removePrefix(HLS)
				?.toLong() ?: 0
		val ctl = AtomicLongArray(3)
		val stopped = stop.invokeOnCompletion { ctl.set(0, 1) }
		try {
			tracked({ onProgress(ctl.get(1).toInt(), ctl.get(2)) }) {
				Vfs.of(mkv).native(listOf(mkv) + other.filter { it.text }.map(subFile), true) { f ->
					var i = 0
					val subs = other.map { if (it.text) f[++i] else "" }.toTypedArray()
					nativeRemux(url, headers.toNativeHeaders(), ids, subs, bitrate, f[0], ctl)
				}
			}
		} finally {
			stopped.dispose()
		}
	}

	override suspend fun transcribe(
		file: String,
		modelPath: String,
		vadModelPath: String,
		lang: String,
		useGpu: Boolean,
		onProgress: (Int) -> Unit
	): List<Cue> {
		val ctl = AtomicLongArray(2)
		return tracked({ onProgress(ctl.get(1).toInt()) }) {
			Vfs.of(file).native(listOf(file), false) { nativeTranscribe(it[0], modelPath, vadModelPath, lang, useGpu, ctl) }
		}.asList().chunked(4) { Cue(it[0].toLong(), it[1].toLong(), it[3], it[2]) }
	}

	override suspend fun translate(
		translator: String,
		modelsDir: String,
		texts: List<String>,
		src: String,
		tgt: String,
		before: List<Pair<String, String>>
	): List<String> = if (texts.isEmpty()) {
		emptyList()
	} else {
		synchronized(this) { idle?.cancel() }
		try {
			val pairs = before.flatMap { it.toList() }.toTypedArray()
			withContext(Dispatchers.IO) {
				nativeTranslate(translator, modelsDir, texts.toTypedArray(), src, tgt, pairs).asList()
			}
		} finally {
			// Batches of one task come in sequence: keep the models loaded between them.
			synchronized(this) {
				idle?.cancel()
				idle =
					scope.launch {
						delay(TRANSLATOR_IDLE_MS)
						nativeReleaseTranslator()
					}
			}
		}
	}

	override suspend fun burn(file: String, subs: List<String>, scale: Int, out: String, onProgress: (Int) -> Unit) {
		val ctl = AtomicLongArray(3)
		tracked({ onProgress(ctl.get(1).toInt()) }) {
			Vfs.of(file).native(listOf(file) + subs, false) { f ->
				Vfs.of(out).native(listOf(out), true) { nativeBurn(f[0], f.drop(1).toTypedArray(), scale, it[0], ctl) }
			}
		}
	}

	private suspend fun <T> tracked(report: () -> Unit, block: () -> T): T = coroutineScope {
		val poll =
			launch {
				while (true) {
					delay(PROGRESS_MS)
					report()
				}
			}
		try {
			runInterruptible(Dispatchers.IO, block)
		} finally {
			poll.cancel()
		}
	}

	/** [durationMs, live, hls, then id, kind (V, A, S), lang, codec, name, width, height, bitrate, text per stream]. */
	private external fun nativeProbe(uri: String, headers: Array<String>): Array<String>

	/**
	 * Files are paths, `fd://N` or URIs. [subs]: SubRip file of each of [ids], empty to mux the stream. [bitrate]: the HLS
	 * variant, 0 for none.
	 */
	private external fun nativeRemux(
		uri: String,
		headers: Array<String>,
		ids: Array<String>,
		subs: Array<String>,
		bitrate: Long,
		mkv: String,
		ctl: AtomicLongArray
	)

	/** [startMs, endMs, lang, text] per cue. */
	private external fun nativeTranscribe(
		file: String,
		model: String,
		vad: String,
		lang: String,
		gpu: Boolean,
		ctl: AtomicLongArray
	): Array<String>

	/** Files are paths, `fd://N` or URIs. */
	private external fun nativeBurn(file: String, subs: Array<String>, scale: Int, out: String, ctl: AtomicLongArray)

	/** [before]: source, translation per preceding line, oldest first. */
	private external fun nativeTranslate(
		impl: String,
		modelsDir: String,
		texts: Array<String>,
		src: String,
		tgt: String,
		before: Array<String>
	): Array<String>

	private external fun nativeReleaseTranslator()
}
