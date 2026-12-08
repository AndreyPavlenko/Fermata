package me.aap.fermata.provider;

import static android.content.ContentResolver.SCHEME_ANDROID_RESOURCE;
import static android.content.ContentResolver.SCHEME_CONTENT;
import static android.os.ParcelFileDescriptor.MODE_READ_ONLY;
import static android.util.Base64.URL_SAFE;
import static java.nio.charset.StandardCharsets.UTF_8;
import static android.util.Base64.NO_WRAP;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.util.Base64;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import java.security.KeyStore;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import javax.crypto.KeyGenerator;
import javax.crypto.Mac;
import javax.crypto.SecretKey;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.File;
import java.io.FileNotFoundException;

import me.aap.fermata.BuildConfig;
import me.aap.fermata.FermataApplication;
import me.aap.fermata.addon.AddonManager;
import me.aap.fermata.addon.FermataAddon;
import me.aap.fermata.addon.FermataContentAddon;
import me.aap.utils.io.FileUtils;
import me.aap.utils.log.Log;

/**
 * @author Andrey Pavlenko
 */
public class FermataContentProvider extends ContentProvider {
	private static final String IMG_PREF = "content://" + BuildConfig.APPLICATION_ID + "/image/";
	private static final String ADDON_PREF = "content://" + BuildConfig.APPLICATION_ID + "/addon/";

	private static final String KEY_ALIAS = "fermata-content-uri-v1";
	private static SecretKey shareKey;

	private static synchronized SecretKey shareKey() throws GeneralSecurityException, java.io.IOException {
		if (shareKey != null) return shareKey;
		var store = KeyStore.getInstance("AndroidKeyStore");
		store.load(null);
		shareKey = (SecretKey) store.getKey(KEY_ALIAS, null);
		if (shareKey == null) {
			var generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, "AndroidKeyStore");
			generator.init(new KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_SIGN)
					.setDigests(KeyProperties.DIGEST_SHA256).build());
			shareKey = generator.generateKey();
		}
		return shareKey;
	}

	private static byte[] signature(String uri) throws GeneralSecurityException, java.io.IOException {
		var mac = Mac.getInstance("HmacSHA256");
		mac.init(shareKey());
		return mac.doFinal(uri.getBytes(UTF_8));
	}

	private static Uri share(String uri) {
		try {
			return Uri.parse(uri).buildUpon().appendQueryParameter("sig",
					Base64.encodeToString(signature(uri), URL_SAFE | NO_WRAP)).build();
		} catch (GeneralSecurityException | java.io.IOException ex) {
			throw new IllegalStateException("Cannot create content share", ex);
		}
	}

	private static UriInfo sharedInfo(Uri uri) {
		if (!uri.isHierarchical() || !SCHEME_CONTENT.equals(uri.getScheme()) ||
				!BuildConfig.APPLICATION_ID.equals(uri.getAuthority())) return null;
		String sig = uri.getQueryParameter("sig");
		if (sig == null) return null;
		String target = uri.buildUpon().clearQuery().fragment(null).build().toString();
		try {
			if (!MessageDigest.isEqual(signature(target), Base64.decode(sig, URL_SAFE))) return null;
			return UriInfo.parse(target);
		} catch (GeneralSecurityException | java.io.IOException | IllegalArgumentException ex) {
			return null;
		}
	}

	public static boolean isSupportedFileScheme(String scheme) {
		if (scheme == null) return false;
		return switch (scheme) {
			case "http", "https", "file", SCHEME_CONTENT, SCHEME_ANDROID_RESOURCE -> true;
			default -> FermataApplication.get().getVfsManager().isSupportedScheme(scheme);
		};
	}

	public static Uri toImgUri(Uri uri) {
		var u = uri.toString();
		if (u.startsWith(IMG_PREF)) return uri;
		String enc = Base64.encodeToString(u.getBytes(UTF_8), URL_SAFE | NO_WRAP);
		return share(IMG_PREF + enc);
	}

	public static Uri toAddonUri(String addon, Uri uri, @Nullable String displayName) {
		var u = uri.toString();
		if (u.startsWith(ADDON_PREF)) return uri;
		String enc = Base64.encodeToString(u.getBytes(UTF_8), URL_SAFE | NO_WRAP);
		u = ADDON_PREF + addon + '/' + enc;
		if (displayName != null) u = u + '/' + Uri.encode(displayName);
		return share(u);
	}

	@Nullable
	public static String getOrigUri(String u) {
		var i = sharedInfo(Uri.parse(u));
		return (i == null) ? null : i.getUri().toString();
	}

	@Nullable
	@Override
	public String[] getStreamTypes(@NonNull Uri uri, @NonNull String mimeTypeFilter) {
		return new String[]{"image/*"};
	}

	@Nullable
	@Override
	public ParcelFileDescriptor openFile(@NonNull Uri uri, @NonNull String mode)
			throws FileNotFoundException {
		UriInfo info = sharedInfo(uri);
		if (info == null) throw new FileNotFoundException(uri.toString());
		String pref = info.getPref();

		if (pref.equals(IMG_PREF)) {
			Uri u = info.getUri();
			String s = u.getScheme();
			if (s == null) throw new FileNotFoundException(uri.toString());

			switch (s) {
				case "file" -> {
					return ParcelFileDescriptor.open(new File(u.getPath()), MODE_READ_ONLY);
				}
				case "http", "https" -> {
					try {
						return ParcelFileDescriptor.open(
								FermataApplication.get().getBitmapCache().downloadImage(u.toString()).get()
										.getLocalFile(), MODE_READ_ONLY);
					} catch (Exception ex) {
						String msg = "Failed to download image: " + u;
						Log.e(ex, msg);
						throw new FileNotFoundException(msg);
					}
				}
				case SCHEME_CONTENT, SCHEME_ANDROID_RESOURCE -> {
					return FermataApplication.get().getBitmapCache().openResourceImage(u);
				}
			}
		} else if (pref.equals(ADDON_PREF)) {
			return info.getAddon().openFile(info.getUri());
		}

		throw new FileNotFoundException(uri.toString());
	}

	@Override
	public boolean onCreate() {
		return true;
	}

	@Nullable
	@Override
	public Cursor query(@NonNull Uri uri, @Nullable String[] projection, @Nullable String selection,
											@Nullable String[] selectionArgs, @Nullable String sortOrder) {
		UriInfo info = sharedInfo(uri);
		if (info == null) return null;
		MatrixCursor c = new MatrixCursor(new String[]{"_display_name", "mime_type"});
		c.addRow(new Object[]{info.getDisplayName(), info.getType()});
		return c;
	}

	@Nullable
	@Override
	public String getType(@NonNull Uri uri) {
		UriInfo info = sharedInfo(uri);
		return (info == null) ? null : info.getType();
	}

	@Nullable
	@Override
	public Uri insert(@NonNull Uri uri, @Nullable ContentValues values) {
		return uri;
	}

	@Override
	public int delete(@NonNull Uri uri, @Nullable String selection,
										@Nullable String[] selectionArgs) {
		return 0;
	}

	@Override
	public int update(@NonNull Uri uri, @Nullable ContentValues values, @Nullable String selection,
										@Nullable String[] selectionArgs) {
		return 0;
	}

	private static final class UriInfo {
		private final Uri uri;
		private final String pref;
		private final String displayName;
		private final FermataContentAddon addon;

		private UriInfo(String uri, String pref, String displayName, FermataContentAddon addon) {
			this.uri = Uri.parse(uri);
			this.pref = pref;
			this.displayName = displayName;
			this.addon = addon;
		}

		@Nullable
		static UriInfo parse(Uri uri) {
			return parse(uri.toString());
		}

		static UriInfo parse(String uri) {
			if (uri.startsWith(IMG_PREF)) {
				return new UriInfo(
						new String(Base64.decode(uri.substring(IMG_PREF.length()), URL_SAFE), UTF_8),
						IMG_PREF, null, null);
			} else if (uri.startsWith(ADDON_PREF)) {
				int idx = uri.indexOf('/', ADDON_PREF.length());
				if (idx < 0) return null;
				String name = uri.substring(ADDON_PREF.length(), idx);
				FermataAddon a = AddonManager.get().getAddon(name);
				if (!(a instanceof FermataContentAddon)) return null;
				int end = uri.lastIndexOf('/');

				if (end == idx) {
					return new UriInfo(new String(Base64.decode(uri.substring(idx + 1), URL_SAFE), UTF_8),
							ADDON_PREF, null, (FermataContentAddon) a);
				} else {
					return new UriInfo(
							new String(Base64.decode(uri.substring(idx + 1, end), URL_SAFE), UTF_8),
							ADDON_PREF, Uri.decode(uri.substring(end + 1)), (FermataContentAddon) a);
				}
			}

			return null;
		}

		public Uri getUri() {
			return uri;
		}

		public String getPref() {
			return pref;
		}

		public String getDisplayName() {
			if (displayName != null) return displayName;
			String u = uri.toString();
			int idx = u.lastIndexOf('/');
			return (idx < 0) ? null : u.substring(idx + 1);
		}

		public String getType() {
			return (addon != null) ? addon.getFileType(uri, getDisplayName()) :
					FileUtils.getMimeType(uri.getPath());
		}

		public FermataContentAddon getAddon() {
			return addon;
		}
	}
}
