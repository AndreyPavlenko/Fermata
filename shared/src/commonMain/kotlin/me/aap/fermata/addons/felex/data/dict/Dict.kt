package me.aap.fermata.addons.felex.data.dict

import kotlin.concurrent.Volatile
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.aap.fermata.core.util.Log
import me.aap.fermata.media.MediaLib
import okio.Buffer
import okio.BufferedSink
import okio.FileSystem
import okio.Path
import okio.buffer

/**
 * A dictionary file, the words are parsed on the first [words] call. The progress is kept in [cacheFile].
 * Progress changes must be made on the main thread.
 */
class Dict internal constructor(
	private val fs: FileSystem,
	val file: Path,
	/** File name without the extension, unique in the folder. */
	val name: String,
	val info: DictInfo,
	private val cacheFile: Path,
	header: CacheHeader
) {
	var wordsCount = header.wordsCount
		private set
	private var dirSum = header.dirProgress
	private var revSum = header.revProgress
	val dirProgress get() = if (wordsCount == 0) 0 else dirSum / wordsCount
	val revProgress get() = if (wordsCount == 0) 0 else revSum / wordsCount
	val progress get() = (dirProgress + revProgress) / 2

	/** Replaced, never mutated: readers may hold a previous list. */
	@Volatile
	private var words: List<Word>? = null
	private val lock = Mutex()
	private val writeLock = Mutex()
	private var dirty = false
	private var flushJob: Job? = null

	suspend fun words(): List<Word> = words ?: lock.withLock { words ?: load() }

	/**
	 * Adds [word], or replaces the word whose lookup key is [replace] (default: the same key). Progress is kept on replace.
	 * Saved to the .fxd file. Throws IllegalArgumentException if [replace] changes the key to the one of another word.
	 */
	suspend fun put(word: Word, replace: String? = null) {
		word.validate()
		val key = replace ?: word.word
		lock.withLock {
			val old = words ?: load()
			require(
				key.equals(word.word, true) ||
					old.none {
						it.word.equals(word.word, true)
					}
			) { "Word '${word.word}' already exists" }
			val from = old.firstOrNull { it.word.equals(key, true) }
			val list = old.filterNotTo(ArrayList(old.size + 1)) { it.word.equals(key, true) || it.word.equals(word.word, true) }
			list.add(list.binarySearch(word, WORD_ORDER).let { if (it < 0) -it - 1 else it }, word)
			save(list) {
				from?.let {
					word.dirProgress = it.dirProgress
					word.revProgress = it.revProgress
				}
			}
		}
	}

	/** Removes the word by lookup key; false if absent. */
	suspend fun remove(word: String): Boolean = lock.withLock {
		val old = words ?: load()
		val list = old.filterNot { it.word.equals(word, true) }
		(list.size != old.size).also { if (it) save(list) }
	}

	/** [diff] is clamped to keep the progress in 0..100. A word removed from the dictionary is ignored. */
	fun incrProgress(w: Word, dir: Boolean, diff: Int) {
		if (words?.let { l -> l.binarySearch(w, WORD_ORDER).let { it >= 0 && (l[it] === w || l.any { x -> x === w }) } } !=
			true
		) {
			return // any(): duplicate keys
		}
		val old = if (dir) w.dirProgress else w.revProgress
		val new = (old + diff).coerceIn(0, 100)
		if (new == old) return
		if (dir) {
			w.dirProgress = new
			dirSum += new - old
		} else {
			w.revProgress = new
			revSum += new - old
		}
		markDirty()
	}

	suspend fun wipeProgress() = lock.withLock {
		val w = words ?: load()
		swap(w) {
			w.forEach {
				it.dirProgress = 0
				it.revProgress = 0
			}
		}
	}

	/** Rewrites the whole cache file, dropping the entries of missing words. */
	suspend fun flush() {
		if (!dirty) return
		val w = words ?: return
		dirty = false
		val data = writeCache(w)
		try {
			writeFile(cacheFile) { write(data) }
		} catch (e: Exception) {
			dirty = true
			if (e is CancellationException) throw e
			Log.e(e) { "Failed to save progress of $file" }
		}
	}

	/** Call under [lock]. */
	private suspend fun load(): List<Word> {
		val (w, stale) =
			withContext(Dispatchers.IO) {
				val words = fs.read(file) { parseWords(generateSequence(this::readUtf8Line)) }
				val stale = fs.metadataOrNull(cacheFile)?.let { readCache(fs.read(cacheFile) { readByteArray() }, words) } != false
				words to stale
			}
		set(w)
		if (stale && w.isNotEmpty()) markDirty()
		loadedLock.withLock { loaded[file] = this }
		return w
	}

	private fun set(w: List<Word>) {
		words = w
		wordsCount = w.size
		dirSum = w.sumOf(Word::dirProgress)
		revSum = w.sumOf(Word::revProgress)
	}

	/** Rewrites [file] keeping its header lines verbatim, then [swap]s [list] in. Call under [lock]. */
	private suspend fun save(list: List<Word>, apply: () -> Unit = {}) {
		val header =
			withContext(Dispatchers.IO) {
				fs.read(file) { generateSequence(this::readUtf8Line).takeWhile { it.startsWith('#') }.toList() }
			}
		writeFile(file) {
			header.forEach { writeUtf8(it).writeByte('\n'.code) }
			writeWords(list)
		}
		swap(list, apply)
	}

	/** Sets [list] after [apply] and saves the progress. Call under [lock]. */
	private suspend fun swap(list: List<Word>, apply: () -> Unit) {
		// On the main thread with incrProgress: no progress change is lost between the progress changes and the sums.
		withContext(Dispatchers.Main.immediate) {
			apply()
			set(list)
			markDirty()
			MediaLib.changed()
		}
		flush()
	}

	// Locked off the main thread: a blocking flush on the main thread must not wait for a main thread resumption.
	private suspend fun writeFile(target: Path, body: BufferedSink.() -> Unit) =
		withContext(Dispatchers.IO) { writeLock.withLock { fs.writeAtomic(target, body) } }

	internal suspend fun deleteFiles() {
		flushJob?.cancel()
		dirty = false
		loadedLock.withLock { loaded.remove(file) }
		withContext(Dispatchers.IO) {
			fs.delete(file)
			fs.delete(cacheFile)
		}
	}

	private fun markDirty() {
		dirty = true
		if (flushJob?.isActive == true) return
		flushJob =
			scope.launch {
				delay(30.seconds)
				flushJob = null
				flush()
			}
	}

	override fun toString() = info.toString()

	internal class CacheHeader(val wordsCount: Int = 0, val dirProgress: Int = 0, val revProgress: Int = 0)

	internal companion object {
		const val EXT = ".fxd"
		const val CACHE_EXT = ".fxc"
		private const val HEADER_SIZE = 36L
		private val scope = MainScope()

		/** The dictionaries with the words loaded, reused by [DictMgr.content] to keep a single progress owner. */
		private val loaded = HashMap<Path, Dict>()
		private val loadedLock = Mutex()

		suspend fun loaded(file: Path) = loadedLock.withLock { loaded[file] }

		suspend fun flushAll() = loadedLock.withLock { loaded.values.toList() }.forEach { it.flush() }

		suspend fun unloadAll() =
			loadedLock.withLock { loaded.values.toList().also { loaded.clear() } }.forEach { it.flush() }

		/** Opens [file], null if its header is invalid. */
		fun open(fs: FileSystem, file: Path, name: String, cacheFile: Path): Dict? {
			val info = fs.read(file) { DictInfo.parse(generateSequence(this::readUtf8Line)) } ?: return null
			val header =
				runCatching {
					fs.source(cacheFile).buffer().use {
						it.require(12)
						CacheHeader(it.readInt(), it.readInt(), it.readInt())
					}
				}.getOrElse { CacheHeader() }
			return Dict(fs, file, name, info, cacheFile, header)
		}

		/**
		 * `.fxc`: big-endian header `int wordsCount, int dirProgress, int revProgress`, 24 zero bytes;
		 * then entries `utf8 word, 0, byte dir, byte rev`. Sets the progress of [words],
		 * returns true if the data is stale: corrupted, has unknown words or a wrong header.
		 */
		fun readCache(data: ByteArray, words: List<Word>): Boolean {
			if (data.size < HEADER_SIZE) return true
			val b = Buffer().write(data)
			val header = CacheHeader(b.readInt(), b.readInt(), b.readInt())
			b.skip(HEADER_SIZE - 12)
			val byWord = HashMap<String, Word>(words.size)
			words.forEach { val _ = byWord.getOrPut(it.word.lowercase()) { it } }
			var stale = false
			while (!b.exhausted()) {
				val end = b.indexOf(0)
				if (end < 0 || b.size < end + 3) {
					stale = true
					break
				}
				val key = b.readUtf8(end)
				b.skip(1)
				val dir = b.readByte().toInt()
				val rev = b.readByte().toInt()
				if (dir !in 0..100 || rev !in 0..100) {
					stale = true
					break
				}
				val w = byWord[key.lowercase()]
				if (w == null) {
					stale = true
				} else {
					w.dirProgress = dir
					w.revProgress = rev
				}
			}
			return stale ||
				header.wordsCount != words.size ||
				header.dirProgress != words.sumOf(Word::dirProgress) ||
				header.revProgress != words.sumOf(Word::revProgress)
		}

		/** Only the words with a progress are written. */
		fun writeCache(words: List<Word>): ByteArray {
			val b = Buffer()
			b.writeInt(words.size)
			b.writeInt(words.sumOf(Word::dirProgress))
			b.writeInt(words.sumOf(Word::revProgress))
			b.write(ByteArray((HEADER_SIZE - 12).toInt()))
			words.forEach {
				if (it.dirProgress == 0 && it.revProgress == 0) return@forEach
				b
					.writeUtf8(it.word)
					.writeByte(0)
					.writeByte(it.dirProgress)
					.writeByte(it.revProgress)
			}
			return b.readByteArray()
		}
	}
}

/** Writes a temporary file and moves it over [target]. Blocking. */
internal fun FileSystem.writeAtomic(target: Path, body: BufferedSink.() -> Unit) {
	val dir = target.parent!!
	createDirectories(dir)
	val tmp = dir / (target.name + ".tmp")
	write(tmp) { body() }
	atomicMove(tmp, target)
}
