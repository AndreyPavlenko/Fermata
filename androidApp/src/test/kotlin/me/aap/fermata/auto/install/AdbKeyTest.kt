package me.aap.fermata.auto.install

import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import me.aap.fermata.auto.install.adb.AdbKey
import me.aap.fermata.auto.install.adb.leInt

class AdbKeyTest {
	private val key = AdbKey.generate()

	@Test
	fun certificate() {
		val cert = CertificateFactory.getInstance("X.509")
			.generateCertificate(key.certificate.encoded.inputStream()) as X509Certificate
		cert.verify(cert.publicKey)
		cert.checkValidity()
		assertEquals(3, cert.version)
		assertEquals("CN=Fermata", cert.subjectX500Principal.name)
		assertEquals((cert.publicKey as RSAPublicKey).modulus, key.privateKey.modulus)
	}

	@Test
	fun adbPublicKey() {
		val str = key.adbPublicKey().decodeToString()
		assertTrue(str.endsWith(" fermata@android\u0000"))
		val raw = Base64.getDecoder().decode(str.substringBefore(' '))
		assertEquals(524, raw.size)

		val buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
		fun bigInt() = leInt(ByteArray(256).also { buf.get(it) })
		assertEquals(64, buf.int)
		val n0inv = BigInteger.valueOf(buf.int.toLong() and 0xffffffffL)
		val n = bigInt()
		val rr = bigInt()
		val pub = key.certificate.publicKey as RSAPublicKey
		assertEquals(pub.modulus, n)
		assertEquals(pub.publicExponent, BigInteger.valueOf(buf.int.toLong()))
		assertEquals(BigInteger.ONE, (n.negate() * n0inv).mod(BigInteger.ONE.shiftLeft(32)))
		assertEquals(BigInteger.ONE.shiftLeft(4096).mod(n), rr)
	}
}
