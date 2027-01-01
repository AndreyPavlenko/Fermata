package me.aap.fermata.auto

import android.Manifest
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.os.Bundle
import android.view.KeyEvent
import androidx.compose.runtime.Composable
import androidx.compose.ui.input.key.KeyEvent as ComposeKeyEvent
import com.google.android.gms.car.CarActivityHost
import com.google.android.gms.car.CarAudioManager
import me.aap.fermata.AndroidApp
import me.aap.fermata.AndroidPlatform
import me.aap.fermata.app.AppConfig
import me.aap.fermata.app.FermataApp
import me.aap.fermata.core.service.MicStream
import me.aap.fermata.core.util.Log
import me.aap.fermata.service.CarMic
import me.aap.fermata.service.bindMediaService
import me.aap.fermata.ui.AppKeyInput

class CarService : CarActivityService() {
	override fun getCarActivity(): Class<out CarActivityHost.HostedCarActivity> = FermataCarActivity::class.java
}

/** Hosts [FermataApp] directly. */
class FermataCarActivity :
	ComposeCarActivity(),
	CarMic {
	private lateinit var config: AppConfig
	private var mediaService: AutoCloseable? = null

	override fun onCreate(state: Bundle?) {
		super.onCreate(state)
		AndroidApp.car = this
		CarLink.update(this)
		// Before the composition, which starts when the view attaches.
		config = AndroidApp.get().config
		// bindService works while the phone is locked, unlike startService.
		mediaService = bindMediaService(this)
	}

	@Composable
	override fun Content() = FermataApp(config)

	override fun openMic(): MicStream? = runCatching {
		if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return null
		val audio = carHost.getCarManager("audio") as? CarAudioManager ?: return null
		val stream = audio.audioRecordStreams.firstOrNull() ?: return null
		val config = audio.getAudioRecordConfigurations(stream).firstOrNull() ?: return null
		if (config.audioFormat != AudioFormat.ENCODING_PCM_16BIT) return null
		val rec = audio.createCarAudioRecord(stream, 0, audio.getAudioRecordMinBufferSize(stream, 0))
		try {
			rec.startRecording()
		} catch (e: Exception) {
			rec.release()
			throw e
		}
		object : MicStream {
			override val sampleRate = config.sampleRate
			override val channels = if (config.channelConfig == AudioFormat.CHANNEL_IN_STEREO) 2 else 1
			override val bufferSize = rec.bufferSize

			override fun read(buf: ByteArray) = runCatching { rec.read(buf, 0, buf.size) }.getOrDefault(-1)

			override fun close() {
				rec.stop()
				rec.release()
			}
		}
	}.onFailure { Log.e(it) { "Failed to open car microphone" } }.getOrNull()

	override fun onBack() = AndroidPlatform.dispatchBack()

	override fun onPreviewKey(event: KeyEvent): Boolean {
		AppKeyInput.own(this)
		return AppKeyInput.handle(ComposeKeyEvent(event), event.keyCode == KeyEvent.KEYCODE_BACK)
	}

	override fun onKey(event: KeyEvent) =
		onPreviewKey(event) || super.onKey(event) || AppKeyInput.unhandled(ComposeKeyEvent(event))

	override fun onDestroy() {
		mediaService?.close()
		mediaService = null
		super.onDestroy()
		if (AndroidApp.car === this) AndroidApp.car = null
	}
}
