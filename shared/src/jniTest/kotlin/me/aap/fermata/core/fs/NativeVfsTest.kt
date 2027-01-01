package me.aap.fermata.core.fs

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class NativeVfsTest {
	private val vfs = NativeVfs("smb", setOf(VfsAuth.Password))

	@Test
	fun escapesLikeGlib() {
		assertEquals("smb://h/s/a%20b%23c%25d%3Fe", vfs.child("smb://h/s", "a b#c%d?e"))
		assertEquals("smb://h/s/a:b@c!\$&'()*+,;=-._~", vfs.child("smb://h/s/", "a:b@c!\$&'()*+,;=-._~"))
		assertEquals("smb://h/s/%D0%AF%2F%F0%9F%8E%B5", vfs.child("smb://h/s", "Я/🎵"))
	}

	@Test
	fun roundTrips() = listOf("a b", "#", "%", "%41", "?x", "Я ü 🎵", "a:b", "x/y").forEach { name ->
		val loc = vfs.child("smb://h/s/d", name)
		assertEquals(name, vfs.displayName(loc))
		assertEquals("smb://h/s/d", vfs.parent(loc))
	}

	@Test
	fun parents() {
		assertEquals("smb://h/s", vfs.parent("smb://h/s/d/"))
		assertEquals("smb://h/", vfs.parent("smb://h/s"))
		assertNull(vfs.parent("smb://h/"))
		assertNull(vfs.parent("smb://h:445"))
	}

	@Test
	fun serverRootShowsHost() {
		assertEquals("h", vfs.displayName("smb://h:445/"))
		assertEquals("[::1]", vfs.displayName("smb://[::1]"))
		assertEquals("s", vfs.displayName("smb://h/s"))
	}
}
