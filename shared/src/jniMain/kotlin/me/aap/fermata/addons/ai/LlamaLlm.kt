package me.aap.fermata.addons.ai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import me.aap.fermata.player.GstPlayer

private const val POLL_MS = 100

private class LlamaLlm(private val handle: Long) : Llm {
	override val gpu = LlamaNative.nativeGpu(handle)

	// Held by a running chat, so close releases the handle only after it ends.
	private val lock = Mutex()

	@Volatile
	private var closed = false

	override fun chat(messages: List<Message>, tools: JsonArray, params: LlmParams): Flow<LlmEvent> = flow {
		lock.withLock { generate(messages, tools, params) }
	}.flowOn(Dispatchers.IO)

	private suspend fun FlowCollector<LlmEvent>.generate(messages: List<Message>, tools: JsonArray, params: LlmParams) {
		check(!closed) { "Llm closed" }
		LlamaNative.nativeStart(
			handle,
			oaiJson.encodeToString(messages.map { it.toOai(false) }),
			tools.toString(),
			params.temperature,
			params.maxTokens,
			params.thinking
		)
		try {
			while (true) {
				currentCoroutineContext().ensureActive()
				check(!closed) { "Llm closed" }
				val r = LlamaNative.nativePoll(handle, POLL_MS) ?: continue
				when (r[0]) {
					'D' -> {
						emit(LlmEvent.Delta(r.substring(1)))
					}

					'F' -> {
						emit(LlmEvent.Done(oaiJson.decodeFromString<OaiMessage>(r.substring(1)).toMessage()))
						break
					}

					'C' -> {
						throw LlmContextFull()
					}

					else -> {
						throw IllegalStateException(r.substring(1))
					}
				}
			}
		} finally {
			// Blocks until the worker exits, so the next chat or close cannot race it.
			LlamaNative.nativeStop(handle)
		}
	}

	// Blocks until a running chat sees the flag and stops, within a poll interval unless its collector is suspended.
	override fun close() {
		if (closed) return
		closed = true
		runBlocking { lock.withLock { LlamaNative.nativeRelease(handle) } }
	}
}

actual fun loadLlm(cfg: LlmConfig): Llm = LlamaLlm(LlamaNative.nativeCreate(cfg.modelPath, cfg.gpu, cfg.contextSize))

internal object LlamaNative {
	init {
		GstPlayer.preload()
	}

	/** Blocking; throws on load failure. */
	external fun nativeCreate(modelPath: String, gpu: Boolean, nCtx: Int): Long

	external fun nativeGpu(h: Long): Boolean

	/** [messages] and [tools] are OpenAI JSON arrays. */
	external fun nativeStart(
		h: Long,
		messages: String,
		tools: String,
		temperature: Float,
		maxTokens: Int,
		thinking: Boolean
	)

	/** `D<text>` reply delta, `F<message JSON>` last, `C` context full, `E<msg>` error, or null on timeout. */
	external fun nativePoll(h: Long, timeoutMs: Int): String?

	/** Stops generation and waits for it to end. */
	external fun nativeStop(h: Long)

	external fun nativeRelease(h: Long)
}
