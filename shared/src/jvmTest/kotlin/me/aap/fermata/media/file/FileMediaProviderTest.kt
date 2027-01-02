package me.aap.fermata.media.file

import androidx.compose.runtime.Composable
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.test.waitUntilExactlyOneExists
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import me.aap.fermata.addons.folders.ui.FoldersScreen
import me.aap.fermata.core.platform.Platform
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.platform.installPlatform
import me.aap.fermata.core.util.compareNatural
import me.aap.fermata.core.util.escapeName
import me.aap.fermata.core.util.unescapeName
import me.aap.fermata.media.ExternalMedia
import me.aap.fermata.media.MediaLib
import me.aap.fermata.media.MediaPrefs
import me.aap.fermata.media.Playable
import me.aap.fermata.media.Shuffle
import me.aap.fermata.media.decodeId
import me.aap.fermata.media.encodeId
import okio.ByteString.Companion.decodeHex
import okio.FileNotFoundException
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath

class FileMediaProviderTest {
	@Test
	fun idCodec() {
		listOf("", "a/b", "100%", "x=y", "line\nbreak", "Юникод %2F").forEach { assertEquals(it, decodeId(encodeId(it))) }
		assertEquals("a%2Fb%25", encodeId("a/b%"))
		assertEquals("%zz%2", decodeId("%zz%2"))
		listOf("a/b", "a%2Fb", "a%b/c", "100%", "Юникод/音楽").forEach {
			assertEquals(it, unescapeName(escapeName(it)))
			assertTrue('/' !in escapeName(it))
		}
	}

	@Test
	fun naturalOrder() {
		assertTrue(compareNatural("track02", "track10") < 0)
		assertEquals(0, compareNatural("track002", "track2"))
		assertTrue(compareNatural("track99999999999999999999", "track100000000000000000000") < 0)
	}

	/** A single test: the roots are loaded once per process. */
	@Test
	fun browsePlayAndPersist() {
		runBlocking { browse() }
		failedFolderOffersRetry(null)
		failedFolderOffersRetry("sub")
		remoteFolderAsksForLocalNetwork()
	}

	@OptIn(ExperimentalTestApi::class)
	private fun remoteFolderAsksForLocalNetwork() = runComposeUiTest {
		val platform = getPlatform()
		val asked = mutableListOf<Boolean>()
		installPlatform(
			object : Platform by platform {
				override suspend fun requestLocalNetwork(retry: Boolean) {
					asked += retry
				}
			}
		)
		FileMediaProvider.addRoot("sftp://127.0.0.1:1/")
		val root = FileMediaProvider.children().single() as Folder
		assertTrue(FileMediaProvider.isRemote(Folder("sub", root).id))
		assertFalse(FileMediaProvider.isRemote(FileMediaProvider.id))
		setContent { FoldersScreen(root.id, {}, {}, {}) }
		waitUntilExactlyOneExists(hasText("Retry"))
		assertEquals(listOf(false), asked)
		onNodeWithText("Retry").performClick()
		waitUntil { asked.size == 3 }
		assertEquals(listOf(false, true, false), asked)
		FileMediaProvider.removeRoot(root)
		installPlatform(platform)
	}

	@OptIn(ExperimentalTestApi::class)
	private fun failedFolderOffersRetry(sub: String?) = runComposeUiTest {
		val dir = getPlatform().cacheDirPath / "gone-$sub"
		FileMediaProvider.addRoot(dir.toString())
		val root = Folder(dir.name, FileMediaProvider)
		val folder = sub?.let { Folder(it, root) } ?: root
		runBlocking {
			assertFailsWith<FileNotFoundException> { FileMediaProvider.list(folder) }
			assertEquals(emptyList(), folder.children())
		}
		setContent { FoldersScreen(folder.id, {}, {}, {}) }
		waitUntilExactlyOneExists(hasText("Retry"))
		onNodeWithText("Empty folder").assertDoesNotExist()
		if (sub != null) {
			// The storage is back, but not the folder.
			getPlatform().fileSystem.createDirectories(dir)
			onNodeWithText("Retry").performClick()
			waitForIdle()
			waitUntilExactlyOneExists(hasText("Retry"))
		}
		getPlatform().fileSystem.createDirectories(folder.location.toPath())
		onNodeWithText("Retry").performClick()
		waitUntilExactlyOneExists(hasText("Empty folder"))
		onNodeWithText("Retry").assertDoesNotExist()
		FileMediaProvider.removeRoot(root)
	}

	private suspend fun browse() {
		val root =
			kotlin.io.path
				.createTempDirectory()
				.toString()
				.toPath()
		val fs = FileSystem.SYSTEM
		val music = root / "lib"
		val album = music / "a/b=c"
		val legacy = root / "old"
		fs.createDirectories(album)
		fs.createDirectories(legacy)
		listOf("t10.mp3", "t2.mp3", "notes.txt").forEach { fs.write(album / it) { writeUtf8("x") } }
		val encoded = "7a736f6e672e6d7033"
		fs.write(album / encoded) { writeUtf8("x") }
		installPlatform(
			object : Platform {
				override val name = "test"
				override val isAndroid = false

				override fun formatLocalTime(epochMs: Long) = error("unused")

				override val configDirPath = root
				override val cacheDirPath = root
				override val fileSystem = fs

				override fun displayName(path: Path) = if (path.name == encoded) "zsong.mp3" else path.name

				override val roots = listOf(music)
				override val savedRoots = listOf(music)

				@Composable
				override fun folderPicker(onResult: (Path?) -> Unit): () -> Unit = { onResult(null) }

				@Composable
				override fun filePicker(onResult: (Path?) -> Unit): () -> Unit = { onResult(null) }

				override fun exitApp() = Unit

				override fun setFullscreen(fullscreen: Boolean) = Unit

				override fun keepScreenOn(active: Boolean) = Unit
			}
		)
		MediaLib.register(FileMediaProvider)
		val rootFolder = FileMediaProvider.children().single() as Folder
		FileMediaProvider.addRoot(legacy.toString())
		val roots = FileMediaProvider.children().map { it as Folder }
		assertEquals(listOf("lib", "old"), roots.map { it.name })
		val a = rootFolder.children().single() as Folder
		val b = a.children().single() as Folder
		val files = b.children()
		assertEquals(listOf("t2.mp3", "t10.mp3", encoded), files.map { it.name })
		assertEquals("file://${album / encoded}", (files[2] as Playable).url())
		assertEquals(files[2].id, MediaLib.get(files[2].id)?.id)
		val t2 = files[0] as Playable
		assertEquals("file://lib/a/b%3Dc/t2.mp3", t2.id)
		assertEquals("file://${album / "t2.mp3"}", t2.url())
		assertEquals(t2.id, MediaLib.get(t2.id)?.id)
		assertNull(MediaLib.get("file://lib/missing"))

		assertEquals("t10.mp3", MediaLib.adjacent(t2, true)?.name)
		assertNull(MediaLib.adjacent(t2, false))

		MediaPrefs.set(rootFolder, Shuffle, true)
		// Any start is followed by all the others once, and back in the same order.
		files.forEach { start ->
			MediaLib.reshuffle()
			val order = generateSequence(start as Playable) {
				runBlocking { MediaLib.adjacent(it, true) }
			}.map { it.id }.toList()
			assertEquals(files.size, order.size)
			assertEquals(files.map { it.id }.toSet(), order.toSet())
			val back =
				generateSequence(MediaLib.get(order.last()) as Playable) { runBlocking { MediaLib.adjacent(it, false) } }
			assertEquals(order.reversed(), back.map { it.id }.toList())
			// Picked, not stepped to: a new order from it.
			assertNull(MediaLib.adjacent(MediaLib.get(order.last()) as Playable, false))
		}
		MediaPrefs.set(b, Shuffle, false)
		assertEquals("t10.mp3", MediaLib.adjacent(t2, true)?.name)

		MediaLib.setPosition(t2, 1234, 5000)
		assertEquals(1234, MediaLib.position(MediaLib.get(t2.id) as Playable))
		assertEquals("t2.mp3", MediaLib.lastPlayed(b))
		assertEquals("lib", MediaLib.lastPlayed(FileMediaProvider))
		assertEquals(t2.id, MediaLib.last)
		val t10 = files[1] as Playable
		assertEquals(0, MediaLib.position(t10))
		MediaLib.setPosition(t10, 777, 5000)
		assertEquals(listOf(0L, 777L), listOf(MediaLib.position(t2), MediaLib.position(t10)))
		MediaLib.setPosition(t2, 1234, 5000)
		MediaLib.setLast(t10)
		assertEquals(listOf(0L, 0L), listOf(MediaLib.position(t2), MediaLib.position(t10)))
		MediaLib.setPosition(t2, 1234, 5000)
		val ext = ExternalMedia("x.mp3")
		MediaLib.setPosition(ext, 99, 0)
		assertEquals(t2.id, MediaLib.last)
		MediaLib.setLast(ext)
		assertEquals(ext.id, MediaLib.last)
		assertEquals(0, MediaLib.position(ext))
		MediaLib.remove(rootFolder.id)
		assertEquals(0, MediaLib.position(t2))
		assertNull(MediaLib.lastPlayed(b))

		FileMediaProvider.moveRoot(roots[1], roots[0])
		assertEquals(listOf("old", "lib"), FileMediaProvider.children().map { it.name })
		FileMediaProvider.removeRoot(roots[0])
		assertEquals(listOf("old"), FileMediaProvider.children().map { it.name })
		assertNull(MediaLib.get(rootFolder.id))
		MediaLib.flush()
		assertEquals(
			"old",
			MediaLib.prefs
				.get("folderRoots") { it }
				?.substringBefore(':')
				?.decodeHex()
				?.utf8()
		)
		FileMediaProvider.removeRoot(roots[1])
		assertEquals(emptyList(), FileMediaProvider.children())
		assertEquals("", MediaLib.prefs.get("folderRoots") { it })
		val safPath = "/saf_dHJlZQ:root".toPath()
		FileMediaProvider.addRoot(safPath.toString())
		val safRoot = FileMediaProvider.children().single() as Folder
		val safFolder = Folder("YWJjZAd:album%2Fa", safRoot)
		val safFile = FileItem("ZWZnf:track%2F1.mp3", safFolder)
		assertEquals("album/a", safFolder.name)
		assertEquals("track/1.mp3", safFile.name)
		assertEquals((safPath / "YWJjZAd:album%2Fa").toString(), safFolder.location)
		assertEquals((safPath / "YWJjZAd:album%2Fa" / "ZWZnf:track%2F1.mp3").toString(), safFile.location)
		assertEquals("file://${encodeId(safRoot.name)}/YWJjZAd:album%252Fa/ZWZnf:track%252F1.mp3", safFile.id)
		FileMediaProvider.removeRoot(safRoot)
	}
}
