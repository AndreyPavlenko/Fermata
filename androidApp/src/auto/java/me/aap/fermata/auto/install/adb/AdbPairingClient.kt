package me.aap.fermata.auto.install.adb

import android.net.ssl.SSLSockets
import androidx.annotation.RequiresApi
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLSocket

private const val EXPORT_LABEL = "adb-label\u0000"
private const val EXPORT_SIZE = 64
private const val VERSION = 1
private const val SPAKE2_MSG = 0
private const val PEER_INFO = 1
private const val MAX_PAYLOAD = 16384
private const val PEER_INFO_SIZE = 8192
private const val ADB_RSA_PUB_KEY: Byte = 0

class AdbPairingException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** Wireless debugging pairing (`_adb-tls-pairing._tcp`), the client side of AOSP `pairing_connection.cpp`. */
@RequiresApi(34)
class AdbPairingClient(
	private val host: String,
	private val port: Int,
	private val pairingCode: String,
	private val key: AdbKey,
	private val exportKeyingMaterial: (SSLSocket) -> ByteArray = ::defaultExportKeyingMaterial
) {
	fun pair(timeoutMs: Int = 10_000) {
		(key.createSslContext().socketFactory.createSocket() as SSLSocket).use { socket ->
			socket.connect(InetSocketAddress(host, port), timeoutMs)
			socket.soTimeout = timeoutMs
			AdbKey.configureTls13(socket)
			socket.startHandshake()
			// Binds SPAKE2 to this TLS session, so a TLS MITM ends up with a different key.
			val password = pairingCode.toByteArray() + exportKeyingMaterial(socket)
			val spake =
				Spake2(Role.ALICE, "adb pair client\u0000".toByteArray(), "adb pair server\u0000".toByteArray(), password)
			val input = DataInputStream(socket.inputStream)
			val output = socket.outputStream

			fun send(type: Int, payload: ByteArray) = output.write(
				ByteBuffer.allocate(6 + payload.size).put(VERSION.toByte()).put(type.toByte())
					.putInt(payload.size).put(payload).array()
			)

			fun receive(type: Int): ByteArray {
				val version = input.readUnsignedByte()
				val t = input.readUnsignedByte()
				val size = input.readInt()
				if (version != VERSION || t != type || size !in 0..MAX_PAYLOAD) {
					throw AdbPairingException("Invalid packet: version=$version, type=$t, size=$size")
				}
				return ByteArray(size).also(input::readFully)
			}

			send(SPAKE2_MSG, spake.generateMsg())
			val aesKey = try {
				pairingKey(spake.processMsg(receive(SPAKE2_MSG)))
			} catch (e: IllegalArgumentException) {
				throw AdbPairingException("Invalid SPAKE2 message", e)
			}
			val info = ByteArray(PEER_INFO_SIZE).also {
				it[0] = ADB_RSA_PUB_KEY
				key.adbPublicKey().copyInto(it, 1)
			}
			// Each side sends a single message, so both nonces are sequence number 0.
			val gcm = GCMParameterSpec(128, ByteArray(12))
			send(
				PEER_INFO,
				Cipher.getInstance("AES/GCM/NoPadding").run {
					init(Cipher.ENCRYPT_MODE, aesKey, gcm)
					doFinal(info)
				}
			)
			val peer = try {
				Cipher.getInstance("AES/GCM/NoPadding").run {
					init(Cipher.DECRYPT_MODE, aesKey, gcm)
					doFinal(receive(PEER_INFO))
				}
			} catch (e: AEADBadTagException) {
				throw AdbPairingException("Wrong pairing code", e)
			} catch (e: EOFException) {
				throw AdbPairingException("Wrong pairing code", e)
			}
			if (peer.size != PEER_INFO_SIZE) throw AdbPairingException("Invalid peer info size: ${peer.size}")
		}
	}
}

/** HKDF-SHA256 (RFC 5869) with an empty salt, as AOSP `Aes128Gcm` derives its key from the SPAKE2 key. */
internal fun pairingKey(spakeKey: ByteArray): SecretKeySpec {
	val mac = Mac.getInstance("HmacSHA256")
	mac.init(SecretKeySpec(ByteArray(32), "HmacSHA256"))
	mac.init(SecretKeySpec(mac.doFinal(spakeKey), "HmacSHA256"))
	mac.update("adb pairing_auth aes-128-gcm key".toByteArray())
	mac.update(1)
	return SecretKeySpec(mac.doFinal(), 0, 16, "AES")
}

@RequiresApi(34)
private fun defaultExportKeyingMaterial(socket: SSLSocket): ByteArray =
	runCatching { SSLSockets.exportKeyingMaterial(socket, EXPORT_LABEL, null, EXPORT_SIZE) }
		.getOrElse { throw AdbPairingException("Failed to export keying material", it) }
		?.takeIf { it.size == EXPORT_SIZE } ?: throw AdbPairingException("Failed to export keying material")
