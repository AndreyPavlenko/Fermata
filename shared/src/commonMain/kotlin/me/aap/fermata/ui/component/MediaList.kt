package me.aap.fermata.ui.component

import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitVerticalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.verticalDrag
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.LiveTv
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalRippleThemeConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RippleDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.error_generic
import fermata.shared.generated.resources.error_message
import fermata.shared.generated.resources.folders_pick_cancel
import fermata.shared.generated.resources.item_menu
import fermata.shared.generated.resources.media_count
import fermata.shared.generated.resources.move_down
import fermata.shared.generated.resources.move_up
import fermata.shared.generated.resources.player_live
import fermata.shared.generated.resources.remove_confirm
import fermata.shared.generated.resources.reorder
import fermata.shared.generated.resources.search_empty
import fermata.shared.generated.resources.tv_remove
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.service.MediaMeta
import me.aap.fermata.core.util.formatLocal
import me.aap.fermata.media.Archived
import me.aap.fermata.media.Browsable
import me.aap.fermata.media.Media
import me.aap.fermata.media.MediaKind
import me.aap.fermata.media.MediaLib
import me.aap.fermata.media.MediaMenuHost
import me.aap.fermata.media.MediaMenuItem
import me.aap.fermata.media.Playable
import me.aap.fermata.media.formatDuration
import me.aap.fermata.media.mediaKind
import me.aap.fermata.ui.LocalKeyboardMode
import me.aap.fermata.ui.controls.LocalNowPlaying
import me.aap.fermata.ui.controls.SubtitlePane
import me.aap.fermata.ui.controls.rememberPlaybackClock
import me.aap.fermata.ui.focusRing
import me.aap.fermata.ui.theme.tnum
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/** Reloaded when [MediaMeta.expires]. */
@Composable
fun rememberMeta(m: Media?): MediaMeta? {
	if (m == null) return null
	return produceState<MediaMeta?>(null, m) {
		value = null
		while (true) {
			val meta = MediaLib.meta(m)
			value = meta
			if (meta == null || meta.expires == Long.MAX_VALUE) break
			delay((meta.expires - Clock.System.now().toEpochMilliseconds()).coerceAtLeast(1_000L))
		}
	}.value
}

private val ART = 44.dp
private val ROW_MARGIN = 12.dp

private data class CoverKey(val id: String, val px: Int, val len: Int)

val LocalMediaMeta = compositionLocalOf<MediaMeta?> { null }

/** LRU of decoded covers. Main thread only: read in composition, written after decoding returns. */
private val covers = LinkedHashMap<CoverKey, ImageBitmap>()
private var coversBytes = 0L
private val coverDecode = Semaphore(4)
private val ImageBitmap.bytes get() = width * height * 4L

/** Decoded and downscaled so the shorter side fits [size] (cropped rows), never upscaled; cached by [id]. */
@Composable
fun rememberCover(id: String, bytes: ByteArray?, size: Dp): ImageBitmap? {
	val px = with(LocalDensity.current) { size.roundToPx() }
	val key = bytes?.let { CoverKey(id, px, it.size) }
	val state = remember(key) { mutableStateOf(key?.let { k -> covers.remove(k)?.also { covers[k] = it } }) }
	if (key != null && state.value == null) {
		LaunchedEffect(key) {
			state.value =
				coverDecode.withPermit {
					withContext(Dispatchers.Default) {
						runCatching {
							val b = getPlatform().decodeImageBitmap(bytes, px) ?: return@runCatching null
							// Access width/height inside runCatching: R8 can strip null checks around BitmapFactory.decodeByteArray.
							if (b.width <= 0 || b.height <= 0) return@runCatching null
							val s = px.toFloat() / minOf(b.width, b.height)
							if (s >= 1f) return@runCatching b
							val dst = IntSize((b.width * s).roundToInt().coerceAtLeast(1), (b.height * s).roundToInt().coerceAtLeast(1))
							ImageBitmap(dst.width, dst.height).also {
								Canvas(it).drawImageRect(b, dstSize = dst, paint = Paint().apply { filterQuality = FilterQuality.Medium })
							}
						}.getOrNull()
					}
				}?.also {
					coversBytes += it.bytes - (covers.put(key, it)?.bytes ?: 0L)
					// Player covers are large: bounded by bytes too.
					while (covers.size > 512 || coversBytes > 32L shl 20) {
						coversBytes -= covers.remove(covers.keys.first())!!.bytes
					}
				}
		}
	}
	return state.value
}

@Composable
fun rememberMedia(id: String): Media? =
	produceState<Media?>(null, id, MediaLib.version) { value = MediaLib.get(id) }.value

/** Null while loading. */
@Composable
fun rememberChildren(b: Browsable?): Result<List<Media>>? =
	// Keyed on the id to reset to loading; a version bump or a new instance of b keeps the old rows until reloaded.
	key(b?.id) {
		produceState<Result<List<Media>>?>(null, b, MediaLib.version) {
			value =
				b?.let {
					runCatching { it.children() }.onFailure { e -> if (e is CancellationException) throw e }
				}
		}.value
	}

/** Scrolls item [i] to the viewport center, so its neighbours stay visible. Rows are of the same height. */
private suspend fun LazyListState.center(i: Int, animate: Boolean) {
	snapshotFlow { layoutInfo.viewportSize.height }.first { it > 0 }
	val info = layoutInfo
	val size = info.visibleItemsInfo.firstOrNull()?.size ?: 0
	val offset = -(info.viewportEndOffset - info.viewportStartOffset - size) / 2
	if (animate) animateScrollToItem(i, offset) else scrollToItem(i, offset)
}

/** Multi-selection of a [MediaList], active while not empty. */
@Stable
class MediaSelection(private val onSettings: (Media) -> Unit, private val onDownload: ((Media) -> Unit)? = null) :
	MediaMenuHost {
	private val list = mutableStateListOf<Media>()
	private val ids = mutableStateMapOf<String, Unit>()
	val items: List<Media> get() = list
	val active get() = list.isNotEmpty()

	override fun select(m: Media) {
		if (ids.put(m.id, Unit) == null) list += m
	}

	override fun settings(m: Media) = onSettings(m)

	override fun download(m: Media) {
		onDownload?.invoke(m)
	}

	fun toggle(m: Media) {
		if (ids.remove(m.id) != null) {
			list.removeAll { it.id == m.id }
		} else {
			ids[m.id] = Unit
			list += m
		}
	}

	fun clear() {
		ids.clear()
		list.clear()
	}

	operator fun contains(m: Media) = m.id in ids
}

/**
 * Children of [parent], the last played child is highlighted and scrolled to.
 * The playing child is marked and followed on track changes (unless dragging or selecting); the list registers
 * in [LocalNowPlaying], which makes it the owner screen of the large audio dock.
 * [onMove] adds drag handles and, to the [selection] long-press menu, Move up/down.
 * The child with the id [reveal] is scrolled to instead of the playing or last played one.
 * [children] are passed by screens that also use them (count, Play All), so they are loaded once.
 */
@Composable
fun MediaList(
	parent: Browsable?,
	onOpen: (Media) -> Unit,
	modifier: Modifier = Modifier,
	children: Result<List<Media>>? = rememberChildren(parent),
	empty: @Composable () -> Unit = {},
	onMove: ((Media, Media) -> Unit)? = null,
	filter: String = "",
	onRight: ((Media) -> Boolean)? = null,
	selection: MediaSelection? = null,
	reveal: String? = null,
	trailing: @Composable (Media) -> Unit = {}
) {
	val items =
		remember(children, filter) {
			val list = children?.getOrNull() ?: return@remember null
			if (filter.isEmpty()) list else list.filter { it.name.contains(filter, true) }
		}
	val last by remember(parent) { derivedStateOf { parent?.let(MediaLib::lastPlayed) } }
	val state = rememberLazyListState()
	var dragging by remember { mutableStateOf<Media?>(null) }
	var target by remember { mutableStateOf<Media?>(null) }
	var dragY by remember { mutableFloatStateOf(0f) }
	var menu by remember { mutableStateOf<Triple<Media, List<MediaMenuItem>, Offset?>?>(null) }
	val focus = remember { FocusRequester() }
	var focusId by remember { mutableStateOf<String?>(null) }
	val keyboard = LocalKeyboardMode.current.active
	val nowPlaying = LocalNowPlaying.current
	val currentId = nowPlaying?.current?.value?.id
	val latest by rememberUpdatedState(items)
	val busy by rememberUpdatedState(dragging != null || selection?.active == true)
	parent?.id?.let { id ->
		DisposableEffect(nowPlaying, id) {
			nowPlaying?.lists?.add(id)
			onDispose { nowPlaying?.lists?.remove(id) }
		}
	}
	// The playing track wins over the last played one. Not keyed by last: track changes are followed below.
	LaunchedEffect(parent?.id, items?.isNotEmpty()) {
		val l = items ?: return@LaunchedEffect
		val i =
			reveal?.let { id -> l.indexOfFirst { it.id == id } }?.takeIf { it >= 0 }
				?: l.indexOfFirst { it.id == currentId }.takeIf { it >= 0 }
				?: l.indexOfFirst { it.name == last }.takeIf { it >= 0 }
				?: return@LaunchedEffect
		focusId = l[i].id
		state.center(i, false)
		if (keyboard) {
			withFrameNanos {}
			focus.requestFocus()
		}
	}
	// Follows track changes and the dock settling expanded; manual scrolling is kept in between.
	LaunchedEffect(nowPlaying) {
		nowPlaying ?: return@LaunchedEffect
		merge(
			snapshotFlow { nowPlaying.current.value?.id }.drop(1),
			snapshotFlow { nowPlaying.expanded.value }.drop(1).filter { it }.map { nowPlaying.current.value?.id }
		).collect { id ->
			if (busy) return@collect
			latest?.indexOfFirst { it.id == id }?.takeIf { it >= 0 }?.let { state.center(it, true) }
		}
	}
	BoxWithConstraints(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
		val wide = maxWidth >= 600.dp
		when {
			children == null -> {
				CircularProgressIndicator()
			}

			items == null -> {
				Text(errorMessage(children.exceptionOrNull()), Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error)
			}

			items.isEmpty() -> {
				if (filter.isNotEmpty()) {
					Text(
						stringResource(Res.string.search_empty),
						Modifier.padding(horizontal = 24.dp),
						color = MaterialTheme.colorScheme.onSurfaceVariant,
						style = MaterialTheme.typography.bodyLarge,
						textAlign = TextAlign.Center
					)
				} else {
					empty()
				}
			}

			else -> {
				val selecting = selection?.active == true
				val reorderLabel = if (onMove != null) stringResource(Res.string.reorder) else ""
				val moveUpLabel = if (onMove != null) stringResource(Res.string.move_up) else ""
				val moveDownLabel = if (onMove != null) stringResource(Res.string.move_down) else ""
				val menuLabel = if (selection != null && onMove == null) stringResource(Res.string.item_menu) else ""
				LazyColumn(Modifier.fillMaxSize().focusRestorer(), state, contentPadding = PaddingValues(vertical = 4.dp)) {
					itemsIndexed(items, key = { _, m -> m.id }, contentType = { _, m -> m is Browsable }) { i, m ->
						val active = if (onMove != null) remember(m.id) { derivedStateOf { dragging?.id == m.id } }.value else false
						val dropTarget =
							if (onMove !=
								null
							) {
								remember(m.id) { derivedStateOf { target?.id == m.id && dragging?.id != m.id } }.value
							} else {
								false
							}
						val isSelected = selecting && m in selection
						val press = remember { arrayOfNulls<Offset>(1) }
						val openMenu: (() -> Unit)? =
							if (selection != null && !selecting) {
								{
									val moves =
										onMove
											?.let { move ->
												listOfNotNull(
													items.getOrNull(i - 1)?.let { MediaMenuItem(Res.string.move_up) { move(m, it) } },
													items.getOrNull(i + 1)?.let { MediaMenuItem(Res.string.move_down) { move(m, it) } }
												)
											}.orEmpty()
									(m.menu(selection) + moves).takeIf(List<MediaMenuItem>::isNotEmpty)?.let { menu = Triple(m, it, press[0]) }
								}
							} else {
								null
							}
						val currentOpenMenu by rememberUpdatedState(openMenu)
						Box(
							Modifier
								.then(if (m.id == focusId) Modifier.focusRequester(focus) else Modifier)
								.zIndex(if (active) 1f else 0f)
								.offset { IntOffset(0, if (active) dragY.roundToInt() else 0) }
								.then(
									if (selection != null) {
										Modifier.pointerInput(m.id) {
											awaitPointerEventScope {
												while (true) {
													val ev = awaitPointerEvent(PointerEventPass.Initial)
													val first = ev.changes.firstOrNull()
													if (ev.type == PointerEventType.Press && ev.buttons.isSecondaryPressed) {
														first?.let { press[0] = it.position }
														currentOpenMenu?.let { open ->
															ev.changes.forEach { it.consume() }
															open()
														}
													} else if (first?.pressed == true) {
														press[0] = first.position
													} else if (press[0] != null) {
														// Cleared after the click handlers, so a later key or accessibility click has no stale position.
														awaitPointerEvent(PointerEventPass.Final)
														press[0] = null
													}
												}
											}
										}
									} else {
										Modifier
									}
								)
						) {
							MediaRow(
								m,
								m.name == last || isSelected,
								{ if (selecting) selection.toggle(m) else onOpen(m) },
								{
									if (selecting) {
										Checkbox(
											isSelected,
											{ selection.toggle(m) },
											// The keys and the accessibility services toggle the row.
											Modifier.focusProperties { canFocus = false }.clearAndSetSemantics {}
										)
									} else {
										val car = LocalCarKeyboard.current != null
										trailing(m)
										if (onMove == null && openMenu != null) {
											IconButton(openMenu, if (car) Modifier.size(56.dp) else Modifier) {
												Icon(Icons.Filled.MoreVert, menuLabel, tint = MaterialTheme.colorScheme.onSurfaceVariant)
											}
										}
										if (onMove != null) {
											val prev = items.getOrNull(i - 1)
											val next = items.getOrNull(i + 1)
											Box(
												Modifier
													.size(if (car) 56.dp else 48.dp)
													.semantics {
														contentDescription = reorderLabel
														listOfNotNull(
															prev?.let {
																CustomAccessibilityAction(moveUpLabel) {
																	onMove(m, it)
																	true
																}
															},
															next?.let {
																CustomAccessibilityAction(moveDownLabel) {
																	onMove(m, it)
																	true
																}
															}
														).takeIf(List<CustomAccessibilityAction>::isNotEmpty)?.let { customActions = it }
													}.pointerInput(m.id, items) {
														detectVerticalDragGestures(
															onDragStart = {
																dragging = m
																target = m
																dragY = 0f
															},
															onVerticalDrag = { change, amount ->
																change.consume()
																dragY += amount
																val visible = state.layoutInfo.visibleItemsInfo
																val y =
																	(visible.firstOrNull { it.key == m.id }?.let { it.offset + it.size / 2 } ?: 0) + dragY
																val hit =
																	visible.firstOrNull { y >= it.offset && y < it.offset + it.size }
																		?: if (y < (
																				visible.firstOrNull()?.offset
																					?: 0
																				)
																		) {
																			visible.firstOrNull()
																		} else {
																			visible.lastOrNull()
																		}
																target = hit?.let { items.getOrNull(it.index) }
															},
															onDragEnd = {
																val to = target
																dragging = null
																target = null
																dragY = 0f
																if (to != null && to.id != m.id) onMove(m, to)
															},
															onDragCancel = {
																dragging = null
																target = null
																dragY = 0f
															}
														)
													},
												contentAlignment = Alignment.Center
											) {
												Icon(
													Icons.Filled.DragHandle,
													null,
													tint = MaterialTheme.colorScheme.onSurfaceVariant
												)
											}
										}
									}
								},
								dropTarget,
								m.id == currentId,
								wide,
								onRight = onRight?.let { r -> { r(m) } },
								onLongClick = openMenu,
								selected = if (selecting) isSelected else null
							)
							menu?.takeIf { it.first.id == m.id }?.let { (_, entries, at) ->
								// Zero-size anchor at press point; centered for non-pointer (key) long press.
								Box(at?.let { p -> Modifier.offset { p.round() } } ?: Modifier.align(Alignment.Center)) {
									BlockNativeSurfaces()
									DropdownMenu(true, { menu = null }) {
										entries.forEach { e ->
											DropdownMenuItem({ Text(stringResource(e.label)) }, {
												menu = null
												e.onClick()
											})
										}
									}
								}
							}
						}
					}
				}
				if (LocalCarKeyboard.current == null && !getPlatform().isTv) {
					LazyListScrollbar(state, items.size, Modifier.align(Alignment.CenterEnd))
				}
			}
		}
		val owner = remember(items, currentId) { items?.any { it.id == currentId } == true }
		if (nowPlaying != null && owner) SubtitlePane(nowPlaying.service, currentId, parent?.id)
	}
}

private fun Density.thumbHeight(height: Float, visible: Int, count: Int) =
	(height * visible / count).coerceAtLeast(48.dp.toPx()).coerceAtMost(height)

@Composable
private fun LazyListScrollbar(state: LazyListState, count: Int, modifier: Modifier = Modifier) {
	val scrollable by remember(state) { derivedStateOf { state.canScrollForward || state.canScrollBackward } }
	if (count <= 0 || !scrollable) return
	val interaction = remember { MutableInteractionSource() }
	val hovered by interaction.collectIsHoveredAsState()
	var dragging by remember { mutableStateOf(false) }
	val colors = MaterialTheme.colorScheme
	Box(
		modifier
			.fillMaxHeight()
			// The side margin of MediaRow: never over the row content.
			.width(ROW_MARGIN)
			.padding(vertical = 6.dp)
			.hoverable(interaction)
			.pointerInput(state, count) {
				awaitEachGesture {
					val down = awaitFirstDown()
					var last = -1
					val scrollTo = { c: PointerInputChange ->
						c.consume()
						val h = size.height.toFloat()
						val visible = state.layoutInfo.visibleItemsInfo.size
						val thumbH = thumbHeight(h, visible, count)
						val fraction = ((c.position.y - thumbH / 2f) / (h - thumbH).coerceAtLeast(1f)).coerceIn(0f, 1f)
						// The last item at the end: the partially visible rows are counted too.
						val target = if (fraction == 1f) count - 1 else (fraction * (count - visible).coerceAtLeast(0)).roundToInt()
						if (target != last) {
							last = target
							state.requestScrollToItem(target)
						}
					}
					if (down.type != PointerType.Mouse) {
						awaitVerticalTouchSlopOrCancellation(down.id) { c, _ -> scrollTo(c) } ?: return@awaitEachGesture
					} else if (currentEvent.buttons.isPrimaryPressed) {
						scrollTo(down)
					} else {
						return@awaitEachGesture
					}
					dragging = true
					try {
						verticalDrag(down.id, scrollTo)
					} finally {
						dragging = false
					}
				}
			}.drawBehind {
				val info = state.layoutInfo
				val total = info.totalItemsCount
				val visible = info.visibleItemsInfo
				if (total <= 0 || visible.isEmpty()) return@drawBehind
				val first = visible.first()
				val itemProgress = first.index + (if (first.size > 0) -first.offset.toFloat() / first.size else 0f)
				val maxIndex = (total - visible.size).coerceAtLeast(1).toFloat()
				val fraction = (itemProgress / maxIndex).coerceIn(0f, 1f)
				val thumbH = thumbHeight(size.height, visible.size, total)
				val active = dragging || hovered || state.isScrollInProgress
				val thumbW = (if (active) 6.dp else 4.dp).toPx()
				val top = fraction * (size.height - thumbH)
				val left = size.width - thumbW - 3.dp.toPx()
				val color =
					when {
						dragging -> colors.primary
						active -> colors.onSurfaceVariant.copy(alpha = 0.72f)
						else -> colors.onSurfaceVariant.copy(alpha = 0.36f)
					}
				drawRoundRect(
					color = color,
					topLeft = Offset(left, top),
					size = Size(thumbW, thumbH),
					cornerRadius = CornerRadius(thumbW / 2f, thumbW / 2f)
				)
			}
	)
}

@Composable
fun ConfirmRemoveDialog(name: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
	AlertDialog(
		onDismissRequest = onDismiss,
		title = { Text(stringResource(Res.string.tv_remove)) },
		text = { Text(stringResource(Res.string.remove_confirm, name)) },
		confirmButton = { TextButton(onConfirm) { Text(stringResource(Res.string.tv_remove)) } },
		dismissButton = { TextButton(onDismiss) { Text(stringResource(Res.string.folders_pick_cancel)) } }
	)
}

/** The [FermataTopBar] count of the loaded [items]. */
@Composable
fun mediaCount(items: List<Media>?): String? =
	items?.let { pluralStringResource(Res.plurals.media_count, it.size, it.size) }

/**
 * [highlighted]: the last played or a selected row, outlined by a hairline, as is a hovered one.
 * [wide] adds the duration once the meta is loaded.
 * Live media get a LIVE badge, an [Archived] one also its current EPG program with a real-time progress.
 */
@Composable
fun MediaRow(
	m: Media,
	highlighted: Boolean,
	onClick: () -> Unit,
	trailing: @Composable (Media) -> Unit = {},
	dropTarget: Boolean = false,
	/** The current track: primary tonal gradient, bold title and an inline equalizer. */
	playing: Boolean = false,
	wide: Boolean = false,
	onRight: (() -> Boolean)? = null,
	onLongClick: (() -> Unit)? = null,
	selected: Boolean? = null
) {
	val glanceable = LocalCarKeyboard.current != null || getPlatform().isTv
	val artSize = if (glanceable) 56.dp else ART
	val meta = rememberMeta(m)
	val cover = rememberCover(m.id, meta?.cover, artSize)
	val live = m is Playable && m.live
	val posState = remember(m) { derivedStateOf { (m as? Playable)?.let(MediaLib::position) ?: 0L } }
	val hasPos by remember(m) { derivedStateOf { posState.value > 0L } }
	val dur = meta?.durationMs ?: 0L
	val program = meta?.program
	val colors = MaterialTheme.colorScheme
	val interaction = remember { MutableInteractionSource() }
	val hovered = interaction.collectIsHoveredAsState()
	val shape = MaterialTheme.shapes.large
	val ripple = LocalRippleThemeConfiguration.current
	val isSelected = selected ?: if (playing) true else null
	val playingBrush =
		if (playing) {
			remember(colors.primary) {
				Brush.horizontalGradient(listOf(colors.primary.copy(alpha = 0.22f), colors.primary.copy(alpha = 0.04f)))
			}
		} else {
			null
		}
	val nowPlaying = LocalNowPlaying.current
	val progress: (() -> Float)? =
		when {
			program != null && program.end > program.start -> {
				val now =
					produceState(epochMs(), program) {
						while (true) {
							delay(30_000L)
							value = epochMs()
						}
					}
				val fn: () -> Float = { ((now.value - program.start).toFloat() / (program.end - program.start)).coerceIn(0f, 1f) }
				fn
			}

			playing && !live && nowPlaying != null -> {
				val state = nowPlaying.service.state.collectAsStateWithLifecycle()
				val now = rememberPlaybackClock(state)
				val hasDur by remember(state, dur) { derivedStateOf { state.value.durationMs > 0L || dur > 0L } }
				if (hasDur) {
					val fn: () -> Float = {
						val s = state.value
						val d = if (s.durationMs > 0L) s.durationMs else dur
						if (d > 0L) ((s.seekTargetMs ?: s.currentPositionMs(now.value)).toFloat() / d).coerceIn(0f, 1f) else 0f
					}
					fn
				} else {
					null
				}
			}

			hasPos && dur > 0L -> {
				{ (posState.value.toFloat() / dur).coerceIn(0f, 1f) }
			}

			else -> {
				null
			}
		}
	// Opaque even when idle: the dragged row overlaps the others.
	// Trailing buttons sit beside the clickable, not in it: arrows never reach a button nested in a focusable.
	// The clickable's hover/press indication is drawn over the whole row. The ring marks the focused row, also while
	// a trailing button (with its own indication) holds the focus.
	CompositionLocalProvider(LocalRippleThemeConfiguration provides RippleDefaults.ThemeConfiguration) {
		Box(
			Modifier
				.fillMaxWidth()
				.padding(horizontal = ROW_MARGIN, vertical = if (glanceable) 4.dp else 2.dp)
				.focusRing(shape)
				.clip(shape)
				.background(
					when {
						dropTarget -> colors.primaryContainer
						highlighted -> colors.surfaceContainerHigh
						else -> colors.surface
					}
				).then(if (playingBrush != null) Modifier.background(playingBrush) else Modifier)
				.drawWithCache {
					// Inset by half of the stroke, which the clip would cut off.
					val w = 1.dp.toPx()
					val inner = Size((size.width - w).coerceAtLeast(0f), (size.height - w).coerceAtLeast(0f))
					val outline = shape.createOutline(inner, layoutDirection, this)
					val stroke = Stroke(w)
					val color = if (playing) colors.primary.copy(alpha = 0.35f) else colors.outlineVariant
					onDrawBehind {
						if (hovered.value || highlighted || playing) {
							translate(w / 2f, w / 2f) { drawOutline(outline, color, style = stroke) }
						}
					}
				}.indication(interaction, LocalIndication.current)
		) {
			Row(
				Modifier.fillMaxWidth().padding(end = 8.dp),
				verticalAlignment = Alignment.CenterVertically
			) {
				Row(
					Modifier
						.weight(1f)
						.then(if (isSelected != null) Modifier.semantics { this.selected = isSelected } else Modifier)
						.combinedClickable(interaction, null, onLongClick = onLongClick, onClick = onClick)
						.onKeyEvent {
							onRight != null && it.type == KeyEventType.KeyDown && it.key == Key.DirectionRight && onRight()
						}.padding(
							start = 12.dp,
							end = 4.dp,
							top = if (glanceable) 14.dp else 10.dp,
							bottom = (if (glanceable) 14.dp else 10.dp) + if (progress != null) 4.dp else 0.dp
						),
					verticalAlignment = Alignment.CenterVertically
				) {
					val art = Modifier.size(artSize).clip(MaterialTheme.shapes.medium)
					if (cover != null) {
						Image(cover, null, art, contentScale = ContentScale.Crop)
					} else {
						val (icon, accent) =
							when {
								live -> Icons.Filled.LiveTv to colors.tertiary
								m is Browsable -> Icons.Filled.Folder to colors.primary
								meta?.isVideo ?: (mediaKind(m.name) == MediaKind.Video) -> Icons.Filled.Movie to colors.tertiary
								else -> Icons.Filled.MusicNote to colors.secondary
							}
						Icon(
							m.listIcon ?: icon,
							null,
							art.background(accent.copy(alpha = 0.16f)).padding(10.dp),
							tint = accent
						)
					}
					Spacer(Modifier.width(16.dp))
					val durText = remember(dur, wide, live) { if (wide && !live && dur > 0L) formatDuration(dur) else null }
					Column(Modifier.weight(1f)) {
						Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
							if (playing) EqualizerIcon()
							Text(
								meta?.title?.takeIf(String::isNotBlank) ?: m.title,
								Modifier.weight(1f, false),
								style = if (glanceable) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyLarge,
								color = if (playing) colors.primary else colors.onSurface,
								fontWeight = if (playing) FontWeight.Bold else null,
								maxLines = 1,
								overflow = TextOverflow.Ellipsis
							)
							if (live && wide) Badge(stringResource(Res.string.player_live), colors.error)
						}
						val subtitleStyle = if (glanceable) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodySmall
						val p = program
						val subtitle =
							remember(meta, wide, live, glanceable) {
								val artist = meta?.artist?.split(';')?.firstOrNull(String::isNotBlank)?.trim()
								when {
									p != null -> p.title

									glanceable && artist != null -> artist

									artist != null ->
										listOfNotNull(
											artist,
											meta.album?.trim()?.takeIf(String::isNotEmpty),
											if (!wide && !live && dur > 0L) formatDuration(dur) else null
										).joinToString(" · ")

									durText != null -> meta?.subtitle?.removeSuffix(" · $durText")?.takeIf { it != durText }

									else -> meta?.subtitle
								}
							}
						Row {
							subtitle?.takeIf(String::isNotEmpty)?.let {
								Text(
									if (p == null) it else "$it · ",
									Modifier.weight(1f, false),
									colors.onSurfaceVariant,
									style = subtitleStyle,
									maxLines = 1,
									overflow = TextOverflow.Ellipsis
								)
							}
							p?.let {
								Text(
									"${formatLocal(it.start, "HH:mm")} – ${formatLocal(it.end, "HH:mm")}",
									color = colors.onSurfaceVariant,
									style = subtitleStyle.tnum,
									maxLines = 1
								)
							}
						}
					}
					if (durText != null) {
						Text(
							durText,
							Modifier.padding(start = 16.dp).widthIn(min = 48.dp),
							if (playing) colors.primary else colors.onSurfaceVariant,
							style = MaterialTheme.typography.bodyMedium.tnum,
							fontWeight = if (playing) FontWeight.Bold else null,
							textAlign = TextAlign.End
						)
					}
				}
				CompositionLocalProvider(
					LocalRippleThemeConfiguration provides ripple,
					LocalMediaMeta provides meta
				) { trailing(m) }
			}
			progress?.let {
				LinearProgressIndicator(
					progress = it,
					modifier =
						Modifier
							.align(Alignment.BottomStart)
							.fillMaxWidth()
							.padding(start = 12.dp, end = 12.dp, bottom = 4.dp)
							.height(4.dp),
					color = if (program != null) colors.tertiary else colors.primary,
					trackColor =
						when {
							program != null -> colors.tertiary.copy(alpha = 0.25f)
							playing -> colors.primary.copy(alpha = 0.28f)
							else -> colors.primary.copy(alpha = 0.20f)
						},
					strokeCap = StrokeCap.Round,
					gapSize = 0.dp,
					drawStopIndicator = {}
				)
			}
		}
	}
}

/** Tonal [color] label pill (e.g. LIVE). */
@Composable
private fun Badge(text: String, color: Color, modifier: Modifier = Modifier) = Text(
	text,
	modifier
		.clip(MaterialTheme.shapes.extraSmall)
		.background(color.copy(alpha = 0.14f))
		.padding(horizontal = 6.dp, vertical = 2.dp),
	color,
	style = MaterialTheme.typography.labelSmall.tnum,
	fontWeight = FontWeight.Bold,
	maxLines = 1
)

private fun epochMs() = Clock.System.now().toEpochMilliseconds()

/** Compact inline three-bar equalizer, animated while playing, frozen when paused and in the car. */
@Composable
private fun EqualizerIcon() {
	val color = MaterialTheme.colorScheme.primary
	val animate = LocalNowPlaying.current?.playing?.value == true && LocalCarKeyboard.current == null
	val phase by produceState(Float.NaN, animate) {
		val motionScale = coroutineContext[MotionDurationScale]
		var p = 0f
		while (animate && motionScale?.scaleFactor != 0f) {
			p = (p + 1f / 5f) % 1f
			value = p
			delay(200)
		}
		value = Float.NaN
	}
	Spacer(
		Modifier.size(14.dp).drawBehind {
			val w = size.width / 5f
			repeat(3) { i ->
				val h = if (phase.isNaN()) STATIC_BARS[i] else 0.25f + 0.75f * abs(2 * ((phase + i * 0.37f) % 1f) - 1)
				drawRoundRect(
					color,
					Offset(w * 2 * i, size.height * (1f - h)),
					Size(w, size.height * h),
					CornerRadius(w / 2f)
				)
			}
		}
	)
}

@Composable
internal fun errorMessage(e: Throwable?): String {
	val msg = e?.message
	return if (msg.isNullOrBlank()) {
		stringResource(Res.string.error_generic)
	} else {
		stringResource(Res.string.error_message, msg)
	}
}

private val STATIC_BARS = floatArrayOf(0.5f, 0.9f, 0.7f)
