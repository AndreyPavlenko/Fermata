package me.aap.fermata.auto.install

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import me.aap.fermata.auto.install.adb.AdbAuthException
import me.aap.fermata.auto.install.adb.AdbClient
import me.aap.fermata.auto.install.adb.AdbClient.Companion.A_AUTH
import me.aap.fermata.auto.install.adb.AdbClient.Companion.A_CLSE
import me.aap.fermata.auto.install.adb.AdbClient.Companion.A_CNXN
import me.aap.fermata.auto.install.adb.AdbClient.Companion.A_OKAY
import me.aap.fermata.auto.install.adb.AdbClient.Companion.A_OPEN
import me.aap.fermata.auto.install.adb.AdbClient.Companion.A_STLS
import me.aap.fermata.auto.install.adb.AdbClient.Companion.A_STLS_VERSION
import me.aap.fermata.auto.install.adb.AdbClient.Companion.A_VERSION
import me.aap.fermata.auto.install.adb.AdbClient.Companion.A_WRTE
import me.aap.fermata.auto.install.adb.AdbClient.Companion.MAX_PAYLOAD
import me.aap.fermata.auto.install.adb.AdbKey
import me.aap.fermata.auto.install.adb.AdbPairingClient
import me.aap.fermata.auto.install.adb.AdbPairingException
import me.aap.fermata.auto.install.adb.Role
import me.aap.fermata.auto.install.adb.Spake2
import me.aap.fermata.auto.install.adb.pairingKey

class AdbProtocolTest {
	private val loopback = InetAddress.getLoopbackAddress()
	private val material = ByteArray(64) { it.toByte() }

	private class Msg(val command: Int, val arg0: Int, val arg1: Int, val data: ByteArray)

	private enum class Mode { OK, AUTH, TLS_REJECT }

	@Test
	fun pairingKeyKat() {
		// Python: hmac(hmac(bytes(32), bytes(range(64))), b"adb pairing_auth aes-128-gcm key\x01")[:16]
		assertEquals("5e234c26fa41fb42e5d493b262c0def1", pairingKey(material).encoded.toHexString())
	}

	@Test
	fun pairing() {
		val (port, bob) = pairingServer("123456")
		pairingClient(port, "123456").pair()
		val info = bob.get(10, TimeUnit.SECONDS)!!
		val pub = clientKey.adbPublicKey()
		assertEquals(8192, info.size)
		assertEquals(0, info[0].toInt())
		assertContentEquals(pub, info.copyOfRange(1, 1 + pub.size))
		assertTrue(info.drop(1 + pub.size).all { it.toInt() == 0 })
	}

	@Test
	fun pairingWrongCode() {
		val (port, bob) = pairingServer("123456")
		assertFailsWith<AdbPairingException> { pairingClient(port, "654321").pair() }
		assertNull(bob.get(10, TimeUnit.SECONDS))
	}

	@Test
	fun shell() {
		val (port, server) = adbServer(Mode.OK)
		AdbClient(loopback.hostAddress!!, port, clientKey).use {
			it.connect()
			assertEquals("hi\n", it.shell("echo hi"))
		}
		server.get(10, TimeUnit.SECONDS)
	}

	@Test
	fun authRejected() = listOf(Mode.AUTH, Mode.TLS_REJECT).forEach { mode ->
		val (port, server) = adbServer(mode)
		AdbClient(loopback.hostAddress!!, port, clientKey).use {
			assertFailsWith<AdbAuthException> { it.connect() }
		}
		server.get(10, TimeUnit.SECONDS)
	}

	private fun pairingClient(port: Int, code: String) = AdbPairingClient(loopback.hostAddress!!, port, code, clientKey) {
		assertEquals("TLSv1.3", it.session.protocol)
		material
	}

	/** Plays adbd: returns the client's decrypted PeerInfo or null if it fails to decrypt. */
	private fun pairingServer(code: String): Pair<Int, FutureTask<ByteArray?>> {
		val ss = serverKey.createSslContext().serverSocketFactory.createServerSocket(0, 1, loopback) as SSLServerSocket
		ss.enabledProtocols = arrayOf("TLSv1.3")
		ss.needClientAuth = true
		return ss.localPort to serve(ss) { socket ->
			val input = DataInputStream(socket.inputStream)
			val output = DataOutputStream(socket.outputStream)
			fun receive(type: Int): ByteArray {
				assertEquals(1, input.readByte().toInt())
				assertEquals(type, input.readByte().toInt())
				return ByteArray(input.readInt()).also(input::readFully)
			}

			fun send(type: Int, data: ByteArray) {
				output.writeByte(1)
				output.writeByte(type)
				output.writeInt(data.size)
				output.write(data)
			}

			val spake = Spake2(
				Role.BOB,
				"adb pair server\u0000".toByteArray(),
				"adb pair client\u0000".toByteArray(),
				code.toByteArray() + material
			)
			val aliceMsg = receive(0)
			send(0, spake.generateMsg())
			val key = pairingKey(spake.processMsg(aliceMsg))
			val gcm = GCMParameterSpec(128, ByteArray(12))
			val cipher = Cipher.getInstance("AES/GCM/NoPadding")
			cipher.init(Cipher.ENCRYPT_MODE, key, gcm)
			send(1, cipher.doFinal(ByteArray(8192).also { it[0] = 1 }))
			cipher.init(Cipher.DECRYPT_MODE, key, gcm)
			try {
				cipher.doFinal(receive(1))
			} catch (_: AEADBadTagException) {
				null
			}
		}
	}

	private fun adbServer(mode: Mode): Pair<Int, FutureTask<Unit>> {
		val ss = ServerSocket(0, 1, loopback)
		return ss.localPort to serve(ss) { plain ->
			var input: InputStream = plain.inputStream
			var output = plain.outputStream
			input.readMsg().run {
				assertEquals(A_CNXN, command)
				assertEquals(A_VERSION, arg0)
				assertEquals(MAX_PAYLOAD, arg1)
				assertEquals("host::\u0000", data.decodeToString())
			}
			if (mode == Mode.AUTH) {
				output.writeMsg(A_AUTH, 1, 0, ByteArray(20))
				return@serve
			}
			output.writeMsg(A_STLS, A_STLS_VERSION, 0)
			assertEquals(A_STLS, input.readMsg().command)
			val ssl = serverKey.createSslContext().socketFactory
				.createSocket(plain, plain.inetAddress.hostAddress, plain.port, true) as SSLSocket
			ssl.useClientMode = false
			ssl.needClientAuth = true
			AdbKey.configureTls13(ssl)
			ssl.startHandshake()
			assertContentEquals(clientKey.certificate.encoded, ssl.session.peerCertificates[0].encoded)
			if (mode == Mode.TLS_REJECT) return@serve ssl.close()
			input = ssl.inputStream
			output = ssl.outputStream
			output.writeMsg(A_CNXN, A_VERSION, MAX_PAYLOAD, "device::\u0000".toByteArray())
			val open = input.readMsg()
			assertEquals(A_OPEN, open.command)
			assertEquals(0, open.arg1)
			assertEquals("shell:echo hi\u0000", open.data.decodeToString())
			val local = open.arg0
			output.writeMsg(A_OKAY, 7, local)
			output.writeMsg(A_WRTE, 7, local, "hi\n".toByteArray())
			input.readMsg().run { assertEquals(listOf(A_OKAY, local, 7), listOf(command, arg0, arg1)) }
			output.writeMsg(A_CLSE, 7, local)
			input.readMsg().run { assertEquals(listOf(A_CLSE, local, 7), listOf(command, arg0, arg1)) }
		}
	}

	private fun <T> serve(ss: ServerSocket, body: (Socket) -> T) = FutureTask {
		ss.use {
			it.accept().use { s ->
				s.soTimeout = 10_000
				body(s)
			}
		}
	}.also { Thread(it).start() }

	private fun InputStream.readMsg(): Msg {
		val input = DataInputStream(this)
		val h = ByteBuffer.wrap(ByteArray(24).also(input::readFully)).order(ByteOrder.LITTLE_ENDIAN)
		val msg = Msg(h.int, h.int, h.int, ByteArray(h.int))
		val checksum = h.int
		assertEquals(msg.command.inv(), h.int)
		input.readFully(msg.data)
		assertEquals(msg.data.sumOf { it.toInt() and 0xff }, checksum)
		return msg
	}

	private fun OutputStream.writeMsg(command: Int, arg0: Int, arg1: Int, data: ByteArray = ByteArray(0)) = write(
		ByteBuffer.allocate(24 + data.size).order(ByteOrder.LITTLE_ENDIAN)
			.putInt(command).putInt(arg0).putInt(arg1).putInt(data.size).putInt(0).putInt(command.inv())
			.put(data).array()
	)

	companion object {
		private val clientKey = AdbKey.generate()
		private val serverKey = AdbKey.generate()
	}
}
