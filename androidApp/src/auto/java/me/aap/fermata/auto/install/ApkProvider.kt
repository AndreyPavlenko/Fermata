package me.aap.fermata.auto.install

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/** Serves the own APK (/self) and a downloaded update (/update) read-only to the package installer. */
class ApkProvider : ContentProvider() {
	override fun onCreate() = true

	override fun getType(uri: Uri) = if (uri.path == SELF || uri.path == UPDATE) APK_MIME else null

	override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
		if (ParcelFileDescriptor.parseMode(mode) != ParcelFileDescriptor.MODE_READ_ONLY) {
			throw SecurityException("Read-only: $uri")
		}
		return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY)
	}

	override fun query(
		uri: Uri,
		projection: Array<out String>?,
		selection: String?,
		selectionArgs: Array<out String>?,
		sortOrder: String?
	): Cursor {
		val f = file(uri)
		val cols =
			(projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
				.filter { it == OpenableColumns.DISPLAY_NAME || it == OpenableColumns.SIZE }
				.toTypedArray()
		return MatrixCursor(cols, 1).apply {
			addRow(cols.map { if (it == OpenableColumns.SIZE) f.length() else NAME })
		}
	}

	override fun insert(uri: Uri, values: ContentValues?): Uri = throw UnsupportedOperationException()

	override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
		throw UnsupportedOperationException()

	override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
		throw UnsupportedOperationException()

	private fun file(uri: Uri): File {
		val ctx = requireContext()
		val f =
			when (uri.path) {
				SELF -> File(ctx.applicationInfo.sourceDir)
				UPDATE -> File(ctx.cacheDir, "update/$NAME")
				else -> throw FileNotFoundException(uri.toString())
			}
		if (!f.isFile) throw FileNotFoundException(f.path)
		return f
	}

	companion object {
		const val APK_MIME = "application/vnd.android.package-archive"
		private const val NAME = "Fermata.apk"
		private const val SELF = "/self"
		private const val UPDATE = "/update"

		fun selfUri(context: Context): Uri = Uri.parse("content://${context.packageName}.apk$SELF")

		fun updateUri(context: Context): Uri = Uri.parse("content://${context.packageName}.apk$UPDATE")
	}
}
