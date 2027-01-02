package me.aap.fermata.ui.component

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import me.aap.fermata.ui.PopupKeys

/** Survives the popup window, which resets [LocalSoftwareKeyboardController] to its own. */
val LocalCarKeyboard = staticCompositionLocalOf<SoftwareKeyboardController?> { null }

/** True in the car. Not a platform property: the phone and the car may show the app at once. */
val isCar: Boolean
	@Composable @ReadOnlyComposable
	get() = LocalCarKeyboard.current != null

/** Tracks open modal dialogs/popups so desktop heavyweight native surfaces hide while covered. */
class NativeSurfaceGuard {
	private val count = mutableIntStateOf(0)
	val hidden: Boolean by derivedStateOf { count.intValue > 0 }

	internal fun acquire() {
		count.intValue++
	}

	internal fun release() {
		if (count.intValue > 0) count.intValue--
	}
}

val LocalNativeSurfaceGuard = staticCompositionLocalOf<NativeSurfaceGuard?> { null }

@Composable
fun BlockNativeSurfaces() {
	val guard = LocalNativeSurfaceGuard.current ?: return
	DisposableEffect(guard) {
		guard.acquire()
		onDispose(guard::release)
	}
}

/** The system does not focus some car windows, such as popups, but text fields open the keyboard only in a focused one. */
@Composable
fun FocusedWindow(content: @Composable () -> Unit) {
	val info = LocalWindowInfo.current
	val focused =
		remember(info) {
			object : WindowInfo by info {
				override val isWindowFocused = true
			}
		}
	CompositionLocalProvider(LocalWindowInfo provides focused, content)
}

private object Origin : PopupPositionProvider {
	override fun calculatePosition(
		anchorBounds: IntRect,
		windowSize: IntSize,
		layoutDirection: LayoutDirection,
		popupContentSize: IntSize
	) = IntOffset.Zero
}

/** The Material dialog, or, in the car, a popup: a top level window cannot be added in the Android Auto window context. */
@Composable
fun AlertDialog(
	onDismissRequest: () -> Unit,
	confirmButton: @Composable () -> Unit,
	dismissButton: @Composable (() -> Unit)? = null,
	title: @Composable (() -> Unit)? = null,
	text: @Composable (() -> Unit)? = null
) {
	BlockNativeSurfaces()
	if (!isCar) {
		androidx.compose.material3.AlertDialog(
			onDismissRequest,
			{
				PopupKeys(onDismissRequest)
				confirmButton()
			},
			Modifier.imePadding(),
			dismissButton = dismissButton,
			title = title,
			text = text?.let { { Box(Modifier.verticalScroll(rememberScrollState())) { it() } } }
		)
	} else {
		Popup(Origin, onDismissRequest, PopupProperties(focusable = true, clippingEnabled = false)) {
			PopupKeys(onDismissRequest)
			Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
				Box(
					Modifier
						.matchParentSize()
						.background(Color.Black.copy(alpha = 0.32f))
						// Else the D-pad focus gets stuck in it, as nothing is outside of it.
						.focusProperties { canFocus = false }
						.clickable(interactionSource = null, indication = null, onClick = onDismissRequest)
				)
				Surface(
					Modifier.padding(24.dp).widthIn(min = 280.dp, max = 560.dp),
					AlertDialogDefaults.shape,
					AlertDialogDefaults.containerColor,
					tonalElevation = AlertDialogDefaults.TonalElevation
				) {
					Column(Modifier.padding(24.dp), Arrangement.spacedBy(16.dp)) {
						title?.let {
							CompositionLocalProvider(LocalContentColor provides AlertDialogDefaults.titleContentColor) {
								ProvideTextStyle(MaterialTheme.typography.headlineSmall, it)
							}
						}
						text?.let {
							CompositionLocalProvider(LocalContentColor provides AlertDialogDefaults.textContentColor) {
								ProvideTextStyle(MaterialTheme.typography.bodyMedium) {
									Box(Modifier.weight(1f, false).verticalScroll(rememberScrollState())) {
										CompositionLocalProvider(
											LocalSoftwareKeyboardController provides
												(LocalCarKeyboard.current ?: LocalSoftwareKeyboardController.current)
										) { FocusedWindow(it) }
									}
								}
							}
						}
						Row(Modifier.align(Alignment.End), Arrangement.spacedBy(8.dp)) {
							dismissButton?.invoke()
							confirmButton()
						}
					}
				}
			}
		}
	}
}
