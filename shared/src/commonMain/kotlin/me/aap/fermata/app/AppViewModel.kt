package me.aap.fermata.app

import kotlinx.serialization.json.Json
import me.aap.fermata.addon.AddonManager
import me.aap.fermata.core.platform.APP_LANGUAGES
import me.aap.fermata.core.prefs.appPrefs
import me.aap.fermata.core.prefs.browserPrefs
import me.aap.fermata.core.prefs.statePrefs
import me.aap.fermata.core.util.Log
import me.aap.fermata.media.MediaLib
import me.aap.fermata.ui.theme.ThemeSpec

private val vm by lazy { AppViewModel() }
private val json = Json { ignoreUnknownKeys = true }

/** One per process: the hosts (phone, car, mirror) share the prefs and their state. */
fun appVm(): AppViewModel = vm

fun flushPrefs(addons: AddonManager) {
	appPrefs.flush()
	statePrefs.flush()
	browserPrefs.flush()
	MediaLib.flush()
	addons.flush()
}

class AppViewModel {
	var theme by appPrefs(ThemeSpec.Presets[0].id)
	var customThemes by appPrefs({
		emptyList<ThemeSpec>()
	}, {
		runCatching { json.decodeFromString<List<ThemeSpec>>(it) }
			.onFailure { e -> Log.e(e) { "Invalid custom themes" } }
			.getOrDefault(emptyList())
	}, { Json.encodeToString(it) })
	val themes get() = ThemeSpec.Presets + customThemes
	val themeSpec get() = themes.firstOrNull { it.id == theme } ?: ThemeSpec.Presets[0]

	fun saveTheme(spec: ThemeSpec) {
		customThemes = customThemes.filterNot { it.id == spec.id } + spec
		theme = spec.id
	}

	fun removeTheme(id: String) {
		customThemes = customThemes.filterNot { it.id == id }
		if (theme == id) theme = ThemeSpec.Presets[0].id
	}

	/** App UI language tag (BCP-47), or empty for system default. */
	var language by appPrefs("")
	val effectiveLanguage get() = language.takeIf { it in APP_LANGUAGES }.orEmpty()

	/** The portrait audio dock is expanded. */
	var expanded by statePrefs(true)
}
