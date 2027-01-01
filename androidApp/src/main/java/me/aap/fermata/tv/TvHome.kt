package me.aap.fermata.tv

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.ContentProviderOperation
import android.content.ContentProviderResult
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.DatabaseUtils
import android.graphics.Bitmap
import android.graphics.Canvas
import android.media.tv.TvContract
import android.media.tv.TvContract.Channels
import android.media.tv.TvContract.PreviewPrograms
import android.media.tv.TvContract.WatchNextPrograms
import android.net.Uri
import android.os.Process
import android.os.SystemClock
import android.provider.BaseColumns
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.aap.fermata.AndroidApp
import me.aap.fermata.AndroidPlatform
import me.aap.fermata.MainActivity
import me.aap.fermata.R
import me.aap.fermata.addon.AddonManager
import me.aap.fermata.addon.HomeChannel
import me.aap.fermata.addon.HomeItem
import me.aap.fermata.api.LINK_SCHEME
import me.aap.fermata.core.util.Log
import me.aap.fermata.media.MediaLib

/** Mirrors [AddonManager.home] to the TV home screen: a preview channel per row, the started videos of the recent row to Watch Next. */
object TvHome {
	/** App lifetime; main, as the config and [MediaLib] are main-thread bound. */
	val scope = MainScope()
	private val mutex = Mutex()

	/** Link to the art of the items without a poster. */
	private val arts = HashMap<String, String?>()

	/** The channels with the logo written. */
	private val logos = HashSet<Long>()

	/** Called once, on the config creation. */
	@OptIn(FlowPreview::class)
	fun start(home: StateFlow<List<HomeChannel>>) {
		// The recent row re-emits every few seconds while playing: sync at most every SYNC_INTERVAL.
		scope.launch {
			home.debounce(SYNC_DELAY).collect {
				sync(it)
				delay(SYNC_INTERVAL)
			}
		}
		val ctx = AndroidApp.get()
		val js = ctx.getSystemService(JobScheduler::class.java)
		// Restored after a reboot; an older non-persisted one is replaced.
		if (js.getPendingJob(JOB_ID)?.isPersisted != true) {
			js.schedule(
				JobInfo
					.Builder(JOB_ID, ComponentName(ctx, HomeRefreshJob::class.java))
					.setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
					.setPersisted(true)
					.setPeriodic(REFRESH_PERIOD_MS)
					.build()
			)
		}
	}

	suspend fun refresh(addons: AddonManager) {
		addons.refreshHome()
		delay(SYNC_DELAY) // The rows settle.
		sync(addons.home.value)
	}

	/** Serialized; the content resolver work runs on IO. */
	suspend fun sync(home: List<HomeChannel>) = mutex.withLock {
		try {
			val ctx = AndroidApp.get()
			val channels = home.filter { it.items.isNotEmpty() }
			val links =
				channels
					.flatMap(HomeChannel::items)
					.filter { it.poster?.startsWith("https://") != true }
					.mapTo(HashSet(), HomeItem::link)
			arts.keys.retainAll(links)
			links.forEach { l ->
				if (l !in arts) {
					arts[l] =
						Uri
							.parse(l)
							.takeIf { it.scheme == LINK_SCHEME && it.host == "media" }
							?.getQueryParameter("id")
							?.let { MediaLib.get(it) }
							?.let { ArtProvider.uri(it) }
							?.toString()
				}
			}
			withContext(Dispatchers.IO) { publish(ctx, home, channels) }
		} catch (e: Exception) {
			if (e is CancellationException) throw e
			Log.e(e) { "Failed to sync the TV home" }
		}
	}

	private fun publish(ctx: Context, home: List<HomeChannel>, channels: List<HomeChannel>) {
		val app = Intent(ctx, MainActivity::class.java).toUri(Intent.URI_INTENT_SCHEME)
		// The column names are shared by PreviewPrograms and WatchNextPrograms.
		val item = { i: HomeItem ->
			ContentValues().apply {
				put(KEY, i.id)
				put(
					PreviewPrograms.COLUMN_TYPE,
					when {
						i.live -> PreviewPrograms.TYPE_CHANNEL
						i.video -> PreviewPrograms.TYPE_MOVIE
						else -> PreviewPrograms.TYPE_TRACK
					}
				)
				put(PreviewPrograms.COLUMN_TITLE, i.title)
				put(PreviewPrograms.COLUMN_SHORT_DESCRIPTION, i.description)
				put(PreviewPrograms.COLUMN_POSTER_ART_URI, if (i.poster?.startsWith("https://") == true) i.poster else arts[i.link])
				put(
					PreviewPrograms.COLUMN_POSTER_ART_ASPECT_RATIO,
					if (i.video) PreviewPrograms.ASPECT_RATIO_16_9 else PreviewPrograms.ASPECT_RATIO_1_1
				)
				put(PreviewPrograms.COLUMN_DURATION_MILLIS, i.durationMs)
				put(PreviewPrograms.COLUMN_LAST_PLAYBACK_POSITION_MILLIS, i.positionMs)
				put(PreviewPrograms.COLUMN_LIVE, if (i.live) 1 else 0)
				put(
					PreviewPrograms.COLUMN_INTENT_URI,
					Intent(Intent.ACTION_VIEW, Uri.parse(i.link), ctx, MainActivity::class.java).toUri(Intent.URI_INTENT_SCHEME)
				)
			}
		}
		val wantCh =
			channels.associate { ch ->
				ch.id to
					ContentValues().apply {
						put(KEY, ch.id)
						put(Channels.COLUMN_TYPE, Channels.TYPE_PREVIEW)
						put(Channels.COLUMN_DISPLAY_NAME, ch.title)
						put(Channels.COLUMN_APP_LINK_INTENT_URI, app)
					}
			}
		val wantPr =
			channels.associate { ch ->
				ch.id to
					ch.items.withIndex().associate { (n, i) ->
						i.id to
							item(i).apply { put(PreviewPrograms.COLUMN_WEIGHT, ch.items.size - n) }
					}
			}
		val wantWn =
			home
				.firstOrNull { it.id == RECENT }
				?.items
				.orEmpty()
				.filter { i ->
					i.video && i.durationMs > 0 && i.positionMs < i.durationMs * MAX_WATCHED &&
						(i.positionMs >= MIN_WATCHED_MS || i.positionMs >= i.durationMs * MIN_WATCHED)
				}.associate { i ->
					i.id to
						item(i).apply {
							put(WatchNextPrograms.COLUMN_WATCH_NEXT_TYPE, WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE)
							put(WatchNextPrograms.COLUMN_LAST_ENGAGEMENT_TIME_UTC_MILLIS, i.time)
						}
				}
		val cr = ctx.contentResolver
		val ops = ArrayList<ContentProviderOperation>()
		// Without the browsable column: the channels the user has not enabled are updated too.
		val chRows = cr.rows(Channels.CONTENT_URI, wantCh.values)
		val ids = HashMap<String, Long>()
		chRows.forEach { ids.putIfAbsent(it.getAsString(KEY), it.getAsLong(BaseColumns._ID)) }
		// The addon rows load after the start: keep their channels, with the user's choice, meanwhile.
		val keepStale = SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime() < KEEP_STALE_MS
		val created = ops.match(Channels.CONTENT_URI, chRows.filter { !keepStale || it.getAsString(KEY) in wantCh }, wantCh)
		val prRows =
			cr
				.rows(
					PreviewPrograms.CONTENT_URI,
					wantPr.values.flatMap {
						it.values
					},
					PreviewPrograms.COLUMN_BROWSABLE,
					PreviewPrograms.COLUMN_CHANNEL_ID
				).groupBy { it.getAsLong(PreviewPrograms.COLUMN_CHANNEL_ID) }
		// The programs of a deleted channel are deleted with it.
		wantPr.forEach { (key, want) ->
			val id = ids[key]
			ops.match(PreviewPrograms.CONTENT_URI, id?.let(prRows::get), want) {
				if (id != null) {
					withValue(PreviewPrograms.COLUMN_CHANNEL_ID, id)
				} else {
					withValueBackReference(PreviewPrograms.COLUMN_CHANNEL_ID, created.getValue(key))
				}
			}
		}
		ops.match(
			WatchNextPrograms.CONTENT_URI,
			cr.rows(WatchNextPrograms.CONTENT_URI, wantWn.values, WatchNextPrograms.COLUMN_BROWSABLE),
			wantWn,
			{ r, v ->
				v.getAsLong(WatchNextPrograms.COLUMN_LAST_ENGAGEMENT_TIME_UTC_MILLIS) >
					(r.getAsLong(WatchNextPrograms.COLUMN_LAST_ENGAGEMENT_TIME_UTC_MILLIS) ?: 0L)
			}
		)
		val res = if (ops.isEmpty()) emptyArray<ContentProviderResult>() else cr.applyBatch(TvContract.AUTHORITY, ops)
		val newIds = created.values.map { ContentUris.parseId(res[it].uri!!) }
		// Only the first channel is made browsable without the user's consent.
		if (chRows.isEmpty()) newIds.firstOrNull()?.let { TvContract.requestChannelBrowsable(ctx, it) }
		// Once per channel and process: a failed write is retried by the next sync.
		val current = wantCh.keys.mapNotNullTo(HashSet(newIds), ids::get)
		logos.retainAll(current)
		val logo by lazy {
			ctx.getDrawable(R.mipmap.ic_launcher)!!.let { d ->
				Bitmap.createBitmap(d.intrinsicWidth, d.intrinsicHeight, Bitmap.Config.ARGB_8888).also {
					d.setBounds(0, 0, it.width, it.height)
					d.draw(Canvas(it))
				}
			}
		}
		current.forEach { id ->
			if (id !in logos) {
				runCatching {
					cr.openOutputStream(TvContract.buildChannelLogoUri(id))!!.use { logo.compress(Bitmap.CompressFormat.PNG, 100, it) }
				}.onSuccess { logos += id }
					.onFailure { Log.e(it) { "Failed to write the logo of TV channel $id" } }
			}
		}
	}

	/**
	 * Adds the ops making [rows] match [want] by [KEY]: updates the changed rows, deletes the unwanted ones and the user
	 * removed ([PreviewPrograms.COLUMN_BROWSABLE] 0) ones to [readd], inserts the rest. Returns the insert op indices by key.
	 */
	private fun ArrayList<ContentProviderOperation>.match(
		uri: Uri,
		rows: List<ContentValues>?,
		want: Map<String, ContentValues>,
		readd: (row: ContentValues, want: ContentValues) -> Boolean = { _, _ -> false },
		insert: ContentProviderOperation.Builder.() -> ContentProviderOperation.Builder = { this }
	): Map<String, Int> {
		val left = LinkedHashMap(want)
		// The provider may keep null for 0 or "", and vice versa.
		val at = { c: ContentValues, k: String -> c.getAsString(k)?.takeUnless { it.isEmpty() || it == "0" } }
		rows?.forEach { r ->
			val key = r.getAsString(KEY)
			val v = left.remove(key)
			val u = ContentUris.withAppendedId(uri, r.getAsLong(BaseColumns._ID))
			when {
				v == null -> {
					add(ContentProviderOperation.newDelete(u).build())
				}

				r.getAsInteger(PreviewPrograms.COLUMN_BROWSABLE) == 0 -> {
					if (readd(r, v)) {
						add(ContentProviderOperation.newDelete(u).build())
						left[key] = v
					}
				}

				v.keySet().any { at(v, it) != at(r, it) } -> {
					add(ContentProviderOperation.newUpdate(u).withValues(v).build())
				}
			}
		}
		return left.mapValues { (_, v) ->
			size.also {
				add(
					ContentProviderOperation
						.newInsert(uri)
						.withValues(v)
						.insert()
						.build()
				)
			}
		}
	}

	/** Own rows of [uri] with the columns of [want] and [extra]. */
	private fun ContentResolver.rows(
		uri: Uri,
		want: Collection<ContentValues>,
		vararg extra: String
	): List<ContentValues> =
		query(uri, want.flatMapTo(hashSetOf(BaseColumns._ID, KEY, *extra)) { it.keySet() }.toTypedArray(), null, null, null)
			?.use { c ->
				buildList { while (c.moveToNext()) add(ContentValues().also { DatabaseUtils.cursorRowToContentValues(c, it) }) }
			}.orEmpty()

	private const val KEY = Channels.COLUMN_INTERNAL_PROVIDER_ID
	private const val RECENT = "recent"
	private const val MIN_WATCHED_MS = 120_000L
	private const val MIN_WATCHED = 0.03
	private const val MAX_WATCHED = 0.95
	private const val KEEP_STALE_MS = 120_000L
	private const val JOB_ID = 1
	private const val REFRESH_PERIOD_MS = 6 * 3_600_000L
	private val SYNC_DELAY = 3.seconds
	private val SYNC_INTERVAL = 30.seconds
}

/** The system asks to publish the channels, e.g. after the install. */
class TvInit : BroadcastReceiver() {
	override fun onReceive(context: Context, intent: Intent) {
		if (intent.action != TvContract.ACTION_INITIALIZE_PROGRAMS || !AndroidPlatform.isTv) return
		val home =
			AndroidApp
				.get()
				.config.addons.home
		val pending = goAsync()
		TvHome.scope.launch {
			withTimeoutOrNull(10.seconds) { TvHome.sync(home.first(List<HomeChannel>::isNotEmpty)) }
			pending.finish()
		}
	}
}

/** Periodic refresh of the addon rows. */
class HomeRefreshJob : JobService() {
	private var job: Job? = null

	override fun onStartJob(params: JobParameters): Boolean {
		val addons = AndroidApp.get().config.addons
		job =
			TvHome.scope.launch {
				TvHome.refresh(addons)
				jobFinished(params, false)
			}
		return true
	}

	override fun onStopJob(params: JobParameters): Boolean {
		job?.cancel()
		return false
	}
}
