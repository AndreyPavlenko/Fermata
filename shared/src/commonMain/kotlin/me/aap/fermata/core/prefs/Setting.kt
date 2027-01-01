package me.aap.fermata.core.prefs

/**
 * Where a [Setting] may be stored: globally only, per media with fallback to the parents, per media only,
 * or per media with fallback to the parents, no global value.
 */
enum class Level(val hasGlobal: Boolean) {
	Global(true),
	Inherit(true),
	Item(false),
	Media(false)
}

class Setting<T>(val key: String, val default: T, val codec: Codec<T>, val level: Level = Level.Inherit)

fun setting(key: String, default: Boolean, level: Level = Level.Inherit) = Setting(key, default, Codec.bool, level)

fun setting(key: String, default: Int, level: Level = Level.Inherit) = Setting(key, default, Codec.int, level)

fun setting(key: String, default: String, level: Level = Level.Inherit) = Setting(key, default, Codec.string, level)

/** The value stored globally (in [appPrefs]), else the default. Not observed by Compose. */
val <T> Setting<T>.global: T
	get() =
		(if (level.hasGlobal) appPrefs.get(key) { runCatching { codec.decode(it) }.getOrNull() } else null)
			?: default
