package me.aap.fermata.addons.felex.data.dict

import fermata.shared.generated.resources.Res
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.prefs.appPrefs
import me.aap.fermata.core.util.Log
import me.aap.fermata.core.util.compareNatural
import me.aap.fermata.media.MediaLib
import okio.Buffer
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath

/** Empty for the default `<config>/felex`. */
var felexDictDir by appPrefs("")

/** Empty for the default `<cache>/felex`. */
var felexCacheDir by appPrefs("")

/** A folder of dictionaries, its [path] is relative to the root folder. */
class DictMgr private constructor(
	private val fs: FileSystem,
	private val dir: Path,
	private val cacheDir: Path,
	val path: List<String>,
	/** The example is copied into the empty default root folder. */
	private val seed: Boolean = false
) {
	val name get() = path.lastOrNull().orEmpty()

	/** Re-reads the folder on each call: subfolders and dictionaries, the loaded ones are reused. */
	suspend fun content(): Pair<List<DictMgr>, List<Dict>> = withContext(Dispatchers.IO) {
		if (seed && fs.listOrNull(dir).isNullOrEmpty()) {
			runCatching {
				fs.createDirectories(dir)
				val example = Res.readBytes("files/felex/Example${Dict.EXT}")
				fs.write(dir / "Example${Dict.EXT}") { write(example) }
			}.onFailure { Log.e(it) { "Failed to create the example dictionary" } }
		}
		val platform = getPlatform()
		val dirs = ArrayList<DictMgr>()
		val dicts = ArrayList<Dict>()
		fs.listOrNull(dir).orEmpty().forEach { p ->
			val name = platform.displayName(p)
			if (runCatching { fs.metadataOrNull(p)?.isDirectory }.getOrNull() == true) {
				dirs += DictMgr(fs, p, cacheDir / name, path + name)
			} else if (name.endsWith(Dict.EXT)) {
				val n = name.removeSuffix(Dict.EXT)
				(
					Dict.loaded(p) ?: runCatching { Dict.open(fs, p, n, cacheDir / (n + Dict.CACHE_EXT)) }
						.onFailure { Log.e(it) { "Failed to open dictionary $p" } }
						.getOrNull()
					)?.let(dicts::add)
			}
		}
		dirs.sortWith { a, b -> compareNatural(a.name.lowercase(), b.name.lowercase()) }
		dicts.sortWith { a, b -> compareNatural(a.info.name.lowercase(), b.info.name.lowercase()) }
		dirs to dicts
	}

	/** Creates an empty dictionary file in this folder. Throws IllegalArgumentException on an invalid/existing name. */
	suspend fun create(name: String, info: DictInfo): Dict {
		checkText(name)
		require(name.none { it == '/' || it == '\\' || it == '\u0000' }) { "Invalid file name: '$name'" }
		val file = dir / (name + Dict.EXT)
		val cache = cacheDir / (name + Dict.CACHE_EXT)
		val header = Buffer().also(info::write)
		return withContext(Dispatchers.IO) {
			require(!fs.exists(file)) { "Dictionary '$name' already exists" }
			fs.writeAtomic(file) { writeAll(header) }
			fs.delete(cache)
			Dict.open(fs, file, name, cache)!!
		}.also { MediaLib.changed() }
	}

	companion object {
		private var root: DictMgr? = null

		fun root(): DictMgr = root ?: getPlatform()
			.let { p ->
				DictMgr(
					p.fileSystem,
					felexDictDir.ifEmpty { null }?.toPath() ?: (p.configDirPath / "felex"),
					felexCacheDir.ifEmpty { null }?.toPath() ?: (p.cacheDirPath / "felex"),
					emptyList(),
					felexDictDir.isEmpty()
				)
			}.also { root = it }

		/** Saves the progress and drops the loaded dictionaries, e.g. after the folders change. */
		suspend fun reset() {
			Dict.unloadAll()
			root = null
		}

		/** For the app shutdown. */
		fun flushBlocking() = runBlocking { Dict.flushAll() }
	}
}
