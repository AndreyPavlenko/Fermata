package me.aap.fermata.core.util

/** Runs [block] holding the monitor of [lock]. */
expect inline fun <T> locked(lock: Any, block: () -> T): T
