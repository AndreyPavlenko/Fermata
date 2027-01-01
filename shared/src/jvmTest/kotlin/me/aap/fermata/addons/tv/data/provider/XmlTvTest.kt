package me.aap.fermata.addons.tv.data.provider

import androidx.compose.runtime.Composable
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import me.aap.fermata.core.platform.Platform
import me.aap.fermata.core.platform.installPlatform
import okio.FileSystem
import okio.GzipSink
import okio.Path
import okio.Path.Companion.toPath
import okio.buffer
import okio.sink
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZOutputStream

class XmlTvTest {
	private val fs = FileSystem.SYSTEM
	private val xml =
		"""<tv><channel id="ch061"><display-name>Channel</display-name></channel><programme channel="ch061" start="20990101000000 +0000" stop="20990101010000 +0000"><title>Working</title></programme></tv>"""

	private fun fixture(block: suspend (Path, XmlTv) -> Unit) = runBlocking {
		val dir = createTempDirectory().toString().toPath()
		installPlatform(
			object : Platform {
				override val name = "test"
				override val isAndroid = false
				override val configDirPath = dir
				override val cacheDirPath = dir
				override val fileSystem = fs
				override val roots: List<Path> = emptyList()

				override fun formatLocalTime(epochMs: Long) = error("unused")

				@Composable
				override fun folderPicker(onResult: (Path?) -> Unit): () -> Unit = { onResult(null) }

				@Composable
				override fun filePicker(onResult: (Path?) -> Unit): () -> Unit = { onResult(null) }

				override fun exitApp() = Unit

				override fun setFullscreen(fullscreen: Boolean) = Unit

				override fun keepScreenOn(active: Boolean) = Unit
			}
		)
		val epg = XmlTv(dir / "epg.db")
		try {
			block(dir, epg)
		} finally {
			epg.close().join()
		}
	}

	private fun write(path: Path, content: String) = fs.sink(path).buffer().use { it.writeUtf8(content) }

	private suspend fun title(epg: XmlTv) = epg.programs("ch061", emptyList(), 1, 0).singleOrNull()?.title

	private val schedule =
		"""<tv><channel id="ch061"><display-name>Channel</display-name></channel>""" +
			"""<programme channel="ch061" start="20990101000000 +0000" stop="20990101010000 +0000">""" +
			"""<title>Alpha</title></programme>""" +
			"""<programme channel="ch061" start="20990101010000 +0000" stop="20990101020000 +0000">""" +
			"""<title>Beta News</title><desc>d</desc></programme>""" +
			"""<programme channel="ch061" start="20990101020000 +0000" stop="20990101030000 +0000"><title>Gamma</title></programme></tv>"""

	@Test
	fun pageCountIndexAndFilter() = fixture { dir, epg ->
		val source = dir / "schedule.xml"
		write(source, schedule)
		epg.update(listOf(source.toString()), true)
		val id: String? = "ch061"
		val none = emptyList<String>()
		assertTrue(epg.hasChannel(id, none))
		assertTrue(epg.hasChannel(null, listOf("Channel")))
		assertFalse(epg.hasChannel("missing", listOf("Missing")))

		assertEquals(3, epg.programCount(id, none, null))
		assertEquals(3, epg.programCount(null, listOf("Channel"), null))
		assertEquals(0, epg.programCount("missing", none, null))
		assertEquals(listOf("Gamma"), epg.programPage(id, none, 2, 5, null).map { it.title })
		assertEquals(listOf("Alpha", "Beta News"), epg.programPage(id, none, 0, 2, null).map { it.title })
		assertEquals(emptyList(), epg.programPage(id, none, 3, 2, null))

		assertEquals(1, epg.programCount(id, none, "news"))
		assertEquals(1, epg.programCount(id, none, "NEWS"))
		assertEquals(0, epg.programCount(id, none, "%"))
		assertEquals(0, epg.programCount(id, none, "_"))
		assertEquals(listOf("Beta News"), epg.programPage(id, none, 0, 5, "news").map { it.title })

		val starts = epg.programPage(id, none, 0, 3, null).map { it.start }
		assertEquals(0, epg.programIndexAt(id, none, 0, null))
		assertEquals(1, epg.programIndexAt(id, none, starts[1] + 1, null))
		assertEquals(2, epg.programIndexAt(id, none, starts[2] + 1_000_000, null))
		assertEquals(0, epg.programIndexAt(id, none, starts[2] + 1, "news"))
		assertEquals(0, epg.programIndexAt("missing", none, starts[2], null))
	}

	@Test
	fun missingStopAndTruncatedTime() = fixture { dir, epg ->
		val source = dir / "partial.xml"
		write(
			source,
			"""<tv><channel id="ch061"/><programme channel="ch061" start="209901010000 +0100"><title>A</title></programme>""" +
				"""<programme channel="ch061" start="20990101003000 +0000"><title>B</title></programme></tv>"""
		)
		epg.update(listOf(source.toString()), true)
		val (a, b) = epg.programPage("ch061", emptyList(), 0, 5, null)
		assertEquals(4_070_905_200_000L, a.start)
		assertEquals(b.start, a.stop)
		assertEquals(b.start + 3_600_000L, b.stop)
	}

	@Test
	fun missingFeedPreservesDataAndRetries() = fixture { dir, epg ->
		val source = dir / "source.xml"
		write(source, xml)
		epg.update(listOf(source.toString()), false)
		assertEquals("Working", title(epg))
		fs.delete(source)
		assertFailsWith<IllegalStateException> { epg.update(listOf(source.toString()), true) }
		assertEquals("Working", title(epg))
		write(source, xml.replace("Working", "Recovered"))
		epg.update(listOf(source.toString()), false)
		assertEquals("Working", title(epg)) // Fresh metadata was not overwritten by failure.
		epg.update(listOf(source.toString()), true)
		assertEquals("Recovered", title(epg))
		assertFalse(fs.exists(dir / "epg.db.0.xml.tmp"))
	}

	@Test
	fun truncatedXmlAndGzipPreservePreviousEpg() = fixture { dir, epg ->
		val source = dir / "source.xml"
		write(source, xml)
		epg.update(listOf(source.toString()), true)
		write(source, xml.removeSuffix("</tv>"))
		assertFailsWith<IllegalStateException> { epg.update(listOf(source.toString()), true) }
		assertEquals("Working", title(epg))
		val gzip = dir / "source.xml.gz"
		GzipSink(fs.sink(gzip)).buffer().use { it.writeUtf8(xml.replace("Working", "Broken")) }
		val bytes = fs.source(gzip).buffer().use { it.readByteArray() }
		fs.sink(gzip).buffer().use { it.write(bytes, 0, bytes.size - 6) }
		assertFailsWith<IllegalStateException> { epg.update(listOf(gzip.toString()), true) }
		assertEquals("Working", title(epg))
		assertFalse(fs.exists(dir / "epg.db.0.xml"))
		write(source, xml.replace("Working", "Recovered"))
		epg.update(listOf(source.toString()), true)
		assertEquals("Recovered", title(epg))
	}

	@Test
	fun xzImportAndTruncatedXzPreservePreviousEpg() = fixture { dir, epg ->
		val xz = dir / "source.xml.xz"
		fs.sink(xz).buffer().use { out ->
			XZOutputStream(out.outputStream(), LZMA2Options(1)).sink().buffer().use { it.writeUtf8(xml) }
		}
		epg.update(listOf(xz.toString()), true)
		assertEquals("Working", title(epg))

		val broken = dir / "broken.xml.xz"
		fs.sink(broken).buffer().use { out ->
			XZOutputStream(out.outputStream(), LZMA2Options(1))
				.sink()
				.buffer()
				.use { it.writeUtf8(xml.replace("Working", "Broken")) }
		}
		val bytes = fs.source(broken).buffer().use { it.readByteArray() }
		fs.sink(broken).buffer().use { it.write(bytes, 0, bytes.size - 6) }
		assertFailsWith<IllegalStateException> { epg.update(listOf(broken.toString()), true) }
		assertEquals("Working", title(epg))
		assertFalse(fs.exists(dir / "epg.db.0.xml"))
	}

	@Test
	fun failedFeedDoesNotLeavePartialRowsOrSuppressRetry() = fixture { dir, epg ->
		val good = dir / "good.xml"
		val bad = dir / "bad.xml"
		write(good, xml)
		write(bad, xml.replace("Working", "Broken").removeSuffix("</tv>"))
		epg.update(listOf(good.toString(), bad.toString()), false)
		assertEquals("Working", title(epg))
		write(good, xml.replace("Working", "Retry"))
		epg.update(listOf(good.toString(), bad.toString()), false)
		assertEquals("Retry", title(epg))
		assertFalse(fs.exists(dir / "epg.db.1.xml"))
	}

	@Test
	fun readsAreNotBlockedByWriteTransaction() = fixture { dir, epg ->
		val source = dir / "source.xml"
		write(source, xml)
		epg.update(listOf(source.toString()), true)
		BundledSQLiteDriver().open((dir / "epg.db").toString()).use { c ->
			assertEquals(
				"wal",
				c.prepare("PRAGMA journal_mode").use {
					it.step()
					it.getText(0)
				}
			)
			c.execSQL("BEGIN IMMEDIATE")
			c.execSQL("DELETE FROM prog")
			assertEquals("Working", title(epg)) // Last committed EPG, without waiting for the writer.
			c.execSQL("ROLLBACK")
		}
	}

	@Test
	fun closeRemovesWalFiles() = fixture { dir, epg ->
		val source = dir / "source.xml"
		write(source, xml)
		epg.update(listOf(source.toString()), true)
		assertEquals("Working", title(epg))
		epg.close().join()
		assertTrue(fs.list(dir).none { it.name.startsWith("epg.db-") })
	}

	@Test
	fun concurrentRefreshDoesNotShareTemporaryFile() = fixture { dir, epg ->
		val source = dir / "source.xml"
		write(source, xml)
		val other = XmlTv(dir / "epg.db")
		try {
			coroutineScope {
				val a = async(kotlinx.coroutines.Dispatchers.IO) { epg.update(listOf(source.toString()), true) }
				val b = async(kotlinx.coroutines.Dispatchers.IO) { other.update(listOf(source.toString()), true) }
				a.await()
				b.await()
			}
		} finally {
			other.close().join()
		}
		assertEquals("Working", title(epg))
		assertTrue(fs.list(dir).none { it.name.endsWith(".xml.tmp") })
	}
}
