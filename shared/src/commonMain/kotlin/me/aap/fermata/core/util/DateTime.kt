package me.aap.fermata.core.util

/** Local time zone offset from UTC at [epochMs]. */
expect fun utcOffsetMs(epochMs: Long): Long

/** Short local date and time. */
expect fun formatDateTime(epochMs: Long): String

/** Formats [epochMs] in the local zone with a `DateTimeFormatter` [pattern]. */
expect fun formatLocal(epochMs: Long, pattern: String): String
