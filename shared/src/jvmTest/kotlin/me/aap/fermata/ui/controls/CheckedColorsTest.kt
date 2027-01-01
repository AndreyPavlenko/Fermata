package me.aap.fermata.ui.controls

import androidx.compose.foundation.layout.Row
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlin.math.hypot
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue
import me.aap.fermata.test.installTestPlatform
import me.aap.fermata.ui.theme.Theme
import me.aap.fermata.ui.theme.ThemeSpec

@OptIn(ExperimentalTestApi::class)
class CheckedColorsTest {
	@BeforeTest
	fun setUp() = installTestPlatform()

	@Test
	fun checkedDiffersInEveryPreset() = runComposeUiTest {
		var theme by mutableStateOf(ThemeSpec.Presets[0] to true)
		val tints = mutableMapOf<Boolean, Color>()
		setContent {
			Theme(theme.first, theme.second) {
				Row {
					listOf(true, false).forEach { on ->
						ActionIconButton(on, {}, Modifier.testTag("icon$on")) { tints[on] = LocalContentColor.current }
						ActionPill("1x", on, {}, Modifier.testTag("pill$on"))
					}
				}
			}
		}

		// Above the content, inside the container.
		fun container(tag: String) = onNodeWithTag(tag).captureToImage().toPixelMap().run { this[width / 2, height / 8] }

		ThemeSpec.Presets.forEach { spec ->
			listOf(true, false).forEach { dark ->
				theme = spec to dark
				waitForIdle()
				listOf("icon", "pill").forEach {
					val (on, off) = container("${it}true") to container("${it}false")
					// Dark containers share a tone and differ in chroma.
					val clear = if (dark) chromaDiff(on, off) >= 0.04f else contrast(on, off) >= 3f
					assertTrue(clear, "${spec.name} dark=$dark $it: $on vs $off")
				}
				tints.forEach { (on, tint) ->
					val ratio = contrast(tint, container("icon$on"))
					assertTrue(ratio >= 3f, "${spec.name} dark=$dark checked=$on icon contrast=$ratio")
				}
			}
		}
	}

	private fun contrast(a: Color, b: Color): Float {
		val (la, lb) = a.luminance() + 0.05f to b.luminance() + 0.05f
		return maxOf(la, lb) / minOf(la, lb)
	}

	private fun chromaDiff(a: Color, b: Color): Float {
		val (x, y) = a.convert(ColorSpaces.Oklab) to b.convert(ColorSpaces.Oklab)
		return hypot(x.green - y.green, x.blue - y.blue)
	}
}
