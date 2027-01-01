package me.aap.fermata.mirror

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle

/** Requests the screen capture consent, shown when locked and turning the screen on (manifest). No UI. */
class ProjectionActivity : Activity() {
	override fun onCreate(savedInstanceState: Bundle?) {
		super.onCreate(savedInstanceState)
		// Active: started only to focus the phone, see Mirror.start. Otherwise stopped meanwhile.
		if (Mirror.state.value != MirrorState.Starting) return finish()
		// Recreated: the result is delivered to this instance.
		if (savedInstanceState != null) return
		val pm = getSystemService(MediaProjectionManager::class.java)
		startActivityForResult(
			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
				pm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
			} else {
				pm.createScreenCaptureIntent()
			},
			0
		)
	}

	override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
		// The FGS of type mediaProjection must be started while this activity is visible.
		if (resultCode == RESULT_OK && data != null) {
			MirrorProjectionService.start(this, resultCode, data)
		} else {
			Mirror.end(MirrorState.Denied)
		}
		finish()
	}
}
