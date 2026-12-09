package me.aap.fermata.auto;

import android.content.Context;
import android.content.pm.PackageManager;
import android.util.Log;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.Properties;

import me.aap.fermata.BuildConfig;

/** Resolve layout symbols for the exact AA build before installing a hook. */
final class RailProfile {
	final ProjectionRegions regions;
	final String buttonContext, buttonModel, buttonStyle;

	private RailProfile(ClassLoader loader, Properties names) throws ReflectiveOperationException {
		regions = new ProjectionRegions(loader.loadClass(symbol(names, "layout")),
				loader.loadClass(symbol(names, "window")), symbol(names, "collect"),
				symbol(names, "relayout"), symbol(names, "disconnect"), symbol(names, "cornerRadius", "e"));
		buttonContext = symbol(names, "buttonContext");
		buttonModel = symbol(names, "buttonModel");
		buttonStyle = symbol(names, "buttonStyle");
	}

	private static String symbol(Properties names, String key) {
		return symbol(names, key, null);
	}

	private static String symbol(Properties names, String key, String fallback) {
		String name = names.getProperty(key, fallback);
		if (name == null || !name.matches("[A-Za-z_$][A-Za-z_$0-9]*"))
			throw new IllegalArgumentException("Invalid layout profile entry: " + key);
		return name;
	}

	static RailProfile forHost(Context host, int version) {
		var pm = host.getPackageManager();
		String player = BuildConfig.APPLICATION_ID;
		String companion = player + ".layoutprofiles";
		String[] sources = pm.checkSignatures(player, companion) == PackageManager.SIGNATURE_MATCH
				? new String[]{companion, player} : new String[]{player};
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
			names.load(input);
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
