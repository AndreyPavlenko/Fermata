package me.aap.fermata.auto;

import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ResultReceiver;
import android.os.SystemClock;

import androidx.annotation.NonNull;
import androidx.car.app.Screen;
import androidx.car.app.model.Action;
import androidx.car.app.model.ActionStrip;
import androidx.car.app.model.CarIcon;
import androidx.car.app.model.MessageTemplate;
import androidx.core.graphics.drawable.IconCompat;
import androidx.lifecycle.DefaultLifecycleObserver;
import androidx.lifecycle.LifecycleOwner;

import java.util.Collections;
import java.util.WeakHashMap;
import java.util.HashSet;
import java.util.Set;

import me.aap.fermata.BuildConfig;
import me.aap.fermata.FermataApplication;
import me.aap.fermata.R;
import me.aap.fermata.ui.activity.MainActivityPrefs;
import me.aap.utils.log.Log;

/** Only foreground car screens can enable the host's temporary rail control. */
final class RailSession {
	static final String ACTION = BuildConfig.APPLICATION_ID + ".RAIL_SESSION";
	static final String PERMISSION = BuildConfig.APPLICATION_ID + ".permission.RAIL_SESSION";
	static final String HOST = "com.google.android.projection.gearhead";
	private static final Handler main = new Handler(Looper.getMainLooper());
	private static final Set<Object> screens = new HashSet<>();
	private static ResultReceiver toggle;
	private static boolean collapsed, hideCompletely, hostReady;
	private static int publishedRadius = 100;
	// Restore the host immediately on exit, but retain the user's choice across a brief interruption.
	private static final long RETURN_WINDOW_MS = 90_000;
	private static long lastExit;
	private static Boolean manualCollapse;
	static final int HOST_READY = 2;

	static MessageTemplate message(Screen screen, String text, Runnable restart) {
		var builder = new MessageTemplate.Builder(text).setHeaderAction(Action.APP_ICON);
		if (restart != null) builder.addAction(new Action.Builder()
				.setTitle(screen.getCarContext().getString(R.string.restart))
				.setOnClickListener(restart::run).build());
		Action action = railAction(screen);
		if (action != null) builder.addAction(new Action.Builder(action)
				.setTitle(screen.getCarContext().getString(R.string.aa_rail_toggle)).build());
		return builder.build();
	}

	private static boolean controlAvailable() {
		return hostReady && toggle != null && MainActivityPrefs.get().getBooleanPref(MainActivityPrefs.AA_RAIL_HANDLE);
	}

	private static void toggleFrom(Screen screen) {
		if (!controlAvailable() || !screens.contains(screen)) return;
		Log.i("AA rail: toggle from ", screen.getClass().getSimpleName());
		setCollapsed(!collapsed, !collapsed);
	}

	private static Action railAction(Screen screen) {
		if (!controlAvailable()) return null;
		return new Action.Builder().setIcon(new CarIcon.Builder(IconCompat.createWithResource(
				screen.getCarContext(), R.drawable.aa_rail)).build())
				.setOnClickListener(() -> toggleFrom(screen)).build();
	}

	private static final Set<Screen> expanded = Collections.newSetFromMap(new WeakHashMap<>());

	static ActionStrip actions(Screen screen, Action... navigation) {
		var builder = new ActionStrip.Builder();
		if (MainActivityPrefs.get().getBooleanPref(MainActivityPrefs.AA_COMPACT_CONTROLS)) {
			builder.addAction(new Action.Builder().setIcon(new CarIcon.Builder(IconCompat.createWithResource(
					screen.getCarContext(), R.drawable.car_control_menu)).build()).setOnClickListener(() -> {
				if (!expanded.remove(screen)) expanded.add(screen);
				screen.invalidate();
			}).build());
			if (!expanded.contains(screen)) return builder.build();
		}
		for (Action item : navigation) builder.addAction(item);
		Action action = railAction(screen);
		if (action != null) builder.addAction(action);
		return builder.build();
	}

	private static void setCollapsed(boolean hide, boolean fully) {
		manualCollapse = hide;
		collapsed = hide;
		hideCompletely = fully;
		relayoutUntil = SystemClock.uptimeMillis() + RELAYOUT_GRACE_MS;
		Log.i("AA rail: requested collapsed=", hide, ", fully hidden=", fully);
		publish();
	}

	// AA can pause and recreate the projection screen while applying the resized bounds.
	private static final long RELAYOUT_GRACE_MS = 2500;
	private static long relayoutUntil;
	private static final Runnable heartbeat = RailSession::publish;

	static void observe(Screen screen) {
		observe(screen, false);
	}

	static void observe(Screen screen, boolean editor) {
		if (editor) relayoutUntil = SystemClock.uptimeMillis() + RELAYOUT_GRACE_MS;
		screen.getLifecycle().addObserver(new DefaultLifecycleObserver() {
			@Override
			public void onResume(@NonNull LifecycleOwner owner) {
				visible(screen, true);
			}

			@Override
			public void onPause(@NonNull LifecycleOwner owner) {
				if (editor) relayoutUntil = SystemClock.uptimeMillis() + RELAYOUT_GRACE_MS;
				visible(screen, false);
			}
		});
	}

	static void visible(Object screen, boolean visible) {
		if (!(visible ? screens.add(screen) : screens.remove(screen))) return;
		publish();
	}

	private static void publish() {
		main.removeCallbacks(heartbeat);
		// A regular car activity can resume before the previous FS screen pauses.
		// Restore AA's split layout immediately, even during the resize grace period.
		boolean template = !screens.isEmpty();
		for (Object screen : screens) {
			if (!(screen instanceof Screen)) {
				template = false;
				break;
			}
		}
		int radius = template ? MainActivityPrefs.get().getIntPref(MainActivityPrefs.AA_CORNER_RADIUS_PERCENT) : 100;
		boolean active = template && MainActivityPrefs.get().getBooleanPref(MainActivityPrefs.AA_RAIL_HANDLE);
		if (template && radius != publishedRadius) relayoutUntil = SystemClock.uptimeMillis() + RELAYOUT_GRACE_MS;
		if (screens.isEmpty() && (toggle != null || publishedRadius != 100) && SystemClock.uptimeMillis() < relayoutUntil) {
			Log.i("AA rail: waiting for screen after relayout");
			main.postAtTime(heartbeat, relayoutUntil);
			return;
		}
		publishedRadius = radius;

		if (!active) {
			if (!screens.isEmpty()) manualCollapse = null;
			if (toggle != null) lastExit = SystemClock.elapsedRealtime();
			hostReady = false;
			hideCompletely = false;
			if (collapsed) Log.i("AA rail: restoring on session exit");
			if (radius == 100) relayoutUntil = 0;
			collapsed = false;
			toggle = null;
		} else if (toggle == null) {
			if (SystemClock.elapsedRealtime() - lastExit > RETURN_WINDOW_MS) manualCollapse = null;
			collapsed = manualCollapse != null ? manualCollapse
					: MainActivityPrefs.get().getBooleanPref(MainActivityPrefs.AA_RAIL_START_COLLAPSED);
			hideCompletely = collapsed;
			if (collapsed) relayoutUntil = SystemClock.uptimeMillis() + RELAYOUT_GRACE_MS;
			toggle = new ResultReceiver(main) {
				@Override
				protected void onReceiveResult(int result, Bundle unused) {
					if (toggle != this) return;
					if (result == HOST_READY) {
						if (hostReady) return;
						hostReady = true;
						publish();
						for (Object screen : screens) {
							if (screen instanceof Screen s) s.invalidate();
						}
					} else if (result == 0 || result == 1) {
						setCollapsed(result == 1, false);
					}
				}
			};
		}
		FermataApplication.get().sendBroadcast(new Intent(ACTION).setPackage(HOST)
				.putExtra("inAppControl", hostReady).putExtra("square", radius == 0).putExtra("cornerRadiusPercent", radius).putExtra("hideCompletely", hideCompletely)
				.putExtra("toggle", toggle).putExtra("collapsed", collapsed && hostReady));
		if (template) main.postDelayed(heartbeat, 4000);
	}
}
