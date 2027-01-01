package me.aap.fermata.nav

import kotlinx.serialization.Serializable
import me.aap.fermata.media.Browsable
import me.aap.fermata.media.Media
import me.aap.fermata.media.Playable

/** Browses the [Browsable] with the [id]. */
@Serializable
data class MediaRoute(val id: String) : Route

fun Media.route(): Route = if (this is Playable) PlayerRoute(id) else MediaRoute(id)

/** Navigation stack from the provider root to this media. */
fun Media.routes(): List<Route> = generateSequence(this) { it.parent }.toList().asReversed().map { it.route() }
