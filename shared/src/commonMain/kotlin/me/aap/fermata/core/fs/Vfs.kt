package me.aap.fermata.core.fs

/**
 * An asynchronous file system. A location is a path of the platform file system (okio `Path.toString()`, SAF paths
 * included) or an absolute, percent-encoded URI `scheme://host[:port]/path` of a remote one, never with credentials:
 * [VfsServers] supplies them. Failures throw okio.IOException, missing files okio.FileNotFoundException.
 */
interface Vfs {
	/** URI scheme; empty for the platform file system. */
	val scheme: String

	/** Credentials a server of this file system accepts. */
	val auth: Set<VfsAuth>

	suspend fun list(dir: String): List<VfsEntry>

	/** Null if missing. */
	suspend fun stat(location: String): VfsEntry?

	suspend fun mkdirs(dir: String)

	/** A file or an empty directory; no-op if missing. */
	suspend fun delete(location: String)

	/** Replaces an existing [to]. */
	suspend fun rename(from: String, to: String)

	/** [write]: creates or truncates. */
	suspend fun open(location: String, write: Boolean = false): VfsFile

	/**
	 * Runs [block] with the [locations] as native code (GStreamer) opens them: a path, `fd://N` or a URI. [write] creates
	 * or truncates the files. Blocking: call off the main thread.
	 */
	fun <T> native(locations: List<String>, write: Boolean, block: (List<String>) -> T): T

	/** [name] unescaped; escaped as the native `Uri::str()` does. */
	fun child(dir: String, name: String): String

	/** Null at a root. */
	fun parent(location: String): String?

	/** For the UI: the decoded last segment (SAF names included), the host at a server root. */
	fun displayName(location: String): String

	/** Credentials of the [VfsServer.uri] server; null: anonymous. No-op for the platform file system. */
	fun setCredentials(uri: String, server: VfsServer?)

	companion object {
		/** The platform file system ([me.aap.fermata.core.platform.Platform.fileSystem]). */
		val local: Vfs get() = LocalVfs

		/** The remote file systems, empty without native code. */
		val remote: List<Vfs> by lazy { remoteVfs() }

		/** The file system of [location]: [local] unless it has the scheme of a [remote] one. */
		fun of(location: String): Vfs = location.substringBefore("://", "").takeIf { it.isNotEmpty() }?.let { s ->
			remote.firstOrNull { it.scheme.equals(s, ignoreCase = true) }
		}
			?: local
	}
}

/** Native (jniMain) file systems: one per registered native scheme. */
internal expect fun remoteVfs(): List<Vfs>

/** A saved server of a remote [Vfs]; [uri] `scheme://host[:port]` is the unique key. */
@kotlinx.serialization.Serializable
data class VfsServer(
	val uri: String,
	val user: String = "",
	val password: String = "",
	/** Private key, PEM text. */
	val key: String = "",
	val passphrase: String = ""
)

/** Positional I/O; not for concurrent use. Cancelling a suspended call cancels the native one. */
interface VfsFile {
	suspend fun size(): Long

	/** Up to [len] bytes at [pos]; -1 at EOF. */
	suspend fun read(pos: Long, buf: ByteArray, off: Int = 0, len: Int = buf.size - off): Int

	/** All [len] bytes at [pos]. */
	suspend fun write(pos: Long, buf: ByteArray, off: Int = 0, len: Int = buf.size - off)

	suspend fun close()
}

data class VfsEntry(
	val location: String,
	/** The raw segment: `child(dir, name) == location`. Shown with [Vfs.displayName]. */
	val name: String,
	val isDir: Boolean,
	val size: Long = 0,
	/** Ms since the epoch, 0 if unknown. */
	val mtime: Long = 0
)

enum class VfsAuth { Password, Key }

suspend fun Vfs.readBytes(location: String): ByteArray {
	val f = open(location)
	try {
		val out = okio.Buffer()
		val buf = ByteArray(65536)
		while (true) {
			val n = f.read(out.size, buf)
			if (n < 0) return out.readByteArray()
			out.write(buf, 0, n)
		}
	} finally {
		f.close()
	}
}

suspend fun Vfs.writeBytes(location: String, data: ByteArray) {
	val f = open(location, write = true)
	try {
		f.write(0, data)
	} finally {
		f.close()
	}
}
