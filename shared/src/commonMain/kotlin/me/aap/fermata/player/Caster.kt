package me.aap.fermata.player

import kotlinx.coroutines.flow.StateFlow
import me.aap.fermata.core.prefs.Level
import me.aap.fermata.core.prefs.setting

data class CastDevice(val id: String, val name: String, val host: String, val port: Int, val video: Boolean)

/** Chromecast discovery and the casting target; the playback service hands the media over to [createPlayer]'s. */
interface Caster {
	val devices: StateFlow<List<CastDevice>>

	/** Device being cast to, null while playing locally; reset to null once its receiver is gone. */
	val target: StateFlow<CastDevice?>

	/** Discovery runs while at least one caller has it enabled. */
	fun discover(enabled: Boolean)

	/** Starts casting to [device], or stops casting when null. */
	fun cast(device: CastDevice?)

	/** A player of [device]'s receiver, connecting at once; its owner releases it. */
	fun createPlayer(device: CastDevice): Player
}

val CastPassHevc = setting("castPassHevc", false, Level.Global)
val CastPass4k = setting("castPass4k", false, Level.Global)

/** Transcoding downscales larger video to this height. */
val CastMaxHeight = setting("castMaxHeight", 1080, Level.Global)
val CastMaxHeights = listOf(720, 1080, 1440, 2160)

/** Cast subtitle size, percent of the default. */
val CastSubtitleScale = setting("castSubtitleScale", 100, Level.Global)
val CastSubtitleScales = SubtitleScales
