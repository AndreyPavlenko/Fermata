package me.aap.fermata.core.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import me.aap.fermata.BuildConfig

/** Supported app languages discovered from composeResources, sorted by native display name. */
val APP_LANGUAGES: List<String> by lazy {
	BuildConfig.LANGUAGES
		.split(',')
		.filter(String::isNotEmpty)
		.sortedBy { appLanguageName(it).lowercase() }
}

/** Native display name of a BCP-47 [tag], capitalized in its own locale. */
expect fun appLanguageName(tag: String): String

/** Applies [tag] (empty for system default) to process and platform locale state. */
expect fun applyAppLanguage(tag: String)

/** Whether the active process locale uses a right-to-left script. */
expect fun isCurrentLocaleRtl(): Boolean

/** Applies [language] and recreates [content] with updated resources and layout direction. */
@Composable
fun AppLocale(language: String, content: @Composable () -> Unit) {
	remember(language) { applyAppLanguage(language) }
	key(language) {
		val dir = if (isCurrentLocaleRtl()) LayoutDirection.Rtl else LayoutDirection.Ltr
		getPlatform().ProvideLocale(language) {
			CompositionLocalProvider(LocalLayoutDirection provides dir, content = content)
		}
	}
}
