package me.aap.fermata.addons.mediastore

import android.Manifest.permission.READ_EXTERNAL_STORAGE
import android.Manifest.permission.READ_MEDIA_AUDIO
import android.Manifest.permission.READ_MEDIA_VIDEO
import android.content.ContentUris
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.net.Uri
import android.os.Build
import android.os.storage.StorageManager
import android.provider.BaseColumns
import android.provider.MediaStore
import android.provider.MediaStore.Audio
import android.provider.MediaStore.MediaColumns
import android.provider.MediaStore.Video
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import me.aap.fermata.AndroidApp
import me.aap.fermata.R
import me.aap.fermata.core.service.MediaMeta
import me.aap.fermata.core.util.Log
import me.aap.fermata.core.util.compareNatural
import me.aap.fermata.media.Browsable
import me.aap.fermata.media.Media
import me.aap.fermata.media.MediaLib
import me.aap.fermata.media.MediaProvider
import me.aap.fermata.media.Playable
import me.aap.fermata.media.cancellable
import me.aap.fermata.media.encodeId
import me.aap.fermata.media.idSegments
import me.aap.fermata.media.mediaSubtitle
import me.aap.fermata.media.thumbnail

/**
 * `mediastore://folders/<volume>/<dir>/.../<file>`, `mediastore://albums|artists/<groupId>/<mediaId>`,
 * `mediastore://tracks|videos/<mediaId>`. Served from one in-memory snapshot of the MediaStore.
 */
object MediaStoreProvider : MediaProvider {
	override val scheme = "mediastore"
	override val name = "Media"

	/** READ_MEDIA_AUDIO and READ_MEDIA_VIDEO on API 33+, READ_EXTERNAL_STORAGE below. */
	val permissions =
		if (Build.VERSION.SDK_INT >= 33) arrayOf(READ_MEDIA_AUDIO, READ_MEDIA_VIDEO) else arrayOf(READ_EXTERNAL_STORAGE)

	private const val FOLDERS = "folders"
	private const val ALBUMS = "albums"
	private const val ARTISTS = "artists"
	private const val TRACKS = "tracks"
	private const val VIDEOS = "videos"
	private val categories =
		mapOf(
			FOLDERS to R.string.mediastore_folders,
			ALBUMS to R.string.mediastore_albums,
			ARTISTS to R.string.mediastore_artists,
			TRACKS to R.string.mediastore_tracks,
			VIDEOS to R.string.mediastore_videos
		)

	@Suppress("DEPRECATION") // DATA: the playback url, direct file access is allowed with the media permissions.
	private val columns =
		arrayOf(
			BaseColumns._ID,
			MediaColumns.DATA,
			MediaColumns.VOLUME_NAME,
			MediaColumns.RELATIVE_PATH,
			MediaColumns.DISPLAY_NAME,
			MediaColumns.TITLE,
			MediaColumns.ARTIST,
			MediaColumns.ALBUM,
			MediaColumns.DURATION
		)
	private val audioColumns =
		columns + arrayOf(Audio.AudioColumns.ARTIST_ID, Audio.AudioColumns.ALBUM_ID, Audio.AudioColumns.TRACK)
	private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
	private val empty = Index(emptyList(), emptyMap())

	@Volatile
	private var loading: Deferred<Index?>? = null

	/** Drops the cached index and calls MediaLib.changed() if there was one. Callable from any thread. */
	fun invalidate() {
		if (synchronized(this) { loading.also { loading = null } } != null) MediaLib.changed()
	}

	suspend fun search(text: String): List<Media> {
		val q = text.trim().takeIf(String::isNotEmpty) ?: return emptyList()
		val ix = index()
		val match = { r: Row ->
			r.title.contains(q, true) || r.file.contains(q, true) || r.artist?.contains(q, true) == true ||
				r.album?.contains(q, true) == true
		}
		return listOf(TRACKS to ix.tracks, VIDEOS to ix.videos).flatMap { (k, rows) ->
			val d = category(k)
			rows.filter(match).map { Item(it, d) }
		}
	}

	override suspend fun children(): List<Media> = categories.keys.map(::category)

	override suspend fun get(id: String): Media? {
		val segs = idSegments(id)
		val root = segs.firstOrNull()?.takeIf { it in categories }?.let(::category) ?: return null
		val ix = index()
		return segs.drop(1).fold<String, Media?>(root) { m, s ->
			val d = m as? Dir ?: return null
			val p = d.path
			when (p[0]) {
				FOLDERS -> {
					val dir = p.subList(1, p.size).joinToString("/")
					when {
						'/' in s -> {
							null
						}

						dir.isEmpty() -> {
							ix.folders[s]?.let { Dir(p + s, ix.volume(s), d) }
						}

						"$dir/$s" in ix.folders -> {
							Dir(p + s, s, d)
						}

						else -> {
							ix.folders[dir]
								?.byFile
								?.get(s)
								?.let { Item(it, d) }
						}
					}
				}

				ALBUMS, ARTISTS -> {
					val albums = p[0] == ALBUMS
					if (p.size == 1) {
						s.toLongOrNull()?.let { (if (albums) ix.albums else ix.artists)[it] }?.let {
							Dir(
								p + s,
								groupName(albums, it[0]),
								d
							)
						}
					} else {
						val g = p[1].toLong()
						ix.row(s)?.takeIf { !it.video && (if (albums) it.albumId else it.artistId) == g }?.let { Item(it, d) }
					}
				}

				else -> {
					ix.row(s)?.takeIf { it.video == (p[0] == VIDEOS) }?.let { Item(it, d) }
				}
			}
		}
	}

	override suspend fun meta(m: Media): MediaMeta? = when (m) {
		is Item -> {
			m.row.run {
				MediaMeta(title, artist, album, duration, thumbnail(uri), video, mediaSubtitle(artist, album, duration))
			}
		}

		is Dir -> {
			val p = m.path
			val (dirs, rows) = content(index(), p)
			val cover = if (p[0] == ALBUMS && p.size == 2) rows.firstOrNull()?.let { thumbnail(it.uri) } else null
			val (dirLabel, rowLabel) =
				when (p[0]) {
					FOLDERS -> "Folders" to "Files"
					ALBUMS -> "Albums" to "Tracks"
					ARTISTS -> "Artists" to "Tracks"
					TRACKS -> "" to "Tracks"
					else -> "" to "Videos"
				}
			val subtitle =
				listOfNotNull(
					rows.size.takeIf { it > 0 }?.let { "$rowLabel: $it" },
					dirs.size.takeIf { it > 0 }?.let { "$dirLabel: $it" }
				).joinToString(", ")
			MediaMeta(m.name, null, null, 0L, cover, false, subtitle.takeIf(String::isNotEmpty))
		}

		else -> {
			null
		}
	}

	private fun category(key: String) = Dir(listOf(key), AndroidApp.get().getString(categories.getValue(key)), this)

	private fun groupName(albums: Boolean, r: Row) =
		(if (albums) r.album else r.artist) ?: AndroidApp.get().getString(R.string.mediastore_unknown)

	/** The subfolders (segment to name) and the rows of the [Dir] at [path]. */
	private fun content(ix: Index, path: List<String>): Pair<List<Pair<String, String>>, List<Row>> {
		val none = emptyList<Pair<String, String>>()
		return when (path[0]) {
			FOLDERS -> {
				if (path.size == 1) {
					ix.roots.map { it to ix.volume(it) } to emptyList()
				} else {
					ix.folders[path.subList(1, path.size).joinToString("/")]?.let { f -> f.dirs.map { it to it } to f.files }
						?: (none to emptyList())
				}
			}

			ALBUMS, ARTISTS -> {
				val albums = path[0] == ALBUMS
				val groups = if (albums) ix.albums else ix.artists
				if (path.size == 1) {
					groups.map { (k, v) -> k.toString() to groupName(albums, v[0]) } to emptyList()
				} else {
					none to groups[path[1].toLong()].orEmpty()
				}
			}

			TRACKS -> {
				none to ix.tracks
			}

			else -> {
				none to ix.videos
			}
		}
	}

	/**
	 * Concurrent callers share one load; invalidate() drops it, so a stale load is never published.
	 * A failed load, or one without any permission, is empty and not kept.
	 */
	private suspend fun index(): Index {
		val d = loading ?: synchronized(this) { loading ?: scope.async { load() }.also { loading = it } }
		return d.await() ?: run {
			synchronized(this) { if (loading === d) loading = null }
			empty
		}
	}

	private fun load(): Index? {
		val app = AndroidApp.get()
		val pool = HashMap<String, String>()

		fun String.pooled() = pool.getOrPut(this) { this }
		val rows = ArrayList<Row>()
		val types =
			listOf(false, true).filter {
				app.checkSelfPermission(permissions[if (it) permissions.lastIndex else 0]) ==
					PERMISSION_GRANTED
			}
		if (types.isEmpty()) return null
		return try {
			types.forEach { video ->
				val uri = if (video) Video.Media.EXTERNAL_CONTENT_URI else Audio.Media.EXTERNAL_CONTENT_URI
				app.contentResolver.query(uri, if (video) columns else audioColumns, null, null, null)?.use { c ->
					fun str(i: Int) = c.getString(i)?.takeUnless { it == MediaStore.UNKNOWN_STRING }?.pooled()
					while (c.moveToNext()) {
						val data = c.getString(1) ?: continue
						val file = c.getString(4) ?: data.substringAfterLast('/')
						val vol = c.getString(2).orEmpty()
						val rel = c.getString(3).orEmpty().trimEnd('/')
						rows +=
							Row(
								c.getLong(0),
								video,
								data,
								when {
									vol.isEmpty() -> ""
									rel.isEmpty() -> vol.pooled()
									else -> "$vol/$rel".pooled()
								},
								file,
								c.getString(5)?.takeIf(String::isNotBlank) ?: file,
								str(6),
								str(7),
								if (video) 0L else c.getLong(9),
								if (video) 0L else c.getLong(10),
								if (video) 0 else c.getInt(11),
								c.getLong(8)
							)
					}
				}
			}
			val volumes =
				app
					.getSystemService(StorageManager::class.java)
					.storageVolumes
					.mapNotNull { v -> v.mediaStoreVolumeName?.let { it to v.getDescription(app) } }
					.toMap()
			Index(rows, volumes)
		} catch (e: Exception) {
			Log.w(e) { "MediaStore load failed" }
			null
		}
	}

	private suspend fun thumbnail(uri: Uri) = cancellable { AndroidApp.get().contentResolver.thumbnail(uri, it) }

	/** [path]: the id segments, the category first. */
	private class Dir(val path: List<String>, override val name: String, override val parent: Browsable) : Browsable {
		override val id get() = path.joinToString("/", MediaStoreProvider.id, transform = ::encodeId)

		// Of the snapshot: next/prev of a playing item list its parent again.
		@Volatile
		private var items: Pair<Index, List<Media>>? = null

		override suspend fun children(): List<Media> {
			val ix = index()
			items?.let { (i, l) -> if (i === ix) return l }
			return content(ix, path)
				.let { (dirs, rows) -> dirs.map { (s, n) -> Dir(path + s, n, this) } + rows.map { Item(it, this) } }
				.also { items = ix to it }
		}
	}

	/** Named by the file in the folders, by the title elsewhere, where the id is the MediaStore one: titles are not unique. */
	private class Item(val row: Row, override val parent: Dir) : Playable {
		private val folders get() = parent.path[0] == FOLDERS
		override val name get() = if (folders) row.file else row.title
		override val id get() = parent.id + "/" + if (folders) encodeId(row.file) else row.id.toString()

		override suspend fun url() = "file://" + row.data
	}
}

/** [dir]: `<volume>/<relative path>`. Video rows have no artist and album ids, nor track. */
private class Row(
	val id: Long,
	val video: Boolean,
	val data: String,
	val dir: String,
	val file: String,
	val title: String,
	val artist: String?,
	val album: String?,
	val artistId: Long,
	val albumId: Long,
	val track: Int,
	val duration: Long
) {
	val uri: Uri get() =
		ContentUris.withAppendedId(
			if (video) Video.Media.EXTERNAL_CONTENT_URI else Audio.Media.EXTERNAL_CONTENT_URI,
			id
		)
}

private class Folder {
	val dirs = ArrayList<String>()
	val files = ArrayList<Row>()
	val byFile by lazy { files.associateBy(Row::file) }
}

private val natural = Comparator<String> { a, b -> compareNatural(a, b, true) }

/** [volumes]: MediaStore volume name to description. The views are derived on first use. */
private class Index(private val rows: List<Row>, private val volumes: Map<String, String>) {
	val tracks by lazy { rows.filterNot(Row::video).sortedWith(compareBy(natural, Row::title)) }
	val videos by lazy { rows.filter(Row::video).sortedWith(compareBy(natural, Row::title)) }

	// Stable sorts of the title ordered tracks, so the title is the last key.
	val albums by lazy { groups(Row::albumId, Row::album, compareBy(Row::track)) }
	val artists by lazy {
		groups(Row::artistId, Row::artist, compareBy<Row, String?>(nullsLast(natural), Row::album).thenBy(Row::track))
	}

	private val byId by lazy { rows.sortedBy(Row::id) }

	/** By `<volume>/<relative path>`; the rows without a volume are not in it. */
	val folders: Map<String, Folder> by lazy {
		val map = HashMap<String, Folder>()

		fun folder(key: String): Folder = map[key] ?: Folder().also { f ->
			map[key] = f
			val i = key.lastIndexOf('/')
			if (i > 0) folder(key.substring(0, i)).dirs += key.substring(i + 1)
		}
		rows.forEach { if (it.dir.isNotEmpty()) folder(it.dir).files += it }
		map.values.forEach {
			it.dirs.sortWith(natural)
			it.files.sortWith(compareBy(natural, Row::file))
		}
		map
	}
	val roots by lazy { folders.keys.filter { '/' !in it }.sortedWith(compareBy(natural, ::volume)) }

	fun volume(name: String) = volumes[name] ?: name

	/** By the id segment. */
	fun row(seg: String) = seg.toLongOrNull()?.let { n -> byId.getOrNull(byId.binarySearchBy(n) { it.id }) }

	private fun groups(key: (Row) -> Long, name: (Row) -> String?, order: Comparator<Row>): Map<Long, List<Row>> = tracks
		.groupBy(key)
		.values
		.sortedWith(compareBy(natural) { name(it[0]).orEmpty() })
		.associate { key(it[0]) to it.sortedWith(order) }
}
