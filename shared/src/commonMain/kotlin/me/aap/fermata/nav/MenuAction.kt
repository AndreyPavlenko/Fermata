package me.aap.fermata.nav

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.filled.Coffee
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Link
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.graphics.vector.ImageVector
import me.aap.fermata.BuildConfig

data class MenuAction(val id: String, val label: String, val icon: ImageVector, val onClick: () -> Unit)

data class MenuCallbacks(
	val playUrl: () -> Unit,
	val lastPlayed: () -> Unit,
	val donate: () -> Unit,
	val exit: () -> Unit
)

/** Home and Settings are not here: the navigation rail/bar has them. */
fun menuDefaults(callbacks: MenuCallbacks): List<MenuAction> = buildList {
	add(MenuAction("play-url", "Play URL", Icons.Filled.Link, callbacks.playUrl))
	add(MenuAction("last-played", "Last played", Icons.Filled.History, callbacks.lastPlayed))
	if (BuildConfig.DONATE) add(MenuAction("donate", "Coffee for the developer", Icons.Filled.Coffee, callbacks.donate))
	add(MenuAction("exit", "Exit", Icons.AutoMirrored.Filled.ExitToApp, callbacks.exit))
}

class MenuActionRegistry {
	private val sources = mutableStateListOf<State<List<MenuAction>>>()
	val actions: List<MenuAction> get() = sources.flatMap { it.value }

	fun add(source: State<List<MenuAction>>) = sources.add(source)

	fun remove(source: State<List<MenuAction>>) = sources.remove(source)
}

val LocalMenuActionRegistry = compositionLocalOf<MenuActionRegistry?> { null }

@Composable
fun ProvideMenuActions(vararg actions: MenuAction, content: @Composable () -> Unit = {}) {
	val registry = LocalMenuActionRegistry.current
	val latest = rememberUpdatedState(actions.toList())
	if (registry != null) {
		DisposableEffect(registry) {
			registry.add(latest)
			onDispose { registry.remove(latest) }
		}
	}
	content()
}
