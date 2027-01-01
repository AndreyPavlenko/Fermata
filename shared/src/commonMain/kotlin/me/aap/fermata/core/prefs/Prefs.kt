package me.aap.fermata.core.prefs

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.reflect.KProperty
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.aap.fermata.core.util.Log
import me.aap.fermata.core.util.MutableStateObject
import me.aap.fermata.core.util.locked
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath

class Codec<T>(val decode: (String) -> T, val encode: (T) -> String = { it.toString() }) {
	companion object {
		val bool = Codec(String::toBoolean)
		val int = Codec(String::toInt)
		val long = Codec(String::toLong)
		val float = Codec(String::toFloat)
		val string = Codec({ it }, { it })
		val bools = Codec({ it.split('|').map(String::toBoolean).toBooleanArray() }, { it.joinToString("|") })
		val ints = Codec({ it.split('|').map(String::toInt).toIntArray() }, { it.joinToString("|") })
		val longs = Codec({ it.split('|').map(String::toLong).toLongArray() }, { it.joinToString("|") })
		val floats = Codec({ it.split('|').map(String::toFloat).toFloatArray() }, { it.joinToString("|") })
		val strings = Codec({ it.split('|').toTypedArray() }, { it.joinToString("|") })

		/** Empty elements are dropped. */
		val stringList = Codec({ it.split('|').filter(String::isNotEmpty) }, { it.joinToString("|") })

		inline fun <reified E : Enum<E>> enum() = Codec({ enumValueOf<E>(it) }, { it.name })

		inline fun <reified E : Enum<E>> enums() =
			Codec({ it.split('|').map { s -> enumValueOf<E>(s) }.toTypedArray() }, { it.joinToString("|") { e -> e.name } })
	}
}

abstract class PrefStore {
	abstract fun <T> get(key: String, deserializer: (String) -> T): T?

	abstract fun <T> set(key: String, value: T?, serializer: (T) -> String)

	operator fun invoke(defaultValue: Boolean) = this(defaultValue, Codec.bool)

	operator fun invoke(defaultValue: BooleanArray) = this(defaultValue, Codec.bools)

	operator fun invoke(defaultValue: Int) = this(defaultValue, Codec.int)

	operator fun invoke(defaultValue: IntArray) = this(defaultValue, Codec.ints)

	operator fun invoke(defaultValue: Long) = this(defaultValue, Codec.long)

	operator fun invoke(defaultValue: LongArray) = this(defaultValue, Codec.longs)

	operator fun invoke(defaultValue: Float) = this(defaultValue, Codec.float)

	operator fun invoke(defaultValue: FloatArray) = this(defaultValue, Codec.floats)

	operator fun invoke(defaultValue: String) = this(defaultValue, Codec.string)

	operator fun invoke(defaultValue: Array<String>) = this(defaultValue, Codec.strings)

	inline operator fun <reified E : Enum<E>> invoke(defaultValue: E): MutableStateObject<E> =
		this(defaultValue, Codec.enum<E>())

	inline operator fun <reified E : Enum<E>> invoke(defaultValue: Array<E>) = this(defaultValue, Codec.enums<E>())

	operator fun <T> invoke(defaultValue: T, codec: Codec<T>): MutableStateObject<T> =
		this({ defaultValue }, codec.decode, codec.encode)

	operator fun <T> invoke(
		defaultValue: () -> T,
		deserializer: (String) -> T,
		serializer: (T) -> String = { it.toString() }
	): MutableStateObject<T> = Pref(defaultValue, deserializer, serializer)

	private inner class Pref<T>(
		private val defaultValue: () -> T,
		private val deserializer: (String) -> T,
		private val serializer: (T) -> String
	) : MutableStateObject<T>() {
		private lateinit var key: String
		private var loaded = false
		private var cache: T? = null

		override operator fun provideDelegate(thisRef: Any?, prop: KProperty<*>): Pref<T> {
			key = prop.name
			return this
		}

		@Suppress("UNCHECKED_CAST")
		override fun get(): T {
			if (!loaded) {
				cache = this@PrefStore.get(key, deserializer) ?: defaultValue()
				loaded = true
			}
			return cache as T
		}

		override fun set(value: T) {
			cache = value
			loaded = true
			this@PrefStore.set<T>(key, if (value == defaultValue()) null else value, serializer)
		}
	}
}

@OptIn(ExperimentalAtomicApi::class)
class FilePrefStore(private val path: Path, private val fs: FileSystem) : PrefStore() {
	private val loaded by lazy { load() }

	// Replaced, not mutated: read by other threads and by the saves.
	private val updated = AtomicReference<Map<String, String>?>(null)
	private val prefs get() = updated.load() ?: loaded

	/** Keeps the file for the next start: saving would overwrite it with the defaults. */
	private var loadFailed = false
	private val saveScope = CoroutineScope(Dispatchers.IO.limitedParallelism(1))
	private var saveJob: Job? = null
	private val saveLock = Any()

	override fun <T> get(key: String, deserializer: (String) -> T): T? = prefs[key]?.let { deserializer(it) }

	override fun <T> set(key: String, value: T?, serializer: (T) -> String) {
		val serialized = value?.let(serializer)
		while (true) {
			val cur = updated.load()
			val p = cur ?: loaded
			val next =
				if (serialized == null) {
					if (key !in p) return
					p - key
				} else {
					if (serialized == p[key]) return
					p + (key to serialized)
				}
			if (updated.compareAndSet(cur, next)) break
		}
		scheduleSave()
	}

	private fun scheduleSave() {
		saveJob?.cancel()
		saveJob =
			saveScope.launch {
				delay(3.seconds)
				save()
			}
	}

	fun entries(): Map<String, String> = prefs

	fun flush() {
		saveJob?.cancel()
		save()
	}

	private fun load(): Map<String, String> {
		val map = HashMap<String, String>()
		if (!fs.exists(path)) return map

		try {
			fs.read(path) { readUtf8() }.lines().forEach { line ->
				val esc = line.startsWith(ESC)
				val start = if (esc) 1 else 0
				val idx = line.indexOf('=')
				if (idx <= start) return@forEach
				val value = line.substring(idx + 1)
				map[line.substring(start, idx)] =
					if (esc) {
						UNESCAPE.replace(value) {
							when (val c = it.value[1]) {
								'n' -> "\n"
								'r' -> "\r"
								else -> c.toString()
							}
						}
					} else {
						value
					}
			}
		} catch (err: Exception) {
			loadFailed = true
			Log.e(err) { "Failed to load preferences" }
		}

		return map
	}

	/** A [flush] may run on its caller thread concurrently with a scheduled save: the later one saves the newer snapshot. */
	private fun save() = locked(saveLock) {
		if (loadFailed) return@locked
		val snapshot = prefs
		try {
			path.parent?.let { parent ->
				if (!fs.exists(parent)) {
					fs.createDirectories(parent)
				}
			}

			val tmp = "$path.tmp".toPath()
			fs.write(tmp) {
				snapshot.entries.sortedBy { it.key }.forEach { (key, value) ->
					if ('\n' in value || '\r' in value) {
						writeUtf8("$ESC$key=${value.replace("\\", "\\\\").replace("\n", "\\n").replace("\r", "\\r")}\n")
					} else {
						writeUtf8("$key=$value\n")
					}
				}
			}
			fs.atomicMove(tmp, path)
		} catch (err: Exception) {
			Log.e(err) { "Failed to save preferences" }
		}
	}

	private companion object {
		// Old files have no such lines: the values with line breaks are escaped, their lines start with ESC.
		const val ESC = '\u0000'
		val UNESCAPE = Regex("""\\[\s\S]""")
	}
}
