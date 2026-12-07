package me.aap.fermata.addon.stremio;

import static me.aap.utils.async.Completed.completed;
import static me.aap.utils.async.Completed.completedNull;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

import me.aap.fermata.media.lib.MediaLib.Item;
import me.aap.utils.async.FutureSupplier;

/**
 * An add-on folder; its children are the add-on's browsable catalogs.
 */
final class AddonItem extends StremioBrowsable {
	static final String SCHEME = "stremioa";
	final Addon addon;

	private AddonItem(StremioRootItem root, Addon addon) {
		super(Ids.join(SCHEME, addon.getId()), root, addon.getName(), addon.getDescription(),
				addon.getLogo());
		this.addon = addon;
	}

	static AddonItem get(StremioRootItem root, Addon a) {
		return cached(root.getLib(), Ids.join(SCHEME, a.getId()), AddonItem.class,
				() -> new AddonItem(root, a));
	}

	static FutureSupplier<AddonItem> create(StremioRootItem root, String id) {
		Addon a = root.findAddon(Ids.split(SCHEME, id)[0]);
		return (a == null) ? completedNull() : completed(get(root, a));
	}

	@Override
	protected FutureSupplier<List<Item>> listChildren() {
		List<Item> children = new ArrayList<>();
		for (JSONObject c : addon.getBrowsableCatalogs()) {
			children.add(CatalogItem.get(this, addon, c.optString("type"), c.optString("id"), 0));
		}
		return completed(children);
	}
}
