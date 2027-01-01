package me.aap.fermata.addons.ai.ui

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Notes
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.DataUsage
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.filled.Thermostat
import androidx.compose.material.icons.filled.ViewColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.input.KeyboardType
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.ai_allow
import fermata.shared.generated.resources.ai_api_key
import fermata.shared.generated.resources.ai_context_size
import fermata.shared.generated.resources.ai_deny
import fermata.shared.generated.resources.ai_downloaded
import fermata.shared.generated.resources.ai_gemini_key_hint
import fermata.shared.generated.resources.ai_gpu
import fermata.shared.generated.resources.ai_instructions
import fermata.shared.generated.resources.ai_max_tokens
import fermata.shared.generated.resources.ai_model
import fermata.shared.generated.resources.ai_permission_ask
import fermata.shared.generated.resources.ai_provider
import fermata.shared.generated.resources.ai_provider_gemini
import fermata.shared.generated.resources.ai_provider_local
import fermata.shared.generated.resources.ai_temperature
import fermata.shared.generated.resources.ai_thinking
import fermata.shared.generated.resources.ai_tool_permissions
import fermata.shared.generated.resources.ai_voice_hint
import fermata.shared.generated.resources.ai_voice_language
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import me.aap.fermata.BuildConfig
import me.aap.fermata.addons.ai.AI_PROVIDERS
import me.aap.fermata.addons.ai.Agent
import me.aap.fermata.addons.ai.AiAddon
import me.aap.fermata.addons.ai.AiPrefs
import me.aap.fermata.addons.ai.GEMINI_MODELS
import me.aap.fermata.addons.ai.LLM_MODELS
import me.aap.fermata.addons.ai.LlmModel
import me.aap.fermata.addons.ai.PROVIDER_GEMINI
import me.aap.fermata.addons.ai.PROVIDER_LOCAL
import me.aap.fermata.addons.ai.ToolPermission
import me.aap.fermata.addons.ai.llmModel
import me.aap.fermata.addons.ai.llmModels
import me.aap.fermata.media.MediaPrefs
import me.aap.fermata.nav.Route
import me.aap.fermata.ui.component.DeleteUnusedModels
import me.aap.fermata.ui.component.DropdownPreferenceRow
import me.aap.fermata.ui.component.LinkPreferenceRow
import me.aap.fermata.ui.component.PreferenceHeader
import me.aap.fermata.ui.component.PreferenceNote
import me.aap.fermata.ui.component.PreferenceScreen
import me.aap.fermata.ui.component.SettingDropdown
import me.aap.fermata.ui.component.SettingSlider
import me.aap.fermata.ui.component.SettingSwitch
import me.aap.fermata.ui.component.TextPreferenceRow
import me.aap.fermata.ui.settings.LanguageDropdown
import org.jetbrains.compose.resources.stringResource

private const val GEMINI_KEY_URL = "https://aistudio.google.com/apikey"

@Serializable
data object AiSettingsRoute : Route

@Composable
internal fun AiSettingsScreen(agent: Agent, onBack: () -> Unit) {
	val downloaded = stringResource(Res.string.ai_downloaded)
	val revision by llmModels.revision.collectAsState()
	val present = remember(revision) { LLM_MODELS.filter { llmModels.exists(it.file) }.map(LlmModel::id).toSet() }
	var instructions by remember { mutableStateOf(MediaPrefs[null, AiPrefs.instructions]) }
	PreferenceScreen(AiAddon.name, onBack) {
		val local = stringResource(Res.string.ai_provider_local)
		val gemini = stringResource(Res.string.ai_provider_gemini)
		SettingDropdown(AiPrefs.provider, null, Icons.Filled.Cloud, stringResource(Res.string.ai_provider), AI_PROVIDERS) {
			if (it == PROVIDER_GEMINI) gemini else local
		}
		when (MediaPrefs[null, AiPrefs.provider]) {
			PROVIDER_LOCAL -> {
				SettingDropdown(
					AiPrefs.model,
					null,
					Icons.Filled.SmartToy,
					stringResource(Res.string.ai_model),
					LLM_MODELS.map(LlmModel::id)
				) { id ->
					llmModel(id).let { "${it.name} (${it.size})" + if (id in present) ", $downloaded" else "" }
				}
				DeleteUnusedModels(
					llmModels,
					remember { LLM_MODELS.map(LlmModel::file) },
					listOf(llmModel(MediaPrefs[null, AiPrefs.model]).file)
				)
				if (BuildConfig.VULKAN) {
					SettingSwitch(AiPrefs.gpu, null, Icons.Filled.Memory, stringResource(Res.string.ai_gpu))
				}
				SettingDropdown(
					AiPrefs.contextSize,
					null,
					Icons.Filled.ViewColumn,
					stringResource(Res.string.ai_context_size),
					listOf(2048, 4096, 8192, 16384, 32768),
					Int::toString
				)
			}

			PROVIDER_GEMINI -> {
				var key by remember { mutableStateOf(AiPrefs.geminiKey) }
				// Saved when typing pauses and on leaving, not per keystroke: each save encrypts and writes.
				LaunchedEffect(key) {
					delay(500.milliseconds)
					if (AiPrefs.geminiKey != key) AiPrefs.geminiKey = key
				}
				DisposableEffect(Unit) { onDispose { if (AiPrefs.geminiKey != key) AiPrefs.geminiKey = key } }
				TextPreferenceRow(
					Icons.Filled.Key,
					stringResource(Res.string.ai_api_key),
					key,
					{ key = it },
					keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
					obfuscation = TextObfuscationMode.System
				)
				SettingDropdown(
					AiPrefs.geminiModel,
					null,
					Icons.Filled.SmartToy,
					stringResource(Res.string.ai_model),
					GEMINI_MODELS
				) { it }
				PreferenceNote(stringResource(Res.string.ai_gemini_key_hint))
				val uri = LocalUriHandler.current
				LinkPreferenceRow(Icons.AutoMirrored.Filled.OpenInNew, GEMINI_KEY_URL) { uri.openUri(GEMINI_KEY_URL) }
			}
		}
		SettingDropdown(
			AiPrefs.maxTokens,
			null,
			Icons.Filled.DataUsage,
			stringResource(Res.string.ai_max_tokens),
			listOf(256, 512, 1024, 2048, 4096),
			Int::toString
		)
		SettingSlider(AiPrefs.temperature, null, Icons.Filled.Thermostat, stringResource(Res.string.ai_temperature), 0..20) {
			"${it / 10}.${it % 10}"
		}
		SettingSwitch(AiPrefs.thinking, null, Icons.Filled.Psychology, stringResource(Res.string.ai_thinking))
		LanguageDropdown(AiPrefs.voiceLanguage, stringResource(Res.string.ai_voice_language))
		TextPreferenceRow(
			Icons.AutoMirrored.Filled.Notes,
			stringResource(Res.string.ai_instructions),
			instructions,
			{
				instructions = it
				MediaPrefs.set(null, AiPrefs.instructions, it)
			},
			minLines = 3
		)
		PreferenceNote(stringResource(Res.string.ai_voice_hint))
		val toolPermissions by agent.toolPermissions.collectAsState()
		if (toolPermissions.isNotEmpty()) {
			PreferenceHeader(stringResource(Res.string.ai_tool_permissions))
			val labels =
				ToolPermission.entries.associateWith {
					stringResource(
						when (it) {
							ToolPermission.Ask -> Res.string.ai_permission_ask
							ToolPermission.Allow -> Res.string.ai_allow
							ToolPermission.Deny -> Res.string.ai_deny
						}
					)
				}
			val permLabel = { p: ToolPermission -> labels.getValue(p) }
			toolPermissions.entries.sortedBy { it.key }.forEach { (tool, perm) ->
				key(tool) {
					DropdownPreferenceRow(Icons.Filled.Security, tool, permLabel(perm), ToolPermission.entries, permLabel) {
						agent.setToolPermission(tool, it)
					}
				}
			}
		}
	}
}
