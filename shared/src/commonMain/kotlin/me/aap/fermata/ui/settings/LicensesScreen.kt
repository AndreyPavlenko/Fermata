package me.aap.fermata.ui.settings

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.settings_licenses
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.aap.fermata.ui.component.LinkPreferenceRow
import me.aap.fermata.ui.component.PreferenceScreen
import org.jetbrains.compose.resources.stringResource

private const val SOURCE_URL = "https://github.com/AndreyPavlenko/Fermata"

@Composable
fun LicensesScreen(onNavigateBack: () -> Unit) {
	val paragraphs by produceState(emptyList<String>()) {
		value = withContext(Dispatchers.Default) { Res.readBytes("files/licenses.txt").decodeToString().split("\n\n") }
	}
	val uri = LocalUriHandler.current
	PreferenceScreen(stringResource(Res.string.settings_licenses), onNavigateBack, scrollable = false) {
		LinkPreferenceRow(Icons.AutoMirrored.Filled.OpenInNew, SOURCE_URL) { uri.openUri(SOURCE_URL) }
		LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
			items(paragraphs) {
				// Focusable: a D-pad scrolls by moving the focus.
				Text(
					it + "\n",
					Modifier.focusable(),
					fontFamily = FontFamily.Monospace,
					fontSize = 11.sp,
					lineHeight = 13.sp
				)
			}
		}
	}
}
