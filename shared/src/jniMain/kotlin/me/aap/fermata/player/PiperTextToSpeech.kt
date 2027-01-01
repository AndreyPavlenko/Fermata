package me.aap.fermata.player

import fermata.shared.generated.resources.Res
import java.io.File
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.aap.fermata.core.model.writeAtomically
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.prefs.global
import me.aap.fermata.core.service.PiperPrefs
import me.aap.fermata.core.service.PiperVoice
import me.aap.fermata.core.service.TextToSpeech
import me.aap.fermata.core.service.TtsException
import me.aap.fermata.core.service.piperCatalog
import me.aap.fermata.core.service.piperModels

private const val MAX_SYNTHS = 2

/** Like Android's QUEUE_FLUSH, a new [speak] stops the running one, whose caller gets a [CancellationException]. */
class PiperTextToSpeech : TextToSpeech {
	private val lock = Mutex()
	private val focus by lazy { getPlatform().audioFocus() }

	// Guarded by lock; LRU of voice key to synthesizer.
	private val synths =
		object : LinkedHashMap<String, Long>(MAX_SYNTHS + 1, 1f, true) {
			override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Long>) =
				(size > MAX_SYNTHS).also { if (it) PiperNative.nativeRelease(e.value) }
		}

	// Guarded by this: the flush generation and the synthesizer in nativeSpeak, 0 if none.
	private var gen = 0L
	private var speaking = 0L

	override val isAvailable = true

	override suspend fun languages(): Set<String> = piperCatalog().langs.mapTo(HashSet()) { it.replace('_', '-') }

	override suspend fun speak(text: String, locale: String?, stream: Int, volume: Float) {
		val cat = piperCatalog()
		val lang = cat.resolve(locale)
		val g = flush()
		lock.withLock {
			claim(g, 0) // Skips the work of an already flushed request.
			val voice = cat.voice(lang)
			val h = synth(voice)
			val speaker = cat.speakerId(lang, voice)
			val scale = 100f / PiperPrefs.speed.global
			// The final intonation comes only from punctuation.
			val txt = text.trimEnd().let { if (it.lastOrNull()?.isLetterOrDigit() == true) "$it." else it }
			claim(g, h)
			try {
				val done =
					fail(TtsException.SPEAK_FAILED) {
						focus.transient {
							coroutineScope {
								val r = async(Dispatchers.IO) { PiperNative.nativeSpeak(h, g, txt, speaker, scale) }
								try {
									r.await()
								} catch (e: CancellationException) {
									PiperNative.nativeStop(h, g) // The scope still waits for nativeSpeak to return.
									throw e
								}
							}
						}
					}
				if (!done) throw CancellationException("Flushed")
			} finally {
				synchronized(this) { speaking = 0 }
			}
		}
	}

	override fun close() {
		flush()
		CoroutineScope(Dispatchers.IO).launch {
			lock.withLock {
				synths.values.forEach(PiperNative::nativeRelease)
				synths.clear()
			}
		}
	}

	/** Stops the running speech and returns the new generation. */
	private fun flush() = synchronized(this) {
		if (speaking != 0L) PiperNative.nativeStop(speaking, gen)
		++gen
	}

	/** Sets [speaking] to [h] unless a newer [speak] flushed generation [g]. */
	private fun claim(g: Long, h: Long) = synchronized(this) {
		if (gen != g) throw CancellationException("Flushed")
		speaking = h
	}

	/** The cached synthesizer of [voice], downloading its files if missing. */
	private suspend fun synth(voice: PiperVoice) = synths.getOrPut(voice.key) {
		fail(TtsException.INIT) {
			val espeak = ensureEspeakData()
			val files = ensureVoice(voice)
			withContext(Dispatchers.IO) {
				PiperNative.nativeCreate(
					files.first { it.endsWith(".onnx") },
					files.first { it.endsWith(".onnx.json") },
					espeak
				)
			}
		}
	}
}

private inline fun <T> fail(code: Int, block: () -> T): T = try {
	block()
} catch (e: CancellationException) {
	throw e
} catch (e: Exception) {
	throw TtsException(code, "Piper TTS failed: ${e.message}")
}

private suspend fun ensureVoice(voice: PiperVoice) = piperModels.ensure(voice.files).map { it.toString() }

/** Extracts the bundled espeak-ng-data unless the marker matches its version, returns its path. */
private suspend fun ensureEspeakData(): String {
	val dir = piperModels.dir
	val data = dir / "espeak-ng-data"
	val marker = dir / "espeak-ng-data.version"
	val fs = getPlatform().fileSystem
	val version = Res.readBytes("files/espeak-ng-data.version").decodeToString()
	// The cache may be trimmed file by file.
	if (fs.exists(data / "phontab") && fs.exists(marker) && fs.read(marker) { readUtf8() } == version) {
		return data.toString()
	}
	val zip = Res.readBytes("files/espeak-ng-data.zip")
	withContext(Dispatchers.IO) {
		fs.deleteRecursively(data)
		val root = dir.toFile().canonicalFile
		val dataRoot = data.toFile().canonicalFile
		ZipInputStream(zip.inputStream()).use { z ->
			generateSequence { z.nextEntry }.forEach { e ->
				val f = File(root, e.name).canonicalFile
				check(f.startsWith(dataRoot)) { "Bad zip entry: ${e.name}" }
				if (e.isDirectory) {
					f.mkdirs()
				} else {
					checkNotNull(f.parentFile) { "Bad zip entry: ${e.name}" }.mkdirs()
					f.outputStream().use { z.copyTo(it) }
				}
			}
		}
	}
	writeAtomically(marker) { it.writeUtf8(version) }
	return data.toString()
}

internal object PiperNative {
	init {
		GstPlayer.preload()
	}

	/** Blocking; throws on load failure. [espeakData] is the path of the espeak-ng-data directory itself. */
	external fun nativeCreate(model: String, config: String, espeakData: String): Long

	/**
	 * Blocking; true when played to the end, false if stopped by [nativeStop]; throws on failure. [seq] must increase
	 * per call on [h].
	 */
	external fun nativeSpeak(h: Long, seq: Long, text: String, speakerId: Int, lengthScale: Float): Boolean

	/** Callable from any thread; stops the [nativeSpeak] calls with seq <= [seq], even if they've not started yet. */
	external fun nativeStop(h: Long, seq: Long)

	external fun nativeRelease(h: Long)
}
