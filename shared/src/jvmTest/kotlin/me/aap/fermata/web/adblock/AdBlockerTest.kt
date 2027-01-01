package me.aap.fermata.web.adblock

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import me.aap.fermata.core.prefs.FilePrefStore
import me.aap.fermata.web.AdBlockNative
import me.aap.fermata.web.inferRequestType
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toOkioPath
import okio.buffer

private class FakeNative(var buildOk: Boolean = true) : AdBlockNative {
	var builds = 0

	override fun build(lists: Array<String>, trusted: Array<String>, resources: String) = buildOk.also { builds++ }

	override fun load(path: String, resources: String) = true

	override fun save(path: String) = true

	override fun blocked(url: String, source: String, kind: String, method: String) = "ads" in url

	override fun cosmetics(url: String) = "{}"

	override fun hidden(request: String) = "[]"
}

class AdBlockerTest {
	private val fs = FileSystem.SYSTEM
	private val dir = Files.createTempDirectory("adblock").toOkioPath()
	private val native = FakeNative()
	private var clock = 1_000_000_000_000L
	private val seen = mutableListOf<String?>()
	private var fetch: (Path) -> Fetched = { target ->
		fs.sink(target).buffer().use { it.writeUtf8("||ads^") }
		Fetched.Saved("tag", null)
	}
	private val blocker =
		AdBlocker(
			{ native },
			FilePrefStore(dir / "p.cfg", fs),
			dir / "adblock",
			fs,
			{ _, etag, _, target ->
				seen += etag
				fetch(target)
			},
			listOf(FilterList("a", "https://x/a")),
			{ "[]" },
			{ clock }
		)
	private val ad = "https://ads.test/x.js"
	private val page = "https://site.test/"

	private fun blocked() = !blocker.allow(ad, page, "script", "GET")

	@Test
	fun allowsUntilLoaded() = runBlocking {
		assertFalse(blocked())
		blocker.update()
		assertTrue(blocked())
	}

	@Test
	fun allowlistedSiteIsAllowed() = runBlocking {
		blocker.update()
		blocker.toggleSite(page)
		assertFalse(blocked())
		assertEquals(null, blocker.pageRules(page, page))
		blocker.toggleSite(page)
		assertTrue(blocked())
	}

	@Test
	fun throttlesWeeklyAndSendsEtag() = runBlocking {
		blocker.update()
		blocker.update()
		assertEquals(listOf<String?>(null), seen)
		clock += 8 * 24 * 3600 * 1000L
		fetch = { Fetched.NotModified }
		blocker.update()
		assertEquals(listOf(null, "tag"), seen)
		assertEquals(1, native.builds)
	}

	@Test
	fun missingListIsFetchedWithoutEtagDespiteThrottle() = runBlocking {
		blocker.update()
		fs.delete(dir / "adblock" / "a.txt")
		blocker.update()
		assertEquals(listOf<String?>(null, null), seen)
		assertEquals(2, native.builds)
	}

	@Test
	fun failedUpdateKeepsEngineAndRetries() = runBlocking {
		blocker.update()
		clock += 8 * 24 * 3600 * 1000L
		fetch = { error("offline") }
		blocker.update()
		assertTrue(blocked())
		assertEquals(1, native.builds)
		blocker.update()
		assertEquals(3, seen.size)
	}

	@Test
	fun failedBuildLeavesNoEngine() = runBlocking {
		native.buildOk = false
		blocker.update()
		assertFalse(fs.exists(dir / "adblock" / "a.tmp"))
		assertEquals(1, native.builds)
	}

	@Test
	fun failedBuildKeepsOldValidators() = runBlocking {
		blocker.update()
		clock += 8 * 24 * 3600 * 1000L
		fetch = { target ->
			fs.sink(target).buffer().use { it.writeUtf8("||ads2^") }
			Fetched.Saved("tag2", null)
		}
		native.buildOk = false
		blocker.update()
		blocker.update()
		assertEquals(listOf(null, "tag", "tag"), seen)
	}

	@Test
	fun infersRequestTypes() {
		assertEquals("stylesheet", inferRequestType("https://a/b", "text/css,*/*"))
		assertEquals("script", inferRequestType("https://a/b.js?x=1.png", "*/*"))
		assertEquals("image", inferRequestType("https://a/b", "image/avif"))
		assertEquals("other", inferRequestType("https://a.com/", null))
	}
}
