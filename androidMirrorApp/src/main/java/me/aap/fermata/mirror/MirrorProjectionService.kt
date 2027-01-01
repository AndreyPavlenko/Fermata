package me.aap.fermata.mirror

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
import android.graphics.drawable.Icon
import android.media.projection.MediaProjectionManager
import androidx.core.content.IntentCompat
import me.aap.fermata.core.util.Log

/** Holds the MediaProjection of the session: the capture requires a foreground service of type mediaProjection. */
class MirrorProjectionService : Service() {
	override fun onBind(intent: Intent?) = null

	override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
		// null: never with START_NOT_STICKY.
		if (intent == null || intent.action == ACTION_STOP) {
			Mirror.stop()
			stopSelf()
			return START_NOT_STICKY
		}
		val name = getString(R.string.app_name)
		getSystemService(NotificationManager::class.java)
			.createNotificationChannel(NotificationChannel(CHANNEL, name, NotificationManager.IMPORTANCE_LOW))
		val stop =
			PendingIntent.getService(
				this,
				0,
				Intent(this, MirrorProjectionService::class.java).setAction(ACTION_STOP),
				PendingIntent.FLAG_IMMUTABLE
			)
		val n =
			Notification
				.Builder(this, CHANNEL)
				.setSmallIcon(R.drawable.ic_mirror)
				.setContentTitle(name)
				.setContentText(getString(R.string.mirror_notification))
				.setOngoing(true)
				.addAction(
					Notification.Action
						.Builder(Icon.createWithResource(this, R.drawable.ic_mirror), getString(R.string.mirror_stop), stop)
						.build()
				).build()
		try {
			// Before getMediaProjection, and required after each startForegroundService().
			startForeground(ID, n, FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
			val data = IntentCompat.getParcelableExtra(intent, EXTRA_DATA, Intent::class.java)
			// Stopped meanwhile: Mirror does not stop this service before it is foreground (mp unset).
			if (Mirror.state.value != MirrorState.Starting || data == null) {
				stopSelf()
				return START_NOT_STICKY
			}
			val mp =
				getSystemService(MediaProjectionManager::class.java).getMediaProjection(intent.getIntExtra(EXTRA_CODE, 0), data)
					?: error("No media projection")
			Mirror.onProjection(mp)
		} catch (e: Exception) {
			Log.e(e) { "Failed to start screen mirroring" }
			Mirror.end(MirrorState.Failed(e.message ?: e.javaClass.simpleName))
			stopSelf()
		}
		return START_NOT_STICKY
	}

	/** No-op if stopped by Mirror; keeps a Failed state set before. */
	override fun onDestroy() {
		Mirror.end(MirrorState.Idle)
		super.onDestroy()
	}

	companion object {
		private const val CHANNEL = "mirror"
		private const val ID = 0x3171
		private const val ACTION_STOP = "stop"
		private const val EXTRA_CODE = "code"
		private const val EXTRA_DATA = "data"

		/** From the visible [ProjectionActivity]: the consent result [code] and [data]. */
		fun start(ctx: Context, code: Int, data: Intent) {
			ctx.startForegroundService(
				Intent(ctx, MirrorProjectionService::class.java).putExtra(EXTRA_CODE, code).putExtra(EXTRA_DATA, data)
			)
		}
	}
}
