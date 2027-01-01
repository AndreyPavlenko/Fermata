package me.aap.fermata.player

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class VideoSurfaceTest {
	private val log = mutableListOf<String>()
	private val created = mutableListOf<VideoSurface>()

	/** Binds as the native player: a window replaced by another one is not detached. */
	private inner class Window(private val name: String, player: Any) {
		val surface =
			VideoSurface(player) {
				log += "+$name"
				object : Player.Attachment {
					override fun detach(timeoutMs: Long) = log.add("-$name")
				}
			}

		fun create() {
			created += surface
			surface.created()
		}

		fun destroy() {
			created -= surface
			surface.destroyed()
		}
	}

	@AfterTest
	fun tearDown() = created.toList().forEach(VideoSurface::destroyed)

	/** The companion's surface stays alive while the other UI is shown. */
	@Test
	fun videoReturnsToTheWindowLeft() {
		val player = Any()
		val companion = Window("companion", player)
		val car = Window("car", player)
		companion.create()
		car.create()
		car.destroy()
		assertEquals(listOf("+companion", "+car", "-car", "+companion"), log)
	}

	@Test
	fun destroyedHiddenWindowKeepsTheVideo() {
		val player = Any()
		val car = Window("car", player)
		val phone = Window("phone", player)
		car.create()
		phone.create()
		car.destroy()
		assertEquals(listOf("+car", "+phone", "-car"), log)
		phone.destroy()
		assertEquals("-phone", log.last())
	}

	@Test
	fun playersDoNotShareWindows() {
		val main = Window("main", Any())
		val pip = Window("pip", Any())
		main.create()
		pip.create()
		pip.destroy()
		assertEquals(listOf("+main", "+pip", "-pip"), log)
	}
}
