package me.aap.fermata.auto.install.adb

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket

class AdbAuthException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** Minimal ADB host-side client for `_adb-tls-connect._tcp`. Not thread-safe. */
class AdbClient(private val host: String, private val port: Int, private val key: AdbKey) : Closeable {
	private class Message(val command: Int, val arg0: Int, val arg1: Int, val data: ByteArray)

	private var socket: Socket? = null
	private lateinit var input: DataInputStream
	private lateinit var output: OutputStream
	private var lastId = 0

	fun connect(timeoutMs: Int = 10_000) {
		val plain = Socket().also { socket = it }
		plain.connect(InetSocketAddress(host, port), timeoutMs)
		plain.soTimeout = timeoutMs
		// Unbuffered, so that no TLS bytes are consumed before the switch.
		input = DataInputStream(plain.inputStream)
		output = plain.outputStream
		send(A_CNXN, A_VERSION, MAX_PAYLOAD, "host::\u0000".toByteArray())
		var msg = read()
		if (msg.command == A_STLS) {
			send(A_STLS, A_STLS_VERSION, 0)
			msg = try {
				val ssl = key.createSslContext().socketFactory.createSocket(plain, host, port, true) as SSLSocket
				socket = ssl
				AdbKey.configureTls13(ssl)
				ssl.startHandshake()
				input = DataInputStream(ssl.inputStream)
				output = ssl.outputStream
				// With TLS 1.3 the client handshake completes before adbd checks the certificate.
				read()
			} catch (e: IOException) {
				if (e is SSLException || e is EOFException) throw AdbAuthException("Key rejected, pairing required", e)
				throw e
			}
		}
		when (msg.command) {
			A_CNXN -> {}
			A_AUTH -> throw AdbAuthException("Key rejected, pairing required")
			else -> throw IOException("Unexpected message: 0x${msg.command.toString(16)}")
		}
	}

	/** Runs [command] via `shell:` and returns its output, truncated to [maxOutputBytes]. */
	fun shell(command: String, timeoutMs: Int = 60_000, maxOutputBytes: Int = 65_536): String {
		val s = checkNotNull(socket) { "Not connected" }
		val localId = ++lastId
		val deadline = System.nanoTime() + timeoutMs * 1_000_000L
		val out = ByteArrayOutputStream()
		var remoteId = 0 // ADB stream ids are never 0.
		send(A_OPEN, localId, 0, "shell:$command\u0000".toByteArray())

		while (true) {
			val left = (deadline - System.nanoTime()) / 1_000_000
			if (left <= 0) throw SocketTimeoutException("Shell command timed out")
			s.soTimeout = left.toInt()
			val msg = read()
			if (msg.arg1 != localId) continue
			when (msg.command) {
				A_OKAY -> remoteId = msg.arg0

				A_WRTE -> {
					out.write(msg.data, 0, minOf(msg.data.size, maxOutputBytes - out.size()))
					send(A_OKAY, localId, remoteId)
				}

				A_CLSE -> {
					if (remoteId == 0) throw IOException("Shell service rejected")
					send(A_CLSE, localId, remoteId)
					return out.toByteArray().decodeToString()
				}
			}
		}
	}

	override fun close() {
		try {
			socket?.close()
		} catch (_: Exception) {}
		socket = null
	}

	private fun send(command: Int, arg0: Int, arg1: Int, data: ByteArray = ByteArray(0)) = output.write(
		ByteBuffer.allocate(24 + data.size).order(ByteOrder.LITTLE_ENDIAN)
			.putInt(command).putInt(arg0).putInt(arg1).putInt(data.size)
			.putInt(data.sumOf { it.toInt() and 0xff }).putInt(command.inv()).put(data).array()
	)

	private fun read(): Message {
		val h = ByteBuffer.wrap(ByteArray(24).also(input::readFully)).order(ByteOrder.LITTLE_ENDIAN)
		val command = h.int
		val arg0 = h.int
		val arg1 = h.int
		val size = h.int
		if (h.getInt(20) != command.inv() || size !in 0..MAX_PAYLOAD) {
			throw IOException("Invalid message: command=0x${command.toString(16)}, size=$size")
		}
		return Message(command, arg0, arg1, ByteArray(size).also(input::readFully))
	}

	companion object {
		const val A_CNXN = 0x4e584e43
		const val A_STLS = 0x534c5453
		const val A_OPEN = 0x4e45504f
		const val A_OKAY = 0x59414b4f
		const val A_WRTE = 0x45545257
		const val A_CLSE = 0x45534c43
		const val A_AUTH = 0x48545541
		const val A_VERSION = 0x01000001
		const val A_STLS_VERSION = 0x01000000
		const val MAX_PAYLOAD = 1024 * 1024
	}
}
