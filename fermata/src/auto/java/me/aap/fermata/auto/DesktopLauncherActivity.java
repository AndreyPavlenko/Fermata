package me.aap.fermata.auto;

/** Mirror's app grid hosted on the desktop display, with the same saved shortcuts. */
public final class DesktopLauncherActivity extends LauncherActivity {
	@Override
	boolean isDesktop() {
		return true;
	}
}
