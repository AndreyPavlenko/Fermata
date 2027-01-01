package me.aap.fermata.core.util

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.concurrent.ConcurrentHashMap

private val formatter = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT)
private val patterns = ConcurrentHashMap<String, DateTimeFormatter>()

actual fun utcOffsetMs(epochMs: Long): Long = ZoneId
	.systemDefault()
	.rules
	.getOffset(Instant.ofEpochMilli(epochMs))
	.totalSeconds * 1000L

actual fun formatDateTime(epochMs: Long): String =
	formatter.format(Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()))

actual fun formatLocal(epochMs: Long, pattern: String): String = patterns
	.computeIfAbsent(
		pattern,
		DateTimeFormatter::ofPattern
	).format(Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()))
