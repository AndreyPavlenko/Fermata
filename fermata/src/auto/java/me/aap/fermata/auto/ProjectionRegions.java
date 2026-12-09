package me.aap.fermata.auto;

import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;
import java.util.WeakHashMap;

/** AA measures its display model off-window, then snapshots the results for projection. */
final class ProjectionRegions {
	final Method rebuild, disconnect, cornerRadius;
	private final Set<Object> appWindows;
	private boolean hideCompletely;
	private int radiusPercent = 100;
	synchronized int windowRadius(Object host, Object window, int original) throws IllegalAccessException {
		if (radiusPercent == 100 || original <= 0 || !primary.equals(displayId.get(host)) || !appWindows.contains(window)) return original;
		return (int) ((original * (long) radiusPercent + 50) / 100);
	}
	private final Method requestRelayout;
	private final Field root, displayId;
	private final Object primary;
	private final WeakHashMap<View, Integer> thickness = new WeakHashMap<>();
	private WeakReference<Object> owner = new WeakReference<>(null);
	private Rect insets;
	private WeakReference<View> unpaddedMap = new WeakReference<>(null);
	private final Rect mapPadding = new Rect();
	private Handler handler;
	private boolean collapsed;
	private int revision;

	final RailProfile profile;

	ProjectionRegions(Class<?> type, Class<?> window, RailProfile profile) throws ReflectiveOperationException {
		this.profile = profile;
		cornerRadius = type.getMethod(profile.name("cornerRadius", "e"), window);
		appWindows = new HashSet<>();
		// The runtime enum names survive field obfuscation on the supported builds.
		var constants = window.asSubclass(Enum.class).getEnumConstants();
		for (String role : new String[]{"ACTIVITY", "IMMERSIVE", "MAP", "MAP_COMPAT", "ACTIVITY_COMPAT"}) {
			String expected = profile.name("window." + role, role);
			for (Enum<?> entry : constants) {
				if (entry.name().equals(expected) && appWindows.add(entry)) break;
			}
		}
		if (appWindows.size() != 5) throw new NoSuchFieldException("Unexpected AA window roles");
		root = type.getField(profile.name("layoutRoot", "n"));
		displayId = type.getField(profile.name("displayId", "o"));
		primary = displayId.getType().getField(profile.name("primaryDisplay", "a")).get(null);
		rebuild = type.getMethod(profile.name("collect"), Rect.class);
		requestRelayout = type.getMethod(profile.name("relayout"));
		disconnect = type.getMethod(profile.name("disconnect"));
		if (!ViewGroup.class.isAssignableFrom(root.getType()) ||
				!displayId.getType().getName().equals(profile.name("displayIdType", "com.google.android.gms.car.display.CarDisplayId")) ||
				!displayId.getType().isInstance(primary) || cornerRadius.getReturnType() != int.class ||
				rebuild.getReturnType() != void.class || requestRelayout.getReturnType() != void.class ||
				disconnect.getReturnType() != void.class)
			throw new NoSuchMethodException("Unexpected AA display layout signatures");
	}

	synchronized void beforeRebuild(Object next, Rect currentInsets) throws IllegalAccessException {
		Looper looper = Looper.myLooper();
		if (!primary.equals(displayId.get(next))) return;
		if (looper == null) looper = Looper.getMainLooper();
		var model = (ViewGroup) root.get(next);
		if (model == null || model.getWidth() == 0 || model.getHeight() == 0) return;
		if (owner.get() != next || handler.getLooper() != looper) {
			owner = new WeakReference<>(next);
			handler = new Handler(looper);
		}
		insets = new Rect(currentInsets);
		apply(model);
	}

	/** Resize fixed axes only. Adjacent match-constraint regions expand in the same pass. */
	private boolean apply(ViewGroup model) {
		boolean changed = resize(model, profile.spacer);
		changed |= resize(model, profile.rail);
		changed |= updateMapPadding(model);
		if (!changed) return false;
		int w = model.getWidth(), h = model.getHeight();
		model.forceLayout();
		model.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
				View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
		model.layout(0, 0, w, h);
		return true;
	}

	// AA records this view's padding as the map window's decoration insets.
	// Keep the host's content/cutout insets and all dashboard controls intact.
	private boolean updateMapPadding(ViewGroup model) {
		int id = model.getResources().getIdentifier(profile.map, "id", RailSession.HOST);
		View map = id == 0 ? null : model.findViewById(id);
		View previous = unpaddedMap.get();
		boolean removing = collapsed && hideCompletely && map != null;
		boolean restored = false;
		if (previous != null && (!removing || previous != map)) {
			restoreMapPadding();
			restored = previous == map;
		}
		if (!removing || (map.getPaddingLeft() | map.getPaddingTop() |
				map.getPaddingRight() | map.getPaddingBottom()) == 0) return restored;
		mapPadding.set(map.getPaddingLeft(), map.getPaddingTop(), map.getPaddingRight(), map.getPaddingBottom());
		unpaddedMap = new WeakReference<>(map);
		map.setPadding(0, 0, 0, 0);
		return true;
	}

	private void restoreMapPadding() {
		View map = unpaddedMap.get();
		if (map != null) map.setPadding(mapPadding.left, mapPadding.top, mapPadding.right, mapPadding.bottom);
		unpaddedMap.clear();
	}

	private boolean resize(ViewGroup model, String name) {
		int id = model.getResources().getIdentifier(name, "id", RailSession.HOST);
		View v = id == 0 ? null : model.findViewById(id);
		if (v == null) return false;
		var lp = v.getLayoutParams();
		Integer original = thickness.get(v);
		if (original == null) {
			if (!collapsed) return false;
			if (lp.width > 0 && lp.height <= 0) original = lp.width;
			else if (lp.height > 0 && lp.width <= 0) original = -lp.height;
			else return false;
			thickness.put(v, original);
		}
		int grip = Math.round(model.getResources().getDisplayMetrics().density * 20);
		// The AA projection process rejects a window with zero width or height.
		int target = collapsed ? (hideCompletely ? 1 : Math.min(grip, Math.abs(original))) : Math.abs(original);
		if (!collapsed) thickness.remove(v);
		if (original > 0) {
			if (lp.width == target) return false;
			lp.width = target;
		} else {
			if (lp.height == target) return false;
			lp.height = target;
		}
		v.setLayoutParams(lp);
		return true;
	}

	synchronized void setAppearance(boolean hide, boolean fully, int percent) {
		percent = Math.max(0, Math.min(100, percent));
		if (collapsed == hide && hideCompletely == fully && radiusPercent == percent) {
			Object current = owner.get();
			if (current != null && hide) {
				int expected = revision;
				handler.post(() -> repairIfChanged(current, expected));
			}
			return;
		}
		hideCompletely = fully;
		radiusPercent = percent;
		collapsed = hide;
		Object current = owner.get();
		int expected = ++revision;
		if (current != null) handler.post(() -> refresh(current, expected));
	}

	private void repairIfChanged(Object current, int expected) {
		synchronized (this) {
			if (current != owner.get() || expected != revision) return;
			try {
				var model = (ViewGroup) root.get(current);
				if (model == null || model.getWidth() == 0 || model.getHeight() == 0 || !apply(model)) return;
			} catch (IllegalAccessException ex) {
				Log.w("FermataRail", "Could not check restored sidebar layout", ex);
				return;
			}
		}
		refresh(current, expected);
	}

	private void refresh(Object current, int expected) {
		Rect snapshot;
		boolean hide;
		synchronized (this) {
			if (current != owner.get() || revision != expected) return;
			snapshot = new Rect(insets);
			hide = collapsed;
		}
		try {
			// The collection hook first remeasures the live model. Then AA reads the
			// new bounds into its cache and asks the projection service to relayout.
			rebuild.invoke(current, snapshot);
			requestRelayout.invoke(current);
			Log.i("FermataRail", "Requested projection relayout, collapsed=" + hide);
		} catch (ReflectiveOperationException | RuntimeException err) {
			Log.w("FermataRail", "Could not refresh projection bounds", err);
		}
	}

	synchronized void disconnected(Object current) {
		if (owner.get() != current) return;
		owner.clear();
		handler = null;
		insets = null;
		restoreMapPadding();
		thickness.clear();
	}
}
