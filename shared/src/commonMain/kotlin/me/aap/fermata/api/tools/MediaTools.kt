package me.aap.fermata.api.tools

import kotlinx.serialization.Serializable
import me.aap.fermata.api.ApiException
import me.aap.fermata.api.AppControl
import me.aap.fermata.api.Doc
import me.aap.fermata.api.Tool
import me.aap.fermata.api.notFound
import me.aap.fermata.api.tool
import me.aap.fermata.media.Browsable
import me.aap.fermata.media.Media
import me.aap.fermata.media.MediaLib
import me.aap.fermata.media.Playable
import me.aap.fermata.media.playlist.Playlist
import me.aap.fermata.media.playlist.PlaylistItem
import me.aap.fermata.media.playlist.PlaylistProvider

private val urlRegex = Regex("""^[a-zA-Z][a-zA-Z0-9+.-]*://\S+$""")

fun mediaTools(control: AppControl): List<Tool<*, *>> = listOf(
	tool<Unit, List<MediaInfo>>("media_roots", "List the top-level media sources.", readOnly = true) {
		MediaLib.list().map(::info)
	},
	tool<MediaListArgs, MediaList>("media_list", "List one page of the children of a folder.", readOnly = true) { a ->
		if (a.offset < 0 || a.limit !in 1..200) badArgs("offset must be >= 0, limit must be 1..200")
		val children = (mediaOf(a.id) as? Browsable ?: badArgs("Not a folder: ${a.id}")).children()
		MediaList(children.drop(a.offset).take(a.limit).map(::info), children.size)
	},
	tool<MediaIdArgs, MediaDetails>(
		"media_info",
		"Get the metadata and the saved position of a media.",
		readOnly = true
	) { a ->
		val m = mediaOf(a.id)
		val meta = MediaLib.meta(m)
		MediaDetails(
			info(m),
			meta?.title,
			meta?.artist,
			meta?.album,
			meta?.durationMs,
			meta?.isVideo,
			(m as? Playable)?.let { MediaLib.position(it) }
		)
	},
	tool<MediaPlayArgs, Unit>("media_play", "Show a media in its list and play it, optionally from a position.") { a ->
		val m = mediaOf(a.id)
		val pos = a.positionMs
		if (pos != null && (pos < 0 || m !is Playable)) badArgs("positionMs must be >= 0 and only for playable media")
		if (!control.show(m)) notFound(a.id)
		if (m is Playable) control.playback.play(m, pos)
	},
	tool<MediaUrlArgs, Unit>("media_play_url", "Play a media from a URL with a scheme, such as https://.") { a ->
		if (!urlRegex.matches(a.url)) badArgs("url must have a scheme, e.g. https://...")
		control.playUrl(a.url)
	},
	tool<Unit, MediaInfo?>("media_last_played", "Get the media played last.", readOnly = true) {
		MediaLib.last?.let { MediaLib.get(it) }?.let(::info)
	},
	tool<PlaylistAddArgs, Unit>(
		"playlist_add",
		"Add media or folders to a playlist, creating the playlist if missing."
	) { a ->
		if (a.playlist.isBlank()) badArgs("playlist name must not be blank")
		val found = a.ids.associateWith { MediaLib.get(it) }
		val unknown = found.filterValues { it == null }.keys
		if (unknown.isNotEmpty()) notFound(unknown.joinToString())
		PlaylistProvider.add(a.playlist, found.values.filterNotNull())
	},
	tool<MediaIdArgs, Unit>("playlist_remove", "Remove a playlist or an item from a playlist.", confirm = true) { a ->
		val m = mediaOf(a.id)
		if (m !is Playlist && m !is PlaylistItem) badArgs("Not a playlist or playlist item: ${a.id}")
		PlaylistProvider.remove(m)
	}
)

private suspend fun mediaOf(id: String): Media = MediaLib.get(id) ?: notFound(id)

private fun badArgs(msg: String): Nothing = throw ApiException(ApiException.Code.BadArgs, msg)

private fun info(m: Media) = MediaInfo(
	m.id,
	m.name,
	if (m is Browsable) ItemType.folder else ItemType.item,
	(m as? Playable)?.live
)

@Suppress("ktlint:standard:enum-entry-name-case")
private enum class ItemType { folder, item }

@Serializable
private class MediaInfo(
	@Doc("Media id, pass it to the other media tools")
	val id: String,
	@Doc("Display name")
	val name: String,
	@Doc("folder: can be listed; item: can be played")
	val type: ItemType,
	@Doc("True for a live stream")
	val live: Boolean? = null
)

@Serializable
private class MediaList(
	@Doc("Children of the requested page")
	val items: List<MediaInfo>,
	@Doc("Total number of children")
	val total: Int
)

@Serializable
private class MediaDetails(
	@Doc("The media")
	val media: MediaInfo,
	@Doc("Title from metadata")
	val title: String?,
	@Doc("Artist from metadata")
	val artist: String?,
	@Doc("Album from metadata")
	val album: String?,
	@Doc("Duration in milliseconds")
	val durationMs: Long?,
	@Doc("True if the media has video")
	val isVideo: Boolean?,
	@Doc("Saved playback position in milliseconds, playable media only")
	val positionMs: Long?
)

@Serializable
private class MediaIdArgs(
	@Doc("Media id")
	val id: String
)

@Serializable
private class MediaListArgs(
	@Doc("Folder id")
	val id: String,
	@Doc("Index of the first child, default 0")
	val offset: Int = 0,
	@Doc("Number of children, 1 to 200, default 50")
	val limit: Int = 50
)

@Serializable
private class MediaPlayArgs(
	@Doc("Media id")
	val id: String,
	@Doc("Start position in milliseconds, playable media only")
	val positionMs: Long? = null
)

@Serializable
private class MediaUrlArgs(
	@Doc("Absolute URL with a scheme")
	val url: String
)

@Serializable
private class PlaylistAddArgs(
	@Doc("Playlist name")
	val playlist: String,
	@Doc("Media or folder ids to add, folders are added recursively")
	val ids: List<String>
)
