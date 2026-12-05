package me.aap.fermata.addon.stremio;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import me.aap.utils.async.FutureSupplier;
import me.aap.utils.async.Promise;
import me.aap.utils.log.Log;

/**
 * Minimal client for the Stremio account API and the Stremio add-on protocol
 * (https://github.com/Stremio/stremio-addon-sdk/blob/master/docs/protocol.md).
 */
final class StremioApi {
	private static final String API = "https://api.strem.io/api/";
	private static final String UA = "Fermata-Stremio/1.0";
	private static final long CACHE_TTL = TimeUnit.MINUTES.toMillis(15);
	private static final int CACHE_SIZE = 256;
	private static final ExecutorService pool = Executors.newCachedThreadPool(r -> {
		Thread t = new Thread(r, "Stremio-HTTP");
		t.setDaemon(true);
		return t;
	});
	private static final Map<String, CacheEntry> cache =
			new LinkedHashMap<>(64, 0.75f, true) {
				@Override
				protected boolean removeEldestEntry(Map.Entry<String, CacheEntry> e) {
					return size() > CACHE_SIZE;
				}
			};

	private StremioApi() {
	}

	/** One stream from one add-on. */
	static final class StreamEntry {
		final Addon addon;
		final JSONObject stream;

		StreamEntry(Addon addon, JSONObject stream) {
			this.addon = addon;
			this.stream = stream;
		}
	}

	static <T> FutureSupplier<T> async(Callable<T> task) {
		Promise<T> p = new Promise<>();
		pool.execute(() -> {
			try {
				p.complete(task.call());
			} catch (Throwable ex) {
				p.completeExceptionally(ex);
			}
		});
		return p;
	}

	// ---- Account API ----

	static FutureSupplier<String> login(String email, String password) {
		return async(() -> {
			JSONObject req = new JSONObject().put("type", "Login").put("email", email)
					.put("password", password).put("facebook", false);
			JSONObject result = apiCall("login", req);
			String key = result.optString("authKey", "");
			if (key.isEmpty()) throw new IOException("Login failed: no auth key returned");
			return key;
		});
	}

	static FutureSupplier<List<Addon>> addonCollection(String authKey) {
		return async(() -> {
			JSONObject req = new JSONObject().put("type", "AddonCollectionGet")
					.put("authKey", authKey).put("update", true);
			JSONObject result = apiCall("addonCollectionGet", req);
			JSONArray arr = result.optJSONArray("addons");
			List<Addon> list = new ArrayList<>();
			if (arr == null) return list;

			for (int i = 0; i < arr.length(); i++) {
				JSONObject a = arr.optJSONObject(i);
				if (a == null) continue;
				String url = a.optString("transportUrl", "");
				JSONObject m = a.optJSONObject("manifest");
				if (url.startsWith("http") && (m != null)) list.add(new Addon(url, m, false));
			}

			return list;
		});
	}

	private static JSONObject apiCall(String method, JSONObject req) throws IOException, JSONException {
		JSONObject resp = new JSONObject(http(API + method, req.toString()));
		Object err = resp.opt("error");
		if (err != null) {
			String msg = (err instanceof JSONObject) ? ((JSONObject) err).optString("message", err.toString())
					: err.toString();
			throw new IOException(msg);
		}
		JSONObject result = resp.optJSONObject("result");
		if (result == null) throw new IOException("Unexpected response from Stremio API");
		return result;
	}

	// ---- Add-on protocol ----

	static String normalizeManifestUrl(String url) {
		url = url.trim();
		if (url.startsWith("stremio://")) url = "https://" + url.substring("stremio://".length());
		if (!url.endsWith("/manifest.json")) {
			while (url.endsWith("/")) url = url.substring(0, url.length() - 1);
			url += "/manifest.json";
		}
		return url;
	}

	static FutureSupplier<Addon> fetchAddon(String url) {
		String u = normalizeManifestUrl(url);
		return async(() -> new Addon(u, new JSONObject(http(u, null)), true));
	}

	static FutureSupplier<JSONArray> catalog(Addon a, String type, String id, @Nullable String extra) {
		return async(() -> {
			JSONArray metas = getJson(resourceUrl(a, "catalog", type, id, extra)).optJSONArray("metas");
			return (metas == null) ? new JSONArray() : metas;
		});
	}

	@Nullable
	static JSONObject metaSync(Addon a, String type, String id) throws IOException, JSONException {
		return getJson(resourceUrl(a, "meta", type, id, null)).optJSONObject("meta");
	}

	/** Queries every add-on that serves streams for this id in parallel, like Stremio does. */
	static FutureSupplier<List<StreamEntry>> streams(List<Addon> addons, String type, String id) {
		return async(() -> {
			List<Future<JSONArray>> futures = new ArrayList<>(addons.size());
			for (Addon a : addons) {
				futures.add(pool.submit(() -> {
					JSONArray s = getJson(resourceUrl(a, "stream", type, id, null)).optJSONArray("streams");
					return (s == null) ? new JSONArray() : s;
				}));
			}

			List<StreamEntry> result = new ArrayList<>();
			for (int i = 0; i < futures.size(); i++) {
				try {
					JSONArray s = futures.get(i).get(30, TimeUnit.SECONDS);
					for (int j = 0; j < s.length(); j++) {
						JSONObject o = s.optJSONObject(j);
						if (o != null) result.add(new StreamEntry(addons.get(i), o));
					}
				} catch (Exception ex) {
					Log.w(ex, "Stremio add-on failed to return streams: ", addons.get(i).getName());
				}
			}
			return result;
		});
	}

	static String resourceUrl(Addon a, String resource, String type, String id, @Nullable String extra) {
		StringBuilder sb = new StringBuilder(a.baseUrl).append('/').append(resource).append('/')
				.append(Ids.path(type)).append('/').append(Ids.path(id));
		if ((extra != null) && !extra.isEmpty()) sb.append('/').append(extra);
		return sb.append(".json").toString();
	}

	static String extra(String name, String value) {
		return Ids.path(name) + '=' + Ids.path(value);
	}

	// ---- HTTP ----

	private static JSONObject getJson(String url) throws IOException, JSONException {
		synchronized (cache) {
			CacheEntry e = cache.get(url);
			if ((e != null) && (System.currentTimeMillis() - e.time < CACHE_TTL)) return e.json;
		}
		JSONObject json = new JSONObject(http(url, null));
		synchronized (cache) {
			cache.put(url, new CacheEntry(json));
		}
		return json;
	}

	static void clearCache() {
		synchronized (cache) {
			cache.clear();
		}
	}

	private static String http(String url, @Nullable String postBody) throws IOException {
		HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
		try {
			c.setConnectTimeout(15000);
			c.setReadTimeout(30000);
			c.setInstanceFollowRedirects(true);
			c.setRequestProperty("User-Agent", UA);
			c.setRequestProperty("Accept", "application/json");

			if (postBody != null) {
				c.setRequestMethod("POST");
				c.setDoOutput(true);
				c.setRequestProperty("Content-Type", "application/json");
				try (OutputStream out = c.getOutputStream()) {
					out.write(postBody.getBytes(StandardCharsets.UTF_8));
				}
			}

			int code = c.getResponseCode();
			InputStream in = (code < 400) ? c.getInputStream() : c.getErrorStream();
			String body = (in == null) ? "" : readAll(in);
			if (code >= 400) throw new IOException("HTTP " + code + " from " + hostOf(url));
			return body;
		} finally {
			c.disconnect();
		}
	}

	private static String readAll(InputStream in) throws IOException {
		try (InputStream is = in) {
			ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
			byte[] buf = new byte[8192];
			for (int n; (n = is.read(buf)) != -1; ) out.write(buf, 0, n);
			return out.toString("UTF-8");
		}
	}

	/** Host only: never log full add-on URLs, they often embed private configuration/keys. */
	private static String hostOf(String url) {
		try {
			return new URL(url).getHost();
		} catch (Exception ex) {
			return "add-on";
		}
	}

	/** Debrid/config secrets live in add-on URLs, so strip the path before showing them. */
	static String describe(Addon a) {
		return a.getName() + " (" + hostOf(a.transportUrl) + ')';
	}

	private static final class CacheEntry {
		final long time = System.currentTimeMillis();
		final JSONObject json;

		CacheEntry(JSONObject json) {
			this.json = json;
		}
	}
}
