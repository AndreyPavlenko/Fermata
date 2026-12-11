package me.aap.fermata.auto;

import android.content.Context;
import android.content.pm.PackageManager;
import android.util.Log;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.Properties;

import me.aap.fermata.BuildConfig;

/** Resolve layout symbols for the exact AA build before installing a hook. */
final class RailProfile {
	final ProjectionRegions regions;
	private final Properties names;
	final String rail, spacer, map, horizontalPanel, rightHandPanel, verticalPanel;

	RailProfile(ClassLoader loader, Properties names) throws ReflectiveOperationException {
		this.names = names;
		rail = name("rail", "rail");
		spacer = name("railSpacer", "rail_spacer");
		map = name("mapView", "map");
		horizontalPanel = name("horizontalPanel", "gh_coolwalk_facet_bar");
		rightHandPanel = name("rightHandPanel", "gh_coolwalk_facet_bar_rhd");
		verticalPanel = name("verticalPanel", "gh_coolwalk_vertical_facet_bar");
		regions = new ProjectionRegions(loader.loadClass(name("layout")), loader.loadClass(name("window")), this);
	}

	String name(String key) {
		return name(key, null);
	}

	String name(String key, String fallback) {
		String value = names.getProperty(key, fallback);
		if (value == null || value.isEmpty()) throw new IllegalArgumentException("Missing layout profile entry: " + key);
		return value;
	}

	static RailProfile forHost(Context host, int version) {
		var pm = host.getPackageManager();
		String player = BuildConfig.APPLICATION_ID;
		String companion = player + ".layoutprofiles";
		String[] sources = {player};
		try {
			if (pm.checkSignatures(player, companion) == PackageManager.SIGNATURE_MATCH &&
					pm.getPackageInfo(companion, 0).getLongVersionCode() >= BuildConfig.AA_BUNDLED_PROFILE_VERSION) {
				sources = new String[]{companion, player};
			}
		} catch (PackageManager.NameNotFoundException ignored) {
			// The bundled profiles also work while the companion is being replaced.
		}
		String exact = version + ".properties";
		for (String source : sources) {
			var profile = read(host, source, exact);
			if (profile != null) return profile;
		}
		// Daily builds can retain every symbol. Try the newest compatible mapping first.
		for (String source : sources) {
			try {
				String[] files = pm.getResourcesForApplication(source).getAssets().list(DIRECTORY);
				if (files == null) continue;
				Arrays.sort(files, Collections.reverseOrder());
				for (String file : files) {
					if (file.equals(exact) || !file.matches("[0-9]+\\.properties")) continue;
					var profile = read(host, source, file);
					if (profile != null) return profile;
				}
			} catch (PackageManager.NameNotFoundException | IOException ignored) {
				// An update or uninstall can replace the source between queries.
			}
		}
		Log.i("FermataRail", "No compatible layout profile for AA " + version);
		return null;
	}

	private static final String DIRECTORY = "aa-layout/v1";

	private static RailProfile read(Context host, String source, String file) {
		String path = DIRECTORY + "/" + file;
		try (var input = host.getPackageManager().getResourcesForApplication(source)
				.getAssets().open(path)) {
			var names = new Properties();
			names.load(new InputStreamReader(input, StandardCharsets.UTF_8));
			var profile = new RailProfile(host.getClassLoader(), names);
			Log.i("FermataRail", "Using " + file + " layout profile from " + source);
			return profile;
		} catch (FileNotFoundException | PackageManager.NameNotFoundException missing) {
			return null;
		} catch (IOException | ReflectiveOperationException | RuntimeException | LinkageError err) {
			Log.w("FermataRail", "Cannot use " + source + " layout profile " + file, err);
			return null;
		}
	}
}
