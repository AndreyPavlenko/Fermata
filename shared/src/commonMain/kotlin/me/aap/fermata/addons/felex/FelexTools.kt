package me.aap.fermata.addons.felex

import kotlinx.serialization.Serializable
import me.aap.fermata.addon.AddonContext
import me.aap.fermata.addons.felex.data.FelexDict
import me.aap.fermata.addons.felex.data.FelexFolder
import me.aap.fermata.addons.felex.data.FelexProvider
import me.aap.fermata.addons.felex.data.TutorMode
import me.aap.fermata.addons.felex.data.dict.DictInfo
import me.aap.fermata.addons.felex.data.dict.DictMgr
import me.aap.fermata.addons.felex.data.dict.Example
import me.aap.fermata.addons.felex.data.dict.Translation
import me.aap.fermata.addons.felex.data.dict.Word
import me.aap.fermata.api.Doc
import me.aap.fermata.api.Tool
import me.aap.fermata.api.notFound
import me.aap.fermata.api.tool
import me.aap.fermata.media.Browsable

private const val MAX_LIMIT = 200

internal fun felexTools(ctx: AddonContext): List<Tool<*, *>> = listOf(
	tool<DictionariesArgs, DictionariesResult>(
		"felex_dictionaries",
		"List the folders and dictionaries of a Felex folder, the root by default.",
		readOnly = true
	) { a ->
		val items = folder(a.folder).children()
		DictionariesResult(
			items.filterIsInstance<FelexFolder>().map { NamedDto(it.id, it.name) },
			items.filterIsInstance<FelexDict>().map { it.toDto() }
		)
	},
	tool<StartTutorArgs, Unit>(
		"felex_start_tutor",
		"Start the Felex tutor of a dictionary in a mode; stop, pause or skip it with the playback tools."
	) { a ->
		ctx.app.open(FelexProvider.get("${a.dictionary}/${a.mode.name}") ?: notFound("tutor: ${a.dictionary}/${a.mode}"))
	},
	tool<AnswerArgs, AnswerResult>(
		"felex_answer",
		"Submit the spoken answer to the Felex tutor question that is waiting for one."
	) { a ->
		AnswerResult(FelexProvider.answer(a.text))
	},
	tool<WordsArgs, WordsResult>(
		"felex_words",
		"List or search the words of a dictionary by a substring of the word or its translations.",
		readOnly = true
	) { a ->
		require(a.offset >= 0 && a.limit in 1..MAX_LIMIT) { "Offset must be >= 0, limit must be 1..$MAX_LIMIT" }
		val words = dict(a.dictionary).dict.words()
		val found =
			a.query?.let { q ->
				words.filter { w -> w.word.contains(q, true) || w.translations.any { it.text.contains(q, true) } }
			}
				?: words
		WordsResult(found.size, found.drop(a.offset).take(a.limit).map(Word::toDto))
	},
	tool<PutWordArgs, Unit>(
		"felex_put_word",
		"Add a word to a dictionary, or replace the word with the lookup key replace."
	) { a ->
		require(a.translations.isNotEmpty()) { "Translations must not be empty" }
		dict(a.dictionary).dict.put(Word(a.word, a.translations.map(TranslationDto::toData)), a.replace)
	},
	tool<RemoveWordArgs, Unit>(
		"felex_remove_word",
		"Remove a word from a dictionary by its lookup key.",
		confirm = true
	) { a ->
		if (!dict(a.dictionary).dict.remove(a.word)) notFound("word: ${a.word}")
	},
	tool<CreateDictionaryArgs, String>(
		"felex_create_dictionary",
		"Create an empty dictionary file in a folder and return its id."
	) { a ->
		val parent = folder(a.folder)
		val mgr = (parent as? FelexFolder)?.mgr ?: DictMgr.root()
		FelexDict(mgr.create(a.name, DictInfo(a.title ?: a.name, a.sourceLang, a.targetLang)), parent).id
	},
	tool<DictionaryArgs, Unit>(
		"felex_delete_dictionary",
		"Delete a dictionary file with its progress.",
		confirm = true
	) { a ->
		FelexProvider.delete(dict(a.dictionary))
	},
	tool<DictionaryArgs, Unit>(
		"felex_reset_progress",
		"Reset the learning progress of all words in a dictionary to zero.",
		confirm = true
	) { a ->
		dict(a.dictionary).dict.wipeProgress()
	}
)

/** The folder [id], the root if null; a folder or the provider is expected. */
private suspend fun folder(id: String?): Browsable =
	when (val m = if (id == null) FelexProvider else FelexProvider.get(id)) {
		FelexProvider, is FelexFolder -> m as Browsable
		else -> notFound("folder: $id")
	}

private suspend fun dict(id: String) = FelexProvider.get(id) as? FelexDict ?: notFound("dictionary: $id")

private fun FelexDict.toDto() =
	DictDto(id, dict.info.name, dict.info.sourceLang, dict.info.targetLang, dict.wordsCount, dict.progress)

private fun Word.toDto() = WordDto(raw, translations.map(Translation::toDto), progress)

private fun Translation.toDto() = TranslationDto(text, examples.map { ExampleDto(it.text, it.translation) })

private fun TranslationDto.toData() = Translation(text, examples.map { Example(it.text, it.translation) })

@Serializable
private class DictionariesArgs(
	@Doc("Folder id; the root if omitted")
	val folder: String? = null
)

@Serializable
private class DictionariesResult(val folders: List<NamedDto>, val dictionaries: List<DictDto>)

@Serializable
private class NamedDto(val id: String, val name: String)

@Serializable
private class DictDto(
	val id: String,
	@Doc("Display name")
	val name: String,
	val sourceLang: String,
	val targetLang: String,
	val words: Int,
	@Doc("Learning progress 0..100")
	val progress: Int
)

@Serializable
private class DictionaryArgs(
	@Doc("Dictionary id")
	val dictionary: String
)

@Serializable
private class StartTutorArgs(
	@Doc("Dictionary id")
	val dictionary: String,
	val mode: TutorMode = TutorMode.Direct
)

@Serializable
private class AnswerArgs(
	@Doc("Recognized answer text")
	val text: String
)

@Serializable
private class AnswerResult(
	@Doc("False if no tutor question is waiting for an answer")
	val accepted: Boolean
)

@Serializable
private class WordsArgs(
	@Doc("Dictionary id")
	val dictionary: String,
	@Doc("Case-insensitive substring of the word or its translations; all words if omitted")
	val query: String? = null,
	val offset: Int = 0,
	@Doc("Max words to return, 1..200")
	val limit: Int = 50
)

@Serializable
private class WordsResult(
	@Doc("Words matching the query, before offset and limit")
	val total: Int,
	val words: List<WordDto>
)

@Serializable
private class PutWordArgs(
	@Doc("Dictionary id")
	val dictionary: String,
	@Doc("Word in its raw form, e.g. \"[der] Hund\"")
	val word: String,
	@Doc("Non-empty list of translations")
	val translations: List<TranslationDto>,
	@Doc("Lookup key of the word to replace; the progress of the replaced word is kept")
	val replace: String? = null
)

@Serializable
private class RemoveWordArgs(
	@Doc("Dictionary id")
	val dictionary: String,
	@Doc("Lookup key of the word, the word without brackets")
	val word: String
)

@Serializable
private class CreateDictionaryArgs(
	@Doc("File name of the dictionary, without extension")
	val name: String,
	@Doc("Display name; the file name if omitted")
	val title: String? = null,
	@Doc("BCP-47 source language, e.g. de")
	val sourceLang: String,
	@Doc("BCP-47 target language, e.g. ru")
	val targetLang: String,
	@Doc("Folder id; the root if omitted")
	val folder: String? = null
)

@Serializable
private class WordDto(
	@Doc("Word in its raw form, e.g. \"[der] Hund\"")
	val word: String,
	val translations: List<TranslationDto>,
	@Doc("Learning progress 0..100, read-only")
	val progress: Int = 0
)

@Serializable
private class TranslationDto(val text: String, val examples: List<ExampleDto> = emptyList())

@Serializable
private class ExampleDto(val text: String, val translation: String? = null)
