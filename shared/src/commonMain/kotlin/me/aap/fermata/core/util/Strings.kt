package me.aap.fermata.core.util

/** Case-insensitive substring match, empty [q] matches all. */
internal fun String?.has(q: String) = q.isEmpty() || this?.contains(q, ignoreCase = true) == true
