package me.aap.fermata.nav

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateObserver
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.ic_folders
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.modules.subclass

class NavigatorTest {
	@Test
	fun retainsStacksAndBackReturnsHomeAtRoot() {
		val navigator = navigator()
		navigator.open("folders")
		navigator.push(TestRoute("subfolder"))
		navigator.home()
		navigator.open("tv")
		navigator.open("folders")

		assertEquals(listOf<Route>(TestRoute("folders"), TestRoute("subfolder")), navigator.currentStack?.toList())
		assertTrue(navigator.back())
		assertEquals(listOf<Route>(TestRoute("folders")), navigator.currentStack?.toList())
		assertTrue(navigator.back())
		assertEquals(null, navigator.current)
		assertFalse(navigator.back())
	}

	@Test
	fun systemPageOpenedFromHomeCanBeClosed() {
		val navigator = navigator()
		navigator.open("folders")
		assertFalse(navigator.canPop)
		navigator.home()
		assertFalse(navigator.canPop)
		navigator.push(TestRoute("download"))
		assertTrue(navigator.canPop)
		assertTrue(navigator.pop())
		assertEquals(null, navigator.current)
	}

	@Test
	fun currentStackObservesPushAndPop() {
		val navigator = navigator()
		navigator.open("folders")
		val observer = SnapshotStateObserver { it() }
		var invalidations = 0
		observer.start()
		observer.observeReads(this, { invalidations++ }) { navigator.currentStack }

		navigator.push(TestRoute("player"))
		Snapshot.sendApplyNotifications()
		assertEquals(1, invalidations)
		observer.observeReads(this, { invalidations++ }) { navigator.currentStack }
		navigator.back()
		assertEquals(listOf<Route>(TestRoute("folders")), navigator.currentStack)
		observer.stop()
	}

	@Test
	fun persistsLaunchersAndStacks() {
		val store = MemoryNavStore()
		val first = navigator(store)
		first.open("folders")
		first.push(TestRoute("subfolder"))
		first.moveLauncher(0, 1)

		val restored = navigator(store)
		assertEquals(listOf("playlists", "folders"), restored.launchers.take(2).map { it.id })
		assertEquals(first.launchers.toList(), restored.launchers.toList())
		assertEquals(first.stacks.getValue("folders").toList(), restored.stacks.getValue("folders").toList())
		assertEquals("folders", restored.current)
	}

	@Test
	fun systemRouteDoesNotRestoreOverSectionAfterRestart() {
		val store = MemoryNavStore()
		val first = navigator(store)
		first.open("folders")
		first.push(TestPlayerRoute("last-played"))
		first.push(SettingsRoute)

		val restored = navigator(store)
		assertEquals(null, restored.current)
		assertEquals(listOf<Route>(TestRoute("folders")), restored.stacks.getValue("folders").toList())
		assertFalse(restored.back())
	}

	@Test
	fun addonSettingsPushedViaSettingsStayOnSystemAndDoNotPersistInSection() {
		val store = MemoryNavStore()
		val first = navigator(store)
		first.open("tv")
		val addonRoute = TestRoute("auto-install")
		first.push(SettingsRoute)
		first.push(AddonsRoute)
		first.push(addonRoute)

		assertEquals(Navigator.SYSTEM, first.current)
		assertEquals(listOf<Route>(SettingsRoute, AddonsRoute, addonRoute), first.stacks.getValue(Navigator.SYSTEM))
		assertEquals(listOf<Route>(TestRoute("tv")), first.stacks.getValue("tv"))

		val restored = navigator(store)
		assertEquals(null, restored.current)
		assertEquals(null, restored.stacks[Navigator.SYSTEM])
		assertEquals(listOf<Route>(TestRoute("tv")), restored.stacks.getValue("tv"))

		assertTrue(first.back())
		assertEquals(listOf<Route>(SettingsRoute, AddonsRoute), first.currentStack)
		assertTrue(first.back())
		assertEquals(listOf<Route>(SettingsRoute), first.currentStack)
		assertTrue(first.back())
		assertEquals("tv", first.current)
		assertEquals(listOf<Route>(TestRoute("tv")), first.currentStack)
	}

	@Test
	fun systemRoutePushedAgainReturnsToItWithoutDuplicates() {
		val navigator = navigator(MemoryNavStore())
		navigator.open("tv")
		val addonRoute = TestRoute("auto-install")
		navigator.push(SettingsRoute)
		navigator.push(AddonsRoute)
		navigator.push(TestRoute("other"))
		listOf(SettingsRoute, AddonsRoute, addonRoute).forEach(navigator::push)

		assertEquals(listOf<Route>(SettingsRoute, AddonsRoute, addonRoute), navigator.currentStack)
		assertTrue(navigator.back())
		assertTrue(navigator.back())
		assertTrue(navigator.back())
		assertEquals("tv", navigator.current)
	}

	@Test
	fun ancestorPushedAgainIsReturnedTo() {
		val navigator = navigator(MemoryNavStore())
		navigator.open("tv")
		listOf("group", "subgroup", "channels").forEach { navigator.push(TestRoute(it)) }

		navigator.push(TestRoute("group"))
		assertEquals(listOf<Route>(TestRoute("tv"), TestRoute("group")), navigator.currentStack)
		navigator.push(TestRoute("tv"))
		assertEquals(listOf<Route>(TestRoute("tv")), navigator.currentStack)
		assertFalse(navigator.canPop)
	}

	@Test
	fun corruptDataResetsToDefaults() {
		val store = MemoryNavStore("not-json")
		val navigator = navigator(store)

		assertEquals(launchers, navigator.launchers.toList())
		assertEquals(listOf<Route>(TestRoute("folders")), navigator.stacks.getValue("folders").toList())
		assertEquals(null, navigator.current)
	}

	@Test
	fun corruptStackResetsOnlyThatSection() {
		val store = MemoryNavStore()
		val first = navigator(store)
		first.open("folders")
		first.push(TestRoute("subfolder"))
		first.open("tv")
		first.push(TestRoute("group"))

		val saved = Json.parseToJsonElement(requireNotNull(store.value)).jsonObject
		val stacks = saved.getValue("stacks").jsonObject.toMutableMap()
		stacks["folders"] = Json.parseToJsonElement("[{\"type\":\"unknown\"}]")
		store.value =
			buildJsonObject {
				saved.forEach { (key, value) -> put(key, value) }
				put("stacks", JsonObject(stacks))
			}.toString()

		val restored = navigator(store)
		assertEquals(listOf<Route>(TestRoute("folders")), restored.stacks.getValue("folders").toList())
		assertEquals(listOf<Route>(TestRoute("tv"), TestRoute("group")), restored.stacks.getValue("tv").toList())
	}

	@Test
	fun replaceTopAndUnknownRouteResetOnlyItsStack() {
		val store = MemoryNavStore()
		val first = navigator(store)
		first.open("folders")
		first.push(TestRoute("subfolder"))
		first.replaceTop(TestRoute("replacement"))
		assertEquals(listOf<Route>(TestRoute("folders"), TestRoute("replacement")), first.currentStack)

		val json = Json.parseToJsonElement(requireNotNull(store.value)).jsonObject
		val stacks = json.getValue("stacks").jsonObject.toMutableMap()
		stacks["folders"] = Json.parseToJsonElement("\"not-a-route-list\"")
		store.value =
			buildJsonObject {
				json.forEach { (key, value) -> put(key, value) }
				put("stacks", JsonObject(stacks))
			}.toString()
		val restored = navigator(store)
		assertEquals(listOf<Route>(TestRoute("folders")), restored.stacks.getValue("folders"))
		assertEquals(listOf<Route>(TestRoute("tv")), restored.stacks.getValue("tv"))
	}

	@Test
	fun restoreAndReplaceStackAlwaysKeepSectionRoot() {
		val store = MemoryNavStore()
		val first = navigator(store)
		first.replaceStack("folders", listOf(TestRoute("subfolder"), TestRoute("player")))
		assertEquals(
			listOf<Route>(TestRoute("folders"), TestRoute("subfolder"), TestRoute("player")),
			first.stacks.getValue("folders")
		)

		val restored = navigator(store)
		restored.open("folders")
		assertTrue(restored.back())
		assertEquals(listOf<Route>(TestRoute("folders"), TestRoute("subfolder")), restored.currentStack)
		assertTrue(restored.back())
		assertEquals(listOf<Route>(TestRoute("folders")), restored.currentStack)
		assertTrue(restored.back())
		assertEquals(null, restored.current)
	}

	@Test
	fun storesRouteListsAsJsonArrays() {
		val store = MemoryNavStore()
		val nav = navigator(store)
		nav.open("folders")
		nav.push(TestRoute("subfolder"))
		val stack =
			Json
				.parseToJsonElement(requireNotNull(store.value))
				.jsonObject
				.getValue("stacks")
				.jsonObject
				.getValue("folders")
		assertEquals(2, stack.toString().count { it == '{' })
	}

	@Test
	fun dropRemovesRouteAndBrokenRootStack() {
		val nav = navigator()
		nav.open("folders")
		nav.push(TestRoute("bad"))
		nav.drop(TestRoute("bad"))
		assertEquals(listOf<Route>(TestRoute("folders")), nav.currentStack)
		nav.drop(TestRoute("folders"))
		assertEquals(null, nav.current)
		nav.open("folders")
		assertEquals(listOf<Route>(TestRoute("folders")), nav.currentStack)
	}

	@Test
	fun migratesVersion1KeepingTheOrder() {
		val store =
			MemoryNavStore(
				"""{"version":1,"sections":[
				{"id":"tv","type":"Tv","title":"TV","icon":{"type":"me.aap.fermata.navigation.IconRef.Res","name":"ic_tv"}},
				{"id":"folders","type":"Folders","title":"Folders","icon":{"type":"me.aap.fermata.navigation.IconRef.Res","name":"x"}},
				{"id":"gone","type":"Removed","title":"Gone","icon":{"type":"x","name":"x"}}],
				"stacks":{"folders":[{"type":"test","value":"folders"},{"type":"test","value":"sub"}]},"current":"folders"}"""
			)
		val nav = navigator(store)
		assertEquals(listOf("tv", "folders", "playlists", "browser", "search", "felex"), nav.launchers.map { it.id })
		assertEquals(listOf<Route>(TestRoute("folders"), TestRoute("sub")), nav.currentStack)
	}

	@Test
	fun hiddenLauncherKeepsPositionAndStack() {
		val store = MemoryNavStore()
		val nav = navigator(store)
		nav.replaceStack("tv", listOf(TestRoute("group")))
		nav.open("tv")
		nav.update(launchers.filterNot { it.id == "tv" })
		assertEquals(null, nav.current)
		assertFalse(nav.launchers.any { it.id == "tv" })
		nav.update(launchers + launcher("new"))
		assertEquals(launchers.map { it.id } + "new", nav.launchers.map { it.id })
		assertEquals(listOf<Route>(TestRoute("tv"), TestRoute("group")), nav.stacks.getValue("tv"))
		assertEquals(nav.launchers.toList(), navigator(store, launchers + launcher("new")).launchers.toList())
	}

	@Test
	fun staleRootResetsTheStack() {
		val store = MemoryNavStore()
		navigator(store).replaceStack("tv", listOf(TestRoute("group")))
		val changed = launchers.map { if (it.id == "tv") it.copy(root = TestRoute("tv2")) else it }
		assertEquals(listOf<Route>(TestRoute("tv2")), navigator(store, changed).stacks.getValue("tv"))
	}

	@Test
	fun findsTheLauncherOfAProviderScheme() {
		val nav = navigator(launchers = launchers + launcher("files").copy(root = MediaRoute("file://")))
		assertEquals("files", nav.launcherOf("file")?.id)
		assertEquals(null, nav.launcherOf("tv"))
	}

	private val launchers = listOf("folders", "playlists", "tv", "browser", "search", "felex").map(::launcher)

	private fun launcher(id: String) = Launcher(id, id, IconRef.Res(Res.drawable.ic_folders), TestRoute(id))

	private fun navigator(store: MemoryNavStore = MemoryNavStore(), launchers: List<Launcher> = this.launchers) =
		Navigator(
			store = store,
			routeSerializers =
				routeSerializers {
					subclass(TestRoute::class, TestRoute.serializer())
					subclass(TestPlayerRoute::class, TestPlayerRoute.serializer())
				},
			launchers = launchers
		)

	private class MemoryNavStore(var value: String? = null) : NavStore {
		override fun load() = value

		override fun save(value: String) {
			this.value = value
		}
	}

	@Serializable
	@SerialName("test")
	private data class TestRoute(val value: String) : Route

	@Serializable
	private data class TestPlayerRoute(val value: String) : TransientRoute
}
