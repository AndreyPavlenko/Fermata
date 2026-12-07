package me.aap.fermata.addon.stremio;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * An installed Stremio add-on: its transport URL plus its manifest.
 */
final class Addon {
	final String transportUrl;
	final String baseUrl;
	final JSONObject manifest;
	/** Added manually on this device (not part of the Stremio account collection). */
	final boolean local;

	Addon(String transportUrl, JSONObject manifest, boolean local) {
		this.transportUrl = transportUrl;
		this.manifest = manifest;
		this.local = local;
		String b = transportUrl;
		if (b.endsWith("/manifest.json")) b = b.substring(0, b.length() - "/manifest.json".length());
		while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
		baseUrl = b;
	}

	static Addon fromJson(JSONObject o) {
		return new Addon(o.optString("transportUrl"), o.optJSONObject("manifest"),
				o.optBoolean("local"));
	}

	JSONObject toJson() throws JSONException {
		return new JSONObject().put("transportUrl", transportUrl).put("manifest", manifest)
				.put("local", local);
	}

	String getId() {
		return manifest.optString("id", transportUrl);
	}

	String getName() {
		return manifest.optString("name", getId());
	}

	String getDescription() {
		return manifest.optString("description", "");
	}

	@Nullable
	String getLogo() {
		String l = manifest.optString("logo", "");
		return l.startsWith("http") ? l : null;
	}

	/**
	 * Mirrors Stremio's resource matching: a resource is either a plain name (inheriting the
	 * manifest's types/idPrefixes) or an object with its own types/idPrefixes.
	 */
	boolean supports(String resource, String type, @Nullable String id) {
		JSONArray res = manifest.optJSONArray("resources");
		if (res == null) return false;

		for (int i = 0; i < res.length(); i++) {
			Object o = res.opt(i);

			if (o instanceof String) {
				if (resource.equals(o) && matches(manifest.optJSONArray("types"),
						manifest.optJSONArray("idPrefixes"), type, id)) return true;
			} else if (o instanceof JSONObject r) {
				if (!resource.equals(r.optString("name"))) continue;
				JSONArray types = r.has("types") ? r.optJSONArray("types") : manifest.optJSONArray("types");
				JSONArray prefixes = r.has("idPrefixes") ? r.optJSONArray("idPrefixes")
						: manifest.optJSONArray("idPrefixes");
				if (matches(types, prefixes, type, id)) return true;
			}
		}

		return false;
	}

	/** Catalogs that can be browsed without user input (no required "extra" such as search). */
	List<JSONObject> getBrowsableCatalogs() {
		List<JSONObject> list = new ArrayList<>();
		JSONArray cats = manifest.optJSONArray("catalogs");
		if (cats == null) return list;

		for (int i = 0; i < cats.length(); i++) {
			JSONObject c = cats.optJSONObject(i);
			if ((c != null) && !hasRequiredExtra(c)) list.add(c);
		}

		return list;
	}

	/** Catalogs that accept a "search" extra. */
	List<JSONObject> getSearchCatalogs() {
		List<JSONObject> list = new ArrayList<>();
		JSONArray cats = manifest.optJSONArray("catalogs");
		if (cats == null) return list;

		for (int i = 0; i < cats.length(); i++) {
			JSONObject c = cats.optJSONObject(i);
			if ((c != null) && hasExtra(c, "search")) list.add(c);
		}

		return list;
	}

	@Nullable
	JSONObject findCatalog(String type, String id) {
		JSONArray cats = manifest.optJSONArray("catalogs");
		if (cats == null) return null;

		for (int i = 0; i < cats.length(); i++) {
			JSONObject c = cats.optJSONObject(i);
			if ((c != null) && type.equals(c.optString("type")) && id.equals(c.optString("id")))
				return c;
		}

		return null;
	}

	private static boolean hasExtra(JSONObject catalog, String name) {
		JSONArray extra = catalog.optJSONArray("extra");
		if (extra != null) {
			for (int i = 0; i < extra.length(); i++) {
				JSONObject e = extra.optJSONObject(i);
				if ((e != null) && name.equals(e.optString("name"))) return true;
			}
		}
		JSONArray supported = catalog.optJSONArray("extraSupported");
		return (supported != null) && contains(supported, name);
	}

	private static boolean hasRequiredExtra(JSONObject catalog) {
		JSONArray extra = catalog.optJSONArray("extra");
		if (extra != null) {
			for (int i = 0; i < extra.length(); i++) {
				JSONObject e = extra.optJSONObject(i);
				if ((e != null) && e.optBoolean("isRequired")) return true;
			}
		}
		JSONArray required = catalog.optJSONArray("extraRequired");
		return (required != null) && (required.length() > 0);
	}

	private static boolean matches(@Nullable JSONArray types, @Nullable JSONArray prefixes,
																 String type, @Nullable String id) {
		if ((types != null) && !contains(types, type)) return false;
		if ((prefixes == null) || (prefixes.length() == 0) || (id == null)) return true;
		for (int i = 0; i < prefixes.length(); i++) {
			if (id.startsWith(prefixes.optString(i))) return true;
		}
		return false;
	}

	private static boolean contains(JSONArray a, String v) {
		for (int i = 0; i < a.length(); i++) {
			if (v.equals(a.optString(i))) return true;
		}
		return false;
	}

	@Override
	public boolean equals(Object o) {
		return (o instanceof Addon) && transportUrl.equals(((Addon) o).transportUrl);
	}

	@Override
	public int hashCode() {
		return transportUrl.hashCode();
	}
}
