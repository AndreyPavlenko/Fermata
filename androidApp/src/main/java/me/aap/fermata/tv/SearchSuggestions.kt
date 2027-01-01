package me.aap.fermata.tv

import android.app.SearchManager
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Looper
import android.provider.BaseColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.aap.fermata.AndroidApp
import me.aap.fermata.api.mediaLink
import me.aap.fermata.core.util.Log
import me.aap.fermata.media.MediaKind
import me.aap.fermata.media.MediaLib
import me.aap.fermata.media.Playable
import me.aap.fermata.media.mediaKind

/** The system / Android TV global search suggestions: the hits of all the search providers, opened by [mediaLink]. */
class SearchSuggestions : ContentProvider() {
	override fun onCreate() = true

	override fun query(
		uri: Uri,
		projection: Array<out String>?,
		selection: String?,
		selectionArgs: Array<out String>?,
		sortOrder: String?
	): Cursor {
		val c = MatrixCursor(COLUMNS)
		val text = selectionArgs?.firstOrNull()?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment
		// Main thread is bound by the search below: an in-process call would deadlock.
		if (text.isNullOrBlank() || text == SearchManager.SUGGEST_URI_PATH_QUERY ||
			Looper.myLooper() == Looper.getMainLooper()
		) {
			return c
		}
		val limit =
			uri.getQueryParameter(SearchManager.SUGGEST_PARAMETER_LIMIT)?.toIntOrNull()?.coerceIn(1, MAX_LIMIT) ?: DEFAULT_LIMIT
		runCatching {
			runBlocking {
				withContext(Dispatchers.Main) {
					withTimeoutOrNull(TIMEOUT_MS) {
						AndroidApp.get().config.addons.search(text, limit).collect { m ->
							val meta = MediaLib.meta(m)
							val video = meta?.isVideo ?: (mediaKind(m.name) == MediaKind.Video)
							c.addRow(
								arrayOf<Any?>(
									c.count,
									meta?.title ?: m.name,
									meta?.subtitle ?: meta?.artist,
									ArtProvider.uri(m)?.toString(),
									mediaLink(m.id),
									if (video) "video/*" else "audio/*",
									if ((m as? Playable)?.live == true) 1 else 0,
									meta?.durationMs?.takeIf { it > 0L },
									0
								)
							)
						}
					}
				}
			}
		}.onFailure { Log.w(it) { "Search suggestions failed" } }
		return c
	}

	override fun getType(uri: Uri): String? = null

	override fun insert(uri: Uri, values: ContentValues?): Uri = throw UnsupportedOperationException()

	override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
		throw UnsupportedOperationException()

	override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
		throw UnsupportedOperationException()

	private companion object {
		const val DEFAULT_LIMIT = 10
		const val MAX_LIMIT = 50
		const val TIMEOUT_MS = 5_000L

		val COLUMNS =
			arrayOf(
				BaseColumns._ID,
				SearchManager.SUGGEST_COLUMN_TEXT_1,
				SearchManager.SUGGEST_COLUMN_TEXT_2,
				SearchManager.SUGGEST_COLUMN_RESULT_CARD_IMAGE,
				SearchManager.SUGGEST_COLUMN_INTENT_DATA,
				SearchManager.SUGGEST_COLUMN_CONTENT_TYPE,
				SearchManager.SUGGEST_COLUMN_IS_LIVE,
				SearchManager.SUGGEST_COLUMN_DURATION,
				SearchManager.SUGGEST_COLUMN_PRODUCTION_YEAR
			)
	}
}
