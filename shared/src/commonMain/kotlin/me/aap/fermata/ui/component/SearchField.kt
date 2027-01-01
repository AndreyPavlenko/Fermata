package me.aap.fermata.ui.component

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import me.aap.fermata.ui.excludeKeyBindingsOnFocus
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

@Composable
fun SearchField(value: String, label: StringResource, onSearch: () -> Unit, onChange: (String) -> Unit) =
	OutlinedTextField(
		value,
		onChange,
		Modifier.fillMaxWidth().excludeKeyBindingsOnFocus(),
		label = {
			Text(stringResource(label))
		},
		singleLine = true,
		keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
		keyboardActions =
			KeyboardActions(onSearch = {
				onSearch()
			})
	)
