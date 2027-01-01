package me.aap.fermata.test

import androidx.compose.material3.Text
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.app_name
import kotlin.test.Test
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalTestApi::class)
class SmokeUiTest {
	@Test
	fun rendersTextAndResource() = runComposeUiTest {
		setContent {
			Text("smoke")
			Text(stringResource(Res.string.app_name))
		}
		onNodeWithText("smoke").assertExists()
		onNodeWithText("Fermata").assertExists()
	}
}
