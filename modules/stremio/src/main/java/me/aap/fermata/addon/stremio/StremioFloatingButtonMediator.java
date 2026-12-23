package me.aap.fermata.addon.stremio;

import android.view.View;

import me.aap.fermata.ui.activity.MainActivityDelegate;
import me.aap.fermata.ui.fragment.FloatingButtonMediator;
import me.aap.utils.ui.fragment.ActivityFragment;
import me.aap.utils.ui.view.FloatingButton;

/**
 * On the Stremio root page the floating button opens the Stremio menu; elsewhere it goes back.
 */
class StremioFloatingButtonMediator extends FloatingButtonMediator {
	static final StremioFloatingButtonMediator instance = new StremioFloatingButtonMediator();

	@Override
	public int getIcon(FloatingButton fb) {
		MainActivityDelegate a = MainActivityDelegate.get(fb.getContext());
		return (a.isVideoMode() || !a.isRootPage()) ? getBackIcon() : me.aap.fermata.R.drawable.stremio;
	}

	@Override
	public void onClick(View v) {
		MainActivityDelegate a = MainActivityDelegate.get(v.getContext());

		if (a.isVideoMode() || !a.isRootPage()) {
			a.onBackPressed();
		} else {
			ActivityFragment f = a.getActiveFragment();
			if (f instanceof StremioFragment) ((StremioFragment) f).showStremioMenu();
		}
	}
}
