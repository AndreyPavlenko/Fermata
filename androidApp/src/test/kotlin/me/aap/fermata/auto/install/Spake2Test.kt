package me.aap.fermata.auto.install

import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import me.aap.fermata.auto.install.adb.EdPoint
import me.aap.fermata.auto.install.adb.Role
import me.aap.fermata.auto.install.adb.Spake2
import me.aap.fermata.auto.install.adb.toLe

class Spake2Test {
	private val alice = "adb pair client\u0000".toByteArray()
	private val bob = "adb pair server\u0000".toByteArray()

	private fun exchange(alicePassword: String, bobPassword: String): Pair<ByteArray, ByteArray> {
		val a = Spake2(Role.ALICE, alice, bob, alicePassword.toByteArray())
		val b = Spake2(Role.BOB, bob, alice, bobPassword.toByteArray())
		val aMsg = a.generateMsg()
		val bMsg = b.generateMsg()
		assertEquals(32, aMsg.size)
		assertEquals(32, bMsg.size)
		return a.processMsg(bMsg) to b.processMsg(aMsg)
	}

	@Test
	fun boringSslPoints() {
		listOf(
			"5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e" to "c8a663c5",
			"10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778" to "201bc5b3"
		).forEach { (hex, xPrefix) ->
			val p = EdPoint.decode(hex.hexToByteArray())
			assertEquals(xPrefix, p.x.toLe(32).toHexString().take(8))
			assertEquals(hex, p.encode().toHexString())
		}
		assertEquals("58" + "66".repeat(31), EdPoint.B.encode().toHexString())
	}

	@Test
	fun matchingPasswords() {
		val (a, b) = exchange("123456", "123456")
		assertEquals(64, a.size)
		assertContentEquals(a, b)
	}

	@Test
	fun wrongPassword() {
		val (a, b) = exchange("123456", "654321")
		assertFalse(a.contentEquals(b))
	}

	@Test
	fun invalidMessages() {
		val p = ByteArray(32) { 0xff.toByte() }.also {
			it[0] = 0xed.toByte()
			it[31] = 0x7f
		}
		listOf(
			ByteArray(31), // Size.
			p, // y = p, non-canonical.
			ByteArray(32).also { it[0] = 2 }, // y = 2, x^2 is not a square.
			ByteArray(32).also {
				it[0] = 1
				it[31] = 0x80.toByte()
			} // y = 1, x = 0 with the sign bit.
		).forEach { msg ->
			val s = Spake2(Role.ALICE, alice, bob, byteArrayOf(1))
			s.generateMsg()
			assertFailsWith<IllegalArgumentException> { s.processMsg(msg) }
		}
	}

	@Test
	fun outOfOrder() {
		val msg = Spake2(Role.BOB, bob, alice, byteArrayOf(1)).generateMsg()
		assertFailsWith<IllegalArgumentException> { Spake2(Role.ALICE, alice, bob, byteArrayOf(1)).processMsg(msg) }
		val s = Spake2(Role.ALICE, alice, bob, byteArrayOf(1))
		s.generateMsg()
		s.processMsg(msg)
		assertFailsWith<IllegalArgumentException> { s.processMsg(msg) }
	}

	@Test
	fun scalars() = repeat(64) {
		val s = Spake2(Role.ALICE, alice, bob, "pwd$it".toByteArray())
		assertEquals(0, s.passwordScalar.toInt() and 7)
		assertEquals(BigInteger.ZERO, s.privateKey.mod(BigInteger.valueOf(8)))
	}
}
