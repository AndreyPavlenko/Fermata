package me.aap.fermata

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/** Each layer may import only from itself and the layers above it; addons must not import each other. */
class LayeringTest {
	private val layers =
		listOf(
			"core",
			"player",
			"media",
			"playback|cast",
			"web",
			"nav",
			"api",
			"addon",
			"download|ui",
			"addons",
			"app|service"
		).map { it.split('|') }

	private fun layer(pkg: String): Int {
		val top = pkg.removePrefix(ROOT).removePrefix(".").substringBefore('.')
		if (top.isEmpty() || top == "BuildConfig") return 0
		return layers.indexOfFirst { top in it }.also { require(it >= 0) { "Unknown layer of $pkg" } }
	}

	private fun addon(pkg: String) = pkg
		.removePrefix("$ROOT.")
		.split('.')
		.takeIf { it[0] == "addons" }
		?.getOrNull(1)

	@Test
	fun importsFollowLayers() {
		val violations =
			File("src")
				.listFiles { f -> f.isDirectory && !f.name.endsWith("Test") }!!
				.flatMap { File(it, "kotlin").walk().filter { f -> f.extension == "kt" } }
				.flatMap { f ->
					val lines = f.readLines()
					val pkg = lines.first { it.startsWith("package ") }.removePrefix("package ").trim()
					lines
						.filter { it.startsWith("import $ROOT.") }
						.map { it.removePrefix("import ").substringBefore(" as ").substringBeforeLast('.') }
						.filter { imp ->
							val wrongAddon = addon(pkg)?.let { a -> addon(imp)?.let { it != a } } == true
							(layer(imp) > layer(pkg) || wrongAddon)
						}.map { "${f.name}: $pkg -> $it" }
				}.distinct()
				.sorted()
		assertEquals(emptyList(), violations, violations.joinToString("\n"))
	}

	private companion object {
		const val ROOT = "me.aap.fermata"
	}
}
