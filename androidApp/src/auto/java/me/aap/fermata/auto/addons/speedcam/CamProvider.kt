package me.aap.fermata.auto.addons.speedcam

import android.location.Location
import android.os.SystemClock
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.aap.fermata.BuildConfig
import me.aap.fermata.addon.AddonContext
import me.aap.fermata.core.model.writeAtomically
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.util.Log

/** A camera source. Main thread only, unless noted. */
abstract class CamProvider(val source: CamSource, protected val ctx: AddonContext) {
	sealed interface State {
		/** Nothing to load: disabled, not configured, no file, no fix yet. */
		data object Idle : State

		data object Loading : State

		/** [time]: of the import or download, epoch ms. */
		data class Ready(val count: Int, val time: Long) : State

		data class Error(val message: String) : State
	}

	private val _state = MutableStateFlow<State>(State.Idle)
	val state: StateFlow<State> = _state.asStateFlow()
	private val _db = MutableStateFlow<CamDb?>(null)
	val db: StateFlow<CamDb?> = _db.asStateFlow()
	var enabled = false
		private set

	/** The running load, cancelled when disabled. */
	protected var job: Job? = null

	@get:StringRes
	abstract val title: Int

	/** On each location fix, only while enabled. */
	open fun update(l: Location) {}

	/** Enabled / disabled by the user; off cancels the running load and drops the data. */
	open fun enable(on: Boolean) {
		enabled = on
		job?.cancel()
		set(null)
	}

	/** Provider specific settings, shown while enabled. [run] executes a long op with the page's busy/error indication. */
	@Composable
	open fun Settings(busy: Boolean, run: (suspend () -> Unit) -> Unit) {
	}

	protected fun set(s: State) {
		_state.value = s
	}

	/** Also sets the [state]: [State.Ready], or [State.Idle] without data. */
	protected fun set(db: CamDb?) {
		_db.value = db
		_state.value = db?.let { State.Ready(it.size, it.time) } ?: State.Idle
	}
}

/**
 * Loads the cameras in [RADIUS] around the location; reloads when closer than [MARGIN] to the border of the loaded circle
 * or older than [AGE]; retries after [RETRY], doubled per consecutive failure up to [MAX_RETRY] (old data kept, state Error
 * only if there is no data). The last circle is cached in a file, loaded on enable.
 */
abstract class AreaCamProvider(source: CamSource, ctx: AddonContext) : CamProvider(source, ctx) {
	/** Orders the cache reads, writes and deletes. */
	private val lock = Mutex()
	private val fs = getPlatform().fileSystem
	private val file = getPlatform().configDirPath / "addons" / "speedcam-${source.name.lowercase()}.db"
	private var centre: Location? = null
	private var retry = 0L
	private var backoff = RETRY

	/** False: nothing to load, e.g. no API key; checked on each fix, the subclass drops its data when it turns false. */
	protected open val ready get() = true

	/** Cameras within [radius] metres of the point. Called on Dispatchers.IO; throws on failure. */
	protected abstract suspend fun load(lat: Double, lon: Double, radius: Int): CamDb

	override fun update(l: Location) {
		if (!ready || job?.isActive == true || SystemClock.elapsedRealtime() < retry) return
		// A clock set back makes the age negative: stale too.
		if (centre?.let {
				l.distanceTo(it) <= RADIUS - MARGIN &&
					System.currentTimeMillis() - (db.value?.time ?: 0L) in 0L..AGE
			} ==
			true
		) {
			return
		}
		// A retry keeps the error shown.
		if (db.value == null && retry == 0L) set(State.Loading)
		job =
			ctx.launch(Dispatchers.Main) {
				try {
					val d = withContext(Dispatchers.IO) { load(l.latitude, l.longitude, RADIUS) }
					set(d)
					centre = l
					retry = 0
					backoff = RETRY
					// Under the lock and not if cancelled: a reload deletes the file after this write, never before.
					lock.withLock {
						withContext(Dispatchers.IO) {
							try {
								fs.createDirectories(file.parent!!)
								writeAtomically(file) {
									it.writeLong(l.latitude.toRawBits()).writeLong(l.longitude.toRawBits())
									d.write(it)
								}
							} catch (e: Exception) {
								Log.e(e) { "Failed to cache speed cameras from $source" }
							}
						}
					}
				} catch (e: Exception) {
					if (e is CancellationException) throw e
					Log.e(e) { "Failed to load speed cameras from $source" }
					retry = SystemClock.elapsedRealtime() + backoff
					backoff = minOf(backoff * 2, MAX_RETRY)
					if (db.value == null) set(State.Error(e.message ?: e.toString()))
				}
			}
	}

	/** On: publishes the cache, if [ready]; [update] waits for it, the job being active. */
	override fun enable(on: Boolean) {
		super.enable(on)
		reset()
		if (!on || !ready) return
		job =
			ctx.launch(Dispatchers.Main) {
				lock
					.withLock {
						withContext(Dispatchers.IO) {
							try {
								fs.run {
									if (exists(file)) {
										read(file) {
											val c = Location(source.name)
											c.latitude = Double.fromBits(readLong())
											c.longitude = Double.fromBits(readLong())
											c to CamDb.read(this)
										}
									} else {
										null
									}
								}
							} catch (e: Exception) {
								Log.e(e) { "Failed to read the speed camera cache of $source" }
								null
							}
						}
					}?.let { (c, d) ->
						set(d)
						centre = c
					}
			}
	}

	/** Drops the loaded circle, the retry delay and the cache: reloaded on the next fix. */
	fun reload() {
		reset()
		// Undispatched: queued on the lock now, before any later cache read.
		ctx.launch(Dispatchers.Main, CoroutineStart.UNDISPATCHED) {
			lock.withLock {
				withContext(Dispatchers.IO) {
					try {
						fs.delete(file)
					} catch (e: IOException) {
						Log.e(e) { "Failed to delete the speed camera cache of $source" }
					}
				}
			}
		}
	}

	private fun reset() {
		job?.cancel()
		centre = null
		retry = 0
		backoff = RETRY
	}

	companion object {
		const val RADIUS = 100_000
		const val MARGIN = 20_000
		const val RETRY = 30_000L
		const val MAX_RETRY = 15L * 60 * 1000
		const val AGE = 24L * 3600 * 1000
	}
}

/**
 * Blocking; call on Dispatchers.IO. GET, or POST of [body] as application/x-www-form-urlencoded.
 * Throws IOException on a non-200 status; never puts [url] in the message (it may hold a key).
 */
internal fun <T> http(url: String, body: String? = null, block: (InputStream) -> T): T {
	val c = URL(url).openConnection() as HttpURLConnection
	try {
		c.connectTimeout = 15_000
		c.readTimeout = 60_000
		c.setRequestProperty("User-Agent", "${BuildConfig.APP_NAME}/${BuildConfig.VERSION}")
		if (body != null) {
			c.doOutput = true
			c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
			c.outputStream.use { it.write(body.toByteArray()) }
		}
		if (c.responseCode != HttpURLConnection.HTTP_OK) throw IOException("HTTP ${c.responseCode}")
		return c.inputStream.use(block)
	} finally {
		c.disconnect()
	}
}
