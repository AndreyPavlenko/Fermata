package me.aap.fermata.player

/**
 * A surface for the video of the [player] in one of the windows: the phone's, the car's, the companion's. The last created
 * one shows the video, and the one before it again, once that is gone: its own window may not create it anew. Main thread.
 */
internal class VideoSurface(private val player: Any, private val attach: () -> Player.Attachment?) {
	private var attachment: Player.Attachment? = null
	private val active get() = live.lastOrNull { it.player === player }

	fun created() {
		live += this
		attachment = attach()
	}

	fun changed() {
		attachment?.expose()
	}

	/** Detached first: the player must let the window go before it is destroyed. */
	fun destroyed() {
		val shown = active === this
		live -= this
		// Bounded: the player keeps its window reference past a stalled GL thread.
		attachment?.detach(1000L)
		attachment = null
		if (shown) active?.run { attachment = attach() }
	}

	private companion object {
		val live = mutableListOf<VideoSurface>()
	}
}
