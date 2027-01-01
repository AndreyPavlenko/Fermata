package me.aap.fermata.addons.felex.data.dict

import okio.BufferedSink

enum class BatchType { Rnd, Least, Mixed }

/** The `.fxd` header. Languages are BCP-47 tags. */
class DictInfo(
	val name: String,
	val sourceLang: String,
	val targetLang: String,
	val ackPhrases: List<String> = emptyList(),
	val skipPhrases: List<String> = emptyList(),
	charMap: Map<Char, String> = emptyMap(),
	val batchSize: Int = BATCH_SIZE,
	val batchType: BatchType = BatchType.Mixed
) {
	/** Lowercase char to its lowercase replacement: own entries, then the source and target language ones. */
	val charMap = builtInCharMap(targetLang) + builtInCharMap(sourceLang) + charMap
	private val ownCharMap = charMap

	/** Writes the [parse] format, throws [IllegalArgumentException] on a value it would not read back. */
	internal fun write(sink: BufferedSink) {
		require('/' !in name) { "Invalid name: '$name'" }
		(ackPhrases + skipPhrases + ownCharMap.values).forEach {
			require(
				'|' !in it && '=' !in it
			) { "Invalid phrase: '$it'" }
		}
		listOfNotNull(
			"$NAME $name",
			"$SRC $sourceLang",
			"$TARGET $targetLang",
			ackPhrases.takeIf { it.isNotEmpty() }?.let { "$ACK ${it.joinToString("|")}" },
			skipPhrases.takeIf { it.isNotEmpty() }?.let { "$SKIP ${it.joinToString("|")}" },
			ownCharMap.takeIf { it.isNotEmpty() }?.let { m ->
				"$CHAR_MAP ${m.entries.joinToString("|") { "${it.key}=${it.value}" }}"
			},
			batchSize.takeIf { it != BATCH_SIZE }?.let { "$BATCH_SIZE_TAG $it" },
			batchType.takeIf { it != BatchType.Mixed }?.let { "$BATCH_TYPE ${it.name}" }
		).forEach {
			checkText(it)
			sink.writeUtf8(it).writeByte('\n'.code)
		}
	}

	override fun toString() = "$name (${language(sourceLang).uppercase()}-${language(targetLang).uppercase()})"

	fun isAck(text: String) = ackPhrases.any { matches(it, text) }

	fun isSkip(text: String) = skipPhrases.any { matches(it, text) }

	/** Ignores case, punctuation and spaces, the [charMap] chars match their replacements. */
	fun matches(a: String, b: String): Boolean {
		val r1 = CharReader(a)
		val r2 = CharReader(b)
		while (true) {
			val c1 = r1.next()
			val c2 = r2.next()
			if (c1 == null || c2 == null) return c1 == c2
			if (!same(r1, r2, c1, c2)) return false
		}
	}

	private fun same(r1: CharReader, r2: CharReader, c1: Char, c2: Char): Boolean {
		val l1 = c1.lowercaseChar()
		val l2 = c2.lowercaseChar()
		if (l1 == l2) return true
		charMap[l1]?.let { return mapped(it, l2, r2) }
		return charMap[l2]?.let { mapped(it, l1, r1) } ?: false
	}

	private fun mapped(to: String, c: Char, r: CharReader) = when (to.length) {
		1 -> c == to[0]
		2 -> c == to[0] && r.next()?.lowercaseChar() == to[1]
		else -> false
	}

	// shortcut: BMP chars only, supplementary ones are compared as surrogate pairs (exact match).
	private class CharReader(private val s: String) {
		private var i = 0

		fun next(): Char? {
			while (i < s.length) {
				val c = s[i++]
				if (c !in IGNORED) return c
			}
			return null
		}
	}

	companion object {
		const val BATCH_SIZE = 10
		private const val IGNORED = ".,?!:;\"'/\\() "

		/** Parses the leading `#` lines, null if the name or a language is missing. */
		fun parse(lines: Sequence<String>): DictInfo? {
			val tags = HashMap<String, String>()
			lines.takeWhile { it.startsWith('#') }.forEach { l ->
				TAGS.firstOrNull(l::startsWith)?.let { tags[it] = l.substring(it.length).trim() }
			}
			val name = tags[NAME]?.substringAfterLast('/')?.takeIf(String::isNotEmpty) ?: return null
			return DictInfo(
				name,
				tags[SRC] ?: return null,
				tags[TARGET] ?: return null,
				phrases(tags[ACK]),
				phrases(tags[SKIP]),
				phrases(tags[CHAR_MAP])
					.mapNotNull { p ->
						p
							.split('=')
							.takeIf { it.size == 2 }
							?.map { it.trim().lowercase() }
							?.takeIf { it.none(String::isEmpty) }
					}.associate { it[0][0] to it[1] },
				tags[BATCH_SIZE_TAG]?.toIntOrNull()?.takeIf { it > 0 } ?: BATCH_SIZE,
				BatchType.entries.firstOrNull { it.name.equals(tags[BATCH_TYPE], true) } ?: BatchType.Mixed
			)
		}

		private fun phrases(s: String?) = s
			?.split('|')
			?.map(String::trim)
			?.filter(String::isNotEmpty)
			.orEmpty()

		private fun language(tag: String) = tag.substringBefore('-').substringBefore('_').lowercase()

		private fun builtInCharMap(lang: String): Map<Char, String> = when (language(lang)) {
			"es" -> mapOf('ñ' to "n")
			"de" -> mapOf('ß' to "ss")
			"ru" -> mapOf('ё' to "е")
			"fr" -> mapOf('é' to "e", 'è' to "e", 'ê' to "e", 'ë' to "e", 'ç' to "c")
			"it" -> mapOf('à' to "a", 'á' to "a", 'â' to "a", 'ä' to "a", 'è' to "e", 'é' to "e", 'ê' to "e", 'ë' to "e")
			else -> emptyMap()
		}

		private const val NAME = "#Name"
		private const val SRC = "#SourceLang"
		private const val TARGET = "#TargetLang"
		private const val ACK = "#AckPhrase"
		private const val SKIP = "#SkipPhrase"
		private const val CHAR_MAP = "#CharMap"
		private const val BATCH_SIZE_TAG = "#BatchSize"
		private const val BATCH_TYPE = "#BatchType"
		private val TAGS = listOf(NAME, SRC, TARGET, ACK, SKIP, CHAR_MAP, BATCH_SIZE_TAG, BATCH_TYPE)
	}
}
