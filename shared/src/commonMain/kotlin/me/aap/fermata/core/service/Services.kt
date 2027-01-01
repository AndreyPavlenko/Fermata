package me.aap.fermata.core.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import me.aap.fermata.core.prefs.Codec
import me.aap.fermata.core.prefs.Level
import me.aap.fermata.core.prefs.Setting
import me.aap.fermata.core.prefs.appPrefs
import org.jetbrains.compose.resources.StringResource

open class ServiceType<T : Any>(val id: String, val title: StringResource) {
	internal val registered = MutableStateFlow(emptyList<ServiceProvider<T>>())
	val providers: StateFlow<List<ServiceProvider<T>>> = registered.asStateFlow()

	/** Id of the preferred provider, stored globally. Empty means the first one. */
	val preferred = Setting("service.$id", "", Codec.string, Level.Global)
}

/** [create] is called on the first use of [service]. */
class ServiceProvider<T : Any>(val id: String, val name: String, create: () -> T) {
	val service by lazy(create)
}

object Services {
	private val known = MutableStateFlow(emptyList<ServiceType<*>>())

	/** Types with at least one provider registered at any time. */
	val types: StateFlow<List<ServiceType<*>>> = known.asStateFlow()

	fun <T : Any> register(type: ServiceType<T>, p: ServiceProvider<T>): AutoCloseable {
		type.registered.update { it + p }
		known.update { if (type in it) it else it + type }
		return AutoCloseable { type.registered.update { it - p } }
	}

	/** The preferred provider, else the first one. */
	fun <T : Any> selected(type: ServiceType<T>): ServiceProvider<T>? {
		val all = type.providers.value
		val id = appPrefs.get(type.preferred.key) { it }
		return all.firstOrNull { it.id == id } ?: all.firstOrNull()
	}

	fun <T : Any> get(type: ServiceType<T>): T? = selected(type)?.service
}
