package me.aap.fermata

import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import okio.Path.Companion.toOkioPath

class DesktopVaultKeyTest {
	private val dir = Files.createTempDirectory("vault")
	private val file = dir.resolve("sub/secrets.key")

	private class FakeKeyring(val available: Boolean = true, val fail: Boolean = false) : Keyring {
		val items = mutableMapOf<String, ByteArray>()

		override fun get(name: String) = if (fail || !available) throw IOException() else items[name]?.copyOf()

		override fun set(name: String, value: ByteArray): Boolean {
			if (fail) throw IOException()
			if (available) items[name] = value.copyOf()
			return available
		}
	}

	@AfterTest
	fun cleanup() {
		dir.toFile().deleteRecursively()
	}

	private fun key(keyring: Keyring) = DesktopVaultKey(file.toOkioPath(), keyring)

	@Test
	fun keyringStoresKeyAndDropsStaleFile() {
		Files.createDirectories(file.parent)
		Files.write(file, ByteArray(32))
		val keyring = FakeKeyring()
		val k = key(keyring)
		val created = k.create()
		assertFalse(Files.exists(file))
		assertContentEquals(created.encoded, k.get()!!.encoded)
	}

	@Test
	fun noKeyringFallsBackToOwnerOnlyFile() = listOf(FakeKeyring(available = false), FakeKeyring(fail = true)).forEach {
		Files.deleteIfExists(file)
		val k = key(it)
		val created = k.create()
		assertTrue(Files.exists(file))
		assertTrue(it.items.isEmpty())
		assertContentEquals(created.encoded, k.get()!!.encoded)
		if ("posix" in FileSystems.getDefault().supportedFileAttributeViews()) {
			assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(file))
		}
	}

	@Test
	fun absentKey() = assertNull(key(FakeKeyring()).get())

	@Test
	fun noKeyringOrErrorThrows() = listOf(FakeKeyring(available = false), FakeKeyring(fail = true)).forEach {
		assertFailsWith<IOException> { key(it).get() }
	}

	@Test
	fun wrongSizeFileThrows() {
		Files.createDirectories(file.parent)
		Files.write(file, ByteArray(16))
		assertFailsWith<IllegalStateException> { key(FakeKeyring()).get() }
	}

	@Test
	fun looseFilePermissionsTightened() {
		if ("posix" !in FileSystems.getDefault().supportedFileAttributeViews()) return
		Files.createDirectories(file.parent)
		Files.write(file, ByteArray(32))
		Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"))
		key(FakeKeyring()).get()
		assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(file))
	}
}
