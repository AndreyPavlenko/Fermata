package me.aap.fermata.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.SwingPanel
import androidx.compose.ui.platform.LocalViewConfiguration
import java.awt.BorderLayout
import java.awt.Canvas
import java.awt.Color
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.HierarchyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import javax.swing.JPanel
import javax.swing.SwingUtilities
import javax.swing.Timer
import kotlin.math.abs
import me.aap.fermata.core.util.Log
import me.aap.fermata.hideNative
import me.aap.fermata.ui.component.LocalNativeSurfaceGuard

@Composable
fun DesktopVideoSurface(
	player: Player,
	modifier: Modifier,
	onClick: (() -> Unit)?,
	onDoubleClick: (() -> Unit)?,
	onScroll: ((delta: Float) -> Unit)?
) {
	val currentOnClick by rememberUpdatedState(onClick)
	val currentOnDoubleClick by rememberUpdatedState(onDoubleClick)
	val currentOnScroll by rememberUpdatedState(onScroll)

	// Nothing is ever drawn here from Kotlin: GStreamer renders straight into this
	// Canvas' native window handle. Audio-only media (radio, podcasts, ...) is no
	// exception - playbin's visualizer (GST_PLAY_FLAG_VIS) synthesizes video from the
	// audio, and the generated subtitles are composited into it by textoverlay inside
	// the pipeline. A Compose/Swing overlay could not do that anyway: Canvas is a
	// heavyweight AWT peer and always paints above every lightweight sibling.
	val (canvas, panel) =
		remember(player) {
			val c =
				object : Canvas() {
					private var windowHandle = 0L
					private var hostAttached = false
					private var attachment: Player.Attachment? = null

					init {
						background = Color.BLACK
						ignoreRepaint = true
						// Keys must stay in the Compose scene, not go to this heavyweight peer after a click.
						isFocusable = false
						// Growing or re-showing while paused exposes blank backing store; the sink redraws only on new frames.
						addComponentListener(
							object : ComponentAdapter() {
								override fun componentResized(e: ComponentEvent) = redraw()
							}
						)
						addHierarchyListener {
							if (it.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L && isShowing) redraw()
						}
					}

					private fun redraw() {
						fillBlack(this)
						if (hostAttached && windowHandle != 0L) NativeWindowHandle.resizeHost(player, windowHandle)
						if (player.state.value.status != Player.State.Status.Playing) attachment?.expose()
					}

					override fun addNotify() {
						super.addNotify()
						SwingUtilities.invokeLater {
							if (!isDisplayable || windowHandle != 0L) return@invokeLater
							val handle = NativeWindowHandle.get(this)
							if (handle == 0L) return@invokeLater
							// A freshly realized heavyweight peer shows whatever blank (white)
							// backing store the platform hands out until the sink draws into it,
							// which is very visible when the peer is recreated by a fullscreen
							// toggle. ignoreRepaint keeps AWT from fighting GStreamer afterwards,
							// so clear it once here by hand.
							fillBlack(this)
							windowHandle = handle
							val host = NativeWindowHandle.attachHost(player, handle)
							hostAttached = host != 0L
							attachment = player.attach(if (hostAttached) host else handle, NativeWindowHandle.parking)
							graphicsConfiguration.device.displayMode.let { player.setMaxVideoSize(it.width, it.height) }
							// Released meanwhile: its release hook ran already, the host attached after it would leak.
							if (attachment == null && hostAttached) {
								NativeWindowHandle.destroyHost(player)
								hostAttached = false
							}
						}
					}

					override fun removeNotify() {
						val old = windowHandle
						val wasHost = hostAttached
						val att = attachment
						windowHandle = 0L
						hostAttached = false
						attachment = null
						if (old != 0L) {
							if (wasHost) {
								// d3d11videosink ignores runtime window-handle switches and errors if its HWND dies.
								// Reparent the persistent host HWND to parking before AWT destroys this Canvas peer;
								// the sink keeps the host, so it is not detached.
								Log.i { "Video surface host detach: handle=$old" }
								NativeWindowHandle.detachHost(player, old)
							} else if (att != null) {
								// The sink's GL window must leave this X window before the peer destroys it,
								// otherwise it dies with the parent and Mesa hangs forever on the next swap.
								// Handle 0 cannot detach it (glimagesink has no reparent-to-root), so park it.
								// Deferring super.removeNotify() instead leaves a detached peer on screen.
								// shortcut: bounded wait; a sink stuck longer risks BadWindow on destroy.
								Log.i { "Video surface detach requested: handle=$old" }
								if (!att.detach(2000L)) Log.w { "Video surface detach timed out: handle=$old" }
							}
						}
						super.removeNotify()
						if (old != 0L) Log.i { "Video surface peer removed: handle=$old" }
					}
				}
			val p = JPanel(BorderLayout())
			p.background = Color.BLACK
			p.isFocusable = false
			p.add(c, BorderLayout.CENTER)
			c to p
		}

	val doubleTapMs = LocalViewConfiguration.current.doubleTapTimeoutMillis.toInt()
	DisposableEffect(canvas, doubleTapMs) {
		// Delay single-click past the double-click window: toggling docked chrome on click #1 shifts the Canvas
		// vertically, which breaks Windows AWT's client-coord double-click check and flickers controls on Linux.
		val singleClick = Timer(doubleTapMs) { currentOnClick?.invoke() }.apply { isRepeats = false }
		var lastX = 0
		var lastY = 0
		val mouseListener =
			object : MouseAdapter() {
				override fun mousePressed(e: MouseEvent) {
					if (e.button != MouseEvent.BUTTON1) return
					if (currentOnDoubleClick == null) {
						currentOnClick?.invoke()
						return
					}
					if (singleClick.isRunning &&
						abs(e.xOnScreen - lastX) <= DOUBLE_CLICK_SLOP &&
						abs(e.yOnScreen - lastY) <= DOUBLE_CLICK_SLOP
					) {
						singleClick.stop()
						currentOnDoubleClick?.invoke()
					} else {
						lastX = e.xOnScreen
						lastY = e.yOnScreen
						singleClick.restart()
					}
				}

				override fun mouseWheelMoved(e: MouseWheelEvent) {
					currentOnScroll?.invoke(-e.preciseWheelRotation.toFloat())
				}
			}
		canvas.addMouseListener(mouseListener)
		canvas.addMouseWheelListener(mouseListener)
		onDispose {
			singleClick.stop()
			canvas.removeMouseListener(mouseListener)
			canvas.removeMouseWheelListener(mouseListener)
		}
	}

	// Heavyweight: hidden, not removed, so it neither paints over dialogs nor detaches GStreamer.
	val hidden = LocalNativeSurfaceGuard.current?.hidden == true
	key(player) {
		SwingPanel(factory = { panel }, modifier = modifier.hideNative(hidden))
	}
}

private const val DOUBLE_CLICK_SLOP = 16

private fun fillBlack(canvas: Canvas) {
	if (!canvas.isDisplayable || canvas.width <= 0 || canvas.height <= 0) return
	val g = canvas.graphics ?: return
	try {
		g.color = Color.BLACK
		g.fillRect(0, 0, canvas.width, canvas.height)
	} finally {
		g.dispose()
	}
}
