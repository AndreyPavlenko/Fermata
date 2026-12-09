package me.aap.fermata.auto;

import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.ResultReceiver;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.util.Collections;
import java.util.Locale;
import java.util.Set;
import java.util.WeakHashMap;

/** The visible controls and the rectangles AA reserves for them are separate layouts. */
final class RailLayout {
	private static final String HANDLE = "me.aap.fermata.RAIL_HANDLE";
	private final WeakHashMap<FrameLayout, Boolean> panels = new WeakHashMap<>();
	private final Set<View> hiddenControls = Collections.newSetFromMap(new WeakHashMap<>());
	private ResultReceiver toggle;
	private boolean collapsed;

	private final String rail;

	RailLayout(String rail) {
		this.rail = rail;
	}

	void panel(FrameLayout root, boolean vertical) {
		if (panels.put(root, vertical) == null) {
			root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
				int old = vertical ? or - ol : ob - ot;
				int size = vertical ? r - l : b - t;
				int grip = dp(root, 20);
				if (old > 0 && old <= grip && size > grip) root.post(() -> {
					View controls = named(root, rail);
					if (controls != null) {
						controls.requestLayout();
						controls.invalidate();
					}
				});
			});
		}
		drawPanel(root, vertical);
	}

	void update(ResultReceiver receiver, boolean hide) {
		boolean changed = (toggle == null) != (receiver == null) || collapsed != (receiver != null && hide);
		toggle = receiver;
		collapsed = receiver != null && hide;
		if (!changed) return;
		for (var entry : panels.entrySet()) drawPanel(entry.getKey(), entry.getValue());
	}

	private void drawPanel(FrameLayout root, boolean vertical) {
		View controls = named(root, rail);
		if (controls == null || controls == root) return;
		TextView grip = root.findViewWithTag(HANDLE);
		if (collapsed) {
			if (controls.getVisibility() == View.VISIBLE) {
				hiddenControls.add(controls);
				controls.setVisibility(View.INVISIBLE);
			}
		} else if (hiddenControls.remove(controls) && controls.getVisibility() == View.INVISIBLE) {
			controls.setVisibility(View.VISIBLE);
		}
		if (toggle == null) {
			if (grip != null) root.removeView(grip);
			return;
		}
		if (grip == null) {
			grip = new TextView(root.getContext());
			grip.setTag(HANDLE);
			grip.setFocusable(true);
			grip.setAlpha(0.5f);
			grip.setGravity(Gravity.CENTER);
			grip.setTextSize(15);
			grip.setTextColor(Color.WHITE);
			var bg = new GradientDrawable();
			bg.setColor(0xff30445a);
			bg.setCornerRadius(dp(root, 9));
			grip.setBackground(bg);
			grip.setOnClickListener(v -> {
				if (toggle != null) toggle.send(collapsed ? 0 : 1, null);
			});
			root.addView(grip);
		}
		int thickness = dp(root, 20), length = dp(root, collapsed ? 56 : 32);
		boolean german = Locale.getDefault().getLanguage().equals("de");
		grip.setContentDescription(collapsed ? (german ? "AA-Leiste einblenden" : "Show AA bar")
				: (german ? "AA-Leiste einklappen" : "Collapse AA bar"));
		grip.setText(collapsed ? "+" : "−");
		grip.setLayoutParams(new FrameLayout.LayoutParams(vertical ? thickness : length,
				vertical ? length : thickness, collapsed ? Gravity.CENTER : Gravity.BOTTOM | Gravity.END));
	}

	private static int dp(View v, int value) {
		return Math.round(v.getResources().getDisplayMetrics().density * value);
	}

	private static View named(View root, String name) {
		var res = root.getResources();
		int id = res.getIdentifier(name, "id", root.getContext().getPackageName());
		return id == 0 ? null : root.findViewById(id);
	}
}
