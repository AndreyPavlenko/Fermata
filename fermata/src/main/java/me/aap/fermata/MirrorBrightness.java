package me.aap.fermata;

import android.content.Context;
import android.provider.Settings;

import me.aap.fermata.ui.activity.MainActivityPrefs;
import me.aap.utils.log.Log;

import static android.provider.Settings.System.SCREEN_BRIGHTNESS;
import static android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE;
import static android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL;

/** Independent mirror sessions may briefly overlap during a change of mode. */
public final class MirrorBrightness {
	private static final int MINIMUM = 1;
	private static int users;
	private boolean active;

	public void dim(Context context) {
		synchronized (MirrorBrightness.class) {
			if (active || !MainActivityPrefs.get().getBooleanPref(MainActivityPrefs.MIRROR_DIM_DISPLAY)
					|| !Settings.System.canWrite(context)) return;
			if (users == 0) {
				var cr = context.getContentResolver();
				var backup = context.getSharedPreferences("mirror_brightness_backup", Context.MODE_PRIVATE);
				try {
					restore(context);
					if (backup.contains("level")) return;
					int level = Settings.System.getInt(cr, SCREEN_BRIGHTNESS);
					int mode = Settings.System.getInt(cr, SCREEN_BRIGHTNESS_MODE);
					if (!backup.edit().putInt("level", level).putInt("mode", mode).commit()) return;
					if (!Settings.System.putInt(cr, SCREEN_BRIGHTNESS_MODE, SCREEN_BRIGHTNESS_MODE_MANUAL)
							|| !Settings.System.putInt(cr, SCREEN_BRIGHTNESS, MINIMUM)) {
						restore(context);
						return;
					}
				} catch (SecurityException | Settings.SettingNotFoundException err) {
					Log.w(err, "Could not dim phone display");
					restore(context);
					return;
				}
			}
			users++;
			active = true;
		}
	}

	public void release(Context context) {
		synchronized (MirrorBrightness.class) {
			if (!active) return;
			active = false;
			if (--users == 0) restore(context);
		}
	}

	public static synchronized void restore(Context context) {
		var backup = context.getSharedPreferences("mirror_brightness_backup", Context.MODE_PRIVATE);
		if (users != 0 || !backup.contains("level") || !Settings.System.canWrite(context)) return;
		var cr = context.getContentResolver();
		try {
			if (Settings.System.getInt(cr, SCREEN_BRIGHTNESS_MODE, -1) == SCREEN_BRIGHTNESS_MODE_MANUAL) {
				if (Settings.System.getInt(cr, SCREEN_BRIGHTNESS, -1) == MINIMUM &&
						!Settings.System.putInt(cr, SCREEN_BRIGHTNESS, backup.getInt("level", MINIMUM))) return;
				if (!Settings.System.putInt(cr, SCREEN_BRIGHTNESS_MODE, backup.getInt("mode", SCREEN_BRIGHTNESS_MODE_MANUAL))) return;
			}
			backup.edit().clear().commit();
		} catch (SecurityException err) {
			Log.w(err, "Could not restore phone brightness");
		}
	}
}
