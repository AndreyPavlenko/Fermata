package me.aap.fermata.core.service

/** A started PCM16 LE recording. */
interface MicStream : AutoCloseable {
	val sampleRate: Int
	val channels: Int
	val bufferSize: Int

	/** Blocks until data is available. Returns the number of bytes read, or a negative value on failure. */
	fun read(buf: ByteArray): Int
}
