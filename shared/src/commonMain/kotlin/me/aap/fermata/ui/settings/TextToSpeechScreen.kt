package me.aap.fermata.ui.settings

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Speed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.settings_default
import fermata.shared.generated.resources.settings_tts_impl
import fermata.shared.generated.resources.settings_tts_language
import fermata.shared.generated.resources.settings_tts_speaker
import fermata.shared.generated.resources.settings_tts_speed
import fermata.shared.generated.resources.settings_tts_voice
import kotlinx.coroutines.CancellationException
import me.aap.fermata.core.service.PIPER_TTS
import me.aap.fermata.core.service.PiperCatalog
import me.aap.fermata.core.service.PiperPrefs
import me.aap.fermata.core.service.PiperVoice
import me.aap.fermata.core.service.Services
import me.aap.fermata.core.service.TextToSpeech
import me.aap.fermata.core.service.TtsException
import me.aap.fermata.core.service.piperCatalog
import me.aap.fermata.core.service.piperModels
import me.aap.fermata.core.util.Log
import me.aap.fermata.media.MediaPrefs
import me.aap.fermata.player.subtitles.languageDisplayName
import me.aap.fermata.ui.component.DeleteUnusedModels
import me.aap.fermata.ui.component.DropdownPreferenceRow
import me.aap.fermata.ui.component.PreferenceScreen
import me.aap.fermata.ui.component.SettingDropdown
import me.aap.fermata.ui.component.SettingSlider
import org.jetbrains.compose.resources.stringResource

@Composable
fun TextToSpeechScreen(onNavigateBack: () -> Unit) {
	val providers by TextToSpeech.providers.collectAsState()
	val preferred = MediaPrefs[null, TextToSpeech.preferred]
	val piper = remember(providers, preferred) { Services.selected(TextToSpeech)?.id == PIPER_TTS }
	PreferenceScreen(stringResource(TextToSpeech.title), onNavigateBack) {
		if (providers.size > 1) ServiceDropdown(TextToSpeech, stringResource(Res.string.settings_tts_impl))
		if (piper) PiperSettings()
	}
}

/** The voice and speaker of a language chosen here, and the global speed. */
@Composable
private fun PiperSettings() {
	val catalog =
		produceState<PiperCatalog?>(null) {
			value =
				try {
					piperCatalog()
				} catch (e: CancellationException) {
					throw e
				} catch (e: Exception) {
					Log.e(e) { "Failed to load Piper catalog" }
					null
				}
		}.value?.takeIf { it.langs.isNotEmpty() } ?: return
	var lang by remember(catalog) {
		mutableStateOf(
			try {
				catalog.resolve(null)
			} catch (_: TtsException) {
				catalog.langs.first()
			}
		)
	}
	val langName = { l: String -> "${languageDisplayName(l.substringBefore('_'))} (${l.substringAfter('_')})" }
	DropdownPreferenceRow(
		Icons.Filled.Language,
		stringResource(Res.string.settings_tts_language),
		langName(lang),
		catalog.langs,
		langName
	) { lang = it }

	val voices = remember(catalog, lang) { catalog.voices(lang) }
	val key = MediaPrefs[null, PiperPrefs.voice(lang)]
	val voice = remember(voices, key) { voices.find { it.key == key } ?: voices.find { it.key == catalog.defaults[lang] } }
	val defaultLabel = stringResource(Res.string.settings_default)
	val label = { v: PiperVoice -> "${v.name} · ${v.quality} · ${v.size / 1_000_000} MB" }
	val default = voices.find { it.key == catalog.defaults[lang] }?.let { "$defaultLabel (${label(it)})" } ?: defaultLabel
	SettingDropdown(
		PiperPrefs.voice(lang),
		null,
		Icons.Filled.GraphicEq,
		stringResource(Res.string.settings_tts_voice),
		listOf("") + voices.map { it.key }
	) { k -> voices.find { it.key == k }?.let(label) ?: default }

	if (voice != null && voice.speakers.isNotEmpty()) {
		SettingDropdown(
			PiperPrefs.speaker(lang),
			null,
			Icons.Filled.Person,
			stringResource(Res.string.settings_tts_speaker),
			listOf("") + voice.speakers.drop(1)
		) { it.takeIf(voice.speakers::contains) ?: voice.speakers.first() }
	}

	SettingSlider(PiperPrefs.speed, null, Icons.Filled.Speed, stringResource(Res.string.settings_tts_speed), 50..200) {
		"$it%"
	}

	// The effective voice of every language, and the default one of the system language; voices change only here.
	val used =
		remember(catalog, key) {
			val sys = runCatching { catalog.resolve(null) }.getOrNull()
			(catalog.langs.map(catalog::voice) + catalog.voices.filter { it.key == catalog.defaults[sys] }).flatMap { it.files }
		}
	DeleteUnusedModels(piperModels, remember(catalog) { catalog.voices.flatMap { it.files } }, used)
}
