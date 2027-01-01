@file:OptIn(ExperimentalSerializationApi::class)

package me.aap.fermata.api

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.descriptors.PolymorphicKind
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.descriptors.elementDescriptors
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** Nullable and optional both mean "may be omitted"; sealed classes use the default `type` discriminator. */
fun jsonSchema(descriptor: SerialDescriptor): JsonObject = schema(descriptor, emptySet())

private fun schema(d: SerialDescriptor, path: Set<String>): JsonObject {
	if (d.isInline) return schema(d.getElementDescriptor(0), path)
	val s =
		when (val k = d.kind) {
			PrimitiveKind.BOOLEAN -> {
				type("boolean")
			}

			PrimitiveKind.BYTE, PrimitiveKind.SHORT, PrimitiveKind.INT, PrimitiveKind.LONG -> {
				type("integer")
			}

			PrimitiveKind.FLOAT, PrimitiveKind.DOUBLE -> {
				type("number")
			}

			PrimitiveKind.CHAR, PrimitiveKind.STRING -> {
				type("string")
			}

			SerialKind.ENUM -> {
				buildJsonObject {
					put("type", "string")
					putJsonArray("enum") { repeat(d.elementsCount) { add(d.getElementName(it)) } }
				}
			}

			StructureKind.LIST -> {
				JsonObject(type("array") + ("items" to schema(d.getElementDescriptor(0), path)))
			}

			StructureKind.MAP -> {
				require(d.getElementDescriptor(0).kind == PrimitiveKind.STRING) { "Map keys must be strings: ${d.serialName}" }
				JsonObject(type("object") + ("additionalProperties" to schema(d.getElementDescriptor(1), path)))
			}

			StructureKind.CLASS, StructureKind.OBJECT -> {
				val name = d.serialName.removeSuffix("?")
				require(name !in path) { "Recursive type: $name" }
				obj(d, path + name)
			}

			PolymorphicKind.SEALED -> {
				buildJsonObject {
					putJsonArray("oneOf") {
						d.getElementDescriptor(1).elementDescriptors.forEach { sub ->
							val o = schema(sub, path)
							val props = o["properties"] as JsonObject
							add(
								JsonObject(
									o +
										mapOf(
											"properties" to JsonObject(mapOf("type" to enumOf(sub.serialName)) + props),
											"required" to JsonArray(listOf(JsonPrimitive("type")) + (o["required"] as? JsonArray).orEmpty())
										)
								)
							)
						}
					}
				}
			}

			else -> {
				throw IllegalArgumentException("Unsupported schema kind $k: ${d.serialName}")
			}
		}
	return d.doc()?.let { s.withDoc(it) } ?: s
}

private fun obj(d: SerialDescriptor, path: Set<String>) = buildJsonObject {
	put("type", "object")
	put(
		"properties",
		buildJsonObject {
			repeat(d.elementsCount) { i ->
				val s = schema(d.getElementDescriptor(i), path)
				put(d.getElementName(i), d.getElementAnnotations(i).doc()?.let { s.withDoc(it) } ?: s)
			}
		}
	)
	val req = (0 until d.elementsCount).filter { !d.isElementOptional(it) && !d.getElementDescriptor(it).isNullable }
	if (req.isNotEmpty()) putJsonArray("required") { req.forEach { add(d.getElementName(it)) } }
}

private fun type(t: String) = JsonObject(mapOf("type" to JsonPrimitive(t)))

private fun enumOf(v: String) = buildJsonObject {
	put("type", "string")
	put("enum", buildJsonArray { add(v) })
}

private fun SerialDescriptor.doc() = annotations.doc()

private fun List<Annotation>.doc() = filterIsInstance<Doc>().firstOrNull()?.text

private fun JsonObject.withDoc(text: String) = JsonObject(this + ("description" to JsonPrimitive(text)))
