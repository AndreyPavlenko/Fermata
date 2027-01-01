package me.aap.fermata.core.util

import kotlin.time.TimeSource

private val monotonicOrigin = TimeSource.Monotonic.markNow()

/** Monotonic nanoseconds since an arbitrary process-wide origin, for intervals only. */
fun monotonicNanos(): Long = monotonicOrigin.elapsedNow().inWholeNanoseconds
