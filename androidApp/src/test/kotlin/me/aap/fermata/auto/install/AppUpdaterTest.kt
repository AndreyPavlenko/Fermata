package me.aap.fermata.auto.install

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import me.aap.fermata.core.prefs.PrefStore

internal class MapPrefs : PrefStore() {
	val map = HashMap<String, String>()

	override fun <T> get(key: String, deserializer: (String) -> T) = map[key]?.let(deserializer)

	override fun <T> set(key: String, value: T?, serializer: (T) -> String) {
		if (value == null) map -= key else map[key] = serializer(value)
	}
}

class AppUpdaterTest {
	@Test
	fun versions() {
		assertEquals(0, compareVersions("3.0.1", "v3.0.1"))
		assertEquals(0, compareVersions("3.0", "3.0.0"))
		assertTrue(compareVersions("3.0.10", "3.0.2") > 0)
		assertTrue(compareVersions("2.9.9", "3.0.0") < 0)
		assertTrue(isUpdate("v3.0.10", "3.0.2"))
		assertTrue(isUpdate("v3.1.0", "3.0.9-abc1234"))
		assertFalse(isUpdate("v3.0.1", "3.0.1"))
		assertFalse(isUpdate("v3.0.0", "3.0.1"))
	}

	@Test
	fun hashes() {
		assertTrue(isUpdate("3.0.1-1a2b3c4", "3.0.1-88be27dd"))
		assertTrue(isUpdate("3.0.1-preview-1a2b3c4", "3.0.1-88be27dd"))
		assertFalse(isUpdate("3.0.1-88be27d", "3.0.1-88be27dd"))
		assertFalse(isUpdate("3.0.1-88be27dd", "3.0.1-88be27d"))
		assertFalse(isUpdate("3.0.0-1a2b3c4", "3.0.1-88be27dd"))
		assertFalse(isUpdate("3.0.1-preview", "3.0.1-88be27dd"))
		assertFalse(isUpdate("3.0.1-1a2b3c4", "3.0.1"))
	}

	@Test
	fun select() {
		fun build(version: String, day: Int) = ReleaseInfo("", "", version, "", 0, "2026-12-0${day}T00:00:00Z")
		val release = build("3.0.1-1a2b3c4", 1)
		val pre = build("3.0.1-88be27d", 2)
		val old = build("3.0.0-abcdef1", 3)
		val builds = listOf(old, release, pre)
		assertEquals(pre, selectUpdate(builds, "3.0.1-1a2b3c4"))
		assertEquals(pre, selectUpdate(builds, "3.0.0-abcdef1"))
		assertNull(selectUpdate(builds, "3.0.1-88be27dd"))
		assertEquals(release, selectUpdate(listOf(release), "3.0.1-88be27dd"))
		assertNull(selectUpdate(emptyList(), "3.0.1"))
	}

	@Test
	fun checkDue() {
		val now = 10 * CHECK_INTERVAL_MS
		assertTrue(isCheckDue(true, now, 0, 0))
		assertTrue(isCheckDue(true, now, now - CHECK_INTERVAL_MS, 0))
		assertFalse(isCheckDue(true, now, now - 1, 0))
		// Updated since the last check, or the clock was set back.
		assertTrue(isCheckDue(true, now, now - 2, now - 1))
		assertTrue(isCheckDue(true, now, now + 1, 0))
		listOf(0L, now - CHECK_INTERVAL_MS, now - 1, now + 1).forEach { assertFalse(isCheckDue(false, now, it, now)) }
	}

	@Test
	fun autoCheckIsOnByDefault() {
		val prefs = MapPrefs()
		assertTrue(prefs.autoCheck)
		prefs.autoCheck = false
		assertFalse(prefs.autoCheck)
		prefs.autoCheck = true
		assertTrue(prefs.autoCheck)
		assertTrue(prefs.map.isEmpty())
	}

	@Test
	fun releaseAsset() {
		val abi = "arm64-v8a"
		mapOf(
			"Fermata-3.0.1-arm64-v8a.apk" to "3.0.1",
			"Fermata-v3.0.1-arm64-v8a.apk" to "3.0.1",
			"Fermata-3.0.1-1a2b3c4-arm64-v8a.apk" to "3.0.1-1a2b3c4",
			"Fermata-3.0.1-preview-arm64-v8a.apk" to "3.0.1-preview",
			"Fermata-3.0.1-beta.1-1a2b3c4-arm64-v8a.apk" to "3.0.1-beta.1-1a2b3c4"
		).forEach { (name, version) -> assertEquals(version, assetVersion(name, "Fermata", abi)) }
		listOf(
			"FermataCompanion-3.0.1.apk",
			"FermataCompanion-3.0.1-arm64-v8a.apk",
			"Fermata-3.0.1-armeabi-v7a.apk",
			"Fermata-3.0.1-arm64-v8a.aab",
			"Fermata-3.0-arm64-v8a.apk"
		).forEach { assertNull(assetVersion(it, "Fermata", abi), it) }
		assertNull(assetVersion("Fermata-3.0.1-x86.apk", "Fermata", "x86_64"))
		assertEquals("3.0.1", assetVersion("Fermata-3.0.1-x86_64.apk", "Fermata", "x86_64"))
	}

	@Test
	fun companionAsset() {
		mapOf(
			"FermataCompanion-3.0.1.apk" to "3.0.1",
			"FermataCompanion-3.0.1-1a2b3c4.apk" to "3.0.1-1a2b3c4",
			"FermataCompanion-1.0.0-preview.apk" to "1.0.0-preview",
			"Fermata-3.0.1-1a2b3c4-arm64-v8a.apk" to null,
			"FermataCompanion-3.0.1.aab" to null
		).forEach { (name, version) -> assertEquals(version, assetVersion(name, "FermataCompanion", null)) }
	}

	@Test
	fun ownPrefixOnly() {
		val files = listOf("Fermata", "FermataCompanion", "FermataMirror", "FermataMirrorFS")
		listOf(null, "arm64-v8a").forEach { abi ->
			files.forEach { file ->
				val name = "$file-3.0.1-1a2b3c4${abi?.let { "-$it" }.orEmpty()}.apk"
				assertEquals(listOf(file), files.filter { assetVersion(name, it, abi) != null }, name)
			}
		}
	}
}
