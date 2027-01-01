package me.aap.fermata.core.fs

import java.io.FileNotFoundException
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal actual fun remoteVfs(): List<Vfs> = try {
	NativeFs.schemes().map { s ->
		val a = NativeFs.auth(s)
		NativeVfs(s, VfsAuth.entries.filterTo(mutableSetOf()) { a and (1 shl it.ordinal) != 0 })
	}
} catch (_: LinkageError) {
	// No native library
	emptyList()
}

/** VfsJni.cpp. Failures throw FileNotFoundException, CancellationException or IOException. */
internal object NativeFs {
	init {
		System.loadLibrary("Fermata")
	}

	/** Registers the native file systems. */
	external fun schemes(): Array<String>

	/** Fs.h Auth flags: bit [VfsAuth.ordinal]. */
	external fun auth(scheme: String): Int

	/** `[names, attrs]`: names each terminated by '/', attrs [stat] triples. */
	external fun list(uri: String): Array<Any>

	/** `[size, mtime, dir (0 or 1)]`, null if missing. */
	external fun stat(uri: String): LongArray?

	/** False if exists. */
	external fun mkdir(uri: String): Boolean

	external fun remove(uri: String)

	external fun rename(from: String, to: String)

	/** [user] null clears. */
	external fun setCredentials(server: String, user: String?, password: String?, key: String?, passphrase: String?)

	external fun open(uri: String, write: Boolean): Long

	/** Up to min([len], 1 MiB) bytes; 0 at EOF. */
	external fun read(h: Long, pos: Long, buf: ByteArray, off: Int, len: Int): Int

	external fun write(h: Long, pos: Long, buf: ByteArray, off: Int, len: Int)

	external fun size(h: Long): Long

	/** Never blocks: the running and later calls fail until cancel(h, false). */
	external fun cancel(h: Long, on: Boolean)

	external fun close(h: Long)
}

/** A native file system: locations are URIs `scheme://host[:port]/path`. */
internal class NativeVfs(override val scheme: String, override val auth: Set<VfsAuth>) : Vfs {
	override suspend fun list(dir: String): List<VfsEntry> = withContext(Dispatchers.IO) {
		val r = NativeFs.list(dir)
		val names = r[0] as String
		val attrs = r[1] as LongArray
		var start = 0
		List(attrs.size / 3) { i ->
			val end = names.indexOf('/', start)
			val name = names.substring(start, end)
			start = end + 1
			VfsEntry(child(dir, name), name, attrs[i * 3 + 2] != 0L, attrs[i * 3], attrs[i * 3 + 1])
		}
	}

	override suspend fun stat(location: String): VfsEntry? = withContext(Dispatchers.IO) {
		try {
			NativeFs.stat(location)?.let { VfsEntry(location, displayName(location), it[2] != 0L, it[0], it[1]) }
		} catch (_: FileNotFoundException) {
			null
		}
	}

	override suspend fun mkdirs(dir: String) = withContext(Dispatchers.IO) { mkdir(dir) }

	private fun mkdir(dir: String) {
		try {
			NativeFs.mkdir(dir)
		} catch (e: FileNotFoundException) {
			// A share can not be created: stop below the server root
			val p = parent(dir)?.takeIf { parent(it)?.let(::parent) != null } ?: throw e
			mkdir(p)
			NativeFs.mkdir(dir)
		}
	}

	override suspend fun delete(location: String) = withContext(Dispatchers.IO) {
		try {
			NativeFs.remove(location)
		} catch (_: FileNotFoundException) {
		}
	}

	override suspend fun rename(from: String, to: String) = withContext(Dispatchers.IO) { NativeFs.rename(from, to) }

	override suspend fun open(location: String, write: Boolean): VfsFile =
		withContext(Dispatchers.IO) { NativeFile(NativeFs.open(location, write)) }

	override fun <T> native(locations: List<String>, write: Boolean, block: (List<String>) -> T): T = block(locations)

	override fun child(dir: String, name: String) = "${dir.removeSuffix("/")}/${escape(name)}"

	override fun parent(location: String): String? {
		val p = pathStart(location)
		if (p >= location.length - 1) return null
		val i = location.removeSuffix("/").lastIndexOf('/')
		return location.substring(0, if (i == p) p + 1 else i)
	}

	override fun displayName(location: String): String {
		val p = pathStart(location)
		if (p < location.length - 1) return decode(location.removeSuffix("/").substringAfterLast('/'))
		val host = location.substring(location.indexOf("://") + 3, p)
		return if (host.lastIndexOf(':') > host.lastIndexOf(']')) host.substringBeforeLast(':') else host
	}

	override fun setCredentials(uri: String, server: VfsServer?) =
		server?.takeUnless { it.user.isBlank() && it.password.isBlank() && it.key.isBlank() }.let {
			NativeFs.setCredentials(uri, it?.user, it?.password, it?.key, it?.passphrase)
		}

	/** The index of the path ('/' after the authority) or the length if none. */
	private fun pathStart(location: String): Int {
		val i = location.indexOf('/', location.indexOf("://").let { if (it < 0) 0 else it + 3 })
		return if (i < 0) location.length else i
	}
}

private class NativeFile(private var handle: Long) : VfsFile {
	// Serializes native ops and close: the native handle shares one buffer and close deletes it.
	private val mutex = Mutex()
	private var running: Job? = null

	override suspend fun size() = call { NativeFs.size(it) }

	override suspend fun read(pos: Long, buf: ByteArray, off: Int, len: Int): Int {
		checkRange(buf, off, len)
		if (len == 0) return 0
		return call { NativeFs.read(it, pos, buf, off, len) }.takeIf { it != 0 } ?: -1
	}

	override suspend fun write(pos: Long, buf: ByteArray, off: Int, len: Int) {
		checkRange(buf, off, len)
		if (len != 0) call { NativeFs.write(it, pos, buf, off, len) }
	}

	override suspend fun close() {
		withContext(NonCancellable) {
			// A running op holds the mutex, so the handle is not deleted yet: abort it, e.g. a stuck SMB read.
			synchronized(this@NativeFile) { if (running != null) NativeFs.cancel(handle, true) }
			mutex.withLock {
				val h = handle.takeIf { it != 0L } ?: return@withLock
				handle = 0
				withContext(Dispatchers.IO) { NativeFs.close(h) }
			}
		}
	}

	/** Runs [op] on IO; cancelling the caller cancels the native call. */
	@OptIn(InternalCoroutinesApi::class) // invokeOnCompletion(onCancelling)
	private suspend fun <T> call(op: (Long) -> T): T =
		mutex.withLock {
			val h = handle.takeIf { it != 0L } ?: throw IOException("Closed")
			withContext(Dispatchers.IO) {
				NativeFs.cancel(h, false)
				val job = coroutineContext.job
				synchronized(this@NativeFile) { running = job }
				// The handler may still run after dispose(): the lock keeps it off a later op or a closed handle.
				val watch =
					job.invokeOnCompletion(onCancelling = true) {
						synchronized(this@NativeFile) { if (running === job) NativeFs.cancel(h, true) }
					}
				try {
					op(h)
				} finally {
					synchronized(this@NativeFile) { running = null }
					watch.dispose()
				}
			}
		}

	private fun checkRange(buf: ByteArray, off: Int, len: Int) {
		if (off < 0 || len < 0 ||
			len > buf.size - off
		) {
			throw IndexOutOfBoundsException("off=$off, len=$len, size=${buf.size}")
		}
	}
}

private const val HEX = "0123456789ABCDEF"

/** g_uri_escape_string(G_URI_RESERVED_CHARS_ALLOWED_IN_PATH_ELEMENT) keeps these. */
private fun Char.keep() = this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9' || this in "-._~!\$&'()*+,;=:@"

private fun escape(name: String): String {
	if (name.all { it.keep() }) return name
	val b = StringBuilder(name.length * 3)
	name.encodeToByteArray().forEach {
		val c = it.toInt() and 0xFF
		if (c < 0x80 && c.toChar().keep()) b.append(c.toChar()) else b.append('%').append(HEX[c shr 4]).append(HEX[c and 15])
	}
	return b.toString()
}

private fun decode(segment: String): String {
	if ('%' !in segment) return segment
	val src = segment.encodeToByteArray()
	val dst = ByteArray(src.size)
	var n = 0
	var i = 0
	while (i < src.size) {
		val hi = if (src[i] == '%'.code.toByte() && i + 2 < src.size) Character.digit(src[i + 1].toInt(), 16) else -1
		val lo = if (hi >= 0) Character.digit(src[i + 2].toInt(), 16) else -1
		if (lo >= 0) {
			dst[n++] = (hi shl 4 or lo).toByte()
			i += 3
		} else {
			dst[n++] = src[i++]
		}
	}
	return dst.decodeToString(0, n)
}
