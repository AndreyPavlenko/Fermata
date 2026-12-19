package me.aap.fermata.addon.stremio;

import static me.aap.utils.async.Completed.completed;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import me.aap.fermata.media.lib.MediaLib.BrowsableItem;
import me.aap.fermata.media.lib.MediaLib.Item;
import me.aap.utils.async.FutureSupplier;

/**
 * A movie, series or channel. Movies list their streams directly; series list seasons
 * (or episodes directly when there is only one season).
 */
final class MetaItem extends StremioBrowsable {
	static final String SCHEME = "stremiom";
	final String type;
	final String metaId;
	@Nullable
	final String poster;
	@Nullable
	private final String preferredAddonId;
	@Nullable
	private volatile JSONObject meta;

	private MetaItem(String id, BrowsableItem parent, String type, String metaId, String name,
									 @Nullable String subtitle, @Nullable String poster,
									 @Nullable String preferredAddonId, @Nullable JSONObject meta) {
		super(id, parent, name, subtitle, poster);
		this.type = type;
		this.metaId = metaId;
		this.poster = poster;
		this.preferredAddonId = preferredAddonId;
		this.meta = meta;
	}

	static String id(String type, String metaId) {
		return Ids.join(SCHEME, type, metaId);
	}

	/** From a catalog/search "meta preview". */
	static MetaItem get(BrowsableItem parent, JSONObject preview, Addon source) {
		String type = preview.optString("type");
		String metaId = preview.optString("id");
		String id = id(type, metaId);
		return cached((me.aap.fermata.media.lib.DefaultMediaLib) parent.getLib(), id, MetaItem.class,
				() -> new MetaItem(id, parent, type, metaId, preview.optString("name", metaId),
						releaseInfo(preview), image(preview, "poster"), source.getId(), null));
	}

	/** From a saved id (resume, favorites, Android Auto navigation). */
	static FutureSupplier<MetaItem> create(StremioRootItem root, String id) {
		String[] p = Ids.split(SCHEME, id);
		return root.fetchMeta(p[0], p[1], null).map(m -> (m == null) ? null
				: cached(root.getLib(), id, MetaItem.class, () -> new MetaItem(id, root, p[0], p[1],
				m.optString("name", p[1]), releaseInfo(m), image(m, "poster"), null, m)));
	}

	@Nullable
	static String image(JSONObject o, String key) {
		String v = o.optString(key, "");
		return v.startsWith("http") ? v : null;
	}

	@Nullable
	private static String releaseInfo(JSONObject o) {
		String r = o.optString("releaseInfo", "");
		if (r.isEmpty()) r = o.optString("year", "");
		return r.isEmpty() ? null : r;
	}

	FutureSupplier<JSONObject> getMeta() {
		JSONObject m = meta;
		if (m != null) return completed(m);
		return getStremioRoot().fetchMeta(type, metaId, preferredAddonId).onSuccess(r -> meta = r);
	}

	@Override
	protected FutureSupplier<List<Item>> listChildren() {
		return getMeta().then(m -> {
			JSONArray videos = (m == null) ? null : m.optJSONArray("videos");
			if ("movie".equals(type) || (videos == null) || (videos.length() == 0)) {
				return StreamItem.list(this, type, metaId, poster);
			}

			// Season 0 holds specials; list it after the regular seasons, like Stremio.
			TreeMap<Integer, List<JSONObject>> seasons = new TreeMap<>((a, b) ->
					(a == 0) ? ((b == 0) ? 0 : 1) : ((b == 0) ? -1 : Integer.compare(a, b)));
			for (int i = 0; i < videos.length(); i++) {
				JSONObject v = videos.optJSONObject(i);
				if (v == null) continue;
				seasons.computeIfAbsent(v.optInt("season", 1), k -> new ArrayList<>()).add(v);
			}
			for (List<JSONObject> eps : seasons.values()) {
				eps.sort((a, b) -> Integer.compare(a.optInt("episode", a.optInt("number")),
						b.optInt("episode", b.optInt("number"))));
			}

			List<Item> children = new ArrayList<>();
			if (seasons.size() == 1) {
				Map.Entry<Integer, List<JSONObject>> e = seasons.firstEntry();
				for (JSONObject v : e.getValue()) children.add(EpisodeItem.get(this, this, e.getKey(), v));
			} else {
				for (Map.Entry<Integer, List<JSONObject>> e : seasons.entrySet()) {
					children.add(SeasonItem.get(this, e.getKey(), e.getValue()));
				}
			}
			return completed(children);
		});
	}
}
