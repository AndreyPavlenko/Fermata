package me.aap.fermata.addons.web.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Web
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.addons_open_external_link
import fermata.shared.generated.resources.ai_voice
import fermata.shared.generated.resources.browser_back
import fermata.shared.generated.resources.browser_home
import fermata.shared.generated.resources.browser_main_page
import fermata.shared.generated.resources.browser_reload
import fermata.shared.generated.resources.download
import fermata.shared.generated.resources.nav_cancel
import fermata.shared.generated.resources.ok
import fermata.shared.generated.resources.search_empty
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import me.aap.fermata.addon.VoiceAssistant
import me.aap.fermata.addons.web.ContextKind
import me.aap.fermata.addons.web.ScreenRequest
import me.aap.fermata.addons.web.WebAddonHost
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.platform.keepScreenOn
import me.aap.fermata.core.platform.setFullscreen
import me.aap.fermata.core.util.Log
import me.aap.fermata.nav.HandleBack
import me.aap.fermata.ui.component.Action
import me.aap.fermata.ui.component.AlertDialog
import me.aap.fermata.ui.component.LoadError
import me.aap.fermata.ui.component.LocalCarKeyboard
import me.aap.fermata.ui.component.errorMessage
import me.aap.fermata.ui.focusRing
import me.aap.fermata.web.WebSession
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun WebAddonScreen(
	host: WebAddonHost,
	assistants: StateFlow<List<VoiceAssistant>>?,
	onBack: () -> Unit,
	onHome: () -> Unit
) {
	val car = LocalCarKeyboard.current != null
	val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
	// Before session(): the initial document-start script bakes the current env.
	LaunchedEffect(car, dark) { host.env(car, dark) }
	var retry by remember { mutableIntStateOf(0) }
	val session by produceState<Result<WebSession>?>(null, host, retry) {
		value = null
		value = runCatching { host.session() }.onFailure { Log.e(it) { "Failed to open addon ${host.addon.id}" } }
	}
	val s = session
	val web = s?.getOrNull()
	val state = web?.state?.collectAsState()?.value
	val fullscreen = state?.fullscreen == true
	// The desktop web view paints over the overlays: the screen keeps a way out.
	val desktop = !getPlatform().videoOverlaySupported
	val browserChrome =
		host.visibleKind == ContextKind.SITE || host.addon.manifest.app
			?.chrome == "browser"
	val scope = rememberCoroutineScope()
	var downloading by remember { mutableStateOf(false) }
	var error by remember { mutableStateOf<Throwable?>(null) }
	var empty by remember { mutableStateOf(false) }
	val uri = LocalUriHandler.current
	// Asked first: the page may request it with no user gesture.
	var external by remember { mutableStateOf<String?>(null) }
	LaunchedEffect(host) {
		host.requests.collect { r ->
			when (r) {
				ScreenRequest.Back -> onBack()
				is ScreenRequest.External -> external = r.url
			}
		}
	}
	external?.let { u ->
		AlertDialog(
			onDismissRequest = { external = null },
			confirmButton = {
				TextButton({
					external = null
					runCatching { uri.openUri(u) }.onFailure { Log.w(it) { "Failed to open $u" } }
				}) { Text(stringResource(Res.string.ok)) }
			},
			dismissButton = { TextButton({ external = null }) { Text(stringResource(Res.string.nav_cancel)) } },
			title = { Text(stringResource(Res.string.addons_open_external_link)) },
			text = { Text(u) }
		)
	}
	if (web != null) {
		DisposableEffect(web) {
			host.visible(true)
			onDispose { host.visible(false) }
		}
		// The history of the page first: an app handles Back by its own history entries.
		HandleBack {
			val st = web.state.value
			if (st.fullscreen) {
				web.exitFullscreen()
			} else if (st.canGoBack) {
				web.back()
			}
			st.fullscreen || st.canGoBack
		}
	}
	if (fullscreen) {
		DisposableEffect(Unit) {
			setFullscreen(true)
			keepScreenOn(true)
			onDispose {
				keepScreenOn(false)
				setFullscreen(false)
			}
		}
	}
	Column(Modifier.fillMaxSize().then(if (car) Modifier else Modifier.imePadding())) {
		if ((browserChrome || desktop) && !fullscreen) {
			val ring = Modifier.focusRing(CircleShape)
			Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
				Action(Icons.Default.Home, Res.string.browser_home, modifier = ring, onClick = onHome)
				if (browserChrome &&
					web != null
				) {
					Action(Icons.Default.Web, Res.string.browser_main_page, modifier = ring, onClick = host::main)
				}
				Action(Icons.AutoMirrored.Filled.ArrowBack, Res.string.browser_back, modifier = ring) {
					if (web?.state?.value?.canGoBack == true) web.back() else onBack()
				}
				if (browserChrome &&
					web != null
				) {
					Action(Icons.Default.Refresh, Res.string.browser_reload, modifier = ring, onClick = web::reload)
				}
				// A page outside the origins runs no addon script, so reports nothing.
				if (state != null && host.downloadable.collectAsState().value && host.inVisible(state.url)) {
					if (downloading) {
						Box(Modifier.size(48.dp), Alignment.Center) {
							CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
						}
					} else {
						Action(Icons.Default.Download, Res.string.download, modifier = ring) {
							downloading = true
							scope.launch {
								try {
									empty = !host.download()
								} catch (e: CancellationException) {
									throw e
								} catch (e: Exception) {
									Log.w(e) { "Download of ${host.addon.id} failed" }
									error = e
								} finally {
									downloading = false
								}
							}
						}
					}
				}
				Text(
					state?.title.orEmpty().ifBlank { host.addon.name },
					Modifier.weight(1f).padding(horizontal = 8.dp),
					style = MaterialTheme.typography.titleMedium,
					maxLines = 1,
					overflow = TextOverflow.Ellipsis
				)
				assistants?.collectAsState()?.value?.lastOrNull()?.let { a ->
					Action(Icons.Filled.Mic, Res.string.ai_voice, modifier = ring, onClick = a::activate)
				}
			}
		}
		if (!fullscreen) {
			// Fixed height, so that loading does not resize the page.
			Box(Modifier.fillMaxWidth().height(2.dp)) {
				if (state?.loading == true) LinearProgressIndicator(Modifier.fillMaxSize())
			}
		}
		val content = Modifier.weight(1f).fillMaxWidth()
		val loadError = state?.error
		when {
			s == null -> {
				Box(content, Alignment.Center) { CircularProgressIndicator() }
			}

			web == null -> {
				LoadError(errorMessage(s.exceptionOrNull()), { retry++ }, content)
			}

			else -> {
				Box(content) {
					if (loadError == null || !desktop) web.Content(Modifier.fillMaxSize())
					if (loadError !=
						null
					) {
						Surface(Modifier.fillMaxSize()) { LoadError(loadError, web::reload, Modifier.fillMaxSize()) }
					}
				}
			}
		}
	}
	if (empty || error != null) {
		val dismiss = {
			empty = false
			error = null
		}
		AlertDialog(
			onDismissRequest = dismiss,
			confirmButton = { TextButton(dismiss) { Text(stringResource(Res.string.ok)) } },
			title = { Text(stringResource(Res.string.download)) },
			text = { Text(error?.let { errorMessage(it) } ?: stringResource(Res.string.search_empty)) }
		)
	}
}

/** The last `fermata.notify` of the addon, for a few seconds; an overlay, so no window of its own. */
@Composable
internal fun WebAddonNotice(host: WebAddonHost) {
	val n = host.notice.collectAsState().value ?: return
	LaunchedEffect(n) {
		delay(4.seconds)
		host.notice.compareAndSet(n, null)
	}
	Snackbar(
		modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp).semantics { liveRegion = LiveRegionMode.Polite },
		containerColor = if (n.error) MaterialTheme.colorScheme.errorContainer else SnackbarDefaults.color,
		contentColor = if (n.error) MaterialTheme.colorScheme.onErrorContainer else SnackbarDefaults.contentColor
	) { Text(n.text, maxLines = 2, overflow = TextOverflow.Ellipsis) }
}
