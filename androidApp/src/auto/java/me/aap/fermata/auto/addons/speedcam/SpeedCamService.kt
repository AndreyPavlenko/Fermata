package me.aap.fermata.auto.addons.speedcam

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
import me.aap.fermata.R
import me.aap.fermata.core.util.Log

/** Keeps the location tracked, in the background too, while connected to the car. See [SpeedCamAddon.sync]. */
class SpeedCamService : Service() {
	private var cam: SpeedCam? = null

	override fun onBind(intent: Intent?) = null

	override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
		val nm = getSystemService(NotificationManager::class.java)
		nm.createNotificationChannel(
			NotificationChannel(CHANNEL, getString(R.string.speedcam_title), NotificationManager.IMPORTANCE_LOW)
		)
		val n =
			Notification
				.Builder(this, CHANNEL)
				.setSmallIcon(R.drawable.ic_launcher_monochrome)
				.setContentTitle(getString(R.string.speedcam_title))
				.setOngoing(true)
				.build()
		// Required after each startForegroundService(), even when tracking already.
		runCatching { startForeground(ID, n, FOREGROUND_SERVICE_TYPE_LOCATION) }
			.onFailure {
				Log.e(it) { "Failed to start speed camera tracking" }
				stopSelf()
				return START_NOT_STICKY
			}
		// Also restarts the tracker, which rechecks the permission.
		cam = (cam ?: SpeedCamAddon.cam)?.also { it.track(true) } ?: return START_NOT_STICKY.also { stopSelf() }
		return START_NOT_STICKY
	}

	override fun onDestroy() {
		cam?.track(false)
		super.onDestroy()
	}

	private companion object {
		const val CHANNEL = "speedcam"
		const val ID = 0x5CA
	}
}
