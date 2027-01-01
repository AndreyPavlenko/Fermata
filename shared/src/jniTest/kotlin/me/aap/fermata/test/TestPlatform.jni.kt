package me.aap.fermata.test

import androidx.compose.runtime.Composable
import me.aap.fermata.core.platform.Platform
import me.aap.fermata.core.platform.installPlatform
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath

actual fun installTestPlatform() {
	val dir =
		kotlin.io.path
			.createTempDirectory()
			.toString()
			.toPath()
	installPlatform(
		object : Platform {
			override val name = "test"
			override val isAndroid = false

			override fun formatLocalTime(epochMs: Long) = epochMs.toString()

			override val configDirPath = dir
			override val cacheDirPath = dir
			override val fileSystem = FileSystem.SYSTEM
			override val roots: List<Path> = emptyList()

			@Composable
			override fun folderPicker(onResult: (Path?) -> Unit): () -> Unit = { onResult(null) }

			@Composable
			override fun filePicker(onResult: (Path?) -> Unit): () -> Unit = { onResult(null) }

			override fun exitApp() = Unit

			override fun setFullscreen(fullscreen: Boolean) = Unit

			override fun keepScreenOn(active: Boolean) = Unit
		}
	)
}
