package me.aap.fermata.addons.felex.data

import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.receiveAsFlow
import me.aap.fermata.addons.felex.data.dict.BatchType
import me.aap.fermata.addons.felex.data.dict.Dict
import me.aap.fermata.addons.felex.data.dict.Word
import me.aap.fermata.core.service.SpeechToText
import me.aap.fermata.core.service.TextToSpeech
import me.aap.fermata.core.util.Log

enum class TutorMode { Direct, Reverse, Mixed, Listening }

/**
 * Speaks a word or its translation and listens for the answer: a match or an ack phrase is +10, a skip phrase or
 * the second wrong answer reveals the answer and is -10. Listening mode speaks the word and its translations.
 */
class DictTutor(
	private val dict: Dict,
	private val mode: TutorMode,
	private val tts: TextToSpeech,
	private val stt: SpeechToText,
	private val rnd: Random = Random.Default
) {
	private val info = dict.info
	private val queueSize = if (mode == TutorMode.Listening) 100 else info.batchSize * 2
	private val queue = ArrayList<Word>(queueSize)
	private var cursor = 0
	private var task: Task? = null
	private val _text = MutableStateFlow("" to "")
	private val _error = MutableStateFlow<String?>(null)
	private val _listening = MutableStateFlow(false)
	private val answers = Channel<String>(Channel.CONFLATED)

	/** The prompt and the answer, or the translation. */
	val text: StateFlow<Pair<String, String>> = _text.asStateFlow()
	val error: StateFlow<String?> = _error.asStateFlow()
	val listening: StateFlow<Boolean> = _listening.asStateFlow()

	private val wordProgress: (Word) -> Int =
		when (mode) {
			TutorMode.Direct, TutorMode.Listening -> Word::dirProgress
			TutorMode.Reverse -> Word::revProgress
			TutorMode.Mixed -> Word::progress
		}

	/** Runs until cancelled, the next call continues the current word. */
	suspend fun run() {
		dict.words()
		while (true) {
			val t = task ?: nextWord()?.let { Task(it) }?.also { task = it } ?: throw IllegalStateException("Empty dictionary")
			try {
				step(t)
			} catch (e: CancellationException) {
				throw e
			} catch (e: Exception) {
				Log.e(e) { "Tutor failed" }
				_error.value = e.message ?: e.toString()
				delay(ERROR_DELAY)
			}
		}
	}

	/** Handles [text] as a recognized answer; false if not waiting for an answer. */
	fun answer(text: String) = _listening.value && answers.trySend(text).isSuccess

	/** Moves to the next/previous word, call while not running. */
	fun skip(forward: Boolean) {
		if (!forward) cursor = (cursor - 2).coerceAtLeast(0)
		task = null
	}

	private suspend fun step(t: Task) {
		show(t.speak, "")
		tts.speak(t.speak, t.speakLang)
		if (mode == TutorMode.Listening) return reveal(t)
		var outcome: Boolean? = null
		answers.tryReceive()
		// Before Ready: the recognizer takes the audio focus earlier, which pauses a player that is not listening.
		_listening.value = true
		try {
			merge(
				stt.recognize(t.answerLang, t.hints(dict.words())),
				answers.receiveAsFlow().map {
					SpeechToText.Result.Final(listOf(it))
				}
			).firstOrNull { r ->
				val texts =
					when (r) {
						SpeechToText.Result.Ready -> {
							emptyList()
						}

						is SpeechToText.Result.Partial -> {
							listOf(r.text)
						}

						is SpeechToText.Result.Final -> {
							r.texts
						}
					}
				val matched = texts.firstOrNull(t::valid) ?: texts.firstOrNull(info::isAck)
				val skipped = if (matched == null) texts.firstOrNull(info::isSkip) else null
				outcome = matched?.let { true } ?: skipped?.let { false }
				(matched ?: skipped ?: texts.firstOrNull())?.let { show(t.speak, it) }
				outcome != null || r is SpeechToText.Result.Final
			}
		} finally {
			_listening.value = false
		}
		when (outcome) {
			true -> {
				task = null
				dict.incrProgress(t.w, t.direct, 10)
				delay(NEXT_DELAY)
			}

			false -> {
				reveal(t)
			}

			null -> {
				delay(NEXT_DELAY)
				if (++t.attempt > 1) reveal(t)
			}
		}
	}

	/** Speaks the answer and moves to the next word. */
	private suspend fun reveal(t: Task) {
		if (mode != TutorMode.Listening) dict.incrProgress(t.w, t.direct, -10)
		if (t.direct) {
			t.w.translations.forEach {
				show(t.speak, it.text)
				tts.speak(it.text, info.targetLang)
			}
		} else {
			show(t.speak, t.w.expr)
			tts.speak(t.w.expr, info.sourceLang)
		}
		task = null
		delay(NEXT_DELAY)
	}

	private fun show(prompt: String, answer: String) {
		_error.value = null
		_text.value = prompt to answer
	}

	private suspend fun nextWord(): Word? {
		if (cursor < queue.size) return queue[cursor++]
		val batch = info.batchSize
		val remain = queueSize - queue.size
		if (remain < batch) queue.subList(0, (batch - remain).coerceAtMost(queue.size)).clear()
		cursor = queue.size
		val type = if (mode == TutorMode.Listening) BatchType.Rnd else info.batchType
		val dictProgress =
			when (mode) {
				TutorMode.Direct -> dict.dirProgress
				TutorMode.Reverse -> dict.revProgress
				else -> dict.progress
			}
		val words = dict.words()
		val next =
			if (type == BatchType.Least || (type == BatchType.Mixed && dictProgress < 80)) {
				leastProgress(words, batch, wordProgress)
			} else {
				shuffledLeastProgress(words, batch, wordProgress, rnd)
			}
		// No repetition at the batch boundary.
		if (cursor > 0 && next.size > 1 && next[0] === queue[cursor - 1]) {
			queue += next.drop(1)
			queue += next[0]
		} else {
			queue += next
		}
		return queue.getOrNull(cursor)?.also { cursor++ }
	}

	private inner class Task(val w: Word) {
		val direct =
			when (mode) {
				TutorMode.Direct, TutorMode.Listening -> true
				TutorMode.Reverse -> false
				TutorMode.Mixed -> rnd.nextBoolean()
			}
		val speak = if (direct || w.translations.isEmpty()) w.expr else w.translations.random(rnd).text
		val speakLang = if (direct) info.sourceLang else info.targetLang
		val answerLang = if (direct) info.targetLang else info.sourceLang
		var attempt = 0

		fun valid(text: String) = if (direct) {
			w.translations.any { info.matches(it.text, text) }
		} else {
			info.matches(w.word, text) || (w.expr != w.word && info.matches(w.expr, text))
		}

		/** Answers, ack/skip phrases, then random dictionary distractors, so the bias is not toward the answer only. */
		fun hints(words: List<Word>) = (
			(if (direct) w.translations.asSequence().map { it.text } else sequenceOf(w.expr)) +
				info.ackPhrases + info.skipPhrases +
				generateSequence { words.randomOrNull(rnd) }
					.take(MAX_HINTS)
					.filter { it !== w }
					.mapNotNull { if (direct) it.translations.randomOrNull(rnd)?.text else it.expr }
			).distinct().take(MAX_HINTS).toList()
	}

	private companion object {
		/** Whisper fits ~70 short hints in its prompt and drops the rest itself, lowest priority first. */
		const val MAX_HINTS = 64
		const val NEXT_DELAY = 1000L
		const val ERROR_DELAY = 10_000L
	}
}

/** At most [max] words with the lowest progress, ties in the dictionary order. */
internal fun leastProgress(words: List<Word>, max: Int, progress: (Word) -> Int): List<Word> =
	if (words.size <= max) words else words.sortedBy(progress).take(max)

/** At most [max] words with the lowest progress, ties and the result in random order. */
internal fun shuffledLeastProgress(words: List<Word>, max: Int, progress: (Word) -> Int, rnd: Random): List<Word> =
	words
		.shuffled(rnd)
		.sortedBy(progress)
		.take(max)
		.shuffled(rnd)
