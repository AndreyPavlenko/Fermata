package me.aap.fermata.mirror

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.LruCache
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class LaunchableApp(val component: ComponentName, val label: String)

/** Installed launchable apps, sorted by label. */
suspend fun launchableApps(ctx: Context): List<LaunchableApp> = withContext(Dispatchers.IO) {
	val pm = ctx.packageManager
	pm
		.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
		.map { LaunchableApp(ComponentName(it.activityInfo.packageName, it.activityInfo.name), it.loadLabel(pm).toString()) }
		.sortedBy { it.label.lowercase() }
}

/** [names] (flattened components) that are still installed, in order. */
suspend fun installedApps(ctx: Context, names: Array<String>): List<LaunchableApp> = withContext(Dispatchers.IO) {
	val pm = ctx.packageManager
	names.mapNotNull { name ->
		ComponentName.unflattenFromString(name)?.let { c ->
			runCatching { LaunchableApp(c, pm.getActivityInfo(c, 0).loadLabel(pm).toString()) }.getOrNull()
		}
	}
}

private val icons = LruCache<ComponentName, ImageBitmap>(64)

@Composable
fun appIcon(c: ComponentName, size: Dp): State<ImageBitmap?> {
	val ctx = LocalContext.current
	val px = with(LocalDensity.current) { size.roundToPx() }
	return produceState(icons[c], c, px) {
		if (value == null) {
			value =
				withContext(Dispatchers.IO) {
					runCatching {
						ctx.packageManager
							.getActivityIcon(c)
							.toBitmap(px, px)
							.asImageBitmap()
					}.getOrNull()
				}?.also { icons.put(c, it) }
		}
	}
}
