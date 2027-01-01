package me.aap.fermata.core.fs

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import me.aap.fermata.test.installTestPlatform
import okio.IOException

class LocalVfsTest {
	@Test
	fun ops() = runTest {
		installTestPlatform()
		val v = Vfs.local
		val root =
			kotlin.io.path
				.createTempDirectory()
				.toString()
		val dir = v.child(root, "a")
		val sub = v.child(dir, "b")
		v.mkdirs(sub)
		assertEquals(dir, v.parent(sub))
		assertEquals("b", v.displayName(sub))
		assertTrue(v.stat(sub)!!.isDir)
		val f = v.child(dir, "f")
		v.writeBytes(f, "hello".encodeToByteArray())
		assertEquals(listOf(sub to true, f to false), v.list(dir).sortedBy { it.name }.map { it.location to it.isDir })
		assertEquals(5, v.stat(f)!!.size)

		v.open(f, write = true).run {
			try {
				write(0, "0123456789".encodeToByteArray())
				write(3, "xy".encodeToByteArray())
				assertEquals(10, size())
				val b = ByteArray(4)
				assertEquals(4, read(2, b))
				assertEquals("2xy5", b.decodeToString())
				assertEquals(-1, read(10, b))
			} finally {
				close()
			}
		}
		assertEquals("012xy56789", v.readBytes(f).decodeToString())

		val g = v.child(dir, "g")
		v.writeBytes(g, "g".encodeToByteArray())
		v.rename(f, g)
		assertNull(v.stat(f))
		assertEquals("012xy56789", v.readBytes(g).decodeToString())
		v.writeBytes(f, ByteArray(0))
		assertContentEquals(ByteArray(0), v.readBytes(f))

		v.delete(v.child(dir, "missing"))
		v.delete(g)
		assertNull(v.stat(g))
	}

	@Test
	fun unsupportedScheme() = runTest {
		installTestPlatform()
		val _ = assertFailsWith<IOException> { Vfs.local.mkdirs("smb://host/share") }
	}
}
