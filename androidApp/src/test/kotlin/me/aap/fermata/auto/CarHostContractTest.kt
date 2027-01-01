package me.aap.fermata.auto

import com.google.android.gms.car.CarActivityHost
import com.google.android.gms.car.CarActivityServiceProxy
import com.google.android.gms.car.CarApi
import com.google.android.gms.car.CarAudioConfig
import com.google.android.gms.car.CarAudioManager
import com.google.android.gms.car.CarAudioRecord
import com.google.android.gms.car.CarAudioTrack
import com.google.android.gms.car.CarFirstPartyManager
import com.google.android.gms.car.CarInfoManager
import com.google.android.gms.car.CarMessageManager
import com.google.android.gms.car.CarNavigationStatusManager
import com.google.android.gms.car.CarNotConnectedException
import com.google.android.gms.car.CarNotSupportedException
import com.google.android.gms.car.CarSensorManager
import com.google.android.gms.car.CarVendorExtensionManager
import com.google.android.gms.car.Version
import com.google.android.gms.car.input.CarEditable
import com.google.android.gms.car.input.CarEditableListener
import com.google.android.gms.car.input.InputManager
import java.lang.invoke.MethodType
import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The Android Auto host links to these types by name and descriptor: a mismatch fails only in the car. */
class CarHostContractTest {
	@Test
	fun version() {
		val get = Version::class.java.getMethod("getVersion")
		assertTrue(Modifier.isStatic(get.modifiers))
		assertEquals(Int::class.java, get.returnType)
		assertEquals(32772, get.invoke(null))
	}

	@Test
	fun methods() = mapOf(
		CarActivityHost::class to
			"""
			getCarManager(Ljava/lang/String;)Ljava/lang/Object;
			getInputManager()Lcom/google/android/gms/car/input/InputManager;
			getWindow()Landroid/view/Window;
			onRestoreInstanceState(Landroid/os/Bundle;)V
			onSaveInstanceState(Landroid/os/Bundle;)V
			setContentView(Landroid/view/View;)V
			setIgnoreConfigChanges(I)V
			""",
		CarActivityHost.HostedCarActivity::class to
			"""
			attach(Lcom/google/android/gms/car/CarActivityHost;)V
			dump(Ljava/io/FileDescriptor;Ljava/io/PrintWriter;[Ljava/lang/String;)V
			onAccessibilityScanRequested(Landroid/os/IBinder;)V
			onConfigurationChanged(Landroid/content/res/Configuration;)V
			onCreate(Landroid/os/Bundle;)V
			onDestroy()V
			onFrameRateChange(I)V
			onKeyDown(ILandroid/view/KeyEvent;)Z
			onKeyLongPress(ILandroid/view/KeyEvent;)Z
			onKeyUp(ILandroid/view/KeyEvent;)Z
			onLowMemory()V
			onNewIntent(Landroid/content/Intent;)V
			onPause()V
			onPostResume()V
			onPowerStateChange(I)V
			onRestoreInstanceState(Landroid/os/Bundle;)V
			onResume()V
			onRetainNonConfigurationInstance()Ljava/lang/Object;
			onSaveInstanceState(Landroid/os/Bundle;)V
			onStart()V
			onStop()V
			onWindowAttributesChanged(Landroid/view/WindowManager${'$'}LayoutParams;)V
			onWindowFocusChanged(ZZ)V
			setContext(Landroid/content/Context;)V
			""",
		CarActivityServiceProxy::class to
			"""
			onBind(Landroid/content/Intent;)Landroid/os/IBinder;
			onConfigurationChanged(Landroid/content/res/Configuration;)V
			onCreate(Landroid/app/Service;Lcom/google/android/gms/car/CarActivityServiceProxy${'$'}ServiceCallbacks;)V
			onDestroy()V
			onLowMemory()V
			onUnbind(Landroid/content/Intent;)Z
			""",
		CarActivityServiceProxy.ServiceCallbacks::class to
			"""
			getCarActivity()Ljava/lang/Class;
			getHandledConfigChanges()I
			""",
		CarApi::class to "getCarManager(Ljava/lang/String;)Ljava/lang/Object;",
		CarAudioManager::class to
			"""
			createCarAudioRecord(III)Lcom/google/android/gms/car/CarAudioRecord;
			getAudioRecordConfigurations(I)[Lcom/google/android/gms/car/CarAudioConfig;
			getAudioRecordMinBufferSize(II)I
			getAudioRecordStreams()[I
			""",
		CarAudioRecord::class to
			"""
			getBufferSize()I
			getStreamType()I
			read([BII)I
			release()V
			startRecording()V
			stop()V
			""",
		CarAudioTrack::class to "release()V",
		CarEditable::class to
			"""
			onCreateInputConnection(Landroid/view/inputmethod/EditorInfo;)Landroid/view/inputmethod/InputConnection;
			setCarEditableListener(Lcom/google/android/gms/car/input/CarEditableListener;)V
			setInputEnabled(Z)V
			""",
		CarEditableListener::class to "",
		InputManager::class to
			"""
			isInputActive()Z
			startInput(Lcom/google/android/gms/car/input/CarEditable;)V
			stopInput()V
			"""
	).forEach { (type, expected) ->
		// Kotlin adds static accessors for the default bodies.
		val actual =
			type.java.declaredMethods.filterNot { Modifier.isStatic(it.modifiers) }.map {
				it.name + MethodType.methodType(it.returnType, it.parameterTypes).toMethodDescriptorString()
			}
		assertEquals(expected.trimIndent().lines().filter(String::isNotEmpty), actual.sorted(), type.java.name)
	}

	/** The host implements them, so a missing one, or a class instead of an interface, crashes the app on disconnect. */
	@Test
	fun managers() = listOf(
		CarFirstPartyManager::class,
		CarInfoManager::class,
		CarMessageManager::class,
		CarNavigationStatusManager::class,
		CarSensorManager::class,
		CarVendorExtensionManager::class
	).forEach { assertTrue(it.java.isInterface, it.java.name) }

	@Test
	fun audioConfig() {
		val type = CarAudioConfig::class.java
		val int = Int::class.java
		val config = type.getConstructor(int, int, int).newInstance(1, 2, 3)
		assertEquals(
			listOf(1, 2, 3),
			listOf("sampleRate", "channelConfig", "audioFormat").map { type.getField(it).getInt(config) }
		)
	}

	@Test
	fun exceptions() {
		val cause = Exception::class.java
		CarNotConnectedException::class.java.getConstructor(cause)
		CarNotSupportedException::class.java.run {
			getConstructor()
			getConstructor(String::class.java)
			getConstructor(cause)
		}
	}
}
