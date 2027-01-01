package me.aap.fermata.addons.tv.data.provider

import okio.BufferedSource
import okio.Source
import okio.source
import org.tukaani.xz.XZInputStream

internal actual fun xzSource(src: BufferedSource): Source = XZInputStream(src.inputStream()).source()
