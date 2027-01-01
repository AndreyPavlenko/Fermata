package me.aap.fermata.core.secrets

import java.security.SecureRandom
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import okio.FileSystem
import okio.Path

class VaultSecretStoreTest {
	private val fs = FileSystem.SYSTEM
	private val dir = FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "vault-test-${Random.nextLong().toULong()}"
	private val path: Path = dir / "sub" / "vault.bin"

	private class FakeKey(var fail: Boolean = false, var lost: Boolean = false) : VaultKey {
		var key: SecretKey? = null
		var gets = 0
		var creates = 0

		override fun get(): SecretKey? {
			gets++
			if (fail) error("unavailable")
			return if (lost) null else key
		}

		override fun create(): SecretKey {
			creates++
			if (fail) error("unavailable")
			lost = false
			return SecretKeySpec(ByteArray(32).also(SecureRandom()::nextBytes), "AES").also { key = it }
		}
	}

	@AfterTest
	fun cleanup() = fs.deleteRecursively(dir)

	private fun populated(key: FakeKey) = VaultSecretStore(path, key).apply {
		this["a"] = "1"
		this["b"] = "2"
	}

	@Test
	fun roundTrip() {
		val key = FakeKey()
		val s = populated(key)
		assertTrue(s.set("c", "3"))
		assertTrue(s.set("c", "3"))
		assertEquals(1, key.creates)
		assertEquals("1", s["a"])
		val s2 = VaultSecretStore(path, key)
		assertEquals("1", s2["a"])
		assertEquals("2", s2["b"])
	}

	@Test
	fun remove() {
		val key = FakeKey()
		val s = populated(key)
		s["a"] = null
		s["b"] = ""
		assertNull(s["a"])
		assertNull(s["b"])
		val s2 = VaultSecretStore(path, key)
		assertNull(s2["a"])
		assertNull(s2["b"])
	}

	@Test
	fun noFileNoKeyAccess() {
		val key = FakeKey()
		assertNull(VaultSecretStore(path, key)["a"])
		assertEquals(0, key.gets)
		assertEquals(0, key.creates)
	}

	@Test
	fun lostKey() {
		val key = FakeKey()
		populated(key)
		key.lost = true
		val s = VaultSecretStore(path, key)
		assertNull(s["a"])
		assertTrue(fs.exists(path))
		assertTrue(s.set("c", "3"))
		val s2 = VaultSecretStore(path, key)
		assertEquals("3", s2["c"])
		assertNull(s2["a"])
	}

	@Test
	fun unknownVersion() {
		val key = FakeKey()
		populated(key)
		val bytes = fs.read(path) { readByteArray() }
		bytes[0] = 2
		fs.write(path) { write(bytes) }
		val s = VaultSecretStore(path, key)
		assertNull(s["a"])
		assertFalse(s.set("c", "3"))
		assertContentEquals(bytes, fs.read(path) { readByteArray() })
	}

	@Test
	fun unavailableKey() {
		val key = FakeKey()
		populated(key)
		val bytes = fs.read(path) { readByteArray() }
		key.fail = true
		val s = VaultSecretStore(path, key)
		assertNull(s["a"])
		assertFalse(s.set("c", "3"))
		assertFalse(s.set("c", "3"))
		assertEquals("3", s["c"])
		assertContentEquals(bytes, fs.read(path) { readByteArray() })
	}

	@Test
	fun unusableKey() {
		val key = FakeKey()
		populated(key)
		val bytes = fs.read(path) { readByteArray() }
		key.key = SecretKeySpec(key.key!!.encoded, "DES")
		val s = VaultSecretStore(path, key)
		assertNull(s["a"])
		assertFalse(s.set("c", "3"))
		assertEquals("3", s["c"])
		assertContentEquals(bytes, fs.read(path) { readByteArray() })
	}

	@Test
	fun corrupted() {
		val key = FakeKey()
		populated(key)
		val bytes = fs.read(path) { readByteArray() }
		bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 1).toByte()
		fs.write(path) { write(bytes) }
		val s = VaultSecretStore(path, key)
		assertNull(s["a"])
		assertTrue(fs.exists(path))
		assertTrue(s.set("c", "3"))
		val s2 = VaultSecretStore(path, key)
		assertEquals("3", s2["c"])
		assertNull(s2["a"])
	}

	@Test
	fun encrypted() {
		val secret = "super-secret-value"
		VaultSecretStore(path, FakeKey())["a"] = secret
		val data = fs.read(path) { readByteArray() }.decodeToString(throwOnInvalidSequence = false)
		assertTrue(secret !in data)
	}
}
