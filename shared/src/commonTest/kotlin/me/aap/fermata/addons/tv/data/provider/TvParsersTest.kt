package me.aap.fermata.addons.tv.data.provider

import kotlin.test.Test
import kotlin.test.assertEquals
import okio.Buffer

class TvParsersTest {
	@Test
	fun savedSources() {
		val sources =
			listOf(
				TvSource.M3u(
					"one",
					"News",
					"https://example.org/list.m3u",
					listOf("epg"),
					-2,
					CatchupConfig(true, CatchupMode.Flussonic, true, "?q", 7, -1.5f, true)
				),
				TvSource.Xtream("two", "Live", "https://example.org", "user", "pass", 3, CatchupConfig(true, days = 2))
			)
		assertEquals(sources, TvSource.decode(TvSource.encode(sources)))
		val old =
			TvSource.decode(
				"""[{"id":"old","name":"Old","type":"m3u","url":"url","epg":""},
			{"id":"x","name":"X","type":"xtream","server":"s","user":"u","pass":"p"}]"""
			)
		assertEquals(0, old.first().timeshift)
		assertEquals(CatchupConfig(), old[0].catchup)
		assertEquals(CatchupConfig(days = 0), old[1].catchup)
	}

	@Test
	fun repeatedSourceNames() {
		val saved =
			listOf("A", "A", "A (2)", "B", "A").mapIndexed { i, n -> TvSource.M3u("$i", n, "url$i", emptyList()) } +
				TvSource.Xtream("x", "B", "s", "u", "p")
		val sources = TvSource.decode(TvSource.encode(saved))
		assertEquals(listOf("A", "A (3)", "A (2)", "B", "A (4)", "B (2)"), sources.map { it.name })
		assertEquals(saved.map { it.uid }, sources.map { it.uid })
	}

	@Test
	fun m3u() {
		val h = M3uHeader()
		val e = M3uEntry().apply { reset(h) }
		h.tag(
			"#EXTM3U url-tvg=\"http://a/e1.xml,http://a/e2.xml\" x-tvg-url=\"http://a/e3.xml.gz\" catchup=\"shift\"",
			e,
			true
		)
		e.reset(h)
		h.tag("#EXTINF:-1 tvg-id=\"ch.1\" tvg-logo=\"l.png\" group-title=\"News, World\",Channel = 1", e, false)
		h.tag("#EXTGRP:Other", e, false)
		assertEquals(listOf("http://a/e1.xml", "http://a/e2.xml", "http://a/e3.xml.gz"), h.epgUrls.toList())
		assertEquals("Channel = 1", e.name)
		assertEquals(-1, e.duration)
		assertEquals("ch.1", e.tvgId)
		assertEquals("l.png", e.logo)
		assertEquals("Other", e.group)
		assertEquals("shift", e.catchup)
	}

	@Test
	fun m3uCatchup() {
		val h = M3uHeader()
		val e = M3uEntry().apply { reset(h) }
		h.tag("#EXTM3U catchup-type=\"flussonic\" catchup-days=\"3\" catchup-correction=\"1.5\"", e, true)
		e.reset(h)
		assertEquals("flussonic", e.catchup)
		assertEquals("3", e.catchupDays)
		assertEquals("1.5", e.catchupCorrection)
		h.tag("#EXTINF:-1 catchup-type=\"xc\" catchup-correction=\"-2\",A", e, false)
		assertEquals("xc", e.catchup)
		assertEquals("-2", e.catchupCorrection)
		e.reset(h)
		h.tag("#EXTINF:-1 catchup-type=\"xc\" catchup=\"shift\",B", e, false)
		assertEquals("shift", e.catchup)
	}

	@Test
	fun xml() {
		val out = StringBuilder()
		Buffer()
			.writeUtf8(
				"""<?xml version="1.0"?><!DOCTYPE tv SYSTEM "xmltv.dtd"><!-- c -->
			<tv><programme start="1" channel="a&amp;b"><title>T &#x1F600;<![CDATA[<x>]]></title><icon src='i'/></programme></tv>"""
			).parseXml(
				object : XmlHandler {
					override var wantText = false

					override fun start(name: String, attrs: Map<String, String>) {
						out.append("<$name$attrs>")
						wantText = name == "title"
					}

					override fun end(name: String) {
						out.append("</$name>")
						wantText = false
					}

					override fun text(t: String) {
						out.append(t)
					}
				}
			)
		assertEquals(
			"<tv{}><programme{start=1, channel=a&b}><title{}>T \uD83D\uDE00<x></title><icon{src=i}></icon></programme></tv>",
			out.toString()
		)
	}
}
