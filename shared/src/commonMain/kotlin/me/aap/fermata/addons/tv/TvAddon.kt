package me.aap.fermata.addons.tv

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.LiveTv
import androidx.compose.runtime.Composable
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.ic_tv
import fermata.shared.generated.resources.tv_sources
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.modules.PolymorphicModuleBuilder
import kotlinx.serialization.modules.subclass
import me.aap.fermata.addon.Addon
import me.aap.fermata.addon.AddonContext
import me.aap.fermata.addon.HomeChannel
import me.aap.fermata.addon.HomeItem
import me.aap.fermata.addons.tv.data.TvMediaProvider
import me.aap.fermata.addons.tv.data.provider.TvSource
import me.aap.fermata.addons.tv.data.tvSearchTool
import me.aap.fermata.addons.tv.ui.EpgScreen
import me.aap.fermata.addons.tv.ui.TvScreen
import me.aap.fermata.addons.tv.ui.TvSearchProvider
import me.aap.fermata.api.mediaLink
import me.aap.fermata.core.util.Log
import me.aap.fermata.media.Browsable
import me.aap.fermata.media.MediaLib
import me.aap.fermata.media.Playable
import me.aap.fermata.nav.IconRef
import me.aap.fermata.nav.LauncherGroup
import me.aap.fermata.nav.MediaRoute
import me.aap.fermata.nav.MenuAction
import me.aap.fermata.nav.ProvideMenuActions
import me.aap.fermata.nav.Route
import me.aap.fermata.nav.route
import org.jetbrains.compose.resources.stringResource

@Serializable
sealed interface TvRoute : Route {
	@Serializable
	data object SelectType : TvRoute

	@Serializable
	data class M3uForm(val sourceId: String? = null) : TvRoute

	@Serializable
	data class XtreamForm(val sourceId: String? = null) : TvRoute

	@Serializable
	data object IptvOrgForm : TvRoute

	@Serializable
	data class Epg(val channelId: String) : TvRoute
}

object TvAddon : Addon {
	override val id = "tv"
	override val name = "TV"
	override val icon = IconRef.Res(Res.drawable.ic_tv)

	override fun PolymorphicModuleBuilder<Route>.routes() {
		subclass(TvRoute.SelectType::class, TvRoute.SelectType.serializer())
		subclass(TvRoute.M3uForm::class, TvRoute.M3uForm.serializer())
		subclass(TvRoute.XtreamForm::class, TvRoute.XtreamForm.serializer())
		subclass(TvRoute.IptvOrgForm::class, TvRoute.IptvOrgForm.serializer())
		subclass(TvRoute.Epg::class, TvRoute.Epg.serializer())
	}

	@OptIn(ExperimentalCoroutinesApi::class)
	override fun start(ctx: AddonContext) {
		val root = TvMediaProvider.route()
		ctx.launcher(id, name, icon, root, LauncherGroup.Library)
		ctx.mediaProvider(TvMediaProvider)
		ctx.searchProvider(TvSearchProvider)
		ctx.tools(listOf(tvSearchTool))
		// Main: TvMediaProvider state is main-confined; the providers are main-safe.
		ctx.homeChannels(
			combine(
				TvMediaProvider.sources,
				MediaLib.recent.map { it.firstOrNull()?.id }.distinctUntilChanged(),
				TvMediaProvider.epgLoads
			) { sources, _, _ -> sources }
				.mapLatest { sources ->
					sources.mapNotNull { src ->
						try {
							val cat = TvMediaProvider.catalog(src)
							var parent: Browsable = src
							var groups = cat.groups
							var list = cat.channels
							while (true) {
								val last = MediaLib.lastPlayed(parent)
								val g =
									groups.firstOrNull { it.name == last }
										?: if (list.isEmpty()) groups.firstOrNull() else null
								if (g == null || (g.groups.isEmpty() && g.channels.isEmpty())) break
								parent = g
								groups = g.groups
								list = g.channels
							}
							val lastCh = MediaLib.lastPlayed(parent)
							val first = list.firstOrNull { it.name == lastCh }
							val p = TvMediaProvider.provider(src)
							val now = Clock.System.now().toEpochMilliseconds() - src.timeshift * 3_600_000L
							val chans =
								listOfNotNull(first) +
									list
										.asSequence()
										.filter { it !== first }
										.take(if (first == null) HOME_ITEMS else HOME_ITEMS - 1)
										.toList()
							val items =
								chans.map { ch ->
									HomeItem(
										ch.id,
										ch.name,
										mediaLink(ch.id),
										// Xtream EPG is a network request per channel, M3U EPG is a local DB
										if (src is TvSource.M3u) {
											p
												.epg(ch, 1)
												.firstOrNull()
												?.takeIf { it.start <= now }
												?.title
										} else {
											null
										},
										// Xtream: in memory, M3U: a read of the cached playlist
										p.info(ch).icon?.takeIf { it.startsWith("https://") },
										live = ch.live
									)
								}
							HomeChannel(src.uid, src.name, items)
						} catch (e: Exception) {
							if (e is CancellationException) throw e
							Log.e(e) { "Failed to load home of TV source ${src.name}" }
							null
						}
					}
				}.flowOn(Dispatchers.Main)
		)
		ctx.homeRefresh {
			withContext(Dispatchers.Main) {
				TvMediaProvider.sources.value.forEach { src ->
					try {
						TvMediaProvider.catalog(src, true)
					} catch (e: Exception) {
						if (e is CancellationException) throw e
						Log.e(e) { "Failed to refresh TV source ${src.name}" }
					}
				}
			}
		}
		ctx.screens { nav ->
			val screen: @Composable (Route) -> Unit = { route ->
				ProvideMenuActions(
					MenuAction("tv-sources", stringResource(Res.string.tv_sources), Icons.Filled.LiveTv, {
						nav.replaceStack(id, listOf(root))
					})
				) {
					TvScreen(route, nav::push, {
						if (it is Playable) ctx.playback.play(it) else nav.push(it.route())
					}, { nav.back() })
				}
			}
			entry<MediaRoute> { screen(it) }
			entry<TvRoute.SelectType> { screen(it) }
			entry<TvRoute.M3uForm> { screen(it) }
			entry<TvRoute.XtreamForm> { screen(it) }
			entry<TvRoute.IptvOrgForm> { screen(it) }
			entry<TvRoute.Epg> { EpgScreen(it.channelId, ctx.playback) }
		}
	}
}

private const val HOME_ITEMS = 30
