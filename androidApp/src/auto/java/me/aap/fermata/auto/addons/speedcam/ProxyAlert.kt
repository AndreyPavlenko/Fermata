package me.aap.fermata.auto.addons.speedcam

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Typography
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.graphics.vector.VectorPath
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.createBitmap
import java.io.ByteArrayOutputStream
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import me.aap.fermata.R
import me.aap.fermata.core.util.Log
import me.aap.fermata.ui.theme.FermataTypography
import me.aap.fermata.ui.theme.ThemeSpec
import me.aap.fermata.ui.theme.colorScheme

/** [SpeedCamOverlay] as a bitmap over the car video by aa-proxy, for when no car screen shows the overlay. */
internal class ProxyAlert(private val app: Context) {
	/** Of the car overlay composition, as drawn there. */
	class Look(
		val colors: ColorScheme,
		val type: Typography,
		val density: Density,
		val corner: Dp,
		fonts: FontFamily.Resolver
	) {
		/** Not thread-safe: [show] runs one at a time. */
		val measurer =
			TextMeasurer(
				fonts,
				LocaleList(
					java.util.Locale
						.getDefault()
						.toLanguageTag()
				),
				density,
				LayoutDirection.Ltr
			)
	}

	/** Until the car overlay is composed: the default theme at the phone density. */
	@Volatile
	var look =
		Look(ThemeSpec.Presets[0].colorScheme(true), FermataTypography, Density(app), 12.dp, createFontFamilyResolver(app))

	/**
	 * The car video geometry from aa-proxy. In the manifest: aa-proxy may start before this process, which the broadcast
	 * then starts.
	 */
	class Screen : BroadcastReceiver() {
		override fun onReceive(ctx: Context, i: Intent) {
			val dpi = i.getIntExtra(EXTRA_DPI, 0)
			val side = minOf(i.getIntExtra(EXTRA_WIDTH, 0), i.getIntExtra(EXTRA_HEIGHT, 0))
			// Unknown dpi: the Android Auto default, 160 at 480 px (800x480). Bounded: any app may send it.
			density =
				when {
					i.action == ACTION_STOPPED -> 0f
					dpi > 0 -> (dpi / 160f).coerceIn(0.5f, 4f)
					side > 0 -> (side / 480f).coerceIn(0.5f, 4f)
					else -> 0f
				}
		}

		companion object {
			/** Of the car video, 0 until known. */
			@Volatile
			var density = 0f
				private set
		}
	}

	/** Main thread. An image was sent and not hidden. */
	private var shown = false

	/** Main thread. [SystemClock.uptimeMillis] of the last image sent, 0 after [hide]. */
	private var sent = 0L

	/**
	 * Main thread, one at a time, cancelled by a changed alert. Sent at most every [INTERVAL]; until cancelled, resent
	 * before the timeout, as an unchanged alert is not shown again.
	 */
	suspend fun show(a: Alert) {
		if (!shown && runCatching { app.packageManager.getPackageInfo(PKG, 0) }.isFailure) return
		delay((sent + INTERVAL - SystemClock.uptimeMillis()).milliseconds)
		// Encoded: a raw bitmap exceeds the broadcast Binder limit, and the system kills the receiver.
		val png =
			withContext(Dispatchers.Default) {
				ByteArrayOutputStream().also { draw(a, look).compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
			}
		while (true) {
			send { putExtra(EXTRA_IMAGE, png).putExtra(EXTRA_X, 0.5f).putExtra(EXTRA_Y, 0f).putExtra(EXTRA_TIMEOUT, TIMEOUT) }
			shown = true
			sent = SystemClock.uptimeMillis()
			delay((TIMEOUT - 5_000L).milliseconds)
		}
	}

	/** Main thread. */
	fun hide() {
		if (!shown) return
		shown = false
		sent = 0L
		send {}
	}

	private inline fun send(extras: Intent.() -> Unit) =
		runCatching { app.sendBroadcast(Intent(ACTION).setPackage(PKG).addFlags(FLAGS).apply(extras)) }
			.onFailure { Log.e(it) { "Failed to send the speed camera alert to $PKG" } }

	private fun draw(a: Alert, look: Look): Bitmap {
		val c = look.colors
		val tm = look.measurer
		val d = Screen.density.let { if (it > 0f) Density(it, look.density.fontScale) else look.density }
		val content = if (a.over) c.onErrorContainer else c.onSurface
		val lines =
			listOf(
				tm.measure(app.getString(a.type.title), look.type.titleMedium.copy(color = content), density = d),
				tm.measure(
					app.getString(R.string.speedcam_distance, a.distance),
					look.type.bodyLarge.copy(color = content),
					density = d
				),
				tm.measure(
					app.getString(R.string.speedcam_speed, a.speed),
					look.type.bodyMedium.copy(color = if (a.over) c.error else content, fontWeight = FontWeight.Bold),
					density = d
				)
			)
		val limit =
			if (a.limit >
				0
			) {
				tm.measure(a.limit.toString(), TextStyle(Color.Black, 20.sp, FontWeight.Bold), density = d)
			} else {
				null
			}
		with(d) {
			// As SpeedCamOverlay: 8 dp from the top, 12 dp card padding and gap, 56 dp badge with a 6 dp ring.
			val m = 8.dp.toPx()
			val p = 12.dp.toPx()
			val badge = 56.dp.toPx()
			val textH = lines.sumOf { it.size.height }.toFloat()
			val w = p * 3 + badge + lines.maxOf { it.size.width }
			val h = p * 2 + maxOf(badge, textH)
			val bmp = createBitmap(w.toInt() + 1, (h + m).toInt() + 1)
			CanvasDrawScope().draw(d, LayoutDirection.Ltr, Canvas(android.graphics.Canvas(bmp)), Size(w, h + m)) {
				translate(0f, m) {
					drawRoundRect(
						if (a.over) c.errorContainer else c.surfaceContainerHighest,
						size = Size(w, h),
						cornerRadius = CornerRadius(look.corner.toPx())
					)
					val center = Offset(p + badge / 2, h / 2)
					val ring = 6.dp.toPx()
					drawCircle(Color.White, badge / 2, center)
					drawCircle(Color.Red, (badge - ring) / 2, center, style = Stroke(ring))
					if (limit != null) {
						drawText(limit, topLeft = center - Offset(limit.size.width / 2f, limit.size.height / 2f))
					} else {
						val icon = 24.dp.toPx()
						translate(center.x - icon / 2, center.y - icon / 2) {
							scale(icon / Icons.Filled.PhotoCamera.viewportWidth, Offset.Zero) {
								Icons.Filled.PhotoCamera.root.forEach { n ->
									if (n is VectorPath) {
										drawPath(PathParser().addPathNodes(n.pathData).toPath().apply { fillType = n.pathFillType }, Color.Black)
									}
								}
							}
						}
					}
					var y = (h - textH) / 2
					lines.forEach {
						drawText(it, topLeft = Offset(p * 2 + badge, y))
						y += it.size.height
					}
				}
			}
			return bmp
		}
	}

	private companion object {
		// See me.aap.aaproxy.Overlay of aa-proxy-wireless.
		const val PKG = "me.aap.aaproxy"
		const val ACTION = "me.aap.aaproxy.action.OVERLAY"
		const val EXTRA_IMAGE = "image"
		const val EXTRA_X = "x"
		const val EXTRA_Y = "y"
		const val EXTRA_TIMEOUT = "timeout"
		const val ACTION_STOPPED = "me.aap.aaproxy.action.STOPPED"
		const val EXTRA_WIDTH = "width"
		const val EXTRA_HEIGHT = "height"
		const val EXTRA_DPI = "dpi"

		/** Background broadcasts may be held for a minute with the screen off; of the held ones only the last matters. */
		const val FLAGS = Intent.FLAG_RECEIVER_FOREGROUND or Intent.FLAG_RECEIVER_REPLACE_PENDING

		/** The maximum aa-proxy accepts: hidden explicitly. */
		const val TIMEOUT = 60_000L

		/** Minimum between changed images. */
		const val INTERVAL = 1_000L
	}
}
