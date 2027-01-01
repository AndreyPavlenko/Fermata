package me.aap.fermata.ui.component

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.Composable
import me.aap.fermata.ui.PopupKeys

/** The Material menu, which gets the keys while it is open. */
@Composable
fun DropdownMenu(expanded: Boolean, onDismissRequest: () -> Unit, content: @Composable ColumnScope.() -> Unit) =
	androidx.compose.material3.DropdownMenu(expanded, onDismissRequest) {
		// The content stays composed while the menu fades out.
		if (expanded) PopupKeys(onDismissRequest)
		content()
	}
