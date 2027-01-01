package me.aap.fermata.addons.web.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import me.aap.fermata.player.MediaItem
import me.aap.fermata.player.Player
import me.aap.fermata.player.PlayerError

/** The media played by a page, reported by `player.report`; commands go to the page as `player.command`. */
class WebPlayer(private val command: (JsonObject) -> Unit) : Player {
	private val mutableState = MutableStateFlow(Player.State())
	override val state: StateFlow<Player.State> = mutableState.asStateFlow()

	// The web engine requests the focus for its media; competing with it pauses the page.
	override val ownFocus get() = true

	/** The last reported page state. */
	var page = WebPageState()
		private set

	/** Applies a `player.report`; returns the new state. */
	fun report(s: JsonObject): WebPageState {
		fun str(k: String) = (s[k] as? JsonPrimitive)?.contentOrNull

		fun long(k: String) = (s[k] as? JsonPrimitive)?.longOrNull ?: 0L

		fun bool(k: String) = (s[k] as? JsonPrimitive)?.booleanOrNull == true
		val p =
			WebPageState(
				key = str("id") ?: str("title").orEmpty(),
				title = str("title").orEmpty(),
				artist = str("subtitle"),
				artworkUrl = str("artwork")?.takeIf(::isMediaUrl),
				canNext = bool("canNext"),
				canPrev = bool("canPrev")
			)
		page = p
		val status =
			Player.State.Status.entries
				.firstOrNull { it.name.equals(str("status"), true) } ?: Player.State.Status.Idle
		// An error iff Error.
		val error =
			if (status == Player.State.Status.Error) {
				PlayerError(PlayerError.Domain.Pipeline, message = str("error").orEmpty().ifBlank { "Playback error" })
			} else {
				null
			}
		mutableState.update {
			it.copy(
				status = status,
				title = p.title,
				subtitle = p.artist.orEmpty(),
				durationMs = long("durationMs"),
				positionMs = long("positionMs"),
				error = error?.message,
				errorInfo = error
			)
		}
		return p
	}

	private fun cmd(name: String, value: JsonElement = JsonNull) = command(
		buildJsonObject {
			put("cmd", JsonPrimitive(name))
			put("value", value)
		}
	)

	override fun open(item: MediaItem) = Unit

	override fun play() = cmd("play")

	override fun pause() = cmd("pause")

	override fun stop() = cmd("stop")

	override fun seekTo(posMs: Long) = cmd("seek", JsonPrimitive(posMs))

	// Speed 0 is the pause of PlaybackService.setSpeed: only kept, the page keeps its rate.
	override fun setSpeed(speed: Float) {
		mutableState.update { it.copy(speed = speed.coerceAtLeast(0f)) }
		if (speed > 0f) cmd("speed", JsonPrimitive(speed))
	}

	override fun setVolume(volume: Float) = cmd("volume", JsonPrimitive(volume))

	override fun skip(forward: Boolean) = (if (forward) page.canNext else page.canPrev).also {
		if (it) cmd(if (forward) "next" else "prev")
	}

	// The page owns its tracks and surface.
	override fun setAudioDelay(delayMs: Long) = Unit

	override fun generateSubtitles(
		modelPath: String,
		vadModelPath: String,
		lang: String,
		useGpu: Boolean,
		lookaheadMs: Int
	) = Unit

	override fun release() = pause()
}

data class WebPageState(
	val key: String = "",
	val title: String = "",
	val artist: String? = null,
	val artworkUrl: String? = null,
	val canNext: Boolean = false,
	val canPrev: Boolean = false
)
