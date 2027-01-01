package me.aap.fermata.addons.ai.ui

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.addons_edit
import fermata.shared.generated.resources.addons_retry
import fermata.shared.generated.resources.ai_chats
import fermata.shared.generated.resources.ai_confirm_title
import fermata.shared.generated.resources.ai_copy
import fermata.shared.generated.resources.ai_delete
import fermata.shared.generated.resources.ai_downloading_model
import fermata.shared.generated.resources.ai_generating
import fermata.shared.generated.resources.ai_hint
import fermata.shared.generated.resources.ai_loading_model
import fermata.shared.generated.resources.ai_message
import fermata.shared.generated.resources.ai_new_chat
import fermata.shared.generated.resources.ai_running_tool
import fermata.shared.generated.resources.ai_send
import fermata.shared.generated.resources.ai_stop
import fermata.shared.generated.resources.ai_voice
import fermata.shared.generated.resources.nav_back
import fermata.shared.generated.resources.nav_cancel
import kotlinx.serialization.Serializable
import me.aap.fermata.addons.ai.Agent
import me.aap.fermata.addons.ai.AgentState
import me.aap.fermata.addons.ai.Message
import me.aap.fermata.addons.ai.Role
import me.aap.fermata.addons.ai.VoiceState
import me.aap.fermata.nav.Route
import me.aap.fermata.ui.component.DropdownMenu
import me.aap.fermata.ui.excludeKeyBindingsOnFocus
import org.jetbrains.compose.resources.stringResource

@Serializable
data object AiChatRoute : Route

internal val AgentState.busy: Boolean get() = this !is AgentState.Idle && this !is AgentState.Error

/** [IndexedValue.index] of the streaming reply, which is not in the chat. */
private const val STREAMING = -1

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChatScreen(agent: Agent, voice: AgentVoice, onChats: () -> Unit, onBack: () -> Unit) {
	val chat by agent.current.collectAsState()
	val reply by agent.reply.collectAsState()
	val state by agent.state.collectAsState()
	val voiceState by agent.voice.collectAsState()
	val busy = state.busy
	var text by rememberSaveable { mutableStateOf("") }
	// Index in the chat of the message being edited, sent by [send] as an edit.
	var editing by rememberSaveable { mutableStateOf<Int?>(null) }
	LaunchedEffect(chat?.info?.id) { editing = null }
	// Reversed: the list is bottom-anchored, so it follows the streamed reply.
	val shown =
		remember(chat, reply) {
			val msgs =
				chat?.messages.orEmpty().withIndex().filter { (_, m) ->
					m.role == Role.User || (m.role == Role.Assistant && (m.content.isNotEmpty() || m.toolCalls.isNotEmpty()))
				}
			(if (reply.isEmpty()) msgs else msgs + IndexedValue(STREAMING, Message(Role.Assistant, reply))).asReversed()
		}
	val list = rememberLazyListState()
	LaunchedEffect(shown.size) { if (shown.isNotEmpty()) list.animateScrollToItem(0) }
	val send: () -> Unit = {
		if (!busy && text.isNotBlank()) {
			val i = editing
			if (i == null) agent.send(text) else agent.edit(i, text)
			text = ""
			editing = null
		}
	}
	val edit = { i: Int, t: String ->
		if (!busy) {
			text = t
			editing = i
		}
	}
	val delete = { i: Int ->
		if (!busy) {
			agent.truncate(i)
			editing = null
		}
	}
	Scaffold(topBar = {
		TopAppBar(
			title = {
				Text(chat?.info?.title ?: stringResource(Res.string.ai_new_chat), maxLines = 1, overflow = TextOverflow.Ellipsis)
			},
			navigationIcon = {
				IconButton(onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(Res.string.nav_back)) }
			},
			actions = {
				IconButton({
					editing = null
					agent.newChat()
				}) { Icon(Icons.Filled.Add, stringResource(Res.string.ai_new_chat)) }
				IconButton(onChats) { Icon(Icons.Filled.History, stringResource(Res.string.ai_chats)) }
				IconButton(agent::voice) {
					Icon(
						Icons.Filled.Mic,
						stringResource(Res.string.ai_voice),
						tint = if (voiceState !is VoiceState.Idle) MaterialTheme.colorScheme.primary else LocalContentColor.current
					)
				}
			}
		)
	}) { padding ->
		Column(
			Modifier
				.fillMaxSize()
				.padding(padding)
				.consumeWindowInsets(padding)
				.imePadding()
		) {
			Box(Modifier.weight(1f).fillMaxWidth()) {
				if (shown.isEmpty()) {
					Text(
						stringResource(Res.string.ai_hint),
						Modifier.align(Alignment.Center),
						MaterialTheme.colorScheme.onSurfaceVariant
					)
				}
				LazyColumn(Modifier.fillMaxSize(), list, reverseLayout = true, contentPadding = PaddingValues(vertical = 8.dp)) {
					items(shown, key = { it.index }) { (i, m) -> MessageView(m, i, busy, edit, delete) }
				}
			}
			AgentStatus(
				state,
				canRetry = !busy && chat?.messages?.lastOrNull()?.role == Role.User,
				onRetry = agent::retry
			)
			voice.Inline(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp))
			Row(
				Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
				verticalAlignment = Alignment.CenterVertically
			) {
				if (editing != null) {
					IconButton({
						editing = null
						text = ""
					}) { Icon(Icons.Filled.Close, stringResource(Res.string.nav_cancel)) }
				}
				OutlinedTextField(
					text,
					{ text = it },
					Modifier.weight(1f).excludeKeyBindingsOnFocus(),
					label = { Text(stringResource(if (editing != null) Res.string.addons_edit else Res.string.ai_message)) },
					maxLines = 4,
					keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
					keyboardActions = KeyboardActions(onSend = { send() })
				)
				IconButton(
					onClick = { if (busy) agent.stop() else send() },
					enabled = busy || text.isNotBlank()
				) {
					if (busy) {
						Icon(Icons.Filled.Stop, stringResource(Res.string.ai_stop))
					} else {
						Icon(Icons.AutoMirrored.Filled.Send, stringResource(Res.string.ai_send))
					}
				}
			}
		}
	}
}

/** [index] < 0: the streaming reply, which has no menu. */
@Composable
private fun MessageView(m: Message, index: Int, busy: Boolean, onEdit: (Int, String) -> Unit, onDelete: (Int) -> Unit) {
	val muted = MaterialTheme.colorScheme.onSurfaceVariant

	// Deprecated, but the suspend Clipboard has no common ClipEntry factory.
	@Suppress("DEPRECATION")
	val clipboard = LocalClipboardManager.current
	var menu by remember { mutableStateOf(false) }
	Column(
		Modifier
			.fillMaxWidth()
			.padding(horizontal = 12.dp, vertical = 4.dp)
			.then(if (index < 0) Modifier else Modifier.combinedClickable(onClick = {}, onLongClick = { menu = true })),
		horizontalAlignment = if (m.role == Role.User) Alignment.End else Alignment.Start
	) {
		if (m.content.isNotEmpty()) {
			Surface(
				Modifier.widthIn(max = 600.dp),
				RoundedCornerShape(16.dp),
				if (m.role == Role.User) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant
			) {
				Text(m.content, Modifier.padding(12.dp))
			}
		}
		m.toolCalls.forEach {
			Row(Modifier.padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
				Icon(Icons.Filled.Settings, null, Modifier.size(16.dp), muted)
				Text(it.name, Modifier.padding(start = 4.dp), muted, style = MaterialTheme.typography.labelMedium)
			}
		}
		if (index >= 0) {
			DropdownMenu(menu, { menu = false }) {
				if (m.content.isNotEmpty()) {
					DropdownMenuItem(
						text = { Text(stringResource(Res.string.ai_copy)) },
						onClick = {
							menu = false
							clipboard.setText(AnnotatedString(m.content))
						}
					)
				}
				if (m.role == Role.User) {
					DropdownMenuItem(
						text = { Text(stringResource(Res.string.addons_edit)) },
						enabled = !busy,
						onClick = {
							menu = false
							onEdit(index, m.content)
						}
					)
				}
				DropdownMenuItem(
					text = { Text(stringResource(Res.string.ai_delete)) },
					enabled = !busy,
					onClick = {
						menu = false
						onDelete(index)
					}
				)
			}
		}
	}
}

@Composable
internal fun statusText(state: AgentState): String? = when (state) {
	AgentState.Idle -> {
		null
	}

	is AgentState.Loading -> {
		if (state.progress < 0) {
			stringResource(Res.string.ai_loading_model)
		} else {
			stringResource(Res.string.ai_downloading_model, state.progress)
		}
	}

	AgentState.Generating -> {
		stringResource(Res.string.ai_generating)
	}

	is AgentState.Confirming -> {
		stringResource(Res.string.ai_confirm_title, state.tool)
	}

	is AgentState.Running -> {
		stringResource(Res.string.ai_running_tool, state.tool)
	}

	is AgentState.Error -> {
		state.message
	}
}

@Composable
private fun AgentStatus(state: AgentState, canRetry: Boolean, onRetry: () -> Unit) {
	val text = statusText(state) ?: return
	Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
		Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
			Text(
				text,
				Modifier.weight(1f),
				style = MaterialTheme.typography.bodySmall,
				color = MaterialTheme.colorScheme.run { if (state is AgentState.Error) error else onSurfaceVariant }
			)
			if (state is AgentState.Error && canRetry) {
				TextButton(onRetry) { Text(stringResource(Res.string.addons_retry)) }
			}
		}
		if (state is AgentState.Loading) {
			if (state.progress < 0) {
				LinearProgressIndicator(Modifier.fillMaxWidth())
			} else {
				LinearProgressIndicator(progress = { state.progress / 100f }, modifier = Modifier.fillMaxWidth())
			}
		}
	}
}
