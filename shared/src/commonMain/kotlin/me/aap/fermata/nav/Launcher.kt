package me.aap.fermata.nav

import org.jetbrains.compose.resources.DrawableResource

/** A home tile with its own back stack. [id] is `<addonId>` or `<addonId>/<key>`. */
data class Launcher(
	val id: String,
	val title: String,
	val icon: IconRef,
	val root: Route,
	val group: LauncherGroup = LauncherGroup.Addon
)

/** The Home section of a [Launcher]: the media libraries or the addons and tools. */
enum class LauncherGroup { Library, Addon }

sealed interface IconRef {
	data class Res(val res: DrawableResource) : IconRef

	/** Encoded PNG/JPEG or Android vector XML, e.g. a JS addon icon. */
	class Image(val load: suspend () -> ByteArray) : IconRef
}
