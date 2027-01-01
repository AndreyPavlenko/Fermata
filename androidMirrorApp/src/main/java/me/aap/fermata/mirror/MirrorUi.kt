package me.aap.fermata.mirror

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.ScreenShare
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import me.aap.fermata.ui.component.AlertDialog
import me.aap.fermata.ui.component.PreferenceScreen
import me.aap.fermata.ui.theme.Theme
import me.aap.fermata.ui.theme.ThemeSpec

/** [Edit]: the launcher in the edit mode. */
enum class Screen { Launcher, Edit, Mirror, Settings }

/** The car's Back on [screen]. */
fun back(screen: Screen, onScreen: (Screen) -> Unit) = when (screen) {
	Screen.Mirror -> if (Mirror.state.value == MirrorState.Active) Mirror.back() else onScreen(Screen.Launcher)
	Screen.Edit, Screen.Settings -> onScreen(Screen.Launcher)
	Screen.Launcher -> Unit
}

@Composable
fun MirrorUi(screen: Screen, onScreen: (Screen) -> Unit) = Theme(ThemeSpec.Presets[0]) {
	// The last launched app, for Retry.
	var last by remember { mutableStateOf<ComponentName?>(null) }
	// The launcher items that open the screens.
	val openers = remember { Screen.entries.associateWith { FocusRequester() } }
	val root = remember { FocusRequester() }
	var opened by remember { mutableStateOf(Screen.Mirror) }
	var focused by remember { mutableStateOf(false) }
	val keys = LocalInputModeManager.current.inputMode != InputMode.Touch
	val focus: suspend () -> Unit = {
		// Lazy grids compose their items in the layout.
		withFrameNanos {}
		// The opener may be scrolled out.
		if (screen == Screen.Mirror || screen == Screen.Settings ||
			!openers.getValue(opened).requestFocus()
		) {
			root.requestFocus()
		}
	}
	LaunchedEffect(screen) {
		if (screen != Screen.Launcher) opened = screen
		if (keys) focus()
	}
	// The first key after a touch.
	LaunchedEffect(keys) { if (keys && !focused) focus() }

	Box(Modifier.onFocusChanged { focused = it.hasFocus }.focusRequester(root).focusGroup()) {
		when (screen) {
			Screen.Launcher, Screen.Edit -> {
				Launcher(screen == Screen.Edit, openers, onScreen) {
					last = it
					Mirror.start(it)
					onScreen(Screen.Mirror)
				}
			}

			Screen.Mirror -> {
				MirrorScreen({ Mirror.start(last) }) { onScreen(Screen.Launcher) }
			}

			Screen.Settings -> {
				SettingsScreen { onScreen(Screen.Launcher) }
			}
		}
	}
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Launcher(
	edit: Boolean,
	openers: Map<Screen, FocusRequester>,
	onScreen: (Screen) -> Unit,
	open: (ComponentName?) -> Unit
) {
	val ctx = LocalContext.current
	val state by Mirror.state.collectAsState()
	var pick by remember { mutableStateOf(false) }
	val names = MirrorPrefs.apps
	val apps by produceState(emptyList(), names) { value = installedApps(ctx, names) }
	val removes = remember(apps) { apps.map { FocusRequester() } }

	Scaffold(
		topBar = {
			TopAppBar(
				title = { Text(stringResource(R.string.app_name)) },
				actions = {
					IconToggleButton(
						edit,
						{ onScreen(if (it) Screen.Edit else Screen.Launcher) },
						Modifier.focusRequester(openers.getValue(Screen.Edit))
					) {
						Icon(Icons.Filled.Edit, stringResource(R.string.mirror_car_edit))
					}
					IconButton({ onScreen(Screen.Settings) }, Modifier.focusRequester(openers.getValue(Screen.Settings))) {
						Icon(Icons.Filled.Settings, stringResource(R.string.mirror_car_settings))
					}
					if (state != MirrorState.Idle) {
						IconButton(Mirror::stop) {
							Icon(Icons.Filled.Stop, stringResource(R.string.mirror_car_stop))
						}
					}
				}
			)
		}
	) { pad ->
		LazyVerticalGrid(
			GridCells.Adaptive(128.dp),
			Modifier.fillMaxSize().padding(pad),
			contentPadding = PaddingValues(8.dp)
		) {
			item {
				Tile(
					stringResource(R.string.mirror_car_phone_screen),
					{ open(null) },
					Modifier.focusRequester(openers.getValue(Screen.Mirror)),
					!edit
				) {
					Icon(Icons.AutoMirrored.Filled.ScreenShare, null, Modifier.size(IconSize))
				}
			}
			items(apps.size, { apps[it].component.flattenToString() }) { i ->
				val app = apps[i]
				Tile(app.label, { open(app.component) }, enabled = !edit) {
					AppIcon(app.component)
					if (edit) {
						Row {
							val move = { to: Int ->
								val a = MirrorPrefs.apps.copyOf()
								val x = a.indexOf(app.component.flattenToString())
								val y = a.indexOf(apps[to].component.flattenToString())
								if (x >= 0 && y >= 0) {
									// At the end the pressed button becomes disabled and would lose the focus.
									if (to == 0 || to == apps.lastIndex) removes[i].requestFocus()
									a[x] = a[y].also { a[y] = a[x] }
									MirrorPrefs.apps = a
								}
							}
							EditButton(
								Icons.AutoMirrored.Filled.KeyboardArrowLeft,
								R.string.mirror_car_move_left,
								enabled = i > 0
							) { move(i - 1) }
							EditButton(Icons.Filled.Close, R.string.mirror_car_remove, Modifier.focusRequester(removes[i])) {
								// Before the focused button is gone.
								val next = listOfNotNull(removes.getOrNull(i + 1), removes.getOrNull(i - 1), openers[Screen.Edit])
								val _ = next.any { it.requestFocus() }
								MirrorPrefs.apps = MirrorPrefs.apps.filterNot { it == app.component.flattenToString() }.toTypedArray()
							}
							EditButton(
								Icons.AutoMirrored.Filled.KeyboardArrowRight,
								R.string.mirror_car_move_right,
								enabled = i < apps.lastIndex
							) { move(i + 1) }
						}
					}
				}
			}
			if (edit) {
				item {
					Tile(stringResource(R.string.mirror_car_add), { pick = true }) {
						Icon(Icons.Filled.Add, null, Modifier.size(IconSize))
					}
				}
			}
		}
	}

	if (pick) AppPicker(ctx) { pick = false }
}

@Composable
private fun AppPicker(ctx: Context, onDismiss: () -> Unit) {
	val all by produceState<List<LaunchableApp>?>(null) { value = launchableApps(ctx) }
	AlertDialog(
		onDismiss,
		{ TextButton(onDismiss) { Text(stringResource(R.string.mirror_car_cancel)) } },
		title = { Text(stringResource(R.string.mirror_car_add_app)) },
		text = {
			val added = MirrorPrefs.apps
			LazyColumn(Modifier.heightIn(max = 400.dp)) {
				items(all.orEmpty().filter { it.component.flattenToString() !in added }, { it.component.flattenToString() }) {
					Row(
						Modifier
							.fillMaxWidth()
							.clickable {
								MirrorPrefs.apps = added + it.component.flattenToString()
								onDismiss()
							}.padding(8.dp),
						Arrangement.spacedBy(16.dp),
						Alignment.CenterVertically
					) {
						AppIcon(it.component)
						Text(it.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
					}
				}
			}
		}
	)
}

@Composable
private fun Tile(
	label: String,
	onClick: () -> Unit,
	modifier: Modifier = Modifier,
	enabled: Boolean = true,
	content: @Composable () -> Unit
) = Column(
	modifier.clickable(enabled, onClick = onClick).padding(8.dp),
	Arrangement.spacedBy(4.dp),
	Alignment.CenterHorizontally
) {
	content()
	Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun AppIcon(c: ComponentName) {
	val icon by appIcon(c, IconSize)
	icon?.let { Image(it, null, Modifier.size(IconSize)) } ?: Box(Modifier.size(IconSize))
}

@Composable
private fun EditButton(
	icon: ImageVector,
	desc: Int,
	modifier: Modifier = Modifier,
	enabled: Boolean = true,
	onClick: () -> Unit
) = IconButton(onClick, modifier.size(40.dp), enabled) { Icon(icon, stringResource(desc)) }

@Composable
private fun MirrorScreen(onRetry: () -> Unit, onHome: () -> Unit) {
	val state by Mirror.state.collectAsState()
	var touches by remember { mutableIntStateOf(0) }
	var overlay by remember { mutableStateOf(false) }

	// Stopped elsewhere, e.g. from the phone notification, or this screen was restored in a new process.
	LaunchedEffect(Unit) {
		Mirror.state.first { it == MirrorState.Idle }
		onHome()
	}
	LaunchedEffect(touches) {
		if (touches == 0) return@LaunchedEffect
		overlay = true
		delay(5000)
		overlay = false
	}

	Box(Modifier.fillMaxSize().background(Color.Black)) {
		AndroidView({ MirrorSurface(it) { touches++ } }, Modifier.fillMaxSize())
		AnimatedVisibility(
			overlay,
			Modifier.align(Alignment.CenterStart).padding(16.dp),
			enter = fadeIn(),
			exit = fadeOut()
		) {
			Column(verticalArrangement = Arrangement.spacedBy(24.dp)) {
				val colors = IconButtonDefaults.filledIconButtonColors(Color.Black.copy(alpha = 0.5f), Color.White)
				FilledIconButton(Mirror::back, Modifier.size(64.dp), shape = CircleShape, colors = colors) {
					Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.mirror_car_back))
				}
				FilledIconButton(onHome, Modifier.size(64.dp), shape = CircleShape, colors = colors) {
					Icon(Icons.Filled.Home, stringResource(R.string.mirror_car_home))
				}
			}
		}
		val app = stringResource(R.string.app_name)
		val msg =
			when (val s = state) {
				MirrorState.Idle, MirrorState.Active -> null

				MirrorState.Starting -> stringResource(R.string.mirror_car_starting)

				MirrorState.NoAccessibility -> stringResource(
					if (MirrorAccessibilityService.isEnabled(LocalContext.current)) {
						R.string.mirror_car_accessibility_stopped
					} else {
						R.string.mirror_car_no_accessibility
					},
					app
				)

				MirrorState.Denied -> stringResource(R.string.mirror_car_denied)

				is MirrorState.Failed -> s.message
			}
		if (msg != null) {
			Card(Modifier.align(Alignment.Center).widthIn(max = 480.dp).padding(24.dp)) {
				Column(Modifier.padding(24.dp), Arrangement.spacedBy(16.dp), Alignment.CenterHorizontally) {
					Text(msg, textAlign = TextAlign.Center)
					if (state == MirrorState.Starting) {
						TextButton(Mirror::stop) { Text(stringResource(R.string.mirror_car_stop)) }
					} else {
						TextButton(onRetry) { Text(stringResource(R.string.mirror_car_retry)) }
					}
				}
			}
		}
	}
}

@SuppressLint("ViewConstructor")
private class MirrorSurface(ctx: Context, private val onTouch: () -> Unit) :
	SurfaceView(ctx),
	SurfaceHolder.Callback {
	init {
		holder.addCallback(this)
	}

	override fun surfaceCreated(holder: SurfaceHolder) = Unit

	override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) =
		Mirror.setSurface(holder.surface, width, height, resources.displayMetrics.densityDpi)

	override fun surfaceDestroyed(holder: SurfaceHolder) = Mirror.setSurface(null, 0, 0, 0)

	@SuppressLint("ClickableViewAccessibility")
	override fun onTouchEvent(e: MotionEvent): Boolean {
		Mirror.touch(e)
		if (e.actionMasked == MotionEvent.ACTION_DOWN || e.actionMasked == MotionEvent.ACTION_UP) onTouch()
		return true
	}
}

@Composable
private fun SettingsScreen(onBack: () -> Unit) =
	PreferenceScreen(stringResource(R.string.mirror_car_settings), onBack) { MirrorSettings() }

private val IconSize = 56.dp
