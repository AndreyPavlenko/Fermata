package me.aap.fermata.mirror

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.google.android.gms.car.CarActivityHost
import me.aap.fermata.auto.CarActivityService
import me.aap.fermata.auto.ComposeCarActivity

class MirrorService : CarActivityService() {
	override fun getCarActivity(): Class<out CarActivityHost.HostedCarActivity> = MirrorCarActivity::class.java
}

class MirrorCarActivity : ComposeCarActivity() {
	private var screen by mutableStateOf(Screen.Launcher)

	@Composable
	override fun Content() = MirrorUi(screen) { screen = it }

	override fun onBack() = back(screen) { screen = it }

	override fun onDestroy() {
		super.onDestroy()
		Mirror.stop()
	}
}
