package me.aap.fermata.ui.settings

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Language
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.parakeet_download
import fermata.shared.generated.resources.parakeet_download_failed
import fermata.shared.generated.resources.parakeet_note
import fermata.shared.generated.resources.settings_stt_impl
import fermata.shared.generated.resources.settings_stt_language
import fermata.shared.generated.resources.settings_stt_language_system
import fermata.shared.generated.resources.settings_subtitles_language_auto
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.aap.fermata.core.prefs.Setting
import me.aap.fermata.core.service.Services
import me.aap.fermata.core.service.SpeechToText
import me.aap.fermata.core.util.Log
import me.aap.fermata.media.MediaPrefs
import me.aap.fermata.player.subtitles.ENGINE_PARAKEET
import me.aap.fermata.player.subtitles.ENGINE_WHISPER
import me.aap.fermata.player.subtitles.PARAKEET_FILES
import me.aap.fermata.player.subtitles.PARAKEET_LANGUAGES
import me.aap.fermata.player.subtitles.SttWhisperModel
import me.aap.fermata.player.subtitles.WHISPER_LANGUAGES
import me.aap.fermata.player.subtitles.ensureParakeetModel
import me.aap.fermata.player.subtitles.languageDisplayName
import me.aap.fermata.player.subtitles.parakeetModels
import me.aap.fermata.ui.component.PreferenceNote
import me.aap.fermata.ui.component.PreferenceRow
import me.aap.fermata.ui.component.PreferenceScreen
import me.aap.fermata.ui.component.SettingDropdown
import org.jetbrains.compose.resources.stringResource

@Composable
fun SpeechToTextScreen(onNavigateBack: () -> Unit) {
	val providers by SpeechToText.providers.collectAsState()
	val stt = selectedSttId()
	PreferenceScreen(stringResource(SpeechToText.title), onNavigateBack) {
		if (providers.size > 1) ServiceDropdown(SpeechToText, stringResource(Res.string.settings_stt_impl))
		LanguageDropdown(
			SpeechToText.language,
			stringResource(Res.string.settings_stt_language),
			if (stt == ENGINE_PARAKEET) PARAKEET_LANGUAGES else WHISPER_LANGUAGES.drop(1)
		)
		if (stt == ENGINE_PARAKEET) {
			PreferenceNote(stringResource(Res.string.parakeet_note))
			val revision by parakeetModels.revision.collectAsState()
			val installed by produceState<Boolean?>(null, revision) {
				value = withContext(Dispatchers.IO) { PARAKEET_FILES.all(parakeetModels::exists) }
			}
			if (installed == false) {
				val progress by ParakeetDownload.progress.collectAsState()
				PreferenceRow(
					icon = Icons.Filled.Download,
					title = stringResource(Res.string.parakeet_download),
					summary = when (progress) {
						null -> null
						-1 -> stringResource(Res.string.parakeet_download_failed)
						else -> "$progress%"
					},
					enabled = progress == null || progress == -1,
					onClick = ParakeetDownload::start
				)
			}
		} else if (stt == ENGINE_WHISPER) {
			WhisperModelSettings(SttWhisperModel)
		}
		AsrDeleteUnusedModels()
	}
}

@Composable
internal fun selectedSttId(): String? {
	val providers by SpeechToText.providers.collectAsState()
	val preferred = MediaPrefs[null, SpeechToText.preferred]
	return remember(providers, preferred) { Services.selected(SpeechToText)?.id }
}

// App lifetime: leaving Settings must not cancel the last ModelManager waiter.
private object ParakeetDownload {
	private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
	val progress = MutableStateFlow<Int?>(null)

	fun start() {
		if (!progress.compareAndSet(null, 0) && !progress.compareAndSet(-1, 0)) return
		scope.launch {
			try {
				ensureParakeetModel { progress.value = it }
				progress.value = null
			} catch (e: CancellationException) {
				progress.value = null
				throw e
			} catch (e: Exception) {
				Log.e(e) { "Parakeet download failed" }
				progress.value = -1
			}
		}
	}
}

/** Picker of a language [setting], "" is the system one. */
@Composable
internal fun LanguageDropdown(
	setting: Setting<String>,
	title: String,
	languages: List<String> = WHISPER_LANGUAGES.drop(1)
) {
	val system = stringResource(Res.string.settings_stt_language_system)
	val auto = stringResource(Res.string.settings_subtitles_language_auto)
	SettingDropdown(setting, null, Icons.Filled.Language, title, listOf("") + languages) {
		when (it) {
			"" -> system
			"auto" -> auto
			else -> languageDisplayName(it)
		}
	}
}
