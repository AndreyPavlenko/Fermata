package me.aap.fermata.ui.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Bottom action bar shared by all screens: buttons centered.
 * Place it outside scrollable content so the actions are always reachable.
 */
@Composable
fun ActionBar(modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) = Row(
	modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
	Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
	Alignment.CenterVertically,
	content
)

@Composable
fun PrimaryAction(text: String, icon: ImageVector?, onClick: () -> Unit, enabled: Boolean = true) =
	Button(onClick, enabled = enabled, contentPadding = ButtonDefaults.ButtonWithIconContentPadding) {
		ActionContent(text, icon)
	}

@Composable
fun SecondaryAction(text: String, icon: ImageVector?, onClick: () -> Unit, enabled: Boolean = true) =
	OutlinedButton(onClick, enabled = enabled, contentPadding = ButtonDefaults.ButtonWithIconContentPadding) {
		ActionContent(text, icon)
	}

@Composable
private fun ActionContent(text: String, icon: ImageVector?) {
	icon?.let {
		Icon(it, null, Modifier.size(ButtonDefaults.IconSize))
		Spacer(Modifier.size(ButtonDefaults.IconSpacing))
	}
	Text(text, maxLines = 1, overflow = TextOverflow.Ellipsis)
}
