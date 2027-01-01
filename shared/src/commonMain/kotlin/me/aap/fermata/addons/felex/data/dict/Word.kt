package me.aap.fermata.addons.felex.data.dict

import okio.BufferedSink

class Example(val text: String, val translation: String?)

class Translation(val text: String, val examples: List<Example>)

/**
 * A dictionary entry. The bracketed part of [raw] is an optional prefix, e.g. `[das] Geld`:
 * [word] is `Geld`, the lookup key; [expr] is `das Geld`, the spoken form.
 */
class Word(val raw: String, val translations: List<Translation>) {
	val word: String
	val expr: String

	/** 0..100 */
	var dirProgress = 0
		internal set
	var revProgress = 0
		internal set
	val progress get() = (dirProgress + revProgress) / 2

	init {
		val i = raw.indexOf('[')
		if (i < 0) {
			word = raw
			expr = raw
		} else {
			val e = StringBuilder(raw.substring(0, i))
			val w = StringBuilder()
			var skip = true
			raw.substring(i).forEach { c ->
				when (c) {
					'[' -> {
						skip = true
					}

					']' -> {
						skip = false
					}

					else -> {
						e.append(c)
						if (!skip) w.append(c)
					}
				}
			}
			word = w.trim().toString()
			expr = e.trim().toString()
		}
	}

	override fun toString() = raw
}

/** Parses the words after the header: col 0 is a word, 1/2/3 tabs are a translation/example/example translation. */
internal fun parseWords(lines: Sequence<String>): List<Word> {
	val words = ArrayList<Word>()
	var raw: String? = null
	val trans = ArrayList<Translation>()
	var text: String? = null
	val examples = ArrayList<Example>()
	var example: String? = null
	var exampleTrans: String? = null

	fun endExample() {
		example?.let { examples += Example(it, exampleTrans) }
		example = null
		exampleTrans = null
	}

	fun endTranslation() {
		endExample()
		text?.let { trans += Translation(it, examples.toList()) }
		text = null
		examples.clear()
	}

	fun endWord() {
		endTranslation()
		raw?.let { words += Word(it, trans.toList()) }
		raw = null
		trans.clear()
	}

	lines.dropWhile { it.startsWith('#') }.filter(String::isNotBlank).forEach { l ->
		when {
			l.startsWith("\t\t\t") -> {
				if (example != null) exampleTrans = l.trim()
			}

			l.startsWith("\t\t") -> {
				endExample()
				if (text != null) example = l.trim()
			}

			l.startsWith('\t') -> {
				endTranslation()
				if (raw != null) text = l.trim()
			}

			else -> {
				endWord()
				raw = l.trim()
			}
		}
	}
	endWord()
	return words.sortedWith(WORD_ORDER)
}

internal val WORD_ORDER = compareBy(String.CASE_INSENSITIVE_ORDER, Word::word)

/** Throws [IllegalArgumentException] if [parseWords] would not read the written word back. */
internal fun Word.validate() {
	require(!raw.startsWith('#') && word.isNotBlank()) { "Invalid word: '$raw'" }
	checkText(raw)
	translations.forEach { t ->
		checkText(t.text)
		t.examples.forEach { e ->
			checkText(e.text)
			e.translation?.let(::checkText)
		}
	}
}

/** Non-blank, trimmed, single line, no tabs. */
internal fun checkText(s: String) =
	require(s.isNotBlank() && s.trim() == s && s.none { it == '\t' || it == '\n' || it == '\r' }) { "Invalid text: '$s'" }

/** Writes [words] in the [parseWords] format. */
internal fun BufferedSink.writeWords(words: List<Word>) = words.forEach { w ->
	writeUtf8(w.raw).writeByte('\n'.code)
	w.translations.forEach { t ->
		writeUtf8("\t").writeUtf8(t.text).writeByte('\n'.code)
		t.examples.forEach { e ->
			writeUtf8("\t\t").writeUtf8(e.text).writeByte('\n'.code)
			e.translation?.let { writeUtf8("\t\t\t").writeUtf8(it).writeByte('\n'.code) }
		}
	}
}
