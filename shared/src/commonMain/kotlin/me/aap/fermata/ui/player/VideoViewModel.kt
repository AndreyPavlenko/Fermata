package me.aap.fermata.ui.player

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import me.aap.fermata.core.platform.setFullscreen
import me.aap.fermata.media.MediaKind
import me.aap.fermata.media.Playable
import me.aap.fermata.playback.PREVIEW_MAX_BITRATE
import me.aap.fermata.playback.PREVIEW_SELECTION
import me.aap.fermata.playback.PlaybackService
import me.aap.fermata.player.MediaItem
import me.aap.fermata.player.Player
import me.aap.fermata.player.PlayerFactory
import me.aap.fermata.player.TrackId
import me.aap.fermata.player.VideoScale

class VideoViewModel(private val playerFactory: PlayerFactory, val playbackService: PlaybackService) : ViewModel() {
	/** The main player; [activatePip] swaps it with a preview. */
	val player: StateFlow<Player> = playbackService.localPlayer
	val whisperProgress: StateFlow<Int?> = playbackService.whisperProgress
	val videoScale: StateFlow<VideoScale> = playbackService.videoScale

	private val _ui = MutableStateFlow(VideoUiState())
	val ui: StateFlow<VideoUiState> = _ui.asStateFlow()

	private var hideControlsJob: Job? = null

	init {
		viewModelScope.launch {
			combine(playbackService.current, playbackService.kind) { m, k -> m != null && k != MediaKind.Audio }
				.distinctUntilChanged()
				.collect { if (!it) exitFullscreen() }
		}
	}

	fun play() = playbackService.resume()

	fun pause() = playbackService.pause()

	fun stop() = playbackService.stop()

	/** Reopens the failed media where it was. */
	fun retry() = playbackService.retry()

	fun seekTo(posMs: Long) = playbackService.seekTo(posMs)

	fun setAudioTrack(idx: Int) = playbackService.setAudioTrack(idx)

	fun setAudioDelay(ms: Long) = playbackService.setAudioDelay(ms)

	fun setSpeed(speed: Float) = playbackService.setSpeed(speed)

	fun setVideoScale(scale: VideoScale) = playbackService.setVideoScale(scale)

	fun onVideoScroll(delta: Float) = playbackService.setVolume(playbackService.state.value.volume + delta * 0.01f)

	fun toggleFullscreen() {
		val next = !_ui.value.fullscreen
		setFullscreen(next)
		_ui.update { it.copy(fullscreen = next) }
		showControlsWithTimer()
	}

	fun exitFullscreen() {
		if (!_ui.value.fullscreen) return
		setFullscreen(false)
		_ui.update { it.copy(fullscreen = false) }
	}

	fun showControls() = showControlsWithTimer()

	fun onVideoClick() {
		if (_ui.value.controlsVisible) {
			_ui.update { it.copy(menu = null) }
			hideControls()
		} else {
			showControlsWithTimer()
		}
	}

	private fun showControlsWithTimer() {
		hideControlsJob?.cancel()
		_ui.update { it.copy(controlsVisible = true) }
		hideControlsJob =
			viewModelScope.launch {
				delay(5_000)
				_ui.update { it.copy(controlsVisible = false) }
			}
	}

	/** Restarts the auto-hide timer while the visible controls are used. */
	fun keepControls() {
		if (_ui.value.controlsVisible && _ui.value.menu == null) showControlsWithTimer()
	}

	fun hideControls() {
		hideControlsJob?.cancel()
		_ui.update { it.copy(controlsVisible = false) }
	}

	private fun showMenu(menu: VideoMenu) {
		hideControlsJob?.cancel()
		val closing = _ui.value.menu == menu
		_ui.update { it.copy(menu = if (closing) null else menu, controlsVisible = true) }
		if (closing) showControlsWithTimer()
	}

	fun showVideoMenu() = showMenu(VideoMenu.Video)

	fun showAudioMenu() = showMenu(VideoMenu.Audio)

	fun showSubMenu() = showMenu(VideoMenu.Subtitle)

	fun showCastMenu() = showMenu(VideoMenu.Cast)

	fun closeMenu() {
		_ui.update { it.copy(menu = null) }
		if (_ui.value.controlsVisible) showControlsWithTimer()
	}

	fun setVideoTrack(index: Int) = playbackService.setVideoTrack(index)

	fun setSubTracks(primary: TrackId?, secondary: TrackId? = null) = playbackService.setSubTracks(primary, secondary)

	fun toggleSubTrack(id: TrackId) = playbackService.toggleSubTrack(id)

	// Previews (PiP thumbnails) and what they play, kept when they swap roles with the main player.
	private val pips = HashMap<Player, Pip>()

	private class Pip(val media: Playable?, val headers: Map<String, String>)

	/** Adds a preview of [media] (or [uri]): muted, at a capped bitrate, without subtitles or Whisper. */
	fun addPip(uri: String, headers: Map<String, String> = emptyMap(), media: Playable? = null) {
		val pip = playerFactory.create()
		pip.setMaxBitrate(PREVIEW_MAX_BITRATE)
		pip.open(MediaItem(uri, headers, selection = PREVIEW_SELECTION))
		pips[pip] = Pip(media, headers)
		_ui.update { it.copy(pipPlayers = it.pipPlayers + pip) }
	}

	fun removePip(pip: Player) {
		pips -= pip
		pip.release()
		_ui.update { it.copy(pipPlayers = it.pipPlayers - pip) }
	}

	/** Swaps [pip] and the main player: both keep playing, neither is reopened. */
	fun activatePip(pip: Player) {
		val p = pips.remove(pip) ?: return
		val media = playbackService.current.value
		val headers = playbackService.activeHeaders
		val demoted = playbackService.adopt(pip, p.media, p.headers)
		pips[demoted] = Pip(media, headers)
		_ui.update { s -> s.copy(pipPlayers = s.pipPlayers.map { if (it === pip) demoted else it }) }
	}

	override fun onCleared() {
		hideControlsJob?.cancel()
		exitFullscreen()
		_ui.value.pipPlayers.forEach { it.release() }
	}
}

data class VideoUiState(
	val fullscreen: Boolean = false,
	val controlsVisible: Boolean = false,
	val menu: VideoMenu? = null,
	val pipPlayers: List<Player> = emptyList()
)

enum class VideoMenu { Video, Audio, Subtitle, Cast }
