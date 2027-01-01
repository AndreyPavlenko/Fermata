package me.aap.fermata.core.model

import me.aap.fermata.core.platform.getPlatform
import okio.BufferedSink
import okio.Path
import okio.Path.Companion.toPath
import okio.buffer

/** Downloads [url] to [dest] unless it's already present, reporting 0-100 via [onProgress]. */
lateinit var downloadFile: suspend (String, Path, (Int) -> Unit) -> Unit
	private set

fun installDownloader(downloader: suspend (String, Path, (Int) -> Unit) -> Unit) {
	downloadFile = downloader
}

fun writeAtomically(dest: Path, write: (BufferedSink) -> Unit) {
	val fs = getPlatform().fileSystem
	val tmp = "$dest.tmp".toPath()
	try {
		fs.sink(tmp).buffer().use(write)
		fs.atomicMove(tmp, dest)
	} catch (e: Throwable) {
		fs.delete(tmp, mustExist = false)
		throw e
	}
}
