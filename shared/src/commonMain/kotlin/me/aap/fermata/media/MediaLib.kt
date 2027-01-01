package me.aap.fermata.media

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import kotlin.math.abs
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.prefs.FilePrefStore
import me.aap.fermata.core.service.MediaMeta
import me.aap.fermata.media.file.Folder

/** [time] is the epoch ms of the last playback; [positionMs] and [durationMs] are 0 for live media. */
class Recent(val id: String, val positionMs: Long, val durationMs: Long, val time: Long)

/**
 * MediaLib.cfg keys: `p:<id>` = position ms, `l:<id>` = name of the last played child,
 * `s:<id>` = [MediaPrefs] values, `c:<prefix>` = last cleanup epoch ms, `last` = id of the last played media,
 * `recent` = [recent] records `<time> <position> <duration> <id>`, separated by U+001E.
 */
object MediaLib {
	val prefs: FilePrefStore by lazy {
		val platform = getPlatform()
		val path = platform.configDirPath / "MediaLib.cfg"
		FilePrefStore(path, platform.fileSystem)
	}

	// Replaced, not mutated: read by the car browser threads.
	private var providers = mapOf<String, MediaProvider>()
	private var roots = listOf<MediaProvider>()
	private var rev by mutableIntStateOf(0)

	// Ids of the last shuffled folder in the play order. shortcut: in memory, persist to survive a restart.
	private var shuffled = emptyList<String>()
	private var shuffledAt = 0
	private val _recent by lazy {
		MutableStateFlow(
			prefs
				.get(RECENT) { s ->
					s.split(RS).mapNotNull { r ->
						runCatching {
							r.split(' ', limit = 4).let { (t, p, d, id) ->
								Recent(id, p.toLong(), d.toLong(), t.toLong())
							}
						}.getOrNull()
					}
				}.orEmpty()
		)
	}

	/** Incremented on structural changes (roots added, catalog loaded). */
	var version by mutableIntStateOf(0)
		private set

	/** Registers [p], or lists the one already registered for its scheme; closing restores the previous state. */
	fun register(p: MediaProvider, listed: Boolean = true): AutoCloseable {
		val prev = providers[p.scheme]
		val registered = prev ?: p
		val list = listed && registered !in roots
		if (prev == null) providers = providers + (p.scheme to p)
		if (list) roots = roots + registered
		changed()
		return AutoCloseable {
			if (prev == null) providers = providers - p.scheme
			if (list || prev == null) roots = roots - registered
			changed()
		}
	}

	/** Folders, TV, ... in registration order. */
	fun list(): List<MediaProvider> = roots

	fun changed() {
		version++
	}

	suspend fun get(id: String): Media? = runCatching { find(id) }.getOrNull()

	/** Null if [id] does not exist, throws if it cannot be resolved now. */
	internal suspend fun find(id: String): Media? {
		val p = providers[id.substringBefore("://")] ?: return null
		return if (id == p.id) p else p.get(id)
	}

	suspend fun meta(m: Media): MediaMeta? = runCatching { m.provider.meta(m) }.getOrNull()

	/** An audio file keeps only the position of the last played track of its folder. */
	fun position(m: Playable): Long {
		val f = audioFolder(m) ?: return position(m.id)
		return if (lastPlayed(f) == m.name) pref("a:" + f.id)?.toLongOrNull() ?: 0L else 0L
	}

	fun position(id: String): Long = pref("p:$id")?.toLongOrNull() ?: 0L

	fun lastPlayed(b: Browsable): String? = pref("l:" + b.id)

	val last: String? get() = pref(LAST)

	/** Newest first, at most [MAX_RECENT]; of the persistent providers only. */
	val recent: StateFlow<List<Recent>> get() = _recent

	/** Saves the position, adds [m] to [recent] and [setLast] if the provider is persistent. */
	fun setPosition(m: Playable, pos: Long, duration: Long) {
		if (!m.provider.persistent) return
		setLast(m)
		val now = Clock.System.now().toEpochMilliseconds()
		val r =
			if (m.live) {
				Recent(m.id, 0L, 0L, now)
			} else {
				put(audioFolder(m)?.let { "a:" + it.id } ?: ("p:" + m.id), pos.takeIf { it > 0L }?.toString())
				Recent(m.id, pos, duration, now)
			}
		setRecent(listOf(r) + _recent.value.filterNot { it.id == m.id }.take(MAX_RECENT - 1))
	}

	/** Marks [m] as the last played in all its ancestors, regardless of [MediaProvider.persistent]. */
	fun setLast(m: Playable) {
		// The folder position belongs to the previous track.
		audioFolder(m)?.takeIf { lastPlayed(it) != m.name }?.let { put("a:" + it.id, null) }
		var c: Media = m
		while (true) {
			val p = c.parent ?: break
			put("l:" + p.id, c.name)
			c = p
		}
		put(LAST, m.id)
	}

	/** The next or previous media of the parent of [m], in random order if [Shuffle] is on. Main thread only. */
	suspend fun adjacent(m: Playable, forward: Boolean): Playable? {
		val parent = m.parent ?: return null
		val list = parent.children().filterIsInstance<Playable>()
		if (MediaPrefs[parent, Shuffle]) return shuffledAdjacent(list, m.id, forward)
		val name = m.name
		val id = m.id
		// Names first: cheap, and the ids of the siblings are built on access.
		val i = list.indexOfFirst { it.name == name && it.id == id }
		return if (i < 0) null else list.getOrNull(if (forward) i + 1 else i - 1)
	}

	/** Starts a new order from [id] unless it is a step from the last media: thus a picked media is followed by all the others. */
	private fun shuffledAdjacent(list: List<Playable>, id: String, forward: Boolean): Playable? {
		val items = list.associateBy { it.id }
		if (id !in items) return null
		var i = shuffled.indexOf(id)
		if (i < 0 || abs(i - shuffledAt) > 1 || shuffled.size != items.size || !items.keys.containsAll(shuffled)) {
			shuffled = listOf(id) + (items.keys - id).shuffled()
			i = 0
		}
		shuffledAt = i
		return shuffled.getOrNull(if (forward) i + 1 else i - 1)?.let(items::get)
	}

	/** Drops the finished [Shuffle] order: the next played media starts a new one. */
	fun reshuffle() {
		shuffled = emptyList()
	}

	/** At most weekly, removes the entries of [prefix] that are not resolvable anymore. */
	fun cleanup(scope: CoroutineScope, prefix: String) {
		val key = "c:$prefix"
		val now = Clock.System.now().toEpochMilliseconds()
		if (now - (pref(key)?.toLongOrNull() ?: 0L) < WEEK) return
		put(key, now.toString())
		val keys = prefs.entries().keys.filter { k -> CLEANED.any { k.startsWith(it + prefix) } }
		val ids = keys.mapTo(HashSet()) { it.substring(2) } + _recent.value.map(Recent::id).filter { it.startsWith(prefix) }
		scope.launch {
			// Kept on a failure: an offline server or unmounted storage.
			val gone =
				ids.filterTo(HashSet()) {
					try {
						withContext(Dispatchers.IO) { find(it) } == null
					} catch (e: CancellationException) {
						throw e
					} catch (_: Exception) {
						false
					}
				}
			keys.filter { it.substring(2) in gone }.forEach { put(it, null) }
			setRecent(_recent.value.filterNot { it.id in gone })
		}
	}

	/** Removes all entries of [id] and its descendants. */
	fun remove(id: String) {
		val within = { s: String, from: Int ->
			s.startsWith(id, from) &&
				(s.length == id.length + from || s[id.length + from] == '/')
		}
		prefs
			.entries()
			.keys
			.filter { k -> k.length > 2 && k[1] == ':' && within(k, 2) }
			.forEach { put(it, null) }
		setRecent(_recent.value.filterNot { within(it.id, 0) })
	}

	fun flush() = prefs.flush()

	// Not put(): observed via the flow, so no recomposition of the pref readers.
	private fun setRecent(list: List<Recent>) {
		if (list == _recent.value) return
		_recent.value = list
		prefs.set(RECENT, list.takeIf(List<Recent>::isNotEmpty)) { l ->
			l.joinToString(RS) { "${it.time} ${it.positionMs} ${it.durationMs} ${it.id}" }
		}
	}

	private fun audioFolder(m: Playable): Folder? = (m.parent as? Folder)?.takeIf { mediaKind(m.name) == MediaKind.Audio }

	private fun pref(key: String): String? {
		rev
		return prefs.get(key) { it }
	}

	private fun put(key: String, value: String?) {
		if (prefs.get(key) { it } == value) return
		prefs.set(key, value) { it }
		rev++
	}

	private val CLEANED = listOf("p:", "l:", "s:", "a:")
	private const val LAST = "last"
	private const val RECENT = "recent"
	private const val RS = "\u001e"
	private const val MAX_RECENT = 30
	private const val WEEK = 7 * 24 * 3_600_000L
}
