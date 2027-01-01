package me.aap.fermata.addons.ai

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

@Serializable
enum class Role {
	@SerialName("system")
	System,

	@SerialName("user")
	User,

	@SerialName("assistant")
	Assistant,

	@SerialName("tool")
	Tool
}

/** [arguments] is the JSON object text produced by the model. */
@Serializable
data class ToolCall(
	val id: String,
	val name: String,
	val arguments: String,
	/** Remote provider data sent back with the call, e.g. the Gemini thought signature; local models ignore it. */
	val extra: JsonObject? = null
)

@Serializable
data class Message(
	val role: Role,
	val content: String = "",
	val toolCalls: List<ToolCall> = emptyList(),
	/** [Role.Tool]: the [ToolCall.id] answered. */
	val toolCallId: String? = null,
	/** [Role.User]: a spoken request; the agent adds the spoken-reply note to the prompt. */
	val voice: Boolean = false,
	/** [voice] only: BCP-47 tag the reply must be in, empty if unset. Stored so the prompt stays the same on later requests. */
	val lang: String = "",
	/** [Role.User]: epoch millis when sent, the agent adds the local time to the prompt; 0 if unknown. */
	val time: Long = 0,
	/** [Role.User]: JSON of the app context when sent, the agent adds it to the prompt; empty if unknown. Stored so the prompt stays the same on later requests. */
	val context: String = ""
)

class LlmConfig(val modelPath: String, val gpu: Boolean, val contextSize: Int)

class LlmParams(
	val temperature: Float,
	val maxTokens: Int,
	/** Lets reasoning models think before answering; the reasoning is not part of the reply. */
	val thinking: Boolean
)

sealed interface LlmEvent {
	/** Next piece of the visible reply text. */
	data class Delta(val text: String) : LlmEvent

	/** Last event: the whole parsed reply, with the tool calls if any. */
	data class Done(val message: Message) : LlmEvent
}

/** Thrown by [Llm.chat] when the prompt plus [LlmParams.maxTokens] exceeds [LlmConfig.contextSize]. */
class LlmContextFull : Exception("Context full")

/** A loaded model. Not thread-safe: one [chat] collection at a time. */
interface Llm : AutoCloseable {
	/** Whether the model runs on GPU; false if GPU was requested but is unavailable. */
	val gpu: Boolean

	/**
	 * Cold: collection starts generating the reply to [messages], cancellation stops it.
	 * [tools] are OpenAI function definitions: `{"type":"function","function":{"name","description","parameters"}}`.
	 * The common prompt prefix of consecutive calls is evaluated once.
	 */
	fun chat(messages: List<Message>, tools: JsonArray, params: LlmParams): Flow<LlmEvent>
}

/** Blocking load, call off the main thread; throws on failure. */
expect fun loadLlm(cfg: LlmConfig): Llm
