package me.aap.fermata.addon.stremio;

import static me.aap.utils.async.Completed.completed;
import static me.aap.utils.async.Completed.completedNull;

import org.json.JSONObject;

import java.util.List;

import me.aap.fermata.media.lib.MediaLib.BrowsableItem;
import me.aap.fermata.media.lib.MediaLib.Item;
import me.aap.utils.async.FutureSupplier;

/**
 * One episode (a Stremio "video"); its children are the streams for that video id.
 */
final class EpisodeItem extends StremioBrowsable {
	static final String SCHEME = "stremiov";
	private final MetaItem meta;
	private final String videoId;
	private final String thumbnail;

	private EpisodeItem(String id, BrowsableItem parent, MetaItem meta, String videoId, String name,
											String subtitle, String thumbnail) {
		super(id, parent, name, subtitle, thumbnail);
		this.meta = meta;
		this.videoId = videoId;
		this.thumbnail = thumbnail;
	}

	static String id(MetaItem meta, int season, String videoId) {
		return Ids.join(SCHEME, meta.type, meta.metaId, String.valueOf(season), videoId);
	}

	static EpisodeItem get(BrowsableItem parent, MetaItem meta, int season, JSONObject v) {
		String videoId = v.optString("id");
		String id = id(meta, season, videoId);
		int ep = v.optInt("episode", v.optInt("number", 0));
		String t = v.optString("title", v.optString("name", ""));
		String name = (ep > 0) ? String.format(java.util.Locale.ROOT, "E%02d · %s", ep, t) : t;
		if (name.isEmpty()) name = videoId;
		String released = v.optString("released", "");
		String sub = (released.length() >= 10) ? released.substring(0, 10) : meta.getName();
		String thumb = MetaItem.image(v, "thumbnail");
		String n = name;
		return cached(meta.getDefaultLib(), id, EpisodeItem.class, () -> new EpisodeItem(id, parent,
				meta, videoId, n, sub, (thumb != null) ? thumb : meta.poster));
	}

	/** Episodes live either directly under the series or under one of its seasons. */
	static FutureSupplier<EpisodeItem> create(StremioRootItem root, String id) {
		String[] p = Ids.split(SCHEME, id);
		String metaId = MetaItem.id(p[0], p[1]);
		int season = Integer.parseInt(p[2]);
		return root.getLib().getItem(metaId).<EpisodeItem>then(m -> {
			if (!(m instanceof MetaItem)) return completedNull();
			return ((MetaItem) m).<Item>getUnsortedChildren().<EpisodeItem>then(children -> {
				for (Item i : children) {
					if (id.equals(i.getId()) && (i instanceof EpisodeItem)) return completed((EpisodeItem) i);
					if ((i instanceof SeasonItem) && (((SeasonItem) i).getSeason() == season)) {
						return findChild(root.getLib(), i.getId(), id, EpisodeItem.class);
					}
				}
				return completedNull();
			});
		});
	}

	@Override
	protected FutureSupplier<List<Item>> listChildren() {
		return StreamItem.list(this, meta.type, videoId, thumbnail);
	}
}
