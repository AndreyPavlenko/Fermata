package me.aap.fermata.core.cache

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import okio.ByteString.Companion.encodeUtf8
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toOkioPath

class FileCacheTest {
	private val fs = FileSystem.SYSTEM
	private val dir: Path = Files.createTempDirectory("fcache").toOkioPath() / "c"

	private fun cache(max: Long = 10) = FileCache("t", max, fs, dir)

	private fun bytes(n: Int) = ByteArray(n) { it.toByte() }

	@Test
	fun getSetReplace() {
		val c = cache()
		assertNull(c["a"])
		c["a"] = bytes(3)
		assertContentEquals(bytes(3), c["a"])
		c["a"] = bytes(5)
		assertContentEquals(bytes(5), c["a"])
	}

	@Test
	fun evictsLeastRecentlyUsed() {
		val c = cache()
		c["a"] = bytes(4)
		c["b"] = bytes(4)
		c["a"]
		c["c"] = bytes(4)
		assertNull(c["b"])
		assertContentEquals(bytes(4), c["a"])
		assertContentEquals(bytes(4), c["c"])
	}

	@Test
	fun recencyPersists() {
		cache().apply {
			this["a"] = bytes(4)
			this["b"] = bytes(4)
			this["a"]
		}
		val c = cache()
		c["c"] = bytes(4)
		assertNull(c["b"])
		assertContentEquals(bytes(4), c["a"])
	}

	@Test
	fun oversizeNotStored() {
		val c = cache()
		c["a"] = bytes(3)
		c["a"] = bytes(11)
		assertNull(c["a"])
		assertNull(cache()["a"])
	}

	@Test
	fun removeAndClear() {
		val c = cache()
		c["a"] = bytes(1)
		c["b"] = bytes(1)
		c.remove("a")
		assertNull(c["a"])
		c.clear()
		assertNull(c["b"])
		c["d"] = bytes(1)
		assertContentEquals(bytes(1), cache()["d"])
	}

	@Test
	fun suffixPathPut() {
		val c = FileCache("t", 10, fs, dir, ".srt")
		assertNull(c.path("a"))
		val p = c.put("a", bytes(3))!!
		assertEquals(dir / ("a".encodeUtf8().sha256().hex() + ".srt"), p)
		assertContentEquals(bytes(3), fs.read(p) { readByteArray() })
		assertEquals(p, c.path("a"))
		assertNull(c.put("b", bytes(11)))
		assertEquals(p, FileCache("t", 10, fs, dir, ".srt").path("a"))
		fs.delete(p)
		assertNull(c.path("a"))
	}

	@Test
	fun orphansAndMissingIndex() {
		fs.createDirectories(dir)
		val h = "x".encodeUtf8().sha256().hex()
		fs.write(dir / h) { write(bytes(4)) }
		fs.write(dir / "junk.tmp") { writeUtf8("z") }
		val c = cache()
		assertContentEquals(bytes(4), c["x"])
		assertFalse(fs.exists(dir / "junk.tmp"))
		c["y"] = bytes(4)
		c["z"] = bytes(4)
		assertNull(c["x"])
		assertEquals(
			listOf("y", "z").map { it.encodeUtf8().sha256().hex() },
			fs.read(dir / "index") {
				generateSequence { readUtf8Line() }.toList()
			}
		)
	}
}
