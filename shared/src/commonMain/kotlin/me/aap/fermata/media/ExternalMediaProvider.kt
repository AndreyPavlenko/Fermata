package me.aap.fermata.media

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import me.aap.fermata.core.fs.Vfs
import me.aap.fermata.core.service.MediaMeta
import me.aap.fermata.core.service.MetadataRetriever
import me.aap.fermata.core.service.Services

/** A file or URL passed to the app: `ext://<uri>`. Nothing is persisted. */
class ExternalMedia(val uri: String) : Playable {
	override val name get() = uri.trimEnd('/').substringAfterLast('/').substringBefore('?')
	override val parent: Browsable get() = ExternalMediaProvider
	override val id get() = ExternalMediaProvider.id + uri

	override suspend fun url() = if ("://" in uri) uri else "file://$uri"
}

object ExternalMediaProvider : MediaProvider {
	override val scheme = "ext"
	override val name = "External"
	override val persistent get() = false

	override suspend fun children(): List<Media> = emptyList()

	override suspend fun get(id: String) = ExternalMedia(id.removePrefix(this.id))

	override suspend fun meta(m: Media): MediaMeta? = (m as? ExternalMedia)?.let {
		val path = it.uri.removePrefix("file://")
		if ("://" in path) {
			MediaMeta(it.name, null, null, 0L, null, true, it.uri)
		} else {
			fileMeta(path)
		}
	}
}

/** artist · album · duration, blank parts skipped; multi-value tags (`a;b`) shown as `a, b`. */
fun mediaSubtitle(artist: String?, album: String?, durationMs: Long) = (
	listOfNotNull(artist, album).map {
		it
			.split(';')
			.map(String::trim)
			.filter(String::isNotEmpty)
			.joinToString(", ")
	} +
		(if (durationMs > 0L) formatDuration(durationMs) else "")
	).filter(String::isNotEmpty).joinToString(" · ")

/** Subtitle: [mediaSubtitle]. */
suspend fun fileMeta(location: String, folderCover: ByteArray? = null): MediaMeta {
	val retriever = Services.get(MetadataRetriever)?.takeUnless { it === MetadataRetriever.None }
	val m =
		if (retriever == null) {
			null
		} else {
			try {
				withContext(Dispatchers.IO) { retriever.meta(location) }
			} catch (e: CancellationException) {
				throw e
			} catch (_: Exception) {
				null
			}
		}
	val name = Vfs.of(location).displayName(location)
	val subtitle = mediaSubtitle(m?.artist, m?.album, m?.durationMs ?: 0L)
	val video = m?.isVideo ?: (mediaKind(name) == MediaKind.Video)
	val cover =
		m?.cover ?: if (video && retriever != null) {
			try {
				withContext(Dispatchers.IO) { retriever.screenshot(location) }
			} catch (e: CancellationException) {
				throw e
			} catch (_: Exception) {
				null
			}
		} else {
			null
		}
	return MediaMeta(
		m?.title?.takeIf(String::isNotBlank) ?: name,
		m?.artist,
		m?.album,
		m?.durationMs ?: 0L,
		cover ?: folderCover,
		video,
		subtitle
	)
}
