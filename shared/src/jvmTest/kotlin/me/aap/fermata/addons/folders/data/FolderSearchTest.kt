package me.aap.fermata.addons.folders.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.aap.fermata.core.service.MediaMeta
import me.aap.fermata.media.Browsable
import me.aap.fermata.media.Media
import me.aap.fermata.media.Playable

class SearchTest {
	private class Dir(override val name: String, vararg val items: Media) : Browsable {
		override val parent: Browsable? = null

		override suspend fun children() = items.toList()
	}

	private class File(override val name: String, val artist: String) : Playable {
		override val parent: Browsable? = null

		override suspend fun url() = name
	}

	private val root =
		Dir(
			"",
			Dir("Music", Dir("Rock", File("a.mp3", "Queen")), File("b.mp3", "Abba")),
			Dir("Video", File("c.mp4", "Queen"))
		)

	private fun find(folder: String = "", title: String = "", subtitle: String = "") = runBlocking {
		searchFolders(root, FolderQuery(folder, title, subtitle)) {
			MediaMeta(it.name.uppercase(), null, null, 0L, null, false, (it as File).artist)
		}.toList()
			.map(Media::name)
	}

	@Test
	fun folders() {
		assertEquals(listOf("Music", "Rock", "Video"), find())
		assertEquals(listOf("Rock"), find("ro"))
		assertEquals(listOf("a.mp3", "c.mp4"), find(subtitle = "queen"))
		assertEquals(listOf("a.mp3"), find("music", subtitle = "QUEEN"))
		assertEquals(listOf("b.mp3"), find("mus", "B."))
	}
}
