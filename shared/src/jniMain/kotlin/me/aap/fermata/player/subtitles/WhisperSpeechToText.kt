package me.aap.fermata.player.subtitles

import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.aap.fermata.core.prefs.global
import me.aap.fermata.core.service.MicStream
import me.aap.fermata.core.service.SpeechToText
import me.aap.fermata.core.service.SpeechToText.Result
import me.aap.fermata.core.service.SttException
import me.aap.fermata.core.service.endpointed
import me.aap.fermata.core.service.sttLocale
import me.aap.fermata.player.GstPlayer

// Android SpeechRecognizer error codes, for consistency with its provider.
private const val ERROR_AUDIO = 3
private const val ERROR_INSUFFICIENT_PERMISSIONS = 9

private const val POLL_MS = 100
private const val IDLE_RELEASE_MS = 60_000L

// No poll result for this long means the audio source stalled without a bus error.
private val STALL_TIMEOUT = 30.seconds
private val MIC_READY_TIMEOUT = 2.seconds

// Wall-clock endpointing of a stream microphone; idle covers a slow partial pass over a long utterance.
private val MIC_IDLE = 5.seconds
private val MIC_NO_SPEECH = 8.seconds
private val MIC_MAX = 35.seconds

/** Native GStreamer records the platform microphone unless [carMic] supplies a stream. */
class WhisperSpeechToText(
	private val carMic: () -> MicStream? = { null },
	private val permission: suspend () -> Boolean = { true },
	private val engine: String = ENGINE_WHISPER
) : SpeechToText {
	private val lock = Mutex()
	private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

	// Guarded by lock.
	private var handle = 0L
	private var key: Pair<String?, Boolean>? = null
	private var idle: Job? = null

	override val isAvailable = true

	override fun recognize(locale: String?, hints: List<String>): Flow<Result> = channelFlow {
		lock.withLock {
			idle?.cancel()
			try {
				if (!permission()) {
					throw SttException(
						ERROR_INSUFFICIENT_PERMISSIONS,
						"Speech recognition failed: ERROR_INSUFFICIENT_PERMISSIONS"
					)
				}
				val h = handle()
				val mic = carMic()
				var push: Job? = null
				try {
					SttNative.nativeStart(
						h,
						sttLocale(locale) ?: systemLanguage(),
						hints.toTypedArray(),
						mic?.sampleRate ?: 0,
						mic?.channels ?: 0
					)
					push =
						mic?.let { m ->
							launch {
								val buf = ByteArray(m.bufferSize)
								while (isActive) {
									val n = m.read(buf)
									if (n <= 0) {
										ensureActive() // A read failing because the mic was closed on stop.
										throw SttException(ERROR_AUDIO, "Speech recognition failed: microphone read error $n")
									}
									SttNative.nativePush(h, buf, n)
								}
							}
						}
					val results =
						flow {
							var stall = TimeSource.Monotonic.markNow() + STALL_TIMEOUT
							val readyDeadline = TimeSource.Monotonic.markNow() + MIC_READY_TIMEOUT
							var ready = false
							while (true) {
								currentCoroutineContext().ensureActive()
								val r = SttNative.nativePoll(h, POLL_MS)
								if (r == null) {
									if (!ready && readyDeadline.hasPassedNow()) {
										throw SttException(ERROR_AUDIO, "Speech recognition failed: microphone produced no audio")
									}
									if (stall.hasPassedNow()) throw SttException(ERROR_AUDIO, "Speech recognition failed: audio stalled")
									continue
								}
								stall = TimeSource.Monotonic.markNow() + STALL_TIMEOUT
								val text = r.substring(1)
								when (r[0]) {
									'R' -> {
										ready = true
										emit(Result.Ready)
									}

									'P' -> {
										emit(Result.Partial(text))
									}

									'F' -> {
										emit(Result.Final(if (text.isBlank()) emptyList() else listOf(text)))
										break
									}

									else -> {
										throw SttException(ERROR_AUDIO, "Speech recognition failed: $text")
									}
								}
							}
						}
					// Native VAD endpoints in audio time, which a noisy or slow car stream may never reach.
					(if (mic == null) results else results.endpointed(MIC_IDLE, MIC_NO_SPEECH, MIC_MAX)).collect { send(it) }
				} finally {
					push?.cancel()
					mic?.close() // Unblocks a pending read.
					// nativePush must finish before nativeStop, even when the collector cancels.
					withContext(NonCancellable) { push?.join() }
					SttNative.nativeStop(h)
				}
			} finally {
				idle =
					scope.launch {
						delay(IDLE_RELEASE_MS)
						lock.withLock { release() }
					}
			}
		}
	}.flowOn(Dispatchers.IO)

	override fun close() {
		scope.launch {
			lock.withLock {
				idle?.cancel()
				release()
			}
		}
	}

	/** The cached recognizer, recreated when the model or GPU pref changes. Downloads a missing model. */
	private suspend fun handle(): Long {
		val model = if (engine == ENGINE_PARAKEET) null else whisperModel(SttWhisperModel)
		val k = model?.name to (model != null && WhisperGpu.global)
		if (k != key) {
			release()
			val path = if (model == null) ensureParakeetModel() else ensureWhisperModel(model) {}
			handle = SttNative.nativeCreate(path, ensureVadModel(), k.second)
			key = k
		}
		return handle
	}

	private fun release() {
		if (handle == 0L) return
		SttNative.nativeRelease(handle)
		handle = 0
		key = null
	}
}

internal object SttNative {
	init {
		GstPlayer.preload()
	}

	/** Blocking; throws on load failure. */
	external fun nativeCreate(modelPath: String, vadPath: String, useGpu: Boolean): Long

	/**
	 * [hints] bias decoding, in priority order: those over the prompt budget are dropped.
	 * [rate] 0 records the platform microphone, else [nativePush] feeds PCM16 LE.
	 */
	external fun nativeStart(h: Long, lang: String, hints: Array<String>, rate: Int, channels: Int)

	external fun nativePush(h: Long, data: ByteArray, len: Int)

	/** `R` microphone ready, `P<text>` partial, `F<text>` final, `E<msg>` error, or null on timeout. */
	external fun nativePoll(h: Long, timeoutMs: Int): String?

	external fun nativeStop(h: Long)

	external fun nativeRelease(h: Long)
}
