package me.aap.fermata.addons.ai.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.ai_chats
import fermata.shared.generated.resources.ai_delete
import fermata.shared.generated.resources.ai_delete_confirm
import fermata.shared.generated.resources.ai_new_chat
import fermata.shared.generated.resources.ai_no_chats
import fermata.shared.generated.resources.nav_back
import fermata.shared.generated.resources.nav_cancel
import kotlinx.serialization.Serializable
import me.aap.fermata.addons.ai.Agent
import me.aap.fermata.addons.ai.ChatInfo
import me.aap.fermata.core.util.formatDateTime
import me.aap.fermata.nav.Route
import me.aap.fermata.ui.component.ActionBar
import me.aap.fermata.ui.component.AlertDialog
import me.aap.fermata.ui.component.PrimaryAction
import org.jetbrains.compose.resources.stringResource

@Serializable
data object AiChatsRoute : Route

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChatsScreen(agent: Agent, onBack: () -> Unit) {
	val chats by agent.chats.collectAsState()
	val current by agent.current.collectAsState()
	var deleting by remember { mutableStateOf<ChatInfo?>(null) }
	Scaffold(topBar = {
		TopAppBar(
			title = { Text(stringResource(Res.string.ai_chats)) },
			navigationIcon = {
				IconButton(onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(Res.string.nav_back)) }
			}
		)
	}) { padding ->
		Column(Modifier.fillMaxSize().padding(padding)) {
			if (chats.isEmpty()) {
				Text(
					stringResource(Res.string.ai_no_chats),
					Modifier.padding(16.dp),
					MaterialTheme.colorScheme.onSurfaceVariant
				)
			}
			LazyColumn(Modifier.weight(1f)) {
				items(chats, key = { it.id }) { c ->
					ListItem(
						supportingContent = { Text(formatDateTime(c.updated)) },
						trailingContent = {
							IconButton({ deleting = c }) { Icon(Icons.Filled.Delete, stringResource(Res.string.ai_delete)) }
						},
						colors =
							if (c.id == current?.info?.id) {
								ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
							} else {
								ListItemDefaults.colors()
							},
						modifier =
							Modifier.clickable(onClick = {
								agent.open(c.id)
								onBack()
							})
					) { Text(c.title, maxLines = 1, overflow = TextOverflow.Ellipsis) }
				}
			}
			ActionBar {
				PrimaryAction(stringResource(Res.string.ai_new_chat), Icons.Filled.Add, {
					agent.newChat()
					onBack()
				})
			}
		}
	}
	deleting?.let { c ->
		AlertDialog(
			onDismissRequest = { deleting = null },
			title = { Text(stringResource(Res.string.ai_delete)) },
			text = { Text(stringResource(Res.string.ai_delete_confirm, c.title)) },
			confirmButton = {
				TextButton({
					agent.delete(c.id)
					deleting = null
				}) { Text(stringResource(Res.string.ai_delete)) }
			},
			dismissButton = { TextButton({ deleting = null }) { Text(stringResource(Res.string.nav_cancel)) } }
		)
	}
}
