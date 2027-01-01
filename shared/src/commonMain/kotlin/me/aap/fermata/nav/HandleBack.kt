package me.aap.fermata.nav

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf

/** Back interceptors of the composed screens, the latest first. */
class BackHandlers {
	private val handlers = ArrayList<() -> Boolean>()

	/** True if an interceptor consumed the back. */
	fun handle(): Boolean = handlers.asReversed().any { it() }

	internal fun add(h: () -> Boolean) = handlers.add(h)

	internal fun remove(h: () -> Boolean) = handlers.remove(h)
}

val LocalBackHandlers = staticCompositionLocalOf { BackHandlers() }

/** Intercepts the app back (key, gesture, Back button) while composed; [onBack] returns false to let it through. */
@Composable
fun HandleBack(onBack: () -> Boolean) {
	val handlers = LocalBackHandlers.current
	val current by rememberUpdatedState(onBack)
	DisposableEffect(handlers) {
		val h = { current() }
		handlers.add(h)
		onDispose { handlers.remove(h) }
	}
}
