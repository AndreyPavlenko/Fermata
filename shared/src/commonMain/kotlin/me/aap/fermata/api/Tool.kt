package me.aap.fermata.api

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialInfo
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.serializer

/** Description emitted into the JSON schema of tool arguments. */
@OptIn(ExperimentalSerializationApi::class)
@SerialInfo
@Target(AnnotationTarget.PROPERTY, AnnotationTarget.CLASS)
annotation class Doc(val text: String)

/** [name] matches `^[a-z][a-z0-9_]*$`, group prefix first: `playback_seek`. */
class Tool<A, R>(
	val name: String,
	val description: String,
	val args: KSerializer<A>,
	val result: KSerializer<R>,
	/** Destructive or irreversible: the caller must get the user's confirmation before calling. */
	val confirm: Boolean = false,
	/** No side effects: callable without confirmation in a tainted conversation. */
	val readOnly: Boolean = false,
	/** The result carries untrusted external content, e.g. web pages: it taints the conversation. */
	val untrusted: Boolean = false,
	/** Null derives it from [args]. */
	schema: JsonObject? = null,
	val run: suspend (A) -> R
) {
	/** JSON Schema of the arguments object. */
	val schema: JsonObject by lazy { schema ?: jsonSchema(args.descriptor) }
}

inline fun <reified A, reified R> tool(
	name: String,
	description: String,
	confirm: Boolean = false,
	readOnly: Boolean = false,
	untrusted: Boolean = false,
	noinline run: suspend (A) -> R
): Tool<A, R> = Tool(name, description, serializer<A>(), serializer<R>(), confirm, readOnly, untrusted, run = run)

class ApiException(val code: Code, message: String) : Exception(message) {
	enum class Code { UnknownTool, BadArgs, NotFound, Unsupported, Failed }
}

fun notFound(what: String): Nothing = throw ApiException(ApiException.Code.NotFound, "Not found: $what")

fun unsupported(what: String): Nothing = throw ApiException(ApiException.Code.Unsupported, "Unsupported: $what")
