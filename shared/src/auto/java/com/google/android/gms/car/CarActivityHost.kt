// Names and signatures in this package and its subpackages are fixed by the Android Auto host, which links to them.
package com.google.android.gms.car

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.os.IBinder
import android.view.KeyEvent
import android.view.View
import android.view.Window
import android.view.WindowManager
import com.google.android.gms.car.input.InputManager
import java.io.FileDescriptor
import java.io.PrintWriter

interface CarActivityHost {
	val inputManager: InputManager
	val window: Window

	fun getCarManager(name: String): Any?

	fun setContentView(view: View)

	fun setIgnoreConfigChanges(changes: Int)

	fun onSaveInstanceState(state: Bundle)

	fun onRestoreInstanceState(state: Bundle)

	/** Called in this order: setContext, attach, onCreate, onStart, onRestoreInstanceState, onResume, onPostResume. */
	interface HostedCarActivity {
		fun setContext(context: Context)

		fun attach(host: CarActivityHost)

		fun onCreate(state: Bundle?)

		fun onStart() = Unit

		fun onRestoreInstanceState(state: Bundle) = Unit

		fun onResume() = Unit

		fun onPostResume() = Unit

		fun onPause() = Unit

		fun onSaveInstanceState(state: Bundle) = Unit

		fun onStop() = Unit

		fun onDestroy() = Unit

		fun onRetainNonConfigurationInstance(): Any? = null

		fun onNewIntent(intent: Intent?) = Unit

		fun onConfigurationChanged(config: Configuration?) = Unit

		fun onWindowFocusChanged(focus: Boolean, touchMode: Boolean) = Unit

		fun onWindowAttributesChanged(attrs: WindowManager.LayoutParams?) = Unit

		fun onKeyDown(code: Int, event: KeyEvent): Boolean = false

		fun onKeyUp(code: Int, event: KeyEvent): Boolean = false

		fun onKeyLongPress(code: Int, event: KeyEvent): Boolean = false

		fun onLowMemory() = Unit

		fun onAccessibilityScanRequested(binder: IBinder?) = Unit

		fun onFrameRateChange(rate: Int) = Unit

		fun onPowerStateChange(state: Int) = Unit

		fun dump(fd: FileDescriptor?, writer: PrintWriter?, args: Array<String>?) = Unit
	}
}

interface CarActivityServiceProxy {
	fun onCreate(service: Service, callbacks: ServiceCallbacks)

	fun onBind(intent: Intent?): IBinder?

	fun onUnbind(intent: Intent?): Boolean

	fun onConfigurationChanged(config: Configuration)

	fun onLowMemory()

	fun onDestroy()

	interface ServiceCallbacks {
		fun getCarActivity(): Class<out CarActivityHost.HostedCarActivity>

		fun getHandledConfigChanges(): Int = 0
	}
}
