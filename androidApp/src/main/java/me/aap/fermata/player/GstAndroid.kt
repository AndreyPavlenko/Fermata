package me.aap.fermata.player

import android.content.Context
import java.io.File

// Replicates the parts of upstream GStreamer.java we need (CA certs, fontconfig,
// GST_REGISTRY location, GStreamer init); GStreamer is linked statically (gst-full).
object GstAndroid {
	private var initialized = false

	@Synchronized
	fun initialize(context: Context) {
		if (initialized) return
		initialized = true
		System.loadLibrary("Fermata")

		val filesDir = context.filesDir
		val cacheDir = context.cacheDir
		val fontsConf =
			File(filesDir, "fontconfig/fonts.conf").apply {
				parentFile?.mkdirs()
				context.assets.open("fonts.conf").use { i -> outputStream().use { i.copyTo(it) } }
			}

		nativeInit(
			context,
			cacheDir.absolutePath,
			filesDir.absolutePath,
			systemCaBundle(cacheDir)?.absolutePath ?: "",
			fontsConf.parentFile!!.absolutePath,
			fontsConf.absolutePath
		)
	}

	// CA bundle for the GIO default TLS database; built from the device trust store,
	// whose entries are PEM files (text after the PEM block is ignored by OpenSSL).
	private fun systemCaBundle(cacheDir: File): File? {
		val dir =
			listOf("/apex/com.android.conscrypt/cacerts", "/system/etc/security/cacerts")
				.map(::File)
				.firstOrNull { it.isDirectory } ?: return null
		val bundle = File(cacheDir, "ca-certificates.crt")
		bundle.outputStream().buffered().use { out ->
			dir.listFiles()?.forEach { f ->
				f.inputStream().use { it.copyTo(out) }
				out.write('\n'.code)
			}
		}
		return bundle
	}

	private external fun nativeInit(
		context: Context,
		cacheDir: String,
		filesDir: String,
		caCerts: String,
		fontsDir: String,
		fontsFile: String
	)
}
