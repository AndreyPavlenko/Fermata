package me.aap.fermata.auto;

import android.content.res.Configuration;

import com.google.android.apps.auto.sdk.CarActivity;

/** Window shared by the two legacy Android Auto activity entry points. */
abstract class LegacyCarActivity extends CarActivity {
	private Configuration lastConfiguration;

	@Override
	public void onConfigurationChanged(Configuration configuration) {
		// The legacy SDK forwards each callback back to the host UI controller.
		// AA can echo identical configurations during a split-screen relayout.
		if (configuration.equals(lastConfiguration)) return;
		lastConfiguration = new Configuration(configuration);
		super.onConfigurationChanged(configuration);
	}
}
