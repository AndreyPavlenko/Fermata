package me.aap.fermata.test

import kotlinx.coroutines.flow.MutableStateFlow
import me.aap.fermata.playback.PlaybackService
import me.aap.fermata.player.MediaItem
import me.aap.fermata.player.Player
import me.aap.fermata.player.Player.State.Status
import me.aap.fermata.player.PlayerError
import me.aap.fermata.player.PlayerFactory
import me.aap.fermata.player.SubCue
import me.aap.fermata.player.SubTrack
import me.aap.fermata.player.TrackId
import me.aap.fermata.player.TrackSelection
import me.aap.fermata.player.VideoScale

/**
 * Records every call in [events] (e.g. "open", "seek:1000") and mirrors it in [state] as the player contract requires:
 * open and stop start a new epoch, stop clears the media, an error ([fail]) stays until the next open or stop, a seek
 * target settles at once, [end] publishes Ended once per epoch, open after release fails, the title is never written.
 * Drive [state] directly or by [fail] and [end]; open keeps the embedded tracks set by a test.
 * Subtitle cues are per-track append logs like the native store's: fed by [addCues] and [replaceCues].
 */
open class FakePlayer : Player {
	override val state = MutableStateFlow(Player.State())
	private val cueLogs = mutableMapOf<TrackId, CueLog>()
	val events = mutableListOf<String>()
	val items = mutableListOf<MediaItem>()
	val opened get() = items.map(MediaItem::uri)
	val seeks = mutableListOf<Long>()
	val trackFiles = mutableListOf<Pair<TrackId, String>>()
	val subtitleScales = mutableListOf<Int>()
	val videoScales = mutableListOf<VideoScale>()
	var generating = false
	var maxBitrate = 0
		private set
	var released = false
		private set

	private inline fun update(change: (Player.State) -> Player.State) {
		state.value = change(state.value)
	}

	override fun open(item: MediaItem) {
		events += "open"
		items += item
		if (released) return fail(PlayerError(PlayerError.Domain.Released, message = "Player released"))
		cueLogs.clear()
		val sel = item.selection
		update { s ->
			s.copy(
				uri = item.uri,
				status = Status.Buffering,
				error = null,
				errorInfo = null,
				epoch = s.epoch + 1,
				positionMs = item.startMs,
				durationMs = 0L,
				seekTargetMs = null,
				videoTrack = sel.videoTrack,
				audioTrack = sel.audioTrack ?: 0,
				subTrack = sel.subPrimary,
				subTrack2 = sel.subSecondary,
				subTracks = s.subTracks.filterNot { it.id.isExternal }
			)
		}
	}

	/** Fails the media with [error] until the next open or stop, as the player does. */
	fun fail(error: PlayerError = PlayerError(PlayerError.Domain.Network, recoverable = true, message = "failed")) =
		update {
			it.copy(status = Status.Error, error = error.message, errorInfo = error, seekTargetMs = null)
		}

	/** Ends the playing media: Ended once per epoch, as the player does on the end of stream. */
	fun end() = update {
		if (it.status in PLAYING) it.copy(status = Status.Ended, positionMs = it.durationMs, seekTargetMs = null) else it
	}

	override fun addCues(trackId: TrackId, cues: List<SubCue>) {
		cueLogs.getOrPut(trackId, ::CueLog).cues += cues
		update { it.copy(cuesVersion = it.cuesVersion + 1) }
	}

	/** Replaces the log of [trackId] by [cues] as a new generation. */
	fun replaceCues(trackId: TrackId, cues: List<SubCue>) {
		cueLogs.getOrPut(trackId, ::CueLog).run {
			generation++
			this.cues.clear()
			this.cues += cues
		}
		update { it.copy(cuesVersion = it.cuesVersion + 1) }
	}

	override fun cues(trackId: TrackId, fromIndex: Int, generation: Long): Player.CueSlice {
		val log = cueLogs[trackId] ?: return Player.CueSlice(0L, 0, emptyList())
		val from = if (generation != 0L && generation != log.generation) 0 else fromIndex.coerceIn(0, log.cues.size)
		return Player.CueSlice(log.generation, log.cues.size, log.cues.subList(from, log.cues.size).toList())
	}

	private class CueLog {
		var generation = 1L
		val cues = mutableListOf<SubCue>()
	}

	override fun play() {
		events += "play"
		update {
			when (it.status) {
				Status.Error -> it
				Status.Ended -> it.copy(status = Status.Playing, epoch = it.epoch + 1, positionMs = 0L)
				else -> it.copy(status = Status.Playing)
			}
		}
	}

	override fun pause() {
		events += "pause"
		update { if (it.status in PLAYING) it.copy(status = Status.Paused) else it }
	}

	override fun stop() {
		events += "stop"
		update {
			Player.State(
				title = it.title,
				subtitle = it.subtitle,
				epoch = it.epoch + 1,
				volume = it.volume,
				audioDelayMs = it.audioDelayMs,
				speed = it.speed
			)
		}
	}

	override fun seekTo(posMs: Long) {
		events += "seek:$posMs"
		seeks += posMs
		update {
			when (it.status) {
				Status.Idle, Status.Error -> it.copy(seekTargetMs = null)

				// Prerolled paused at the target as a new epoch.
				Status.Ended -> it.copy(status = Status.Paused, epoch = it.epoch + 1, positionMs = posMs, seekTargetMs = null)

				else -> it.copy(positionMs = posMs, seekTargetMs = null)
			}
		}
	}

	override fun skip(forward: Boolean): Boolean {
		events += "skip:$forward"
		return true
	}

	override fun select(selection: TrackSelection) {
		events += "select"
		update {
			it.copy(
				videoTrack = selection.videoTrack,
				audioTrack = selection.audioTrack ?: 0,
				subTrack = selection.subPrimary,
				subTrack2 = selection.subSecondary
			)
		}
	}

	override fun setMaxBitrate(bps: Int) {
		maxBitrate = bps
	}

	override fun setAudioDelay(delayMs: Long) {
		events += "delay:$delayMs"
		update { it.copy(audioDelayMs = delayMs) }
	}

	override fun setSpeed(speed: Float) {
		events += "speed:$speed"
		update { it.copy(speed = speed) }
	}

	override fun setVolume(volume: Float) {
		events += "volume:$volume"
		update { it.copy(volume = volume) }
	}

	override fun setSubtitleScale(scale: Int) {
		subtitleScales += scale
	}

	override fun setVideoScale(scale: VideoScale) {
		videoScales += scale
	}

	override fun generateSubtitles(
		modelPath: String,
		vadModelPath: String,
		lang: String,
		useGpu: Boolean,
		lookaheadMs: Int
	) {
		generating = modelPath.isNotEmpty()
		if (generating) events += "generate:$lang"
	}

	override fun addSubTrack(uri: String, lang: String, headers: Map<String, String>, name: String): TrackId {
		events += "addsub:$uri"
		val id = TrackId.external(uri)
		update { s ->
			if (s.subTracks.any { it.id == id }) {
				s
			} else {
				s.copy(
					subTracks =
						s.subTracks + SubTrack(id, lang, isText = true, name = name)
				)
			}
		}
		return id
	}

	override fun translateSubtitles(translator: String, modelsDir: String, lang: String, src: TrackId, srcLang: String) {
		events += "translate:$lang:${src.value}:$srcLang"
	}

	override fun setTrackFile(trackId: TrackId, uri: String) {
		events += "trfile"
		trackFiles += trackId to uri
	}

	override fun release() {
		events += "release"
		released = true
		update { it.copy(seekTargetMs = null) }
	}

	private companion object {
		val PLAYING = setOf(Status.Buffering, Status.Playing, Status.Paused)
	}
}

/** [PlaybackService] whose factory always returns [player]; requires [installTestPlatform]. */
fun testPlaybackService(player: Player = FakePlayer()) = PlaybackService(PlayerFactory { player })
