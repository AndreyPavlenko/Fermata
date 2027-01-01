package me.aap.fermata.mirror

import android.content.ComponentName
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.prefs.Codec
import me.aap.fermata.core.prefs.FilePrefStore

/** Auto: landscape if car surface w > h, else portrait. */
enum class Rotation { Auto, Landscape, Portrait, Off }

enum class Resolution { Off, Auto, Manual }

/** Compose-observable, `configDir/mirror.cfg`. */
object MirrorPrefs {
	private val store = FilePrefStore(getPlatform().configDirPath / "mirror.cfg", getPlatform().fileSystem)

	/** Resolved once: the store compares against the default on each set. */
	private val defaultApps by lazy {
		val pm = Mirror.ctx.packageManager
		val app = { pkg: String -> pm.getLaunchIntentForPackage(pkg)?.component }
		listOfNotNull(
			app("me.aap.fermata.aa") ?: app("me.aap.fermata"),
			app("com.google.android.apps.maps"),
			app("com.google.android.youtube"),
			app("com.android.chrome")
		).map(ComponentName::flattenToString).toTypedArray()
	}

	/** Launcher apps in order, `ComponentName.flattenToString()`. Default: Fermata, Google Maps, YouTube, Chrome launch
	 * activities if installed (resolved via PackageManager.getLaunchIntentForPackage). */
	var apps: Array<String> by store({ defaultApps }, Codec.strings.decode, Codec.strings.encode)
	var dim by store(true)

	/** Percent of max brightness, 0..100, while dimmed. */
	var dimLevel by store(0)

	/** Seconds of full brightness after the user touches the phone; 0: never. */
	var wakeTimeout by store(30)
	var keepScreenOn by store(true)
	var rotation by store(Rotation.Auto)
	var resolution by store(Resolution.Off)

	/** Manual resolution, as entered (any orientation); 0: unset. */
	var width by store(0)
	var height by store(0)

	/** Internal, see DisplaySize: the display size to restore; "" nothing pending. */
	var savedSize by store("")

	fun flush() = store.flush()
}
