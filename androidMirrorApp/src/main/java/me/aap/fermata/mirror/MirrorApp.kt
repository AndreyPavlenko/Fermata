package me.aap.fermata.mirror

import android.app.Application
import androidx.compose.runtime.Composable
import me.aap.fermata.core.platform.Platform
import me.aap.fermata.core.platform.installPlatform
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toOkioPath

class MirrorApp : Application() {
	override fun onCreate() {
		super.onCreate()
		installPlatform(MirrorPlatform(this))
		Mirror.init(this)
	}
}

/** Only what the preferences and the shared UI components need. */
private class MirrorPlatform(app: Application) : Platform {
	override val name: String get() = unsupported()
	override val isAndroid = true
	override val configDirPath = app.filesDir.toOkioPath()
	override val cacheDirPath = app.cacheDir.toOkioPath()
	override val fileSystem = FileSystem.SYSTEM
	override val roots: List<Path> get() = unsupported()

	override fun formatLocalTime(epochMs: Long): String = unsupported()

	@Composable
	override fun folderPicker(onResult: (Path?) -> Unit): () -> Unit = unsupported()

	@Composable
	override fun filePicker(onResult: (Path?) -> Unit): () -> Unit = unsupported()

	override fun exitApp(): Unit = unsupported()

	override fun setFullscreen(fullscreen: Boolean): Unit = unsupported()

	override fun keepScreenOn(active: Boolean): Unit = unsupported()

	private fun unsupported(): Nothing = throw UnsupportedOperationException()
}
