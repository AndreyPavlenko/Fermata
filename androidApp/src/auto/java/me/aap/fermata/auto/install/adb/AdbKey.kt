package me.aap.fermata.auto.install.adb

import android.annotation.SuppressLint
import android.content.Context
import androidx.core.content.edit
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.Principal
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509ExtendedTrustManager

private const val KEY_FILE = "adb_key.pk8"
private const val CERT_FILE = "adb_cert.der"
private const val PAIRED = "paired"
private const val ALIAS = "adb"

/** ADB client identity: the RSA key adbd authorizes and the self-signed certificate presented over TLS. */
class AdbKey(val privateKey: RSAPrivateKey, val certificate: X509Certificate) {

	/** The `adb_auth` public key format: base64 of the AOSP `RSAPublicKey` struct, a name and a NUL. */
	fun adbPublicKey(name: String = "fermata@android"): ByteArray {
		val key = certificate.publicKey as RSAPublicKey
		val n = key.modulus
		val r32 = BigInteger.ONE.shiftLeft(32)
		val struct = ByteBuffer.allocate(524).order(ByteOrder.LITTLE_ENDIAN)
			.putInt(64)
			.putInt(n.modInverse(r32).negate().mod(r32).toInt())
			.put(n.toLe(256))
			.put(BigInteger.ONE.shiftLeft(4096).mod(n).toLe(256))
			.putInt(key.publicExponent.toInt())
		return (Base64.getEncoder().encodeToString(struct.array()) + " $name\u0000").toByteArray()
	}

	fun createSslContext(): SSLContext = SSLContext.getInstance("TLSv1.3").apply {
		init(arrayOf(keyManager), arrayOf(TrustAll), null)
	}

	private val keyManager = object : X509ExtendedKeyManager() {
		override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = ALIAS

		override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?) = ALIAS
		override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(ALIAS)
		override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(ALIAS)
		override fun getCertificateChain(alias: String?) = arrayOf(certificate)
		override fun getPrivateKey(alias: String?) = privateKey
	}

	// adbd's certificate is self-signed and AOSP adb does not verify it either: pairing is authenticated by SPAKE2.
	@SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
	private object TrustAll : X509ExtendedTrustManager() {
		override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
		override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {}
		override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {}
		override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
		override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {}
		override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {}
		override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
	}

	companion object {
		private val OWNER_ONLY = PosixFilePermissions.asFileAttribute(
			setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
		)

		fun generate(): AdbKey {
			val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.genKeyPair()
			val sigAlg = der(0x30, byteArrayOf(6, 9, 42, -122, 72, -122, -9, 13, 1, 1, 11), byteArrayOf(5, 0))
			val name = der(0x30, der(0x31, der(0x30, byteArrayOf(6, 3, 85, 4, 3), der(0x0c, "Fermata".toByteArray()))))
			val tbs = der(
				0x30,
				der(0xa0, byteArrayOf(2, 1, 2)), // v3
				der(0x02, BigInteger.valueOf(System.currentTimeMillis()).toByteArray()),
				sigAlg,
				name,
				// RFC 5280: UTCTime up to 2049, GeneralizedTime from 2050.
				der(0x30, der(0x17, "200101000000Z".toByteArray()), der(0x18, "20500101000000Z".toByteArray())),
				name,
				pair.public.encoded
			)
			val sig = Signature.getInstance("SHA256withRSA").run {
				initSign(pair.private)
				update(tbs)
				sign()
			}
			val cert = der(0x30, tbs, sigAlg, der(0x03, byteArrayOf(0), sig))
			return AdbKey(pair.private as RSAPrivateKey, parseCert(cert))
		}

		/** Loads the persisted key, creating a new (unpaired) one if missing or corrupt. */
		@Synchronized
		fun loadOrCreate(context: Context): AdbKey {
			val keyFile = File(context.noBackupFilesDir, KEY_FILE)
			val certFile = File(context.noBackupFilesDir, CERT_FILE)
			try {
				val key = KeyFactory.getInstance("RSA")
					.generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes())) as RSAPrivateKey
				val cert = parseCert(certFile.readBytes())
				// The files are replaced one by one, so a crash may leave a mismatching pair.
				if ((cert.publicKey as RSAPublicKey).modulus == key.modulus) return AdbKey(key, cert)
			} catch (_: Exception) {}
			return generate().also {
				setPaired(context, false)
				write(certFile, it.certificate.encoded)
				write(keyFile, it.privateKey.encoded)
			}
		}

		fun isPaired(context: Context): Boolean = prefs(context).getBoolean(PAIRED, false)

		fun setPaired(context: Context, paired: Boolean) = prefs(context).edit { putBoolean(PAIRED, paired) }

		fun configureTls13(socket: SSLSocket) {
			socket.enabledProtocols = arrayOf("TLSv1.3")
		}

		private fun prefs(context: Context) = context.getSharedPreferences("adb", Context.MODE_PRIVATE)

		private fun parseCert(der: ByteArray) =
			CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream()) as X509Certificate

		private fun write(file: File, data: ByteArray) {
			val tmp = File(file.path + ".tmp").toPath()
			Files.deleteIfExists(tmp)
			Files.createFile(tmp, OWNER_ONLY)
			Files.write(tmp, data, StandardOpenOption.SYNC)
			Files.move(tmp, file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
		}

		/** Minimal DER TLV encoder. */
		private fun der(tag: Int, vararg content: ByteArray): ByteArray {
			val len = content.sumOf { it.size }
			val out = ByteArrayOutputStream(len + 6)
			out.write(tag)
			if (len < 0x80) {
				out.write(len)
			} else {
				val n = (32 - Integer.numberOfLeadingZeros(len) + 7) / 8
				out.write(0x80 or n)
				for (i in n - 1 downTo 0) out.write(len ushr (8 * i))
			}
			content.forEach(out::write)
			return out.toByteArray()
		}
	}
}
