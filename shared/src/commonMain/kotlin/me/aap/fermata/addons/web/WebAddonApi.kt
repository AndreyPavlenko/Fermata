package me.aap.fermata.addons.web

import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.URLBuilder
import io.ktor.http.charset
import io.ktor.http.contentType
import io.ktor.http.takeFrom
import io.ktor.utils.io.charsets.Charsets
import io.ktor.utils.io.core.readText
import io.ktor.utils.io.readBuffer
import kotlin.io.encoding.Base64
import kotlinx.io.readByteArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.aap.fermata.addons.web.data.WebAddonManifest
import me.aap.fermata.core.util.http
import me.aap.fermata.web.originOf

/** The trust level of a page: what the `window.fermata` API exposes and the host allows; see the capability matrix of the plan. */
internal enum class ContextKind {
	/** A remote page with the injected site scripts, sharing its JS world with the site: no secrets, microphone or providers. */
	SITE,

	/** The bundled UI at `https://<id>.addon/`. */
	APP,

	/** The hidden `https://<id>.addon/__bg.html`. */
	BACKGROUND
}

/**
 * `window.fermata` of a [kind] page over the `__fermata` bridge; [info] is `fermata.info`.
 * Host calls to the page handlers are `rpc.call` events `{id, key, args, context?}`, answered by `rpc.result(id, result, error)`
 * and aborted by `rpc.cancel(id)`; `rpc.ready(key)` announces a handler, so the pending calls of the key are sent again, and the
 * background's `rpc.loaded()` the end of its scripts. A handler gets `...args, { signal, context }`: the options always last.
 */
internal fun apiPrelude(kind: ContextKind, info: JsonObject) = """
	(() => {
		const f = window.__fermata;
		if (!f || window.fermata) return;
		const call = f.call, fz = Object.freeze, I = $info, C = ${JsonPrimitive(kind.name.lowercase())};
		const bg = C === 'background', site = C === 'site';
		const env = { locale: I.locale, car: I.car, dark: I.dark };
		f.on('env', e => Object.assign(env, e));
		const fn = h => { if (typeof h !== 'function') throw new TypeError('Not a function'); return h; };
		const oneOf = (v, l) => { if (!l.includes(v)) throw new TypeError('Unknown event: ' + v); return v; };
		// A call is resent until the host has its result, so it runs once: its abort is kept until then.
		const handlers = new Map(), aborts = new Map();
		f.on('rpc.call', c => {
			const h = handlers.get(c.key);
			if (!h || aborts.has(c.id)) return;
			const a = new AbortController();
			aborts.set(c.id, a);
			(async () => h(...c.args, fz({ signal: a.signal, context: c.context })))()
				.then(r => call('rpc.result', c.id, r ?? null, null), e => call('rpc.result', c.id, null, String(e?.message ?? e)))
				.catch(e => console.error(e))
				.finally(() => aborts.delete(c.id));
		});
		f.on('rpc.cancel', id => aborts.get(id)?.abort());
		const handle = (key, h) => {
			handlers.set(key, fn(h));
			call('rpc.ready', key).catch(e => console.error(e));
			return () => { if (handlers.get(key) === h) handlers.delete(key); };
		};
		const events = new Map();
		const listen = (key, cb) => {
			fn(cb);
			let s = events.get(key);
			if (!s) {
				events.set(key, s = new Set());
				handle(key, d => s.forEach(l => { try { l(d); } catch (e) { console.error(e); } }));
			}
			s.add(cb);
			return () => { s.delete(cb); };
		};
		const text = a => a.map(x => {
			if (typeof x === 'string') return x;
			if (x instanceof Error) return x.stack ?? String(x);
			try { return JSON.stringify(x) ?? String(x); } catch { return String(x); }
		}).join(' ');
		const log = l => (...a) => { call('log', l, text(a)).catch(() => {}); };
		const enc = u => {
			let s = '';
			for (let i = 0; i < u.length; i += 0x8000) s += String.fromCharCode(...u.subarray(i, i + 0x8000));
			return btoa(s);
		};
		const dec = s => {
			const b = atob(s), u = new Uint8Array(b.length);
			for (let i = 0; i < b.length; i++) u[i] = b.charCodeAt(i);
			return u;
		};
		const fetch = async (url, init = {}) => {
			const sig = init.signal;
			if (sig?.aborted) throw sig.reason ?? new DOMException('Aborted', 'AbortError');
			const headers = Object.fromEntries(new Headers(init.headers ?? {}));
			let body = init.body ?? null, base64 = false;
			if (body instanceof URLSearchParams) {
				body = String(body);
				headers['content-type'] ??= 'application/x-www-form-urlencoded;charset=UTF-8';
			} else if (body instanceof ArrayBuffer || ArrayBuffer.isView(body)) {
				body = enc(body instanceof ArrayBuffer ? new Uint8Array(body) : new Uint8Array(body.buffer, body.byteOffset, body.byteLength));
				base64 = true;
			} else if (body !== null && typeof body !== 'string') {
				throw new TypeError('Unsupported body');
			}
			const req = call('fetch', String(url), { method: String(init.method ?? 'GET').toUpperCase(), headers, body, base64 });
			const r = await (sig ? new Promise((ok, err) => {
				const onAbort = () => err(sig.reason ?? new DOMException('Aborted', 'AbortError'));
				if (sig.aborted) return onAbort();
				sig.addEventListener('abort', onAbort, { once: true });
				req.then(v => { sig.removeEventListener('abort', onAbort); ok(v); }, e => { sig.removeEventListener('abort', onAbort); err(e); });
			}) : req);
			if (r.status < 200 || r.status > 599) throw new TypeError('Unsupported status: ' + r.status);
			const res = new Response([204, 205, 304].includes(r.status) ? null : r.base64 ? dec(r.body) : r.body,
				{ status: r.status, statusText: r.statusText, headers: r.headers });
			Object.defineProperty(res, 'url', { value: r.url });
			return res;
		};
		const report = s => call('player.report', s);
		const status = el => el.error ? 'error' : el.ended ? 'ended' : el.paused ? 'paused' : el.readyState < 3 ? 'buffering' : 'playing';
		const attach = (el, meta = {}) => {
			let last = 0;
			const send = () => {
				last = Date.now();
				report({
					...meta, status: status(el), positionMs: Math.round(el.currentTime * 1000),
					durationMs: isFinite(el.duration) ? Math.round(el.duration * 1000) : 0, error: el.error?.message || null,
				}).catch(() => {});
			};
			const tick = () => { if (Date.now() - last >= 1000) send(); };
			const evs = ['loadedmetadata', 'durationchange', 'play', 'playing', 'pause', 'waiting', 'seeked', 'ratechange', 'ended', 'error', 'emptied'];
			evs.forEach(e => el.addEventListener(e, send));
			el.addEventListener('timeupdate', tick);
			const off = f.on('player.command', c => {
				switch (c.cmd) {
					case 'play': el.play()?.catch(() => {}); break;
					case 'pause': case 'stop': el.pause(); break;
					case 'seek': el.currentTime = c.value / 1000; break;
					case 'speed': el.playbackRate = c.value; break;
					case 'volume': el.volume = Math.min(1, Math.max(0, c.value)); break;
				}
			});
			send();
			return () => {
				evs.forEach(e => el.removeEventListener(e, send));
				el.removeEventListener('timeupdate', tick);
				off();
			};
		};
		const DL = 'download.source';
		const available = () => { call('download.available', handlers.has(DL)).catch(() => {}); };
		const play = (items, o = {}) => call('player.play', [].concat(items), o.index ?? 0, o.positionMs ?? null);
		const storage = { get: k => call('storage.get', String(k)), set: (k, v) => call('storage.set', String(k), v ?? null),
			remove: k => call('storage.remove', String(k)), keys: () => call('storage.keys') };
		const rcall = (name, ...args) => call('runtime.call', String(name), args);
		const tts = { speak: (t, l) => call('tts.speak', String(t), l ?? null), languages: () => call('tts.languages') };
		const info = { ...I, features: fz([...I.features]) };
		['locale', 'car', 'dark'].forEach(k => Object.defineProperty(info, k, { get: () => env[k], enumerable: true }));
		const fullscreen = target => {
			const run = () => typeof target === 'function' ? target() : target?.requestFullscreen?.();
			if (navigator.userActivation?.isActive) return Promise.resolve().then(run);
			return new Promise((resolve, reject) => {
				const d = document.createElement('div');
				d.style.cssText = 'position:fixed;left:0;top:0;width:8px;height:8px;z-index:2147483647;background:transparent';
				let done = false, timer = 0;
				// On window: capture listeners of the page on document would see the synthetic tap before those of d.
				const evs = ['pointerdown', 'pointerup', 'mousedown', 'mouseup', 'touchstart', 'touchend', 'click'];
				const stop = e => {
					if (e.target !== d) return;
					e.stopImmediatePropagation();
					if (e.type === 'click') finish();
				};
				const finish = () => {
					if (done) return;
					done = true;
					clearTimeout(timer);
					evs.forEach(t => window.removeEventListener(t, stop, true));
					d.remove();
					try { resolve(run()); } catch (e) { reject(e); }
				};
				evs.forEach(t => window.addEventListener(t, stop, true));
				(document.body || document.documentElement).appendChild(d);
				call('ui.gesture').catch(() => {});
				timer = setTimeout(finish, 300);
			});
		};
		const api = {
			info,
			has: x => I.features.includes(x),
			on: (e, cb) => f.on(oneOf(e, ['settings', 'env', 'visible']), fn(cb)),
			log: { d: log('d'), i: log('i'), w: log('w'), e: log('e') },
			notify: (t, o) => call('notify', String(t), !!o?.error),
			settings: site ? { get: () => call('settings.get') } : { get: () => call('settings.get'), set: (k, v) => call('settings.set', String(k), v ?? null) },
			storage,
			fetch,
			player: bg
				? { play, on: (e, cb) => listen('player.' + oneOf(e, ['progress', 'stopped', 'error']), cb) }
				: { play, attach, report, on: (e, cb) => f.on('player.' + oneOf(e, ['command', 'progress', 'stopped', 'error']), fn(cb)) },
			library: { position: id => call('library.position', String(id)), recent: () => call('library.recent') },
			download: bg ? { start: m => call('download.start', m) } : {
				start: m => call('download.start', m),
				source: h => {
					const off = handle(DL, h);
					available();
					return () => { off(); available(); };
				},
			},
			home: bg ? { set: r => call('home.set', r), onRefresh: h => handle('home.refresh', h) } : { set: r => call('home.set', r) },
			tools: { handle: (name, h) => handle('tools.' + name, h) },
			runtime: site ? { call: rcall } : { call: rcall, handle: (name, h) => handle('runtime.' + name, h) },
			ui: site ? { openSettings: () => call('ui.openSettings'), confirm: t => call('ui.confirm', String(t)), fullscreen }
				: bg ? { open: t => call('ui.open', String(t)) }
				: {
					open: t => call('ui.open', String(t)), openSettings: () => call('ui.openSettings'), back: () => call('ui.back'),
					external: u => call('ui.external', String(u)), confirm: t => call('ui.confirm', String(t)), fullscreen,
				},
		};
		if (bg) {
			api.media = {
				provide: p => {
					const offs = ['children', 'item', 'resolve', 'epg', 'archive'].filter(k => typeof p?.[k] === 'function').map(k => handle('media.' + k, p[k].bind(p)));
					return () => offs.forEach(o => o());
				},
			};
			api.search = { provide: h => handle('search.query', h) };
		}
		if (!site) api.tts = tts;
		if (C === 'app' && I.features.includes('stt')) {
			api.stt = { recognize: l => call('stt.recognize', l ?? null), on: (e, cb) => f.on('stt.' + oneOf(e, ['ready', 'partial', 'final']), fn(cb)) };
		}
		Object.values(api).forEach(v => { if (typeof v === 'object') fz(v); });
		Object.defineProperty(window, 'fermata', { value: fz(api), enumerable: true });
		// After the site scripts, which run synchronously after this prelude: every document reports its download source.
		if (!bg) queueMicrotask(available);
		// After the background scripts, modules included: the calls of the handlers not registered by then fail.
		else addEventListener('load', () => { call('rpc.loaded').catch(e => console.error(e)); }, { once: true });
	})();
""".trimIndent()

private val noRedirect by lazy { http.config { followRedirects = false } }
private val textTypes = listOf("json", "xml", "javascript", "x-www-form-urlencoded")
private const val MAX_REDIRECTS = 5
private const val MAX_BODY = 4L * 1024 * 1024
private val CREDENTIALS = listOf(HttpHeaders.Authorization, HttpHeaders.Cookie, HttpHeaders.ProxyAuthorization)

/**
 * `fermata.fetch` of [url] with the untrusted [init] `{method, headers, body, base64}`: every hop, up to [MAX_REDIRECTS]
 * redirects, must be [WebAddonManifest.allowsHost]. Returns `{status, statusText, headers, url, body, base64}`, the body
 * base64-encoded unless of a text type.
 */
internal suspend fun WebAddonManifest.fetch(url: String, init: JsonObject?): JsonObject {
	var u = url
	var method = HttpMethod.parse(init?.get("method")?.jsonPrimitive?.contentOrNull ?: "GET")
	var headers = (init?.get("headers") as? JsonObject)?.mapValues { it.value.jsonPrimitive.content }.orEmpty()
	var body =
		init?.get("body")?.jsonPrimitive?.contentOrNull?.let {
			if (init["base64"]?.jsonPrimitive?.booleanOrNull == true) Base64.decode(it) else it.encodeToByteArray()
		}
	repeat(MAX_REDIRECTS + 1) {
		require(allowsHost(u)) { "Host not allowed: $u" }
		var status = 0
		var next = ""
		val res =
			noRedirect
				.prepareRequest(u) {
					this.method = method
					headers.forEach { (k, v) -> header(k, v) }
					body?.let { setBody(it) }
				}.execute { r ->
					status = r.status.value
					val location = r.headers[HttpHeaders.Location]
					if (status in 300..399 && location != null) {
						next = URLBuilder(u).takeFrom(location).buildString()
						return@execute null
					}
					val buf = r.bodyAsChannel().readBuffer(MAX_BODY + 1)
					require(buf.size <= MAX_BODY) { "The body exceeds $MAX_BODY bytes: $u" }
					val ct = r.contentType()
					val text = ct != null && (ct.contentType == "text" || textTypes.any { it in ct.contentSubtype })
					buildJsonObject {
						put("status", r.status.value)
						put("statusText", r.status.description)
						put(
							"headers",
							JsonObject(
								r.headers.entries().associate { (k, v) ->
									k.lowercase() to
										JsonPrimitive(v.joinToString(", "))
								}
							)
						)
						put("url", u)
						put("body", if (text) buf.readText(r.charset() ?: Charsets.UTF_8) else Base64.encode(buf.readByteArray()))
						put("base64", !text)
					}
				}
		res?.let { return it }
		// As browsers do: the credentials stay on their origin, and a 303, or a POST 301/302, turns into a GET.
		if (originOf(next) != originOf(u)) headers = headers.filterKeys { k -> CREDENTIALS.none { it.equals(k, true) } }
		if ((status == 303 && method != HttpMethod.Head) || (method == HttpMethod.Post && (status == 301 || status == 302))) {
			method = HttpMethod.Get
			body = null
			headers = headers.filterKeys { !it.startsWith("content-", true) }
		}
		u = next
	}
	throw IllegalArgumentException("Too many redirects: $url")
}
