package me.aap.fermata.services

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.os.Bundle
import android.speech.tts.TextToSpeech as Tts
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import me.aap.fermata.AndroidApp
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.service.TextToSpeech
import me.aap.fermata.core.service.TtsException

/** The engine is created on the main thread, callbacks resume continuations from binder threads. */
class AndroidTextToSpeech(private val ctx: Context) : TextToSpeech {
	private var engine: Pair<Tts, CompletableDeferred<Int>>? = null
	private val pending = ConcurrentHashMap<String, CancellableContinuation<Unit>>()
	private var counter = 0L
	private val focus by lazy { getPlatform().audioFocus() }

	// Media usage, as of the focus holder: Android Auto plays only the focused media stream.
	private val media =
		AudioAttributes
			.Builder()
			.setUsage(AudioAttributes.USAGE_MEDIA)
			.setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
			.build()

	private val listener =
		object : UtteranceProgressListener() {
			override fun onStart(id: String?) {}

			override fun onDone(id: String?) {
				id?.let(pending::remove)?.resume(Unit)
			}

			@Deprecated("Deprecated in Java")
			override fun onError(id: String?) = onError(id, Tts.ERROR)

			override fun onError(id: String?, code: Int) {
				id?.let(pending::remove)?.resumeWithException(TtsException(TtsException.SPEAK_FAILED, "TTS speak error $code"))
			}

			override fun onStop(id: String?, interrupted: Boolean) {
				// Own cancellation removes the entry first, so this is a flush by another speak or engine stop.
				id?.let(pending::remove)?.resumeWithException(TtsException(TtsException.SPEAK_FAILED, "TTS interrupted"))
			}
		}

	override val isAvailable: Boolean
		get() = ctx.packageManager.queryIntentServices(Intent(Tts.Engine.INTENT_ACTION_TTS_SERVICE), 0).isNotEmpty()

	/** On failure the engine is dropped, so the next call retries. */
	private suspend fun engine(): Tts {
		val (tts, init) =
			engine ?: CompletableDeferred<Int>().let { init ->
				(Tts(ctx) { init.complete(it) }.apply { setOnUtteranceProgressListener(listener) } to init).also { engine = it }
			}
		if (init.await() == Tts.SUCCESS) return tts
		if (engine?.first === tts) {
			tts.shutdown()
			engine = null
		}
		throw TtsException(TtsException.INIT, "TTS initialization failed")
	}

	override suspend fun speak(text: String, locale: String?, stream: Int, volume: Float) = withContext(Dispatchers.Main) {
		val tts = engine()
		val lang = locale?.let(Locale::forLanguageTag) ?: Locale.getDefault()
		when (tts.setLanguage(lang)) {
			Tts.LANG_MISSING_DATA -> installData(TtsException.LANG_MISSING_DATA, "Missing TTS data for $lang")
			Tts.LANG_NOT_SUPPORTED -> installData(TtsException.LANG_NOT_SUPPORTED, "Unsupported TTS language $lang")
		}
		// Per call: the engine is shared. The attributes override KEY_PARAM_STREAM, so the stream is set through them.
		tts.setAudioAttributes(if (stream < 0) media else AudioAttributes.Builder().setLegacyStreamType(stream).build())
		val params = Bundle().apply { putFloat(Tts.Engine.KEY_PARAM_VOLUME, volume) }
		val id = (++counter).toString()
		focus.transient {
			suspendCancellableCoroutine { c ->
				pending[id] = c
				c.invokeOnCancellation { if (pending.remove(id) != null) tts.stop() }
				if (tts.speak(text, Tts.QUEUE_FLUSH, params, id) != Tts.SUCCESS && pending.remove(id) != null) {
					c.resumeWithException(TtsException(TtsException.SPEAK_FAILED, "Failed to speak $text"))
				}
			}
		}
	}

	private fun installData(code: Int, msg: String): Nothing {
		AndroidApp.activity?.let { val _ = runCatching { it.startActivity(Intent(Tts.Engine.ACTION_INSTALL_TTS_DATA)) } }
		throw TtsException(code, msg)
	}

	override suspend fun languages(): Set<String> =
		withContext(Dispatchers.Main) { engine().availableLanguages.orEmpty().mapTo(HashSet()) { it.toLanguageTag() } }

	/** Must be called on the main thread. */
	override fun close() {
		val (tts, init) = engine ?: return
		engine = null
		init.complete(Tts.ERROR)
		pending.keys.forEach { pending.remove(it)?.cancel() }
		tts.stop()
		tts.shutdown()
	}
}
