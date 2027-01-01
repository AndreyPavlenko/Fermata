package me.aap.fermata.core.cache

import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.util.locked
import okio.ByteString.Companion.encodeUtf8
import okio.FileSystem
import okio.IOException
import okio.Path

/**
 * Disk LRU of byte blobs in its own [dir] (`$cacheDir/<name>` by default), at most [maxBytes] in total: storing evicts
 * the least recently used. Keys are arbitrary strings. Blocking IO, thread-safe.
 */
class FileCache(
	name: String,
	private val maxBytes: Long,
	private val fs: FileSystem = getPlatform().fileSystem,
	private val dir: Path = getPlatform().cacheDirPath / name,
	/** File name suffix, e.g. an extension. */
	private val suffix: String = ""
) {
	// Hash -> size, least recently used first.
	private var entries: LinkedHashMap<String, Long>? = null
	private var total = 0L

	/** The bytes stored under [key], now the most recently used; null if absent. */
	operator fun get(key: String): ByteArray? = locked(this) {
		val m = load()
		val h = key.hash()
		val size = m.remove(h) ?: return@locked null
		val data =
			try {
				fs.read(dir / h) { readByteArray() }
			} catch (_: IOException) {
				total -= size
				fs.delete(dir / h, false)
				null
			}
		if (data != null) m[h] = size
		save(m)
		data
	}

	/** The file stored under [key], now the most recently used; null if absent. */
	fun path(key: String): Path? = locked(this) {
		val m = load()
		val h = key.hash()
		val size = m.remove(h) ?: return@locked null
		val p = dir / h
		if (fs.exists(p)) m[h] = size else total -= size
		save(m)
		p.takeIf { h in m }
	}

	/** Stores [data] under [key] atomically (replacing), then evicts beyond [maxBytes]. */
	operator fun set(key: String, data: ByteArray) {
		put(key, data)
	}

	/** Like [set], returns the stored file; null if [data] exceeds [maxBytes]. */
	fun put(key: String, data: ByteArray): Path? = locked(this) {
		val m = load()
		val h = key.hash()
		if (data.size > maxBytes) {
			drop(m, h)
			return@locked null
		}
		val tmp = dir / "$h$TMP"
		fs.write(tmp) { write(data) }
		fs.atomicMove(tmp, dir / h)
		m.remove(h)?.let { total -= it }
		m[h] = data.size.toLong()
		total += data.size
		val it = m.entries.iterator()
		while (total > maxBytes) {
			val e = it.next()
			fs.delete(dir / e.key, false)
			total -= e.value
			it.remove()
		}
		save(m)
		dir / h
	}

	fun remove(key: String): Unit = locked(this) { drop(load(), key.hash()) }

	fun clear(): Unit = locked(this) {
		fs.deleteRecursively(dir, false)
		entries = null
	}

	private fun drop(m: LinkedHashMap<String, Long>, h: String) {
		val size = m.remove(h) ?: return
		fs.delete(dir / h, false)
		total -= size
		save(m)
	}

	private fun save(m: LinkedHashMap<String, Long>) {
		val tmp = dir / "$INDEX$TMP"
		fs.write(tmp) { m.keys.forEach { writeUtf8(it).writeByte('\n'.code) } }
		fs.atomicMove(tmp, dir / INDEX)
	}

	private fun load(): LinkedHashMap<String, Long> = entries ?: LinkedHashMap<String, Long>().also { m ->
		fs.createDirectories(dir)
		val files = HashMap<String, Long>()
		val mtimes = HashMap<String, Long>()
		fs.list(dir).forEach { p ->
			val n = p.name
			when {
				n.endsWith(TMP) -> {
					fs.delete(p, false)
				}

				n.endsWith(suffix) && n.length == 64 + suffix.length &&
					(0 until 64).all { n[it] in '0'..'9' || n[it] in 'a'..'f' } -> {
					fs.metadataOrNull(p)?.let {
						files[n] = it.size ?: 0L
						mtimes[n] = it.lastModifiedAtMillis ?: 0L
					}
				}
			}
		}
		val indexed =
			try {
				fs.read(dir / INDEX) { generateSequence { readUtf8Line() }.filter { it in files }.toList() }
			} catch (_: IOException) {
				emptyList()
			}
		val known = indexed.toHashSet()
		files.keys
			.filter { it !in known }
			.sortedBy { mtimes[it] }
			.forEach { m[it] = files.getValue(it) }
		indexed.forEach { m[it] = files.getValue(it) }
		total = m.values.sum()
		entries = m
	}

	private fun String.hash() = encodeUtf8().sha256().hex() + suffix

	private companion object {
		const val INDEX = "index"
		const val TMP = ".tmp"
	}
}
