package me.aap.fermata.core.fs

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import me.aap.fermata.core.platform.getPlatform
import okio.BufferedSink
import okio.BufferedSource
import okio.EOFException
import okio.FileHandle
import okio.FileMetadata
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath
import okio.buffer

internal object LocalVfs : Vfs {
	override val scheme = ""
	override val auth = emptySet<VfsAuth>()

	private val fs get() = getPlatform().fileSystem

	private suspend fun <T> io(block: () -> T) = withContext(Dispatchers.IO) { block() }

	/** Runs even if cancelled: releases fds and flushes sinks. */
	private suspend fun <T> closing(block: () -> T) = withContext(NonCancellable + Dispatchers.IO) { block() }

	private fun Path.isSaf() = toString().startsWith("/saf_")

	private fun entry(p: Path, m: FileMetadata) =
		VfsEntry(p.toString(), p.name, m.isDirectory, m.size ?: 0, m.lastModifiedAtMillis ?: 0)

	override suspend fun list(dir: String) = io {
		val fs = fs
		fs.list(dir.toPath()).map { p ->
			if (p.isSaf()) {
				VfsEntry(p.toString(), p.name, p.name.substringBefore(':').endsWith('d'))
			} else {
				runCatching { fs.metadataOrNull(p) }.getOrNull()?.let { entry(p, it) } ?: VfsEntry(p.toString(), p.name, false)
			}
		}
	}

	override suspend fun stat(location: String) = io {
		val p = location.toPath()
		fs.metadataOrNull(p)?.let { if (p.isSaf()) VfsEntry(location, p.name, it.isDirectory) else entry(p, it) }
	}

	override suspend fun mkdirs(dir: String) = io {
		val p = dir.toPath()
		// A saved smb://... location ends up here in a build without SMB.
		if (!p.isAbsolute) throw IOException("Unsupported location: $dir")
		fs.createDirectories(p)
	}

	override suspend fun delete(location: String) = io { fs.delete(location.toPath(), mustExist = false) }

	override suspend fun rename(from: String, to: String) = io { fs.atomicMove(from.toPath(), to.toPath()) }

	override suspend fun open(location: String, write: Boolean): VfsFile = io {
		val p = location.toPath()
		val fs = fs
		try {
			Handle(
				if (write) {
					fs.openReadWrite(p).also {
						try {
							it.resize(0)
						} catch (e: Throwable) {
							it.close()
							throw e
						}
					}
				} else {
					fs.openReadOnly(p)
				}
			)
		} catch (e: IOException) {
			// SAF: no random access.
			if (!p.isSaf()) throw e
			if (write) Sink(fs.sink(p).buffer()) else Source(p)
		}
	}

	override fun <T> native(locations: List<String>, write: Boolean, block: (List<String>) -> T) =
		getPlatform().nativeFiles(locations.map { it.toPath() }, write, block)

	override fun child(dir: String, name: String) = (dir.toPath() / name).toString()

	override fun parent(location: String) = location.toPath().parent?.toString()

	override fun displayName(location: String) = getPlatform().displayName(location.toPath())

	override fun setCredentials(uri: String, server: VfsServer?) = Unit

	private class Handle(private val h: FileHandle) : VfsFile {
		override suspend fun size() = io { h.size() }

		override suspend fun read(pos: Long, buf: ByteArray, off: Int, len: Int) = io { h.read(pos, buf, off, len) }

		override suspend fun write(pos: Long, buf: ByteArray, off: Int, len: Int) = io { h.write(pos, buf, off, len) }

		override suspend fun close() = closing { h.close() }
	}

	/** Sequential reads: forward seeks skip, backward ones reopen. */
	private class Source(private val p: Path) : VfsFile {
		private var src: BufferedSource? = null
		private var cur = 0L

		override suspend fun size() = io { fs.metadata(p).size ?: throw IOException("Unknown size: $p") }

		override suspend fun read(pos: Long, buf: ByteArray, off: Int, len: Int) = io {
			var s = src
			if (s == null || pos < cur) {
				s?.close()
				s = fs.source(p).buffer()
				src = s
				cur = 0
			}
			if (pos > cur) {
				try {
					s.skip(pos - cur)
				} catch (_: EOFException) {
					s.close()
					src = null
					return@io -1
				}
				cur = pos
			}
			s.read(buf, off, len).also { if (it > 0) cur += it }
		}

		override suspend fun write(pos: Long, buf: ByteArray, off: Int, len: Int) = throw IOException("Read only: $p")

		override suspend fun close() = closing { src?.close() ?: Unit }
	}

	/** Sequential writes: each at the end of the written bytes. */
	private class Sink(private val s: BufferedSink) : VfsFile {
		private var size = 0L

		override suspend fun size() = size

		override suspend fun read(pos: Long, buf: ByteArray, off: Int, len: Int) = throw IOException("Write only")

		override suspend fun write(pos: Long, buf: ByteArray, off: Int, len: Int) {
			if (pos != size) throw IOException("Sequential write expected at $size, got $pos")
			io { s.write(buf, off, len) }
			size += len
		}

		override suspend fun close() = closing { s.close() }
	}
}
