package me.aap.fermata.ui.activity;

import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;
import android.util.Log;

import androidx.core.content.FileProvider;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.concurrent.TimeUnit;

import me.aap.fermata.BuildConfig;
import me.aap.fermata.FermataApplication;
import me.aap.utils.app.App;

/** Checks on the phone only. Android's installer owns confirmation and update authorization. */
final class ProfileUpdates {
	private static final String REPO = BuildConfig.AA_PROFILE_REPOSITORY;
	private static final String PACKAGE = BuildConfig.APPLICATION_ID + ".layoutprofiles";
	private static final String NEXT = "aa_profiles_next_check";
	private static boolean checking;

	static void check(MainActivity activity) {
		if (REPO.isEmpty() || checking || !MainActivityPrefs.get().getBooleanPref(MainActivityPrefs.CHECK_UPDATES))
			return;
		var prefs = activity.getPreferences(0);
		long delay = prefs.getLong(NEXT, 0) - System.currentTimeMillis();
		if (delay > 0 && delay <= TimeUnit.DAYS.toMillis(1)) return;
		checking = true;
		App.get().getExecutor().execute(() -> {
			try {
				File apk = fetch(activity);
				activity.runOnUiThread(() -> {
					checking = false;
					if (apk != null && (activity.isFinishing() || activity.isDestroyed() ||
							!activity.hasWindowFocus() || FermataApplication.get().isMirroringMode())) return;
					prefs.edit().putLong(NEXT, System.currentTimeMillis() + TimeUnit.DAYS.toMillis(1)).apply();
					if (apk == null) return;
					Uri uri = FileProvider.getUriForFile(activity, BuildConfig.APPLICATION_ID + ".FileProvider", apk);
					try {
						activity.startActivity(new Intent(Intent.ACTION_VIEW)
								.setDataAndType(uri, "application/vnd.android.package-archive")
								.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
					} catch (RuntimeException e) {
						Log.w("FermataRail", "Could not open the profile installer", e);
					}
				});
			} catch (Exception e) {
				Log.w("FermataRail", "Profile update check failed", e);
				activity.runOnUiThread(() -> {
					checking = false;
					prefs.edit().putLong(NEXT, System.currentTimeMillis() + TimeUnit.HOURS.toMillis(1)).apply();
				});
			}
		});
	}

	private static File fetch(MainActivity activity) throws Exception {
		var index = new ByteArrayOutputStream();
		download("https://raw.githubusercontent.com/" + REPO + "/master/layout-profiles/version.txt", index, 32);
		int version = Integer.parseInt(index.toString(StandardCharsets.US_ASCII.name()).trim());
		if (version <= 0) throw new IOException("Invalid profile version");
		PackageManager pm = activity.getPackageManager();
		try {
			if (pm.getPackageInfo(PACKAGE, 0).getLongVersionCode() >= version) return null;
		} catch (PackageManager.NameNotFoundException missing) {
			// First install follows the same verification path as an update.
		}
		File dir = new File(activity.getCacheDir(), "updates");
		if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Cannot create update cache");
		File apk = File.createTempFile("aa-profile-", ".apk", dir);
		try {
			try (var out = new FileOutputStream(apk)) {
				download("https://github.com/" + REPO + "/releases/download/layout-profiles-" + version +
						"/fermata-layout-profiles.apk", out, 4 * 1024 * 1024);
			}
			PackageInfo file = pm.getPackageArchiveInfo(apk.getPath(), PackageManager.GET_SIGNING_CERTIFICATES);
			PackageInfo player = pm.getPackageInfo(BuildConfig.APPLICATION_ID, PackageManager.GET_SIGNING_CERTIFICATES);
			if (file == null || !PACKAGE.equals(file.packageName) || file.getLongVersionCode() != version ||
					file.signingInfo == null || player.signingInfo == null) throw new IOException("Invalid profile APK");
			Signature[] expected = player.signingInfo.getApkContentsSigners();
			if (expected.length == 0 || !new HashSet<>(Arrays.asList(expected)).equals(
					new HashSet<>(Arrays.asList(file.signingInfo.getApkContentsSigners()))))
				throw new IOException("Profile APK signer differs from Fermata");
			File ready = new File(dir, "aa-layout-profiles.apk");
			if (!apk.renameTo(ready)) throw new IOException("Cannot publish verified profile APK");
			return ready;
		} finally {
			if (apk.exists() && !apk.delete()) Log.w("FermataRail", "Could not remove temporary profile download");
		}
	}

	private static void download(String url, OutputStream out, int limit) throws IOException {
		HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
		connection.setConnectTimeout(10000);
		connection.setReadTimeout(15000);
		try {
			if (connection.getResponseCode() != 200) throw new IOException("HTTP " + connection.getResponseCode());
			try (var in = connection.getInputStream()) {
				byte[] buf = new byte[8192];
				for (int n; (n = in.read(buf)) != -1;) {
					if ((limit -= n) < 0) throw new IOException("Profile download exceeds size limit");
					out.write(buf, 0, n);
				}
			}
		} finally {
			connection.disconnect();
		}
	}
}
