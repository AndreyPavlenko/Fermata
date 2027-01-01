package me.aap.fermata.nav

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.modules.SerializersModule

interface NavStore {
	fun load(): String?

	fun save(value: String)

	fun flush() = Unit
}

/**
 * Back stacks of the [launchers] and of the [SYSTEM] pages. The order of all launchers ever shown is kept:
 * a hidden launcher keeps its position and stack, a new one is appended.
 */
class Navigator(
	private val store: NavStore,
	routeSerializers: SerializersModule,
	launchers: List<Launcher> = emptyList(),
	defaultOrder: List<String> = emptyList()
) {
	/** The active launchers in the home order. */
	val launchers: SnapshotStateList<Launcher> = mutableStateListOf()
	val stacks: Map<String, List<Route>>
		get() = mutableStacks.filterKeys { it == SYSTEM || it in active }.mapValues { it.value.toList() }
	private val mutableStacks = linkedMapOf<String, SnapshotStateList<Route>>()
	private val order = ArrayList<String>()
	private var active = emptyMap<String, Launcher>()
	var current: String? by mutableStateOf(null)
		private set
	private var systemReturn: String? = null
	val currentStack: List<Route>?
		get() = current?.let(mutableStacks::get)?.toList()

	private val json =
		Json {
			serializersModule = routeSerializers
			classDiscriminator = "type"
		}

	init {
		restore(defaultOrder)
		update(launchers)
	}

	/** Shows the active [launchers]; a stack whose root is not the launcher root anymore is reset. */
	fun update(launchers: List<Launcher>) {
		active = launchers.associateBy(Launcher::id)
		launchers.forEach { if (it.id !in order) order += it.id }
		this.launchers.clear()
		this.launchers.addAll(order.mapNotNull(active::get))
		launchers.forEach { l ->
			if (mutableStacks[l.id]?.firstOrNull() != l.root) mutableStacks[l.id] = mutableStateListOf(l.root)
		}
		if (current != SYSTEM && current !in active) current = null
		if (systemReturn !in active) systemReturn = null
		persist()
	}

	/** The launcher showing the media of the provider [scheme]. */
	fun launcherOf(scheme: String): Launcher? = launchers.firstOrNull { it.root == MediaRoute("$scheme://") }

	fun open(id: String) {
		val launcher = active[id] ?: return
		mutableStacks.remove(SYSTEM)
		systemReturn = null
		val _ = mutableStacks.getOrPut(id) { mutableStateListOf(launcher.root) }
		current = id
		persist()
	}

	fun home() {
		if (current == null) return
		mutableStacks.remove(SYSTEM)
		current = null
		systemReturn = null
		persist()
	}

	fun push(route: Route) {
		val systemRoute = route is SettingsRoute || route is LogRoute
		val stackId = if (systemRoute || current == null) SYSTEM else current!!
		if (stackId == SYSTEM && current != SYSTEM) systemReturn = current
		val stack = mutableStacks.getOrPut(stackId) { mutableStateListOf() }
		// A page already open is returned to, e.g. by a breadcrumb: NavDisplay keys must be unique.
		val i = stack.indexOf(route)
		if (i < 0) stack.add(route) else stack.removeRange(i + 1, stack.size)
		current = stackId
		persist()
	}

	/** Whether [pop] has something to close: a system page is, even the only one. */
	val canPop get() = current == SYSTEM || currentStack.orEmpty().size > 1

	fun pop(): Boolean {
		val stack = current?.let(mutableStacks::get) ?: return false
		if (current == SYSTEM && stack.size <= 1) {
			stack.clear()
			current = systemReturn
			systemReturn = null
			persist()
			return true
		}
		if (stack.size <= 1) return false
		stack.removeAt(stack.lastIndex)
		persist()
		return true
	}

	fun back(): Boolean {
		if (pop()) return true
		if (current == null) return false
		current = null
		persist()
		return true
	}

	fun replaceStack(id: String, routes: List<Route>) {
		val root = active[id]?.root ?: return
		val stack = mutableStacks.getOrPut(id) { mutableStateListOf() }
		stack.clear()
		stack.add(root)
		stack.addAll(routes.filterNot { it == root })
		persist()
	}

	/** Removes an unrenderable [route] from the current stack; a broken root drops the whole stack. */
	fun drop(route: Route) {
		val id = current ?: return
		val stack = mutableStacks[id] ?: return
		if (stack.firstOrNull() == route) {
			mutableStacks.remove(id)
			current = systemReturn.takeIf { id == SYSTEM }
			systemReturn = null
		} else {
			stack.removeAll { it == route }
		}
		persist()
	}

	fun replaceTop(route: Route) {
		val stack = currentStack ?: return
		if (stack.isEmpty()) {
			push(route)
		} else {
			mutableStacks.getValue(current!!)[stack.lastIndex] = route
			persist()
		}
	}

	/** Moves the shown launcher [from] to the position of the shown launcher [to]. */
	fun moveLauncher(from: Int, to: Int) {
		if (from !in launchers.indices || to !in launchers.indices || from == to) return
		val moved = launchers[from].id
		val target = launchers[to].id
		order.remove(moved)
		order.add(order.indexOf(target) + if (to > from) 1 else 0, moved)
		launchers.add(to, launchers.removeAt(from))
		persist()
	}

	fun flush() = store.flush()

	private fun persist() {
		val snapshot =
			StoredNavigation(
				version = VERSION,
				order = order.toList(),
				stacks = mutableStacks.mapValues { (_, stack) -> json.encodeToJsonElement(RouteListSerializer, stack.toList()) },
				current = current,
				systemReturn = systemReturn
			)
		store.save(json.encodeToString(snapshot))
	}

	private fun restore(defaultOrder: List<String>) {
		val root = store.load()?.let { runCatching { json.parseToJsonElement(it).jsonObject }.getOrNull() }
		val ids =
			runCatching {
				when (root?.get("version")?.jsonPrimitive?.intOrNull) {
					VERSION -> {
						root.getValue("order").jsonArray.map { it.jsonPrimitive.content }
					}

					// Version 1 stored the sections as {id, type, title, icon}: only the ids are kept.
					1 -> {
						root.getValue("sections").jsonArray.map {
							it.jsonObject
								.getValue("id")
								.jsonPrimitive.content
						}
					}

					else -> {
						null
					}
				}
			}.getOrNull()
		if (root == null || ids == null) {
			order += defaultOrder.distinct()
			return
		}
		order += ids.distinct()
		(root["stacks"] as? JsonObject).orEmpty().forEach { (id, encoded) ->
			if (id !in order) return@forEach
			val routes = runCatching { json.decodeFromJsonElement(RouteListSerializer, encoded) }.getOrNull() ?: return@forEach
			mutableStacks[id] = mutableStateListOf(*routes.filterNot { it is TransientRoute }.toTypedArray())
		}
		// System routes are transient; restoring their parent could reactivate a saved player route.
		current = root["current"]?.jsonPrimitive?.contentOrNull?.takeIf { it != SYSTEM }
	}

	companion object {
		const val SYSTEM = "system"
		private const val VERSION = 2
	}
}

@Serializable
private data class StoredNavigation(
	val version: Int,
	val order: List<String>,
	val stacks: Map<String, JsonElement>,
	val current: String?,
	val systemReturn: String? = null
)
