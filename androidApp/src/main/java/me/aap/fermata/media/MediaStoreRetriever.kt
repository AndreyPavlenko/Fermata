package me.aap.fermata.media

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.CancellationSignal
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns
import android.util.Size
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import me.aap.fermata.core.service.MediaMeta
import me.aap.fermata.core.service.MetadataRetriever
import me.aap.fermata.core.util.Log
import me.aap.fermata.fs.SafFileSystem
import okio.Path.Companion.toPath

/** MediaStore lookup for indexed files, [gst] otherwise. */
class MediaStoreRetriever(private val ctx: Context, private val fs: SafFileSystem, private val gst: MetadataRetriever) :
	MetadataRetriever {
	override suspend fun meta(path: String): MediaMeta? = cancellable { query(path, it) } ?: gst.meta(path)

	override suspend fun screenshot(path: String): ByteArray? = try {
		gst.screenshot(path) ?: run {
			Log.w { "GStreamer screenshot failed for $path: returned no frame" }
			null
		}
	} catch (e: CancellationException) {
		throw e
	} catch (e: Exception) {
		Log.w(e) { "GStreamer screenshot failed for $path" }
		null
	}

	private fun query(path: String, signal: CancellationSignal): MediaMeta? {
		val document = fs.documentUri(path.toPath()) ?: return null
		val media = MediaStore.getMediaUri(ctx, document) ?: return null
		val resolver = ctx.contentResolver
		return resolver
			.query(
				media,
				arrayOf(
					MediaColumns.TITLE,
					MediaStore.Audio.AudioColumns.ARTIST,
					MediaStore.Audio.AudioColumns.ALBUM,
					MediaColumns.DURATION,
					MediaColumns.MIME_TYPE
				),
				null,
				null,
				null,
				signal
			)?.use { c ->
				if (!c.moveToFirst()) return null

				fun str(i: Int) = c.getString(i)?.takeUnless { it == MediaStore.UNKNOWN_STRING }
				val isVideo = str(4)?.startsWith("video/") == true
				MediaMeta(str(0), str(1), str(2), c.getLong(3), if (isVideo) null else resolver.thumbnail(media, signal), isVideo)
			}
	}
}

/** Runs [block] on IO, cancelling its signal with the coroutine; null if it fails. Cancellation throws, as usual. */
internal suspend fun <T> cancellable(block: (CancellationSignal) -> T?): T? = coroutineScope {
	val signal = CancellationSignal()
	val cancel =
		launch {
			try {
				awaitCancellation()
			} finally {
				signal.cancel()
			}
		}
	try {
		runInterruptible(Dispatchers.IO) {
			try {
				block(signal)
			} catch (e: Exception) {
				if (e is InterruptedException) throw e
				null
			}
		}
	} finally {
		cancel.cancel()
	}
}

/** JPEG bytes, null if there is no thumbnail. */
internal fun ContentResolver.thumbnail(uri: Uri, signal: CancellationSignal): ByteArray? =
	runCatching { loadThumbnail(uri, Size(256, 256), signal) }.getOrNull()?.let { bmp ->
		ByteArrayOutputStream()
			.also {
				bmp.compress(Bitmap.CompressFormat.JPEG, 85, it)
				bmp.recycle()
			}.toByteArray()
	}
