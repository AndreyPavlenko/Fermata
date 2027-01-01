package me.aap.fermata.web

internal object AdBlockJni : AdBlockNative {
	init {
		System.loadLibrary("fermata_adblock")
	}

	external override fun build(lists: Array<String>, trusted: Array<String>, resources: String): Boolean

	external override fun load(path: String, resources: String): Boolean

	external override fun save(path: String): Boolean

	external override fun blocked(url: String, source: String, kind: String, method: String): Boolean

	external override fun cosmetics(url: String): String?

	external override fun hidden(request: String): String?
}

internal actual fun adBlockNative(): AdBlockNative = AdBlockJni
