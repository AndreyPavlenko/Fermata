package me.aap.fermata.core.service

import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.service_metadata

/** The current EPG program of a live media, epoch ms. */
class MediaProgram(val start: Long, val end: Long, val title: String)

/** [subtitle] is a ready to display line, [expires] is the epoch ms when the meta must be reloaded. */
class MediaMeta(
	val title: String?,
	val artist: String?,
	val album: String?,
	val durationMs: Long,
	val cover: ByteArray?,
	val isVideo: Boolean,
	val subtitle: String? = null,
	val expires: Long = Long.MAX_VALUE,
	/** Remote (http) artwork URL of [cover], if known. */
	val coverUrl: String? = null,
	val program: MediaProgram? = null,
	val hasEpg: Boolean = false
)

/** Blocking work must honor coroutine cancellation. Images are encoded (JPEG/PNG) bytes, cache-friendly. */
interface MetadataRetriever {
	suspend fun meta(path: String): MediaMeta?

	suspend fun screenshot(path: String): ByteArray?

	companion object Type : ServiceType<MetadataRetriever>("metadata", Res.string.service_metadata)

	object None : MetadataRetriever {
		override suspend fun meta(path: String): MediaMeta? = null

		override suspend fun screenshot(path: String): ByteArray? = null
	}
}
