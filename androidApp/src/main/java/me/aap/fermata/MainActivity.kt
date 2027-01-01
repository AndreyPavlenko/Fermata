package me.aap.fermata

import android.app.SearchManager
import android.content.ComponentName
import android.content.Intent
import android.media.AudioManager
import android.os.Bundle
import android.view.KeyEvent
import android.webkit.WebView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.ui.input.key.KeyEvent as ComposeKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.tooling.preview.Preview
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import me.aap.fermata.api.searchLink
import me.aap.fermata.app.FermataApp
import me.aap.fermata.app.installApp
import me.aap.fermata.core.util.Log
import me.aap.fermata.player.AndroidVideoSurface
import me.aap.fermata.player.GstPlayer
import me.aap.fermata.player.PlayerFactory
import me.aap.fermata.service.FermataMediaService
import me.aap.fermata.ui.AppKeyInput
import me.aap.fermata.web.AndroidWebEngine
import me.aap.fermata.web.WebCursor

class MainActivity : ComponentActivity() {
	private var cursor: WebCursor? = null

	override fun dispatchKeyEvent(event: KeyEvent): Boolean {
		AppKeyInput.own(this)
		val focus = currentFocus
		// On TV the pointer owns the arrows and OK of a page, the app bindings get Back, Menu and media keys.
		val pointer = cursor?.takeUnless { focus !is WebView || it.typing }
		if (pointer?.handle(focus as WebView, event) == true) return true
		if (event.isCanceled || focus is TextView || (focus is WebView && pointer == null)) {
			AppKeyInput.host?.handler?.cancel()
			return super.dispatchKeyEvent(event)
		}
		val e = ComposeKeyEvent(event)
		return AppKeyInput.handle(e) || super.dispatchKeyEvent(event) || AppKeyInput.unhandled(e)
	}

	override fun onCreate(savedInstanceState: Bundle?) {
		enableEdgeToEdge()
		super.onCreate(savedInstanceState)
		AndroidApp.activity = this
		volumeControlStream = AudioManager.STREAM_MUSIC
		val config = AndroidApp.get().config
		val backCallback =
			object : OnBackPressedCallback(AndroidPlatform.hasBackHandler) {
				override fun handleOnBackPressed() = AndroidPlatform.dispatchBack()
			}
		AndroidPlatform.onBackHandlersChanged = { backCallback.isEnabled = it }
		onBackPressedDispatcher.addCallback(this, backCallback)
		setContent { FermataApp(config) }
		if (AndroidPlatform.isTv) cursor = WebCursor(this)
		// A recreated activity or a relaunch from the recents would replay the link.
		if (savedInstanceState == null && (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0) openLink(intent)
	}

	override fun onStart() {
		super.onStart()
		// Session must exist while the app plays, so notification/AA/headset controls reflect it. The system stops an idle
		// service while the app is hidden, so not only on creation.
		runCatching { startService(Intent(this, FermataMediaService::class.java)) }
			.onFailure { Log.e(it) { "Failed to start FermataMediaService" } }
	}

	override fun onNewIntent(intent: Intent) {
		super.onNewIntent(intent)
		openLink(intent)
	}

	private fun openLink(intent: Intent) {
		val control = AndroidApp.get().config.control
		if (intent.action == Intent.ACTION_SEARCH) {
			intent.getStringExtra(SearchManager.QUERY)?.let { control.link(searchLink(it)) }
			return
		}
		val uri = intent.data ?: return
		val scheme = uri.scheme?.lowercase()
		if (scheme != "http" && scheme != "https") return control.link(uri.toString())
		// Not ours: hand it to another app, without offering Fermata again.
		lifecycleScope.launch {
			if (control.openLink(uri.toString(), intent.type)) return@launch
			startActivity(
				Intent
					.createChooser(Intent(Intent.ACTION_VIEW).setDataAndType(uri, intent.type), null)
					.putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(this@MainActivity, MainActivity::class.java)))
			)
		}
	}

	override fun onDestroy() {
		super.onDestroy()
		if (AndroidApp.activity === this) {
			AndroidApp.activity = null
			AndroidPlatform.onBackHandlersChanged = null
		}
	}
}

@Preview
@Composable
fun MainAndroidPreview() {
	val factory = PlayerFactory { GstPlayer(AndroidPlatform::playbackSource) }
	FermataApp(installApp(AndroidPlatform, factory, ::AndroidVideoSurface, AndroidWebEngine(LocalContext.current)))
}
