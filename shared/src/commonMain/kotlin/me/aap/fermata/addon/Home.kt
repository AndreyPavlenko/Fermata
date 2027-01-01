package me.aap.fermata.addon

import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.home_recent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import me.aap.fermata.api.mediaLink
import me.aap.fermata.media.MediaKind
import me.aap.fermata.media.MediaLib
import me.aap.fermata.media.Playable
import me.aap.fermata.media.mediaKind
import org.jetbrains.compose.resources.getString

/** A row contributed to the system home screen (an Android TV channel). */
class HomeChannel(val id: String, val title: String, val items: List<HomeItem>)

class HomeItem(
	/** Unique within the channel, stable across updates. */
	val id: String,
	val title: String,
	/** See [mediaLink], [me.aap.fermata.api.addonLink]. */
	val link: String,
	val description: String? = null,
	/** An https URL; null: the platform uses the cover of the linked media. */
	val poster: String? = null,
	val durationMs: Long = 0,
	val positionMs: Long = 0,
	val live: Boolean = false,
	val video: Boolean = true,
	/** Last engagement, epoch ms; 0 = unknown. */
	val time: Long = 0
)

/** The core row of [MediaLib.recent], each media resolved once; called on the main thread, as it loads the prefs. */
internal fun recentHome(): Flow<List<HomeChannel>> {
	val source = MediaLib.recent
	return flow {
		val title = getString(Res.string.home_recent)
		val resolved = HashMap<String, HomeItem>()
		source.collect { recent ->
			resolved.keys.retainAll(recent.mapTo(HashSet()) { it.id })
			val items =
				recent.mapNotNull { r ->
					val i =
						resolved[r.id] ?: MediaLib.get(r.id)?.let { m ->
							val meta = MediaLib.meta(m)
							HomeItem(
								r.id,
								meta?.title ?: m.name,
								mediaLink(r.id),
								meta?.subtitle,
								meta?.coverUrl?.takeIf { it.startsWith("https://") },
								live = (m as? Playable)?.live == true,
								video = meta?.isVideo ?: (mediaKind(m.name) == MediaKind.Video)
							).also { resolved[r.id] = it }
						} ?: return@mapNotNull null
					HomeItem(i.id, i.title, i.link, i.description, i.poster, r.durationMs, r.positionMs, i.live, i.video, r.time)
				}
			emit(listOf(HomeChannel(RECENT, title, items)))
		}
	}
}

private const val RECENT = "recent"
