package me.aap.fermata.ui.settings

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.Bookmarks
import androidx.compose.material.icons.filled.ClosedCaption
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.FormatSize
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.ModelTraining
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.Translate
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.models_delete_parakeet
import fermata.shared.generated.resources.models_delete_whisper
import fermata.shared.generated.resources.settings_default_value
import fermata.shared.generated.resources.settings_saved_sub
import fermata.shared.generated.resources.settings_saved_sub2
import fermata.shared.generated.resources.settings_sub_lang
import fermata.shared.generated.resources.settings_sub_selector
import fermata.shared.generated.resources.settings_sub_selector_note
import fermata.shared.generated.resources.settings_sub_size
import fermata.shared.generated.resources.settings_subtitles
import fermata.shared.generated.resources.settings_subtitles_auto_generate
import fermata.shared.generated.resources.settings_subtitles_auto_generate_note
import fermata.shared.generated.resources.settings_subtitles_auto_translate
import fermata.shared.generated.resources.settings_subtitles_auto_translate_note
import fermata.shared.generated.resources.settings_subtitles_engine
import fermata.shared.generated.resources.settings_subtitles_generator
import fermata.shared.generated.resources.settings_subtitles_generator_langs_note
import fermata.shared.generated.resources.settings_subtitles_gpu
import fermata.shared.generated.resources.settings_subtitles_language_auto
import fermata.shared.generated.resources.settings_subtitles_languages
import fermata.shared.generated.resources.settings_subtitles_lookahead
import fermata.shared.generated.resources.settings_subtitles_lookahead_value
import fermata.shared.generated.resources.settings_subtitles_model
import fermata.shared.generated.resources.settings_subtitles_translate_to
import fermata.shared.generated.resources.settings_subtitles_translator
import fermata.shared.generated.resources.settings_subtitles_translator_impl
import fermata.shared.generated.resources.settings_subtitles_translator_impl_note
import fermata.shared.generated.resources.settings_subtitles_translator_langs_note
import fermata.shared.generated.resources.settings_subtitles_translator_vram_note
import kotlinx.coroutines.CancellationException
import me.aap.fermata.BuildConfig
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.prefs.Setting
import me.aap.fermata.core.util.Log
import me.aap.fermata.media.Media
import me.aap.fermata.media.MediaPrefs
import me.aap.fermata.media.Playable
import me.aap.fermata.player.SubLang
import me.aap.fermata.player.SubSelector
import me.aap.fermata.player.SubTrack2Pref
import me.aap.fermata.player.SubTrackPref
import me.aap.fermata.player.SubtitleScale
import me.aap.fermata.player.SubtitleScales
import me.aap.fermata.player.selectorPatterns
import me.aap.fermata.player.subtitles.ASR_ENGINES
import me.aap.fermata.player.subtitles.AutoSubtitles
import me.aap.fermata.player.subtitles.AutoTranslate
import me.aap.fermata.player.subtitles.ENGINE_WHISPER
import me.aap.fermata.player.subtitles.LLM_MODELS
import me.aap.fermata.player.subtitles.LlmModel
import me.aap.fermata.player.subtitles.MAX_LOOKAHEAD
import me.aap.fermata.player.subtitles.MIN_LOOKAHEAD
import me.aap.fermata.player.subtitles.OPUS_MT
import me.aap.fermata.player.subtitles.PARAKEET_FILES
import me.aap.fermata.player.subtitles.SttWhisperModel
import me.aap.fermata.player.subtitles.SubtitleEngine
import me.aap.fermata.player.subtitles.SubtitlesLangs
import me.aap.fermata.player.subtitles.SubtitlesLookahead
import me.aap.fermata.player.subtitles.TRANSLATORS
import me.aap.fermata.player.subtitles.TranslateLang
import me.aap.fermata.player.subtitles.TranslatorGpu
import me.aap.fermata.player.subtitles.WHISPER_MODELS
import me.aap.fermata.player.subtitles.WhisperGpu
import me.aap.fermata.player.subtitles.WhisperModel
import me.aap.fermata.player.subtitles.WhisperModelName
import me.aap.fermata.player.subtitles.activeSubtitleLanguages
import me.aap.fermata.player.subtitles.asrEngineName
import me.aap.fermata.player.subtitles.defaultTranslateLang
import me.aap.fermata.player.subtitles.languageDisplayName
import me.aap.fermata.player.subtitles.parakeetModels
import me.aap.fermata.player.subtitles.subtitleEngine
import me.aap.fermata.player.subtitles.systemLanguage
import me.aap.fermata.player.subtitles.translateLangs
import me.aap.fermata.player.subtitles.translationLanguages
import me.aap.fermata.player.subtitles.translator
import me.aap.fermata.player.subtitles.translatorEngine
import me.aap.fermata.player.subtitles.translatorModels
import me.aap.fermata.player.subtitles.translatorName
import me.aap.fermata.player.subtitles.usedAsrModelFiles
import me.aap.fermata.player.subtitles.whisperModel
import me.aap.fermata.player.subtitles.whisperModels
import me.aap.fermata.ui.component.DeleteUnusedModels
import me.aap.fermata.ui.component.DropdownPreferenceRow
import me.aap.fermata.ui.component.LinkPreferenceRow
import me.aap.fermata.ui.component.MultiChoicePreferenceRow
import me.aap.fermata.ui.component.PreferenceNote
import me.aap.fermata.ui.component.PreferenceScreen
import me.aap.fermata.ui.component.SettingDropdown
import me.aap.fermata.ui.component.SettingMultiChoice
import me.aap.fermata.ui.component.SettingSlider
import me.aap.fermata.ui.component.SettingSwitch
import me.aap.fermata.ui.component.SettingText
import me.aap.fermata.ui.component.sizeText
import org.jetbrains.compose.resources.stringResource

/** The subtitles settings of [m], null = global. */
@Composable
fun SubtitlesScreen(m: Media?, onShowGenerator: () -> Unit, onShowTranslator: () -> Unit, onNavigateBack: () -> Unit) {
	PreferenceScreen(stringResource(Res.string.settings_subtitles), onNavigateBack) {
		m?.let { ScopeNote(it) }
		SettingText(
			SubSelector,
			m,
			Icons.Filled.FilterList,
			stringResource(Res.string.settings_sub_selector),
			minLines = 3,
			isError = { selectorPatterns(it).any { p -> p == null } }
		)
		PreferenceNote(stringResource(Res.string.settings_sub_selector_note))
		LanguageDropdown(SubLang, m, Icons.Filled.Subtitles, stringResource(Res.string.settings_sub_lang))
		SettingDropdown(
			SubtitleScale,
			m,
			Icons.Filled.FormatSize,
			stringResource(Res.string.settings_sub_size),
			SubtitleScales
		) { "$it%" }
		if (m is Playable) {
			SavedTrack(SubTrackPref, m, Icons.Filled.Bookmark, stringResource(Res.string.settings_saved_sub))
			SavedTrack(SubTrack2Pref, m, Icons.Filled.Bookmarks, stringResource(Res.string.settings_saved_sub2))
		}
		LinkPreferenceRow(
			Icons.Filled.ClosedCaption,
			stringResource(Res.string.settings_subtitles_generator),
			onClick = onShowGenerator
		)
		LinkPreferenceRow(
			Icons.Filled.Translate,
			stringResource(Res.string.settings_subtitles_translator),
			onClick = onShowTranslator
		)
	}
}

/** The translator settings of [m], null = global. */
@Composable
fun TranslatorScreen(m: Media?, onNavigateBack: () -> Unit) {
	PreferenceScreen(stringResource(Res.string.settings_subtitles_translator), onNavigateBack) {
		if (m != null) {
			ScopeNote(m)
			SettingSwitch(
				AutoTranslate,
				m,
				Icons.Filled.Translate,
				stringResource(Res.string.settings_subtitles_auto_translate)
			)
			PreferenceNote(stringResource(Res.string.settings_subtitles_auto_translate_note))
			val default = stringResource(Res.string.settings_default_value, languageDisplayName(defaultTranslateLang()))
			SettingDropdown(
				TranslateLang,
				m,
				Icons.Filled.Language,
				stringResource(Res.string.settings_subtitles_translate_to),
				listOf("") + rememberTranslationLanguages(remember { translatorEngine().id })
			) { if (it.isEmpty()) default else languageDisplayName(it) }
		} else {
			var langs by remember { mutableStateOf(translateLangs) }
			var impl by remember { mutableStateOf(translatorEngine().id) }
			MultiChoicePreferenceRow(
				icon = Icons.Filled.Language,
				title = stringResource(Res.string.settings_subtitles_languages),
				selected = langs,
				options = rememberTranslationLanguages(impl),
				label = ::languageDisplayName,
				emptyLabel = languageDisplayName(systemLanguage()),
				onSelect = {
					langs = it
					translateLangs = it
				}
			)
			PreferenceNote(stringResource(Res.string.settings_subtitles_translator_langs_note))
			if (TRANSLATORS.size > 1) {
				val label = { id: String ->
					LLM_MODELS.find { it.id == id }?.let { "${it.name} (${sizeText(it.file.size)})" } ?: translatorName(id)
				}
				DropdownPreferenceRow(
					icon = Icons.Filled.Translate,
					title = stringResource(Res.string.settings_subtitles_translator_impl),
					value = label(impl),
					options = TRANSLATORS,
					label = label,
					onSelect = {
						impl = it
						translator = it
					}
				)
				PreferenceNote(stringResource(Res.string.settings_subtitles_translator_impl_note))
				if (BuildConfig.VULKAN && !getPlatform().isAndroid) {
					PreferenceNote(stringResource(Res.string.settings_subtitles_translator_vram_note))
				}
			}
			if (BuildConfig.VULKAN && impl != OPUS_MT) {
				SettingSwitch(TranslatorGpu, null, Icons.Filled.Memory, stringResource(Res.string.settings_subtitles_gpu))
			}
			DeleteUnusedModels(
				translatorModels,
				remember { LLM_MODELS.map(LlmModel::file) },
				remember(impl) { LLM_MODELS.filter { it.id == impl }.map(LlmModel::file) }
			)
		}
	}
}

/** The subtitles generator settings of [m], null = global. */
@Composable
fun GeneratorScreen(m: Media?, onNavigateBack: () -> Unit) {
	val engine = subtitleEngine(MediaPrefs[null, SubtitleEngine])
	PreferenceScreen(stringResource(Res.string.settings_subtitles_generator), onNavigateBack) {
		if (m == null) {
			if (ASR_ENGINES.size > 1) {
				SettingDropdown(
					SubtitleEngine,
					null,
					Icons.Filled.ModelTraining,
					stringResource(Res.string.settings_subtitles_engine),
					ASR_ENGINES,
					::asrEngineName
				)
			}
		} else {
			ScopeNote(m)
			SettingSwitch(
				AutoSubtitles,
				m,
				Icons.Filled.ClosedCaption,
				stringResource(Res.string.settings_subtitles_auto_generate)
			)
			PreferenceNote(stringResource(Res.string.settings_subtitles_auto_generate_note))
		}
		SettingMultiChoice(
			SubtitlesLangs,
			m,
			Icons.Filled.Language,
			stringResource(Res.string.settings_subtitles_languages),
			activeSubtitleLanguages(engine).drop(1),
			::languageDisplayName,
			stringResource(Res.string.settings_subtitles_language_auto)
		)
		if (m == null) PreferenceNote(stringResource(Res.string.settings_subtitles_generator_langs_note))
		SettingSlider(
			SubtitlesLookahead,
			m,
			Icons.Filled.Timer,
			stringResource(Res.string.settings_subtitles_lookahead),
			MIN_LOOKAHEAD..MAX_LOOKAHEAD
		) { stringResource(Res.string.settings_subtitles_lookahead_value, it) }
		if (m == null) {
			if (engine == ENGINE_WHISPER) WhisperModelSettings(WhisperModelName)
			AsrDeleteUnusedModels()
		}
	}
}

/** Empty while loading or on failure. */
@Composable
private fun rememberTranslationLanguages(translator: String): List<String> =
	produceState(emptyList<String>(), translator) {
		value =
			try {
				translationLanguages(translator)
			} catch (e: CancellationException) {
				throw e
			} catch (e: Exception) {
				Log.e(e) { "Failed to load translation languages" }
				emptyList()
			}
	}.value

/** The global whisper [model] choice and the GPU switch. */
@Composable
internal fun WhisperModelSettings(model: Setting<String>) {
	SettingDropdown(
		model,
		null,
		Icons.Filled.ModelTraining,
		stringResource(Res.string.settings_subtitles_model),
		WHISPER_MODELS.map { it.name }
	) { n ->
		(WHISPER_MODELS.firstOrNull { it.name == n } ?: whisperModel(model)).let { "${it.name} (${it.size})" }
	}
	if (BuildConfig.VULKAN) {
		SettingSwitch(WhisperGpu, null, Icons.Filled.Memory, stringResource(Res.string.settings_subtitles_gpu))
	}
}

@Composable
internal fun AsrDeleteUnusedModels() {
	// Subtitles and speech recognition share the models; the MediaPrefs keys recompute on change.
	val sttId = selectedSttId()
	val engine = subtitleEngine(MediaPrefs[null, SubtitleEngine])
	val (whisper, parakeet) =
		remember(engine, sttId, MediaPrefs[null, WhisperModelName], MediaPrefs[null, SttWhisperModel]) {
			usedAsrModelFiles(engine, sttId, whisperModel(WhisperModelName), whisperModel(SttWhisperModel))
		}
	DeleteUnusedModels(
		whisperModels,
		remember { WHISPER_MODELS.map(WhisperModel::file) },
		whisper,
		stringResource(Res.string.models_delete_whisper)
	)
	DeleteUnusedModels(parakeetModels, PARAKEET_FILES, parakeet, stringResource(Res.string.models_delete_parakeet))
}
