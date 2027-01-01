package me.aap.fermata.ui.settings

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.SettingsVoice
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.settings_default
import fermata.shared.generated.resources.settings_services
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import me.aap.fermata.core.service.ServiceType
import me.aap.fermata.core.service.Services
import me.aap.fermata.core.service.SpeechToText
import me.aap.fermata.core.service.TextToSpeech
import me.aap.fermata.ui.component.LinkPreferenceRow
import me.aap.fermata.ui.component.PreferenceScreen
import me.aap.fermata.ui.component.SettingDropdown
import org.jetbrains.compose.resources.stringResource

/**
 * Types with more than one provider, which can be chosen here; [SpeechToText] and [TextToSpeech] have their own screens.
 * Flows, not per-type `collectAsState()`: the composable call count must not depend on the data.
 */
@OptIn(ExperimentalCoroutinesApi::class)
private val serviceChoices =
	Services.types.flatMapLatest { types ->
		val candidates = types.filter { it !== SpeechToText && it !== TextToSpeech }
		if (candidates.isEmpty()) {
			flowOf(emptyList<ServiceType<*>>())
		} else {
			combine(candidates.map { t -> t.providers.map { p -> t to p.size } }) { counts: Array<Pair<ServiceType<*>, Int>> ->
				counts.filter { it.second > 1 }.map { it.first }
			}
		}
	}

@Composable
fun rememberServiceChoices(): List<ServiceType<*>> = serviceChoices.collectAsState(emptyList()).value

@Composable
fun rememberHasProviders(type: ServiceType<*>) = type.providers
	.collectAsState()
	.value
	.isNotEmpty()

/** Whether the Services link is shown: a choice exists, or a speech or text-to-speech provider. */
@Composable
fun rememberHasServices(): Boolean {
	val choices = rememberServiceChoices()
	val stt = rememberHasProviders(SpeechToText)
	val tts = rememberHasProviders(TextToSpeech)
	return choices.isNotEmpty() || stt || tts
}

/** The preferred provider of [type]. */
@Composable
internal fun ServiceDropdown(type: ServiceType<*>, title: String) {
	val providers by type.providers.collectAsState()
	val default = stringResource(Res.string.settings_default)
	val icon =
		when (type) {
			SpeechToText -> Icons.Filled.Mic
			TextToSpeech -> Icons.Filled.RecordVoiceOver
			else -> Icons.Filled.Extension
		}
	SettingDropdown(type.preferred, null, icon, title, listOf("") + providers.map { it.id }) { id ->
		providers.firstOrNull { it.id == id }?.name ?: default
	}
}

@Composable
fun ServicesScreen(onShowStt: () -> Unit, onShowTts: () -> Unit, onNavigateBack: () -> Unit) {
	PreferenceScreen(stringResource(Res.string.settings_services), onNavigateBack) {
		rememberServiceChoices().forEach { key(it.id) { ServiceDropdown(it, stringResource(it.title)) } }
		if (rememberHasProviders(SpeechToText)) {
			LinkPreferenceRow(Icons.Filled.SettingsVoice, stringResource(SpeechToText.title), onClick = onShowStt)
		}
		if (rememberHasProviders(TextToSpeech)) {
			LinkPreferenceRow(Icons.AutoMirrored.Filled.VolumeUp, stringResource(TextToSpeech.title), onClick = onShowTts)
		}
	}
}
