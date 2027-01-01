package me.aap.fermata.core.service

import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.service_stt
import kotlin.time.Duration
import kotlin.time.TimeSource
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import me.aap.fermata.core.prefs.Codec
import me.aap.fermata.core.prefs.Level
import me.aap.fermata.core.prefs.Setting
import me.aap.fermata.core.prefs.global

interface SpeechToText {
	companion object Type : ServiceType<SpeechToText>("stt", Res.string.service_stt) {
		/** Recognition language; empty means the system one. */
		val language = Setting("stt.language", "", Codec.string, Level.Global)
	}

	val isAvailable: Boolean

	/**
	 * Cold: collection starts listening, cancellation stops it. Emits exactly one [Result.Final], then completes,
	 * unless it fails; a stream microphone is [endpointed], so the final arrives within a bounded wall-clock time.
	 * [hints] are likely phrases that bias recognition, most important first; implementations may ignore or truncate them.
	 */
	fun recognize(locale: String? = null, hints: List<String> = emptyList()): Flow<Result>

	fun close()

	sealed interface Result {
		/** The microphone is delivering audio; speaking can begin. */
		data object Ready : Result

		data class Partial(val text: String) : Result

		/** Empty on no match or timeout. */
		data class Final(val texts: List<String>) : Result
	}

	object Unsupported : SpeechToText {
		override val isAvailable = false

		override fun recognize(locale: String?, hints: List<String>): Flow<Result> =
			flow { throw UnsupportedOperationException() }

		override fun close() {}
	}
}

/** The caller's [locale], else [SpeechToText.language], else null (the system language). */
fun sttLocale(locale: String?) = locale ?: SpeechToText.language.global.ifEmpty { null }

/**
 * Guarantees a [SpeechToText.Result.Final]: once the partial text stays unchanged for [idle], no non-blank partial arrives
 * within [noSpeech], or [max] elapses, calls [stop], waits up to [grace] for the upstream final, else emits the last partial.
 */
@OptIn(ExperimentalCoroutinesApi::class)
fun Flow<SpeechToText.Result>.endpointed(
	idle: Duration,
	noSpeech: Duration,
	max: Duration,
	grace: Duration = Duration.ZERO,
	stop: suspend () -> Unit = {}
): Flow<SpeechToText.Result> = channelFlow {
	val src = produceIn(this)
	val start = TimeSource.Monotonic.markNow()
	val cap = start + max
	var due = minOf(start + noSpeech, cap)
	var last = ""
	var stopped = false
	// The producer is a child: it must be cancelled, or the flow never completes after a self-emitted final.
	try {
		while (true) {
			// Atomic, unlike withTimeout around receive, which may drop a received element.
			val r =
				select<Any?> {
					src.onReceiveCatching { c ->
						c.exceptionOrNull()?.let { throw it }
						c.getOrNull()
					}
					onTimeout(-due.elapsedNow()) {}
				}
			if (r == Unit && !stopped) {
				stopped = true
				stop()
				due = TimeSource.Monotonic.markNow() + grace
				continue
			}
			if (r is SpeechToText.Result.Partial) {
				send(r)
				if (r.text.isNotBlank() && r.text != last) {
					last = r.text
					if (!stopped) due = minOf(TimeSource.Monotonic.markNow() + idle, cap)
				}
				continue
			}
			if (r == SpeechToText.Result.Ready) {
				send(SpeechToText.Result.Ready)
				continue
			}
			// Grace expired, upstream completed without a final, or its final after a stop is empty.
			send(
				(r as? SpeechToText.Result.Final)?.takeIf { it.texts.isNotEmpty() || !stopped }
					?: SpeechToText.Result.Final(listOfNotNull(last.ifEmpty { null }))
			)
			return@channelFlow
		}
	} finally {
		src.cancel()
	}
}

/** [code] is a platform error code. */
class SttException(val code: Int, message: String) : Exception(message)
