package me.aap.fermata.ui.home

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalRippleThemeConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RippleDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.app_name
import fermata.shared.generated.resources.home_addons
import fermata.shared.generated.resources.home_continue
import fermata.shared.generated.resources.home_libraries
import fermata.shared.generated.resources.move_earlier
import fermata.shared.generated.resources.move_later
import fermata.shared.generated.resources.player_live
import fermata.shared.generated.resources.player_pause
import fermata.shared.generated.resources.player_play
import me.aap.fermata.media.MediaLib
import me.aap.fermata.media.Playable
import me.aap.fermata.media.formatDuration
import me.aap.fermata.nav.Launcher
import me.aap.fermata.nav.LauncherGroup
import me.aap.fermata.nav.Navigator
import me.aap.fermata.ui.component.BlockNativeSurfaces
import me.aap.fermata.ui.component.DropdownMenu
import me.aap.fermata.ui.component.FermataTopBar
import me.aap.fermata.ui.component.LauncherIcon
import me.aap.fermata.ui.component.LocalAppMenu
import me.aap.fermata.ui.component.rememberCover
import me.aap.fermata.ui.controls.PanelCover
import me.aap.fermata.ui.focusRing
import me.aap.fermata.ui.theme.tnum
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/** A [MediaLib.recent] media of the Continue Playing strip; [source] is the title of its launcher. */
@Immutable
class Resume(
	val id: String,
	val title: String,
	val subtitle: String?,
	val cover: ByteArray?,
	val live: Boolean,
	val source: String?,
	val positionMs: Long = 0,
	val durationMs: Long = 0
)

/** The first 2 resolvable [MediaLib.recent] media, each resolved once. */
@Composable
fun rememberResume(navigator: Navigator): List<Resume> {
	val recent by MediaLib.recent.collectAsState()
	val resolved = remember { HashMap<String, Resume>() }
	return produceState(emptyList(), recent) {
		resolved.keys.retainAll(recent.mapTo(HashSet()) { it.id })
		value =
			buildList {
				for (r in recent) {
					if (size == 2) break
					val m =
						resolved[r.id] ?: MediaLib.get(r.id)?.let { m ->
							val meta = MediaLib.meta(m)
							Resume(
								r.id,
								meta?.title ?: m.name,
								meta?.subtitle,
								meta?.cover,
								(m as? Playable)?.live == true,
								navigator.launcherOf(m.provider.scheme)?.title
							).also { resolved[r.id] = it }
						} ?: continue
					add(Resume(m.id, m.title, m.subtitle, m.cover, m.live, m.source, r.positionMs, r.durationMs))
				}
			}
	}.value
}

/**
 * Continue Playing strip, Media Libraries cards and Addons & Tools pills. [playing] is the id of the playing media;
 * [onMove] gets the [launchers] indices, a drag reorders within a [LauncherGroup] only.
 */
@Composable
fun HomeScreen(
	launchers: List<Launcher>,
	resume: List<Resume>,
	playing: String?,
	onOpen: (Launcher) -> Unit,
	onMove: (from: Int, to: Int) -> Unit,
	onResume: (Resume) -> Unit,
	onPlayPause: (Resume) -> Unit
) = CompositionLocalProvider(LocalRippleThemeConfiguration provides RippleDefaults.ThemeConfiguration) {
	Column(Modifier.fillMaxSize()) {
		// The portrait bar has no menu button: the overflow of the bar holds the app menu.
		if (LocalAppMenu.current.isNotEmpty()) FermataTopBar(stringResource(Res.string.app_name))
		BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
			val contentWidth = maxWidth.coerceAtMost(1280.dp)
			val wide = contentWidth >= 600.dp
			val short = maxHeight < 480.dp
			val spacious = contentWidth >= 840.dp && maxHeight >= 520.dp
			val pad = if (short) {
				12.dp
			} else if (wide) {
				24.dp
			} else {
				16.dp
			}
			val gap = if (wide) 16.dp else 12.dp
			val width = contentWidth - pad * 2
			val (libs, addons) = launchers.partition { it.group == LauncherGroup.Library }
			val move = { from: Launcher, to: Launcher -> onMove(launchers.indexOf(from), launchers.indexOf(to)) }
			val sectionGap = if (short) {
				12.dp
			} else if (wide) {
				24.dp
			} else {
				20.dp
			}
			val headerGap = if (short) {
				6.dp
			} else if (wide) {
				10.dp
			} else {
				8.dp
			}
			val section = @Composable { title: StringResource, body: @Composable () -> Unit ->
				Column(verticalArrangement = Arrangement.spacedBy(headerGap)) {
					Text(
						stringResource(title).uppercase(),
						color = MaterialTheme.colorScheme.onSurfaceVariant,
						letterSpacing = 1.sp,
						style = MaterialTheme.typography.labelLarge
					)
					body()
				}
			}
			Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), contentAlignment = Alignment.TopCenter) {
				Column(
					Modifier.widthIn(max = 1280.dp).fillMaxWidth().padding(pad),
					verticalArrangement = Arrangement.spacedBy(sectionGap)
				) {
					if (resume.isNotEmpty()) {
						section(Res.string.home_continue) {
							Row(Modifier.height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(gap)) {
								resume.take(if (wide) 2 else 1).forEach { r ->
									ResumeCard(
										r,
										r.id == playing,
										wide,
										spacious,
										{ onResume(r) },
										{ onPlayPause(r) },
										Modifier.weight(1f).fillMaxHeight()
									)
								}
							}
						}
					}
					if (libs.isNotEmpty()) {
						section(Res.string.home_libraries) {
							val c = MaterialTheme.colorScheme
							val accents = listOf(c.primary, c.tertiary, c.secondary)
							val shape = MaterialTheme.shapes.large
							ReorderGrid(
								libs,
								(width / if (short) 120.dp else 200.dp).toInt().coerceIn(2, 4).coerceAtMost(libs.size),
								gap,
								shape,
								move
							) { l, i, onLongClick, drag ->
								LibraryCard(l, accents[i % accents.size], wide, short, spacious, shape, { onOpen(l) }, onLongClick, drag)
							}
						}
					}
					if (addons.isNotEmpty()) {
						section(Res.string.home_addons) {
							val shape = MaterialTheme.shapes.medium
							ReorderGrid(addons, (width / if (short) 140.dp else 180.dp).toInt().coerceIn(2, 5), gap, shape, move) {
									l,
									_,
									onLongClick,
									drag
								->
								AddonPill(l, shape, { onOpen(l) }, onLongClick, drag)
							}
						}
					}
				}
			}
		}
	}
}

/** [columns] wide rows of [items]; long-press drag or D-pad/keyboard long-press context menu [onMove]s an item. */
@Composable
private fun ReorderGrid(
	items: List<Launcher>,
	columns: Int,
	gap: Dp,
	shape: Shape,
	onMove: (from: Launcher, to: Launcher) -> Unit,
	cell: @Composable (Launcher, index: Int, onLongClick: (() -> Unit)?, drag: Modifier) -> Unit
) {
	// Read by the gesture detectors, which outlive recompositions.
	val current by rememberUpdatedState(items)
	val move by rememberUpdatedState(onMove)
	val bounds = remember { HashMap<String, Rect>() }
	var dragged by remember { mutableStateOf<String?>(null) }
	var offset by remember { mutableStateOf(Offset.Zero) }
	var target by remember { mutableStateOf<Launcher?>(null) }
	var menu by remember { mutableStateOf<String?>(null) }
	val ring = MaterialTheme.colorScheme.secondary
	Column(verticalArrangement = Arrangement.spacedBy(gap)) {
		items.chunked(columns).forEachIndexed { row, launchers ->
			Row(
				Modifier.zIndex(if (launchers.any { it.id == dragged }) 1f else 0f),
				horizontalArrangement = Arrangement.spacedBy(gap)
			) {
				launchers.forEachIndexed { col, l ->
					val i = row * columns + col
					val drag = l.id == dragged
					val prev = items.getOrNull(i - 1)
					val next = items.getOrNull(i + 1)
					val pointer = remember(l.id) { BooleanArray(1) }
					val dragInput =
						Modifier
							.pointerInput(l.id) {
								awaitPointerEventScope {
									while (true) {
										pointer[0] = awaitPointerEvent(PointerEventPass.Initial).changes.any { it.pressed }
									}
								}
							}.pointerInput(l.id) {
								val end = { drop: Boolean ->
									target?.takeIf { drop }?.let { move(l, it) }
									dragged = null
									target = null
								}
								detectDragGesturesAfterLongPress(
									onDragStart = {
										dragged = l.id
										offset = Offset.Zero
									},
									onDragEnd = { end(true) },
									onDragCancel = { end(false) },
									onDrag = { change, amount ->
										change.consume()
										offset += amount
										val center = (bounds[l.id] ?: return@detectDragGesturesAfterLongPress).center + offset
										target = current.firstOrNull { it.id != l.id && bounds[it.id]?.contains(center) == true }
									}
								)
							}
					Box(
						Modifier
							.weight(1f)
							.onGloballyPositioned { bounds[l.id] = it.boundsInRoot() }
							.zIndex(if (drag) 1f else 0f)
							.graphicsLayer {
								if (!drag) return@graphicsLayer
								translationX = offset.x
								translationY = offset.y
								scaleX = 1.05f
								scaleY = 1.05f
								alpha = 0.92f
							}.then(if (target == l) Modifier.border(2.dp, ring, shape) else Modifier)
					) {
						cell(
							l,
							i,
							if (prev != null || next != null) {
								{ if (!pointer[0]) menu = l.id }
							} else {
								null
							},
							dragInput
						)
						if (menu == l.id) {
							val entries =
								listOfNotNull(
									prev?.let { Res.string.move_earlier to it },
									next?.let { Res.string.move_later to it }
								)
							if (entries.isNotEmpty()) {
								Box(Modifier.align(Alignment.Center)) {
									BlockNativeSurfaces()
									DropdownMenu(true, { menu = null }) {
										entries.forEach { (label, dest) ->
											DropdownMenuItem({ Text(stringResource(label)) }, {
												menu = null
												move(l, dest)
											})
										}
									}
								}
							}
						}
					}
				}
				repeat(columns - launchers.size) { Spacer(Modifier.weight(1f)) }
			}
		}
	}
}

private val hairline @Composable get() =
	BorderStroke(
		1.dp,
		MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
	)

/** A soft [accent] glow from the [anchor] fraction of the size. */
private fun Modifier.glow(accent: Color, anchor: Offset) = drawWithCache {
	val brush =
		Brush.radialGradient(
			listOf(accent.copy(alpha = 0.2f), Color.Transparent),
			Offset(size.width * anchor.x, size.height * anchor.y),
			size.maxDimension
		)
	onDrawBehind { drawRect(brush) }
}

@Composable
private fun IconTile(l: Launcher, accent: Color, size: Dp) = Box(
	Modifier.size(size).background(accent.copy(alpha = 0.16f), RoundedCornerShape(size / 4)),
	contentAlignment = Alignment.Center
) {
	LauncherIcon(l.icon, null, accent, Modifier.size(size * 0.56f))
}

@Composable
private fun LibraryCard(
	l: Launcher,
	accent: Color,
	wide: Boolean,
	short: Boolean,
	spacious: Boolean,
	shape: Shape,
	onClick: () -> Unit,
	onLongClick: (() -> Unit)?,
	drag: Modifier
) = Surface(
	Modifier
		.fillMaxWidth()
		.height(
			when {
				spacious -> 132.dp
				short -> 80.dp
				wide -> 96.dp
				else -> 92.dp
			}
		).focusRing(shape),
	shape = shape,
	color = MaterialTheme.colorScheme.surfaceContainerLow,
	border = hairline
) {
	Column(
		Modifier
			.fillMaxSize()
			.glow(accent, Offset(1f, 0f))
			.combinedClickable(role = Role.Button, onLongClick = onLongClick, onClick = onClick)
			.then(drag)
			.padding(
				if (spacious) {
					18.dp
				} else if (short) {
					10.dp
				} else {
					14.dp
				}
			),
		verticalArrangement = Arrangement.SpaceBetween
	) {
		IconTile(
			l,
			accent,
			if (spacious) {
				48.dp
			} else if (short) {
				36.dp
			} else {
				40.dp
			}
		)
		Text(
			l.title,
			style = if (spacious) MaterialTheme.typography.titleLarge else MaterialTheme.typography.titleMedium,
			maxLines = 1,
			overflow = TextOverflow.Ellipsis
		)
	}
}

@Composable
private fun AddonPill(l: Launcher, shape: Shape, onClick: () -> Unit, onLongClick: (() -> Unit)?, drag: Modifier) =
	Surface(
		Modifier.fillMaxWidth().heightIn(min = 56.dp).focusRing(shape),
		shape = shape,
		color = MaterialTheme.colorScheme.surfaceContainerLow,
		border = hairline
	) {
		Row(
			Modifier
				.fillMaxWidth()
				.combinedClickable(role = Role.Button, onLongClick = onLongClick, onClick = onClick)
				.then(drag)
				.padding(horizontal = 12.dp, vertical = 8.dp),
			horizontalArrangement = Arrangement.spacedBy(12.dp),
			verticalAlignment = Alignment.CenterVertically
		) {
			IconTile(l, MaterialTheme.colorScheme.primary, 36.dp)
			Text(l.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
		}
	}

@Composable
private fun ResumeCard(
	r: Resume,
	playing: Boolean,
	wide: Boolean,
	spacious: Boolean,
	onOpen: () -> Unit,
	onPlayPause: () -> Unit,
	modifier: Modifier
) {
	val c = MaterialTheme.colorScheme
	val type = MaterialTheme.typography
	val shape = MaterialTheme.shapes.large
	val inlineProgress = !wide
	val art = if (spacious) 80.dp else 60.dp
	val buttonSize = if (spacious) 52.dp else 48.dp
	val cardPad = if (spacious) 16.dp else 12.dp
	val itemGap = if (spacious) 14.dp else 10.dp
	val durationText = if (!r.live && r.durationMs > 0) formatDuration(r.durationMs) else null
	val subtitle = r.subtitle?.takeIf { it.isNotBlank() && it != durationText }
	val progressBar: (@Composable (Modifier) -> Unit)? =
		durationText?.let { dur ->
			{ m ->
				Row(m, horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
					LinearProgressIndicator(
						{ (r.positionMs.toFloat() / r.durationMs).coerceIn(0f, 1f) },
						Modifier.weight(1f).height(4.dp),
						trackColor = c.outlineVariant,
						gapSize = 0.dp,
						drawStopIndicator = {}
					)
					Text(
						"${formatDuration(r.positionMs)} / $dur",
						color = c.onSurfaceVariant,
						style = type.labelSmall.tnum
					)
				}
			}
		}
	val interaction = remember { MutableInteractionSource() }
	Surface(modifier.focusRing(shape), shape = shape, color = c.surfaceContainerHigh, border = hairline) {
		// Top-aligned: covers, titles and buttons of side-by-side cards line up whatever their content height.
		Column(
			Modifier
				.fillMaxSize()
				.glow(if (r.live) c.tertiary else c.primary, Offset.Zero)
				.indication(interaction, LocalIndication.current)
		) {
			Row(Modifier.padding(end = cardPad), verticalAlignment = Alignment.CenterVertically) {
				// A focusable leaf beside the play button: focus search never enters a focusable parent's buttons.
				// Its ring and indication are drawn over the whole card.
				Row(
					Modifier
						.weight(1f)
						.clickable(interaction, null, role = Role.Button, onClick = onOpen)
						.padding(cardPad),
					Arrangement.spacedBy(itemGap),
					Alignment.CenterVertically
				) {
					PanelCover(rememberCover(r.id, r.cover, art), art, MaterialTheme.shapes.medium)
					Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
						val badge = if (r.live) "● " + stringResource(Res.string.player_live) else r.source?.uppercase()
						badge?.let {
							Text(
								it,
								Modifier
									.background(if (r.live) c.errorContainer else c.primaryContainer, MaterialTheme.shapes.extraSmall)
									.padding(horizontal = 8.dp, vertical = 2.dp),
								if (r.live) c.onErrorContainer else c.onPrimaryContainer,
								style = type.labelSmall,
								maxLines = 1,
								overflow = TextOverflow.Ellipsis
							)
						}
						Text(
							r.title,
							style = if (spacious) type.titleLarge else type.titleMedium,
							maxLines = 1,
							overflow = TextOverflow.Ellipsis
						)
						// Side-by-side cards keep the line without a subtitle too, so that their contents line up.
						if (wide || subtitle != null) {
							Text(
								subtitle.orEmpty(),
								color = c.onSurfaceVariant,
								style = type.bodyMedium,
								maxLines = 1,
								overflow = TextOverflow.Ellipsis
							)
						}
						if (inlineProgress) progressBar?.invoke(Modifier.fillMaxWidth())
					}
				}
				val button = MaterialTheme.shapes.medium
				// The focus ring has the color of the button, the inset one of the ripple is visible.
				CompositionLocalProvider(LocalRippleThemeConfiguration provides RippleDefaults.InsetFocusRingThemeConfiguration) {
					// A group: the card's ring and focus memory must not take the focus of the button.
					Box(Modifier.focusGroup()) {
						FilledIconButton(onPlayPause, Modifier.size(buttonSize).focusRing(button), shape = button) {
							Icon(
								if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
								stringResource(if (playing) Res.string.player_pause else Res.string.player_play)
							)
						}
					}
				}
			}
			if (!inlineProgress) {
				progressBar?.invoke(Modifier.fillMaxWidth().padding(start = cardPad, end = cardPad, bottom = cardPad))
			}
		}
	}
}
