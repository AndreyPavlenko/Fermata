package me.aap.fermata.addon.stremio;

import static me.aap.utils.async.Completed.completed;

import android.net.Uri;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import me.aap.fermata.media.lib.BrowsableItemBase;
import me.aap.fermata.media.lib.DefaultMediaLib;
import me.aap.fermata.media.lib.MediaLib;
import me.aap.fermata.media.lib.MediaLib.Item;
import me.aap.utils.async.FutureSupplier;
import me.aap.utils.function.BooleanSupplier;
import me.aap.utils.function.Supplier;
import me.aap.utils.log.Log;
import me.aap.utils.pref.PreferenceStore;

/**
 * Root of the Stremio tree: the add-ons from the signed-in Stremio account plus any added by URL.
 * Only add-ons with browsable catalogs are shown; stream-only add-ons (e.g. torrent indexers)
 * are used behind the scenes when listing streams, exactly like the Stremio app.
 */
public class StremioRootItem extends BrowsableItemBase implements StremioItem {
	public static final String ID = "Stremio";
	static final String CINEMETA = "https://v3-cinemeta.strem.io/manifest.json";
	private static final Pref<Supplier<String>> AUTH_KEY =
			Pref.s("STREMIO_AUTH_KEY", "").withInheritance(false);
	private static final Pref<Supplier<String>> ADDONS =
			Pref.s("STREMIO_ADDONS", "[]").withInheritance(false);
	private static final Pref<BooleanSupplier> INITIALIZED =
			Pref.b("STREMIO_INITIALIZED", false).withInheritance(false);
	private final DefaultMediaLib lib;
	private volatile List<Addon> addons;

	public StremioRootItem(DefaultMediaLib lib) {
		super(ID, null, null);
		this.lib = lib;
	}

	// ---- Item dispatch ----

	@Nullable
	public FutureSupplier<? extends Item> getItem(@Nullable String scheme, String id) {
		if (scheme == null) return ID.equals(id) ? completed(this) : null;

		return switch (scheme) {
			case AddonItem.SCHEME -> AddonItem.create(this, id);
			case CatalogItem.SCHEME -> CatalogItem.create(this, id);
			case SearchItem.SCHEME -> SearchItem.create(this, id);
			case MetaItem.SCHEME -> MetaItem.create(this, id);
			case SeasonItem.SCHEME -> SeasonItem.create(this, id);
			case EpisodeItem.SCHEME -> EpisodeItem.create(this, id);
			case StreamItem.SCHEME -> StreamItem.create(this, id);
			default -> null;
		};
	}

	// ---- Account / add-ons ----

	public boolean isSignedIn() {
		return !getStringPref(AUTH_KEY).isEmpty();
	}

	/** Signs in with email/password and imports the account's add-on collection. */
	public FutureSupplier<Integer> signIn(String email, String password) {
		return StremioApi.login(email, password).main().then(this::signInWithKey);
	}

	/**
	 * Signs in with an existing auth key (for accounts that use Google/Facebook/Apple sign-in,
	 * which have no password). The key is the only credential kept on the device.
	 */
	public FutureSupplier<Integer> signInWithKey(String authKey) {
		String key = authKey.trim();
		return StremioApi.addonCollection(key).main().map(list -> {
			applyStringPref(AUTH_KEY, key);
			setAddons(merge(list, getAddons()));
			return list.size();
		});
	}

	/** Re-imports the add-on collection from the Stremio account. */
	public FutureSupplier<Integer> sync() {
		String key = getStringPref(AUTH_KEY);
		if (key.isEmpty()) return completed(0);
		return signInWithKey(key);
	}

	/** Forgets the auth key and the account's add-ons; manually added add-ons are kept. */
	public void signOut() {
		applyStringPref(AUTH_KEY, "");
		List<Addon> local = new ArrayList<>();
		for (Addon a : getAddons()) if (a.local) local.add(a);
		setAddons(local);
	}

	public FutureSupplier<Void> addAddon(String url) {
		return StremioApi.fetchAddon(url).main().map(a -> {
			List<Addon> list = new ArrayList<>(getAddons());
			list.remove(a);
			list.add(a);
			setAddons(list);
			return null;
		});
	}

	public void removeAddon(String addonId) {
		List<Addon> list = new ArrayList<>(getAddons());
		for (int i = 0; i < list.size(); i++) {
			if (list.get(i).getId().equals(addonId)) {
				list.remove(i);
				break;
			}
		}
		setAddons(list);
	}

	/** Account add-ons first (in the account's order), then local ones not in the account. */
	private static List<Addon> merge(List<Addon> account, List<Addon> current) {
		List<Addon> result = new ArrayList<>(account);
		for (Addon a : current) if (a.local && !result.contains(a)) result.add(a);
		return result;
	}

	List<Addon> getAddons() {
		List<Addon> list = addons;
		if (list != null) return list;

		list = new ArrayList<>();
		try {
			JSONArray arr = new JSONArray(getStringPref(ADDONS));
			for (int i = 0; i < arr.length(); i++) {
				JSONObject o = arr.optJSONObject(i);
				if (o != null) list.add(Addon.fromJson(o));
			}
		} catch (Exception ex) {
			Log.e(ex, "Failed to load Stremio add-ons");
		}
		return addons = Collections.unmodifiableList(list);
	}

	private void setAddons(List<Addon> list) {
		setAddons(list, true);
	}

	private void setAddons(List<Addon> list, boolean refresh) {
		JSONArray arr = new JSONArray();
		try {
			for (Addon a : list) arr.put(a.toJson());
		} catch (Exception ex) {
			Log.e(ex, "Failed to save Stremio add-ons");
		}
		addons = Collections.unmodifiableList(new ArrayList<>(list));
		applyStringPref(ADDONS, arr.toString());
		StremioApi.clearCache();
		if (refresh) refresh();
	}

	@Nullable
	Addon findAddon(String addonId) {
		for (Addon a : getAddons()) if (a.getId().equals(addonId)) return a;
		return null;
	}

	List<Addon> streamAddons(String type, String id) {
		List<Addon> list = new ArrayList<>();
		for (Addon a : getAddons()) if (a.supports("stream", type, id)) list.add(a);
		return list;
	}

	/** Fetches full metadata, trying the preferred add-on first, then any add-on serving "meta". */
	FutureSupplier<JSONObject> fetchMeta(String type, String id, @Nullable String preferredAddonId) {
		List<Addon> list = new ArrayList<>();
		for (Addon a : getAddons()) {
			if (!a.supports("meta", type, id)) continue;
			if (a.getId().equals(preferredAddonId)) list.add(0, a);
			else list.add(a);
		}

		return StremioApi.async(() -> {
			for (Addon a : list) {
				try {
					JSONObject m = StremioApi.metaSync(a, type, id);
					if (m != null) return m;
				} catch (Exception ex) {
					Log.w(ex, "Stremio meta request failed: ", a.getName());
				}
			}
			return null;
		});
	}

	// ---- BrowsableItem ----

	@Override
	protected FutureSupplier<List<Item>> listChildren() {
		if (!getBooleanPref(INITIALIZED)) {
			// First run: start with Stremio's official catalog so there is something to browse.
			applyBooleanPref(INITIALIZED, true);
			if (getAddons().isEmpty()) {
				return StremioApi.fetchAddon(CINEMETA).main().map(a -> {
					setAddons(Collections.singletonList(a), false);
					return buildChildren();
				}).ifFail(err -> {
					Log.e(err, "Failed to add Cinemeta");
					return buildChildren();
				});
			}
		}
		return completed(buildChildren());
	}

	private List<Item> buildChildren() {
		List<Item> children = new ArrayList<>();
		for (Addon a : getAddons()) {
			if (!a.getBrowsableCatalogs().isEmpty()) children.add(AddonItem.get(this, a));
		}
		return children;
	}

	@Override
	protected FutureSupplier<String> buildTitle() {
		return completed(getLib().getContext().getString(me.aap.fermata.R.string.addon_name_stremio));
	}

	@Override
	protected FutureSupplier<String> buildSubtitle() {
		android.content.Context ctx = getLib().getContext();
		return completed(isSignedIn() ? ctx.getString(R.string.stremio_addons_count, getAddons().size())
				: ctx.getString(R.string.stremio_not_signed_in));
	}

	@NonNull
	@Override
	public String getName() {
		return getLib().getContext().getString(me.aap.fermata.R.string.addon_name_stremio);
	}

	@Override
	public int getIcon() {
		return me.aap.fermata.R.drawable.stremio;
	}

	@NonNull
	@Override
	public FutureSupplier<Uri> getIconUri() {
		return me.aap.utils.async.Completed.completedNull();
	}

	@NonNull
	@Override
	public DefaultMediaLib getLib() {
		return lib;
	}

	@Override
	public MediaLib.BrowsableItem getParent() {
		return null;
	}

	@NonNull
	@Override
	public PreferenceStore getParentPreferenceStore() {
		return getLib();
	}

	@NonNull
	@Override
	public MediaLib.BrowsableItem getRoot() {
		return this;
	}

	@Override
	public boolean sortChildrenEnabled() {
		return false;
	}

	@Override
	public boolean getTitleSeqNumPref() {
		return false;
	}
}
