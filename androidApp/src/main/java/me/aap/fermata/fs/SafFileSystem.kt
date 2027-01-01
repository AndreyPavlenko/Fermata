package me.aap.fermata.fs

import android.content.ContentResolver
import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.system.Os
import android.system.OsConstants
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import me.aap.fermata.core.util.escapeName
import me.aap.fermata.core.util.unescapeName
import me.aap.fermata.player.PlaybackSource
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.encodeUtf8
import okio.FileHandle
import okio.FileMetadata
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import okio.Sink
import okio.Source
import okio.sink
import okio.source

class SafFileSystem(private val resolver: ContentResolver) : FileSystem() {
	// Copy-on-write: mounted on the main thread, resolved from IO and native threads; keeps the mount order.
	@Volatile
	private var roots = mapOf<Path, Uri>()
	val mountedRoots: List<Path> get() = roots.keys.toList()

	init {
		resolver.persistedUriPermissions.filter { it.isReadPermission }.forEach { mount(it.uri) }
	}

	fun mount(uri: Uri): Path {
		val document = DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))
		val name =
			resolver
				.query(document, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
				?.use { if (it.moveToFirst()) it.getString(0) else null } ?: DocumentsContract.getTreeDocumentId(uri)
		val root = "/saf_${encode(uri.toString())}:${escapeName(name)}".toPath()
		synchronized(this) { roots += root to uri }
		return root
	}

	fun rootUri(path: Path): Uri? = roots[path]

	fun unmount(path: Path) {
		synchronized(this) { roots -= path }
	}

	private fun document(path: Path): Pair<Uri, Uri> = resolve(path) ?: throw FileNotFoundException(path.toString())

	/** The listed segments hold the document ID, the plain names (e.g. `dir / "name"`) are looked up. Null if missing. */
	private fun resolve(path: Path): Pair<Uri, Uri>? {
		val (root, tree) =
			roots.entries.firstOrNull { path == it.key || path.toString().startsWith("${it.key}/") } ?: return null
		if (path ==
			root
		) {
			return tree to DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
		}
		val name = path.name
		val id =
			name
				.substringBefore(':', "")
				.takeIf { it.lastOrNull()?.let { c -> c in "df" } == true }
				// Only a canonical encoding is a listed ID: rejects most plain names that contain ':'.
				?.dropLast(1)
				?.let { e -> e.decodeBase64()?.utf8()?.takeIf { encode(it) == e } }
				?: resolve(path.parent!!)?.let { childId(tree, it.second, name) }
				?: return null
		return tree to DocumentsContract.buildDocumentUriUsingTree(tree, id)
	}

	private fun childId(tree: Uri, parent: Uri, name: String): String? = resolver
		.query(
			DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(parent)),
			arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
			null,
			null,
			null
		)?.use { c ->
			while (c.moveToNext()) if (c.getString(1) == name) return@use c.getString(0)
			null
		}

	private fun create(path: Path, mime: String): Uri =
		DocumentsContract.createDocument(resolver, document(path.parent!!).second, mime, path.name)
			?: throw IOException("Failed to create $path")

	override fun canonicalize(path: Path): Path = if (path.toString().startsWith("/saf_")) {
		document(path)
		path
	} else {
		SYSTEM.canonicalize(path)
	}

	override fun metadataOrNull(path: Path): FileMetadata? {
		if (!path.toString().startsWith("/saf_")) return SYSTEM.metadataOrNull(path)
		val uri = resolve(path)?.second ?: return null
		return resolver
			.query(
				uri,
				arrayOf(
					DocumentsContract.Document.COLUMN_MIME_TYPE,
					DocumentsContract.Document.COLUMN_SIZE
				),
				null,
				null,
				null
			)?.use { cursor ->
				if (!cursor.moveToFirst()) return@use null
				val directory = cursor.getString(0) == DocumentsContract.Document.MIME_TYPE_DIR
				FileMetadata(
					isDirectory = directory,
					isRegularFile = !directory,
					size = if (cursor.isNull(1)) null else cursor.getLong(1)
				)
			}
	}

	override fun list(dir: Path): List<Path> = listOrNull(dir) ?: throw FileNotFoundException(dir.toString())

	override fun listOrNull(dir: Path): List<Path>? {
		if (!dir.toString().startsWith("/saf_")) return SYSTEM.listOrNull(dir)
		val (tree, uri) = document(dir)
		val children =
			DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(uri))
		return resolver
			.query(
				children,
				arrayOf(
					DocumentsContract.Document.COLUMN_DOCUMENT_ID,
					DocumentsContract.Document.COLUMN_DISPLAY_NAME,
					DocumentsContract.Document.COLUMN_MIME_TYPE
				),
				null,
				null,
				null
			)?.use { cursor ->
				buildList<Pair<Path, Boolean>> {
					while (cursor.moveToNext()) {
						val id = cursor.getString(0)
						val directory = cursor.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR
						val name = cursor.getString(1) ?: id
						add(dir / "${encode(id)}${if (directory) 'd' else 'f'}:${escapeName(name)}" to directory)
					}
				}.sortedWith(
					compareByDescending<Pair<Path, Boolean>> { it.second }
						.thenBy { unescapeName(it.first.name.substringAfter(':')).lowercase() }
				).map { it.first }
			}
	}

	override fun source(file: Path): Source {
		if (!file.toString().startsWith("/saf_")) return SYSTEM.source(file)
		val uri = document(file).second
		return (resolver.openInputStream(uri) ?: throw FileNotFoundException(file.toString())).source()
	}

	fun documentUri(path: Path): Uri? = if (path.toString().startsWith("/saf_")) document(path).second else null

	fun playback(path: String): PlaybackSource {
		val uri = document(path.toPath()).second
		val asset = resolver.openAssetFileDescriptor(uri, "r")
		if (asset != null) {
			try {
				val fd = asset.parcelFileDescriptor.fd
				val stat = Os.fstat(asset.fileDescriptor)
				val seekable =
					OsConstants.S_ISREG(stat.st_mode) &&
						runCatching { Os.lseek(asset.fileDescriptor, 0, OsConstants.SEEK_CUR) }.isSuccess
				val length = asset.declaredLength
				if (directFd(seekable, asset.startOffset, length, stat.st_size)) {
					Os.lseek(asset.fileDescriptor, 0, OsConstants.SEEK_SET)
					return PlaybackSource("fd://$fd") { asset.close() }
				}
				if (seekable) Os.lseek(asset.fileDescriptor, asset.startOffset, OsConstants.SEEK_SET)
				return pipe(
					ParcelFileDescriptor.AutoCloseInputStream(asset.parcelFileDescriptor),
					if (seekable) 0L else asset.startOffset,
					length
				) { asset.close() }
			} catch (e: Exception) {
				asset.close()
				throw e
			}
		}
		val stream = resolver.openInputStream(uri) ?: throw FileNotFoundException(path)
		return pipe(stream, 0L, AssetFileDescriptor.UNKNOWN_LENGTH) { }
	}

	private fun pipe(stream: InputStream, offset: Long, length: Long, close: () -> Unit): PlaybackSource {
		val ends =
			try {
				ParcelFileDescriptor.createPipe()
			} catch (e: Exception) {
				val _ = runCatching { stream.close() }
				val _ = runCatching { close() }
				throw e
			}
		val reader = ends[0]
		val writer = ends[1]
		val producer =
			Thread({
				try {
					stream.use { input ->
						ParcelFileDescriptor.AutoCloseOutputStream(writer).use { output ->
							copyRange(input, output, offset, length)
						}
					}
				} catch (_: Exception) {
					// Closing a pipe or provider stream during stop interrupts the copy.
				} finally {
					val _ = runCatching { writer.close() }
					val _ = runCatching { close() }
				}
			}, "Fermata SAF reader").apply { isDaemon = true }
		try {
			producer.start()
		} catch (e: Exception) {
			val _ = runCatching { reader.close() }
			val _ = runCatching { writer.close() }
			val _ = runCatching { stream.close() }
			val _ = runCatching { close() }
			throw e
		}
		return PlaybackSource("fd://${reader.fd}") {
			producer.interrupt()
			val _ = runCatching { reader.close() }
			val _ = runCatching { writer.close() }
			val _ = runCatching { stream.close() }
			val _ = runCatching { close() }
		}
	}

	override fun sink(file: Path, mustCreate: Boolean): Sink {
		if (!file.toString().startsWith("/saf_")) return SYSTEM.sink(file, mustCreate)
		return (
			resolver.openOutputStream(
				writable(file, mustCreate),
				"wt"
			) ?: throw FileNotFoundException(file.toString())
			).sink()
	}

	/** Null if [file] is not a SAF document. [write] creates or truncates it. */
	fun descriptor(file: Path, write: Boolean): ParcelFileDescriptor? = if (!file.toString().startsWith("/saf_")) {
		null
	} else {
		resolver.openFileDescriptor(if (write) writable(file, false) else document(file).second, if (write) "wt" else "r")
			?: throw FileNotFoundException(file.toString())
	}

	private fun writable(file: Path, mustCreate: Boolean): Uri {
		val uri = resolve(file)?.second
		if (uri != null && mustCreate) throw IOException("$file already exists")
		return uri ?: create(file, "application/octet-stream")
	}

	override fun appendingSink(file: Path, mustExist: Boolean): Sink {
		if (!file.toString().startsWith("/saf_")) return SYSTEM.appendingSink(file, mustExist)
		throw IOException("SAF append is unsupported: $file")
	}

	override fun openReadOnly(file: Path): FileHandle = if (!file.toString().startsWith("/saf_")) {
		SYSTEM.openReadOnly(file)
	} else {
		throw IOException("SAF random access is unsupported: $file")
	}

	override fun openReadWrite(file: Path, mustCreate: Boolean, mustExist: Boolean): FileHandle =
		if (!file.toString().startsWith("/saf_")) {
			SYSTEM.openReadWrite(file, mustCreate, mustExist)
		} else {
			throw IOException("SAF random access is unsupported: $file")
		}

	override fun createDirectory(dir: Path, mustCreate: Boolean) {
		if (!dir.toString().startsWith("/saf_")) return SYSTEM.createDirectory(dir, mustCreate)
		if (resolve(dir) == null) {
			create(dir, DocumentsContract.Document.MIME_TYPE_DIR)
		} else if (mustCreate) {
			throw IOException("$dir already exists")
		}
	}

	/** shortcut: SAF has no atomic replace, the target is deleted, then the source is renamed. Same folder only. */
	override fun atomicMove(source: Path, target: Path) {
		val saf = source.toString().startsWith("/saf_")
		if (!saf && !target.toString().startsWith("/saf_")) return SYSTEM.atomicMove(source, target)
		if (!saf || source.parent != target.parent) throw IOException("SAF move is unsupported: $source -> $target")
		val src = document(source).second
		delete(target, false)
		DocumentsContract.renameDocument(resolver, src, target.name) ?: throw IOException("Failed to rename $source")
	}

	override fun delete(path: Path, mustExist: Boolean) {
		if (!path.toString().startsWith("/saf_")) return SYSTEM.delete(path, mustExist)
		val uri = resolve(path)?.second ?: if (mustExist) throw FileNotFoundException(path.toString()) else return
		if (!DocumentsContract.deleteDocument(resolver, uri)) throw IOException("Failed to delete $path")
	}

	override fun createSymlink(source: Path, target: Path) {
		if (!source.toString().startsWith("/saf_") && !target.toString().startsWith("/saf_")) {
			SYSTEM.createSymlink(source, target)
		} else {
			throw IOException("SAF symlinks are unsupported")
		}
	}

	private fun encode(value: String): String = value.encodeUtf8().base64Url().trimEnd('=')
}

internal fun directFd(seekable: Boolean, offset: Long, length: Long, size: Long) =
	seekable && offset == 0L && (length == -1L || length == size)

internal fun copyRange(input: InputStream, output: OutputStream, offset: Long, length: Long) {
	val buf = ByteArray(64 * 1024)
	var skip = offset
	while (skip > 0) {
		val n = input.read(buf, 0, minOf(skip, buf.size.toLong()).toInt())
		if (n < 0) throw IOException("SAF asset ends before offset")
		skip -= n
	}
	var left = length
	while (!Thread.currentThread().isInterrupted && left != 0L) {
		val n = input.read(buf, 0, if (left < 0) buf.size else minOf(left, buf.size.toLong()).toInt())
		if (n < 0) break
		output.write(buf, 0, n)
		if (left > 0) left -= n
	}
}
