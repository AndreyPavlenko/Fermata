package me.aap.fermata.core.util

import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

/** [Log.Backend] writing through the native logger (Log.cpp) into a single rolling file. */
object NativeLog : Log.Backend {
	private lateinit var file: File

	fun install(file: File, maxSize: Long = 4L shl 20) {
		System.loadLibrary("Fermata")
		file.parentFile?.mkdirs()
		this.file = file
		nativeInit(file.path, maxSize, Log.level.ordinal)
		Log.backend = this
		val prev = Thread.getDefaultUncaughtExceptionHandler()
		Thread.setDefaultUncaughtExceptionHandler { t, ex ->
			Log.e(ex) { "Uncaught exception in thread ${t.name}" }
			prev?.uncaughtException(t, ex)
		}
	}

	override fun write(level: Log.Level, msg: String) {
		val caller =
			Throwable().stackTrace.firstOrNull {
				it.className != NativeLog::class.java.name && it.className != Log::class.java.name
			}
		nativeWrite(level.ordinal, caller?.fileName, caller?.lineNumber ?: 0, Thread.currentThread().name, msg)
	}

	override fun tail() = flow {
		val old = File("${file.path}.1")
		var pending = ByteArray(0)

		fun read(f: File, from: Long): Long = runCatching {
			RandomAccessFile(f, "r").use { raf ->
				val len = raf.length()
				if (len > from) {
					val b = ByteArray((len - from).toInt())
					raf.seek(from)
					raf.readFully(b)
					pending += b
				}
				len
			}
		}.getOrDefault(from)

		read(old, 0)
		var pos = read(file, 0)
		while (true) {
			val nl = pending.lastIndexOf('\n'.code.toByte())
			if (nl >= 0) {
				emit(pending.decodeToString(0, nl).split('\n'))
				pending = pending.copyOfRange(nl + 1, pending.size)
			}
			delay(500)
			if (file.length() < pos) { // Rolled: read the rest of the previous file
				read(old, pos)
				pos = 0
			}
			pos = read(file, pos)
		}
	}.flowOn(Dispatchers.IO)

	private external fun nativeInit(path: String, maxSize: Long, level: Int)

	private external fun nativeWrite(level: Int, file: String?, line: Int, thread: String, msg: String)
}
