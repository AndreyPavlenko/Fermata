package me.aap.fermata.addons.web

import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import me.aap.fermata.addons.web.data.WebAddonMediaProvider
import me.aap.fermata.addons.web.data.WebPlayable
import me.aap.fermata.addons.web.data.WebPlayer
import me.aap.fermata.addons.web.data.parseManifest
import me.aap.fermata.addons.web.data.webMedia
import me.aap.fermata.core.prefs.FilePrefStore
import me.aap.fermata.media.Archived
import me.aap.fermata.media.Browsable
import me.aap.fermata.media.MediaLib
import me.aap.fermata.media.Playable
import okio.FileSystem
import okio.Path.Companion.toPath

class WebAddonMediaProviderTest {
	private val calls = mutableListOf<String>()
	private val responses = mutableMapOf<String, String>()

	private val path = createTempDirectory().toString().toPath() / "tv.cfg"
	private var prefs: FilePrefStore? = null

	/** On a new store of the flushed file: a new provider is the restarted addon. */
	private fun provider(
		manifest: String =
			"""{"id":"tv","api":1,"name":"TV","background":"bg.js","media":{"title":"Channels"},"search":{}}"""
	) = WebAddonMediaProvider(
		parseManifest(manifest),
		FilePrefStore(path, FileSystem.SYSTEM).also {
			prefs?.flush()
			prefs =
				it
		},
		WebPlayer {}
	) { ns, method, args ->
		val key = "$ns.$method$args"
		calls += key
		(responses[key] ?: responses["$ns.$method"])?.let(Json::parseToJsonElement) ?: JsonNull as JsonElement
	}

	@Test
	fun mapping() = runTest {
		// The root is passed as null: the handler options are always last.
		responses["media.children[null]"] =
			"""[{"id":"f/1","title":"F","kind":"folder"},{"id":"a","title":"A","url":"http://10.0.0.1/a.ts","live":true,"kind":"audio"},
				{"id":"c","title":"C","archived":true,"live":true},{"id":"bad","title":"B","url":"file:///a"}]"""
		responses["media.children[\"f/1\"]"] =
			"""[{"id":"v","title":"V","url":"https://x/v.mp4","headers":{"Referer":"https://x/"}}]"""
		val p = provider()
		assertEquals("addon-tv" to "Channels", p.scheme to p.name)
		val (f, a, c) = p.children().also { assertEquals(3, it.size) }
		assertIs<Browsable>(f)
		assertEquals("addon-tv://f%2F1", f.id)
		val v = assertIs<WebPlayable>(f.children().single())
		assertEquals(f, v.parent)
		assertEquals("https://x/v.mp4" to mapOf("Referer" to "https://x/"), v.url() to v.headers())
		assertIs<Playable>(a)
		assertFalse(a is Archived)
		assertTrue(a.live)
		assertEquals("http://10.0.0.1/a.ts", a.url())
		assertEquals(false, p.meta(a)?.isVideo)
		assertNull(p.meta(f))
		assertIs<Archived>(c)
		assertEquals(listOf("media.children[null]", "media.children[\"f/1\"]"), calls)

		responses["media.item[\"f/1\"]"] = """{"id":"f/1","title":"F","kind":"folder"}"""
		assertEquals("addon-tv://f%2F1", p.get("addon-tv://f%2F1")?.id)
		assertNull(p.get("addon-tv://none"))
		assertNull(p.get("addon-x://f%2F1"))
	}

	@Test
	fun lazyResolve() = runTest {
		responses["media.item[\"r\"]"] = """{"id":"r","title":"R"}"""
		responses["media.resolve[\"r\"]"] =
			"""{"url":"https://x/r.m3u8","headers":{"X-A":"1"},"subtitles":[{"url":"https://x/r.vtt","lang":"en"}]}"""
		val r = assertIs<Playable>(provider().get("addon-tv://r"))
		assertEquals(listOf("media.item[\"r\"]"), calls)
		assertEquals("https://x/r.m3u8", r.url())
		assertEquals(mapOf("X-A" to "1"), r.headers())
		assertEquals("en", r.subtitles().single().lang)
		assertEquals(1, calls.count { it.startsWith("media.resolve") })
		// A rejected url, or none.
		listOf("""{"url":"javascript:alert(1)"}""", """{}""", "\"https://x/a\"").forEach { bad ->
			responses["media.item[\"b\"]"] = """{"id":"b","title":"B"}"""
			responses["media.resolve[\"b\"]"] = bad
			val b = provider().get("addon-tv://b") as Playable
			assertTrue(runCatching { b.url() }.isFailure, bad)
		}
	}

	@Test
	fun archive() = runTest {
		responses["media.item[\"c\"]"] = """{"id":"c","title":"C","archived":true,"live":true}"""
		val c = assertIs<Archived>(provider().get("addon-tv://c"))
		responses["media.epg[\"c\",1000]"] = """{"window":86400000.5,"start":900,"end":2000,"title":"News"}"""
		responses["media.epg[\"c\",3000]"] = """{"window":86400000}"""
		responses["media.archive[\"c\",1000]"] = """{"url":"https://x/c?t=900","start":900,"end":2000}"""
		val s = c.program(1000)!!
		assertEquals(Triple(900L, 2000L, "News"), Triple(s.start, s.end, s.title))
		// Reused within the minute while it covers the time.
		assertEquals(900L, c.program(1500)?.start)
		val epgs = { calls.count { it.startsWith("media.epg") } }
		assertEquals(1, epgs())
		assertNull(c.program(3000))
		assertNull(c.program(5000))
		assertEquals(2, epgs())
		assertNull(c.program(60_000))
		assertEquals(3, epgs())
		// A returned span that does not cover the requested time is rejected.
		responses["media.epg[\"c\",120000]"] = """{"start":100000,"end":110000,"title":"Old"}"""
		assertNull(c.program(120_000))
		responses["media.epg"] = """{"window":86400000.5}"""
		assertEquals(86_400_000L, c.archiveWindow())
		val seg = c.archive(1000)
		assertEquals(Triple("https://x/c?t=900", 900L, 2000L), Triple(seg.url, seg.start, seg.end))
		responses["media.archive[\"c\",1000]"] = """{"url":"file:///c","start":900,"end":2000}"""
		assertFailsWith<IllegalArgumentException> { c.archive(1000) }
	}

	@Test
	fun search() = runTest {
		responses["search.query[\"q\"]"] = """[{"id":"s","title":"S","url":"https://x/s.mp4"},{"id":"","title":"bad"}]"""
		val p = provider()
		val s = p.search!!
		assertEquals("addon-tv" to "TV", s.id to s.title)
		val r = assertIs<WebPlayable>(s.search("q").toList().single())
		assertEquals("addon-tv://s" to p, r.id to r.parent)
		assertNull(provider("""{"id":"m","api":1,"name":"M","background":"bg.js","media":{}}""").search)
	}

	@Test
	fun foundMediaPlaysItsSiblings() = runTest {
		responses["media.item[\"v\"]"] = """{"id":"v","title":"V","url":"https://x/v.mp4","parent":"f"}"""
		responses["media.item[\"f\"]"] = """{"id":"f","title":"F","kind":"folder"}"""
		responses["media.children[\"f\"]"] =
			"""[{"id":"u","title":"U","url":"https://x/u.mp4"},{"id":"v","title":"V","url":"https://x/v.mp4"}]"""
		val p = provider()
		val v = assertIs<WebPlayable>(p.get("addon-tv://v"))
		val f = assertIs<Browsable>(v.parent)
		assertEquals("addon-tv://f" to p, f.id to f.parent)
		assertEquals("addon-tv://u", MediaLib.adjacent(v, false)?.id)
	}

	@Test
	fun queueIsKept() = runTest {
		val item = { id: String ->
			webMedia(Json.parseToJsonElement("""{"id":"$id","title":"$id","url":"https://x/$id.mp4","data":{"n":1}}"""))
		}
		assertEquals("addon-tv://a", provider().play(listOf(item("a"), item("b")), 0).id)
		assertFailsWith<IllegalStateException> { provider().play(listOf(item("c")), 1) }
		// Restarted: the siblings and the data are back, without the background.
		val b = assertIs<WebPlayable>(provider().get("addon-tv://b"))
		assertEquals("https://x/b.mp4" to """{"n":1}""", b.url() to b.media.data.toString())
		assertEquals("addon-tv://a", MediaLib.adjacent(b, false)?.id)
		assertTrue(calls.isEmpty())
	}
}
