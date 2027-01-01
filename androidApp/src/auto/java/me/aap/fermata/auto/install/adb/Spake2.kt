package me.aap.fermata.auto.install.adb

import java.math.BigInteger
import java.math.BigInteger.ONE
import java.math.BigInteger.ZERO
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom

enum class Role { ALICE, BOB }

/**
 * SPAKE2 over Ed25519, bit-exact with BoringSSL `spake25519.cc` (including its password scalar fix-up), as used by
 * adbd pairing. Not constant-time: BigInteger arithmetic leaks timing, acceptable for a one-off local pairing.
 */
class Spake2(
	private val role: Role,
	private val myName: ByteArray,
	private val theirName: ByteArray,
	password: ByteArray,
	random: SecureRandom = SecureRandom()
) {
	// Multiplied by the cofactor to clear small-order components of the peer's point.
	internal val privateKey: BigInteger = leInt(ByteArray(64).also(random::nextBytes)).mod(L).shiftLeft(3)
	private val passwordHash = MessageDigest.getInstance("SHA-512").digest(password)

	// BoringSSL omits `<< 3` here and instead adds small-order multiples of L to clear the low 3 bits.
	internal val passwordScalar: BigInteger = (0..2).fold(leInt(passwordHash).mod(L)) { s, i ->
		if (s.testBit(i)) s + L.shiftLeft(i) else s
	}
	private var myMsg: ByteArray? = null
	private var processed = false

	fun generateMsg(): ByteArray {
		require(myMsg == null) { "Message already generated" }
		val mask = (if (role == Role.ALICE) EdPoint.M else EdPoint.N) * passwordScalar
		return (EdPoint.B * privateKey + mask).encode().also { myMsg = it }
	}

	fun processMsg(theirMsg: ByteArray): ByteArray {
		val mine = myMsg
		require(mine != null && !processed) { "processMsg() must follow a single generateMsg()" }
		processed = true
		val q = EdPoint.decode(theirMsg) - (if (role == Role.ALICE) EdPoint.N else EdPoint.M) * passwordScalar
		val k = (q * privateKey).encode()
		val sha = MessageDigest.getInstance("SHA-512")
		val fields = if (role == Role.ALICE) {
			listOf(myName, theirName, mine, theirMsg)
		} else {
			listOf(theirName, myName, theirMsg, mine)
		}
		(fields + k + passwordHash).forEach {
			sha.update(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(it.size.toLong()).array())
			sha.update(it)
		}
		return sha.digest()
	}
}

private val P: BigInteger = ONE.shiftLeft(255) - BigInteger.valueOf(19)
private val L: BigInteger = ONE.shiftLeft(252) + BigInteger("27742317777372353535851937790883648493")
private val D: BigInteger = (BigInteger.valueOf(-121665) * BigInteger.valueOf(121666).modInverse(P)).mod(P)
private val D2: BigInteger = D.shiftLeft(1).mod(P)
private val SQRT_M1: BigInteger = BigInteger.valueOf(2).modPow((P - ONE).shiftRight(2), P)

private fun BigInteger.r() = mod(P)

/** Ed25519 point in extended coordinates (x = X/Z, y = Y/Z, xy = T/Z). */
internal class EdPoint(val x: BigInteger, val y: BigInteger, val z: BigInteger, val t: BigInteger) {
	// Unified add-2008-hwcd-3 for a = -1, complete since d is non-square: also used for doubling.
	operator fun plus(o: EdPoint): EdPoint {
		val a = ((y - x) * (o.y - o.x)).r()
		val b = ((y + x) * (o.y + o.x)).r()
		val c = (t * D2 * o.t).r()
		val d = (z * o.z).shiftLeft(1).r()
		val e = b - a
		val f = d - c
		val g = d + c
		val h = b + a
		return EdPoint((e * f).r(), (g * h).r(), (f * g).r(), (e * h).r())
	}

	operator fun minus(o: EdPoint) = this + EdPoint(o.x.negate(), o.y, o.z, o.t.negate())

	operator fun times(k: BigInteger): EdPoint {
		var r = IDENTITY
		for (i in k.bitLength() - 1 downTo 0) {
			r += r
			if (k.testBit(i)) r += this
		}
		return r
	}

	fun encode(): ByteArray {
		val zi = z.modInverse(P)
		return (y * zi).r().toLe(32).also { if ((x * zi).r().testBit(0)) it[31] = (it[31].toInt() or 0x80).toByte() }
	}

	companion object {
		private val IDENTITY = EdPoint(ZERO, ONE, ONE, ZERO)
		val B = decode((BigInteger.valueOf(4) * BigInteger.valueOf(5).modInverse(P)).r().toLe(32))
		val M = decode("5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e".hexToByteArray())
		val N = decode("10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778".hexToByteArray())

		/** Strict RFC 8032 decoding: rejects non-canonical y, points off the curve and negative zero x. */
		fun decode(s: ByteArray): EdPoint {
			require(s.size == 32) { "Invalid point size: ${s.size}" }
			val sign = s[31].toInt() and 0x80 != 0
			val y = leInt(s.copyOf().also { it[31] = (it[31].toInt() and 0x7f).toByte() })
			require(y < P) { "Non-canonical point" }
			val yy = (y * y).r()
			val x2 = ((yy - ONE) * (D * yy + ONE).modInverse(P)).r()
			var x = x2.modPow((P + BigInteger.valueOf(3)).shiftRight(3), P)
			if ((x * x - x2).r().signum() != 0) x = (x * SQRT_M1).r()
			require((x * x - x2).r().signum() == 0) { "Point is not on the curve" }
			require(x.signum() != 0 || !sign) { "Invalid point sign" }
			if (x.testBit(0) != sign) x = P - x
			return EdPoint(x, y, ONE, (x * y).r())
		}
	}
}

internal fun leInt(b: ByteArray) = BigInteger(1, b.reversedArray())

/** Unsigned little-endian encoding of a non-negative value that fits into [size] bytes. */
internal fun BigInteger.toLe(size: Int): ByteArray {
	val be = toByteArray()
	return ByteArray(size) { if (it < be.size) be[be.size - 1 - it] else 0 }
}
