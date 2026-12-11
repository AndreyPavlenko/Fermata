package me.aap.fermata.auto;

import me.aap.fermata.BuildConfig;

/** Read-only availability query for the module loaded in the AA host. */
public final class ModuleProbe {
	public static final String ACTION = BuildConfig.APPLICATION_ID + ".CHECK_AA_MODULE";
	public static final String HOST = RailSession.HOST;
	public static final String REPLY = "reply";
	public static final int READY = 1;
}
