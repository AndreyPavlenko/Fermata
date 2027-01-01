package me.aap.fermata.services

import android.Manifest.permission.RECORD_AUDIO
import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.speech.ModelDownloadListener
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.SpeechRecognizer.ERROR_AUDIO
import android.speech.SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT
import android.speech.SpeechRecognizer.ERROR_CANNOT_LISTEN_TO_DOWNLOAD_EVENTS
import android.speech.SpeechRecognizer.ERROR_CLIENT
import android.speech.SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS
import android.speech.SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED
import android.speech.SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE
import android.speech.SpeechRecognizer.ERROR_NETWORK
import android.speech.SpeechRecognizer.ERROR_NETWORK_TIMEOUT
import android.speech.SpeechRecognizer.ERROR_NO_MATCH
import android.speech.SpeechRecognizer.ERROR_RECOGNIZER_BUSY
import android.speech.SpeechRecognizer.ERROR_SERVER
import android.speech.SpeechRecognizer.ERROR_SERVER_DISCONNECTED
import android.speech.SpeechRecognizer.ERROR_SPEECH_TIMEOUT
import android.speech.SpeechRecognizer.ERROR_TOO_MANY_REQUESTS
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import me.aap.fermata.AndroidApp
import me.aap.fermata.core.service.SpeechToText
import me.aap.fermata.core.service.SpeechToText.Result
import me.aap.fermata.core.service.SttException
import me.aap.fermata.core.service.endpointed
import me.aap.fermata.core.service.sttLocale
import me.aap.fermata.service.CarMic

// Endpointing of a stream microphone, which the recognizer finalizes only at EOF.
private val MIC_IDLE = 1.8.seconds
private val MIC_NO_SPEECH = 8.seconds
private val MIC_MAX = 30.seconds

// For onResults after stopListening.
private val MIC_GRACE = 2.5.seconds

/** A recognizer per collection, created and used on the main thread. */
class AndroidSpeechToText(private val ctx: Context) : SpeechToText {
	override val isAvailable: Boolean get() = SpeechRecognizer.isRecognitionAvailable(ctx)

	override fun recognize(locale: String?, hints: List<String>): Flow<Result> = callbackFlow {
		if (!ctx.requestPermissions(RECORD_AUDIO)) throw sttError(ERROR_INSUFFICIENT_PERMISSIONS)
		val intent =
			Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
				.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
				.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
				.apply {
					sttLocale(locale)?.takeIf { it != "auto" }?.let {
						putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.forLanguageTag(it).toLanguageTag())
					}
					if (hints.isNotEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
						putStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS, ArrayList(hints))
					}
				}
		// The recognizer records the phone microphone, so the car one is streamed to it through a pipe.
		val stopMic =
			if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
				null
			} else {
				(AndroidApp.car as? CarMic)?.openMic()?.let { mic ->
					val (src, sink) = ParcelFileDescriptor.createPipe()
					intent
						.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, src)
						.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
						.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, mic.channels)
						.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, mic.sampleRate)
					val job =
						launch(Dispatchers.IO) {
							val out = FileOutputStream(sink.fileDescriptor)
							val buf = ByteArray(mic.bufferSize)
							try {
								while (isActive) {
									val n = mic.read(buf)
									if (n <= 0) break
									out.write(buf, 0, n)
								}
							} catch (_: IOException) {
							}
						}
					// Runs after the loop, also when cancelled before start.
					job.invokeOnCompletion {
						mic.close()
						sink.close()
					}
					return@let {
						job.cancel()
						// Fails a write blocked on a full pipe.
						src.close()
					}
				}
			}
		val recognizer = SpeechRecognizer.createSpeechRecognizer(ctx)
		var last = emptyList<String>()
		val out: SendChannel<Result> =
			stopMic?.let { stop ->
				Channel<Result>(Channel.UNLIMITED).also { raw ->
					launch {
						raw
							.consumeAsFlow()
							.endpointed(MIC_IDLE, MIC_NO_SPEECH, MIC_MAX, MIC_GRACE) {
								stop()
								recognizer.stopListening()
							}.collect { send(it) }
						close()
					}
				}
			} ?: this

		fun finish(texts: List<String>) {
			out.trySend(Result.Final(texts))
			out.close()
		}

		recognizer.setRecognitionListener(
			object : RecognitionListener {
				fun texts(b: Bundle?) = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.filterNotNull().orEmpty()

				override fun onPartialResults(b: Bundle?) {
					val t = texts(b).ifEmpty { return }
					last = t
					out.trySend(Result.Partial(t[0]))
				}

				override fun onSegmentResults(b: Bundle) = onPartialResults(b)

				override fun onResults(b: Bundle?) = finish(texts(b))

				override fun onEndOfSegmentedSession() = finish(last)

				override fun onError(code: Int) {
					when {
						code == ERROR_NO_MATCH || code == ERROR_SPEECH_TIMEOUT -> {
							finish(emptyList())
						}

						(code == ERROR_LANGUAGE_NOT_SUPPORTED || code == ERROR_LANGUAGE_UNAVAILABLE) &&
							Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
							recognizer.triggerModelDownload(
								intent,
								ctx.mainExecutor,
								object : ModelDownloadListener {
									override fun onProgress(percent: Int) {}

									override fun onSuccess() {
										if (isActive) recognizer.startListening(intent)
									}

									override fun onScheduled() {
										out.close(sttError(code))
									}

									override fun onError(err: Int) {
										out.close(sttError(code))
									}
								}
							)
						}

						else -> {
							out.close(sttError(code))
						}
					}
				}

				override fun onReadyForSpeech(params: Bundle?) {
					out.trySend(Result.Ready)
				}

				override fun onBeginningOfSpeech() {}

				override fun onRmsChanged(rmsdB: Float) {}

				override fun onBufferReceived(buffer: ByteArray?) {}

				override fun onEndOfSpeech() {}

				override fun onEvent(eventType: Int, params: Bundle?) {}
			}
		)
		recognizer.startListening(intent)
		awaitClose {
			recognizer.cancel()
			recognizer.destroy()
			stopMic?.invoke()
		}
	}.flowOn(Dispatchers.Main)

	override fun close() {}

	private fun sttError(code: Int): SttException {
		val name =
			when (code) {
				ERROR_NO_MATCH -> "ERROR_NO_MATCH"
				ERROR_SPEECH_TIMEOUT -> "ERROR_SPEECH_TIMEOUT"
				ERROR_AUDIO -> "ERROR_AUDIO"
				ERROR_CLIENT -> "ERROR_CLIENT"
				ERROR_INSUFFICIENT_PERMISSIONS -> "ERROR_INSUFFICIENT_PERMISSIONS"
				ERROR_LANGUAGE_NOT_SUPPORTED -> "ERROR_LANGUAGE_NOT_SUPPORTED"
				ERROR_LANGUAGE_UNAVAILABLE -> "ERROR_LANGUAGE_UNAVAILABLE"
				ERROR_NETWORK -> "ERROR_NETWORK"
				ERROR_NETWORK_TIMEOUT -> "ERROR_NETWORK_TIMEOUT"
				ERROR_RECOGNIZER_BUSY -> "ERROR_RECOGNIZER_BUSY"
				ERROR_SERVER -> "ERROR_SERVER"
				ERROR_TOO_MANY_REQUESTS -> "ERROR_TOO_MANY_REQUESTS"
				ERROR_SERVER_DISCONNECTED -> "ERROR_SERVER_DISCONNECTED"
				ERROR_CANNOT_CHECK_SUPPORT -> "ERROR_CANNOT_CHECK_SUPPORT"
				ERROR_CANNOT_LISTEN_TO_DOWNLOAD_EVENTS -> "ERROR_CANNOT_LISTEN_TO_DOWNLOAD_EVENTS"
				else -> "code=$code"
			}
		return SttException(code, "Speech recognition failed: $name")
	}
}
