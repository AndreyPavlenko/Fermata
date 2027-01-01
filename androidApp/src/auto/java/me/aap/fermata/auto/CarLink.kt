package me.aap.fermata.auto

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.aap.fermata.AndroidApp
import me.aap.fermata.core.util.Log
import me.aap.fermata.pauseLocal

/**
 * The Android Auto connection, as published by the AA app over the `androidx.car.app` CarConnection protocol: a
 * provider holding the state and a broadcast on each change. Any app component (the media service bound by AA, the
 * car UI, the Bluetooth receiver) starts the process, which then follows the state.
 */
object CarLink {
	private const val ACTION = "androidx.car.app.connection.action.CAR_CONNECTION_UPDATED"
	private val uri = Uri.parse("content://androidx.car.app.connection")
	private val scope = MainScope()
	private val dispatcher = Dispatchers.IO.limitedParallelism(1)
	private val _connected = MutableStateFlow(false)
	val connected: StateFlow<Boolean> = _connected.asStateFlow()

	fun init(app: AndroidApp) {
		ContextCompat.registerReceiver(
			app,
			object : BroadcastReceiver() {
				override fun onReceive(c: Context, i: Intent) = update(c)
			},
			IntentFilter(ACTION),
			ContextCompat.RECEIVER_EXPORTED
		)
		update(app)
		// The addons, which follow the connection, are started with the app config.
		scope.launch {
			connected.first { it }
			val pb = app.config.playbackService
			var was = true
			connected.collect { now ->
				if (was && !now) pb.pauseLocal("Car disconnected")
				was = now
			}
		}
	}

	/** Re-reads the state, also on a hint of a change: the broadcast is not delivered to a frozen process. */
	fun update(ctx: Context) {
		val app = ctx.applicationContext
		scope.launch {
			_connected.value =
				withContext(dispatcher) {
					runCatching {
						app.contentResolver.query(uri, arrayOf("CarConnectionState"), null, null, null)?.use {
							it.moveToFirst() && it.getInt(0) != 0
						} == true
					}.onFailure { Log.e(it) { "Failed to query car connection" } }.getOrDefault(false)
				}
			Log.d { "Car connected: ${_connected.value}" }
		}
	}
}
