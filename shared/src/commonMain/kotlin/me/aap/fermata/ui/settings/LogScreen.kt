package me.aap.fermata.ui.settings

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.ic_launcher
import fermata.shared.generated.resources.log_search
import fermata.shared.generated.resources.log_version
import fermata.shared.generated.resources.settings_log
import me.aap.fermata.BuildConfig
import me.aap.fermata.core.util.Log
import me.aap.fermata.ui.component.PreferenceScreen
import me.aap.fermata.ui.excludeKeyBindingsOnFocus
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

private const val MAX_LINES = 20_000

@Composable
fun LogScreen(onNavigateBack: () -> Unit) {
	val lines = remember { mutableStateListOf<String>() }
	var query by rememberSaveable { mutableStateOf("") }
	// Bumped per appended line: the unfiltered list is shown as is, so its identity does not change.
	var appended by remember { mutableIntStateOf(0) }
	val shown by remember {
		derivedStateOf { if (query.isEmpty()) lines else lines.filter { it.contains(query, true) } }
	}
	val list = rememberLazyListState()
	val atEnd by remember {
		derivedStateOf {
			val info = list.layoutInfo
			(info.visibleItemsInfo.lastOrNull()?.index ?: -1) >= info.totalItemsCount - 2
		}
	}

	LaunchedEffect(Unit) {
		Log.backend.tail().collect {
			lines += it
			if (lines.size > MAX_LINES) lines.removeRange(0, lines.size - MAX_LINES)
			appended++
		}
	}
	// Follow the tail only if it was visible before the update
	val follow = atEnd
	LaunchedEffect(shown, appended) { if (follow && shown.isNotEmpty()) list.scrollToItem(shown.lastIndex) }

	val version by produceState(BuildConfig.VERSION) {
		val _ = runCatching { value = Res.readBytes("files/version").decodeToString().trim() }
	}

	PreferenceScreen(stringResource(Res.string.settings_log), onNavigateBack, scrollable = false) {
		Card(
			Modifier.fillMaxWidth().padding(8.dp),
			colors = CardDefaults.cardColors(MaterialTheme.colorScheme.surfaceContainerHigh)
		) {
			Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
				Image(painterResource(Res.drawable.ic_launcher), null, Modifier.size(48.dp))
				SelectionContainer(Modifier.padding(start = 16.dp)) {
					Column {
						Text(BuildConfig.APP_NAME, style = MaterialTheme.typography.titleMedium)
						Text(
							stringResource(Res.string.log_version, version),
							color = MaterialTheme.colorScheme.onSurfaceVariant,
							style = MaterialTheme.typography.bodyMedium
						)
					}
				}
			}
		}
		OutlinedTextField(
			value = query,
			onValueChange = { query = it },
			placeholder = { Text(stringResource(Res.string.log_search)) },
			leadingIcon = { Icon(Icons.Filled.Search, null) },
			singleLine = true,
			modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp).excludeKeyBindingsOnFocus()
		)
		val colors = MaterialTheme.colorScheme
		SelectionContainer {
			LazyColumn(Modifier.fillMaxSize().padding(start = 8.dp, end = 8.dp, top = 8.dp), list) {
				items(shown) { line ->
					Text(
						line,
						fontFamily = FontFamily.Monospace,
						fontSize = 11.sp,
						lineHeight = 13.sp,
						color =
							when {
								"][E][" in line -> colors.error
								"][W][" in line -> colors.tertiary
								else -> colors.onSurface
							}
					)
				}
			}
		}
	}
}
