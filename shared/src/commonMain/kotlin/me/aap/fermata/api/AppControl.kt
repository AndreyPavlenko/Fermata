package me.aap.fermata.api

import io.ktor.http.Url
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import me.aap.fermata.core.platform.exitApp
import me.aap.fermata.core.util.Log
import me.aap.fermata.media.ExternalMedia
import me.aap.fermata.media.Media
import me.aap.fermata.media.MediaKind
import me.aap.fermata.media.MediaLib
import me.aap.fermata.media.Playable
import me.aap.fermata.nav.Launcher
import me.aap.fermata.nav.Navigator
import me.aap.fermata.nav.PlayerRoute
import me.aap.fermata.nav.Route
import me.aap.fermata.nav.routes
import me.aap.fermata.playback.PlaybackService
import me.aap.fermata.player.Player

/** Narrow app surface for addons. */
interface AppActions {
	/** Shows [media] in its launcher, playing it if playable. */
	fun open(media: Media)

	fun push(route: Route)

	/** Opens the launcher [id], as the user does. */
	fun launch(id: String)

	fun playUrl(url: String)
}

/**
 * Headless app control: the single path for UI, keys, media session and API tools. Main thread only.
 * One per process, living as long as the app, so its scope is never cancelled.
 */
class AppControl(
	val playback: PlaybackService,
	val navigator: Navigator,
	launchers: Flow<List<Launcher>>,
	private val hasPlayerUi: (scheme: String) -> Boolean,
	internal val assistant: () -> Boolean,
	private val linkHandler: (addon: String) -> (suspend (url: String) -> Boolean)?,
	private val httpHandlers: () -> List<Pair<String, suspend (url: String) -> Boolean>>,
	private val flush: () -> Unit
) : AppActions {
	private val scope = MainScope()

	private val backs = ArrayList<() -> Unit>()

	/** Registers the full back of a composed UI, including its back handlers and exit confirmation; the latest wins. */
	fun onBack(handler: () -> Unit) = AutoCloseable { backs.remove(handler) }.also { backs += handler }

	init {
		scope.launch { launchers.collect(navigator::update) }
		scope.launch {
			combine(playback.current, playback.kind, ::Pair)
				.distinctUntilChangedBy { (m, k) -> m?.id to k }
				.collect { (m, k) -> if (m != null && playback.current.value === m) showPlayer(m, k) }
		}
		scope.launch { playback.reopened.collect { showPlayer(it, playback.kind.value, focus = true) } }
		// Auto-advance precedes ended: the last track finished.
		scope.launch { playback.ended.filter { it }.collect { stop() } }
		scope.launch(start = CoroutineStart.UNDISPATCHED) {
			playback.failures.collect { if (it.opening && playback.current.value === it.media) stop() }
		}
		scope.launch {
			playback.state
				.map { it.status }
				.distinctUntilChanged()
				.filter { it == Player.State.Status.Ended }
				.collect { flush() }
		}
	}

	/** Opens the list of [m] in its launcher. */
	fun show(m: Media): Boolean {
		val launcher = navigator.launcherOf(m.provider.scheme) ?: return false
		navigator.replaceStack(launcher.id, m.routes().filterNot { it is PlayerRoute })
		navigator.open(launcher.id)
		return true
	}

	/** Shows the media with this id in its launcher, if any, and plays it if playable, from [positionMs] if given. */
	suspend fun open(id: String?, positionMs: Long? = null): Boolean {
		val m = id?.let { MediaLib.get(it) } ?: return false
		// The media of an addon screen has no launcher list, it is only played.
		if (!show(m) && m !is Playable) return false
		if (m is Playable) playback.play(m, positionMs)
		return true
	}

	/**
	 * Opens an untrusted [mediaLink], [addonLink], [searchLink], rtsp(s) or http(s) link, e.g. of an intent; false if not
	 * handled. An http(s) link opens in the first addon claiming it, else plays if [mime] or its path extension is of media,
	 * else opens in the browser addon.
	 */
	suspend fun openLink(uri: String, mime: String? = null): Boolean {
		val scheme = uri.substringBefore("://", "").lowercase()
		if (scheme == "http" || scheme == "https") {
			if (httpHandlers().any { (addon, handler) -> handle(addon, handler, uri) }) return true
			val type = mime?.substringBefore(';')?.trim()?.lowercase()
			val path =
				uri
					.substringBefore('#')
					.substringBefore('?')
					.substringAfter("://")
					.substringAfter('/', "")
					.lowercase()
			if (type?.substringBefore('/') !in MEDIA_TYPES && type !in MEDIA_MIMES &&
				MEDIA_EXTENSIONS.none(path::endsWith)
			) {
				return openAddon("browser", uri)
			}
			playUrl(uri)
			return true
		}
		if (scheme == "rtsp" || scheme == "rtsps") {
			playUrl(uri)
			return true
		}
		if (scheme != LINK_SCHEME) return false
		val url = runCatching { Url(uri) }.getOrNull() ?: return false
		return when (url.host) {
			"media" -> open(url.parameters["id"] ?: return false, url.parameters["pos"]?.toLongOrNull()?.takeIf { it >= 0L })
			"addon" -> openAddon(url.segments.singleOrNull() ?: return false, url.parameters["url"] ?: return false)
			"search" -> openAddon("search", url.parameters["q"]?.takeIf { it.isNotBlank() } ?: return false)
			else -> false
		}
	}

	private suspend fun openAddon(addon: String, target: String): Boolean =
		handle(addon, linkHandler(addon) ?: return false, target)

	private suspend fun handle(addon: String, handler: suspend (url: String) -> Boolean, target: String) =
		runCatching { handler(target) }
			.onFailure { Log.e(it) { "Failed to open link of addon $addon" } }
			.getOrDefault(false)
			.also { if (it) launch(addon) }

	/** [openLink] without waiting. */
	fun link(uri: String) {
		scope.launch { openLink(uri) }
	}

	override fun open(media: Media) {
		scope.launch { if (!open(media.id)) (media as? Playable)?.let { playback.play(it) } }
	}

	override fun push(route: Route) = navigator.push(route)

	override fun launch(id: String) = navigator.open(id)

	override fun playUrl(url: String) = playback.play(ExternalMedia(url))

	fun play() {
		if (playback.current.value != null) playback.resume() else scope.launch { open(MediaLib.last) }
	}

	fun pause() = playback.pause()

	fun playPause() = if (playback.state.value.isPlaying) pause() else play()

	fun stop() {
		val route = playback.current.value?.let { PlayerRoute(it.id) }
		playback.stop()
		// The player may be open in a launcher that is not the current one.
		navigator.stacks.forEach { (id, stack) ->
			if (stack.lastOrNull() ==
				route
			) {
				navigator.replaceStack(id, stack.dropLast(1))
			}
		}
	}

	/** Without current media, reopens the last played. */
	fun adjacent(forward: Boolean) {
		if (playback.current.value == null) play() else scope.launch { playback.adjacent(forward) }
	}

	fun seekBy(ms: Long) {
		val s = playback.state.value
		// Quick presses add up.
		val pos = (s.seekTargetMs ?: s.currentPositionMs()).coerceAtLeast(0L)
		val end = s.durationMs.takeIf { it > 0 } ?: Long.MAX_VALUE
		playback.seekTo((pos + ms.coerceAtMost(Long.MAX_VALUE - pos)).coerceIn(0L, end))
	}

	fun volumeBy(delta: Float) = playback.setVolume(playback.state.value.volume + delta)

	fun toggleMute() = playback.setVolume(if (playback.state.value.volume == 0f) 1f else 0f)

	fun home() = navigator.home()

	fun back() {
		backs.lastOrNull()?.let { return it() }
		pop()
	}

	/** Back without the UI: a player route on top stops the playback; false at home. */
	fun pop(): Boolean {
		// Even if the playback has already ended without closing the player.
		if (topRoute() is PlayerRoute) playback.stop()
		return navigator.back()
	}

	fun exit() {
		navigator.flush()
		flush()
		exitApp()
	}

	// Audio stays on the list unless an addon player handles it: video to audio pops the player, audio to video pushes it.
	private fun showPlayer(media: Playable, kind: MediaKind, focus: Boolean = false) {
		val stacks = navigator.stacks
		val destination =
			navigator.launcherOf(media.provider.scheme)?.id ?: navigator.current
				?: stacks.entries
					.firstOrNull { (_, stack) -> stack.lastOrNull() is PlayerRoute }
					?.key
				?: navigator.launchers.firstOrNull()?.id
		val push = !media.ownUi && (kind != MediaKind.Audio || hasPlayerUi(media.provider.scheme))
		val isCurrent = { stack: List<Route> -> push && (stack.lastOrNull() as? PlayerRoute)?.id == media.id }
		// A route for this media on top is kept: the restored stacks must not pull the user back.
		val cleaned =
			stacks.mapValues { (id, stack) ->
				val clean = stack.filterIndexed { i, r -> r !is PlayerRoute || (i == stack.lastIndex && isCurrent(stack)) }
				if (clean.size != stack.size) navigator.replaceStack(id, clean)
				clean
			}
		if (!push || destination == null) return
		cleaned.entries.firstOrNull { (_, stack) -> isCurrent(stack) }?.let { (id, _) ->
			if (focus) navigator.open(id)
			return
		}
		navigator.replaceStack(destination, cleaned[destination].orEmpty() + PlayerRoute(media.id))
		navigator.open(destination)
	}

	private fun topRoute() = navigator.currentStack?.lastOrNull()
}

private val MEDIA_TYPES = setOf("video", "audio")
private val MEDIA_MIMES = setOf("application/x-mpegurl", "application/vnd.apple.mpegurl", "application/dash+xml")
private val MEDIA_EXTENSIONS =
	listOf(
		".m3u8",
		".m3u",
		".mpd",
		".mp4",
		".m4v",
		".mkv",
		".webm",
		".mov",
		".avi",
		".ts",
		".mp3",
		".m4a",
		".aac",
		".flac",
		".ogg",
		".opus",
		".wav"
	)
