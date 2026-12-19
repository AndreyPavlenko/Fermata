package me.aap.fermata.auto;

import android.content.Context;

import androidx.car.app.validation.HostValidator;

final class CarHostValidator {
	private CarHostValidator() {}

	static HostValidator create(Context context) {
		return new HostValidator.Builder(context)
				.addAllowedHosts(androidx.car.app.R.array.hosts_allowlist_sample)
				// Additional Android Auto signer verified on the Pixel 7 Pro daily build.
				.addAllowedHost("com.google.android.projection.gearhead",
						"1ca8dcc0bed3cbd872d2cb791200c0292ca9975768a82d676b8b424fb65b5295")
				.build();
	}
}
