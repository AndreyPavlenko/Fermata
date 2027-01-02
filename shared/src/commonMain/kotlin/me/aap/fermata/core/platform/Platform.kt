package me.aap.fermata.core.platform

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.decodeToImageBitmap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import me.aap.fermata.core.secrets.SecretStore
import okio.FileSystem
import okio.Path

interface Platform {
	val name: String
	val isAndroid: Boolean

	/** A TV, driven by a remote. */
	val isTv: Boolean get() = false
	val videoOverlaySupported: Boolean get() = isAndroid
	val configDirPath: Path
	val cacheDirPath: Path
	val fileSystem: FileSystem
	val roots: List<Path>

	/** The OS-protected storage of the app secrets. */
	val secrets: SecretStore get() = throw UnsupportedOperationException("No secret storage")

	/** Null if the app is updated by a store or a package manager. */
	val updater: AppUpdater? get() = null

	fun displayName(path: Path): String = path.name

	fun displayPath(path: Path): String? = path.toString()

	val savedRoots: List<Path> get() = emptyList()

	/**
	 * Runs [block] with the [paths] as native code opens them: a file path, or `fd://N` of a descriptor open until
	 * [block] returns. [write] creates or truncates the files.
	 */
	fun <T> nativeFiles(paths: List<Path>, write: Boolean, block: (List<String>) -> T): T =
		block(paths.map { it.toString() })

	fun formatLocalTime(epochMs: Long): String

	@Composable
	fun folderPicker(onResult: (Path?) -> Unit): () -> Unit

	/** Picks a file readable with [fileSystem]; null if cancelled. */
	@Composable
	fun filePicker(onResult: (Path?) -> Unit): () -> Unit

	/** True if the access to the local network is missing and not asked for yet. */
	val localNetworkMissing: Boolean get() = false

	/**
	 * Asks for the access to the local network if it is missing; connections to it time out without. Once per process, as
	 * a public server works without it, unless the user does [retry].
	 */
	suspend fun requestLocalNetwork(retry: Boolean = false) {}

	fun exitApp()

	fun setFullscreen(fullscreen: Boolean)

	fun setSystemBarStyle(dark: Boolean) {}

	fun setAppLanguage(tag: String) {}

	@Composable
	fun ProvideLocale(language: String, content: @Composable () -> Unit) = content()

	fun keepScreenOn(active: Boolean)

	/** Each composition of the app registers its own handler: the phone and the car may show it at once. */
	fun addBackHandler(handler: () -> Unit) {}

	fun removeBackHandler(handler: () -> Unit) {}

	fun audioFocus(): AudioFocus = AudioFocus.None

	/** Decodes [bytes], optionally pre-downsampling while keeping the shorter side at least [minSidePx]. */
	fun decodeImageBitmap(bytes: ByteArray, minSidePx: Int): ImageBitmap? = bytes.decodeToImageBitmap()
}

private lateinit var activePlatform: Platform

fun installPlatform(value: Platform) {
	activePlatform = value
}

fun getPlatform(): Platform = activePlatform

fun addBackHandler(handler: () -> Unit) {
	if (::activePlatform.isInitialized) activePlatform.addBackHandler(handler)
}

fun removeBackHandler(handler: () -> Unit) {
	if (::activePlatform.isInitialized) activePlatform.removeBackHandler(handler)
}

@Suppress("ktlint:standard:backing-property-naming")
private val _fullscreenState = MutableStateFlow(false)
val fullscreenState: StateFlow<Boolean> = _fullscreenState

fun exitApp() = activePlatform.exitApp()

fun setFullscreen(fullscreen: Boolean) {
	_fullscreenState.value = fullscreen
	if (::activePlatform.isInitialized) activePlatform.setFullscreen(fullscreen)
}

fun setSystemBarStyle(dark: Boolean) {
	if (::activePlatform.isInitialized) activePlatform.setSystemBarStyle(dark)
}

internal fun setPlatformAppLanguage(tag: String) {
	if (::activePlatform.isInitialized) activePlatform.setAppLanguage(tag)
}

fun keepScreenOn(active: Boolean) = activePlatform.keepScreenOn(active)
