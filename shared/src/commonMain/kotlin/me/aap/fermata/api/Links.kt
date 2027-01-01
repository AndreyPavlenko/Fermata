package me.aap.fermata.api

import io.ktor.http.encodeURLParameter

/** The deep links opened by [AppControl.openLink]. */
const val LINK_SCHEME = "fermata"

fun mediaLink(id: String, positionMs: Long? = null): String =
	"$LINK_SCHEME://media?id=${id.encodeURLParameter()}" + positionMs?.let { "&pos=$it" }.orEmpty()

/** Opens the search addon with [query] executed. */
fun searchLink(query: String): String = "$LINK_SCHEME://search?q=${query.encodeURLParameter()}"

fun addonLink(addon: String, url: String): String =
	"$LINK_SCHEME://addon/${addon.encodeURLParameter()}?url=${url.encodeURLParameter()}"
