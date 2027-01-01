package me.aap.fermata.addons.ai.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.ai_allow
import fermata.shared.generated.resources.ai_confirm_title
import fermata.shared.generated.resources.ai_deny
import fermata.shared.generated.resources.ai_dismiss
import fermata.shared.generated.resources.ai_generating
import fermata.shared.generated.resources.ai_listening
import fermata.shared.generated.resources.ai_remember_choice
import fermata.shared.generated.resources.ai_starting_voice
import fermata.shared.generated.resources.ai_stop
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.aap.fermata.addon.VoiceAssistant
import me.aap.fermata.addons.ai.Agent
import me.aap.fermata.addons.ai.AgentState
import me.aap.fermata.addons.ai.Confirmation
import me.aap.fermata.addons.ai.VoiceState
import me.aap.fermata.nav.HandleBack
import me.aap.fermata.ui.LocalKeyboardMode
import org.jetbrains.compose.resources.stringResource

internal class AgentVoice(private val agent: Agent) : VoiceAssistant {
	/** Widgets shown by screens; the overlay one is hidden meanwhile. */
	private val docked = mutableIntStateOf(0)

	override fun activate() = agent.voice()

	/** Inline voice bar for [ChatScreen]: hides the global overlay so it never covers the input row. */
	@Composable
	fun Inline(modifier: Modifier = Modifier) {
		DisposableEffect(Unit) {
			docked.intValue++
			onDispose { docked.intValue-- }
		}
		val voice by agent.voice.collectAsState()
		if (voice !is VoiceState.Idle && voice !is VoiceState.Processing) {
			HandleBack {
				agent.dismissVoice()
				true
			}
		}
		VoiceWidget(modifier, showProcessing = false)
	}

	@Composable
	fun Overlay() {
		val confirmation by agent.confirmation.collectAsState()
		Column(horizontalAlignment = Alignment.CenterHorizontally) {
			confirmation?.let { c ->
				HandleBack {
					agent.confirm(false)
					true
				}
				ToolConfirmationCard(c, agent::confirm)
			}
			if (docked.intValue == 0) {
				val voice by agent.voice.collectAsState()
				if (voice !is VoiceState.Idle) {
					if (confirmation == null) {
						HandleBack {
							agent.dismissVoice()
							true
						}
					}
					VoiceWidget(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), showProcessing = true)
				}
			}
		}
	}

	@Composable
	private fun ToolConfirmationCard(c: Confirmation, onDecision: (allow: Boolean, remember: Boolean) -> Unit) {
		var rememberChoice by remember(c) { mutableStateOf(false) }
		val denyFocus = remember { FocusRequester() }
		val keyboard = LocalKeyboardMode.current.active
		LaunchedEffect(c, keyboard) {
			if (keyboard) {
				val _ = runCatching { denyFocus.requestFocus() }
			}
		}
		Surface(
			Modifier.padding(horizontal = 16.dp, vertical = 4.dp).widthIn(min = 280.dp, max = 560.dp),
			shape = AlertDialogDefaults.shape,
			color = AlertDialogDefaults.containerColor,
			tonalElevation = 6.dp,
			shadowElevation = 6.dp
		) {
			Column(Modifier.padding(16.dp), Arrangement.spacedBy(12.dp)) {
				Text(stringResource(Res.string.ai_confirm_title, c.tool), style = MaterialTheme.typography.titleMedium)
				remember(c.arguments) { formatArguments(c.arguments) }?.let {
					Box(Modifier.heightIn(max = 160.dp).verticalScroll(rememberScrollState())) {
						Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
					}
				}
				Row(
					Modifier
						.fillMaxWidth()
						.heightIn(min = 48.dp)
						.clip(MaterialTheme.shapes.small)
						.toggleable(rememberChoice, role = Role.Checkbox) { rememberChoice = it }
						.padding(vertical = 4.dp),
					verticalAlignment = Alignment.CenterVertically
				) {
					Checkbox(rememberChoice, null)
					Spacer(Modifier.width(8.dp))
					Text(stringResource(Res.string.ai_remember_choice), style = MaterialTheme.typography.bodyMedium)
				}
				Row(Modifier.align(Alignment.End), Arrangement.spacedBy(8.dp)) {
					TextButton({
						onDecision(false, rememberChoice)
					}, Modifier.focusRequester(denyFocus)) { Text(stringResource(Res.string.ai_deny)) }
					TextButton({ onDecision(true, rememberChoice) }) { Text(stringResource(Res.string.ai_allow)) }
				}
			}
		}
	}

	@Composable
	private fun VoiceWidget(modifier: Modifier, showProcessing: Boolean) {
		val voice by agent.voice.collectAsState()
		if (!showProcessing && voice is VoiceState.Processing) return
		val state by agent.state.collectAsState()
		val text =
			when (val v = voice) {
				VoiceState.Idle -> return
				VoiceState.Preparing -> stringResource(Res.string.ai_starting_voice)
				is VoiceState.Listening -> v.text.ifEmpty { stringResource(Res.string.ai_listening) }
				VoiceState.Processing -> statusText(state) ?: stringResource(Res.string.ai_generating)
				is VoiceState.Speaking -> v.text
				is VoiceState.Message -> v.text
			}
		val isError = voice is VoiceState.Message && (voice as VoiceState.Message).error
		val colors = MaterialTheme.colorScheme
		val container = if (isError) colors.errorContainer else colors.surfaceVariant
		val content = if (isError) colors.onErrorContainer else colors.onSurfaceVariant
		val actionLabel = stringResource(if (voice is VoiceState.Message) Res.string.ai_dismiss else Res.string.ai_stop)
		val shape = RoundedCornerShape(24.dp)
		Surface(
			modifier
				.widthIn(max = 560.dp)
				.clip(shape)
				.clickable(onClickLabel = actionLabel, role = Role.Button, onClick = agent::dismissVoice),
			shape = shape,
			color = container,
			contentColor = content,
			tonalElevation = 6.dp
		) {
			Row(
				Modifier.padding(start = 16.dp, end = 14.dp, top = 10.dp, bottom = 10.dp),
				verticalAlignment = Alignment.CenterVertically
			) {
				val iconSize = 20.dp
				when (val v = voice) {
					VoiceState.Preparing -> {
						CircularProgressIndicator(Modifier.size(iconSize), strokeWidth = 2.dp)
					}

					VoiceState.Processing -> {
						val loading = state as? AgentState.Loading
						if (loading != null && loading.progress in 0..100) {
							CircularProgressIndicator({ loading.progress / 100f }, Modifier.size(iconSize), strokeWidth = 2.dp)
						} else {
							CircularProgressIndicator(Modifier.size(iconSize), strokeWidth = 2.dp)
						}
					}

					is VoiceState.Listening -> {
						Icon(Icons.Filled.Mic, null, Modifier.size(iconSize), colors.primary)
					}

					is VoiceState.Speaking -> {
						Icon(Icons.AutoMirrored.Filled.VolumeUp, null, Modifier.size(iconSize), colors.primary)
					}

					is VoiceState.Message -> {
						Icon(
							if (v.error) Icons.Filled.ErrorOutline else Icons.Filled.SmartToy,
							null,
							Modifier.size(iconSize),
							if (v.error) content else colors.primary
						)
					}

					VoiceState.Idle -> {}
				}
				Spacer(Modifier.width(12.dp))
				Text(text, Modifier.weight(1f, false), maxLines = 5, overflow = TextOverflow.Ellipsis)
				Spacer(Modifier.width(10.dp))
				Icon(Icons.Filled.Close, actionLabel, Modifier.size(iconSize))
			}
		}
	}
}

private fun formatArguments(raw: String): String? {
	val trimmed = raw.trim()
	if (trimmed.isEmpty() || trimmed == "{}") return null
	val obj = runCatching { Json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull() ?: return trimmed
	if (obj.isEmpty()) return null
	return obj.entries.joinToString("\n") { (k, v) -> "$k: ${if (v is JsonPrimitive) v.content else v}" }
}
