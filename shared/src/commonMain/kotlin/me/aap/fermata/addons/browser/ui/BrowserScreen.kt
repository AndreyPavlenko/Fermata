package me.aap.fermata.addons.browser.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.GppBad
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.browser_adblock_site
import fermata.shared.generated.resources.browser_address
import fermata.shared.generated.resources.browser_back
import fermata.shared.generated.resources.browser_bookmark
import fermata.shared.generated.resources.browser_bookmark_removed
import fermata.shared.generated.resources.browser_clear
import fermata.shared.generated.resources.browser_close_tab
import fermata.shared.generated.resources.browser_desktop_version
import fermata.shared.generated.resources.browser_forward
import fermata.shared.generated.resources.browser_home
import fermata.shared.generated.resources.browser_new_tab
import fermata.shared.generated.resources.browser_new_tab_title
import fermata.shared.generated.resources.browser_no_bookmarks
import fermata.shared.generated.resources.browser_no_bookmarks_hint
import fermata.shared.generated.resources.browser_reload
import fermata.shared.generated.resources.browser_remove_bookmark
import fermata.shared.generated.resources.browser_tabs
import fermata.shared.generated.resources.browser_undo
import fermata.shared.generated.resources.nav_menu
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import me.aap.fermata.addons.browser.data.BrowserTabs
import me.aap.fermata.addons.browser.data.toWebUrl
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.platform.keepScreenOn
import me.aap.fermata.core.platform.setFullscreen
import me.aap.fermata.core.prefs.browserPrefs
import me.aap.fermata.core.util.Log
import me.aap.fermata.ui.component.Action
import me.aap.fermata.ui.component.BlockNativeSurfaces
import me.aap.fermata.ui.component.DropdownMenu
import me.aap.fermata.ui.component.LoadError
import me.aap.fermata.ui.component.LocalCarKeyboard
import me.aap.fermata.ui.excludeKeyBindingsOnFocus
import me.aap.fermata.ui.focusRing
import me.aap.fermata.web.WebSession
import me.aap.fermata.web.adblock.adBlocker
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

@Serializable
data class Bookmark(val url: String, val title: String)

private var bookmarksJson by browserPrefs("[]")
private val bookmarkList = ListSerializer(Bookmark.serializer())
private val forwardWidth = 600.dp
private val tabStripWidth = 840.dp

@Composable
internal fun BrowserScreen(browser: BrowserTabs, onHome: () -> Unit) {
	LaunchedEffect(browser.tabs.isEmpty()) { if (browser.tabs.isEmpty()) browser.openInitial() }
	val tab = browser.active ?: return
	LaunchedEffect(tab) { browser.resume(tab) }
	val state by tab.state.collectAsState()
	var bookmarks by remember {
		mutableStateOf(
			try {
				Json.decodeFromString(bookmarkList, bookmarksJson).distinctBy(Bookmark::url)
			} catch (e: Exception) {
				Log.w(e) { "Failed to decode bookmarks" }
				emptyList()
			}
		)
	}
	var editing by remember { mutableStateOf(false) }
	val snackbar = remember { SnackbarHostState() }
	val scope = rememberCoroutineScope()
	val focus = LocalFocusManager.current
	val bookmarked = remember(bookmarks, state.url) { bookmarks.any { it.url == state.url } }
	val removedMsg = stringResource(Res.string.browser_bookmark_removed)
	val undoLabel = stringResource(Res.string.browser_undo)

	fun saveBookmarks(list: List<Bookmark>) {
		bookmarks = list
		bookmarksJson = Json.encodeToString(bookmarkList, list)
	}

	fun removeBookmark(item: Bookmark) {
		val idx = bookmarks.indexOf(item)
		if (idx < 0) return
		saveBookmarks(bookmarks - item)
		scope.launch {
			snackbar.currentSnackbarData?.dismiss()
			if (snackbar.showSnackbar(removedMsg, undoLabel, duration = SnackbarDuration.Short) ==
				SnackbarResult.ActionPerformed
			) {
				if (bookmarks.none { it.url == item.url }) {
					saveBookmarks(bookmarks.toMutableList().apply { add(idx.coerceIn(0, size), item) })
				}
			}
		}
	}

	val toggleBookmark: () -> Unit = {
		if (bookmarked) {
			bookmarks.firstOrNull { it.url == state.url }?.let(::removeBookmark)
		} else {
			snackbar.currentSnackbarData?.dismiss()
			saveBookmarks(bookmarks + Bookmark(state.url, state.title.ifEmpty { state.url }))
		}
	}
	// Native web views take input focus without Compose noticing.
	DisposableEffect(tab, focus) {
		tab.onFocus = { focus.clearFocus(true) }
		onDispose { tab.onFocus = {} }
	}
	if (state.fullscreen) {
		DisposableEffect(Unit) {
			setFullscreen(true)
			keepScreenOn(true)
			onDispose {
				keepScreenOn(false)
				setFullscreen(false)
			}
		}
	}
	val root = if (LocalCarKeyboard.current == null) Modifier.fillMaxSize().imePadding() else Modifier.fillMaxSize()
	BoxWithConstraints(root) {
		val strip = maxWidth >= tabStripWidth
		val showForward = maxWidth >= forwardWidth
		LaunchedEffect(strip) { if (strip) browser.showTabs = false }
		Column(Modifier.fillMaxSize()) {
			if (!state.fullscreen) {
				val ring = Modifier.focusRing(CircleShape)
				val adblockEnabled = state.url.isNotEmpty() && !adBlocker.isAllowed(state.url)
				val adblockIcon = if (adblockEnabled) Icons.Default.Shield else Icons.Default.GppBad
				val toggleAdblock: () -> Unit = {
					adBlocker.toggleSite(state.url)
					tab.reload()
				}
				val desktopSupported = getPlatform().isAndroid
				val toggleDesktop: () -> Unit = { browser.desktopMode = !browser.desktopMode }
				Row(
					Modifier.fillMaxWidth().padding(horizontal = 4.dp),
					horizontalArrangement = Arrangement.spacedBy(8.dp),
					verticalAlignment = Alignment.CenterVertically
				) {
					AnimatedVisibility(!editing) {
						Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
							Action(Icons.Default.Home, Res.string.browser_home, modifier = ring, onClick = onHome)
							Action(
								Icons.AutoMirrored.Filled.ArrowBack,
								Res.string.browser_back,
								state.canGoBack,
								ring,
								tab::back
							)
							if (showForward) {
								Action(
									Icons.AutoMirrored.Filled.ArrowForward,
									Res.string.browser_forward,
									state.canGoForward,
									ring,
									tab::forward
								)
							}
						}
					}
					AddressBar(
						url = state.url,
						editing = editing,
						bookmarked = bookmarked,
						showBookmark = showForward,
						modifier = Modifier.weight(1f),
						onEditing = { editing = it },
						onReload = tab::reload,
						onBookmark = toggleBookmark
					) {
						browser.load(tab, toWebUrl(it))
						browser.showTabs = false
					}
					if (showForward) {
						if (!editing && state.url.isNotEmpty()) {
							IconToggleButton(adblockEnabled, { toggleAdblock() }, ring) {
								Icon(adblockIcon, stringResource(Res.string.browser_adblock_site))
							}
						}
						if (!editing && desktopSupported) {
							IconToggleButton(browser.desktopMode, { toggleDesktop() }, ring) {
								Icon(Icons.Default.DesktopWindows, stringResource(Res.string.browser_desktop_version))
							}
						}
					} else {
						AnimatedVisibility(!editing) {
							var overflow by remember { mutableStateOf(false) }
							Box {
								Action(Icons.Default.MoreVert, Res.string.nav_menu, modifier = ring) { overflow = true }
								if (overflow) BlockNativeSurfaces()
								DropdownMenu(overflow, { overflow = false }) {
									DropdownMenuItem(
										text = { Text(stringResource(Res.string.browser_forward)) },
										leadingIcon = { Icon(Icons.AutoMirrored.Filled.ArrowForward, null) },
										enabled = state.canGoForward,
										onClick = {
											overflow = false
											tab.forward()
										}
									)
									if (state.url.isNotEmpty()) {
										val star = if (bookmarked) Icons.Default.Star else Icons.Default.StarBorder
										CheckItem(Res.string.browser_bookmark, star, bookmarked) {
											overflow = false
											toggleBookmark()
										}
										CheckItem(Res.string.browser_adblock_site, adblockIcon, adblockEnabled) {
											overflow = false
											toggleAdblock()
										}
									}
									if (desktopSupported) {
										CheckItem(Res.string.browser_desktop_version, Icons.Default.DesktopWindows, browser.desktopMode) {
											overflow = false
											toggleDesktop()
										}
									}
								}
							}
						}
					}
					if (!strip) {
						AnimatedVisibility(!editing) {
							TabsButton(browser.listed.size) { browser.showTabs = !browser.showTabs }
						}
					}
				}
				if (strip) TabStrip(browser)
				// Fixed height, so that loading does not resize the page.
				Box(Modifier.fillMaxWidth().height(2.dp)) {
					if (state.loading) LinearProgressIndicator(Modifier.fillMaxSize())
				}
			}
			// The desktop web view paints above Compose, so anything shown over it must replace it instead.
			val content = Modifier.fillMaxSize()
			val loadError = state.error
			val overlaySupported = getPlatform().videoOverlaySupported
			Box(Modifier.weight(1f).fillMaxWidth()) {
				when {
					browser.showTabs -> {
						TileGrid(content) {
							item(key = "new") {
								Tile(stringResource(Res.string.browser_new_tab), false, {
									if (browser.listed.isNotEmpty()) browser.open()
									browser.showTabs = false
								}) {
									Icon(Icons.Default.Add, null, Modifier.size(40.dp), MaterialTheme.colorScheme.primary)
								}
							}
							items(browser.listed, key = WebSession::id) { item ->
								val title = tabTitle(item)
								val active = item === browser.active
								Tile(
									title,
									active,
									{
										browser.active = item
										browser.showTabs = false
									},
									{ browser.close(item) },
									modifier = Modifier.semantics { selected = active }
								) {
									Initial(title, active)
								}
							}
						}
					}

					tab !in browser.started -> {
						if (bookmarks.isEmpty()) {
							Column(
								content.padding(24.dp),
								horizontalAlignment = Alignment.CenterHorizontally,
								verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically)
							) {
								Icon(
									Icons.Default.StarBorder,
									null,
									Modifier.size(48.dp),
									MaterialTheme.colorScheme.onSurfaceVariant
								)
								Text(
									stringResource(Res.string.browser_no_bookmarks),
									style = MaterialTheme.typography.titleMedium,
									textAlign = TextAlign.Center
								)
								Text(
									stringResource(Res.string.browser_no_bookmarks_hint),
									style = MaterialTheme.typography.bodyMedium,
									color = MaterialTheme.colorScheme.onSurfaceVariant,
									textAlign = TextAlign.Center
								)
							}
						} else {
							TileGrid(content) {
								items(bookmarks, key = Bookmark::url) { item ->
									Tile(
										item.title,
										false,
										{ browser.load(tab, item.url) },
										{ removeBookmark(item) },
										Res.string.browser_remove_bookmark
									) {
										Initial(item.title)
									}
								}
							}
						}
					}

					else -> {
						// Shrunk, not removed: re-attaching the native view makes AWT focus the address bar again.
						key(tab) { tab.Content(if (loadError == null || overlaySupported) content else Modifier.size(0.dp)) }
						if (loadError != null) {
							Surface(content) { LoadError(loadError, tab::reload, content) }
						}
					}
				}
				if (editing &&
					LocalCarKeyboard.current != null
				) {
					Box(
						Modifier
							.matchParentSize()
							.clickable(interactionSource = null, indication = null) { focus.clearFocus(true) }
					)
				}
			}
			// Docked below the web surface so desktop JCEF never paints over the Undo bar.
			if (!state.fullscreen) SnackbarHost(snackbar)
		}
	}
}

@Composable
private fun AddressBar(
	url: String,
	editing: Boolean,
	bookmarked: Boolean,
	showBookmark: Boolean,
	modifier: Modifier,
	onEditing: (Boolean) -> Unit,
	onReload: () -> Unit,
	onBookmark: () -> Unit,
	onOpen: (String) -> Unit
) {
	val text = rememberTextFieldState(url)
	LaunchedEffect(url) { if (!editing) text.setTextAndPlaceCursorAtEnd(url) }
	val focus = LocalFocusManager.current
	val colors = MaterialTheme.colorScheme
	val submit = {
		if (text.text.isNotBlank()) {
			onOpen(text.text.toString())
			focus.clearFocus(true)
		}
	}
	BasicTextField(
		text,
		lineLimits = TextFieldLineLimits.SingleLine,
		textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
		cursorBrush = SolidColor(colors.primary),
		keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
		onKeyboardAction = { submit() },
		modifier =
			modifier
				.heightIn(min = 48.dp)
				.focusRing(CircleShape)
				.onFocusChanged {
					onEditing(it.isFocused)
					if (!it.isFocused) text.setTextAndPlaceCursorAtEnd(url)
				}.excludeKeyBindingsOnFocus()
				.onPreviewKeyEvent {
					if (it.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
					when (it.key) {
						Key.Enter, Key.NumPadEnter -> {
							submit()
							true
						}

						Key.Escape -> {
							focus.clearFocus(true)
							true
						}

						else -> {
							false
						}
					}
				},
		decorator = { field ->
			Surface(shape = CircleShape, color = colors.surfaceContainerHigh) {
				Row(
					Modifier.padding(start = 16.dp).heightIn(min = 48.dp),
					horizontalArrangement = Arrangement.spacedBy(8.dp),
					verticalAlignment = Alignment.CenterVertically
				) {
					Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
						if (text.text.isEmpty()) {
							Text(
								stringResource(Res.string.browser_address),
								style = MaterialTheme.typography.bodyMedium,
								color = colors.onSurfaceVariant,
								maxLines = 1,
								overflow = TextOverflow.Ellipsis
							)
						}
						field()
					}
					val ring = Modifier.focusRing(CircleShape)
					if (editing) {
						if (text.text.isNotEmpty()) {
							Action(Icons.Default.Close, Res.string.browser_clear, modifier = ring) { text.clearText() }
						}
					} else if (url.isNotEmpty()) {
						if (showBookmark) {
							IconToggleButton(bookmarked, { onBookmark() }, ring) {
								Icon(
									if (bookmarked) Icons.Default.Star else Icons.Default.StarBorder,
									stringResource(Res.string.browser_bookmark)
								)
							}
						}
						Action(Icons.Default.Refresh, Res.string.browser_reload, modifier = ring, onClick = onReload)
					}
				}
			}
		}
	)
}

@Composable
private fun CheckItem(label: StringResource, icon: ImageVector, checked: Boolean, onClick: () -> Unit) =
	DropdownMenuItem(
		text = { Text(stringResource(label)) },
		leadingIcon = { Icon(icon, null) },
		trailingIcon = { Checkbox(checked, null) },
		modifier =
			Modifier.semantics {
				role = Role.Checkbox
				toggleableState = ToggleableState(checked)
			},
		onClick = onClick
	)

@Composable
private fun TabsButton(count: Int, onClick: () -> Unit) {
	val label = stringResource(Res.string.browser_tabs)
	IconButton(
		onClick,
		Modifier.focusRing(CircleShape).semantics { contentDescription = "$label: $count" }
	) {
		Box(
			Modifier
				.defaultMinSize(minWidth = 24.dp, minHeight = 24.dp)
				.border(BorderStroke(2.dp, LocalContentColor.current), RoundedCornerShape(6.dp))
				.padding(horizontal = 4.dp, vertical = 2.dp),
			contentAlignment = Alignment.Center
		) {
			Text(
				if (count > 99) ":D" else "$count",
				style = MaterialTheme.typography.labelSmall,
				maxLines = 1,
				softWrap = false
			)
		}
	}
}

@Composable
private fun TabStrip(browser: BrowserTabs) {
	LazyRow(
		Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
		horizontalArrangement = Arrangement.spacedBy(8.dp),
		verticalAlignment = Alignment.CenterVertically
	) {
		items(browser.listed, key = WebSession::id) { tab ->
			val selected = tab === browser.active
			Surface(
				selected = selected,
				onClick = { browser.active = tab },
				modifier = Modifier.focusRing(CircleShape),
				shape = CircleShape,
				color = MaterialTheme.colorScheme.run { if (selected) secondaryContainer else surfaceContainerHigh }
			) {
				Row(Modifier.padding(start = 16.dp).heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
					Text(
						tabTitle(tab),
						Modifier.widthIn(max = 180.dp),
						style = MaterialTheme.typography.labelLarge,
						maxLines = 1,
						overflow = TextOverflow.Ellipsis
					)
					IconButton({ browser.close(tab) }, Modifier.focusRing(CircleShape)) {
						Icon(Icons.Default.Close, stringResource(Res.string.browser_close_tab), Modifier.size(18.dp))
					}
				}
			}
		}
		item(key = "new") {
			Action(Icons.Default.Add, Res.string.browser_new_tab, modifier = Modifier.focusRing(CircleShape)) { browser.open() }
		}
	}
}

@Composable
private fun tabTitle(tab: WebSession): String {
	val state by tab.state.collectAsState()
	return state.title.ifEmpty { stringResource(Res.string.browser_new_tab_title) }
}

@Composable
private fun TileGrid(modifier: Modifier, content: LazyGridScope.() -> Unit) {
	LazyVerticalGrid(
		columns = GridCells.Adaptive(140.dp),
		modifier = modifier,
		contentPadding = PaddingValues(16.dp),
		horizontalArrangement = Arrangement.spacedBy(12.dp),
		verticalArrangement = Arrangement.spacedBy(12.dp),
		content = content
	)
}

@Composable
private fun Tile(
	title: String,
	selected: Boolean,
	onClick: () -> Unit,
	onClose: (() -> Unit)? = null,
	closeLabel: StringResource = Res.string.browser_close_tab,
	modifier: Modifier = Modifier,
	icon: @Composable () -> Unit
) {
	val colors = MaterialTheme.colorScheme
	val shape = MaterialTheme.shapes.large
	ElevatedCard(
		onClick = onClick,
		modifier = modifier.fillMaxWidth().heightIn(min = 140.dp).focusRing(shape),
		shape = shape,
		colors =
			CardDefaults.elevatedCardColors(
				containerColor = if (selected) colors.secondaryContainer else colors.surfaceContainerHigh,
				contentColor = if (selected) colors.onSecondaryContainer else colors.onSurface
			)
	) {
		Box(Modifier.fillMaxWidth().defaultMinSize(minHeight = 140.dp)) {
			Column(
				Modifier.fillMaxWidth().align(Alignment.Center).padding(16.dp),
				horizontalAlignment = Alignment.CenterHorizontally,
				verticalArrangement = Arrangement.Center
			) {
				icon()
				Text(
					title,
					Modifier.fillMaxWidth().padding(top = 8.dp),
					style = MaterialTheme.typography.labelLarge,
					textAlign = TextAlign.Center,
					maxLines = 2,
					overflow = TextOverflow.Ellipsis
				)
			}
			if (onClose != null) {
				Action(
					Icons.Default.Close,
					closeLabel,
					modifier = Modifier.align(Alignment.TopEnd).focusRing(CircleShape),
					onClick = onClose
				)
			}
		}
	}
}

@Composable
private fun Initial(title: String, selected: Boolean = false) {
	val t = title.trimStart()
	val glyph = if (t.length >= 2 && t[0].isHighSurrogate()) t.take(2) else t.take(1).uppercase()
	Text(
		glyph,
		style = MaterialTheme.typography.displaySmall,
		color = MaterialTheme.colorScheme.run { if (selected) onSecondaryContainer else primary }
	)
}
