package me.aap.fermata.core.platform

import java.util.Locale

private val systemLocale: Locale = Locale.getDefault()

actual fun appLanguageName(tag: String): String {
	val locale = Locale.forLanguageTag(tag)
	return locale.getDisplayName(locale).ifEmpty { tag }.replaceFirstChar { it.titlecase(locale) }
}

actual fun applyAppLanguage(tag: String) {
	Locale.setDefault(if (tag.isEmpty()) systemLocale else Locale.forLanguageTag(tag))
	setPlatformAppLanguage(tag)
}

actual fun isCurrentLocaleRtl(): Boolean {
	val locale = Locale.getDefault()
	val first = locale.getDisplayName(locale).firstOrNull() ?: return false
	val dir = Character.getDirectionality(first)
	return dir == Character.DIRECTIONALITY_RIGHT_TO_LEFT || dir == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC
}
