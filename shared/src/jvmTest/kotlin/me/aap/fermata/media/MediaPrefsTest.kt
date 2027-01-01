package me.aap.fermata.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.aap.fermata.core.prefs.Level
import me.aap.fermata.core.prefs.PrefStore
import me.aap.fermata.core.prefs.setting
import me.aap.fermata.core.service.MediaMeta
import me.aap.fermata.player.AudioLang
import me.aap.fermata.player.AudioSelector
import me.aap.fermata.player.AudioTrack
import me.aap.fermata.player.SubTrack
import me.aap.fermata.player.SubTrackPref
import me.aap.fermata.player.TrackId
import me.aap.fermata.player.TrackRef
import me.aap.fermata.player.restore
import me.aap.fermata.player.sig
import me.aap.fermata.player.text

class MediaPrefsTest {
	private class MemStore : PrefStore() {
		val map = HashMap<String, String>()

		override fun <T> get(key: String, deserializer: (String) -> T): T? = map[key]?.let(deserializer)

		override fun <T> set(key: String, value: T?, serializer: (T) -> String) {
			if (value == null) map.remove(key) else map[key] = serializer(value)
		}
	}

	private object Root : MediaProvider {
		override val name = "root"
		override val scheme = "t"

		override suspend fun children() = emptyList<Media>()

		override suspend fun get(id: String): Media? = null

		override suspend fun meta(m: Media): MediaMeta? = null
	}

	private class Dir(override val name: String, override val parent: Browsable) : Browsable {
		override suspend fun children() = emptyList<Media>()
	}

	private class File(override val name: String, override val parent: Browsable) : Playable {
		override suspend fun url() = ""
	}

	private val global = MemStore()
	private val items = MemStore()
	private val prefs = MediaSettings({ global }, { items })
	private val dir = Dir("d", Root)
	private val sub = Dir("s", dir)
	private val file = File("f", sub)
	private val inherit = setting("i", 0)
	private val item = setting("it", 0, Level.Item)
	private val glob = setting("g", 0, Level.Global)
	private val media = setting("m", false, Level.Media)

	@Test
	fun fallsBackThroughLevels() {
		assertEquals(0, prefs[file, inherit])
		prefs.set(null, inherit, 1)
		assertEquals(1, prefs[file, inherit])
		assertNull(prefs.source(file, inherit))
		prefs.set(dir, inherit, 2)
		assertEquals(2, prefs[file, inherit])
		assertSame(dir, prefs.source(file, inherit))
		prefs.set(sub, inherit, 3)
		assertEquals(3, prefs[file, inherit])
		assertEquals(1, prefs[Root, inherit])
	}

	@Test
	fun itemIsNotInherited() {
		prefs.set(dir, item, 5)
		assertEquals(0, prefs[file, item])
		assertEquals(5, prefs[dir, item])
		prefs.set(null, item, 7)
		assertTrue(global.map.isEmpty())
	}

	@Test
	fun globalIgnoresItems() {
		prefs.set(file, glob, 5)
		assertEquals(0, prefs[file, glob])
		prefs.set(null, glob, 6)
		assertEquals(6, prefs[file, glob])
		assertNull(prefs.own(file, glob))
	}

	@Test
	fun mediaHasNoGlobal() {
		prefs.set(null, media, true)
		assertTrue(global.map.isEmpty())
		global.map[media.key] = "true"
		assertEquals(false, prefs[file, media])
		assertNull(prefs.own(null, media))
		prefs.set(dir, media, true)
		assertEquals(true, prefs[file, media])
		assertSame(dir, prefs.source(file, media))
		prefs.set(sub, media, false)
		assertEquals(false, prefs.own(sub, media))
		assertEquals(false, prefs[file, media])
	}

	@Test
	fun defaultIsRemovedOnlyIfAboveMatches() {
		prefs.set(sub, inherit, 0)
		assertNull(prefs.own(sub, inherit))
		prefs.set(dir, inherit, 2)
		prefs.set(sub, inherit, 0)
		assertEquals(0, prefs.own(sub, inherit))
		prefs.set(file, inherit, 4)
		assertEquals(4, prefs.own(file, inherit))
		prefs.set(null, inherit, 0)
		assertTrue(global.map.isEmpty())
		prefs.set(file, item, 3)
		prefs.set(file, item, 0)
		assertNull(prefs.own(file, item))
	}

	@Test
	fun reset() {
		prefs.set(sub, inherit, 3)
		prefs.set(sub, item, 3)
		prefs.reset(sub, inherit)
		assertNull(prefs.own(sub, inherit))
		assertEquals(3, prefs.own(sub, item))
		prefs.reset(sub, item)
		assertTrue(items.map.isEmpty())
	}

	private val audio = listOf(AudioTrack(0, "en", "aac", "Main"), AudioTrack(1, "de", "ac3", "Commentary"))

	private fun autoAudio() = prefs.autoTrack(audio, file, AudioSelector, AudioLang, AudioTrack::text, AudioTrack::lang)

	@Test
	fun selectorLineOrder() {
		assertEquals("de Commentary (ac3)", audio[1].text)
		prefs.set(file, AudioLang, "en")
		prefs.set(file, AudioSelector, "[\n  \n\nmEnT\nMain")
		assertEquals(audio[1], autoAudio())
		prefs.set(file, AudioSelector, "^de ")
		assertEquals(audio[1], autoAudio())
	}

	@Test
	fun nearestMatchingLevel() {
		prefs.set(null, AudioSelector, "aac")
		prefs.set(sub, AudioSelector, "missing")
		prefs.set(sub, AudioLang, "de")
		assertEquals(audio[1], autoAudio())
		assertEquals(audio[0], prefs.autoTrack(audio, file, AudioSelector, null, AudioTrack::text, AudioTrack::lang))
		prefs.set(sub, AudioLang, "fr")
		assertEquals(audio[0], autoAudio())
	}

	@Test
	fun emptyOverridesStopIndependently() {
		prefs.set(null, AudioSelector, "Main")
		prefs.set(sub, AudioLang, "de")
		prefs.set(file, AudioLang, "")
		assertEquals(audio[0], autoAudio())
		prefs.set(file, AudioSelector, "")
		assertNull(autoAudio())
		prefs.reset(file, AudioLang)
		prefs.reset(sub, AudioLang)
		prefs.set(null, AudioLang, "de")
		assertEquals(audio[1], autoAudio())
	}

	@Test
	fun subtitleText() {
		val track = SubTrack(TrackId.embedded(0), "en", name = "Forced")
		assertEquals("en Forced", track.text)
		assertEquals("Forced", track.copy(lang = "Forced").text)
	}

	@Test
	fun restoresTracks() {
		val a = listOf(AudioTrack(0, "en", "aac", ""), AudioTrack(1, "de", "ac3", ""), AudioTrack(2, "fr", "aac", ""))
		val e = TrackId::embedded
		assertEquals(1, a.restore(TrackRef(e(1), a[1].sig)))
		assertEquals(1, a.restore(TrackRef(e(5), a[1].sig)))
		assertNull(a.restore(TrackRef(e(1), "xx")))
		assertNull(a.restore(null))
		val s = listOf(SubTrack(e(0), "en"), SubTrack(e(1), "en", true))
		assertEquals(e(1), s.restore(TrackRef(e(0), s[1].sig)))
		assertNull(s.restore(null))
		// Same-language external files are told apart by their ids.
		val de1 = TrackId.external("http://h/a.de.srt")
		val de2 = TrackId.external("http://h/b.de.srt")
		val ext = listOf(SubTrack(de1, "de", true), SubTrack(de2, "de", true))
		assertEquals(de2, ext.restore(TrackRef(de2, ext[1].sig)))
	}

	@Test
	fun trackRefsPersistTrackIds() {
		val tr = TrackRef(TrackId.translated(TrackId.external("http://h/a.srt"), "de"), "en|true")
		listOf(tr, TrackRef(null), TrackRef(TrackId.Generated), TrackRef(TrackId.embedded(3), "en|true")).forEach {
			prefs.set(file, SubTrackPref, it)
			assertEquals(it, prefs[file, SubTrackPref])
		}
		// Index refs of older versions: off, generated and embedded are kept, the rest is dropped.
		val key = items.map.keys.single()
		val legacy = { v: String ->
			// A media's values are a JSON object of the setting keys.
			items.map[key] = buildJsonObject { put(SubTrackPref.key, v) }.toString()
			prefs[file, SubTrackPref]
		}
		assertEquals(TrackRef(null, ""), legacy("-1|"))
		assertEquals(TrackRef(TrackId.Generated, ""), legacy("-2|"))
		assertEquals(TrackRef(TrackId.embedded(2), "en|true"), legacy("2|en|true"))
		assertNull(legacy("-3|"))
		assertNull(legacy("1000|de|true"))
	}

	@Test
	fun trackIds() {
		val ext = TrackId.external("http://h/a.srt")
		assertTrue(ext.isExternal && ext.value.length == 4 + 16)
		assertEquals(ext, TrackId.external("http://h/a.srt"))
		assertTrue(ext != TrackId.external("http://h/b.srt"))
		// FNV-1a 64 of the empty string is its offset basis.
		assertEquals("ext:cbf29ce484222325", TrackId.external("").value)
		val tr = TrackId.translated(TrackId.embedded(0), "fr")
		assertEquals("tr:emb:0:fr", tr.value)
		assertEquals(TrackId.embedded(0), tr.source)
		assertEquals("fr", tr.lang)
		assertEquals(ext, TrackId.translated(ext, "es").source)
		assertNull(ext.source)
	}
}
