package me.aap.fermata.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.view.KeyEvent
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player.COMMAND_CHANGE_MEDIA_ITEMS
import androidx.media3.common.Player.COMMAND_GET_CURRENT_MEDIA_ITEM
import androidx.media3.common.Player.COMMAND_GET_METADATA
import androidx.media3.common.Player.COMMAND_GET_TIMELINE
import androidx.media3.common.Player.COMMAND_PLAY_PAUSE
import androidx.media3.common.Player.COMMAND_PREPARE
import androidx.media3.common.Player.COMMAND_SEEK_BACK
import androidx.media3.common.Player.COMMAND_SEEK_FORWARD
import androidx.media3.common.Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM
import androidx.media3.common.Player.COMMAND_SEEK_TO_MEDIA_ITEM
import androidx.media3.common.Player.COMMAND_SEEK_TO_NEXT
import androidx.media3.common.Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM
import androidx.media3.common.Player.COMMAND_SEEK_TO_PREVIOUS
import androidx.media3.common.Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM
import androidx.media3.common.Player.COMMAND_SET_MEDIA_ITEM
import androidx.media3.common.Player.COMMAND_STOP
import androidx.media3.common.Player.Commands
import androidx.media3.common.Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST
import androidx.media3.common.Player.STATE_BUFFERING
import androidx.media3.common.Player.STATE_ENDED
import androidx.media3.common.Player.STATE_IDLE
import androidx.media3.common.Player.STATE_READY
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import me.aap.fermata.AndroidApp
import me.aap.fermata.R
import me.aap.fermata.core.prefs.appPrefs
import me.aap.fermata.core.service.MediaMeta
import me.aap.fermata.core.util.Log
import me.aap.fermata.media.Browsable
import me.aap.fermata.media.Media
import me.aap.fermata.media.MediaKind
import me.aap.fermata.media.MediaLib
import me.aap.fermata.media.MediaPrefs
import me.aap.fermata.media.Playable
import me.aap.fermata.media.Shuffle
import me.aap.fermata.media.mediaKind
import me.aap.fermata.playback.PlaybackService
import me.aap.fermata.player.Player
import me.aap.fermata.player.Player.State.Status
import me.aap.fermata.ui.KeyAction
import me.aap.fermata.ui.KeyBinding
import me.aap.fermata.ui.KeyBindings
import me.aap.fermata.ui.KeyEventHandler
import me.aap.fermata.ui.perform

/** Android Auto / Bluetooth / notification entry point over the app-wide playback service. */
@UnstableApi
class FermataMediaService : MediaLibraryService() {
	private val scope = MainScope()
	private var session: MediaLibrarySession? = null
	private val keys by lazy {
		KeyEventHandler(KeyBindings(appPrefs), scope) {
			// Media buttons must not navigate or exit the app.
			if (it != KeyAction.Home && it != KeyAction.Back && it != KeyAction.Exit) {
				AndroidApp
					.get()
					.config.control
					.perform(it)
			}
		}
	}

	override fun onCreate() {
		super.onCreate()
		running = true
		setListener(
			object : Listener {
				override fun onForegroundServiceStartNotAllowedException() {
					Log.e { "Foreground service start not allowed for FermataMediaService" }
				}
			}
		)
		val svc = AndroidApp.get().config.playbackService
		session = MediaLibrarySession.Builder(this, FermataPlayer(svc), Callback()).build()
		// With no controller bound, only an added session makes the service foreground, else the system stops it and the
		// playback a minute after the app is hidden. Not before the playback: the idle last media would post a notification.
		scope.launch {
			svc.state.first { it.isPlaying || it.status == Status.Buffering }
			session?.let(::addSession)
		}
	}

	override fun onBind(intent: Intent?): IBinder? =
		if (intent?.action == ACTION_KEEP_ALIVE) LocalBinder() else super.onBind(intent)

	override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session

	override fun onDestroy() {
		running = false
		clearListener()
		keys.cancel()
		scope.cancel()
		session?.run {
			player.release()
			release()
		}
		session = null
		super.onDestroy()
	}

	private class LocalBinder : Binder()

	private fun <T> async(block: suspend () -> T): ListenableFuture<T> = SettableFuture.create<T>().also { f ->
		scope
			.launch { runCatching { block() }.onSuccess { f.set(it) }.onFailure { f.setException(it) } }
			// Cancelled before it ran: never a pending future.
			.invokeOnCompletion { f.cancel(false) }
	}

	private inner class Callback : MediaLibrarySession.Callback {
		override fun onPlaybackResumption(
			mediaSession: MediaSession,
			controller: MediaSession.ControllerInfo,
			isForPlayback: Boolean
		): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = async {
			Log.i { "onPlaybackResumption" }
			val media = lastPlayable()
			MediaSession.MediaItemsWithStartPosition(
				listOfNotNull(media?.toMediaItem()),
				0,
				media?.let(MediaLib::position) ?: 0L
			)
		}

		override fun onMediaButtonEvent(
			session: MediaSession,
			controllerInfo: MediaSession.ControllerInfo,
			intent: Intent
		): Boolean {
			val event =
				if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
					intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java) ?: return false
				} else {
					@Suppress("DEPRECATION")
					intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT) ?: return false
				}
			val key =
				when (event.keyCode) {
					KeyEvent.KEYCODE_MEDIA_STOP -> KeyBinding.MediaStop
					KeyEvent.KEYCODE_MEDIA_PLAY -> KeyBinding.MediaPlay
					KeyEvent.KEYCODE_MEDIA_PAUSE -> KeyBinding.MediaPause
					KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> KeyBinding.MediaPlayPause
					KeyEvent.KEYCODE_MEDIA_PREVIOUS -> KeyBinding.MediaPrevious
					KeyEvent.KEYCODE_MEDIA_NEXT -> KeyBinding.MediaNext
					KeyEvent.KEYCODE_MEDIA_REWIND -> KeyBinding.MediaRewind
					KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> KeyBinding.MediaFastForward
					KeyEvent.KEYCODE_HEADSETHOOK -> KeyBinding.HeadsetHook
					else -> return false
				}
			if (event.isCanceled) {
				keys.cancel()
				return true
			}
			// Sent to the service by MediaButtonReceiver or the notification: a down without up, i.e. a click.
			if (intent.component != null) {
				return event.action == KeyEvent.ACTION_DOWN && keys.handle(key, true) && keys.handle(key, false)
			}
			return when (event.action) {
				KeyEvent.ACTION_DOWN -> keys.handle(key, true)
				KeyEvent.ACTION_UP -> keys.handle(key, false)
				else -> false
			}
		}

		override fun onGetLibraryRoot(
			session: MediaLibrarySession,
			browser: MediaSession.ControllerInfo,
			params: LibraryParams?
		): ListenableFuture<LibraryResult<MediaItem>> = Futures.immediateFuture(
			when {
				params?.isRecent != true -> LibraryResult.ofItem(root(ROOT), params)
				MediaLib.last == null -> LibraryResult.ofError(LibraryResult.RESULT_ERROR_NOT_SUPPORTED)
				else -> LibraryResult.ofItem(root(RECENT), LibraryParams.Builder().setRecent(true).build())
			}
		)

		override fun onGetChildren(
			session: MediaLibrarySession,
			browser: MediaSession.ControllerInfo,
			parentId: String,
			page: Int,
			pageSize: Int,
			params: LibraryParams?
		): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = async {
			val children =
				when (parentId) {
					ROOT -> MediaLib.list()
					RECENT -> listOfNotNull(lastPlayable())
					else -> (MediaLib.get(parentId) as? Browsable)?.children()
				}
			children?.page(page, pageSize, params) ?: LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE)
		}

		override fun onSearch(
			session: MediaLibrarySession,
			browser: MediaSession.ControllerInfo,
			query: String,
			params: LibraryParams?
		): ListenableFuture<LibraryResult<Void>> = async {
			lastSearch = null
			session.notifySearchResultChanged(browser, query, found(query).size, params)
			LibraryResult.ofVoid()
		}

		override fun onGetSearchResult(
			session: MediaLibrarySession,
			browser: MediaSession.ControllerInfo,
			query: String,
			page: Int,
			pageSize: Int,
			params: LibraryParams?
		): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = async { found(query).page(page, pageSize, params) }

		override fun onGetItem(
			session: MediaLibrarySession,
			browser: MediaSession.ControllerInfo,
			mediaId: String
		): ListenableFuture<LibraryResult<MediaItem>> = async {
			if (mediaId == ROOT || mediaId == RECENT) {
				LibraryResult.ofItem(root(mediaId), null)
			} else {
				MediaLib.get(mediaId)?.let { LibraryResult.ofItem(it.toMediaItem(MediaLib.meta(it)), null) }
					?: LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE)
			}
		}

		// Ids are resolved by FermataPlayer.handleSetMediaItems; a voice query is the first playable found, blank is the last played.
		// The default onSetMediaItems delegates here.
		override fun onAddMediaItems(
			mediaSession: MediaSession,
			controller: MediaSession.ControllerInfo,
			mediaItems: List<MediaItem>
		): ListenableFuture<List<MediaItem>> = async {
			mediaItems.mapNotNull { item ->
				val q = item.requestMetadata.searchQuery
				if (item.mediaId.isNotEmpty() || q == null) {
					item
				} else {
					val m =
						if (q.isBlank()) {
							lastPlayable()
						} else {
							AndroidApp
								.get()
								.config.addons
								.search(
									q,
									SEARCH_LIMIT
								).filterIsInstance<Playable>()
								.firstOrNull()
						}
					m?.toMediaItem()
				}
			}
		}
	}

	/** The last search results, as AA pages them by repeated requests. */
	private var lastSearch: Pair<String, List<Media>>? = null

	private suspend fun found(query: String) = lastSearch?.takeIf { it.first == query }?.second
		?: (
			if (query.isBlank()) {
				emptyList()
			} else {
				AndroidApp
					.get()
					.config.addons
					.search(query, SEARCH_LIMIT)
					.toList()
			}
			).also {
			lastSearch =
				query to it
		}

	private fun List<Media>.page(page: Int, pageSize: Int, params: LibraryParams?) = LibraryResult.ofItemList(
		asSequence()
			.drop(page * pageSize)
			.take(pageSize)
			.map {
				it.toMediaItem()
			}.toList(),
		params
	)

	private fun root(id: String) = MediaItem
		.Builder()
		.setMediaId(id)
		.setMediaMetadata(
			MediaMetadata
				.Builder()
				.setTitle(
					getString(R.string.media_service_name)
				).setIsBrowsable(true)
				.setIsPlayable(false)
				.build()
		).build()

	private companion object {
		const val ROOT = "root"

		/** Root requested by AA / System UI to autostart the last played media. */
		const val RECENT = "recent"

		const val SEARCH_LIMIT = 50
	}
}

private const val ACTION_KEEP_ALIVE = "me.aap.fermata.action.KEEP_ALIVE"

@Volatile
private var running = false
private var bindings = 0

/** Keeps [FermataMediaService] created while a car/embedded host lives, even when the phone is locked. */
@OptIn(UnstableApi::class)
internal fun bindMediaService(ctx: Context): AutoCloseable {
	val app = ctx.applicationContext
	val conn =
		object : ServiceConnection {
			override fun onServiceConnected(name: ComponentName, service: IBinder) {}

			override fun onServiceDisconnected(name: ComponentName) {}
		}
	val intent = Intent(app, FermataMediaService::class.java).setAction(ACTION_KEEP_ALIVE)
	val bound =
		runCatching { app.bindService(intent, conn, Context.BIND_AUTO_CREATE) }
			.onFailure { Log.e(it) { "Failed to bind FermataMediaService" } }
			.getOrDefault(false)
	if (bound) bindings++
	var closed = false
	return AutoCloseable {
		if (closed || !bound) return@AutoCloseable
		closed = true
		bindings--
		try {
			app.unbindService(conn)
		} catch (_: IllegalArgumentException) {
		}
	}
}

/** Restarts [FermataMediaService] if playback starts after the system stopped an idle instance. */
@OptIn(UnstableApi::class)
internal fun observeMediaService(ctx: Context, svc: PlaybackService) {
	val app = ctx.applicationContext
	MainScope().launch {
		svc.state
			.map { it.isPlaying || it.status == Status.Buffering }
			.distinctUntilChanged()
			.filter { it && !running && bindings == 0 }
			.collect {
				runCatching { app.startService(Intent(app, FermataMediaService::class.java)) }
					.onFailure { Log.e(it) { "Failed to start FermataMediaService" } }
			}
	}
}

private suspend fun lastPlayable() = MediaLib.last?.let { MediaLib.get(it) } as? Playable

/** Media3 view of the shared [PlaybackService]. Queue is the current item with its siblings, so next/prev work. */
@UnstableApi
private class FermataPlayer(private val svc: PlaybackService) : SimpleBasePlayer(Looper.getMainLooper()) {
	private val scope = MainScope()
	private var queue = emptyList<Playable>()
	private var meta: MediaMeta? = null

	/** The last played media, shown while nothing is current, so play and next/prev work without the app UI. */
	private var idle: Playable? = null

	/** Resolves the picked media, which plays then. */
	private var opening: Job? = null

	init {
		scope.launch { svc.state.collect { invalidateState() } }
		scope.launch { svc.kind.collect { invalidateState() } }
		scope.launch {
			// Shuffle changes the siblings of the current item.
			val shuffle = MediaPrefs.changes.filter { it === Shuffle }.map {}.onStart { emit(Unit) }
			combine(svc.current, shuffle) { cur, _ -> cur }.collectLatest { cur ->
				idle = null
				queue = listOfNotNull(cur)
				meta = null
				invalidateState()
				val m = cur ?: lastPlayable()?.also { idle = it } ?: return@collectLatest
				val prev = MediaLib.adjacent(m, false)
				val next = MediaLib.adjacent(m, true)
				queue = listOfNotNull(prev, m, next)
				meta = MediaLib.meta(m)
				invalidateState()
			}
		}
	}

	override fun getState(): State {
		val s = svc.state.value
		val cur = svc.current.value
		// media3 allows a player error only in STATE_IDLE, so an error forces the Error status.
		// The idle last played item is reported as paused, so AA enables the play button.
		val status =
			when {
				s.error != null -> Status.Error
				cur != null -> s.status
				idle != null -> Status.Paused
				else -> Status.Idle
			}
		val b =
			State
				.Builder()
				.setAvailableCommands(COMMANDS)
				.setAudioAttributes(AUDIO_ATTRIBUTES)
				.setPlayWhenReady(
					status == Status.Playing || status == Status.Buffering,
					PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST
				).setPlaybackState(
					when (status) {
						Status.Buffering -> STATE_BUFFERING
						Status.Playing, Status.Paused -> STATE_READY
						Status.Ended -> STATE_ENDED
						Status.Idle, Status.Error -> STATE_IDLE
					}
				).setPlaybackParameters(PlaybackParameters(s.speed.takeIf { it > 0f } ?: 1f))
		s.error?.let { b.setPlayerError(PlaybackException(it, null, PlaybackException.ERROR_CODE_UNSPECIFIED)) }
		val shown = cur ?: idle ?: return b.build()
		val idx = queue.indexOfFirst { it.id == shown.id }.coerceAtLeast(0)
		val custom = cur != null && svc.customPlayer != null
		val kind = when {
			cur != null && !custom -> svc.kind.value
			meta?.isVideo == true -> MediaKind.Video
			else -> mediaKind(shown.name) ?: MediaKind.Audio
		}
		val items =
			queue.ifEmpty { listOf(shown) }.map { m ->
				val current = m.id == shown.id
				MediaItemData
					.Builder(m.id)
					.setMediaItem(if (current) m.toMediaItem(meta, s.takeIf { custom }, kind) else m.toMediaItem())
					.setDurationUs(if (current && cur != null && s.durationMs > 0L) s.durationMs * 1000 else C.TIME_UNSET)
					.setIsSeekable(!m.live)
					.setIsDynamic(m.live)
					.build()
			}
		return b
			.setPlaylist(items)
			.setCurrentMediaItemIndex(idx)
			.setContentPositionMs(if (cur != null) s.currentPositionMs() else MediaLib.position(shown))
			.build()
	}

	override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
		// Play comes right after the picked media: it must not resume the previous one.
		if (playWhenReady && opening?.isActive == true) return Futures.immediateVoidFuture()
		if (!playWhenReady) {
			opening?.cancel()
			svc.pause()
		} else if (svc.current.value == null) {
			scope.launch { (idle ?: lastPlayable())?.let(svc::play) }
		} else if (svc.state.value.status == Status.Ended) {
			svc.seekTo(0)
			svc.resume()
		} else if (svc.state.value.status == Status.Error) {
			svc.retry()
		} else {
			svc.resume()
		}
		return Futures.immediateVoidFuture()
	}

	// A controller recovers from an error by preparing again.
	override fun handlePrepare(): ListenableFuture<*> {
		if (svc.state.value.status == Status.Error) svc.retry()
		return Futures.immediateVoidFuture()
	}

	override fun handleStop(): ListenableFuture<*> {
		opening?.cancel()
		// Closes the player as well.
		AndroidApp.get().config.control.stop()
		return Futures.immediateVoidFuture()
	}

	override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
		opening?.cancel()
		val target = queue.getOrNull(mediaItemIndex)
		val pos = positionMs.takeIf { it != C.TIME_UNSET }
		// A custom player skips within the media; next with no next item comes with INDEX_UNSET.
		val skipped =
			when (seekCommand) {
				COMMAND_SEEK_TO_NEXT, COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> svc.skip(true)
				COMMAND_SEEK_TO_PREVIOUS, COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> svc.skip(false)
				else -> false
			}
		if (skipped) return Futures.immediateVoidFuture()
		if (target != null && target.id != svc.current.value?.id) {
			svc.play(target, pos)
		} else if (pos != null) {
			svc.seekTo(pos)
		}
		return Futures.immediateVoidFuture()
	}

	override fun handleSetMediaItems(
		mediaItems: List<MediaItem>,
		startIndex: Int,
		startPositionMs: Long
	): ListenableFuture<*> {
		val id = mediaItems.getOrNull(startIndex.coerceAtLeast(0))?.mediaId ?: return Futures.immediateVoidFuture()
		val f = SettableFuture.create<Unit>()
		opening?.cancel()
		opening =
			scope
				.launch {
					runCatching {
						(MediaLib.get(id) as? Playable)?.let {
							val current = it.id == svc.current.value?.id
							svc.play(it, startPositionMs.takeIf { p -> p != C.TIME_UNSET })
							// The current media, if paused, is not started by play.
							if (current) svc.resume()
						}
					}
						.onSuccess { f.set(Unit) }
						.onFailure(f::setException)
				}.also {
					// Cancelled before it ran: never a pending future.
					it.invokeOnCompletion { f.cancel(false) }
				}
		return f
	}

	override fun handleRelease(): ListenableFuture<*> {
		scope.cancel()
		return Futures.immediateVoidFuture()
	}

	private companion object {
		val AUDIO_ATTRIBUTES: AudioAttributes =
			AudioAttributes
				.Builder()
				.setUsage(C.USAGE_MEDIA)
				.setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
				.build()

		val COMMANDS: Commands =
			Commands
				.Builder()
				.addAll(
					COMMAND_PLAY_PAUSE,
					COMMAND_PREPARE,
					COMMAND_STOP,
					COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
					COMMAND_SEEK_BACK,
					COMMAND_SEEK_FORWARD,
					COMMAND_SEEK_TO_MEDIA_ITEM,
					COMMAND_SEEK_TO_NEXT,
					COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
					COMMAND_SEEK_TO_PREVIOUS,
					COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
					COMMAND_GET_CURRENT_MEDIA_ITEM,
					COMMAND_GET_METADATA,
					COMMAND_GET_TIMELINE,
					COMMAND_SET_MEDIA_ITEM,
					COMMAND_CHANGE_MEDIA_ITEMS
				).build()
	}
}

private fun cover(id: Int) = AndroidApp.get().resources.openRawResource(id).use { it.readBytes() }

private val audioCover by lazy { cover(R.raw.cover_audio) }
private val videoCover by lazy { cover(R.raw.cover_video) }

/** TV channels are both, AA must treat them as playable leaves. [custom] is the state of a custom player, its text wins. */
private fun Media.toMediaItem(
	meta: MediaMeta? = null,
	custom: Player.State? = null,
	kind: MediaKind? = null
): MediaItem {
	val playable = this is Playable
	return MediaItem
		.Builder()
		.setMediaId(id)
		.setMediaMetadata(
			MediaMetadata
				.Builder()
				.setTitle(custom?.title?.takeIf(String::isNotEmpty) ?: meta?.title ?: name)
				.setArtist(custom?.subtitle ?: meta?.artist)
				.setAlbumTitle(meta?.album)
				.setSubtitle(custom?.subtitle ?: meta?.subtitle)
				.apply {
					val cover = meta?.cover?.takeIf { it.isNotEmpty() }
					val url = meta?.coverUrl
					when {
						cover != null -> setArtworkData(cover, MediaMetadata.PICTURE_TYPE_FRONT_COVER)

						url != null && url.startsWith("http") -> setArtworkUri(Uri.parse(url))

						kind != null -> setArtworkData(
							if (kind == MediaKind.Video) videoCover else audioCover,
							MediaMetadata.PICTURE_TYPE_FRONT_COVER
						)
					}
				}.setIsPlayable(playable)
				.setIsBrowsable(!playable && this is Browsable)
				.build()
		).build()
}
