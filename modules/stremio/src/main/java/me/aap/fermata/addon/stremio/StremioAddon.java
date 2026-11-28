package me.aap.fermata.addon.stremio;

import androidx.annotation.IdRes;
import androidx.annotation.Keep;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import me.aap.fermata.FermataApplication;
import me.aap.fermata.addon.AddonInfo;
import me.aap.fermata.addon.FermataAddon;
import me.aap.fermata.addon.MediaLibAddon;
import me.aap.fermata.addon.stremio.torrent.TorrentFileSystem;
import me.aap.fermata.media.lib.DefaultMediaLib;
import me.aap.fermata.media.lib.MediaLib.Item;
import me.aap.utils.async.FutureSupplier;
import me.aap.utils.ui.fragment.ActivityFragment;

/**
 * Stremio client add-on: Stremio account sign-in, the account's add-ons, catalogs, series and
 * streams, with HTTP and torrent playback.
 */
@Keep
@SuppressWarnings("unused")
public class StremioAddon implements MediaLibAddon {
	@NonNull
	private static final AddonInfo info = FermataAddon.findAddonInfo(StremioAddon.class.getName());
	private static boolean mounted;
	private static StremioRootItem root;

	public StremioAddon() {
		mountTorrentFs();
	}

	/** Lets Fermata's local HTTP server resolve torrent resources for the player. */
	static synchronized void mountTorrentFs() {
		if (mounted) return;
		FermataApplication.get().getVfsManager().mount(TorrentFileSystem.getInstance());
		mounted = true;
	}

	@IdRes
	@Override
	public int getAddonId() {
		return me.aap.fermata.R.id.stremio_fragment;
	}

	@NonNull
	@Override
	public AddonInfo getInfo() {
		return info;
	}

	@NonNull
	@Override
	public ActivityFragment createFragment() {
		return new StremioFragment();
	}

	@Override
	public boolean isSupportedItem(Item i) {
		return i instanceof StremioItem;
	}

	public StremioRootItem getRootItem(DefaultMediaLib lib) {
		if ((root == null) || (root.getLib() != lib)) root = new StremioRootItem(lib);
		return root;
	}

	@Nullable
	@Override
	public FutureSupplier<? extends Item> getItem(DefaultMediaLib lib, @Nullable String scheme,
																								String id) {
		return getRootItem(lib).getItem(scheme, id);
	}
}
