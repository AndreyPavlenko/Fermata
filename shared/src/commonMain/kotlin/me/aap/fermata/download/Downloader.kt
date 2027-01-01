package me.aap.fermata.download

import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.timeout
import io.ktor.client.request.head
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.contentLength
import io.ktor.http.isSuccess
import io.ktor.utils.io.readAvailable
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.aap.fermata.core.fs.Vfs
import me.aap.fermata.core.fs.readBytes
import me.aap.fermata.core.fs.writeBytes
import me.aap.fermata.core.prefs.global
import me.aap.fermata.core.util.Log
import me.aap.fermata.core.util.http
import me.aap.fermata.media.CONTEXT_LINES
import me.aap.fermata.media.Cue
import me.aap.fermata.media.MediaPrefs
import me.aap.fermata.media.parseCues
import me.aap.fermata.media.toSrt
import me.aap.fermata.player.CastSubtitleScale
import me.aap.fermata.player.subtitles.ENGINE_WHISPER
import me.aap.fermata.player.subtitles.SubtitleEngine
import me.aap.fermata.player.subtitles.WhisperGpu
import me.aap.fermata.player.subtitles.ensureSubtitleModel
import me.aap.fermata.player.subtitles.ensureTranslationModels
import me.aap.fermata.player.subtitles.ensureVadModel
import me.aap.fermata.player.subtitles.iso639
import me.aap.fermata.player.subtitles.subtitleEngine
import me.aap.fermata.player.subtitles.subtitleLanguage
import me.aap.fermata.player.subtitles.translatorEngine
import okio.IOException

private val TYPE_EXTS =
	mapOf(
		"video/mp4" to "mp4",
		"video/webm" to "webm",
		"video/x-matroska" to "mkv",
		"video/quicktime" to "mov",
		"video/x-msvideo" to "avi",
		"video/x-flv" to "flv",
		"video/mp2t" to "ts",
		"video/3gpp" to "3gp",
		"audio/mpeg" to "mp3",
		"audio/mp4" to "m4a",
		"audio/aac" to "aac",
		"audio/ogg" to "ogg",
		"audio/opus" to "opus",
		"audio/flac" to "flac",
		"audio/wav" to "wav",
		"audio/webm" to "weba"
	)
private val MEDIA_EXTS = TYPE_EXTS.values.toSet() + setOf("m4v", "mpg", "mpeg", "wmv", "wma", "oga")
private val SUB_EXTS = setOf("srt", "vtt", "ass", "ssa")
private val ILLEGAL_CHARS = Regex("[\\\\/:*?\"<>|\\x00-\\x1F]")
private const val TRANSLATE_BATCH = 32
private const val WRITE_BUF = 1 shl 20

/** File locations, without extension, of the running tasks. */
private val bases = MutableStateFlow(emptySet<String>())

private fun String.urlExt() = substringBefore('#')
	.substringBefore('?')
	.substringAfterLast('/')
	.substringAfterLast('.', "")
	.lowercase()

object Downloader {
	private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
	private val ids = MutableStateFlow(0)
	private val list = MutableStateFlow(emptyList<DownloadTask>())
	val tasks: StateFlow<List<DownloadTask>> = list.asStateFlow()

	suspend fun analyze(src: DownloadSource): StreamInfo {
		// Sequential: many IPTV servers allow only one concurrent connection per account.
		val ext = src.url.urlExt()
		val f =
			if (ext == "m3u8" || ext == "mpd") {
				null
			} else {
				val check = { r: HttpResponse ->
					val type =
						r.headers[HttpHeaders.ContentType]
							.orEmpty()
							.substringBefore(';')
							.trim()
							.lowercase()
					val size =
						r.headers[HttpHeaders.ContentRange]?.substringAfterLast('/')?.toLongOrNull() ?: r.contentLength() ?: 0
					if (r.status.isSuccess() && size > 0 && "mpegurl" !in type && "dash+xml" !in type) {
						(ext.takeIf { it in MEDIA_EXTS } ?: TYPE_EXTS[type] ?: "mp4") to size
					} else {
						null
					}
				}
				runCatching { check(http.head(src.url) { src.headers.forEach { (k, v) -> header(k, v) } }) }
					.onFailure { if (it is CancellationException) throw it }
					.getOrNull()
					?: runCatching {
						http
							.prepareGet(src.url) {
								src.headers.forEach { (k, v) -> header(k, v) }
								header(HttpHeaders.Range, "bytes=0-0")
							}.execute { check(it) }
					}.onFailure { if (it is CancellationException) throw it }
						.getOrNull()
			}
		val info =
			runCatching { downloadEngine.probe(src.url, src.headers) }
				.onFailure { if (it is CancellationException) throw it }
				.getOrElse { if (f == null) throw it else null }
		val plain = f?.takeIf { info?.live != true }
		return StreamInfo(
			info?.streams.orEmpty() +
				src.subtitles.mapIndexed { i, s ->
					StreamDesc("ext:$i", StreamKind.Subtitle, s.lang, name = s.name, text = true)
				},
			info?.durationMs ?: 0,
			info?.live == true || (info != null && info.durationMs == 0L && plain == null),
			plain?.first,
			plain?.second ?: 0
		)
	}

	fun start(spec: DownloadSpec): DownloadTask = DownloadTask(ids.updateAndGet { it + 1 }, spec).also { t ->
		t.job = scope.launch(start = CoroutineStart.LAZY) { t.run() }
		list.update { it + t }
		t.job.start()
	}

	/** Cancels if active and removes from [tasks]. */
	fun remove(task: DownloadTask) {
		task.cancel()
		list.update { it - task }
	}
}

class DownloadTask internal constructor(val id: Int, val spec: DownloadSpec) {
	private val mutableState = MutableStateFlow(DownloadState())
	val state: StateFlow<DownloadState> = mutableState.asStateFlow()
	private val stopper = Job()
	internal lateinit var job: Job

	/** Finalizes a live recording. */
	fun stop() {
		stopper.complete()
	}

	fun cancel() = job.cancel()

	private fun progress(p: Int) = mutableState.update { it.copy(percent = p) }

	private fun phase(p: DownloadPhase, percent: Int = -1, error: String? = null) =
		mutableState.update { DownloadState(p, percent, it.bytes, error) }

	/** Streams [url] to [to] with the source headers; [main] reports progress and honors [stop]. */
	private suspend fun fetch(url: String, to: String, main: Boolean) = http
		.prepareGet(url) {
			// Lift CIO's 15 s whole-request timeout; socket timeout still catches stalled transfers.
			timeout {
				requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
				socketTimeoutMillis = 60_000
			}
			spec.source.headers.forEach { (k, v) -> header(k, v) }
		}.execute { r ->
			if (!r.status.isSuccess()) throw IOException("HTTP ${r.status}: $url")
			val len = r.contentLength() ?: 0
			val ch = r.bodyAsChannel()
			// Large writes: a remote file system pays a round trip per write.
			val buf = ByteArray(WRITE_BUF)
			var n = 0
			var size = 0L
			val stopped = { main && stopper.isCompleted }
			val out = Vfs.of(to).open(to, write = true)
			try {
				while (!stopped()) {
					currentCoroutineContext().ensureActive()
					val c = ch.readAvailable(buf, n, buf.size - n)
					if (c < 0) break
					n += c
					size += c
					if (n == buf.size) {
						out.write(size - n, buf, 0, n)
						n = 0
					}
					if (main) mutableState.update { it.copy(percent = if (len > 0) (size * 100 / len).toInt() else -1, bytes = size) }
				}
				if (n > 0) out.write(size - n, buf, 0, n)
			} finally {
				withContext(NonCancellable) { out.close() }
			}
			if (len > 0 && size != len && !stopped()) throw IOException("Incomplete download: $size of $len bytes from $url")
		}

	internal suspend fun run() {
		val dir = spec.dir
		val vfs = Vfs.of(dir)
		val info = spec.info
		val direct = info.fileExt != null && info.streams.all { it.kind == StreamKind.Subtitle || it.id in spec.streams }

		suspend fun free(base: String, suffix: String, ok: suspend (String) -> Boolean) = generateSequence(1) { it + 1 }
			.map { if (it == 1) base else "$base ($it)" }
			.first { ok(it) && vfs.stat(vfs.child(dir, "$it$suffix")) == null }

		val name =
			spec.name
				.replace(ILLEGAL_CHARS, "_")
				.trim()
				.ifEmpty { "video" }
		val ext = ".${info.fileExt.takeIf { direct } ?: "mkv"}"
		lateinit var base: String
		var reserved: String? = null
		val files = mutableListOf<String>()
		val part = { suffix: String -> vfs.child(dir, "$base$suffix.part").also { files += it } }
		// Once set, a failure or cancellation deletes only the unfinished files.
		var saved = false

		suspend fun delete() = withContext(NonCancellable) {
			files.filter { !saved || it.endsWith(".part") }.forEach { val _ = runCatching { vfs.delete(it) } }
		}

		suspend fun finish(suffix: String) = vfs.child(dir, free(base, suffix) { true } + suffix).also {
			vfs.rename(vfs.child(dir, "$base$suffix.part"), it)
			files += it
		}

		// Subtitle files with the language, in the burn priority order.
		val subs = mutableListOf<Pair<String, String>>()

		suspend fun write(lang: String, cues: List<Cue>) {
			val suffix = ".$lang.srt"
			vfs.writeBytes(part(suffix), cues.toSrt().encodeToByteArray())
			subs += finish(suffix) to lang
		}

		try {
			vfs.mkdirs(dir)
			// Reserved until the task ends: concurrent tasks must not share the .part files.
			bases.update { b ->
				base = free(name, ext) { vfs.child(dir, it) !in b && vfs.stat(vfs.child(dir, "$it$ext.part")) == null }
				b + vfs.child(dir, base)
			}
			reserved = vfs.child(dir, base)
			val ids = spec.streams.filterNotTo(mutableSetOf()) { it.startsWith("ext:") }
			val tags = mutableSetOf<String>()
			// The lang, or with the stream index when it repeats or is empty.
			val tag = { id: String, lang: String ->
				lang.takeIf { it.isNotEmpty() && tags.add(it) }
					?: listOf(lang, "${info.streams.indexOfFirst { it.id == id }}").filter { it.isNotEmpty() }.joinToString(".")
			}
			val video =
				coroutineScope {
					val timer =
						launch {
							if (spec.limitMs > 0) {
								delay(spec.limitMs)
								stopper.complete()
							}
						}
					when {
						direct -> {
							val suffix = ".${info.fileExt}"
							fetch(spec.source.url, part(suffix), true)
							finish(suffix)
						}

						ids.isEmpty() -> {
							null
						}

						else -> {
							val texts = mutableListOf<Pair<StreamDesc, String>>()
							val src = spec.source
							downloadEngine.remux(src.url, src.headers, info.streams.filter { it.id in ids }, part(".mkv"), { d ->
								".${tag(d.id, d.lang)}.srt".let {
									texts += d to it
									part(it)
								}
							}, stopper) { pc, b -> mutableState.update { it.copy(percent = pc, bytes = b) } }
							texts.forEach { (d, s) ->
								val f = vfs.child(dir, "$base$s.part")
								if ((vfs.stat(f)?.size ?: 0) > 0) subs += finish(s) to d.lang else vfs.delete(f)
							}
							finish(".mkv")
						}
					}.also { timer.cancel() }
				}
			saved = true

			val error =
				try {
					spec.source.subtitles.forEachIndexed { i, s ->
						if ("ext:$i" !in spec.streams) return@forEachIndexed
						val suffix = ".${tag("ext:$i", s.lang)}.${s.url.urlExt().takeIf { it in SUB_EXTS } ?: "vtt"}"
						fetch(s.url, part(suffix), false)
						subs += finish(suffix) to s.lang
					}
					val generated =
						spec.generate?.let { lang ->
							phase(DownloadPhase.Recognizing)
							val engine = subtitleEngine(SubtitleEngine.global)
							val cues =
								downloadEngine.transcribe(
									checkNotNull(video) { "No audio selected" },
									ensureSubtitleModel(engine, ::progress),
									ensureVadModel(),
									subtitleLanguage(lang, engine),
									engine == ENGINE_WHISPER && WhisperGpu.global,
									::progress
								)
							val l =
								cues
									.groupingBy { it.lang }
									.eachCount()
									.filterKeys { it.isNotEmpty() }
									.maxByOrNull { it.value }
									?.key ?: lang
							write(l, cues)
							cues to l
						}
					if (spec.translate.isNotEmpty()) {
						val (cues, raw) =
							generated
								?: subs.firstOrNull()?.let { (f, l) ->
									val ext = f.substringAfterLast('.')
									check(ext == "srt" || ext == "vtt") { "Translation of .$ext subtitles is not supported" }
									parseCues(vfs.readBytes(f).decodeToString()) to l
								}
								?: error("No subtitles to translate")
						val src = iso639(raw)
						check(src.isNotEmpty()) { "Unknown subtitles language" }
						val engine = translatorEngine()
						spec.translate.filter { it != src }.forEach { tgt ->
							phase(DownloadPhase.Translating)
							check(ensureTranslationModels(engine, src, tgt, ::progress)) { "Unsupported translation: $src-$tgt" }
							val texts = ArrayList<String>(cues.size)
							cues.map { it.text }.chunked(TRANSLATE_BATCH).forEach { chunk ->
								val n = texts.size
								val before = ((n - CONTEXT_LINES).coerceAtLeast(0) until n).map { cues[it].text to texts[it] }
								texts += downloadEngine.translate(engine.impl, engine.path, chunk, src, tgt, before)
								check(texts.size == n + chunk.size) { "Translated ${texts.size - n} of ${chunk.size} cues" }
							}
							write(tgt, cues.zip(texts) { c, t -> Cue(c.startMs, c.endMs, t, tgt) })
						}
					}
					val burnt =
						subs
							.map { it.first }
							.filter {
								it.substringAfterLast('.').let { e ->
									e == "srt" || e == "vtt"
								}
							}.take(2)
					if (spec.burn && video != null && burnt.isNotEmpty()) {
						phase(DownloadPhase.Burning)
						val out = part(".mkv")
						runCatching { downloadEngine.burn(video, burnt, MediaPrefs[null, CastSubtitleScale], out, ::progress) }
							.onFailure { vfs.delete(out) }
							.getOrThrow()
						(burnt + video).forEach { vfs.delete(it) }
						finish(".mkv")
					}
					null
				} catch (e: CancellationException) {
					throw e
				} catch (e: Exception) {
					delete()
					Log.e(e) { "Subtitles of ${spec.source.url} failed" }
					e.message ?: e.toString()
				}

			phase(DownloadPhase.Done, 100, error)
		} catch (e: Exception) {
			delete()
			if (e is CancellationException) {
				phase(DownloadPhase.Cancelled)
				throw e
			}
			Log.e(e) { "Download of ${spec.source.url} failed" }
			phase(DownloadPhase.Failed, error = e.message ?: e.toString())
		} finally {
			reserved?.let { r -> bases.update { it - r } }
		}
	}
}
