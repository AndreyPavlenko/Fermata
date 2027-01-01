package me.aap.fermata.api.tools

import kotlinx.serialization.Serializable
import me.aap.fermata.api.ApiException
import me.aap.fermata.api.AppControl
import me.aap.fermata.api.Doc
import me.aap.fermata.api.Tool
import me.aap.fermata.api.notFound
import me.aap.fermata.api.tool

private val SPEED = 0f..5f
private val VOLUME = 0f..1f
private val AUDIO_DELAY = -3000L..3000L

fun playbackTools(control: AppControl): List<Tool<*, *>> {
	val pb = control.playback
	return listOf(
		tool<Unit, PlaybackState>(
			"playback_state",
			"Get playback status, current media, position, speed, volume and audio delay.",
			readOnly = true
		) {
			val s = pb.state.value
			val m = pb.current.value
			PlaybackState(
				status = s.status.name,
				mediaId = m?.id,
				title = s.title.orNull(),
				subtitle = s.subtitle.orNull(),
				positionMs = s.positionMs,
				durationMs = s.durationMs,
				speed = s.speed,
				volume = s.volume,
				audioDelayMs = s.audioDelayMs,
				live = m?.live,
				kind = m?.let { pb.kind.value.name },
				error = s.error
			)
		},
		tool<Unit, Unit>("playback_play", "Resume playback, or reopen the last played media if none is loaded.") {
			control.play()
		},
		tool<Unit, Unit>("playback_pause", "Pause playback.") { control.pause() },
		tool<Unit, Unit>("playback_stop", "Stop playback.") { control.stop() },
		tool<Unit, Unit>("playback_next", "Play the next track or part of the current media.") { control.adjacent(true) },
		tool<Unit, Unit>("playback_previous", "Play the previous track or part of the current media.") {
			control.adjacent(false)
		},
		tool<SeekArgs, Unit>("playback_seek", "Seek to an absolute position or jump relative to the current one.") { a ->
			val pos = a.positionMs
			val off = a.offsetMs
			when {
				pos != null && off == null -> if (pos < 0) badArgs("positionMs must be >= 0") else pb.seekTo(pos)
				off != null && pos == null -> control.seekBy(off)
				else -> badArgs("Set exactly one of positionMs or offsetMs")
			}
		},
		tool<SpeedArgs, Unit>("playback_set_speed", "Set playback speed, 1 is normal, 0 pauses.") { a ->
			if (a.speed !in SPEED) badArgs("speed must be in $SPEED")
			pb.setSpeed(a.speed)
		},
		tool<VolumeArgs, Unit>("playback_set_volume", "Set volume, or mute and unmute playback.") { a ->
			val v =
				when {
					a.mute == true -> 0f
					a.volume != null -> a.volume
					a.mute == false -> 1f
					else -> badArgs("Set volume or mute")
				}
			if (v !in VOLUME) badArgs("volume must be in $VOLUME")
			pb.setVolume(v)
		},
		tool<AudioDelayArgs, Unit>(
			"playback_set_audio_delay",
			"Set audio delay in milliseconds to sync audio with video."
		) { a ->
			if (a.delayMs !in AUDIO_DELAY) badArgs("delayMs must be in $AUDIO_DELAY")
			pb.setAudioDelay(a.delayMs)
		},
		tool<Unit, Tracks>(
			"playback_tracks",
			"List video, audio and subtitle tracks with their selection state.",
			readOnly = true
		) {
			val s = pb.state.value
			val shown = listOfNotNull(s.subTrack, s.subTrack2)
			Tracks(
				video = s.videoTracks.mapIndexed { i, name -> VideoTrack(i, name, i == s.videoTrack) },
				audio = s.audioTracks.map { AudioTrackInfo(it.index, it.lang, it.codec, it.name, it.index == s.audioTrack) },
				subtitles =
					s.subTracks.mapIndexed { i, t ->
						SubtitleTrack(
							i,
							t.lang,
							t.name,
							when (t.id) {
								s.subTrack -> Slot.primary
								s.subTrack2 -> Slot.secondary
								else -> Slot.none
							}
						)
					},
				generatedSubtitles = shown.any { it.isGenerated },
				translatedSubtitles = shown.any { it.isTranslated }
			)
		},
		tool<TrackArgs, Unit>("playback_select_audio_track", "Select the audio track by index.") { a ->
			if (pb.state.value.audioTracks
					.none { it.index == a.index }
			) {
				notFound("audio track ${a.index}")
			}
			pb.setAudioTrack(a.index)
		},
		tool<TrackArgs, Unit>("playback_select_video_track", "Select the video track by index.") { a ->
			if (a.index !in pb.state.value.videoTracks.indices) notFound("video track ${a.index}")
			pb.setVideoTrack(a.index)
		},
		tool<SubtitleArgs, Unit>(
			"playback_select_subtitles",
			"Select subtitles: a text track as primary with optional secondary, generated or translated, or off."
		) { a ->
			val s = pb.state.value
			val p = a.primary
			val picks = listOf(a.off == true, p != null, a.source != Source.Track).count { it }
			if (picks != 1) badArgs("Set exactly one of off, primary, or source Generated or Translated")
			if (p == null && a.secondary != null) badArgs("secondary requires primary")
			when {
				a.off == true -> {
					pb.setSubTracks(null)
				}

				p != null -> {
					val id = { i: Int -> s.subTracks.getOrNull(i)?.id ?: notFound("subtitle track $i") }
					pb.setSubTracks(id(p), a.secondary?.let(id))
				}

				a.source == Source.Generated -> {
					pb.generateSubtitles(a.lang.orEmpty())
				}

				else -> {
					pb.translateSubtitles(a.lang.orEmpty())
				}
			}
		}
	)
}

internal fun String.orNull() = ifEmpty { null }

private fun badArgs(msg: String): Nothing = throw ApiException(ApiException.Code.BadArgs, msg)

@Serializable
private class PlaybackState(
	val status: String,
	val mediaId: String? = null,
	val title: String? = null,
	val subtitle: String? = null,
	val positionMs: Long,
	val durationMs: Long,
	val speed: Float,
	val volume: Float,
	val audioDelayMs: Long,
	val live: Boolean? = null,
	val kind: String? = null,
	val error: String? = null
)

@Serializable
private class SeekArgs(
	@Doc("Absolute position in milliseconds, >= 0.") val positionMs: Long? = null,
	@Doc("Relative jump in milliseconds, negative to go back.") val offsetMs: Long? = null
)

@Serializable
private class SpeedArgs(@Doc("Speed from 0 to 5, 1 is normal, 0 pauses.") val speed: Float)

@Serializable
private class VolumeArgs(
	@Doc("Volume from 0 to 1.") val volume: Float? = null,
	@Doc("true to mute, false to unmute to full volume when volume is omitted.") val mute: Boolean? = null
)

@Serializable
private class AudioDelayArgs(@Doc("Audio delay in milliseconds, from -3000 to 3000.") val delayMs: Long)

@Serializable
private class TrackArgs(@Doc("Track index from playback_tracks.") val index: Int)

@Serializable
private enum class Source { Track, Generated, Translated }

@Serializable
private class SubtitleArgs(
	@Doc("Index of a text subtitle track from playback_tracks, shown as primary.") val primary: Int? = null,
	@Doc("Index of a second text subtitle track shown with primary, requires primary.") val secondary: Int? = null,
	@Doc("true to hide subtitles.") val off: Boolean? = null,
	@Doc(
		"Track: use primary; Generated: speech recognition of the audio; Translated: translation of the generated subtitles."
	)
	val source: Source = Source.Track,
	@Doc("Language code for Generated or Translated subtitles, omit for automatic.") val lang: String? = null
)

@Serializable
private class VideoTrack(val index: Int, val name: String, val selected: Boolean)

@Serializable
private class AudioTrackInfo(
	val index: Int,
	val lang: String,
	val codec: String,
	val name: String,
	val selected: Boolean
)

@Suppress("ktlint:standard:enum-entry-name-case")
@Serializable
private enum class Slot { none, primary, secondary }

@Serializable
private class SubtitleTrack(val index: Int, val lang: String, val name: String, val selected: Slot)

@Serializable
private class Tracks(
	val video: List<VideoTrack>,
	val audio: List<AudioTrackInfo>,
	val subtitles: List<SubtitleTrack>,
	val generatedSubtitles: Boolean,
	val translatedSubtitles: Boolean
)
