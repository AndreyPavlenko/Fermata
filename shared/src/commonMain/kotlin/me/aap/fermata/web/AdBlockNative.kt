package me.aap.fermata.web

/** The native engine. It keeps one current engine; a failed [build] or [load] leaves it in place. */
internal interface AdBlockNative {
	fun build(lists: Array<String>, trusted: Array<String>, resources: String): Boolean

	fun load(path: String, resources: String): Boolean

	fun save(path: String): Boolean

	fun blocked(url: String, source: String, kind: String, method: String): Boolean

	fun cosmetics(url: String): String?

	fun hidden(request: String): String?
}

internal expect fun adBlockNative(): AdBlockNative
