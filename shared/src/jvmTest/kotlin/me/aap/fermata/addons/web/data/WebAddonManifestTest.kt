package me.aap.fermata.addons.web.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class WebAddonManifestTest {
	private val site =
		""""site":{"entry":"https://www.example.com/","origins":["example.com","*.example.com"],"scripts":["site.js"]}"""
	private val bg = """"background":"bg.js""""

	private fun manifest(vararg fields: String) =
		"{" + (listOf(""""id":"test","api":1,"name":"T"""") + fields).joinToString(",") + "}"

	private fun parse(vararg fields: String) = parseManifest(manifest(*fields))

	private fun invalid(vararg fields: String) {
		val e = assertFailsWith<IllegalArgumentException> { parse(*fields) }
		assertFalse(e is IncompatibleAddonException, e.message)
	}

	private fun tool(t: String) = """"tools":[{"name":"find","description":"Find",$t}]"""

	@Test
	fun api() {
		assertEquals(1, parse(site).api)
		assertIs<IncompatibleAddonException>(
			assertFailsWith<IllegalArgumentException> {
				parseManifest(manifest(site).replace("\"api\":1", "\"api\":${WEB_ADDON_API + 1}"))
			}
		)
		listOf("\"api\":0", "\"api\":\"1\"", "\"api\":1.5", "\"api\":null").forEach { api ->
			val e = assertFailsWith<IllegalArgumentException> { parseManifest(manifest(site).replace("\"api\":1", api)) }
			assertFalse(e is IncompatibleAddonException, api)
		}
		assertFailsWith<IllegalArgumentException> { parseManifest("""{"id":"test","name":"T",$site}""") }
	}

	@Test
	fun ids() {
		listOf("a", "a1", "my-addon", "a" + "b".repeat(62)).forEach { assertTrue(isValidAddonId(it), it) }
		listOf("", "1a", "-a", "a-", "a_b", "A", "a.b", "../x", "a" + "b".repeat(63)).forEach {
			assertFalse(isValidAddonId(it), it)
		}
		assertFailsWith<IllegalArgumentException> { parseManifest(manifest(site).replace("\"test\"", "\"my_addon\"")) }
	}

	@Test
	fun contexts() {
		invalid()
		val app = parse(""""app":{"entry":"ui/index.html"}""")
		assertEquals("app", app.app?.chrome)
		assertEquals(listOf("ui/index.html"), app.paths)
		assertEquals(listOf("bg.js"), parse(bg).background)
		assertEquals(listOf("a.js", "b.js"), parse(""""background":["a.js","b.js"]""").background)
		assertEquals(listOf("site.js", "bg.js"), parse(site, bg).paths)
		invalid(""""app":{"entry":"index.html","chrome":"tv"}""")
		invalid(""""app":{"entry":"../index.html"}""")
		invalid(""""background":"/bg.js"""")
		invalid(""""site":{"entry":"https://other.com/","origins":["example.com"]}""")
		invalid(""""site":{"entry":"https://example.com/","origins":[]}""")
		invalid(""""site":{"entry":"https://example.com/","origins":["https://example.com"]}""")
		invalid(""""site":{"entry":"http://example.com/","origins":["example.com"]}""")
		invalid(site, """"icon":"icon.gif"""")
		invalid(site, """"homepage":"http://example.com"""")
		invalid(site, """"app":{"entry":"index.html"}""")
	}

	@Test
	fun hosts() {
		val m = parse(site, """"hosts":["api.test.org","*.cdn.org","http://192.168.1.10:8096","http://*.lan:8080"]""")
		assertEquals(
			listOf("api.test.org", "*.cdn.org", "http://192.168.1.10:8096", "http://*.lan:8080", "example.com", "*.example.com"),
			m.effectiveHosts
		)
		listOf(
			"https://api.test.org/x",
			"https://a.b.cdn.org/x",
			"https://cdn.org",
			"http://192.168.1.10:8096/x",
			"http://box.lan:8080/",
			"https://www.example.com/x"
		).forEach { assertTrue(m.allowsHost(it), it) }
		listOf(
			"http://api.test.org/x",
			"https://api.test.org:8443/x",
			"https://192.168.1.10:8096/x",
			"http://192.168.1.10:8097/x",
			"https://other.org/",
			"https://api.test.org@other.org/",
			"https://other.org\\@api.test.org/",
			"ftp://api.test.org/",
			"file:///etc/passwd"
		).forEach { assertFalse(m.allowsHost(it), it) }
		assertTrue(m.inOrigins("https://example.com/a"))
		assertFalse(m.inOrigins("http://example.com/a"))
		assertFalse(m.inOrigins("https://api.test.org/"))
		listOf("https://x.org", "ftp://x.org", "x.org/a", "*", "", "com", "*.com", "myserver:8096").forEach {
			invalid(site, """"hosts":["$it"]""")
		}
		parse(site, """"hosts":["http://myserver:8096"]""")
	}

	@Test
	fun originLabels() {
		listOf("com", "*.com", "localhost:8080").forEach {
			invalid(""""site":{"entry":"https://www.example.com/","origins":["example.com","$it"],"scripts":["site.js"]}""")
		}
	}

	@Test
	fun permissions() {
		assertEquals(listOf("microphone"), parse(site, """"permissions":["microphone"]""").permissions)
		invalid(site, """"permissions":["camera"]""")
	}

	@Test
	fun contributions() {
		val m = parse(bg, """"media":{"listed":false},"search":{"title":"S"},"home":{}""")
		assertEquals(false, m.media?.listed)
		assertEquals("S", m.search?.title)
		invalid(site, """"media":{}""")
		invalid(site, """"search":{}""")
		invalid(site, """"home":{}""")
		assertEquals("https://example.com/", parse(site, """"home":{"refresh":"https://example.com/"}""").home?.refresh)
		invalid(site, """"home":{"refresh":"https://other.com/"}""")
		assertEquals(listOf("https://example.com/watch/*"), parse(site, """"links":["https://example.com/watch/*"]""").links)
		listOf(
			"ftp://example.com/*",
			"https://*/x",
			"https://example.*/x",
			"https://*example.com/",
			"https://",
			"https://myserver/x"
		).forEach {
			invalid(site, """"links":["$it"]""")
		}
	}

	@Test
	fun links() {
		val m = parse(site, """"links":["https://*.example.com/*","http://box:8096/w?id=*"]""")
		listOf("https://example.com/", "https://a.b.example.com/x?y", "http://box:8096/w?id=1").forEach {
			assertTrue(m.opens(it), it)
		}
		listOf(
			"https://evil.com/x.example.com/",
			"https://evil.com/?.example.com/",
			"https://example.com.evil.com/",
			"https://a.example.com@evil.com/",
			"http://example.com/",
			"https://example.com",
			"https://example.com\\@evil.com/",
			"http://box:8096/x"
		).forEach { assertFalse(m.opens(it), it) }
	}

	@Test
	fun settings() {
		val m =
			parse(
				site,
				""""settings":[{"key":"q","type":"number","title":"Q","min":1,"max":50,"step":1,"default":10},
				{"key":"n","type":"number","title":"N"},{"key":"p","type":"secret","title":"P"}]"""
			)
		assertEquals(listOf(1.0, null, null), m.settings.map { it.min })
		assertEquals("addon.test.p", m.secretId("p"))
		listOf(
			"""{"key":"q","type":"number","title":"Q","min":5,"max":1}""",
			"""{"key":"q","type":"number","title":"Q","min":0,"max":1,"step":2}""",
			"""{"key":"q","type":"number","title":"Q","min":0,"max":1,"step":0}""",
			"""{"key":"q","type":"number","title":"Q","min":0,"max":2000}""",
			"""{"key":"q","type":"number","title":"Q","min":0,"max":1,"default":2}""",
			"""{"key":"q","type":"number","title":"Q","default":"1"}""",
			"""{"key":"p","type":"secret","title":"P","default":"x"}""",
			"""{"key":"x","type":"color","title":"X"}""",
			"""{"key":"","type":"bool","title":"X"}""",
			"""{"key":"a","type":"bool","title":"A"},{"key":"a","type":"string","title":"A"}"""
		).forEach { invalid(site, """"settings":[$it]""") }
	}

	@Test
	fun tools() {
		assertEquals(null, parse(site, tool(""""url":"https://example.com/s?q={q}"""")).tools[0].handler)
		assertEquals("page", parse(site, tool(""""handler":"page"""")).tools[0].handler)
		assertEquals("background", parse(bg, tool(""""handler":"background"""")).tools[0].handler)
		parse(site, tool(""""handler":"background","url":"https://example.com/""""))
		invalid(site, tool(""""handler":"bogus","url":"https://example.com/""""))
		invalid(site, tool(""""handler":"background""""))
		invalid(bg, tool(""""handler":"page""""))
		invalid(site, tool(""""confirm":true"""))
		invalid(site, tool(""""url":"https://other.com/""""))
		invalid(site, tool(""""url":"https://{host}.example.com/""""))
		invalid(site, """"tools":[{"name":"Find","description":"F","handler":"page"}]""")
		invalid(site, """"tools":[{"name":"${"a".repeat(60)}","description":"F","handler":"page"}]""")
		invalid(site, """"tools":[{"name":"find","description":"${"d".repeat(1025)}","handler":"page"}]""")
		invalid(site, """"tools":[{"name":"find","description":"","handler":"page"}]""")
		invalid(
			site,
			"""
			"tools":[{"name":"find","description":"F","handler":"page","parameters":{"type":"object","description":"${"x".repeat(
				8192
			)}"}}]
			""".trimIndent()
		)
		invalid(site, """"tools":[{"name":"find","description":"F","handler":"page","parameters":{"type":"string"}}]""")
	}
}
