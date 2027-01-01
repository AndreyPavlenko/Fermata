package me.aap.fermata.player

import android.content.Context
import android.media.AudioManager
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView

@Composable
fun AndroidVideoSurface(
	player: Player,
	modifier: Modifier,
	onClick: (() -> Unit)?,
	onDoubleClick: (() -> Unit)?,
	onScroll: ((delta: Float) -> Unit)?
) {
	val currentOnClick by rememberUpdatedState(onClick)
	val currentOnDoubleClick by rememberUpdatedState(onDoubleClick)
	val audioManager = LocalContext.current.getSystemService(Context.AUDIO_SERVICE) as AudioManager

	key(player) {
		AndroidView(
			factory = { ctx ->
				SurfaceView(ctx).apply {
					val surface =
						VideoSurface(player) {
							// The display showing the video, e.g. the car's, not the phone's.
							display?.mode?.let { player.setMaxVideoSize(it.physicalWidth, it.physicalHeight) }
							val wh = nativeSurfaceToWindow(holder.surface)
							// The player holds its own ANativeWindow reference.
							if (wh == 0L) {
								null
							} else {
								try {
									player.attach(wh)
								} finally {
									nativeReleaseWindow(wh)
								}
							}
						}
					holder.addCallback(
						object : SurfaceHolder.Callback {
							override fun surfaceCreated(holder: SurfaceHolder) = surface.created()

							override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) = surface.changed()

							override fun surfaceDestroyed(holder: SurfaceHolder) = surface.destroyed()
						}
					)
				}
			},
			modifier =
				modifier
					.pointerInput(Unit) {
						detectTapGestures(
							onTap = { currentOnClick?.invoke() },
							onDoubleTap = { currentOnDoubleClick?.invoke() }
						)
					}.pointerInput(audioManager) {
						var accumulated = 0f
						detectVerticalDragGestures(
							onDragStart = { accumulated = 0f },
							onVerticalDrag = { _, dragAmount ->
								accumulated -= dragAmount
								while (accumulated >= 40f) {
									accumulated -= 40f
									audioManager.adjustStreamVolume(
										AudioManager.STREAM_MUSIC,
										AudioManager.ADJUST_RAISE,
										AudioManager.FLAG_SHOW_UI
									)
								}
								while (accumulated <= -40f) {
									accumulated += 40f
									audioManager.adjustStreamVolume(
										AudioManager.STREAM_MUSIC,
										AudioManager.ADJUST_LOWER,
										AudioManager.FLAG_SHOW_UI
									)
								}
							}
						)
					}
		)
	}
}
