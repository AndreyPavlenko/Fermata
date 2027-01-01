package me.aap.fermata.playback

import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import me.aap.fermata.core.util.Log
import me.aap.fermata.media.Archived
import me.aap.fermata.media.Span
import me.aap.fermata.player.Player

/** Program [start]..[end] and the anchor clock. All times are real epoch ms. */
data class Timeline(
	val start: Long,
	val end: Long,
	val title: String,
	val anchorTime: Long,
	val anchorWall: Long,
	val speed: Float,
	val running: Boolean,
	val live: Boolean
) {
	fun position(wallNow: Long = Clock.System.now().toEpochMilliseconds()) =
		position(anchorTime, anchorWall, speed, running, wallNow)
}

/** Clamped to [now]. */
private fun position(anchorTime: Long, anchorWall: Long, speed: Float, running: Boolean, now: Long) =
	(if (running) anchorTime + ((now - anchorWall) * speed).toLong() else anchorTime).coerceAtMost(now)

/** Tracks the real time position of [Archived] media and switches archive segments. [reopen] opens a URL keeping the media. */
class ArchiveTimeline(
	private val scope: CoroutineScope,
	private val reopen: (String) -> Unit,
	private val clock: () -> Long
) {
	private val _timeline = MutableStateFlow<Timeline?>(null)
	val timeline: StateFlow<Timeline?> = _timeline.asStateFlow()
	private var media: Archived? = null
	private var window = 0L
	private var segEnd = 0L
	private var span: Span? = null
	private var anchorTime = 0L
	private var anchorWall = 0L
	private var speed = 1f
	private var running = false
	private var openJob: Job? = null
	private var boundaryJob: Job? = null
	private val live get() = segEnd == Long.MAX_VALUE

	/** Returns the URL to open at [at] (null = live), or null if [m] has no archive. */
	suspend fun start(m: Archived, at: Long?): String? {
		reset()
		window = m.archiveWindow()
		if (window <= 0) return null
		media = m
		return locate(at ?: Long.MAX_VALUE)
	}

	fun reset() {
		openJob?.cancel()
		boundaryJob?.cancel()
		media = null
		span = null
		running = false
		speed = 1f
		_timeline.value = null
	}

	/** Returns true if the timeline is active. */
	fun onState(s: Player.State): Boolean {
		if (media == null) return false
		val run = s.status == Player.State.Status.Playing
		val sp = s.speed.takeIf { it > 0f } ?: 1f
		if (run != running || sp != speed) {
			val pos = if (run && !running && live) clock() else position()
			running = run
			speed = sp
			anchor(pos)
		}
		if (s.status == Player.State.Status.Ended && !live) launchOpen(segEnd)
		return true
	}

	/** At or past now plays live, before the archive window is clamped to its start. */
	fun seek(time: Long) {
		if (media != null) launchOpen(time)
	}

	private fun launchOpen(time: Long) {
		openJob?.cancel()
		openJob =
			scope.launch {
				try {
					reopen(locate(time))
				} catch (e: Exception) {
					if (e is CancellationException) throw e
					Log.w(e) { "Archive open failed" }
				}
			}
	}

	private suspend fun locate(time: Long): String {
		val m = media!!
		val now = clock()
		val url: String
		val pos: Long
		if (time >= now) {
			url = m.url()
			pos = now
			segEnd = Long.MAX_VALUE
		} else {
			val seg = m.archive(time.coerceAtLeast(now - window))
			url = seg.url
			pos = seg.start
			segEnd = seg.end
		}
		running = false
		anchor(pos)
		return url
	}

	private fun position() = position(anchorTime, anchorWall, speed, running, clock())

	private fun anchor(pos: Long) {
		anchorTime = pos
		anchorWall = clock()
		publish()
	}

	private fun publish() {
		boundaryJob?.cancel()
		val m = media ?: return
		val pos = position()
		val sp = span
		if (sp != null && pos >= sp.start && pos < sp.end) {
			_timeline.value = Timeline(sp.start, sp.end, sp.title, anchorTime, anchorWall, speed, running, live)
			if (running) {
				boundaryJob =
					scope.launch {
						delay(((sp.end - pos) / speed).toLong().coerceAtLeast(1))
						publish()
					}
			}
		} else {
			boundaryJob =
				scope.launch {
					span =
						try {
							m.program(pos)?.takeIf { pos >= it.start && pos < it.end }
						} catch (e: Exception) {
							if (e is CancellationException) throw e
							null
						}
					if (span == null) _timeline.value = null else publish()
				}
		}
	}
}
