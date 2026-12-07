package me.aap.fermata.ui.activity;

import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ResultReceiver;
import android.view.Display;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;

import me.aap.fermata.FermataApplication;
import me.aap.fermata.R;
import me.aap.fermata.auto.ModuleProbe;
import rikka.shizuku.Shizuku;

final class ModuleNotice {
	private static final String CHECKED = "aa_optional_modules_checked";
	private static final Set<MainActivity> pending = Collections.newSetFromMap(new WeakHashMap<>());

	static void check(MainActivity activity) {
		var prefs = activity.getPreferences(0);
		if (activity.getWindowManager().getDefaultDisplay().getDisplayId() != Display.DEFAULT_DISPLAY) return;
		if (prefs.getBoolean(CHECKED, false)) {
			ProfileUpdates.check(activity);
			return;
		}
		if (!pending.add(activity)) return;

		var main = new Handler(Looper.getMainLooper());
		var host = new ResultReceiver(main) {
			boolean ready;
			@Override protected void onReceiveResult(int code, Bundle data) {
				ready = code == ModuleProbe.READY;
			}
		};
		activity.sendBroadcast(new Intent(ModuleProbe.ACTION).setPackage(ModuleProbe.HOST)
				.putExtra(ModuleProbe.REPLY, host));
		main.postDelayed(() -> {
			pending.remove(activity);
			if (activity.isFinishing() || activity.isDestroyed() || !activity.hasWindowFocus()
					|| FermataApplication.get().isMirroringMode() || prefs.getBoolean(CHECKED, false)) return;
			var messages = new ArrayList<String>(2);
			int shizuku = shizukuMessage();
			if (shizuku != 0) messages.add(activity.getString(shizuku));
			if (!host.ready) messages.add(activity.getString(R.string.xposed_unconfirmed));
			if (!messages.isEmpty()) new AlertDialog.Builder(activity)
					.setTitle(R.string.interface_prefs_aa)
					.setMessage(android.text.TextUtils.join("\n\n", messages))
					.setPositiveButton(android.R.string.ok, null).show();
			prefs.edit().putBoolean(CHECKED, true).apply();
			if (messages.isEmpty()) ProfileUpdates.check(activity);
		}, 1200);
	}

	private static int shizukuMessage() {
		try {
			if (Shizuku.pingBinder()) return Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
					? 0 : R.string.desktop_permission;
		} catch (RuntimeException ignored) {
			// The provider can stop between the binder and permission checks.
		}
		return R.string.desktop_start_shizuku;
	}
}
