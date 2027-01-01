package me.aap.fermata.core.service

import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.service_tts

interface TextToSpeech {
	companion object Type : ServiceType<TextToSpeech>("tts", Res.string.service_tts)

	val isAvailable: Boolean

	/**
	 * Returns when done; cancellation stops the speech. [locale] is a BCP-47 tag, the default locale if null.
	 * [stream]: Android `AudioManager.STREAM_*`, the engine default if negative; [volume]: 0..1. Ignored by some engines.
	 */
	suspend fun speak(text: String, locale: String? = null, stream: Int = -1, volume: Float = 1f)

	/** BCP-47 tags. */
	suspend fun languages(): Set<String>

	fun close()

	object Unsupported : TextToSpeech {
		override val isAvailable = false

		override suspend fun speak(text: String, locale: String?, stream: Int, volume: Float) =
			throw UnsupportedOperationException()

		override suspend fun languages(): Set<String> = throw UnsupportedOperationException()

		override fun close() {}
	}
}

class TtsException(val code: Int, message: String) : Exception(message) {
	companion object {
		const val INIT = 1
		const val LANG_MISSING_DATA = 2
		const val LANG_NOT_SUPPORTED = 3
		const val SPEAK_FAILED = 4
	}
}
