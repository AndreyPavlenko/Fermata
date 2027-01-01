package me.aap.fermata.addons.web.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.aap.fermata.core.platform.getPlatform
import okio.Path

/** The files of a JS addon. */
fun interface WebAddonFiles {
	suspend fun read(path: String): ByteArray

	/** [read] in place, for a thread that may block. */
	fun readBlocking(path: String) = runBlocking { read(path) }
}

/** An addon folder: installed, custom or in the user's addons folder. */
internal data class InstalledFiles(val dir: Path) : WebAddonFiles {
	override suspend fun read(path: String) = withContext(Dispatchers.IO) { readBlocking(path) }

	override fun readBlocking(path: String) = getPlatform().fileSystem.read(dir / path) { readByteArray() }
}

/** Calls [onEntry] for each file of [zip]; throws if it is not a zip or unpacks to more than [limit] bytes. */
internal expect fun unzip(zip: ByteArray, limit: Long, onEntry: (name: String, data: ByteArray) -> Unit)
