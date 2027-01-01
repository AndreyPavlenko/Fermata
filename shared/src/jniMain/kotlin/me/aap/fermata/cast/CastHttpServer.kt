package me.aap.fermata.cast

import java.io.Closeable
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread
import me.aap.fermata.core.util.Log

/**
 * Serves the receiver at `http://<address>:<port>/<token>/...`, GET/HEAD only: HLS files under [root] and
 * explicitly [share]d files at `<token>/<id>`. Nothing else is reachable; the random token keeps other LAN
 * hosts out and, when [peer] is set, only that host may connect.
 */
internal class CastHttpServer(address: InetAddress, private val root: File, private val peer: InetAddress? = null) :
	Closeable {
	private class Shared(val file: File, val type: String, val close: () -> Unit)

	private val server = ServerSocket(0, 16, address)
	private val token = UUID.randomUUID().toString()
	private val shared = ConcurrentHashMap<String, Shared>()
	val baseUrl = "http://${address.hostAddress!!.let { if (':' in it) "[$it]" else it }}:${server.localPort}/$token/"

	init {
		thread(isDaemon = true, name = "Cast HTTP") {
			while (!server.isClosed) {
				val socket =
					try {
						server.accept()
					} catch (_: Exception) {
						break
					}
				if (peer != null && socket.inetAddress != peer) {
					Log.w { "Cast HTTP: rejected ${socket.inetAddress}" }
					socket.close()
					continue
				}
				thread(isDaemon = true, name = "Cast HTTP client") { socket.use(::serve) }
			}
		}
	}

	/** URL of [file] served as [type] until [unshareAll]; [close] runs then. */
	fun share(file: File, type: String, close: () -> Unit = {}): String {
		val id = UUID.randomUUID().toString()
		shared[id] = Shared(file, type, close)
		return "$baseUrl$id"
	}

	fun unshareAll() = shared.keys.forEach { id -> shared.remove(id)?.let { val _ = runCatching(it.close) } }

	private fun serve(socket: Socket) = runCatching {
		socket.soTimeout = 30_000
		val input = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
		val out = socket.getOutputStream().buffered()
		while (true) {
			val parts = (input.readLine() ?: break).split(' ')
			if (parts.size < 2) break
			val method = parts[0]
			val path = parts[1]
			val http10 = parts.getOrNull(2) == "HTTP/1.0"
			var range: String? = null
			var connection: String? = null
			while (true) {
				val line = input.readLine()
				if (line.isNullOrEmpty()) break
				when {
					line.startsWith("range:", ignoreCase = true) -> range = line.substring(6).trim()
					line.startsWith("connection:", ignoreCase = true) -> connection = line.substring(11).trim()
				}
			}
			val keepAlive =
				if (http10) {
					connection.equals("keep-alive", ignoreCase = true)
				} else {
					!connection.equals("close", ignoreCase = true)
				}

			fun head(status: String, type: String? = null, len: Long = 0, extra: String = "") = out.write(
				buildString {
					append("HTTP/1.1 $status\r\nAccess-Control-Allow-Origin: *\r\nAccess-Control-Allow-Headers: *\r\n")
					append(if (keepAlive) "Connection: keep-alive\r\nKeep-Alive: timeout=30\r\n" else "Connection: close\r\n")
					append("Content-Length: $len\r\n$extra")
					if (type != null) append("Content-Type: $type\r\nCache-Control: no-cache\r\n")
					append("\r\n")
				}.toByteArray(Charsets.ISO_8859_1)
			)

			val s = sharedFor(path)
			when {
				method == "OPTIONS" -> {
					head("204 No Content")
				}

				method != "GET" && method != "HEAD" -> {
					head("405 Method Not Allowed")
				}

				s != null -> {
					RandomAccessFile(s.file, "r").use { f ->
						val size = f.length()
						val r = range?.let { byteRange(it, size) }
						when {
							r == null && range != null -> {
								head("416 Range Not Satisfiable", extra = "Content-Range: bytes */$size\r\n")
							}

							r == null -> {
								head("200 OK", s.type, size, "Accept-Ranges: bytes\r\n")
								if (method == "GET") f.copy(0, size, out)
							}

							else -> {
								val len = r.last - r.first + 1
								head(
									"206 Partial Content",
									s.type,
									len,
									"Accept-Ranges: bytes\r\nContent-Range: bytes ${r.first}-${r.last}/$size\r\n"
								)
								if (method == "GET") f.copy(r.first, len, out)
							}
						}
					}
				}

				else -> {
					val file = resolve(path)?.takeIf(File::isFile)
					when {
						file == null -> {
							Log.w { "Cast HTTP: not found $path" }
							head("404 Not Found")
						}

						file.extension == "m3u8" -> {
							val bytes = readPlaylist(file)
							if (bytes == null) {
								head("404 Not Found")
							} else {
								head("200 OK", contentType(file), bytes.size.toLong())
								if (method == "GET") out.write(bytes)
							}
						}

						else -> {
							RandomAccessFile(file, "r").use { f ->
								val size = f.length()
								head("200 OK", contentType(file), size)
								if (method == "GET") f.copy(0, size, out)
							}
						}
					}
				}
			}
			out.flush()
			if (!keepAlive) break
		}
	}.onFailure { Log.d { "Cast HTTP: $it" } }

	// hlscmafsink rewrites playlist.m3u8 in place; brief retry avoids serving a truncated write.
	private fun readPlaylist(file: File): ByteArray? {
		repeat(4) { attempt ->
			val bytes = runCatching(file::readBytes).getOrNull() ?: return null
			if (bytes.size >= 7 && String(bytes, 0, 7, Charsets.ISO_8859_1) == "#EXTM3U") return bytes
			if (attempt < 3) Thread.sleep(15)
		}
		return null
	}

	/** The request path below the token root, null without the token. */
	private fun relative(path: String) =
		path.substringBefore('?').let { p -> p.removePrefix("/$token/").takeIf { it.length != p.length } }

	private fun sharedFor(path: String) = relative(path)?.let(shared::get)

	/** HLS file for a request path, or null when outside the token root. */
	fun resolve(path: String): File? {
		val rel = relative(path)?.takeIf { ".." !in it } ?: return null
		return File(root, rel).canonicalFile.takeIf { it.path.startsWith(root.canonicalPath + File.separator) }
	}

	override fun close() {
		server.close()
		unshareAll()
	}

	private fun contentType(f: File) = when (f.extension) {
		"m3u8" -> "application/vnd.apple.mpegurl"

		// Sidecars and HLS subtitle renditions; every response allows any origin (CORS).
		"vtt" -> "text/vtt; charset=utf-8"

		"jpg" -> "image/jpeg"

		"png" -> "image/png"

		else -> if (f.parentFile?.name == "audio") "audio/mp4" else "video/mp4"
	}

	companion object {
		/** Single `bytes=` range within [size], null if unsatisfiable or malformed. */
		fun byteRange(spec: String, size: Long): LongRange? {
			val (a, b) = Regex("bytes=(\\d*)-(\\d*)").matchEntire(spec)?.destructured ?: return null
			val r =
				when {
					a.isNotEmpty() -> a.toLong()..(b.toLongOrNull()?.coerceAtMost(size - 1) ?: (size - 1))
					b.isNotEmpty() -> (size - b.toLong()).coerceAtLeast(0)..<size
					else -> return null
				}
			return r.takeIf { !it.isEmpty() && it.first < size }
		}

		private fun RandomAccessFile.copy(from: Long, len: Long, out: OutputStream) {
			seek(from)
			val buf = ByteArray(64 * 1024)
			var left = len
			while (left > 0) {
				val n = read(buf, 0, minOf(left, buf.size.toLong()).toInt())
				if (n < 0) break
				out.write(buf, 0, n)
				left -= n
			}
		}
	}
}
