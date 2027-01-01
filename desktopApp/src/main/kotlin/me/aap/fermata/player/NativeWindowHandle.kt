package me.aap.fermata.player

import java.awt.Canvas
import java.util.WeakHashMap
import javax.swing.JWindow
import me.aap.fermata.core.util.Log

object NativeWindowHandle {
	private val supportedToolkits = setOf("sun.awt.X11.XToolkit", "sun.awt.windows.WToolkit")
	private val isWindows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)

	// Never shown, so its native window is unviewable. On X11 the GL sink renders into its
	// own child window; on Windows the players' persistent host HWNDs stay parked here between peers.
	private val parkingCanvas = Canvas()
	private val parkingWindow =
		JWindow().apply {
			add(parkingCanvas)
			setSize(1, 1)
		}
	val parking: Long by lazy {
		parkingWindow.addNotify()
		get(parkingCanvas).also { if (it == 0L) Log.w { "No parking window: video detach falls back to handle 0" } }
	}

	// Host HWND ids of the players. A GstPlayer is never collected before release (the native side
	// holds a global ref to it), so the release hook alone frees them.
	private val playerIds = WeakHashMap<Player, Long>()
	private var lastId = 0L

	init {
		GstPlayer.onReleased = ::destroyHost
	}

	/** Destroys the player's host HWND, if any: once released, also when it was released before the host attached. */
	internal fun destroyHost(player: Player) {
		synchronized(playerIds) { playerIds.remove(player) }?.let { destroyHostNative(it, parking) }
	}

	fun get(canvas: Canvas): Long = if (canvas.isDisplayable && canvas.toolkit.javaClass.name in supportedToolkits) {
		getHandle(canvas)
	} else {
		0L
	}

	/** The player's persistent host HWND, moved into [parent]; 0 if not on Windows or not a [GstPlayer]. */
	fun attachHost(player: Player, parent: Long): Long {
		if (!isWindows || parent == 0L || player !is GstPlayer) return 0L
		val id = synchronized(playerIds) { playerIds.getOrPut(player) { ++lastId } }
		return attachHostNative(id, parent, parking)
	}

	fun resizeHost(player: Player, parent: Long) {
		if (isWindows && parent != 0L) hostId(player)?.let { resizeHostNative(it, parent) }
	}

	fun detachHost(player: Player, parent: Long) {
		if (isWindows && parent != 0L) hostId(player)?.let { detachHostNative(it, parent, parking) }
	}

	private fun hostId(player: Player) = synchronized(playerIds) { playerIds[player] }

	private external fun getHandle(canvas: Canvas): Long

	private external fun attachHostNative(playerId: Long, parent: Long, parking: Long): Long

	private external fun resizeHostNative(playerId: Long, parent: Long)

	private external fun detachHostNative(playerId: Long, parent: Long, parking: Long)

	private external fun destroyHostNative(playerId: Long, parking: Long)
}
