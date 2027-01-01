package me.aap.fermata.addons.web

import io.ktor.http.decodeURLPart
import me.aap.fermata.addons.web.data.WebAddonFiles
import me.aap.fermata.addons.web.data.WebAddonManifest
import me.aap.fermata.addons.web.data.isSafePath
import me.aap.fermata.core.util.Log
import me.aap.fermata.web.WebResource
import me.aap.fermata.web.WebSession

/** The local origin of the addon [id]: its app and background pages. */
fun addonOrigin(id: String): String = "https://$id.addon"

/** Serves `https://<id>.addon/` from the addon [files] as a [WebSession.localHandler]; the background page is [BACKGROUND_PAGE]. */
internal class WebAddonLocalServer(private val m: WebAddonManifest, private val files: WebAddonFiles) {
	val origin = addonOrigin(m.id)

	/** Any URL of [origin] gets a response, so none reaches the network; null for other URLs. Blocks the engine thread. */
	fun serve(url: String): WebResource? {
		val rest = url.removePrefix(origin).takeIf { it != url && (it.isEmpty() || it[0] == '/') } ?: return null
		val path =
			rest.substringBefore('#').substringBefore('?').removePrefix("/").let {
				runCatching { it.decodeURLPart() }.getOrNull()
			}
		if (path == BACKGROUND_PAGE) return ok("text/html", background)
		val file = path?.ifEmpty { m.app?.entry }?.takeIf(::isSafePath) ?: return NOT_FOUND
		return try {
			ok(mimeTypes[file.substringAfterLast('.', "").lowercase()] ?: "application/octet-stream", files.readBlocking(file))
		} catch (e: Exception) {
			Log.d(e) { "${m.id}: no $file" }
			NOT_FOUND
		}
	}

	// Classic scripts run in order; `.mjs` ones as modules.
	private val background =
		m.background
			.joinToString("", "<!DOCTYPE html><html><head><meta charset=\"utf-8\">", "</head><body></body></html>") {
				"<script${if (it.endsWith(".mjs")) " type=\"module\"" else ""} src=\"/$it\"></script>"
			}.encodeToByteArray()

	companion object {
		const val BACKGROUND_PAGE = "__bg.html"

		/** `connect-src 'self'` leaves the network to `fermata.fetch`, which checks the hosts; `form-action` keeps posts on the origin. */
		const val CSP =
			"default-src 'self'; script-src 'self' 'wasm-unsafe-eval'; style-src 'self' 'unsafe-inline'; " +
				"img-src 'self' https: http: data: blob:; media-src 'self' https: http: blob:; " +
				"connect-src 'self'; form-action 'self'; base-uri 'none'; frame-ancestors 'none'"
		val HEADERS =
			mapOf(
				"Content-Security-Policy" to CSP,
				"X-Content-Type-Options" to "nosniff",
				"Cache-Control" to "no-store"
			)
		private val NOT_FOUND = WebResource(404, "text/plain", HEADERS, ByteArray(0))

		private fun ok(mime: String, body: ByteArray) = WebResource(200, mime, HEADERS, body)

		private val mimeTypes =
			mapOf(
				"html" to "text/html",
				"htm" to "text/html",
				"js" to "text/javascript",
				"mjs" to "text/javascript",
				"css" to "text/css",
				"json" to "application/json",
				"txt" to "text/plain",
				"xml" to "application/xml",
				"vtt" to "text/vtt",
				"svg" to "image/svg+xml",
				"png" to "image/png",
				"jpg" to "image/jpeg",
				"jpeg" to "image/jpeg",
				"gif" to "image/gif",
				"webp" to "image/webp",
				"avif" to "image/avif",
				"ico" to "image/x-icon",
				"woff" to "font/woff",
				"woff2" to "font/woff2",
				"ttf" to "font/ttf",
				"otf" to "font/otf",
				"wasm" to "application/wasm",
				"mp3" to "audio/mpeg",
				"ogg" to "audio/ogg",
				"mp4" to "video/mp4",
				"webm" to "video/webm"
			)
	}
}
