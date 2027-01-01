package me.aap.fermata.addons.felex.data

import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.felex_no_stt
import fermata.shared.generated.resources.felex_no_tts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import me.aap.fermata.addons.felex.data.dict.Dict
import me.aap.fermata.core.service.Services
import me.aap.fermata.core.service.SpeechToText
import me.aap.fermata.core.service.TextToSpeech
import me.aap.fermata.player.MediaItem
import me.aap.fermata.player.Player
import me.aap.fermata.player.Player.State.Status
import me.aap.fermata.player.PlayerError
import org.jetbrains.compose.resources.getString

/** Plays a [DictTutor] session: the title is the prompt, the subtitle is the answer. */
class FelexPlayer(
	private val dict: Dict,
	private val mode: TutorMode,
	uri: String,
	private val onRelease: (FelexPlayer) -> Unit
) : Player {
	private val scope = MainScope()
	private val _state = MutableStateFlow(Player.State(uri = uri, title = dict.info.name))
	override val state = _state.asStateFlow()
	private var tutor: DictTutor? = null
	private var job: Job? = null

	override fun play() {
		if (job?.isActive == true) return
		val tts = Services.get(TextToSpeech) ?: TextToSpeech.Unsupported
		val stt = Services.get(SpeechToText) ?: SpeechToText.Unsupported
		val unavailable =
			when {
				!tts.isAvailable -> Res.string.felex_no_tts
				mode != TutorMode.Listening && !stt.isAvailable -> Res.string.felex_no_stt
				else -> null
			}
		if (unavailable != null) {
			scope.launch { fail(getString(unavailable)) }
			return
		}
		val t =
			tutor ?: DictTutor(dict, mode, tts, stt).also { t ->
				tutor = t
				scope.launch {
					combine(t.text, t.error, t.listening, ::Triple).collect { (text, err, listening) ->
						_state.update {
							it
								.copy(title = text.first.ifEmpty { it.title }, subtitle = text.second, listening = listening)
								.with(
									when {
										err != null -> Status.Error
										job?.isActive == true -> Status.Playing
										else -> it.status
									},
									err ?: it.error
								)
						}
					}
				}
			}
		_state.update { it.with(Status.Playing) }
		job =
			scope.launch {
				try {
					t.run()
				} catch (e: CancellationException) {
					throw e
				} catch (e: Exception) {
					fail(e.message ?: e.toString())
				}
			}
	}

	/** See [DictTutor.answer]. */
	fun answer(text: String) = tutor?.answer(text) == true

	override fun pause() = halt(Status.Paused)

	override fun stop() = halt(Status.Idle)

	override fun release() {
		job?.cancel()
		scope.launch { dict.flush() }.invokeOnCompletion { scope.cancel() }
		onRelease(this)
	}

	override fun skip(forward: Boolean): Boolean {
		val playing = job?.isActive == true
		job?.cancel()
		tutor?.skip(forward)
		if (playing) play()
		return true
	}

	private fun halt(status: Status) {
		job?.cancel()
		_state.update { it.with(status) }
		scope.launch { dict.flush() }
	}

	private fun fail(msg: String) = _state.update { it.with(Status.Error, msg) }

	// An error iff Error.
	private fun Player.State.with(status: Status, error: String? = null): Player.State {
		val e = if (status ==
			Status.Error
		) {
			PlayerError(PlayerError.Domain.Pipeline, message = error.orEmpty().ifBlank { "Playback error" })
		} else {
			null
		}
		return copy(status = status, error = e?.message, errorInfo = e)
	}

	override fun open(item: MediaItem) {}

	override fun seekTo(posMs: Long) {}

	override fun setAudioDelay(delayMs: Long) {}

	override fun setSpeed(speed: Float) {}

	override fun setVolume(volume: Float) {}

	override fun generateSubtitles(
		modelPath: String,
		vadModelPath: String,
		lang: String,
		useGpu: Boolean,
		lookaheadMs: Int
	) {}
}
