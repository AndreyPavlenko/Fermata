package me.aap.fermata.auto

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import me.aap.fermata.core.util.Log
import me.aap.fermata.service.FermataMediaService

/**
 * Starts the media service on Bluetooth connect, so a head unit finds it ready. Does not start playback.
 * Also rechecks the car connection: the broadcast exempts a foreground service start from the background restrictions.
 */
class MediaServiceStarter : BroadcastReceiver() {
	@OptIn(UnstableApi::class)
	override fun onReceive(context: Context, intent: Intent) {
		Log.i { "Bluetooth connected, starting media service" }
		val ctx = context.applicationContext
		CarLink.update(ctx)
		val pending = goAsync()
		val f =
			MediaController
				.Builder(
					ctx,
					SessionToken(ctx, ComponentName(ctx, FermataMediaService::class.java))
				).buildAsync()
		f.addListener({
			runCatching { f.get().release() }.onFailure { Log.e(it) { "Failed to start media service" } }
			pending.finish()
		}, ctx.mainExecutor)
	}
}
