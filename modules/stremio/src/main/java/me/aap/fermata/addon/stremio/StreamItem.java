package me.aap.fermata.addon.stremio;

import static me.aap.utils.async.Completed.completed;
import static me.aap.utils.async.Completed.completedNull;

import android.net.Uri;
import android.support.v4.media.MediaMetadataCompat;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import me.aap.fermata.addon.stremio.torrent.TorrentFileSystem;
import me.aap.fermata.media.engine.MetadataBuilder;
import me.aap.fermata.media.lib.DefaultMediaLib;
import me.aap.fermata.media.lib.MediaLib.BrowsableItem;
import me.aap.fermata.media.lib.MediaLib.Item;
import me.aap.fermata.media.lib.PlayableItemBase;
import me.aap.utils.async.FutureSupplier;
import me.aap.utils.vfs.VirtualResource;
import me.aap.utils.vfs.generic.GenericFileSystem;

/**
 * A playable Stremio stream: either a direct HTTP(S) URL (including debrid links) or a
 * torrent (infoHash + fileIdx) served through the embedded torrent engine.
 */
final class StreamItem extends PlayableItemBase implements StremioItem {
	static final String SCHEME = "stremiot";
	private final String name;
	private final String details;
	@Nullable
	private final String poster;
	@Nullable
	private final String userAgent;

	private StreamItem(String id, BrowsableItem parent, VirtualResource res, String name,
										 String details, @Nullable String poster, @Nullable String userAgent) {
		super(id, parent, res);
		this.name = name;
		this.details = details;
		this.poster = poster;
		this.userAgent = userAgent;
	}

	static FutureSupplier<List<Item>> list(StremioBrowsable parent, String type, String videoId,
																				 @Nullable String poster) {
		StremioRootItem root = parent.getStremioRoot();
		return StremioApi.streams(root.streamAddons(type, videoId), type, videoId).map(entries -> {
			List<Item> items = new ArrayList<>(entries.size());
			for (StremioApi.StreamEntry e : entries) {
				StreamItem s = from(parent, e, poster);
				if (s != null) items.add(s);
			}
			return items;
		});
	}

	static FutureSupplier<StreamItem> create(StremioRootItem root, String id) {
		String parentId = Ids.split(SCHEME, id)[0];
		return StremioBrowsable.findChild(root.getLib(), parentId, id, StreamItem.class);
	}

	@Nullable
	private static StreamItem from(BrowsableItem parent, StremioApi.StreamEntry e,
																 @Nullable String poster) {
		JSONObject s = e.stream;
		String url = s.optString("url", "");
		String hash = s.optString("infoHash", "").toLowerCase(Locale.ROOT);
		String title = title(s);
		String key;
		VirtualResource res;

		if (url.startsWith("http://") || url.startsWith("https://")) {
			key = 'u' + url;
			res = GenericFileSystem.getInstance().create(url);
		} else if (hash.matches("[0-9a-f]{40}")) {
			int idx = s.optInt("fileIdx", -1);
			key = 't' + hash + '/' + idx;
			res = TorrentFileSystem.getInstance().create(hash, idx, filename(s, title), trackers(s));
		} else {
			return null; // ytId / externalUrl streams can't be played inside Fermata.
		}

		String id = Ids.join(SCHEME, parent.getId(), key);
		String details = label(e);
		String ua = userAgent(s);
		return StremioBrowsable.cached((DefaultMediaLib) parent.getLib(), id, StreamItem.class,
				() -> new StreamItem(id, parent, res, title, details, poster, ua));
	}

	/** Stremio puts the release name and stats in "title" (or "description"), one per line. */
	private static String title(JSONObject s) {
		String t = s.optString("title", "");
		if (t.isEmpty()) t = s.optString("description", "");
		if (t.isEmpty()) t = s.optString("name", "Stream");
		return t.replace('\n', ' ').replaceAll("\\s+", " ").trim();
	}

	/** The add-on's short label, e.g. "Torrentio 1080p". */
	private static String label(StremioApi.StreamEntry e) {
		String n = e.stream.optString("name", "").replace('\n', ' ').trim();
		return n.isEmpty() ? e.addon.getName() : n;
	}

	@Nullable
	private static String filename(JSONObject s, String fallback) {
		JSONObject hints = s.optJSONObject("behaviorHints");
		String f = (hints != null) ? hints.optString("filename", "") : "";
		return f.isEmpty() ? fallback : f;
	}

	private static List<String> trackers(JSONObject s) {
		List<String> list = new ArrayList<>();
		JSONArray src = s.optJSONArray("sources");
		if (src == null) return list;
		for (int i = 0; i < src.length(); i++) {
			String v = src.optString(i, "");
			if (v.startsWith("tracker:")) list.add(v.substring("tracker:".length()));
		}
		return list;
	}

	@Nullable
	private static String userAgent(JSONObject s) {
		JSONObject hints = s.optJSONObject("behaviorHints");
		JSONObject proxy = (hints != null) ? hints.optJSONObject("proxyHeaders") : null;
		JSONObject req = (proxy != null) ? proxy.optJSONObject("request") : null;
		String ua = (req != null) ? req.optString("User-Agent", "") : "";
		return ua.isEmpty() ? null : ua;
	}

	@NonNull
	@Override
	public String getName() {
		return name;
	}

	@Override
	public boolean isVideo() {
		return true;
	}

	@NonNull
	@Override
	public FutureSupplier<Uri> getIconUri() {
		return (poster == null) ? completedNull() : completed(Uri.parse(poster));
	}

	/** Skip the default metadata probe: it would open the stream (or start the torrent). */
	@NonNull
	@Override
	protected FutureSupplier<MediaMetadataCompat> loadMeta() {
		return buildMeta(new MetadataBuilder());
	}

	@NonNull
	@Override
	protected FutureSupplier<MediaMetadataCompat> buildMeta(MetadataBuilder meta) {
		meta.putString(MediaMetadataCompat.METADATA_KEY_TITLE, name);
		meta.putString(MediaMetadataCompat.METADATA_KEY_ARTIST, details);
		BrowsableItem p = getParent();
		meta.putString(MediaMetadataCompat.METADATA_KEY_ALBUM, p.getName());
		if (poster != null) meta.setImageUri(poster);
		return super.buildMeta(meta);
	}

	@Override
	public String getOrigId() {
		String id = getId();
		if (id.startsWith(SCHEME)) return id;
		return id.substring(id.indexOf(SCHEME));
	}

	@Nullable
	@Override
	public String getUserAgent() {
		return userAgent;
	}
}
