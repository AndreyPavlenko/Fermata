package me.aap.fermata.addon.stremio;

import static me.aap.utils.async.Completed.completed;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import me.aap.fermata.media.lib.MediaLib.Item;
import me.aap.utils.async.FutureSupplier;
import me.aap.utils.log.Log;

/**
 * Search results across every add-on catalog that supports the "search" extra.
 */
final class SearchItem extends StremioBrowsable {
	static final String SCHEME = "stremioq";
	final String query;

	private SearchItem(String id, StremioRootItem root, String query) {
		super(id, root, root.getLib().getContext().getString(R.string.stremio_search_results, query),
				null, null);
		this.query = query;
	}

	static SearchItem get(StremioRootItem root, String query) {
		String id = Ids.join(SCHEME, query);
		return cached(root.getLib(), id, SearchItem.class, () -> new SearchItem(id, root, query));
	}

	static FutureSupplier<SearchItem> create(StremioRootItem root, String id) {
		return completed(get(root, Ids.split(SCHEME, id)[0]));
	}

	@Override
	protected FutureSupplier<List<Item>> listChildren() {
		List<Addon> addons = getStremioRoot().getAddons();
		return StremioApi.async(() -> {
			List<Future<JSONArray>> futures = new ArrayList<>();
			List<Addon> owners = new ArrayList<>();
			String extra = StremioApi.extra("search", query);

			for (Addon a : addons) {
				for (JSONObject c : a.getSearchCatalogs()) {
					futures.add(StremioApi.catalog(a, c.optString("type"), c.optString("id"), extra));
					owners.add(a);
				}
			}

			List<Item> children = new ArrayList<>();
			Set<String> seen = new HashSet<>();
			for (int i = 0; i < futures.size(); i++) {
				try {
					JSONArray metas = futures.get(i).get(30, TimeUnit.SECONDS);
					for (int j = 0; j < metas.length(); j++) {
						JSONObject m = metas.optJSONObject(j);
						if ((m != null) && seen.add(m.optString("type") + '/' + m.optString("id")))
							children.add(MetaItem.get(this, m, owners.get(i)));
					}
				} catch (Exception ex) {
					Log.w(ex, "Stremio search failed for add-on ", owners.get(i).getName());
				}
			}
			return children;
		});
	}
}
