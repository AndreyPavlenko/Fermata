package me.aap.fermata.core.model

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import me.aap.fermata.core.platform.getPlatform
import okio.HashingSink
import okio.Path
import okio.Path.Companion.toPath
import okio.blackholeSink

/** A downloadable model file. [name] is the path relative to the owner dir, [size] is in bytes, 0 if unknown. */
@Serializable
class ModelFile(val url: String, val sha256: String, val size: Long = 0, val name: String = url.substringAfterLast('/'))

class Unused(val paths: List<Path>, val size: Long)

/** Model files of one owner, stored in `$cacheDir/models/<owner>`. Thread-safe. */
class ModelManager(val owner: String) {
	private class Download(val job: Deferred<Unit>, val progress: MutableStateFlow<Int>) {
		var waiters = 0
	}

	private val fs get() = getPlatform().fileSystem
	private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
	private val lock = Mutex()

	// Guarded by lock.
	private val downloads = HashMap<Path, Download>()
	private val batches = HashMap<Path, Int>()
	private val _revision = MutableStateFlow(0)

	// Lazy: the managers are created before the platform is installed.
	val dir: Path by lazy { getPlatform().cacheDirPath / "models" / owner }

	/** Bumped after every completed download or delete; lets the UI refresh. */
	val revision: StateFlow<Int> = _revision.asStateFlow()

	fun path(f: ModelFile): Path = dir / f.name

	fun exists(f: ModelFile): Boolean = fs.exists(path(f))

	/**
	 * Downloads the file if missing and verifies its sha256. Concurrent calls for the same file share one download,
	 * which is cancelled only when all its waiters are cancelled.
	 */
	suspend fun ensure(f: ModelFile, onProgress: (Int) -> Unit = {}): Path {
		val p = path(f)
		val d =
			withContext(Dispatchers.IO) {
				lock.withLock {
					if (fs.exists(p)) return@withContext null
					(downloads[p]?.takeIf { it.job.isActive } ?: start(f, p).also { downloads[p] = it }).also { it.waiters++ }
				}
			} ?: return p
		try {
			coroutineScope {
				val progress = launch { d.progress.collect(onProgress) }
				d.job.await()
				progress.cancel()
			}
		} finally {
			withContext(NonCancellable) {
				lock.withLock {
					if (--d.waiters == 0) {
						d.job.cancel()
						if (downloads[p] === d) downloads.remove(p)
					}
				}
			}
		}
		return p
	}

	/** Same for several files; the progress is aggregated by size. */
	suspend fun ensure(files: List<ModelFile>, onProgress: (Int) -> Unit = {}): List<Path> {
		val total = files.sumOf { it.size }.coerceAtLeast(1)
		var done = 0L
		// Keep completed parts busy until every file is ready, even if the user switches providers.
		val paths = files.map(::path)
		lock.withLock { paths.forEach { batches[it] = (batches[it] ?: 0) + 1 } }
		try {
			files.forEach { f ->
				ensure(f) { onProgress(((done + f.size * it / 100) * 100 / total).toInt()) }
				done += f.size
			}
			return paths
		} finally {
			withContext(NonCancellable) {
				lock.withLock {
					paths.forEach { p ->
						val remaining = batches.getValue(p) - 1
						if (remaining == 0) batches.remove(p) else batches[p] = remaining
					}
				}
				_revision.update { it + 1 }
			}
		}
	}

	/** The downloaded files of [catalog] not in [used], with the leftover partial downloads; bytes total. */
	suspend fun unused(catalog: Collection<ModelFile>, used: Collection<ModelFile>): Unused = withContext(Dispatchers.IO) {
		lock.withLock {
			val keep = used.mapTo(HashSet(), ::path)
			val paths =
				catalog
					.map(::path)
					.filter { it !in downloads && it !in batches }
					.flatMap { p -> partials(p).let { if (p in keep) it else it + p } }
					.distinct()
					.filter(fs::exists)
			Unused(paths, paths.sumOf { fs.metadataOrNull(it)?.size ?: 0 })
		}
	}

	/** Deletes [paths], skipping the files of the running downloads. */
	suspend fun delete(paths: List<Path>) {
		withContext(Dispatchers.IO) {
			lock.withLock {
				val busy = (downloads.keys + batches.keys).flatMapTo(HashSet()) { partials(it) + it }
				paths.filter { it !in busy }.forEach { fs.delete(it, mustExist = false) }
			}
		}
		_revision.update { it + 1 }
	}

	// The downloader may leave its own temp file next to the part file.
	private fun partials(p: Path) = listOf("$p.part".toPath(), "$p.part.tmp".toPath())

	private fun start(f: ModelFile, p: Path): Download {
		val progress = MutableStateFlow(0)
		val job =
			scope.async {
				p.parent?.let(fs::createDirectories)
				val part = "$p.part".toPath()
				downloadFile(f.url, part) { progress.value = it }
				check(fs.exists(part)) { "Model download failed: $p" }
				val hash =
					fs.read(part) {
						HashingSink
							.sha256(blackholeSink())
							.also { readAll(it) }
							.hash
							.hex()
					}
				if (hash != f.sha256) {
					fs.delete(part)
					error("Model checksum mismatch: $p")
				}
				fs.atomicMove(part, p)
				_revision.update { it + 1 }
			}
		return Download(job, progress)
	}
}
