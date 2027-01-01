package me.aap.fermata.core.util

actual inline fun <T> locked(lock: Any, block: () -> T): T = synchronized(lock, block)
