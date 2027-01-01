package me.aap.fermata.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
import androidx.core.content.ContextCompat
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.aap.fermata.MainActivity
import me.aap.fermata.R
import me.aap.fermata.core.util.Log
import me.aap.fermata.download.DownloadPhase
import me.aap.fermata.download.DownloadState
import me.aap.fermata.download.DownloadTask
import me.aap.fermata.download.Downloader

/** Keeps the process alive while downloads are active. Started by [observe]. */
class DownloadService : Service() {
	private var job: Job? = null

	override fun onBind(intent: Intent?) = null

	override fun onCreate() {
		super.onCreate()
		getSystemService(NotificationManager::class.java)
			.createNotificationChannel(
				NotificationChannel(CHANNEL, getString(R.string.downloads), NotificationManager.IMPORTANCE_LOW)
			)
	}

	override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
		if (intent?.action == CANCEL) active.value.forEach { it.first.cancel() }
		// Required after each startForegroundService(), even when running already.
		if (!foreground(active.value)) return START_NOT_STICKY
		job?.cancel()
		job =
			scope.launch {
				active.collect {
					if (it.isEmpty()) return@collect stop()
					if (!foreground(it)) return@collect
					delay(500)
				}
			}
		return START_NOT_STICKY
	}

	// Android 15 dataSync time limit: downloads continue while the process lives.
	override fun onTimeout(startId: Int, fgsType: Int) {
		started = false
		stop()
	}

	override fun onDestroy() {
		job?.cancel()
		super.onDestroy()
	}

	private fun foreground(tasks: List<Pair<DownloadTask, DownloadState>>): Boolean {
		val one = tasks.singleOrNull()
		val percent = one?.second?.percent ?: -1
		val n =
			Notification
				.Builder(this, CHANNEL)
				.setSmallIcon(R.drawable.ic_launcher_monochrome)
				.setContentTitle(
					one?.first?.spec?.name ?: resources.getQuantityString(R.plurals.downloads_active, tasks.size, tasks.size)
				).setProgress(100, percent.coerceAtLeast(0), percent < 0)
				.setOngoing(true)
				.setOnlyAlertOnce(true)
				.setContentIntent(
					PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
				).addAction(
					Notification.Action
						.Builder(
							null,
							getString(R.string.download_cancel),
							PendingIntent.getService(
								this,
								0,
								Intent(this, DownloadService::class.java).setAction(CANCEL),
								PendingIntent.FLAG_IMMUTABLE
							)
						).build()
				).build()
		return runCatching { startForeground(ID, n, FOREGROUND_SERVICE_TYPE_DATA_SYNC) }
			.onFailure {
				Log.e(it) { "Failed to start downloads service" }
				stop()
			}.isSuccess
	}

	private fun stop() {
		job?.cancel()
		stopForeground(STOP_FOREGROUND_REMOVE)
		stopSelf()
	}

	companion object {
		private const val CHANNEL = "downloads"
		private const val ID = 0xD0A
		private const val CANCEL = "cancel"
		private val scope = MainScope()

		// Main thread only.
		private var started = false
		private val ACTIVE =
			setOf(DownloadPhase.Downloading, DownloadPhase.Recognizing, DownloadPhase.Translating, DownloadPhase.Burning)

		@OptIn(ExperimentalCoroutinesApi::class)
		private val active =
			Downloader.tasks
				.flatMapLatest { tasks ->
					if (tasks.isEmpty()) {
						flowOf(emptyList())
					} else {
						combine(tasks.map { t -> t.state.map { t to it } }) { states ->
							states.filter { it.second.phase in ACTIVE }
						}
					}
				}.stateIn(scope, SharingStarted.Eagerly, emptyList())

		fun observe(ctx: Context) {
			scope.launch {
				active.collect {
					if (it.isEmpty()) {
						started = false
					} else if (!started) {
						started = true
						// Android 12+ refuses the start from background: downloads continue without the service.
						runCatching { ContextCompat.startForegroundService(ctx, Intent(ctx, DownloadService::class.java)) }
							.onFailure { Log.e(it) { "Failed to start downloads service" } }
					}
				}
			}
		}
	}
}
