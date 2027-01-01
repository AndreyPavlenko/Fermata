package me.aap.fermata.api

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.aap.fermata.api.ApiException.Code
import me.aap.fermata.core.util.Log

/** The tool describing where the user is in the app; the assistant attaches its result to every request. */
const val APP_CONTEXT = "app_context"

/**
 * Tools the app exposes to an LLM or any other automation.
 * To add a tool: declare `@Serializable` args (use `Unit` for none, [Doc] for descriptions),
 * create it with [tool], and [register] it; close the handle to unregister.
 * Throw [ApiException] (e.g. [notFound]) for expected failures; IllegalArgumentException (`require`)
 * becomes [Code.BadArgs], other exceptions become [Code.Failed].
 */
class AppApi(private val context: CoroutineContext = Dispatchers.Main.immediate) {
	private class Registry(val byName: Map<String, Tool<*, *>>, val owners: Map<String, String>) :
		List<Tool<*, *>> by byName.values.toList()

	private val registry = MutableStateFlow(Registry(emptyMap(), emptyMap()))
	val tools: StateFlow<List<Tool<*, *>>> = registry

	/** Throws IllegalArgumentException on an invalid or duplicate name. [owner] groups the tools, see [toolsOf]. Closing the handle unregisters. */
	fun register(tools: List<Tool<*, *>>, owner: String? = null): AutoCloseable {
		tools.forEach { require(nameRegex.matches(it.name)) { "Invalid tool name: ${it.name}" } }
		val added = tools.associateBy { it.name }
		require(added.size == tools.size) { "Duplicate tool names: ${tools.map { it.name }}" }
		val owned = owner?.let { o -> added.keys.associateWith { o } }.orEmpty()
		registry.update { r ->
			require(added.keys.none(r.byName::containsKey)) {
				"Tool already registered: ${added.keys.filter(r.byName::containsKey)}"
			}
			Registry(r.byName + added, r.owners + owned)
		}
		return AutoCloseable {
			registry.update { r ->
				val byName = r.byName.filterNot { (n, t) -> added[n] === t }
				Registry(byName, r.owners.filterKeys(byName::containsKey))
			}
		}
	}

	/** Names of the tools registered with [owner]. */
	fun toolsOf(owner: String): List<String> = registry.value.owners
		.filterValues { it == owner }
		.keys
		.toList()

	/** Typed-JSON entry; `Unit` result is [JsonNull]. Throws [ApiException]. */
	suspend fun call(name: String, args: JsonObject = JsonObject(emptyMap())): JsonElement =
		(registry.value.byName[name] ?: throw ApiException(Code.UnknownTool, "Unknown tool: $name")).invoke(args)

	/** LLM entry: never throws except cancellation. {"ok":true,"result":...} or {"ok":false,"error":{"code":"BadArgs","message":"..."}} */
	suspend fun call(name: String, args: String): String = try {
		val a =
			if (args.isBlank()) {
				JsonObject(emptyMap())
			} else {
				json.parseToJsonElement(args) as? JsonObject
					?: throw ApiException(Code.BadArgs, "Arguments must be a JSON object")
			}
		val r = call(name, a)
		buildJsonObject {
			put("ok", true)
			if (r != JsonNull) put("result", r)
		}
	} catch (e: SerializationException) {
		failure(Code.BadArgs, e.message)
	} catch (e: ApiException) {
		failure(e.code, e.message)
	}.toString()

	private suspend fun <A, R> Tool<A, R>.invoke(args: JsonObject): JsonElement {
		val a =
			try {
				json.decodeFromJsonElement(this.args, args)
			} catch (e: IllegalArgumentException) {
				// includes SerializationException
				throw ApiException(Code.BadArgs, e.message ?: "Invalid arguments")
			}
		return try {
			val r = withContext(context) { run(a) }
			if (r === Unit) JsonNull else json.encodeToJsonElement(result, r)
		} catch (e: CancellationException) {
			throw e
		} catch (e: ApiException) {
			throw e
		} catch (e: IllegalArgumentException) {
			throw ApiException(Code.BadArgs, e.message ?: "Invalid arguments")
		} catch (e: Exception) {
			Log.e(e) { "Tool $name failed" }
			throw ApiException(Code.Failed, e.message ?: e.toString())
		}
	}

	private fun failure(code: Code, msg: String?) = buildJsonObject {
		put("ok", false)
		put(
			"error",
			buildJsonObject {
				put("code", code.name)
				put("message", msg.orEmpty())
			}
		)
	}

	private companion object {
		val nameRegex = Regex("^[a-z][a-z0-9_]*$")

		@OptIn(ExperimentalSerializationApi::class)
		val json =
			Json {
				ignoreUnknownKeys = true
				explicitNulls = false
				encodeDefaults = true
				decodeEnumsCaseInsensitive = true
			}
	}
}
