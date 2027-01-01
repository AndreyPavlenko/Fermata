package me.aap.fermata

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.ic_launcher
import java.awt.Toolkit
import java.io.File
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import javax.swing.SwingUtilities
import kotlinx.coroutines.channels.Channel
import me.aap.fermata.app.FermataApp
import me.aap.fermata.app.installApp
import me.aap.fermata.cast.CastController
import me.aap.fermata.core.fs.VfsServers
import me.aap.fermata.core.model.installDownloader
import me.aap.fermata.core.platform.installPlatform
import me.aap.fermata.core.service.MetadataRetriever
import me.aap.fermata.core.service.PIPER_TTS
import me.aap.fermata.core.service.ServiceProvider
import me.aap.fermata.core.service.Services
import me.aap.fermata.core.service.SpeechToText
import me.aap.fermata.core.service.TextToSpeech
import me.aap.fermata.core.util.Log
import me.aap.fermata.core.util.NativeLog
import me.aap.fermata.core.util.ProxyHost
import me.aap.fermata.core.util.ProxyPort
import me.aap.fermata.core.util.activeProxyUrl
import me.aap.fermata.download.GstDownloadEngine
import me.aap.fermata.download.installDownloadEngine
import me.aap.fermata.media.GstMetadataRetriever
import me.aap.fermata.media.MediaPrefs
import me.aap.fermata.player.DesktopVideoSurface
import me.aap.fermata.player.GstPlayer
import me.aap.fermata.player.PiperTextToSpeech
import me.aap.fermata.player.PlayerFactory
import me.aap.fermata.player.subtitles.ASR_ENGINES
import me.aap.fermata.player.subtitles.WhisperSpeechToText
import me.aap.fermata.player.subtitles.asrEngineName
import me.aap.fermata.player.subtitles.downloadModel
import me.aap.fermata.ui.AppKeyInput
import me.aap.fermata.web.DesktopWebEngine
import org.jetbrains.compose.resources.painterResource

fun main(args: Array<String>) {
	val arg = args.firstOrNull()?.let { if ("://" in it) it else File(it).absolutePath }
	val socket = (JVMPlatform.cacheDirPath / "links.sock").toNioPath()
	// First: a hand-off must be fast and needs none of the libraries loaded below.
	if (arg != null && sendLink(socket, arg)) return
	val windows = System.getProperty("os.name").startsWith("Windows")
	if (System.getProperty("os.name") == "Linux") {
		// CEF's malloc dump provider CHECKs glibc mallinfo()'s int fields, which overflow past 2 GiB of heap,
		// mostly free memory retained by up to 8 arenas per core. M_ARENA_MAX (-8) caps the arenas.
		// shortcut: over 2 GiB of live malloc still crashes; drop once CEF uses mallinfo2().
		Linker.nativeLinker().run {
			downcallHandle(
				defaultLookup().find("mallopt").get(),
				FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT)
			).invokeWithArguments(-8, 4)
		}
		// libawt's fontconfig pulls in the system GLib through HarfBuzz, and the dynamic linker
		// then reuses it by SONAME for the bundled libraries, which need the bundled version.
		val dir =
			System
				.getProperty("java.library.path")
				.split(File.pathSeparator)
				.firstOrNull { File(it, "libglib-2.0.so.0").exists() }
				?: error("libglib-2.0.so.0 not found in java.library.path")
		listOf("glib", "gobject", "gmodule", "gio").forEach { System.load("$dir/lib$it-2.0.so.0") }
		// libFermata needs libjawt, which its rpath can't find.
		System.load("${System.getProperty("java.home")}/lib/libjawt.so")
	} else if (windows) {
		// Fermata.dll's imports and the GStreamer plugins' dependencies live in the library directory, which the
		// default DLL search does not cover. The launcher's SetDllDirectory covers runtime\bin and must not be
		// replaced, as only one such directory exists per process, so the library directory goes to PATH.
		// shortcut: PATH is searched after System32, so a same-named System32 DLL beats a bundled one. If that ever
		// occurs, preload the affected DLL by full path.
		val dir =
			System
				.getProperty("java.library.path")
				.split(File.pathSeparator)
				.firstOrNull { File(it, "Fermata.dll").exists() }
				?: error("Fermata.dll not found in java.library.path")
		prependToPath(dir)
		// Windows ML ships an older System32\onnxruntime.dll.
		if (BuildConfig.PIPER || BuildConfig.PARAKEET) System.load("$dir/onnxruntime.dll")
		// jawt.dll imports awt.dll, which only resolves by name once the JDK has loaded it.
		Toolkit.getDefaultToolkit()
		System.load("${System.getProperty("java.home")}/bin/jawt.dll")
	}
	NativeLog.install(JVMPlatform.cacheDirPath.toFile().resolve("Fermata.log"))
	installPlatform(JVMPlatform)
	val links = Channel<String>(Channel.UNLIMITED)
	arg?.let { links.trySend(it) }
	receiveLinks(socket) { links.trySend(it) }
	// Set by the packaged launcher only.
	if (windows) {
		System.getProperty("jpackage.app-path")?.let { exe ->
			runCatching { registerUrlHandler(exe) }.onFailure { Log.e(it) { "Failed to register the URL handler" } }
		}
	}
	// Before any GStreamer use: souphttpsrc and the GIO proxy resolver only read these once.
	activeProxyUrl?.let { url ->
		listOf("http", "https").forEach {
			System.setProperty("$it.proxyHost", MediaPrefs[null, ProxyHost])
			System.setProperty("$it.proxyPort", "${MediaPrefs[null, ProxyPort]}")
			setEnv("${it}_proxy", url)
		}
		setEnv("no_proxy", "localhost,127.0.0.1,::1")
	}
	GstPlayer.preload()
	Services.register(MetadataRetriever, ServiceProvider("gstreamer", "GStreamer") { GstMetadataRetriever() })
	ASR_ENGINES.forEach { engine ->
		Services.register(
			SpeechToText,
			ServiceProvider(engine, asrEngineName(engine)) { WhisperSpeechToText(engine = engine) }
		)
	}
	if (windows) Services.register(TextToSpeech, ServiceProvider("windows", "Windows") { WindowsTextToSpeech() })
	if (BuildConfig.PIPER) Services.register(TextToSpeech, ServiceProvider(PIPER_TTS, "Piper") { PiperTextToSpeech() })
	val config =
		installApp(
			JVMPlatform,
			PlayerFactory { GstPlayer() },
			::DesktopVideoSurface,
			DesktopWebEngine(JVMPlatform.cacheDirPath.toFile().resolve("web")),
			CastController(JVMPlatform.cacheDirPath.toFile().resolve("cast"))
		)
	installDownloader(::downloadModel)
	installDownloadEngine(GstDownloadEngine)
	VfsServers.init()
	// Every JVM exit path (window close, SIGINT/SIGTERM, System.exit) must stop the native
	// decoder, then skip libc exit(): NVDEC's atexit handler deadlocks on a live decoder, and
	// libGLX's destructor (run by the VM thread at a safepoint) blocks on the Xlib display lock
	// held by AWT-XAWT, which is itself parked at that safepoint.
	Runtime.getRuntime().addShutdownHook(
		Thread({
			config.playbackService.release()
			// Joins every native player, PiP included, not only the main one.
			val finished = GstPlayer.shutdownAll(5_000)
			if (finished) {
				Log.i { "Player release complete" }
			} else {
				Log.w { "Player release timed out during shutdown" }
			}
			fastExit(if (finished) 0 else 1)
		}, "player-release")
	)
	application {
		JVMPlatform.requestExit = ::exitApplication
		val windowState = rememberWindowState()
		Window(
			onCloseRequest = {
				Log.i { "Desktop window close requested" }
				exitApplication()
			},
			title = "Fermata",
			state = windowState,
			icon = painterResource(Res.drawable.ic_launcher),
			onPreviewKeyEvent = AppKeyInput::handle,
			onKeyEvent = AppKeyInput::unhandled
		) {
			LaunchedEffect(window) {
				for (link in links) {
					windowState.isMinimized = false
					window.toFront()
					// Trusted: a file path too, unlike AppControl.openLink.
					if (!config.control.openLink(link)) config.control.playUrl(link)
				}
			}
			LaunchedEffect(window) {
				var applied = false
				var prevPlacement = WindowPlacement.Floating
				fullscreenState.collect { fullscreen ->
					if (fullscreen == applied) return@collect
					if (windows) {
						if (!window.isDisplayable) return@collect
						// AWT's setFullScreenWindow keeps decorated borders and minimizes on focus loss across monitors.
						// Defer off FlushCoroutineDispatcher.flush(): SetWindowPos re-enters Compose on EDT.
						SwingUtilities.invokeLater {
							if (!window.isDisplayable) return@invokeLater
							setWindowsFullscreen(window.windowHandle, fullscreen)
							window.revalidate()
							window.repaint()
						}
					} else if (fullscreen) {
						if (windowState.placement != WindowPlacement.Fullscreen) prevPlacement = windowState.placement
						windowState.placement = WindowPlacement.Fullscreen
					} else {
						// ComposeWindow.setPlacement(Maximized) does not exit fullscreen; through Floating, KWin drops the maximization.
						if (prevPlacement == WindowPlacement.Maximized) {
							window.graphicsConfiguration.device.fullScreenWindow = null
						}
						windowState.placement = prevPlacement
					}
					applied = fullscreen
				}
			}
			CompositionLocalProvider(
				LocalUriHandler provides
					object : UriHandler {
						override fun openUri(uri: String) = browse(uri)
					}
			) { FermataApp(config) }
		}
	}
}

private external fun fastExit(code: Int)

private external fun setEnv(name: String, value: String)

private external fun setWindowsFullscreen(hwnd: Long, fullscreen: Boolean)

/** Sets a string value of HKEY_CURRENT_USER, the default one of the [key] if [name] is empty. */
private external fun setRegistryValue(key: String, name: String, value: String)

/**
 * Lists the app in Settings > Default apps; Windows lets only the user choose it.
 * shortcut: done at startup, as the Compose plugin can't add registry entries to the MSI, so uninstalling leaves them.
 */
private fun registerUrlHandler(exe: String) {
	val id = "Fermata.Url"
	val cls = "Software\\Classes\\$id"
	val capabilities = "Software\\Fermata\\Capabilities"
	setRegistryValue(cls, "", "Fermata")
	setRegistryValue(cls, "URL Protocol", "")
	setRegistryValue("$cls\\DefaultIcon", "", "$exe,0")
	setRegistryValue("$cls\\shell\\open\\command", "", "\"$exe\" \"%1\"")
	setRegistryValue(capabilities, "ApplicationName", "Fermata")
	setRegistryValue(capabilities, "ApplicationDescription", "Media player")
	listOf("http", "https", "rtsp", "rtsps").forEach { setRegistryValue("$capabilities\\URLAssociations", it, id) }
	setRegistryValue("Software\\RegisteredApplications", "Fermata", capabilities)
}

// No JNI: this has to run before any of our libraries can load.
private fun prependToPath(dir: String) = Arena.ofConfined().use { arena ->
	val set =
		Linker.nativeLinker().downcallHandle(
			SymbolLookup.libraryLookup("kernel32", arena).find("SetEnvironmentVariableW").get(),
			FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS)
		)
	val path = "$dir${File.pathSeparator}${System.getenv("PATH")}"
	check(
		set.invokeWithArguments(
			arena.allocateFrom("PATH", Charsets.UTF_16LE),
			arena.allocateFrom(path, Charsets.UTF_16LE)
		) !=
			0
	) {
		"SetEnvironmentVariableW failed: $path"
	}
}
