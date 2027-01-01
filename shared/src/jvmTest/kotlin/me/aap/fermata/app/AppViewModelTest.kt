package me.aap.fermata.app

import java.io.File
import java.util.Locale
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import me.aap.fermata.core.platform.APP_LANGUAGES
import me.aap.fermata.core.platform.appLanguageName
import me.aap.fermata.core.platform.applyAppLanguage
import me.aap.fermata.core.platform.isCurrentLocaleRtl
import me.aap.fermata.core.prefs.appPrefs
import me.aap.fermata.test.installTestPlatform
import me.aap.fermata.ui.theme.ThemeSpec

class AppViewModelTest {
	private val default = ThemeSpec.Presets[0]
	private val a = ThemeSpec("a", "A", 0x111111)
	private val b = ThemeSpec("b", "B", 0x222222)

	@BeforeTest
	fun setUp() = installTestPlatform()

	@AfterTest
	fun tearDown() {
		val vm = AppViewModel()
		vm.customThemes = emptyList()
		vm.theme = default.id
		vm.language = ""
		applyAppLanguage("")
		appPrefs.set<String>("screenOrder", null) { it }
	}

	@Test
	fun saveThemeAddsAndSelects() {
		val vm = AppViewModel()
		vm.saveTheme(a)
		assertTrue(a in vm.themes)
		assertEquals(a, vm.themeSpec)
	}

	@Test
	fun saveThemeWithSameIdReplaces() {
		val vm = AppViewModel()
		vm.saveTheme(a)
		vm.saveTheme(a.copy(name = "A2"))
		assertEquals(listOf(a.copy(name = "A2")), vm.customThemes)
	}

	@Test
	fun removeSelectedFallsBackToDefault() {
		val vm = AppViewModel()
		vm.saveTheme(a)
		vm.removeTheme(a.id)
		assertTrue(vm.customThemes.isEmpty())
		assertEquals(default, vm.themeSpec)
	}

	@Test
	fun removeOtherKeepsSelection() {
		val vm = AppViewModel()
		vm.saveTheme(a)
		vm.saveTheme(b)
		vm.removeTheme(a.id)
		assertEquals(b, vm.themeSpec)
	}

	@Test
	fun missingSelectedThemeFallsBackToDefault() {
		val vm = AppViewModel()
		vm.theme = "gone"
		assertEquals(default, vm.themeSpec)
	}

	@Test
	fun migrateSectionOrderKeepsKnownSectionsOnce() {
		appPrefs.set<String>("screenOrder", "Folders|tv|x|tv") { it }
		assertEquals(listOf("folders", "tv"), migrateSectionOrder())
		assertTrue(migrateSectionOrder().isEmpty())
	}

	@Test
	fun supportedLanguagesMatchComposeResources() {
		val dirs =
			File("src/commonMain/composeResources")
				.listFiles()
				.orEmpty()
				.filter {
					it.isDirectory && (it.name == "values" || it.name.startsWith("values-")) &&
						it.resolve("strings.xml").isFile
				}
				.map { dir ->
					val q = dir.name.removePrefix("values").removePrefix("-")
					if (q.isEmpty()) "en" else q.replace("-r", "-")
				}.toSet()
		assertEquals(dirs, APP_LANGUAGES.toSet())
		assertTrue("en" in APP_LANGUAGES)
		assertTrue("zh-TW" in APP_LANGUAGES)
	}

	@Test
	fun unknownSavedLanguageFallsBackToSystem() {
		val vm = AppViewModel()
		vm.language = "zz"
		assertEquals("", vm.effectiveLanguage)
		vm.language = "de"
		assertEquals("de", vm.effectiveLanguage)
	}

	@Test
	fun applyLanguageUpdatesLocaleAndRtl() {
		val initial = Locale.getDefault()
		applyAppLanguage("de")
		assertEquals("de", Locale.getDefault().language)
		assertFalse(isCurrentLocaleRtl())
		assertEquals("Deutsch", appLanguageName("de"))

		applyAppLanguage("ar")
		assertEquals("ar", Locale.getDefault().language)
		assertTrue(isCurrentLocaleRtl())

		applyAppLanguage("zh-TW")
		assertEquals("zh-TW", Locale.getDefault().toLanguageTag())
		assertFalse(isCurrentLocaleRtl())
		assertTrue(appLanguageName("zh-TW").startsWith("中文"))

		applyAppLanguage("")
		assertEquals(initial, Locale.getDefault())
	}
}
