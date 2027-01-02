package me.aap.fermata

import android.Manifest.permission.ACCESS_LOCAL_NETWORK
import android.Manifest.permission.RECORD_AUDIO
import android.app.Application
import android.app.LocaleManager
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.LocaleList
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.io.IOException
import java.security.KeyStore
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlin.system.exitProcess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.aap.fermata.addons.mediastore.MediaStoreAddon
import me.aap.fermata.app.AppConfig
import me.aap.fermata.app.builtInAddons
import me.aap.fermata.app.installApp
import me.aap.fermata.core.fs.VfsServers
import me.aap.fermata.core.model.installDownloader
import me.aap.fermata.core.platform.AppUpdater
import me.aap.fermata.core.platform.AudioFocus
import me.aap.fermata.core.platform.Platform
import me.aap.fermata.core.secrets.SecretStore
import me.aap.fermata.core.secrets.VaultKey
import me.aap.fermata.core.secrets.VaultSecretStore
import me.aap.fermata.core.service.MetadataRetriever
import me.aap.fermata.core.service.PIPER_TTS
import me.aap.fermata.core.service.ServiceProvider
import me.aap.fermata.core.service.Services
import me.aap.fermata.core.service.SpeechToText
import me.aap.fermata.core.service.TextToSpeech
import me.aap.fermata.core.util.Log
import me.aap.fermata.core.util.NativeLog
import me.aap.fermata.download.GstDownloadEngine
import me.aap.fermata.download.installDownloadEngine
import me.aap.fermata.fs.SafFileSystem
import me.aap.fermata.media.GstMetadataRetriever
import me.aap.fermata.media.MediaStoreRetriever
import me.aap.fermata.playback.PlaybackService
import me.aap.fermata.player.AndroidVideoSurface
import me.aap.fermata.player.GstAndroid
import me.aap.fermata.player.GstPlayer
import me.aap.fermata.player.PiperTextToSpeech
import me.aap.fermata.player.PlaybackSource
import me.aap.fermata.player.Player
import me.aap.fermata.player.PlayerFactory
import me.aap.fermata.player.subtitles.ASR_ENGINES
import me.aap.fermata.player.subtitles.WhisperSpeechToText
import me.aap.fermata.player.subtitles.asrEngineName
import me.aap.fermata.player.subtitles.downloadModel
import me.aap.fermata.service.CarMic
import me.aap.fermata.service.observeMediaService
import me.aap.fermata.services.AndroidSpeechToText
import me.aap.fermata.services.AndroidTextToSpeech
import me.aap.fermata.services.requestPermissions
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath

class AndroidApp : Application() {
	companion object {
		private var instance: AndroidApp? = null
		var activity: android.app.Activity? = null
		var car: android.content.Context? = null

		fun get(): AndroidApp = instance ?: throw IllegalStateException()
	}

	/** Shared by [MainActivity] and the media service, so both control the same player. */
	val config: AppConfig by lazy {
		NativeLog.install(java.io.File(cacheDir, "Fermata.log"))
		GstAndroid.initialize(this)
		installDownloader(::downloadModel)
		installDownloadEngine(GstDownloadEngine)
		val caster =
			me.aap.fermata.cast
				.CastController(java.io.File(cacheDir, "cast"), AndroidPlatform::playbackSource)
		Services.register(TextToSpeech, ServiceProvider("android", "Android") { AndroidTextToSpeech(this) })
		if (BuildConfig.PIPER) Services.register(TextToSpeech, ServiceProvider(PIPER_TTS, "Piper") { PiperTextToSpeech() })
		Services.register(SpeechToText, ServiceProvider("android", "Android") { AndroidSpeechToText(this) })
		ASR_ENGINES.forEach { engine ->
			Services.register(
				SpeechToText,
				ServiceProvider(engine, asrEngineName(engine)) {
					WhisperSpeechToText({ (car as? CarMic)?.openMic() }, { requestPermissions(RECORD_AUDIO) }, engine)
				}
			)
		}
		Services.register(
			MetadataRetriever,
			ServiceProvider("mediastore", "MediaStore") {
				MediaStoreRetriever(
					this,
					AndroidPlatform.fileSystem as SafFileSystem,
					GstMetadataRetriever(AndroidPlatform::playbackSource)
				)
			}
		)
		val config =
			installApp(
				AndroidPlatform,
				PlayerFactory {
					GstPlayer(AndroidPlatform::playbackSource)
				},
				::AndroidVideoSurface,
				me.aap.fermata.web
					.AndroidWebEngine(this),
				caster,
				builtInAddons + MediaStoreAddon + flavorAddons
			)
		VfsServers.init()
		holdNetworkWhileCasting(caster)
		pauseOnAudioBecomingNoisy(config.playbackService)
		observeMediaService(this, config.playbackService)
		if (AndroidPlatform.isTv) {
			me.aap.fermata.tv.TvHome
				.start(config.addons.home)
		}
		config
	}

	override fun onCreate() {
		super.onCreate()
		instance = this
		flavorInit()
		me.aap.fermata.service.DownloadService
			.observe(this)
	}

	private fun pauseOnAudioBecomingNoisy(pb: PlaybackService) {
		ContextCompat.registerReceiver(
			this,
			object : BroadcastReceiver() {
				override fun onReceive(context: Context, intent: Intent) {
					if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) pb.pauseLocal("Audio becoming noisy")
				}
			},
			IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
			ContextCompat.RECEIVER_NOT_EXPORTED
		)
	}

	/** The phone serves the stream: keep CPU and Wi-Fi awake while the screen is off. */
	@Suppress("DEPRECATION") // WIFI_MODE_FULL_HIGH_PERF: the low-latency mode needs a foreground app.
	private fun holdNetworkWhileCasting(caster: me.aap.fermata.player.Caster) {
		val wifi =
			(getSystemService(WIFI_SERVICE) as android.net.wifi.WifiManager)
				.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "Fermata:cast")
				.apply { setReferenceCounted(false) }
		val cpu =
			(getSystemService(POWER_SERVICE) as android.os.PowerManager)
				.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "Fermata:cast")
				.apply { setReferenceCounted(false) }
		kotlinx.coroutines.MainScope().launch {
			caster.target.collect { device ->
				if (device != null) {
					wifi.acquire()
					cpu.acquire()
				} else {
					wifi.release()
					cpu.release()
				}
			}
		}
	}

	override fun onTerminate() {
		super.onTerminate()
		instance = null
	}
}

object AndroidPlatform : Platform {
	private val tvTimeFormat = DateTimeFormatter.ofPattern("HH:mm")
	override val name: String = "Android ${Build.VERSION.SDK_INT}"
	override val isAndroid: Boolean = true
	override val isTv: Boolean = AndroidApp.get().packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
	override val configDirPath: Path
		get() =
			AndroidApp
				.get()
				.filesDir.absolutePath
				.toPath()
	override val cacheDirPath: Path
		get() =
			AndroidApp
				.get()
				.cacheDir.absolutePath
				.toPath()
	override val fileSystem: FileSystem = SafFileSystem(AndroidApp.get().contentResolver)
	override val secrets: SecretStore by lazy { VaultSecretStore(configDirPath / "secrets.bin", AndroidVaultKey) }
	override val updater: AppUpdater? get() = flavorUpdater
	override val roots: List<Path> get() = (fileSystem as SafFileSystem).mountedRoots
	override val savedRoots: List<Path> get() = roots

	override fun displayName(path: Path): String = if (path.toString().startsWith("/saf_")) {
		me.aap.fermata.core.util
			.unescapeName(path.name.substringAfter(':'))
	} else {
		path.name
	}

	override fun displayPath(path: Path): String? {
		val s = path.toString()
		if (!s.startsWith("/saf_")) return s
		val uri = (fileSystem as SafFileSystem).rootUri(path) ?: return null
		val docId = DocumentsContract.getTreeDocumentId(uri)
		val volume = docId.substringBefore(':', "")
		val rel = docId.substringAfter(':', "").trim('/')
		val prefix = if (volume == "primary") null else volume.takeIf(String::isNotEmpty)
		return listOfNotNull(prefix, rel.takeIf(String::isNotEmpty)).joinToString("/").ifEmpty { null }
	}

	override fun formatLocalTime(epochMs: Long): String =
		tvTimeFormat.format(Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()))

	// shortcut: the latest composition gets back, even from the other screen; route per host if both are used at once.
	private val backHandlers = ArrayList<() -> Unit>()
	var onBackHandlersChanged: ((Boolean) -> Unit)? = null
	val hasBackHandler: Boolean get() = backHandlers.isNotEmpty()

	fun dispatchBack() {
		backHandlers.lastOrNull()?.invoke()
	}

	override fun addBackHandler(handler: () -> Unit) {
		backHandlers += handler
		onBackHandlersChanged?.invoke(true)
	}

	override fun removeBackHandler(handler: () -> Unit) {
		backHandlers -= handler
		onBackHandlersChanged?.invoke(backHandlers.isNotEmpty())
	}

	// SAF documents: a re-open of /proc/self/fd/N fails the FUSE permission checks, so native code gets the descriptor.
	override fun <T> nativeFiles(paths: List<Path>, write: Boolean, block: (List<String>) -> T): T {
		val fds = ArrayList<ParcelFileDescriptor>(paths.size)
		val result =
			runCatching {
				block(
					paths.map { p ->
						(fileSystem as SafFileSystem).descriptor(p, write)?.also { fds += it }?.let { "fd://${it.fd}" } ?: p.toString()
					}
				)
			}
		val error = result.exceptionOrNull()
		var closed: IOException? = null
		fds.forEach { fd ->
			try {
				fd.close()
			} catch (e: IOException) {
				val first = error ?: closed
				if (first == null) closed = e else first.addSuppressed(e)
			}
		}
		// Providers may commit a written document on close.
		if (write) closed?.let { throw it }
		return result.getOrThrow()
	}

	fun playbackSource(uri: String): PlaybackSource? {
		val path = uri.removePrefix("file://")
		return if (path.startsWith("/saf_")) (fileSystem as SafFileSystem).playback(path) else null
	}

	@Composable
	override fun folderPicker(onResult: (Path?) -> Unit): () -> Unit {
		val resolver = AndroidApp.get().contentResolver
		val launcher =
			rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
				if (uri != null) {
					val fs = fileSystem as SafFileSystem
					val path = fs.mount(uri)
					try {
						resolver.takePersistableUriPermission(
							uri,
							Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
						)
						onResult(path)
					} catch (e: SecurityException) {
						fs.unmount(path)
					}
				}
			}
		return {
			try {
				launcher.launch(null)
			} catch (e: ActivityNotFoundException) {
				Log.w(e) { "No folder picker available" }
				onResult(null)
			}
		}
	}

	@Composable
	override fun filePicker(onResult: (Path?) -> Unit): () -> Unit {
		val scope = rememberCoroutineScope()
		val launcher =
			rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
				if (uri == null) return@rememberLauncherForActivityResult onResult(null)
				// shortcut: SAF documents lack random access, so the file is copied into the cache.
				scope.launch {
					onResult(
						withContext(Dispatchers.IO) {
							runCatching {
								val dir = cacheDirPath / "picked"
								fileSystem.createDirectories(dir)
								val dst = dir / (uri.lastPathSegment?.substringAfterLast('/') ?: "file").replace(':', '_')
								AndroidApp.get().contentResolver.openInputStream(uri)?.use { i ->
									java.io
										.File(dst.toString())
										.outputStream()
										.use { i.copyTo(it) }
									dst
								}
							}.onFailure { Log.w(it) { "Failed to copy $uri" } }.getOrNull()
						}
					)
				}
			}
		return {
			try {
				launcher.launch(arrayOf("*/*"))
			} catch (e: ActivityNotFoundException) {
				Log.w(e) { "No file picker available" }
				onResult(null)
			}
		}
	}

	override fun audioFocus(): AudioFocus = object : AudioFocus {
		private var held = false

		override fun request(onChange: (AudioFocus.Change) -> Unit): Boolean {
			release()
			held = SharedFocus.acquire()
			// Listener calls are posted to the main thread, after this.
			if (held) SharedFocus.onChange = onChange
			return held
		}

		override fun release() {
			if (!held) return
			held = false
			SharedFocus.onChange = null
			SharedFocus.abandon()
		}

		// Speaks even if refused.
		override suspend fun <T> transient(block: suspend () -> T): T {
			val got = SharedFocus.acquire()
			return try {
				block()
			} finally {
				if (got) SharedFocus.abandon()
			}
		}
	}

	@Volatile
	private var localNetworkAsked = false
	override val localNetworkMissing: Boolean
		get() =
			Build.VERSION.SDK_INT >= 37 && !localNetworkAsked &&
				AndroidApp.get().checkSelfPermission(ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED

	// The result is ignored: a remote server may be outside the local network.
	override suspend fun requestLocalNetwork(retry: Boolean) {
		if (Build.VERSION.SDK_INT < 37 || (localNetworkAsked && !retry)) return
		localNetworkAsked = true
		AndroidApp.get().requestPermissions(ACCESS_LOCAL_NETWORK)
	}

	override fun exitApp() = exitProcess(0)

	override fun setFullscreen(fullscreen: Boolean) {
		val w = AndroidApp.activity?.window ?: return
		WindowCompat.getInsetsController(w, w.decorView).run {
			if (fullscreen) {
				systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
				hide(WindowInsetsCompat.Type.systemBars())
			} else {
				show(WindowInsetsCompat.Type.systemBars())
			}
		}
	}

	override fun setSystemBarStyle(dark: Boolean) {
		val a = AndroidApp.activity as? ComponentActivity ?: return
		val bar =
			if (dark) {
				SystemBarStyle.dark(Color.TRANSPARENT)
			} else {
				SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
			}
		a.enableEdgeToEdge(statusBarStyle = bar, navigationBarStyle = bar)
	}

	override fun setAppLanguage(tag: String) {
		val locales =
			if (tag.isEmpty()) Resources.getSystem().configuration.locales else LocaleList.forLanguageTags(tag)
		Locale.setDefault(locales[0])
		LocaleList.setDefault(locales)
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
			val lm = AndroidApp.get().getSystemService(LocaleManager::class.java)
			val target = if (tag.isEmpty()) LocaleList.getEmptyLocaleList() else locales
			if (lm.applicationLocales != target) lm.applicationLocales = target
		}
	}

	@Composable
	override fun ProvideLocale(language: String, content: @Composable () -> Unit) {
		val ctx = LocalContext.current
		val config = LocalConfiguration.current
		val resources =
			remember(language, config) {
				val locales =
					if (language.isEmpty()) Resources.getSystem().configuration.locales else LocaleList.forLanguageTags(language)
				if (config.locales == locales) {
					ctx.resources
				} else {
					ctx.createConfigurationContext(Configuration(config).apply { setLocales(locales) }).resources
				}
			}
		CompositionLocalProvider(LocalResources provides resources, content = content)
	}

	override fun keepScreenOn(active: Boolean) {
		val w = AndroidApp.activity?.window ?: return
		if (active) w.addFlags(FLAG_KEEP_SCREEN_ON) else w.clearFlags(FLAG_KEEP_SCREEN_ON)
	}

	override fun decodeImageBitmap(bytes: ByteArray, minSidePx: Int): ImageBitmap? {
		val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
		BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
		val min = minOf(bounds.outWidth, bounds.outHeight)
		if (min <= 0) return null
		var sample = 1
		if (minSidePx > 0) {
			while (min / (sample * 2) >= minSidePx) sample *= 2
		}
		val opts = BitmapFactory.Options().apply { inSampleSize = sample }
		return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.asImageBitmap()
	}
}

internal fun PlaybackService.pauseLocal(reason: String) {
	if (remotePlayer.value != null) return
	val s = state.value.status
	if (s == Player.State.Status.Playing || s == Player.State.Status.Buffering || s == Player.State.Status.Paused) {
		Log.i { "$reason, pausing playback" }
		pause()
	}
}

/** One GAIN focus shared by the player and TTS: Android Auto plays only the full focus holder's audio. */
private object SharedFocus {
	private val manager = AndroidApp.get().getSystemService(AudioManager::class.java)
	private var users = 0

	// Permanent loss revokes the focus while users still hold it, so the next acquire re-requests.
	private var granted = false

	/** The player's listener, called on the main thread. */
	@Volatile
	var onChange: ((AudioFocus.Change) -> Unit)? = null

	private val request =
		AudioFocusRequest
			.Builder(AudioManager.AUDIOFOCUS_GAIN)
			.setAudioAttributes(
				AudioAttributes
					.Builder()
					.setUsage(AudioAttributes.USAGE_MEDIA)
					.setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
					.build()
			).setOnAudioFocusChangeListener({
				when (it) {
					AudioManager.AUDIOFOCUS_GAIN -> {
						onChange?.invoke(AudioFocus.Change.Gain)
					}

					AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
						onChange?.invoke(AudioFocus.Change.LossTransient)
					}

					AudioManager.AUDIOFOCUS_LOSS -> {
						synchronized(this) { granted = false }
						onChange?.invoke(AudioFocus.Change.Loss)
					}
				}
			}, Handler(Looper.getMainLooper())).build()

	@Synchronized
	fun acquire(): Boolean {
		if (!granted) granted = manager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
		if (granted) users++
		return granted
	}

	@Synchronized
	fun abandon() {
		if (--users == 0) {
			granted = false
			manager.abandonAudioFocusRequest(request)
		}
	}
}

/** AES-256 key in the Android Keystore: hardware-backed where available, never leaves it. */
private object AndroidVaultKey : VaultKey {
	private const val ALIAS = "fermata.secrets"

	override fun get() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey(ALIAS, null) as SecretKey?

	override fun create(): SecretKey = KeyGenerator
		.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
		.apply {
			init(
				KeyGenParameterSpec
					.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
					.setBlockModes(KeyProperties.BLOCK_MODE_GCM)
					.setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
					.setKeySize(256)
					.build()
			)
		}.generateKey()
}
