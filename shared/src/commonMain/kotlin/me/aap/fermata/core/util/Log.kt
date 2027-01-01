package me.aap.fermata.core.util

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import me.aap.fermata.BuildConfig

object Log {
	enum class Level { DEBUG, INFO, WARN, ERROR }

	interface Backend {
		fun write(level: Level, msg: String)

		/** Emits the existing log lines first, then the new ones as they are appended. */
		fun tail(): Flow<List<String>>
	}

	val level = if (BuildConfig.DEBUG) Level.DEBUG else Level.INFO

	var backend: Backend =
		object : Backend {
			override fun write(level: Level, msg: String) = println("[${level.name[0]}] $msg")

			override fun tail() = emptyFlow<List<String>>()
		}

	inline fun d(ex: Throwable? = null, msg: () -> String) = log(Level.DEBUG, ex, msg)

	inline fun i(ex: Throwable? = null, msg: () -> String) = log(Level.INFO, ex, msg)

	inline fun w(ex: Throwable? = null, msg: () -> String) = log(Level.WARN, ex, msg)

	inline fun e(ex: Throwable? = null, msg: () -> String) = log(Level.ERROR, ex, msg)

	@PublishedApi
	internal inline fun log(level: Level, ex: Throwable?, msg: () -> String) {
		if (level >= this.level) write(level, msg(), ex)
	}

	@PublishedApi
	internal fun write(level: Level, msg: String, ex: Throwable?) =
		backend.write(level, if (ex == null) msg else "$msg\n${ex.stackTraceToString()}")
}
