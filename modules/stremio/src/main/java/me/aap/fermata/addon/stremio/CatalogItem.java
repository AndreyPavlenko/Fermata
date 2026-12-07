package me.aap.fermata.addon.stremio;

import static me.aap.utils.async.Completed.completedNull;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

import me.aap.fermata.media.lib.MediaLib.BrowsableItem;
import me.aap.fermata.media.lib.MediaLib.Item;
import me.aap.utils.async.FutureSupplier;

/**
 * One page of an add-on catalog. If the page is full, a "More…" child loads the next page
 * (Stremio pagination via the "skip" extra).
 */
final class CatalogItem extends StremioBrowsable {
	static final String SCHEME = "stremioc";
	private static final int MIN_FULL_PAGE = 20;
	final Addon addon;
	final String type;
	final String catalogId;
	final int skip;

	private CatalogItem(String id, BrowsableItem parent, Addon addon, String type, String catalogId,
											int skip, String name) {
		super(id, parent, name, (skip == 0) ? addon.getName() : null, null);
		this.addon = addon;
		this.type = type;
		this.catalogId = catalogId;
		this.skip = skip;
	}

	static String id(Addon a, String type, String catalogId, int skip) {
		return Ids.join(SCHEME, a.getId(), type, catalogId, String.valueOf(skip));
	}

	static CatalogItem get(BrowsableItem parent, Addon a, String type, String catalogId, int skip) {
		String id = id(a, type, catalogId, skip);
		return cached((me.aap.fermata.media.lib.DefaultMediaLib) parent.getLib(), id, CatalogItem.class,
				() -> new CatalogItem(id, parent, a, type, catalogId, skip, name(parent, a, type, catalogId, skip)));
	}

	static FutureSupplier<CatalogItem> create(StremioRootItem root, String id) {
		String[] p = Ids.split(SCHEME, id);
		Addon a = root.findAddon(p[0]);
		if (a == null) return completedNull();
		int skip = Integer.parseInt(p[3]);
		if (skip == 0) return AddonItem.get(root, a).getUnsortedChildren().map(c -> find(c, id));
		// A "More…" page: its parent is the previous page, so rebuild the chain lazily.
		return root.getLib().getItem(id(a, p[1], p[2], 0)).map(i -> (i instanceof CatalogItem)
				? get((BrowsableItem) i, a, p[1], p[2], skip) : null);
	}

	private static CatalogItem find(List<Item> children, String id) {
		for (Item i : children) if (id.equals(i.getId())) return (CatalogItem) i;
		return null;
	}

	private static String name(BrowsableItem parent, Addon a, String type, String catalogId, int skip) {
		if (skip > 0) return parent.getLib().getContext().getString(R.string.stremio_more);
		JSONObject c = a.findCatalog(type, catalogId);
		String n = (c != null) ? c.optString("name", catalogId) : catalogId;
		return n + " · " + capitalize(type);
	}

	static String capitalize(String s) {
		return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
	}

	@Override
	protected FutureSupplier<List<Item>> listChildren() {
		String extra = (skip > 0) ? StremioApi.extra("skip", String.valueOf(skip)) : null;
		return StremioApi.catalog(addon, type, catalogId, extra).map(metas -> {
			List<Item> children = new ArrayList<>(metas.length() + 1);
			for (int i = 0; i < metas.length(); i++) {
				JSONObject m = metas.optJSONObject(i);
				if (m != null) children.add(MetaItem.get(this, m, addon));
			}
			if (metas.length() >= MIN_FULL_PAGE) {
				children.add(get(this, addon, type, catalogId, skip + metas.length()));
			}
			return children;
		});
	}
}
