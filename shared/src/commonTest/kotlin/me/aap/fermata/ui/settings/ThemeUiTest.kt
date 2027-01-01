package me.aap.fermata.ui.settings

import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import me.aap.fermata.test.installTestPlatform
import me.aap.fermata.ui.theme.ThemeSpec
import me.aap.fermata.ui.theme.colorScheme

@OptIn(ExperimentalTestApi::class)
class ThemeUiTest {
	private val custom = ThemeSpec("custom", "Mine", 0x123456)

	@BeforeTest
	fun setUp() = installTestPlatform()

	@Test
	fun surfaceTiersAndHairlineDistinct() = (
		ThemeSpec.Presets + custom +
			ThemeSpec("gray", "Gray", 0x808080) +
			ThemeSpec("yellow", "Yellow", 0xFFEB3B)
		).forEach { spec ->
		listOf(true, false).forEach { dark ->
			spec.colorScheme(dark).run {
				listOf(surface, surfaceContainerLow, surfaceContainerHigh, outlineVariant).zipWithNext().forEach { (a, b) ->
					val (la, lb) = a.luminance() + 0.05f to b.luminance() + 0.05f
					assertTrue(if (dark) lb / la >= 1.05f else la / lb >= 1.05f, "${spec.name} dark=$dark: $a vs $b")
				}
			}
		}
	}

	@Test
	fun wcagAaContrastAcrossPresetsAndCustomSeeds() {
		val customSeeds =
			listOf(0x123456, 0xFFFF00, 0xFFEB3B, 0x00FFFF, 0x00FF00, 0x0000FF, 0xFF0000, 0xFFFFFF, 0x000000, 0x808080)
				.map { ThemeSpec("s$it", "#${it.toString(16)}", it) }
		(ThemeSpec.Presets + customSeeds).forEach { spec ->
			listOf(true, false).forEach { dark ->
				spec.colorScheme(dark).run {
					listOf(
						"primary/onPrimary" to (primary to onPrimary),
						"primaryContainer/onPrimaryContainer" to (primaryContainer to onPrimaryContainer),
						"secondary/onSecondary" to (secondary to onSecondary),
						"tertiary/onTertiary" to (tertiary to onTertiary),
						"error/onError" to (error to onError),
						"surface/onSurface" to (surface to onSurface),
						"surfaceContainerHighest/onSurface" to (surfaceContainerHighest to onSurface),
						"surface/onSurfaceVariant" to (surface to onSurfaceVariant),
						"inverseSurface/inverseOnSurface" to (inverseSurface to inverseOnSurface)
					).forEach { (pair, colors) ->
						val (la, lb) = colors.first.luminance() + 0.05f to colors.second.luminance() + 0.05f
						val ratio = if (la > lb) la / lb else lb / la
						assertTrue(ratio >= 4.5f, "${spec.name} dark=$dark $pair contrast=$ratio")
					}
				}
			}
		}
	}

	@Test
	fun cardClickSelectsTheme() = runComposeUiTest {
		var selected: String? = null
		setContent {
			ThemeScreen(ThemeSpec.Presets + custom, "", { selected = it }, { _, _ -> }, {}, {})
		}
		onNodeWithText("Mine").performClick()
		assertEquals("custom", selected)
	}

	@Test
	fun editAndRemoveShownOnlyForCustomTheme() = runComposeUiTest {
		setContent {
			ThemeScreen(ThemeSpec.Presets, "", {}, { _, _ -> }, {}, {})
		}
		onNodeWithContentDescription("Edit").assertDoesNotExist()
		onNodeWithContentDescription("Remove").assertDoesNotExist()
	}

	@Test
	fun customThemeEditAndRemoveCallbacks() = runComposeUiTest {
		var edited: Pair<String, Boolean>? = null
		var removed: String? = null
		setContent {
			ThemeScreen(ThemeSpec.Presets + custom, "custom", {}, { id, copy -> edited = id to copy }, { removed = it }, {})
		}
		onNodeWithContentDescription("Edit").performClick()
		assertEquals("custom" to false, edited)
		onNodeWithContentDescription("Remove").performClick()
		assertEquals(null, removed)
		onNodeWithText("Cancel").performClick()
		assertEquals(null, removed)
		onNodeWithContentDescription("Remove").performClick()
		onNode(hasText("Remove") and hasClickAction()).performClick()
		assertEquals("custom", removed)
	}

	@Test
	fun newThemeCopiesSelected() = runComposeUiTest {
		var edited: Pair<String, Boolean>? = null
		setContent {
			ThemeScreen(ThemeSpec.Presets + custom, "custom", {}, { id, copy -> edited = id to copy }, {}, {})
		}
		onNodeWithText("New theme").performClick()
		assertEquals("custom" to true, edited)
	}

	@Test
	fun blankNameDisablesSave() = runComposeUiTest {
		setContent { ThemeEditScreen(custom, {}, {}) }
		onAllNodes(hasSetTextAction())[0].performTextReplacement("  ")
		onAllNodesWithText("Save").onLast().assertIsNotEnabled()
	}

	@Test
	fun validHexSavesSeed() = runComposeUiTest {
		var saved: ThemeSpec? = null
		setContent { ThemeEditScreen(custom, { saved = it }, {}) }
		onAllNodes(hasSetTextAction())[1].performTextReplacement("#00ff00")
		onAllNodesWithText("Save").onLast().assertIsEnabled().performClick()
		assertEquals(0x00FF00, saved?.seed)
	}

	@Test
	fun swatchPicksSeedAndHex() = runComposeUiTest {
		var saved: ThemeSpec? = null
		setContent { ThemeEditScreen(custom, { saved = it }, {}) }
		onNodeWithContentDescription("#3E9B6B").performClick().assertIsSelected()
		onNodeWithText("3E9B6B").assertExists()
		onAllNodesWithText("Save").onLast().performClick()
		assertEquals(0x3E9B6B, saved?.seed)
	}

	@Test
	fun invalidHexDisablesSaveAndKeepsSeed() = runComposeUiTest {
		var saved: ThemeSpec? = null
		setContent { ThemeEditScreen(custom, { saved = it }, {}) }
		val hex = onAllNodes(hasSetTextAction())[1]
		listOf("-12345", "+12345", "12345", "12345G").forEach {
			hex.performTextReplacement(it)
			onAllNodesWithText("Save").onLast().assertIsNotEnabled()
		}
		hex.performTextReplacement("ABCDEF")
		onAllNodesWithText("Save").onLast().assertIsEnabled().performClick()
		assertEquals(0xABCDEF, saved?.seed)
	}
}
