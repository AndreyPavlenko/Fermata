package me.aap.fermata.services

import android.content.Context
import android.content.pm.PackageManager.PERMISSION_GRANTED
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import me.aap.fermata.AndroidApp

/** True if all granted, else requests them; the request needs a phone activity, so it fails in the car. */
suspend fun Context.requestPermissions(vararg permissions: String): Boolean {
	if (permissions.all { checkSelfPermission(it) == PERMISSION_GRANTED }) return true
	return withContext(Dispatchers.Main) {
		val activity =
			(AndroidApp.activity as? ComponentActivity)?.takeIf { it.lifecycle.currentState != Lifecycle.State.DESTROYED }
				?: return@withContext false
		suspendCancellableCoroutine { c ->
			lateinit var launcher: ActivityResultLauncher<Array<String>>
			lateinit var observer: LifecycleEventObserver
			val finish = { granted: Boolean ->
				activity.lifecycle.removeObserver(observer)
				launcher.unregister()
				if (c.isActive) c.resume(granted)
			}
			// The result of a prompt outliving its activity (e.g. rotation) never arrives.
			observer = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_DESTROY) finish(false) }
			launcher =
				activity.activityResultRegistry.register(permissions.joinToString(), RequestMultiplePermissions()) { r ->
					finish(permissions.all { r[it] == true })
				}
			activity.lifecycle.addObserver(observer)
			c.invokeOnCancellation { activity.mainExecutor.execute { finish(false) } }
			launcher.launch(arrayOf(*permissions))
		}
	}
}
