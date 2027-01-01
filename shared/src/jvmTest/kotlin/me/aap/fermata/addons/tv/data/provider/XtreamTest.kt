package me.aap.fermata.addons.tv.data.provider

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import me.aap.fermata.test.installTestPlatform

class XtreamTest {
	@BeforeTest
	fun setUp() = installTestPlatform()

	@Test
	fun loadsLiveMoviesAndSeries() = withServer({ action, params ->
		when (action) {
			"get_live_categories" -> {
				"""[{"category_id":"1","category_name":"News"}]"""
			}

			"get_live_streams" -> {
				"""[{"stream_id":1,"name":"CNN","category_id":"1","stream_icon":"https://i/cnn.png"}]"""
			}

			"get_vod_categories" -> {
				"""[{"category_id":"10","category_name":"Action"}]"""
			}

			"get_vod_streams" -> {
				"""[{"stream_id":10,"name":"Die Hard","category_id":"10","container_extension":"mkv","stream_icon":"https://i/m.jpg"}]"""
			}

			"get_series_categories" -> {
				"""[{"category_id":"20","category_name":"Drama"}]"""
			}

			"get_series" -> {
				"""[{"series_id":20,"name":"Show","category_id":"20","cover":"https://i/s.jpg"},{"series_id":21,"name":"Mini","category_id":"20"}]"""
			}

			"get_series_info" -> {
				when (params["series_id"]) {
					"20" -> {
						"""{"episodes":{"2":[{"id":"202","episode_num":1,"title":"S2E1","container_extension":"mkv"}],""" +
							""""1":[{"id":"201","episode_num":1,"title":"S1E1","container_extension":"mp4"}]}}"""
					}

					"21" -> {
						"""{"episodes":{"1":[{"id":"211","episode_num":1,"title":"","container_extension":"mp4"}]}}"""
					}

					else -> {
						"{}"
					}
				}
			}

			else -> {
				"[]"
			}
		}
	}) { base ->
		runBlocking {
			val src = TvSource.Xtream("id", "MyIPTV", base, "u", "p")
			val p = XtreamProvider(src)
			val cat = p.load()
			assertEquals(listOf("Live TV", "Movies", "Series"), cat.groups.map { it.name })

			val live =
				cat.groups[0]
					.groups
					.single()
					.channels
					.single()
			assertTrue(live.live)
			assertEquals("$base/live/u/p/1.ts", p.info(live).url)

			val movie =
				cat.groups[1]
					.groups
					.single()
					.channels
					.single()
			assertFalse(movie.live)
			assertEquals("$base/movie/u/p/10.mkv", p.info(movie).url)
			assertFalse(p.hasEpg(movie))
			assertNull(p.catchup(movie))
			assertEquals(emptyList(), p.epg(movie))

			val seriesCat = cat.groups[2].groups.single()
			val multi = seriesCat.groups[0]
			val seasons = multi.children().filterIsInstance<TvGroup>()
			assertEquals(listOf("Season 1", "Season 2"), seasons.map { it.name })
			val ep1 = seasons[0].channels.single()
			assertFalse(ep1.live)
			assertEquals("$base/series/u/p/201.mp4", p.info(ep1).url)

			val mini = seriesCat.groups[1]
			val miniEp = mini.children().single() as TvChannel
			assertEquals("Episode 1", miniEp.name)
			assertEquals("$base/series/u/p/211.mp4", p.info(miniEp).url)
		}
	}

	@Test
	fun liveOnlyFallsBackFlatWhenVodUnavailable() = withServer({ action, _ ->
		when (action) {
			"get_live_categories" -> """[{"category_id":"1","category_name":"News"}]"""
			"get_live_streams" -> """[{"stream_id":1,"name":"CNN","category_id":"1"}]"""
			else -> null
		}
	}) { base ->
		runBlocking {
			val src = TvSource.Xtream("id", "LiveOnly", base, "u", "p")
			val cat = XtreamProvider(src).load()
			assertEquals(listOf("News"), cat.groups.map { it.name })
			assertEquals(src, cat.groups.single().parent)
			assertEquals(
				"CNN",
				cat.groups
					.single()
					.channels
					.single()
					.name
			)
		}
	}

	private fun withServer(
		respond: (action: String?, params: Map<String, String>) -> String?,
		block: (base: String) -> Unit
	) {
		val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
		server.createContext("/player_api.php") { ex ->
			val params =
				ex.requestURI.rawQuery
					.orEmpty()
					.split('&')
					.mapNotNull { kv -> kv.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }
					.toMap()
			val body = respond(params["action"], params)
			if (body == null) {
				ex.sendResponseHeaders(500, -1)
			} else {
				val bytes = body.encodeToByteArray()
				ex.responseHeaders.add("Content-Type", "application/json")
				ex.sendResponseHeaders(200, bytes.size.toLong())
				ex.responseBody.use { it.write(bytes) }
			}
		}
		server.start()
		try {
			block("http://127.0.0.1:${server.address.port}")
		} finally {
			server.stop(0)
		}
	}
}
