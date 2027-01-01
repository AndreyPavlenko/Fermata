package me.aap.fermata.web

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import me.aap.fermata.addons.browser.data.toWebUrl

class WebBindingsTest {
	private val bindings =
		WebBindings().apply {
			add("sum") { args -> JsonPrimitive(args.sumOf { it.jsonPrimitive.int }) }
			add("fail") { error("boom") }
		}

	@Test
	fun returnsResult() = runTest {
		assertEquals("""{"id":7,"result":5}""", bindings.dispatch("""{"id":7,"name":"sum","args":[2,3]}"""))
	}

	@Test
	fun reportsFailures() = runTest {
		assertEquals("""{"id":1,"error":"boom"}""", bindings.dispatch("""{"id":1,"name":"fail","args":[]}"""))
		assertEquals("""{"id":2,"error":"Unknown binding: nope"}""", bindings.dispatch("""{"id":2,"name":"nope"}"""))
		assertTrue("error" in bindings.dispatch("not json"))
	}

	@Test
	fun rejectsForeignOriginsAndFrames() = runTest {
		val restricted =
			WebBindings().apply {
				add("sum") { JsonPrimitive(1) }
				origins = listOf("https://*.youtube.com")
			}
		val call = """{"id":3,"name":"sum","args":[]}"""
		assertEquals("""{"id":3,"result":1}""", restricted.dispatch(call, "https://m.youtube.com", true))
		assertEquals("""{"id":3,"result":1}""", restricted.dispatch(call, "https://youtube.com", true))
		assertTrue("Forbidden" in restricted.dispatch(call, "https://evil.com", true))
		assertTrue("Forbidden" in restricted.dispatch(call, "https://evilyoutube.com", true))
		assertTrue("Forbidden" in restricted.dispatch(call, "http://m.youtube.com", true))
		assertTrue("Forbidden" in restricted.dispatch(call, "https://m.youtube.com", false))
		assertTrue("Forbidden" in restricted.dispatch(call, null, true))
		assertEquals("https://a.b:8", originOf("https://u@a.b:8/x?y"))
	}

	@Test
	fun parsesAddress() {
		assertEquals("https://a.org/x", toWebUrl(" https://a.org/x "))
		assertEquals("https://a.org", toWebUrl("a.org"))
		assertEquals("https://localhost:8080/x", toWebUrl("localhost:8080/x"))
		assertEquals("about:blank", toWebUrl("about:blank"))
		assertEquals("https://duckduckgo.com/?q=foo%20bar", toWebUrl("foo bar"))
		assertTrue(toWebUrl("javascript:alert(1)").startsWith("https://duckduckgo.com/"))
		assertTrue(toWebUrl("file:///etc/passwd").startsWith("https://duckduckgo.com/"))
	}
}
