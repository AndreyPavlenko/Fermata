package me.aap.fermata.auto

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.IBinder
import com.google.android.gms.car.CarActivityServiceProxy

private const val HOST = "com.google.android.projection.gearhead"
private const val CERT = "fdb00c43dbde8b51cb312aa81d3b5fa17713adb94b28f598d77f8eb89daceedf"

/** Shared by all services: loading it again would create a second host class loader. A failure is not cached. */
private var factory: Class<*>? = null

private fun load(app: Context): Class<*> {
	// The host code runs in this process with its permissions.
	check(app.packageManager.hasSigningCertificate(HOST, CERT.hexToByteArray(), PackageManager.CERT_INPUT_SHA256)) {
		"$HOST is not installed or not signed by Google"
	}
	val host = app.createPackageContext(HOST, Context.CONTEXT_INCLUDE_CODE or Context.CONTEXT_IGNORE_SECURITY)
	return host.classLoader.loadClass("com.google.android.gms.car.DynamicApiFactory").apply {
		getMethod("initialize", Context::class.java).invoke(null, host)
	}
}

/** Forwards the service callbacks to the Android Auto host, which shows [getCarActivity] on the car screen. */
abstract class CarActivityService :
	Service(),
	CarActivityServiceProxy.ServiceCallbacks {
	private lateinit var proxy: CarActivityServiceProxy

	override fun onCreate() {
		super.onCreate()
		proxy =
			(factory ?: load(applicationContext).also { factory = it })
				.getMethod("newCarActivityServiceProxy", Context::class.java)
				.invoke(null, this) as CarActivityServiceProxy
		proxy.onCreate(this, this)
	}

	override fun onBind(intent: Intent?): IBinder? = proxy.onBind(intent)

	override fun onUnbind(intent: Intent?): Boolean = proxy.onUnbind(intent)

	override fun onConfigurationChanged(config: Configuration) {
		super.onConfigurationChanged(config)
		proxy.onConfigurationChanged(config)
	}

	override fun onLowMemory() {
		super.onLowMemory()
		proxy.onLowMemory()
	}

	override fun onDestroy() {
		proxy.onDestroy()
		super.onDestroy()
	}
}
