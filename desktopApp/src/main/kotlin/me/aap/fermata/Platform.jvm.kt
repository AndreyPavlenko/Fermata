package me.aap.fermata

import androidx.compose.runtime.Composable
import java.awt.Desktop
import java.net.URI
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import me.aap.fermata.core.platform.Platform
import me.aap.fermata.core.secrets.SecretStore
import me.aap.fermata.core.secrets.VaultSecretStore
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath

object JVMPlatform : Platform {
	lateinit var requestExit: () -> Unit
	private val tvTimeFormat = DateTimeFormatter.ofPattern("HH:mm")
	override val name: String = "Java ${System.getProperty("java.version")}"
	override val isAndroid: Boolean = false
	override val configDirPath: Path
		get() {
			val home = System.getProperty("user.home")
			return when {
				System.getProperty("os.name").lowercase().contains("win") -> {
					val appData = System.getenv("APPDATA") ?: "$home\\AppData\\Roaming"
					// Not the directory itself: the jpackage launcher would read Fermata.cfg there as its own config.
					"$appData\\${BuildConfig.APP_NAME}\\config".toPath()
				}

				else -> {
					val base = System.getenv("XDG_CONFIG_HOME")?.takeIf { it.isNotEmpty() } ?: "$home/.config"
					"$base/${BuildConfig.APP_NAME}".toPath()
				}
			}
		}
	override val cacheDirPath: Path
		get() {
			val home = System.getProperty("user.home")
			return when {
				System.getProperty("os.name").lowercase().contains("win") -> {
					val local = System.getenv("LOCALAPPDATA") ?: "$home\\AppData\\Local"
					"$local\\${BuildConfig.APP_NAME}\\cache".toPath()
				}

				else -> {
					"${System.getenv("XDG_CACHE_HOME") ?: "$home/.cache"}/${BuildConfig.APP_NAME}".toPath()
				}
			}
		}
	override val secrets: SecretStore by lazy {
		VaultSecretStore(configDirPath / "secrets.bin", DesktopVaultKey(configDirPath / "secrets.key"))
	}
	override val fileSystem: FileSystem = FileSystem.SYSTEM

	// The home first: the folder picker starts with it.
	override val roots: List<Path> =
		(
			listOf(System.getProperty("user.home").toPath()) +
				java.io.File
					.listRoots()
					.map { it.absolutePath.toPath() }
			).distinct()

	override fun formatLocalTime(epochMs: Long): String =
		tvTimeFormat.format(Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()))

	@Composable
	override fun folderPicker(onResult: (Path?) -> Unit): () -> Unit = { onResult(null) }

	@Composable
	override fun filePicker(onResult: (Path?) -> Unit): () -> Unit = {
		val d = java.awt.FileDialog(null as java.awt.Frame?)
		val path =
			try {
				d.isVisible = true
				selectedFile(d.directory, d.file)
			} finally {
				d.dispose()
			}
		onResult(path)
	}

	override fun exitApp() = requestExit()

	override fun setFullscreen(fullscreen: Boolean) {
		_fullscreenState.value = fullscreen
	}

	override fun keepScreenOn(active: Boolean) {
		me.aap.fermata.player.GstPlayer
			.nativeKeepScreenOn(active)
	}
}

// AWT leaves directory null when none is set; File(null, name) resolves to name alone.
internal fun selectedFile(directory: String?, file: String?): Path? = file?.let {
	java.io
		.File(directory, it)
		.path
		.toPath()
}

/** AWT has no BROWSE action without GNOME libraries (e.g. on KDE), so Linux falls back to xdg-open. */
internal fun browse(url: String) {
	if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
		Desktop.getDesktop().browse(URI(url))
	} else {
		ProcessBuilder("xdg-open", url).start()
	}
}

@Suppress("ktlint:standard:backing-property-naming") // ktlint false positive on top-level properties
private val _fullscreenState = MutableStateFlow(false)
val fullscreenState: StateFlow<Boolean> = _fullscreenState
