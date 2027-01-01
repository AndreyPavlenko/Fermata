package me.aap.fermata.addons.web.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Numbers
import androidx.compose.material.icons.filled.Source
import androidx.compose.material.icons.filled.Tag
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material.icons.filled.ToggleOn
import androidx.compose.material.icons.filled.Update
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.input.KeyboardType
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.addons_homepage
import fermata.shared.generated.resources.addons_install_failed
import fermata.shared.generated.resources.addons_review
import fermata.shared.generated.resources.addons_settings
import fermata.shared.generated.resources.addons_source
import fermata.shared.generated.resources.addons_update
import fermata.shared.generated.resources.addons_version
import fermata.shared.generated.resources.settings_none
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import me.aap.fermata.addons.web.RepoEntry
import me.aap.fermata.addons.web.WebAddonHost
import me.aap.fermata.addons.web.data.WebAddonOption
import me.aap.fermata.addons.web.data.WebAddonSetting
import me.aap.fermata.core.util.Log
import me.aap.fermata.ui.component.DropdownPreferenceRow
import me.aap.fermata.ui.component.LinkPreferenceRow
import me.aap.fermata.ui.component.MultiChoicePreferenceRow
import me.aap.fermata.ui.component.PreferenceHeader
import me.aap.fermata.ui.component.PreferenceNote
import me.aap.fermata.ui.component.PreferenceRow
import me.aap.fermata.ui.component.PreferenceScreen
import me.aap.fermata.ui.component.SliderPreferenceRow
import me.aap.fermata.ui.component.SwitchPreferenceRow
import me.aap.fermata.ui.component.TextPreferenceRow
import org.jetbrains.compose.resources.stringResource

/** Rendered from the manifest settings; changes are sent to the pages as the `settings` event, the secrets but to the site. */
@Composable
internal fun WebAddonSettingsScreen(host: WebAddonHost, onNavigateBack: () -> Unit) {
	val a = host.addon
	val m = a.manifest
	val uri = LocalUriHandler.current
	val scope = rememberCoroutineScope()
	var update by remember { mutableStateOf<RepoEntry?>(null) }
	var updating by remember { mutableStateOf(false) }
	var consent by remember { mutableStateOf(false) }
	var error by remember { mutableStateOf<String?>(null) }
	LaunchedEffect(a) {
		try {
			update = a.installer.updateOf(a)
		} catch (e: CancellationException) {
			throw e
		} catch (e: Exception) {
			Log.w(e) { "Failed to check for an update of ${a.id}" }
		}
	}

	PreferenceScreen(a.name, onNavigateBack) {
		if (updating) LinearProgressIndicator(Modifier.fillMaxWidth())
		if (m.description.isNotEmpty()) PreferenceNote(m.description)
		if (m.version.isNotEmpty()) {
			PreferenceRow(
				Icons.Filled.Tag,
				stringResource(Res.string.addons_version),
				summary = m.version
			)
		}
		m.homepage?.takeIf(String::isNotEmpty)?.let { url ->
			LinkPreferenceRow(Icons.Filled.Home, stringResource(Res.string.addons_homepage), url) {
				runCatching { uri.openUri(url) }.onFailure { Log.w(it) { "Failed to open $url" } }
			}
		}
		a.origin?.repo?.takeIf(String::isNotEmpty)?.let {
			PreferenceRow(Icons.Filled.Source, stringResource(Res.string.addons_source), summary = it)
		}
		update?.let { u ->
			val install: () -> Unit = {
				updating = true
				error = null
				scope.launch {
					try {
						a.installer.install(u)
						update = null
					} catch (e: CancellationException) {
						throw e
					} catch (e: Exception) {
						Log.e(e) { "Addon update failed" }
						error = e.message ?: e.toString()
					} finally {
						updating = false
					}
				}
			}
			PreferenceRow(
				Icons.Filled.Update,
				stringResource(if (u.widens) Res.string.addons_review else Res.string.addons_update),
				summary = u.manifest.version.takeIf(String::isNotEmpty),
				enabled = !updating,
				onClick = { if (u.needsConsent) consent = true else install() }
			)
			if (consent) {
				ConsentDialog(u, { consent = false }) {
					consent = false
					install()
				}
			}
		}
		error?.let { PreferenceNote(stringResource(Res.string.addons_install_failed, it), isError = true) }
		val hasInfo =
			m.description.isNotEmpty() || m.version.isNotEmpty() || !m.homepage.isNullOrEmpty() ||
				!a.origin?.repo.isNullOrEmpty() || update != null
		if (hasInfo && m.settings.isNotEmpty()) PreferenceHeader(stringResource(Res.string.addons_settings))
		m.settings.forEach { s ->
			val v = host.settings[s.key]
			val set = { value: JsonElement -> host.setSetting(s.key, value) }
			when (s.type) {
				"bool" -> {
					SwitchPreferenceRow(
						Icons.Filled.ToggleOn,
						s.title,
						(v as? JsonPrimitive)?.booleanOrNull == true,
						s.description
					) { set(JsonPrimitive(it)) }
				}

				"choice" -> {
					val value = (v as? JsonPrimitive)?.contentOrNull.orEmpty()
					DropdownPreferenceRow(
						Icons.AutoMirrored.Filled.List,
						s.title,
						s.options.firstOrNull { it.value == value }?.title ?: value,
						s.options,
						WebAddonOption::title,
						s.description
					) { set(JsonPrimitive(it.value)) }
				}

				"multi" -> {
					val selected = multiChoiceValues(v)
					MultiChoicePreferenceRow(
						Icons.Filled.Checklist,
						s.title,
						s.options.filter { it.value in selected },
						s.options,
						WebAddonOption::title,
						stringResource(Res.string.settings_none),
						s.description
					) { l -> set(JsonArray(l.map { JsonPrimitive(it.value) })) }
				}

				"number" -> {
					val lo = s.min
					val n = s.sliderSteps()
					if (lo != null && n != null) {
						val step = s.step ?: 1.0
						val at = { i: Int -> numberOf(lo + i * step) }
						SliderPreferenceRow(
							Icons.Filled.Numbers,
							s.title,
							((((v as? JsonPrimitive)?.doubleOrNull ?: lo) - lo) / step).roundToInt().coerceIn(0, n),
							0..n,
							{ at(it).content },
							s.description
						) { set(at(it)) }
					} else {
						NumberTextSettingRow(s, (v as? JsonPrimitive)?.contentOrNull.orEmpty(), set)
					}
				}

				"secret" -> {
					SecretSettingRow(host, s)
				}

				else -> {
					TextPreferenceRow(
						Icons.Filled.TextFields,
						s.title,
						(v as? JsonPrimitive)?.contentOrNull.orEmpty(),
						{ set(JsonPrimitive(it)) }
					)
					s.description?.takeIf(String::isNotBlank)?.let { PreferenceNote(it) }
				}
			}
		}
	}
}

@Composable
private fun NumberTextSettingRow(s: WebAddonSetting, initial: String, onSave: (JsonElement) -> Unit) {
	var text by remember(s.key) { mutableStateOf(initial) }
	TextPreferenceRow(
		Icons.Filled.Numbers,
		s.title,
		text,
		{
			text = it
			s.parseNumber(it)?.let(onSave)
		},
		isError = text.isNotEmpty() && s.parseNumber(text) == null,
		keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal)
	)
	s.description?.takeIf(String::isNotBlank)?.let { PreferenceNote(it) }
}

@Composable
private fun SecretSettingRow(host: WebAddonHost, s: WebAddonSetting) {
	// Null until read: the store may block, so it is read once, off the main thread.
	var secret by remember(host, s.key) { mutableStateOf<String?>(null) }
	var saved by remember(host, s.key) { mutableStateOf<String?>(null) }
	val save: () -> Unit = {
		secret?.takeIf { it != saved }?.let {
			saved = it
			host.setSecret(s.key, it)
		}
	}
	LaunchedEffect(host, s.key) { secret = host.secret(s.key).orEmpty().also { saved = it } }
	// Saved when typing pauses and on leaving, not per keystroke: each save encrypts and writes.
	LaunchedEffect(secret) {
		delay(500)
		save()
	}
	DisposableEffect(host, s.key) { onDispose { save() } }
	TextPreferenceRow(
		Icons.Filled.Key,
		s.title,
		secret.orEmpty(),
		{ if (secret != null) secret = it },
		enabled = secret != null,
		keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
		obfuscation = TextObfuscationMode.System
	)
	s.description?.takeIf(String::isNotBlank)?.let { PreferenceNote(it) }
}

/** The string values of a "multi" setting; non-primitive items are ignored. */
internal fun multiChoiceValues(v: JsonElement?): List<String> =
	(v as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()

/** [d] without the float noise of summed steps, e.g. 0.1 * 3; a whole number as an integer. */
internal fun numberOf(d: Double): JsonPrimitive {
	val r = if (abs(d) < 1e9) (d * 1e9).roundToLong() / 1e9 else d
	return if (r == floor(r) && abs(r) < 1e15) JsonPrimitive(r.toLong()) else JsonPrimitive(r)
}

/** The value of the "number" setting typed as [text]; null if not a number or out of the bounds. */
internal fun WebAddonSetting.parseNumber(text: String) = text
	.trim()
	.toDoubleOrNull()
	?.takeIf {
		it.isFinite() && (min == null || it >= min) && (max == null || it <= max)
	}?.let(::numberOf)

/** Step count for a slider-backed "number" setting; null if bounds/step are missing, invalid, or too wide for a slider. */
internal fun WebAddonSetting.sliderSteps(): Int? {
	val lo = min ?: return null
	val hi = max ?: return null
	val s = step ?: 1.0
	if (!lo.isFinite() || !hi.isFinite() || !s.isFinite() || s <= 0.0 || hi <= lo) return null
	// The epsilon keeps a range of whole steps from losing its last one to the float error.
	val n = (hi - lo) / s + 1e-9
	return if (n >= 1.0 && n <= 10_000.0) n.toInt() else null
}
