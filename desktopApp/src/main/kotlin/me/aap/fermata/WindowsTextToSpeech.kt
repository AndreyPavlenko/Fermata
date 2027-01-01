package me.aap.fermata

import java.io.ByteArrayInputStream
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.service.TextToSpeech
import me.aap.fermata.core.service.TtsException
import me.aap.fermata.player.GstPlayer

internal data class WindowsVoice(val id: String, val language: String)

internal data class WindowsVoices(val defaultId: String?, val voices: List<WindowsVoice>)

internal interface WindowsTtsBackend {
	fun voices(): WindowsVoices

	/** Blocking; returns WAV bytes, or null if stopped by [stop] for [seq]. */
	fun synthesize(seq: Long, text: String, voiceId: String?, volume: Float): ByteArray?

	/** Callable from any thread; stops [synthesize] calls with seq <= [seq]. */
	fun stop(seq: Long)
}

/**
 * Windows system TTS backed by WinRT SpeechSynthesizer (OneCore voices) and JavaSound playback.
 * Like Android's QUEUE_FLUSH, a new [speak] stops the running one, whose caller gets a [CancellationException].
 */
internal class WindowsTextToSpeech(
	private val backend: WindowsTtsBackend = WindowsTtsNative,
	private val play: (ByteArray, (() -> Unit) -> Unit) -> Unit = ::playWav,
	private val systemLocale: () -> Locale = Locale::getDefault
) : TextToSpeech {
	private val lock = Mutex()
	private val focus by lazy { getPlatform().audioFocus() }

	// Guarded by this: flush generation, active playback stopper, and dedicated MTA worker for WinRT.
	private var gen = 0L
	private var stopPlayback: (() -> Unit)? = null
	private var winrtDispatcher: ExecutorCoroutineDispatcher? = null

	override val isAvailable: Boolean
		get() = runCatching { backend.voices().voices.isNotEmpty() }.getOrDefault(false)

	override suspend fun languages(): Set<String> = fail(TtsException.INIT) {
		withContext(dispatcher()) { backend.voices().voices.mapTo(HashSet()) { it.language } }
	}

	override suspend fun speak(text: String, locale: String?, stream: Int, volume: Float) {
		val g = flush()
		if (text.isBlank()) return
		lock.withLock {
			checkGen(g)
			val voices = fail(TtsException.INIT) { withContext(dispatcher()) { backend.voices() } }
			val voiceId = selectVoice(voices, locale, systemLocale())
			checkGen(g)
			val vol = volume.coerceIn(0f, 1f)
			val wav =
				fail(TtsException.SPEAK_FAILED) {
					coroutineScope {
						val synth = async(dispatcher()) { backend.synthesize(g, text, voiceId, vol) }
						try {
							synth.await()
						} catch (e: CancellationException) {
							stopGen(g)
							throw e
						}
					}
				} ?: throw CancellationException("Flushed")
			checkGen(g)
			fail(TtsException.SPEAK_FAILED) {
				focus.transient {
					coroutineScope {
						val playback =
							async(Dispatchers.IO) {
								try {
									play(wav) { stop ->
										val flushed =
											synchronized(this@WindowsTextToSpeech) {
												if (gen != g) {
													true
												} else {
													stopPlayback = stop
													false
												}
											}
										if (flushed) {
											stop()
											throw CancellationException("Flushed")
										}
									}
								} catch (e: Exception) {
									checkGen(g)
									throw e
								}
							}
						try {
							playback.await()
						} catch (e: CancellationException) {
							stopGen(g)
							throw e
						} finally {
							synchronized(this@WindowsTextToSpeech) {
								if (gen == g) stopPlayback = null
							}
						}
					}
				}
			}
			checkGen(g)
		}
	}

	override fun close() {
		flush()
		synchronized(this) {
			winrtDispatcher.also { winrtDispatcher = null }
		}?.close()
	}

	/** Dedicated daemon thread so WinRT blocking .get() never runs on a COM STA thread. */
	private fun dispatcher(): ExecutorCoroutineDispatcher = synchronized(this) {
		winrtDispatcher ?: Executors
			.newSingleThreadExecutor { r -> Thread(r, "windows-tts").apply { isDaemon = true } }
			.asCoroutineDispatcher()
			.also { winrtDispatcher = it }
	}

	/** Stops the running speech and returns the new generation. */
	private fun flush(): Long {
		val stop: (() -> Unit)?
		val g: Long
		synchronized(this) {
			g = ++gen
			stop = stopPlayback
			stopPlayback = null
		}
		backend.stop(g - 1)
		stop?.invoke()
		return g
	}

	/** Invalidates [g] on cancellation so late synthesis/playback cannot start. */
	private fun stopGen(g: Long) {
		val stop: (() -> Unit)?
		synchronized(this) {
			if (gen == g) gen++
			stop = stopPlayback
			stopPlayback = null
		}
		backend.stop(g)
		stop?.invoke()
	}

	private fun checkGen(g: Long) = synchronized(this) {
		if (gen != g) throw CancellationException("Flushed")
	}
}

internal fun selectVoice(data: WindowsVoices, locale: String?, system: Locale = Locale.getDefault()): String {
	val voices = data.voices
	if (voices.isEmpty()) throw TtsException(TtsException.INIT, "No Windows TTS voices available")
	val tag = locale?.trim()?.takeIf { it.isNotEmpty() }
	if (tag == null) {
		return voices.find { it.id == data.defaultId }?.id
			?: matchVoice(voices, data.defaultId, system, system)?.id
			?: voices.first().id
	}
	val target = Locale.forLanguageTag(tag.replace('_', '-'))
	if (target.language.isEmpty()) {
		throw TtsException(TtsException.LANG_NOT_SUPPORTED, "Unsupported TTS language $locale")
	}
	return matchVoice(voices, data.defaultId, target, system)?.id
		?: throw TtsException(TtsException.LANG_NOT_SUPPORTED, "Unsupported TTS language $locale")
}

private fun matchVoice(voices: List<WindowsVoice>, defaultId: String?, target: Locale, system: Locale): WindowsVoice? {
	val sameLang =
		voices
			.map { it to Locale.forLanguageTag(it.language.replace('_', '-')) }
			.filter { (_, l) -> l.language.equals(target.language, ignoreCase = true) }
	if (sameLang.isEmpty()) return null
	val ordered = sameLang.sortedByDescending { (v, _) -> v.id == defaultId }
	val targetTag = target.toLanguageTag()
	ordered.firstOrNull { (_, l) -> l.toLanguageTag().equals(targetTag, ignoreCase = true) }?.let { return it.first }
	if (target.country.isNotEmpty()) {
		ordered.firstOrNull { (_, l) -> l.country.equals(target.country, ignoreCase = true) }?.let { return it.first }
	}
	if (target.script.isNotEmpty()) {
		ordered.firstOrNull { (_, l) -> l.script.equals(target.script, ignoreCase = true) }?.let { return it.first }
	}
	if (target.country.isEmpty() && system.country.isNotEmpty()) {
		ordered.firstOrNull { (_, l) -> l.country.equals(system.country, ignoreCase = true) }?.let { return it.first }
	}
	return ordered.first().first
}

private inline fun <T> fail(code: Int, block: () -> T): T = try {
	block()
} catch (e: CancellationException) {
	throw e
} catch (e: TtsException) {
	throw e
} catch (e: Exception) {
	throw TtsException(code, "Windows TTS failed: ${e.message}")
}

private fun playWav(wav: ByteArray, register: (() -> Unit) -> Unit) {
	if (wav.isEmpty()) return
	AudioSystem.getAudioInputStream(ByteArrayInputStream(wav)).use { raw ->
		val pcm =
			if (raw.format.encoding == AudioFormat.Encoding.PCM_SIGNED) {
				raw
			} else {
				val f = raw.format
				AudioSystem.getAudioInputStream(
					AudioFormat(
						AudioFormat.Encoding.PCM_SIGNED,
						f.sampleRate,
						16,
						f.channels,
						f.channels * 2,
						f.sampleRate,
						false
					),
					raw
				)
			}
		pcm.use { stream ->
			val format = stream.format
			val line = AudioSystem.getSourceDataLine(format)
			val stopped = AtomicBoolean(false)
			val stop = {
				if (stopped.compareAndSet(false, true)) {
					val _ =
						runCatching {
							line.stop()
							line.flush()
							line.close()
						}
				}
				Unit
			}
			try {
				line.open(format)
				register(stop)
				if (stopped.get()) return
				line.start()
				val buf = ByteArray(4096)
				while (!stopped.get()) {
					val n = stream.read(buf)
					if (n <= 0) break
					var off = 0
					while (off < n && !stopped.get()) {
						val written = line.write(buf, off, n - off)
						if (written <= 0) break
						off += written
					}
				}
				if (!stopped.get()) line.drain()
			} finally {
				line.close()
			}
		}
	}
}

private object WindowsTtsNative : WindowsTtsBackend {
	init {
		GstPlayer.preload()
	}

	override fun voices(): WindowsVoices {
		val raw = nativeVoices()
		val defaultId = raw.firstOrNull()?.ifEmpty { null }
		val list =
			buildList((raw.size - 1).coerceAtLeast(0) / 2) {
				var i = 1
				while (i + 1 < raw.size) {
					add(WindowsVoice(raw[i], raw[i + 1]))
					i += 2
				}
			}
		return WindowsVoices(defaultId, list)
	}

	override fun synthesize(seq: Long, text: String, voiceId: String?, volume: Float): ByteArray? =
		nativeSynthesize(seq, text, voiceId, volume)

	override fun stop(seq: Long) = nativeStop(seq)

	private external fun nativeVoices(): Array<String>

	private external fun nativeSynthesize(seq: Long, text: String, voiceId: String?, volume: Float): ByteArray?

	private external fun nativeStop(seq: Long)
}
