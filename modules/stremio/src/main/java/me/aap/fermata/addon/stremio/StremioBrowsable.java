package me.aap.fermata.addon.stremio;

import static me.aap.utils.async.Completed.completed;
import static me.aap.utils.async.Completed.completedNull;

import android.net.Uri;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import me.aap.fermata.media.lib.BrowsableItemBase;
import me.aap.fermata.media.lib.DefaultMediaLib;
import me.aap.fermata.media.lib.MediaLib.BrowsableItem;
import me.aap.fermata.media.lib.MediaLib.Item;
import me.aap.utils.async.FutureSupplier;

/**
 * Base for Stremio folders. Children are fetched lazily from the network, so the subtitle is
 * static text instead of the default child count (which would load every child).
 */
abstract class StremioBrowsable extends BrowsableItemBase implements StremioItem {
	private final String name;
	private final String subtitle;
	@Nullable
	private final String icon;

	StremioBrowsable(String id, BrowsableItem parent, String name, @Nullable String subtitle,
									 @Nullable String icon) {
		super(id, parent, null);
		this.name = name;
		this.subtitle = (subtitle == null) ? "" : subtitle;
		this.icon = icon;
	}

	/** Returns the cached item with this id, or creates it; the library rejects duplicate ids. */
	static <T extends Item> T cached(DefaultMediaLib lib, String id, Class<T> type,
																	 java.util.function.Supplier<T> create) {
		Item i = lib.getFromCache(id);
		return type.isInstance(i) ? type.cast(i) : create.get();
	}

	/** Rebuilds an item from its id by loading its parent and picking the matching child. */
	static <T extends Item> FutureSupplier<T> findChild(DefaultMediaLib lib, String parentId,
																										 String id, Class<T> type) {
		return lib.getItem(parentId).<T>then(p -> {
			if (!(p instanceof BrowsableItem)) return completedNull();
			return ((BrowsableItem) p).<Item>getUnsortedChildren().map(children -> {
				for (Item i : children) {
					if (id.equals(i.getId()) && type.isInstance(i)) return type.cast(i);
				}
				return null;
			});
		});
	}

	StremioRootItem getStremioRoot() {
		return (StremioRootItem) getRoot();
	}

	DefaultMediaLib getDefaultLib() {
		return (DefaultMediaLib) getLib();
	}

	@NonNull
	@Override
	public String getName() {
		return name;
	}

	@Override
	protected FutureSupplier<String> buildSubtitle() {
		return completed(subtitle);
	}

	@Override
	public int getIcon() {
		return me.aap.fermata.R.drawable.stremio;
	}

	@NonNull
	@Override
	public FutureSupplier<Uri> getIconUri() {
		return (icon == null) ? completedNull() : completed(Uri.parse(icon));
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
