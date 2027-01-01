package me.aap.fermata.mirror

import android.Manifest.permission.POST_NOTIFICATIONS
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.ui.res.stringResource
import me.aap.fermata.ui.component.PreferenceScreen
import me.aap.fermata.ui.theme.Theme
import me.aap.fermata.ui.theme.ThemeSpec

/** The phone UI. */
class SettingsActivity : ComponentActivity() {
	override fun onCreate(savedInstanceState: Bundle?) {
		// The theme is dark regardless of the system.
		val bar = SystemBarStyle.dark(Color.TRANSPARENT)
		enableEdgeToEdge(bar, bar)
		super.onCreate(savedInstanceState)
		setContent {
			Theme(ThemeSpec.Presets[0]) {
				PreferenceScreen(stringResource(R.string.app_name), ::finish) { MirrorSettings() }
			}
		}
		// For the notification with the Stop button.
		if (Build.VERSION.SDK_INT >= 33 && savedInstanceState == null &&
			checkSelfPermission(POST_NOTIFICATIONS) != PERMISSION_GRANTED
		) {
			requestPermissions(arrayOf(POST_NOTIFICATIONS), 0)
		}
	}
}
