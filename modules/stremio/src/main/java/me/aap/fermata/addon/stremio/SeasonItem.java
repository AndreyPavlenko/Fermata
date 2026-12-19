package me.aap.fermata.addon.stremio;

import static me.aap.utils.async.Completed.completed;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

import me.aap.fermata.media.lib.MediaLib.Item;
import me.aap.utils.async.FutureSupplier;

/**
 * One season of a series.
 */
final class SeasonItem extends StremioBrowsable {
	static final String SCHEME = "stremios";
	private final MetaItem meta;
	private final int season;
	private final List<JSONObject> videos;

	private SeasonItem(String id, MetaItem meta, int season, List<JSONObject> videos) {
		super(id, meta, title(meta, season), meta.getName(), meta.poster);
		this.meta = meta;
		this.season = season;
		this.videos = videos;
	}

	static String id(MetaItem meta, int season) {
		return Ids.join(SCHEME, meta.type, meta.metaId, String.valueOf(season));
	}

	static SeasonItem get(MetaItem meta, int season, List<JSONObject> videos) {
		String id = id(meta, season);
		return cached(meta.getDefaultLib(), id, SeasonItem.class,
				() -> new SeasonItem(id, meta, season, videos));
	}

	static FutureSupplier<SeasonItem> create(StremioRootItem root, String id) {
		String[] p = Ids.split(SCHEME, id);
		return findChild(root.getLib(), MetaItem.id(p[0], p[1]), id, SeasonItem.class);
	}

	private static String title(MetaItem meta, int season) {
		android.content.Context ctx = meta.getLib().getContext();
		return (season == 0) ? ctx.getString(R.string.stremio_specials)
				: ctx.getString(R.string.stremio_season, season);
	}

	int getSeason() {
		return season;
	}

	@Override
	protected FutureSupplier<List<Item>> listChildren() {
		List<Item> children = new ArrayList<>(videos.size());
		for (JSONObject v : videos) children.add(EpisodeItem.get(this, meta, season, v));
		return completed(children);
	}
}
