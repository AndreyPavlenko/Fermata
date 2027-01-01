package me.aap.fermata.media

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.serialization.json.Json
import me.aap.fermata.core.prefs.Level
import me.aap.fermata.core.prefs.PrefStore
import me.aap.fermata.core.prefs.Setting
import me.aap.fermata.core.prefs.appPrefs
import me.aap.fermata.core.prefs.setting
import me.aap.fermata.player.selectorPatterns

/**
 * Resolves [Setting]s: media, its parents (for [Level.Inherit] and [Level.Media]), global, the default. `null` media means global.
 * Global values are stored in [global] under the setting key, media values in [items] as `s:<id>` = JSON object.
 */
open class MediaSettings(global: () -> PrefStore, items: () -> PrefStore) {
	private val global by lazy(global)
	private val items by lazy(items)
	private val cache = HashMap<String, Pair<String, Map<String, String>>>()
	private var rev by mutableIntStateOf(0)
	private val _changes =
		MutableSharedFlow<Setting<*>>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
	val changes: SharedFlow<Setting<*>> = _changes.asSharedFlow()

	operator fun <T> get(m: Media?, s: Setting<T>): T {
		levels(m, s).forEach { l -> own(l, s)?.let { return it } }
		return own(null, s) ?: s.default
	}

	/** The value stored at the level of [m] only. */
	fun <T> own(m: Media?, s: Setting<T>): T? {
		rev
		val raw =
			when {
				m == null -> if (s.level.hasGlobal) global.get(s.key) { it } else null
				s.level == Level.Global -> null
				else -> values(m.id)[s.key]
			}
		return raw?.let { runCatching { s.codec.decode(it) }.getOrNull() }
	}

	/** The media supplying the value of [m], null for global or the default. */
	fun source(m: Media?, s: Setting<*>): Media? = levels(m, s).firstOrNull { own(it, s) != null }

	/** Drops the own value equal to the default if the level above resolves to it too, or if not inheritable. */
	fun <T> set(m: Media?, s: Setting<T>, v: T) {
		val inherit = s.level == Level.Inherit || s.level == Level.Media
		val remove = v == s.default && (!inherit || m == null || get(m.parent, s) == v)
		put(m, s, if (remove) null else s.codec.encode(v))
	}

	fun reset(m: Media?, s: Setting<*>) = put(m, s, null)

	private fun levels(m: Media?, s: Setting<*>): Sequence<Media> = when (s.level) {
		Level.Global -> emptySequence()
		Level.Item -> listOfNotNull(m).asSequence()
		Level.Inherit, Level.Media -> generateSequence(m) { it.parent }
	}

	private fun values(id: String): Map<String, String> {
		val raw = items.get(KEY + id) { it } ?: return emptyMap()
		cache[id]?.takeIf { it.first == raw }?.let { return it.second }
		val v = runCatching { Json.decodeFromString<Map<String, String>>(raw) }.getOrDefault(emptyMap())
		cache[id] = raw to v
		return v
	}

	private fun put(m: Media?, s: Setting<*>, v: String?) {
		when {
			m == null -> {
				if (!s.level.hasGlobal) return
				global.set(s.key, v) { it }
			}

			s.level == Level.Global || !m.provider.persistent -> {
				return
			}

			else -> {
				val map = values(m.id).toMutableMap()
				if ((if (v == null) map.remove(s.key) else map.put(s.key, v)) == v) return
				items.set(KEY + m.id, map.takeIf { it.isNotEmpty() }?.let { Json.encodeToString(it) }) { it }
			}
		}
		rev++
		_changes.tryEmit(s)
	}

	private companion object {
		const val KEY = "s:"
	}
}

object MediaPrefs : MediaSettings({ appPrefs }, { MediaLib.prefs })

/** Plays the media of a folder in random order. */
val Shuffle = setting("shuffle", false, Level.Media)

internal fun <T> MediaSettings.autoTrack(
	tracks: List<T>,
	media: Media?,
	selector: Setting<String>,
	lang: Setting<String>?,
	text: (T) -> String,
	trackLang: (T) -> String
): T? {
	if (tracks.isEmpty()) return null
	var useSelector = true
	var useLang = lang != null
	for (level in generateSequence(media) { it.parent } + null) {
		if (useSelector) {
			own(level, selector)?.let { value ->
				useSelector = value.isNotBlank()
				selectorPatterns(value).filterNotNull().forEach { regex ->
					tracks.firstOrNull { regex.containsMatchIn(text(it)) }?.let { return it }
				}
			}
		}
		if (useLang && lang != null) {
			own(level, lang)?.let { value ->
				useLang = value.isNotEmpty()
				if (useLang) tracks.firstOrNull { trackLang(it) == value }?.let { return it }
			}
		}
		if (!useSelector && !useLang) break
	}
	return null
}
