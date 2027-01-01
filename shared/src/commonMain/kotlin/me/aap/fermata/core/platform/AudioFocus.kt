package me.aap.fermata.core.platform

/** A client of the system audio focus. Android Auto plays only the holder's audio. */
interface AudioFocus {
	enum class Change { Gain, LossTransient, Loss }

	/** Returns false if refused. [onChange] is called on the main thread. */
	fun request(onChange: (Change) -> Unit): Boolean

	fun release()

	/** Duckable transient focus for speech, held while [block] runs. */
	suspend fun <T> transient(block: suspend () -> T): T = block()

	object None : AudioFocus {
		override fun request(onChange: (Change) -> Unit) = true

		override fun release() {}
	}
}
