package me.aap.fermata.media

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import me.aap.fermata.core.service.MediaMeta
import me.aap.fermata.core.service.MetadataRetriever
import me.aap.fermata.core.util.Log
import me.aap.fermata.player.GstPlayer
import me.aap.fermata.player.PlaybackSource
import me.aap.fermata.player.toNativeUri

/** Native calls poll Thread.isInterrupted, so runInterruptible cancellation aborts them. */
class GstMetadataRetriever(private val source: (String) -> PlaybackSource? = { null }) : MetadataRetriever {
	private val metaLimit = Semaphore(2)
	private val shotLimit = Semaphore(1)

	init {
		GstPlayer.preload()
	}

	override suspend fun meta(path: String): MediaMeta? = metaLimit.withPermit {
		call(path, null, ::nativeMeta)?.let { a ->
			val nums = a[3] as LongArray

			fun str(i: Int) = (a[i] as ByteArray?)?.decodeToString()
			MediaMeta(str(0), str(1), str(2), nums[0], a[4] as ByteArray?, nums[1] > 0)
		}
	}

	// Null = HW decoder failed, retry software-only; empty = final failure.
	override suspend fun screenshot(path: String): ByteArray? = shotLimit.withPermit {
		(
			call(path, "Screenshot") { nativeScreenshot(it, true) }
				?: call(path, "Screenshot (SW)") { nativeScreenshot(it, false) }
			)?.takeIf { it.isNotEmpty() }
	}

	/** Container format tag and the caps of every stream (see [me.aap.fermata.cast.CastFormat]). */
	suspend fun probe(path: String): List<String>? = metaLimit.withPermit { call(path, "Probe", ::nativeProbe)?.toList() }

	private suspend fun <T> call(path: String, operation: String?, native: (String) -> T?): T? =
		runInterruptible(Dispatchers.IO) {
			try {
				source(path).use { native(it?.uri ?: path.toNativeUri()) }
			} catch (e: Exception) {
				if (e is InterruptedException) throw e
				Log.w(e) { if (operation == null) path else "$operation failed for $path" }
				null
			}
		}

	private external fun nativeMeta(uri: String): Array<Any?>?

	private external fun nativeProbe(uri: String): Array<String>?

	private external fun nativeScreenshot(uri: String, hw: Boolean): ByteArray?
}
