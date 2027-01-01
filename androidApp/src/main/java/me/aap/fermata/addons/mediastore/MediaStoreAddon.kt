package me.aap.fermata.addons.mediastore

import android.database.ContentObserver
import android.provider.MediaStore.Audio
import android.provider.MediaStore.Video
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import me.aap.fermata.AndroidApp
import me.aap.fermata.addon.Addon
import me.aap.fermata.addon.AddonContext
import me.aap.fermata.addon.SearchProvider
import me.aap.fermata.media.Playable
import me.aap.fermata.nav.IconRef
import me.aap.fermata.nav.LauncherGroup
import me.aap.fermata.nav.MediaRoute
import me.aap.fermata.nav.MediaSettingsRoute
import me.aap.fermata.nav.route

object MediaStoreAddon : Addon {
	override val id = "mediastore"
	override val name = "Media"
	override val icon = IconRef.Image { ICON.encodeToByteArray() }

	@OptIn(FlowPreview::class)
	override fun start(ctx: AddonContext) {
		ctx.launcher(id, name, icon, MediaRoute(MediaStoreProvider.id), LauncherGroup.Library)
		ctx.mediaProvider(MediaStoreProvider)
		ctx.searchProvider(
			object : SearchProvider {
				override val id = this@MediaStoreAddon.id
				override val title = name

				override fun search(text: String) = flow { MediaStoreProvider.search(text).forEach { emit(it) } }
			}
		)
		ctx.screens { nav ->
			entry<MediaRoute> { route ->
				MediaStoreScreen(
					route.id,
					{ if (it is Playable) ctx.playback.play(it) else nav.push(it.route()) },
					{ nav.push(MediaSettingsRoute(it.id)) }
				)
			}
		}
		ctx.launch {
			val resolver = AndroidApp.get().contentResolver
			callbackFlow {
				val observer =
					object : ContentObserver(null) {
						override fun onChange(selfChange: Boolean) {
							trySend(Unit)
						}
					}
				listOf(Audio.Media.EXTERNAL_CONTENT_URI, Video.Media.EXTERNAL_CONTENT_URI).forEach {
					resolver.registerContentObserver(it, true, observer)
				}
				awaitClose { resolver.unregisterContentObserver(observer) }
			}.debounce(2_000).collect { MediaStoreProvider.invalidate() }
		}
	}
}

/** Material `perm_media`. */
private const val ICON =
	"""<vector xmlns:android="http://schemas.android.com/apk/res/android" android:width="24dp" android:height="24dp" android:viewportWidth="24" android:viewportHeight="24"><path android:fillColor="#FF000000" android:pathData="M2,6H0v5h0.01L0,20c0,1.1 0.9,2 2,2h18v-2H2V6zM22,4h-8l-2,-2H6c-1.1,0 -1.99,0.9 -1.99,2L4,16c0,1.1 0.9,2 2,2h16c1.1,0 2,-0.9 2,-2V6c0,-1.1 -0.9,-2 -2,-2zM7,15l4.5,-6 3.5,4.51 2.5,-3.01L21,15H7z"/></vector>"""
