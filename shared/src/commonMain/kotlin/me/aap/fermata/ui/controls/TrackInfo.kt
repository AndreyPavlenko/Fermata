package me.aap.fermata.ui.controls

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.unit.dp
import me.aap.fermata.media.Media
import me.aap.fermata.ui.component.rememberCover
import me.aap.fermata.ui.component.rememberMeta

@Immutable
class TrackInfo(val title: String, val subtitle: String?, val cover: ImageBitmap?)

/** The meta subtitle, else `artist · album`, else the parent name. */
@Composable
fun trackInfo(media: Media): TrackInfo {
	val meta = rememberMeta(media)
	// Shared by every panel: sized for the largest, the stacked audio cover (AudioLayout: 480 dp panel - 48 dp).
	val cover = rememberCover(media.id, meta?.cover, 432.dp)
	return remember(media, meta, cover) {
		TrackInfo(
			meta?.title?.takeIf { it.isNotBlank() } ?: media.title,
			meta?.subtitle?.takeIf { it.isNotBlank() } ?: listOfNotNull(meta?.artist, meta?.album)
				.filter { it.isNotBlank() }
				.joinToString(" · ")
				.ifEmpty { media.parent?.name },
			cover
		)
	}
}
