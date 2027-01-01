package me.aap.fermata.tv

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.aap.fermata.AndroidApp
import me.aap.fermata.media.Media
import me.aap.fermata.media.MediaLib

/** Serves the cached covers published to the system UI (TV home, search), read-only. Exported: [openFile] validates the name. */
class ArtProvider : ContentProvider() {
	override fun onCreate() = true

	override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
		val name =
			uri.pathSegments.singleOrNull()?.takeIf { mode == "r" && NAME.matches(it) }
				?: throw FileNotFoundException(uri.toString())
		val f = File(dir(context!!), name).apply { setLastModified(System.currentTimeMillis()) }
		return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
	}

	override fun getType(uri: Uri): String? = null

	override fun query(
		uri: Uri,
		projection: Array<out String>?,
		selection: String?,
		selectionArgs: Array<out String>?,
		sortOrder: String?
	) = null

	override fun insert(uri: Uri, values: ContentValues?) = null

	override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0

	override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0

	companion object {
		private val NAME = Regex("[0-9a-f]{64}")
		private const val MAX_SIZE = 16L shl 20

		private fun dir(ctx: Context) = File(ctx.cacheDir, "art")

		/** The https cover url as is, else the cover bytes cached and served by this provider; null if the media has none. */
		suspend fun uri(m: Media): Uri? {
			val meta = withContext(Dispatchers.Main.immediate) { MediaLib.meta(m) } ?: return null
			meta.coverUrl?.takeIf { it.startsWith("https://") }?.let { return Uri.parse(it) }
			val bytes = meta.cover ?: return null
			val ctx = AndroidApp.get()
			val name = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
			withContext(Dispatchers.IO) {
				synchronized(NAME) {
					val dir = dir(ctx)
					val f = File(dir, name)
					// Fails if missing; else the touch keeps it in the LRU.
					if (!f.setLastModified(System.currentTimeMillis())) {
						dir.mkdirs()
						// Renamed, so a reader never sees a partial file.
						File(dir, "tmp").apply { writeBytes(bytes) }.renameTo(f)
						var size = 0L
						dir.listFiles()?.sortedByDescending(File::lastModified)?.forEach {
							size += it.length()
							if (size > MAX_SIZE) it.delete()
						}
					}
				}
			}
			return Uri
				.Builder()
				.scheme(ContentResolver.SCHEME_CONTENT)
				.authority("${ctx.packageName}.art")
				.appendPath(name)
				.build()
		}
	}
}
