package me.aap.fermata.web

import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

typealias WebBinding = suspend (JsonArray) -> JsonElement

class WebBindings {
	@Volatile
	private var bindings = emptyMap<String, WebBinding>()

	@Volatile
	private var public = emptySet<String>()

	/** A [public] binding is callable from any origin and frame, even with [origins] set. */
	fun add(name: String, public: Boolean = false, binding: WebBinding) {
		bindings = bindings + (name to binding)
		if (public) this.public += name
	}

	@Volatile
	private var normalizedOrigins: List<String>? = null

	/** Origin patterns, as in [originMatches], allowed to call, from the top frame only; null allows any caller. */
	@Volatile
	var origins: List<String>? = null
		set(value) {
			field = value
			normalizedOrigins = value?.map(::normalized)
		}

	/**
	 * Handles a `__fermata.call` request from a frame of [origin] and returns its reply.
	 * Binding failures and rejected callers reject the script's Promise.
	 */
	suspend fun dispatch(request: String, origin: String? = null, mainFrame: Boolean = true): String {
		var id = 0
		val reply =
			try {
				val call = Json.parseToJsonElement(request).jsonObject
				id = call.getValue("id").jsonPrimitive.int
				val name = call.getValue("name").jsonPrimitive.content
				check(name in public || isAllowed(origin, mainFrame)) { "Forbidden origin: $origin" }
				val binding = bindings[name] ?: error("Unknown binding: $name")
				"result" to binding(call["args"]?.jsonArray ?: JsonArray(emptyList()))
			} catch (err: CancellationException) {
				throw err
			} catch (err: Exception) {
				"error" to JsonPrimitive(err.message ?: err.toString())
			}
		return buildJsonObject {
			put("id", JsonPrimitive(id))
			put(reply.first, reply.second)
		}.toString()
	}

	fun isAllowed(origin: String?, mainFrame: Boolean): Boolean {
		val allowed = normalizedOrigins ?: return true
		if (!mainFrame || origin == null) return false
		val o = normalized(origin)
		return allowed.any { matchesNormalized(it, o) }
	}
}

private val defaultPorts = mapOf("http" to ":80", "https" to ":443", "ws" to ":80", "wss" to ":443")

/** The serialized form of `location.origin`: lowercase, no trailing slash nor default port. */
private fun normalized(origin: String) =
	origin.trimEnd('/').lowercase().let { o -> defaultPorts[o.substringBefore("://")]?.let(o::removeSuffix) ?: o }

private fun matchesNormalized(p: String, o: String): Boolean {
	if (!p.contains("://*.")) return o == p
	val scheme = p.substringBefore("://*.")
	val domain = p.substringAfter("://*.")
	val host = o.removePrefix("$scheme://").takeIf { it != o } ?: return false
	return host == domain || host.endsWith(".$domain")
}

/** [pattern] is `scheme://host[:port]`, the host may start with `*.` to match the domain and its subdomains. */
fun originMatches(pattern: String, origin: String): Boolean = matchesNormalized(normalized(pattern), normalized(origin))

/** The origin of [url], e.g. `https://m.youtube.com`; null if not hierarchical. */
fun originOf(url: String): String? {
	val scheme = url.substringBefore("://", "").ifEmpty { return null }
	val host =
		url
			.substringAfter("://")
			.substringBefore('/')
			.substringBefore('?')
			.substringBefore('#')
	return "$scheme://${host.substringAfter('@')}"
}

/**
 * Script defining `__fermata.call`. [transport] is a JS expression evaluating to `send(string)`;
 * it may use `reply(string)` to deliver the results of [WebBindings.dispatch].
 */
fun bridgeScript(transport: String) =
	"""
	(() => {
		if (window.__fermata) return;
		const pending = new Map();
		let next = 0;
		const reply = s => {
			const r = JSON.parse(s), p = pending.get(r.id);
			if (!p) return;
			pending.delete(r.id);
			'error' in r ? p.reject(new Error(r.error)) : p.resolve(r.result);
		};
		const send = $transport;
		const listeners = new Map();
		window.__fermata = Object.freeze({
			call: (name, ...args) => new Promise((resolve, reject) => {
				const id = ++next;
				pending.set(id, { resolve, reject });
				send(JSON.stringify({ id, name, args }));
			}),
			/** Subscribes to host events; returns the unsubscribe function. */
			on: (event, cb) => {
				let set = listeners.get(event);
				if (!set) listeners.set(event, set = new Set());
				set.add(cb);
				return () => set.delete(cb);
			},
			_emit: (event, data) => listeners.get(event)?.forEach(cb => { try { cb(data); } catch (e) { console.error(e); } }),
		});
	})();
	""".trimIndent()

/** Wraps [source] to run only in a top frame whose origin matches [origins] (see [originMatches]). */
fun guardedScript(source: String, origins: List<String>): String {
	val patterns = origins.joinToString(",") { JsonPrimitive(normalized(it)).toString() }
	return """
		(() => {
			if (window !== window.top) return;
			const o = location.origin;
			const ok = [$patterns].some(p => {
				const i = p.indexOf('://*.');
				if (i < 0) return o === p;
				const s = p.substring(0, i + 3), d = p.substring(i + 5);
				if (!o.startsWith(s)) return false;
				const h = o.substring(s.length);
				return h === d || h.endsWith('.' + d);
			});
			if (!ok) return;
			$source
		})();
	""".trimIndent()
}
