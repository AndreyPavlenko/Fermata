package me.aap.fermata.addons.ai

import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.content.TextContent
import io.ktor.http.isSuccess
import io.ktor.utils.io.readLine
import kotlin.uuid.Uuid
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import me.aap.fermata.core.util.http

internal const val GEMINI_URL = "https://generativelanguage.googleapis.com/v1beta/openai"

private val CONTEXT_FULL = Regex("context length|context_length|input token count", RegexOption.IGNORE_CASE)

internal val oaiJson =
	Json {
		ignoreUnknownKeys = true
		explicitNulls = false
		encodeDefaults = true
	}

@Serializable
internal class OaiFunction(val name: String = "", val arguments: String = "")

/** [index] is set in stream deltas only. */
@Serializable
internal class OaiToolCall(
	val id: String = "",
	val function: OaiFunction = OaiFunction(),
	val type: String = "function",
	val index: Int? = null,
	@SerialName("extra_content") val extra: JsonObject? = null
)

@Serializable
internal class OaiMessage(
	val role: Role = Role.Assistant,
	val content: String? = null,
	@SerialName("tool_calls") val toolCalls: List<OaiToolCall>? = null,
	@SerialName("tool_call_id") val toolCallId: String? = null
)

/** [remote]: with [ToolCall.extra], and null content beside tool calls as the API defines. */
internal fun Message.toOai(remote: Boolean) = OaiMessage(
	role,
	content.takeUnless { remote && it.isEmpty() && toolCalls.isNotEmpty() },
	toolCalls.takeIf { it.isNotEmpty() }?.map {
		OaiToolCall(it.id, OaiFunction(it.name, it.arguments), extra = it.extra.takeIf { remote })
	},
	toolCallId
)

internal fun OaiMessage.toMessage() = Message(
	Role.Assistant,
	content.orEmpty(),
	toolCalls.orEmpty().map { ToolCall(it.id, it.function.name, it.function.arguments, it.extra) }
)

@Serializable
private class OaiError(val message: String = "", val code: JsonElement? = null)

@Serializable
private class OaiChoice(val delta: OaiMessage = OaiMessage(), @SerialName("finish_reason") val finish: String? = null)

/** A stream chunk or an error body. */
@Serializable
private class OaiChunk(val choices: List<OaiChoice> = emptyList(), val error: OaiError? = null)

private class CallBuilder {
	var id = ""
	var name = ""
	val args = StringBuilder()
	var extra: JsonObject? = null
}

/** An OpenAI-compatible chat completions API at [url], e.g. [GEMINI_URL]; [key] may be empty if the API needs none. */
internal class OpenAiLlm(private val url: String, private val key: String, private val model: String) : Llm {
	override val gpu = false

	override fun chat(messages: List<Message>, tools: JsonArray, params: LlmParams): Flow<LlmEvent> = flow {
		val body =
			buildJsonObject {
				put("model", model)
				put("messages", oaiJson.encodeToJsonElement(messages.map { it.toOai(true) }))
				if (tools.isNotEmpty()) put("tools", tools)
				put("temperature", params.temperature)
				put("max_tokens", params.maxTokens)
				// The lowest effort every Gemini model accepts: 3.x and 2.5 Pro reject "none".
				if (!params.thinking) put("reasoning_effort", "minimal")
				put("stream", true)
			}.toString()
		http
			.preparePost("$url/chat/completions") {
				// Without the HttpTimeout plugin this only lifts the CIO 15 s whole-request limit, which would cut the stream;
				// the socket timeout still catches a stalled connection.
				timeout {
					requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
					socketTimeoutMillis = 300_000
				}
				if (key.isNotEmpty()) header(HttpHeaders.Authorization, "Bearer $key")
				setBody(TextContent(body, ContentType.Application.Json))
			}.execute { r ->
				if (!r.status.isSuccess()) {
					val text = r.bodyAsText()
					val e =
						runCatching {
							val el = oaiJson.parseToJsonElement(text)
							oaiJson.decodeFromJsonElement<OaiChunk>((el as? JsonArray)?.firstOrNull() ?: el).error
						}.getOrNull()
					fail(e ?: OaiError("HTTP ${r.status}: ${text.take(200)}"))
				}
				val ch = r.bodyAsChannel()
				val reply = StringBuilder()
				val calls = LinkedHashMap<Int, CallBuilder>()
				var finish: String? = null
				// An event is the data lines up to a blank line or the end.
				val buf = StringBuilder()
				while (true) {
					val line = ch.readLine()
					if (!line.isNullOrEmpty()) {
						if (line.startsWith("data:")) buf.append(line, 5, line.length).append('\n')
						continue
					}
					val data = buf.trim().toString()
					buf.clear()
					if (data == "[DONE]" || (line == null && data.isEmpty())) break
					if (data.isEmpty()) continue
					val c = oaiJson.decodeFromString<OaiChunk>(data)
					c.error?.let { fail(it) }
					val choice = c.choices.firstOrNull() ?: continue
					choice.finish?.let { finish = it }
					val d = choice.delta
					d.content?.takeIf { it.isNotEmpty() }?.let {
						reply.append(it)
						emit(LlmEvent.Delta(it))
					}
					d.toolCalls?.forEach { t ->
						// Without an index, a call with an id starts a new one, else continues the last.
						val i = t.index ?: if (t.id.isNotEmpty()) calls.size else maxOf(calls.size - 1, 0)
						val b = calls.getOrPut(i, ::CallBuilder)
						if (t.id.isNotEmpty()) b.id = t.id
						if (b.name.isEmpty()) b.name = t.function.name
						b.args.append(t.function.arguments)
						t.extra?.let { b.extra = it }
					}
				}
				// finish_reason, not [DONE], marks a complete reply: the spec requires it, [DONE] is an OpenAI convention.
				check(finish != null) { "Reply interrupted" }
				check(finish != "length" || calls.isEmpty()) { "Reply truncated: increase the max tokens" }
				val tc =
					calls.values.map { b ->
						ToolCall(
							b.id.ifEmpty { "call_${Uuid.random().toHexString()}" },
							b.name,
							b.args.ifEmpty { "{}" }.toString(),
							b.extra
						)
					}
				emit(LlmEvent.Done(Message(Role.Assistant, reply.toString(), tc)))
			}
	}.flowOn(Dispatchers.IO)

	private fun fail(e: OaiError): Nothing {
		if ((e.code as? JsonPrimitive)?.content == "context_length_exceeded" ||
			CONTEXT_FULL.containsMatchIn(e.message)
		) {
			throw LlmContextFull()
		}
		// The server may echo the request; never let the key reach the UI or logs.
		throw IllegalStateException(if (key.isEmpty()) e.message else e.message.replace(key, "***"))
	}

	override fun close() = Unit
}
