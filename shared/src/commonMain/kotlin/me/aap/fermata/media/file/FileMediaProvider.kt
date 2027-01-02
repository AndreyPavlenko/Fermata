package me.aap.fermata.media.file

import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.folders_files
import fermata.shared.generated.resources.folders_folders
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException
import me.aap.fermata.core.fs.Vfs
import me.aap.fermata.core.fs.VfsEntry
import me.aap.fermata.core.fs.readBytes
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.prefs.Codec
import me.aap.fermata.core.prefs.Level
import me.aap.fermata.core.prefs.Setting
import me.aap.fermata.core.prefs.setting
import me.aap.fermata.core.service.MediaMeta
import me.aap.fermata.core.util.compareNatural
import me.aap.fermata.core.util.unescapeName
import me.aap.fermata.media.Browsable
import me.aap.fermata.media.Media
import me.aap.fermata.media.MediaLib
import me.aap.fermata.media.MediaPrefs
import me.aap.fermata.media.MediaProvider
import me.aap.fermata.media.Playable
import me.aap.fermata.media.encodeId
import me.aap.fermata.media.fileMeta
import me.aap.fermata.media.idSegments
import me.aap.fermata.media.mediaKind
import okio.ByteString.Companion.decodeHex
import okio.ByteString.Companion.encodeUtf8
import okio.FileNotFoundException
import okio.Path.Companion.toPath
import org.jetbrains.compose.resources.getPluralString

enum class FolderSort { Name, Date, Size }

val FolderSortBy = Setting("folder.sort", FolderSort.Name, Codec.enum(), Level.Media)
val FolderSortReverse = setting("folder.sort.reverse", false, Level.Media)

class Folder(private val segment: String, override val parent: Browsable) : Browsable {
	override val name: String
		get() = (parent as? Folder)?.location?.let { visibleName(it, segment) } ?: segment
	override val id: String
		get() =
			parent.let {
				if (it.parent ==
					null
				) {
					it.id + encodeId(segment)
				} else {
					it.id + "/" + encodeId(segment)
				}
			}
	val location: String
		get() = (parent as? Folder)?.location?.let { Vfs.of(it).child(it, segment) } ?: FileMediaProvider.rootLocation(name)

	/** Empty on a failure, which the search for the next media does not expect; [FileMediaProvider.list] throws it. */
	override suspend fun children() = orNull { FileMediaProvider.list(this) }.orEmpty()
}

class FileItem(private val segment: String, override val parent: Folder) : Playable {
	override val name: String get() = visibleName(parent.location, segment)
	override val id: String get() = parent.id + "/" + encodeId(segment)
	val location: String get() = parent.location.let { Vfs.of(it).child(it, segment) }

	override suspend fun url() = location.let { if (it.isRemote()) it else "file://$it" }
}

private fun String.isSaf() = startsWith("/saf_")

private fun String.isRemote() = "://" in this

private fun String.normalized() = if (isRemote()) this else toPath().toString()

/** [this] with [key] moved to the end, dropping the least recently stored entry above [MAX_CACHED]. */
private fun <V> Map<String, V>.plusBounded(key: String, value: V) =
	(if (size < MAX_CACHED || key in this) this - key else this - keys.first()) + (key to value)

private const val MAX_CACHED = 64

/** [segment] of [dir] as shown in the UI. */
private fun visibleName(dir: String, segment: String): String = when {
	dir.isSaf() && ':' in segment -> unescapeName(segment.substringAfter(':'))
	else -> segment
}

/** [block] result, null on failure other than cancellation. */
private inline fun <T> orNull(block: () -> T): T? = try {
	block()
} catch (e: CancellationException) {
	throw e
} catch (_: Exception) {
	null
}

/** `file://<RootName>/<Sub>/<File>`. Root name to location mapping is stored in MediaLib.cfg. */
object FileMediaProvider : MediaProvider {
	override val scheme = "file"
	override val name = "Folders"
	private var folderRoots by MediaLib.prefs(
		{ emptyList<Pair<String, String>>() },
		{ v ->
			v.split('|').mapNotNull { e ->
				runCatching { e.substringBefore(':').unhex() to e.substringAfter(':').unhex() }.getOrNull()
			}
		},
		{ v -> v.joinToString("|") { (n, p) -> n.hex() + ":" + p.hex() } }
	)
	private val roots: LinkedHashMap<String, String> by lazy {
		val map = LinkedHashMap<String, String>()
		val firstLoad = "folderRoots" !in MediaLib.prefs.entries()
		folderRoots.forEach { (n, p) -> map[n] = p.normalized() }
		if (firstLoad) {
			getPlatform().savedRoots.forEach { p -> p.toString().let { if (it !in map.values) map[uniqueName(map, it)] = it } }
			saveRoots(map)
		}
		map
	}

	// Replaced, not mutated: used by the car browser threads; a lost concurrent update is a cache miss.
	@Volatile
	private var listings = mapOf<String, Triple<Long, Pair<FolderSort, Boolean>, List<Media>>>()

	@Volatile
	private var covers = mapOf<String, ByteArray?>()

	fun rootLocation(name: String): String = roots[name] ?: error("No root folder $name")

	/** True if the media [id] is on a remote file system. */
	fun isRemote(id: String): Boolean = roots[idSegments(id).firstOrNull()]?.isRemote() == true

	fun addRoot(location: String) {
		val loc = location.normalized()
		if (loc in roots.values) return
		roots[uniqueName(roots, loc)] = loc
		saveRoots(roots)
		MediaLib.changed()
	}

	fun removeRoot(folder: Folder) {
		if (folder.parent !== this || roots.remove(folder.name) == null) return
		MediaLib.remove(folder.id)
		saveRoots(roots)
		MediaLib.changed()
	}

	fun moveRoot(from: Folder, to: Folder) {
		if (from.parent !== this || to.parent !== this || from.name == to.name) return
		val entries = roots.entries.map { it.key to it.value }.toMutableList()
		val i = entries.indexOfFirst { it.first == from.name }
		val j = entries.indexOfFirst { it.first == to.name }
		if (i < 0 || j < 0) return
		entries.add(j, entries.removeAt(i))
		roots.clear()
		entries.forEach { (name, location) -> roots[name] = location }
		saveRoots(roots)
		MediaLib.changed()
	}

	private fun saveRoots(roots: Map<String, String>) {
		folderRoots = roots.toList()
		if (roots.isEmpty()) MediaLib.prefs.set("folderRoots", "") { it }
	}

	override suspend fun children(): List<Media> = roots.keys.map { Folder(it, this) }

	/** Throws if [f] cannot be listed. */
	suspend fun list(f: Folder): List<Media> {
		val dir = f.location
		val vfs = Vfs.of(dir)
		// 0: unknown (SAF has no mtime), failed or remote (a round trip per hit), keeps the cached listing.
		val mtime = if (dir.isSaf() || dir.isRemote()) 0L else orNull { vfs.stat(dir) }?.mtime ?: 0L
		val order = MediaPrefs[f, FolderSortBy] to MediaPrefs[f, FolderSortReverse]
		val (sort, reverse) = order
		listings[dir]?.let { (t, o, l) -> if ((mtime == 0L || t == mtime) && o == order) return l }
		return vfs
			.list(dir)
			.map { it to vfs.displayName(it.location) }
			.sortedWith(
				compareByDescending<Pair<VfsEntry, String>> { it.first.isDir }
					.thenComparator { a, b ->
						val cmp =
							when (sort) {
								FolderSort.Name -> compareNatural(a.second, b.second, true)
								FolderSort.Date -> a.first.mtime.compareTo(b.first.mtime)
								FolderSort.Size -> a.first.size.compareTo(b.first.size)
							}
						val ordered = if (reverse) -cmp else cmp
						if (ordered != 0) ordered else compareNatural(a.second, b.second, true)
					}
			).mapNotNull { (e, name) ->
				if (e.isDir) Folder(e.name, f) else e.takeIf { mediaKind(name) != null }?.let { FileItem(it.name, f) }
			}.also { listings = listings.plusBounded(dir, Triple(mtime, order, it)) }
	}

	override suspend fun get(id: String): Media? {
		val segs = idSegments(id)
		if (segs.isEmpty() || segs[0] !in roots) return null
		var folder = Folder(segs[0], this)
		for (i in 1 until segs.lastIndex) folder = Folder(segs[i], folder)
		if (segs.size == 1) return folder
		val dir = folder.location
		val vfs = Vfs.of(dir)
		val e = vfs.stat(vfs.child(dir, segs.last()))
		if (e == null) {
			// Unmounted storage: the media may come back.
			val root = rootLocation(segs[0])
			if (Vfs.of(root).stat(root) == null) throw FileNotFoundException(root)
			return null
		}
		return if (e.isDir) Folder(segs.last(), folder) else FileItem(segs.last(), folder)
	}

	override suspend fun meta(m: Media): MediaMeta? = when (m) {
		is Folder -> {
			val items = list(m)
			val dirs = items.count { it is Folder }
			val files = items.size - dirs
			MediaMeta(
				m.name,
				null,
				null,
				0L,
				cover(m.location),
				false,
				listOfNotNull(
					getPluralString(Res.plurals.folders_files, files, files),
					if (dirs > 0) getPluralString(Res.plurals.folders_folders, dirs, dirs) else null
				).joinToString()
			)
		}

		is FileItem -> {
			fileMeta(m.location, cover(m.parent.location))
		}

		else -> {
			null
		}
	}

	private suspend fun cover(dir: String): ByteArray? {
		covers.let { if (dir in it) return it[dir] }
		val vfs = Vfs.of(dir)
		val safFiles = if (dir.isSaf()) orNull { vfs.list(dir) } ?: return null else null
		var failed = false
		return listOf("cover.jpg", "folder.jpg")
			.firstNotNullOfOrNull { n ->
				val location =
					if (safFiles != null) {
						safFiles.firstOrNull { visibleName(dir, it.name).equals(n, true) }?.location
					} else {
						vfs.child(dir, n)
					}
				location?.let {
					try {
						vfs.readBytes(it)
					} catch (_: FileNotFoundException) {
						null
					} catch (e: CancellationException) {
						throw e
					} catch (_: Exception) {
						failed = true
						null
					}
				}
			}.also { if (it != null || !failed) covers = covers.plusBounded(dir, it) }
	}

	private fun uniqueName(map: Map<String, String>, location: String): String {
		val base = Vfs.of(location).displayName(location).ifEmpty { location }
		return if (base !in map) base else generateSequence(2) { it + 1 }.map { "$base ($it)" }.first { it !in map }
	}

	private fun String.hex() = encodeUtf8().hex()

	private fun String.unhex() = decodeHex().utf8()
}
