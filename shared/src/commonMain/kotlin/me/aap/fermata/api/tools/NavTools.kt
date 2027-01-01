package me.aap.fermata.api.tools

import kotlinx.serialization.Serializable
import me.aap.fermata.api.AppControl
import me.aap.fermata.api.Doc
import me.aap.fermata.api.Tool
import me.aap.fermata.api.notFound
import me.aap.fermata.api.tool
import me.aap.fermata.media.MediaLib
import me.aap.fermata.nav.AddonsRoute
import me.aap.fermata.nav.AudioRoute
import me.aap.fermata.nav.ChromecastRoute
import me.aap.fermata.nav.GeneratorRoute
import me.aap.fermata.nav.KeyBindingsRoute
import me.aap.fermata.nav.LicensesRoute
import me.aap.fermata.nav.LogRoute
import me.aap.fermata.nav.MediaRoute
import me.aap.fermata.nav.MediaSettingsRoute
import me.aap.fermata.nav.PlayerRoute
import me.aap.fermata.nav.ProxyRoute
import me.aap.fermata.nav.Route
import me.aap.fermata.nav.ServicesRoute
import me.aap.fermata.nav.SettingsRoute
import me.aap.fermata.nav.SttRoute
import me.aap.fermata.nav.SubtitlesRoute
import me.aap.fermata.nav.ThemeRoute
import me.aap.fermata.nav.TranslatorRoute
import me.aap.fermata.nav.TtsRoute

fun navTools(control: AppControl): List<Tool<*, *>> = listOf(
	tool<Unit, NavState>(
		"nav_state",
		"Get the current launcher, the top screen and the launchers on home.",
		readOnly = true
	) {
		val nav = control.navigator
		NavState(
			nav.current,
			nav.currentStack?.lastOrNull()?.let { routeInfo(it) },
			nav.launchers.map { NavLauncher(it.id, it.title) }
		)
	},
	tool<NavLauncherArgs, Unit>("nav_open", "Open a launcher from home.") { a ->
		if (control.navigator.launchers.none { it.id == a.launcher }) notFound(a.launcher)
		control.navigator.open(a.launcher)
	},
	tool<Unit, Unit>("nav_home", "Go to the home screen.") { control.home() },
	tool<Unit, Unit>("nav_back", "Go back one screen, or stop the player if it is on top.") { control.back() },
	tool<Unit, Unit>("nav_exit", "Exit the app.", confirm = true) { control.exit() },
	tool<NavScreenArgs, Unit>("nav_open_screen", "Open a core settings or service screen.") { a ->
		control.push(a.screen.route)
	}
)

// Route class names survive R8 via -keepnames in shared/rules.pro.
internal suspend fun routeInfo(r: Route): NavRoute {
	val id =
		when (r) {
			is MediaRoute -> r.id
			is PlayerRoute -> r.id
			is MediaSettingsRoute -> r.id
			else -> null
		}
	return NavRoute(r::class.simpleName.orEmpty().removeSuffix("Route"), id, id?.let { MediaLib.get(it)?.name })
}

private enum class NavScreen(val route: Route) {
	Settings(SettingsRoute),
	Log(LogRoute),
	Licenses(LicensesRoute),
	Theme(ThemeRoute),
	KeyBindings(KeyBindingsRoute),
	Audio(AudioRoute),
	Subtitles(SubtitlesRoute),
	Generator(GeneratorRoute),
	Translator(TranslatorRoute),
	Chromecast(ChromecastRoute),
	Proxy(ProxyRoute),
	Services(ServicesRoute),
	Stt(SttRoute),
	Tts(TtsRoute),
	Addons(AddonsRoute)
}

@Serializable
private class NavState(
	@Doc("Current launcher id, null on home")
	val launcher: String?,
	@Doc("Top screen of the current stack, null on home")
	val route: NavRoute?,
	@Doc("Launchers shown on home")
	val launchers: List<NavLauncher>
)

@Serializable
internal class NavRoute(
	@Doc("Screen name, e.g. Settings, Media, Player")
	val screen: String,
	@Doc("Media id if the screen shows a media")
	val mediaId: String?,
	@Doc("Title of that media")
	val title: String?
)

@Serializable
internal class NavLauncher(
	@Doc("Launcher id, pass it to nav_open")
	val id: String,
	@Doc("Display title")
	val title: String
)

@Serializable
private class NavLauncherArgs(
	@Doc("Launcher id from nav_state")
	val launcher: String
)

@Serializable
private class NavScreenArgs(
	@Doc("Screen to open")
	val screen: NavScreen
)
