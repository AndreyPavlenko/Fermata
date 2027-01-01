package me.aap.fermata.ui.controls

import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.CastConnected
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.cast
import fermata.shared.generated.resources.cast_active
import fermata.shared.generated.resources.cast_stop
import me.aap.fermata.player.Caster
import me.aap.fermata.ui.component.BlockNativeSurfaces
import me.aap.fermata.ui.component.DropdownMenu
import org.jetbrains.compose.resources.stringResource

val LocalCaster = compositionLocalOf<Caster?> { null }

/**
 * Cast device picker; discovers devices while shown. [video] hides audio-only devices.
 * Checked while casting or while its menu is open: its own, or the [onClick] one, shown by [menuOpen].
 */
@Composable
fun CastButton(
	video: Boolean,
	modifier: Modifier = Modifier,
	onClick: (() -> Unit)? = null,
	menuOpen: Boolean = false
) {
	val caster = LocalCaster.current ?: return
	DisposableEffect(caster) {
		caster.discover(true)
		onDispose { caster.discover(false) }
	}
	val all by caster.devices.collectAsStateWithLifecycle()
	val target by caster.target.collectAsStateWithLifecycle()
	val devices = if (video) all.filter { it.video } else all
	var open by remember { mutableStateOf(false) }
	if (devices.isEmpty() && target == null) return
	Box(modifier) {
		ActionIconButton(target != null || open || menuOpen, onClick ?: { open = true }) {
			Icon(if (target != null) Icons.Filled.CastConnected else Icons.Filled.Cast, stringResource(Res.string.cast))
		}
		if (onClick == null) {
			if (open) BlockNativeSurfaces()
			DropdownMenu(open, onDismissRequest = { open = false }) {
				target?.let { t ->
					DropdownMenuItem({ Text(stringResource(Res.string.cast_stop, t.name)) }, {
						caster.cast(null)
						open = false
					})
				}
				devices.filter { it.id != target?.id }.forEach { d ->
					DropdownMenuItem({ Text(d.name) }, {
						caster.cast(d)
						open = false
					})
				}
			}
		}
	}
}

/** "Casting to <device>" over the idle local video surface. */
@Composable
fun CastingLabel(modifier: Modifier) {
	val caster = LocalCaster.current ?: return
	val target by caster.target.collectAsStateWithLifecycle()
	target?.let {
		Text(
			stringResource(Res.string.cast_active, it.name),
			modifier,
			MaterialTheme.colorScheme.onSurface,
			maxLines = 1,
			overflow = TextOverflow.Ellipsis
		)
	}
}
