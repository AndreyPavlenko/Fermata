package com.google.android.gms.car

interface CarAudioManager {
	val audioRecordStreams: IntArray

	fun getAudioRecordConfigurations(stream: Int): Array<CarAudioConfig>

	fun getAudioRecordMinBufferSize(stream: Int, config: Int): Int

	fun createCarAudioRecord(stream: Int, config: Int, bufferSize: Int): CarAudioRecord
}

interface CarAudioRecord {
	val bufferSize: Int
	val streamType: Int

	fun startRecording()

	fun read(buf: ByteArray, off: Int, len: Int): Int

	fun stop()

	fun release()
}

class CarAudioConfig(@JvmField val sampleRate: Int, @JvmField val channelConfig: Int, @JvmField val audioFormat: Int)

/** The host allocates an array of it with the audio manager. */
abstract class CarAudioTrack {
	abstract fun release()
}
