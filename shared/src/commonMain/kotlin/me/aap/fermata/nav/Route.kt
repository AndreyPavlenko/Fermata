package me.aap.fermata.nav

import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.KSerializer
import kotlinx.serialization.PolymorphicSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.modules.polymorphic
import kotlinx.serialization.modules.subclass

interface Route : NavKey

interface TransientRoute : Route

@Serializable
data object SettingsRoute : Route

@Serializable
data object LogRoute : Route

@Serializable
data object LicensesRoute : Route

@Serializable
data object ThemeRoute : Route

/** Edits custom theme [id], or creates a copy of theme [id] when [copy] is set. */
@Serializable
data class ThemeEditRoute(val id: String, val copy: Boolean) : Route

@Serializable
data object KeyBindingsRoute : Route

@Serializable
data object AudioRoute : Route

@Serializable
data object SubtitlesRoute : Route

@Serializable
data object GeneratorRoute : Route

@Serializable
data object TranslatorRoute : Route

@Serializable
data object ChromecastRoute : Route

@Serializable
data object ProxyRoute : Route

@Serializable
data object ServicesRoute : Route

@Serializable
data object SttRoute : Route

@Serializable
data object TtsRoute : Route

@Serializable
data object AddonsRoute : Route

@Serializable
data object UpdatesRoute : Route

enum class MediaSettingsPage { Main, Subtitles, Generator, Translator }

/** The settings [page] of media [id]. */
@Serializable
data class MediaSettingsRoute(val id: String, val page: MediaSettingsPage = MediaSettingsPage.Main) : Route

fun routeSerializers(configure: kotlinx.serialization.modules.PolymorphicModuleBuilder<Route>.() -> Unit) =
	SerializersModule {
		polymorphic(Route::class) {
			subclass(SettingsRoute::class, SettingsRoute.serializer())
			subclass(LogRoute::class, LogRoute.serializer())
			subclass(LicensesRoute::class, LicensesRoute.serializer())
			subclass(ThemeRoute::class, ThemeRoute.serializer())
			subclass(ThemeEditRoute::class, ThemeEditRoute.serializer())
			subclass(KeyBindingsRoute::class, KeyBindingsRoute.serializer())
			subclass(AudioRoute::class, AudioRoute.serializer())
			subclass(SubtitlesRoute::class, SubtitlesRoute.serializer())
			subclass(GeneratorRoute::class, GeneratorRoute.serializer())
			subclass(TranslatorRoute::class, TranslatorRoute.serializer())
			subclass(ChromecastRoute::class, ChromecastRoute.serializer())
			subclass(ProxyRoute::class, ProxyRoute.serializer())
			subclass(ServicesRoute::class, ServicesRoute.serializer())
			subclass(SttRoute::class, SttRoute.serializer())
			subclass(TtsRoute::class, TtsRoute.serializer())
			subclass(AddonsRoute::class, AddonsRoute.serializer())
			subclass(UpdatesRoute::class, UpdatesRoute.serializer())
			subclass(PlayerRoute::class, PlayerRoute.serializer())
			subclass(MediaRoute::class, MediaRoute.serializer())
			subclass(MediaSettingsRoute::class, MediaSettingsRoute.serializer())
			configure()
		}
	}

internal object RouteListSerializer : KSerializer<List<Route>> {
	private val delegate = ListSerializer(PolymorphicSerializer(Route::class))
	override val descriptor: SerialDescriptor = delegate.descriptor

	override fun serialize(encoder: Encoder, value: List<Route>) = delegate.serialize(encoder, value)

	override fun deserialize(decoder: Decoder): List<Route> = delegate.deserialize(decoder)
}
