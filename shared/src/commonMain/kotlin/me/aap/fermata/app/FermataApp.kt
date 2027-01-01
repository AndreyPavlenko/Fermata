package me.aap.fermata.app

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.gestures.AnchoredDraggableState
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.exit_confirm
import fermata.shared.generated.resources.nav_cancel
import fermata.shared.generated.resources.nav_exit
import kotlin.random.Random
import kotlinx.coroutines.launch
import me.aap.fermata.addon.DockState
import me.aap.fermata.addon.OverlaySlot
import me.aap.fermata.addon.PanelSlot
import me.aap.fermata.addon.PlayerControls
import me.aap.fermata.addon.PlayerUi
import me.aap.fermata.addon.resolve
import me.aap.fermata.core.platform.AppLocale
import me.aap.fermata.core.platform.addBackHandler
import me.aap.fermata.core.platform.applyAppLanguage
import me.aap.fermata.core.platform.fullscreenState
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.platform.removeBackHandler
import me.aap.fermata.core.prefs.appPrefs
import me.aap.fermata.core.util.Log
import me.aap.fermata.download.ui.downloadEntries
import me.aap.fermata.media.MediaLib
import me.aap.fermata.media.MediaPrefs
import me.aap.fermata.media.Playable
import me.aap.fermata.media.Shuffle
import me.aap.fermata.nav.AddonsRoute
import me.aap.fermata.nav.AudioRoute
import me.aap.fermata.nav.BackHandlers
import me.aap.fermata.nav.GeneratorRoute
import me.aap.fermata.nav.KeyBindingsRoute
import me.aap.fermata.nav.LicensesRoute
import me.aap.fermata.nav.LocalBackHandlers
import me.aap.fermata.nav.LocalMenuActionRegistry
import me.aap.fermata.nav.LogRoute
import me.aap.fermata.nav.MediaSettingsRoute
import me.aap.fermata.nav.MenuActionRegistry
import me.aap.fermata.nav.MenuCallbacks
import me.aap.fermata.nav.Navigator
import me.aap.fermata.nav.PlayerRoute
import me.aap.fermata.nav.Route
import me.aap.fermata.nav.ServicesRoute
import me.aap.fermata.nav.SettingsRoute
import me.aap.fermata.nav.SttRoute
import me.aap.fermata.nav.SubtitlesRoute
import me.aap.fermata.nav.ThemeEditRoute
import me.aap.fermata.nav.ThemeRoute
import me.aap.fermata.nav.TranslatorRoute
import me.aap.fermata.nav.TtsRoute
import me.aap.fermata.nav.UpdatesRoute
import me.aap.fermata.nav.menuDefaults
import me.aap.fermata.player.Player
import me.aap.fermata.ui.AppKeyInput
import me.aap.fermata.ui.FocusRoot
import me.aap.fermata.ui.KeyAction
import me.aap.fermata.ui.KeyBindings
import me.aap.fermata.ui.KeyEventHandler
import me.aap.fermata.ui.KeyHost
import me.aap.fermata.ui.KeyboardModeState
import me.aap.fermata.ui.LocalKeyHost
import me.aap.fermata.ui.component.AlertDialog
import me.aap.fermata.ui.component.DonateDialog
import me.aap.fermata.ui.component.LocalBack
import me.aap.fermata.ui.component.LocalCarKeyboard
import me.aap.fermata.ui.component.LocalNativeSurfaceGuard
import me.aap.fermata.ui.component.NativeSurfaceGuard
import me.aap.fermata.ui.component.NavFocus
import me.aap.fermata.ui.component.NavLayout
import me.aap.fermata.ui.component.NavigationShell
import me.aap.fermata.ui.component.PlayUrlDialog
import me.aap.fermata.ui.controls.AudioControlPanel
import me.aap.fermata.ui.controls.LocalCaster
import me.aap.fermata.ui.controls.LocalNowPlaying
import me.aap.fermata.ui.controls.MiniControlPanel
import me.aap.fermata.ui.controls.NowPlaying
import me.aap.fermata.ui.controls.VideoControlPanel
import me.aap.fermata.ui.controls.builtInActions
import me.aap.fermata.ui.focusRootDecorator
import me.aap.fermata.ui.home.HomeScreen
import me.aap.fermata.ui.home.rememberResume
import me.aap.fermata.ui.locals
import me.aap.fermata.ui.perform
import me.aap.fermata.ui.player.MediaPlayer
import me.aap.fermata.ui.player.VideoUiState
import me.aap.fermata.ui.player.VideoViewModel
import me.aap.fermata.ui.settings.AddonsScreen
import me.aap.fermata.ui.settings.AudioScreen
import me.aap.fermata.ui.settings.GeneratorScreen
import me.aap.fermata.ui.settings.KeyBindingsScreen
import me.aap.fermata.ui.settings.LicensesScreen
import me.aap.fermata.ui.settings.LogScreen
import me.aap.fermata.ui.settings.MediaSettingsScreen
import me.aap.fermata.ui.settings.ServicesScreen
import me.aap.fermata.ui.settings.SettingsScreen
import me.aap.fermata.ui.settings.SpeechToTextScreen
import me.aap.fermata.ui.settings.SubtitlesScreen
import me.aap.fermata.ui.settings.TextToSpeechScreen
import me.aap.fermata.ui.settings.ThemeEditScreen
import me.aap.fermata.ui.settings.ThemeScreen
import me.aap.fermata.ui.settings.TranslatorScreen
import me.aap.fermata.ui.theme.Theme
import org.jetbrains.compose.resources.stringResource

/** The controls take the arrows and OK when shown, so not from an open menu. */
internal fun controlsHidden(ui: VideoUiState, status: Player.State.Status) =
	!ui.controlsVisible && ui.menu == null && status != Player.State.Status.Error

@Composable
fun FermataApp(config: AppConfig) {
	val app = appVm()
	val service = config.playbackService
	val addons = config.addons
	val video = viewModel<VideoViewModel> { VideoViewModel(config.playerFactory, service) }
	val control = config.control
	val navigator = control.navigator
	val screens by addons.screens.collectAsState()
	val playerUis by addons.playerUis.collectAsState()
	val overlays by addons.overlays.collectAsState()
	val overlaySupported = getPlatform().videoOverlaySupported
	val surfaceGuard = remember(overlaySupported) { if (overlaySupported) null else NativeSurfaceGuard() }
	val backHandlers = remember { BackHandlers() }
	val scope = rememberCoroutineScope()
	val bindings = remember { KeyBindings(appPrefs) }
	val videoUi by video.ui.collectAsState()
	val current = service.current.collectAsState()
	val currentMedia by current
	val playback = service.state.collectAsState()
	// Not the whole state: the root must not recompose on position ticks.
	val status by remember(playback) { derivedStateOf { playback.value.status } }
	val currentStack = navigator.currentStack
	val active = currentStack?.lastOrNull() as? PlayerRoute
	val isPlayer = active != null && active.id == currentMedia?.id
	LaunchedEffect(active != null) { if (active == null) video.exitFullscreen() }
	val owner = navigator.stacks.entries.firstOrNull { (_, stack) -> stack.lastOrNull() is PlayerRoute }
	val kind by service.kind.collectAsState()
	val ended by service.ended.collectAsState()
	val assistants by addons.assistants.collectAsState()
	val inputMode = LocalInputModeManager.current
	val keyboard = remember { KeyboardModeState(inputMode, getPlatform().isTv) }
	val menuRegistry = remember { MenuActionRegistry() }
	val lifecycle = LocalLifecycleOwner.current
	val keyHost = remember { KeyHost(lifecycle, keyboard) }
	val navFocus = remember { NavFocus(keyHost) }
	var menuOpen by remember { mutableStateOf(false) }
	var showUrl by remember { mutableStateOf(false) }
	var donate by remember { mutableStateOf(false) }
	val defaults =
		remember(control) {
			menuDefaults(
				MenuCallbacks(
					playUrl = { showUrl = true },
					lastPlayed = { scope.launch { control.open(MediaLib.last) } },
					donate = { donate = true },
					exit = control::exit
				)
			)
		}

	var confirmExit by remember { mutableStateOf(false) }
	val back =
		remember(control) {
			{ if (!backHandlers.handle() && !control.pop()) confirmExit = true }
		}
	DisposableEffect(control) {
		val reg = control.onBack(back)
		onDispose(reg::close)
	}
	val hasPrev = rememberHasAdjacent(currentMedia, false)
	val hasNext = rememberHasAdjacent(currentMedia, true)
	val controls =
		remember(service, playback, video) {
			PlayerControls(
				service,
				playback,
				service.kind,
				hasNext,
				hasPrev,
				{ control.adjacent(true) },
				{ control.adjacent(false) },
				control::stop,
				video::setSpeed,
				video::setAudioTrack,
				FocusRequester()
			)
		}
	val addonPanels by addons.controlPanels.collectAsState()
	val addonActions = addons.controlActions.collectAsState()
	val actions = remember { derivedStateOf { (builtInActions + addonActions.value).sortedBy { it.order } } }
	val panels =
		remember(video, addonPanels) {
			listOf(VideoControlPanel(video), MiniControlPanel, AudioControlPanel(actions)) +
				addonPanels
		}
	val dockDrag = remember { AnchoredDraggableState(app.expanded) }
	LaunchedEffect(dockDrag) { snapshotFlow { dockDrag.settledValue }.collect { app.expanded = it } }
	val nowPlaying =
		remember(dockDrag) {
			NowPlaying(service, current, derivedStateOf { playback.value.isPlaying }, derivedStateOf { dockDrag.settledValue })
		}
	// The player route if any, else the list of the current track.
	val openDock by rememberUpdatedState<() -> Unit>({
		owner?.let { navigator.open(it.key) }
			?: currentMedia?.let(control::show)
	})

	val currentAddon = navigator.current?.substringBefore('/')
	val entries =
		remember(screens, playerUis, currentAddon, video, controls, panels) {
			val drop: (Route) -> NavEntry<Route> = { route ->
				NavEntry(route) {
					LaunchedEffect(route) {
						Log.w { "Dropping unknown route $route" }
						navigator.drop(route)
					}
				}
			}
			// The current launcher's addon first: several addons render a MediaRoute.
			val addonEntries =
				screens
					.sortedByDescending { it.addon == currentAddon }
					.foldRight(drop) { s, next -> entryProvider(fallback = next) { s.block(this, navigator) } }
			entryProvider<Route>(fallback = addonEntries) {
				entry<SettingsRoute> {
					SettingsScreen(
						onOpen = navigator::push,
						onNavigateBack = back,
						theme = app.themeSpec,
						onSelectTheme = { app.theme = it },
						language = app.effectiveLanguage,
						onSelectLanguage = {
							applyAppLanguage(it)
							app.language = it
						}
					)
				}
				entry<AudioRoute> { AudioScreen(back) }
				entry<SubtitlesRoute> {
					SubtitlesScreen(
						null,
						onShowGenerator = { navigator.push(GeneratorRoute) },
						onShowTranslator = { navigator.push(TranslatorRoute) },
						onNavigateBack = back
					)
				}
				entry<GeneratorRoute> { GeneratorScreen(null, back) }
				entry<MediaSettingsRoute> { MediaSettingsScreen(it.id, it.page, navigator::push, back) }
				downloadEntries(navigator)
				entry<TranslatorRoute> { TranslatorScreen(null, back) }
				entry<me.aap.fermata.nav.ChromecastRoute> {
					me.aap.fermata.ui.settings
						.ChromecastScreen(navigator::back)
				}
				entry<me.aap.fermata.nav.ProxyRoute> {
					me.aap.fermata.ui.settings
						.ProxyScreen(navigator::back)
				}
				entry<ThemeRoute> {
					ThemeScreen(
						themes = app.themes,
						selected = app.theme,
						onSelect = { app.theme = it },
						onEdit = { id, copy -> navigator.push(ThemeEditRoute(id, copy)) },
						onRemove = app::removeTheme,
						onNavigateBack = navigator::back
					)
				}
				entry<ThemeEditRoute> { r ->
					val initial =
						remember(r) {
							val base = app.themes.firstOrNull { it.id == r.id } ?: app.themeSpec
							if (r.copy) {
								base.copy(
									id = "c" + Random.nextLong().toULong().toString(36),
									name = "${base.name} +"
								)
							} else {
								base
							}
						}
					ThemeEditScreen(initial, {
						app.saveTheme(it)
						navigator.back()
					}, navigator::back)
				}
				entry<KeyBindingsRoute> { KeyBindingsScreen(bindings, navigator::back) }
				entry<LogRoute> { LogScreen(navigator::back) }
				entry<LicensesRoute> { LicensesScreen(navigator::back) }
				entry<ServicesRoute> {
					ServicesScreen({ navigator.push(SttRoute) }, { navigator.push(TtsRoute) }, navigator::back)
				}
				entry<SttRoute> { SpeechToTextScreen(navigator::back) }
				entry<TtsRoute> { TextToSpeechScreen(navigator::back) }
				entry<AddonsRoute> { AddonsScreen(addons, navigator::push, navigator::back) }
				getPlatform().updater?.let { entry<UpdatesRoute> { _ -> it.Screen(navigator::back) } }
				addons.installer?.let { with(it) { screens(navigator) } }
				entry<PlayerRoute> { route ->
					currentMedia?.takeIf { it.id == route.id }?.let { media ->
						val ui = playerUis.lastOrNull { it.scheme == media.provider.scheme }
						if (ui != null) return@let ui.content(PlayerUi(control::stop), media)
						MediaPlayer(
							media = media,
							vm = video,
							controls = controls,
							panels = panels,
							surfaceContent = config.surfaceContent
						)
					}
				}
			}
		}

	val keys =
		remember(bindings, scope, control, video) {
			KeyEventHandler(bindings, scope) {
				if (!(it == KeyAction.Back && keyHost.closePopup()) && !control.perform(it)) {
					when (it) {
						KeyAction.Menu -> {
							menuOpen = !menuOpen
						}

						KeyAction.Fullscreen -> {
							video.toggleFullscreen()
						}

						else -> {}
					}
				}
			}
		}
	DisposableEffect(keyHost) {
		AppKeyInput.add(keyHost)
		onDispose { AppKeyInput.remove(keyHost) }
	}
	DisposableEffect(keys) {
		keyHost.handler = keys
		onDispose {
			keyHost.handler = null
			keys.cancel()
		}
	}
	val focusManager = LocalFocusManager.current
	val controlsHidden = isPlayer && controlsHidden(videoUi, status)
	DisposableEffect(controlsHidden) {
		keyHost.showControls = if (controlsHidden) video::showControls else null
		onDispose { keyHost.showControls = null }
	}
	// The playback service is process-wide, shared by the other hosts: released only on the process exit.
	DisposableEffect(video) {
		onDispose {
			navigator.flush()
			flushPrefs(addons)
		}
	}
	DisposableEffect(Unit) {
		val handler = { back() }
		addBackHandler(handler)
		onDispose { removeBackHandler(handler) }
	}
	AppLocale(app.effectiveLanguage) {
		Theme(app.themeSpec, systemBars = true) {
			CompositionLocalProvider(
				LocalKeyHost provides keyHost,
				*keyboard.locals,
				LocalMenuActionRegistry provides menuRegistry,
				LocalBackHandlers provides backHandlers,
				LocalCaster provides config.caster,
				LocalNowPlaying provides nowPlaying,
				LocalNativeSurfaceGuard provides surfaceGuard
			) {
				BoxWithConstraints {
					val fullscreen by fullscreenState.collectAsState()
					val isFullscreen = fullscreen || (isPlayer && videoUi.fullscreen)
					val layout = if (isFullscreen) NavLayout.Hidden else NavLayout.of(maxWidth)
					DisposableEffect(focusManager, layout) {
						keyHost.moveFocus = { focusManager.moveFocus(it) || navFocus.move(it, layout) }
						onDispose { keyHost.moveFocus = null }
					}
					val media = currentMedia
					val visible =
						!isFullscreen && media != null && !media.ownUi && !isPlayer && !ended && status != Player.State.Status.Idle
					val panel = media?.let { panels.resolve(PanelSlot.Dock, it, kind) }
					// The mini panel is a bar only: as the end panel it would take the whole width.
					val expandable =
						media != null && panel !== MiniControlPanel &&
							(media.parent?.id in nowPlaying.lists || navigator.launcherOf(media.provider.scheme) == null)
					val mode = dockMode(maxWidth - layout.width, maxHeight, visible, expandable)
					val dock: @Composable (DockState.Side, Modifier) -> Unit = { side, modifier ->
						val state = remember(side, mode) { DockState(side, mode != DockMode.Bar, dockDrag) { openDock() } }
						media?.let { panel?.Content(controls, it, state, modifier) }
					}
					NavigationShell(
						layout,
						navigator.launchers,
						navigator.current,
						{
							when (it) {
								null -> control.home()
								Navigator.SYSTEM -> control.push(SettingsRoute)
								else -> navigator.open(it)
							}
						},
						defaults + menuRegistry.actions.filterNot { a -> defaults.any { it.id == a.id } },
						menuOpen,
						{ menuOpen = it },
						assistants.lastOrNull()?.let { it::activate },
						navFocus,
						Modifier.pointerInput(keyboard) {
							awaitPointerEventScope {
								while (true) if (awaitPointerEvent().type == PointerEventType.Press) keyboard.deactivate()
							}
						}.onPreviewKeyEvent {
							// Also in the rail: with hidden controls the next key would take the focus out of it.
							if (it.type == KeyEventType.KeyDown) video.keepControls()
							false
						},
						currentStack.orEmpty()
					) {
						Scaffold(
							bottomBar = {
								if (mode == DockMode.Bar || mode == DockMode.Bottom) dock(DockState.Side.Bottom, Modifier)
							},
							contentWindowInsets = if (isFullscreen) WindowInsets(0) else ScaffoldDefaults.contentWindowInsets
						) { padding ->
							Row(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
								Column(Modifier.weight(1f).fillMaxHeight()) {
									Box(
										Modifier
											.weight(1f)
											.fillMaxWidth()
											// Clickables and the video surface consume their taps, so this gets only double taps on free space.
											.pointerInput(video) { detectTapGestures(onDoubleTap = { video.toggleFullscreen() }) }
									) {
										// Home is not in a back stack, which would save its focus.
										val home = rememberSaveableStateHolder()
										if (navigator.current == null) {
											home.SaveableStateProvider("home") {
												FocusRoot {
													HomeScreen(
														launchers = navigator.launchers,
														resume = rememberResume(navigator),
														playing = currentMedia?.id?.takeIf { nowPlaying.playing.value },
														onOpen = { navigator.open(it.id) },
														onMove = navigator::moveLauncher,
														onResume = { scope.launch { control.open(it.id) } },
														onPlayPause = { r ->
															if (r.id == currentMedia?.id) {
																control.playPause()
															} else {
																scope.launch { (MediaLib.get(r.id) as? Playable)?.let(service::play) }
															}
														}
													)
												}
											}
										} else {
											CompositionLocalProvider(LocalBack provides back.takeIf { navigator.canPop }) {
												NavDisplay(
													backStack = currentStack.orEmpty(),
													onBack = back,
													entryDecorators =
														listOf(
															rememberSaveableStateHolderNavEntryDecorator(),
															remember { focusRootDecorator() }
														),
													entryProvider = entries,
													transitionSpec = { transition() },
													popTransitionSpec = { transition(true) },
													predictivePopTransitionSpec = { transition(true) }
												)
											}
										}
										if (showUrl) {
											PlayUrlDialog(
												onOpen = {
													control.playUrl(it)
													showUrl = false
												},
												onDismiss = { showUrl = false }
											)
										}
										if (donate) DonateDialog { donate = false }
										if (confirmExit) {
											AlertDialog(
												onDismissRequest = { confirmExit = false },
												title = { Text(stringResource(Res.string.nav_exit)) },
												text = { Text(stringResource(Res.string.exit_confirm)) },
												confirmButton = { TextButton(control::exit) { Text(stringResource(Res.string.nav_exit)) } },
												dismissButton = {
													TextButton({ confirmExit = false }) { Text(stringResource(Res.string.nav_cancel)) }
												}
											)
										}
									}
									if (!overlaySupported) {
										Column(
											Modifier.fillMaxWidth(),
											horizontalAlignment = Alignment.CenterHorizontally
										) {
											overlays.forEach { if (it.slot == OverlaySlot.Bottom) it.content() }
										}
									}
								}
								if (mode == DockMode.End) dock(DockState.Side.End, Modifier.fillMaxHeight())
							}
						}
					}
					if (overlaySupported) {
						overlays.forEach { if (it.slot == OverlaySlot.Free) it.content() }
						Box(
							Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(bottom = 12.dp),
							Alignment.BottomCenter
						) {
							Column(horizontalAlignment = Alignment.CenterHorizontally) {
								if (LocalCarKeyboard.current == null) {
									getPlatform().updater?.Overlay {
										control.push(SettingsRoute)
										control.push(UpdatesRoute)
									}
								}
								overlays.forEach { if (it.slot == OverlaySlot.Bottom) it.content() }
							}
						}
					}
				}
			}
		}
	}
}

/** Media with own [Playable.player] skips itself, so it always has siblings to step to. */
@Composable
internal fun rememberHasAdjacent(media: Playable?, forward: Boolean): State<Boolean> =
	produceState(true, media, forward, MediaPrefs[media?.parent, Shuffle], MediaLib.version) {
		value = media != null && (media.player != null || MediaLib.adjacent(media, forward) != null)
	}

private fun transition(pop: Boolean = false) = if (getPlatform().videoOverlaySupported) {
	val direction = if (pop) -1 else 1
	slideInHorizontally { it / 5 * direction } + fadeIn() togetherWith
		slideOutHorizontally { -it / 5 * direction } + fadeOut()
} else {
	EnterTransition.None togetherWith ExitTransition.None
}
