package me.aap.fermata.addons.ai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.util.Log

/** One JSON file per chat. */
internal object ChatStore {
	// Windows can reject atomic replacement while another agent is reading the chat.
	private val io = Dispatchers.IO.limitedParallelism(1)
	private val fs = getPlatform().fileSystem
	private val dir = getPlatform().configDirPath / "addons" / "ai" / "chats"
	private val json = Json { ignoreUnknownKeys = true }

	private fun file(id: String) = dir / "$id.json"

	/** Newest first. */
	suspend fun list(): List<ChatInfo> = withContext(io) {
		if (!fs.exists(dir)) return@withContext emptyList()
		fs
			.list(dir)
			.filter { it.name.endsWith(".json") }
			.mapNotNull { p ->
				try {
					fs.read(p) { json.decodeFromString<Head>(readUtf8()).info }
				} catch (e: Exception) {
					Log.w(e) { "Failed to read chat $p" }
					null
				}
			}.sortedByDescending { it.updated }
	}

	suspend fun load(id: String): Chat? = withContext(io) {
		file(id).takeIf(fs::exists)?.let { p -> fs.read(p) { json.decodeFromString<Chat>(readUtf8()) } }
	}

	suspend fun save(chat: Chat) = withContext(io) {
		fs.createDirectories(dir)
		val f = file(chat.info.id)
		val tmp = dir / "${chat.info.id}.tmp"
		fs.write(tmp) { writeUtf8(json.encodeToString(chat)) }
		fs.atomicMove(tmp, f)
	}

	suspend fun delete(id: String) = withContext(io) { fs.delete(file(id)) }

	/** A [Chat] without the messages, which are skipped unparsed into objects. */
	@Serializable
	private class Head(val info: ChatInfo)
}
