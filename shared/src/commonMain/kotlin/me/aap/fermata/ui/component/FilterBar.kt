package me.aap.fermata.ui.component

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.close
import fermata.shared.generated.resources.nav_filter
import me.aap.fermata.nav.HandleBack
import me.aap.fermata.ui.excludeKeyBindingsOnFocus
import org.jetbrains.compose.resources.stringResource

@Stable
class FilterState(active: Boolean = false, text: String = "") {
	var active by mutableStateOf(active)
	var text by mutableStateOf(text)

	fun close() {
		active = false
		text = ""
	}

	companion object {
		val Saver =
			listSaver<FilterState, Any>(
				save = { listOf(it.active, it.text) },
				restore = { FilterState(it[0] as Boolean, it[1] as String) }
			)
	}
}

@Composable
fun rememberFilterState() = rememberSaveable(saver = FilterState.Saver) { FilterState() }

/** Toolbar action that opens the filter field. */
@Composable
fun FilterAction(state: FilterState) = IconButton({ state.active = true }) {
	Icon(Icons.Filled.FilterList, stringResource(Res.string.nav_filter))
}

/** Replaces [title] with the filter field while [state] is active. */
@Composable
fun FilterTitle(state: FilterState, title: @Composable () -> Unit) {
	if (!state.active) {
		title()
		return
	}
	HandleBack {
		state.close()
		true
	}
	val focus = remember { FocusRequester() }
	LaunchedEffect(Unit) { focus.requestFocus() }
	TextField(
		state.text,
		{ state.text = it },
		Modifier
			.fillMaxWidth()
			.focusRequester(focus)
			.excludeKeyBindingsOnFocus()
			.onPreviewKeyEvent {
				if (it.type == KeyEventType.KeyDown && (it.key == Key.Escape || it.key == Key.Back)) {
					state.close()
					true
				} else {
					false
				}
			},
		singleLine = true,
		placeholder = { Text(stringResource(Res.string.nav_filter)) },
		trailingIcon = { IconButton(state::close) { Icon(Icons.Filled.Close, stringResource(Res.string.close)) } },
		shape = CircleShape,
		colors =
			TextFieldDefaults.colors(
				focusedIndicatorColor = Color.Transparent,
				unfocusedIndicatorColor = Color.Transparent,
				disabledIndicatorColor = Color.Transparent
			)
	)
}
