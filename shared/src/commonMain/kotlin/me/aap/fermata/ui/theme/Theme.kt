package me.aap.fermata.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin
import kotlinx.serialization.Serializable
import me.aap.fermata.core.platform.setSystemBarStyle
import me.aap.fermata.ui.component.LocalCarKeyboard

@Serializable
data class ThemeSpec(
	val id: String,
	val name: String,
	/** RGB seed every color role is derived from. */
	val seed: Int,
	val mode: Mode = Mode.Dark,
	/** Pure black surfaces in dark mode. */
	val amoled: Boolean = false,
	/** Base corner radius, dp. */
	val corner: Int = 12
) {
	enum class Mode { System, Light, Dark }

	val builtIn get() = Presets.any { it.id == id }

	@Composable
	fun isDark() = when (mode) {
		Mode.System -> isSystemInDarkTheme()
		Mode.Dark -> true
		Mode.Light -> false
	}

	companion object {
		// Ids Dark/Light match the values of the former AppTheme enum, keeping saved preferences valid.
		val Presets =
			listOf(
				ThemeSpec("Dark", "Midnight", 0x4F6FE8, Mode.Dark),
				ThemeSpec("Light", "Daylight", 0x4F6FE8, Mode.Light),
				ThemeSpec("System", "Auto", 0x4F6FE8, Mode.System),
				ThemeSpec("Amoled", "AMOLED", 0x4F6FE8, Mode.Dark, amoled = true),
				ThemeSpec("Forest", "Forest", 0x3E9B6B, Mode.Dark),
				ThemeSpec("Sunset", "Sunset", 0xE07A3F, Mode.Dark),
				ThemeSpec("Rose", "Rose", 0xD14D7A, Mode.Light)
			)
	}
}

/** OKLCH tonal palette; tone 0..100 maps to CIE L* relative luminance with sRGB gamut clamping. */
private class Palette(h: Float, private val c: Float) {
	private val cosH = cos(h)
	private val sinH = sin(h)

	operator fun invoke(tone: Int): Color {
		if (tone <= 0) return Color.Black
		if (tone >= 100) return Color.White
		val targetY = if (tone <= 8) tone / 903.2963f else ((tone + 16f) / 116f).let { it * it * it }
		var lo = 0f
		var hi = 1f
		repeat(14) {
			val l = (lo + hi) * 0.5f
			if (luminance(l, fitChroma(l)) < targetY) lo = l else hi = l
		}
		val l = (lo + hi) * 0.5f
		return linearSrgb(l, fitChroma(l)) { r, g, b ->
			Color(r.coerceIn(0f, 1f), g.coerceIn(0f, 1f), b.coerceIn(0f, 1f), 1f, ColorSpaces.LinearSrgb)
				.convert(ColorSpaces.Srgb)
		}
	}

	private fun fitChroma(l: Float): Float {
		if (inGamut(l, c)) return c
		var lo = 0f
		var hi = c
		repeat(10) {
			val mid = (lo + hi) * 0.5f
			if (inGamut(l, mid)) lo = mid else hi = mid
		}
		return lo
	}

	private fun inGamut(l: Float, c: Float) = linearSrgb(l, c) { r, g, b -> r in 0f..1f && g in 0f..1f && b in 0f..1f }

	private fun luminance(l: Float, c: Float) = linearSrgb(l, c) { r, g, b -> 0.2126f * r + 0.7152f * g + 0.0722f * b }

	private inline fun <T> linearSrgb(l: Float, c: Float, block: (Float, Float, Float) -> T): T {
		val a = c * cosH
		val b = c * sinH
		val l1 = l + 0.3963377774f * a + 0.2158037573f * b
		val m1 = l - 0.1055613458f * a - 0.0638541728f * b
		val s1 = l - 0.0894841775f * a - 1.2914855480f * b
		val l3 = l1 * l1 * l1
		val m3 = m1 * m1 * m1
		val s3 = s1 * s1 * s1
		return block(
			+4.0767416621f * l3 - 3.3077115913f * m3 + 0.2309699292f * s3,
			-1.2684380046f * l3 + 2.6097574011f * m3 - 0.3413193965f * s3,
			-0.0041960863f * l3 - 0.7034186147f * m3 + 1.7076147010f * s3
		)
	}
}

fun ThemeSpec.colorScheme(dark: Boolean): ColorScheme {
	val oklab = Color(seed or 0xFF000000.toInt()).convert(ColorSpaces.Oklab)
	val h = atan2(oklab.blue, oklab.green)
	val c = hypot(oklab.green, oklab.blue)
	val p = Palette(h, c)
	val sec = Palette(h, min(c * 0.4f, 0.06f))
	val ter = Palette(h + (PI / 3).toFloat(), min(c * 0.6f, 0.10f))
	val n = Palette(h, min(c * 0.12f, 0.015f))
	val nv = Palette(h, min(c * 0.22f, 0.03f))
	val e = Palette(0.47f, 0.16f)

	fun Palette.t(d: Int, l: Int) = this(if (dark) d else l)

	// AMOLED blackens only the base; containers keep their tones so the tiers stay visible on black.
	fun base(d: Int, l: Int) = if (dark && amoled) Color.Black else n.t(d, l)

	val surface = base(6, 98)
	// Every role is set explicitly, so the light base only supplies the type.
	return lightColorScheme().copy(
		primary = p.t(80, 40),
		onPrimary = p.t(20, 100),
		primaryContainer = p.t(30, 90),
		onPrimaryContainer = p.t(90, 10),
		inversePrimary = p.t(40, 80),
		secondary = sec.t(80, 40),
		onSecondary = sec.t(20, 100),
		secondaryContainer = sec.t(30, 90),
		onSecondaryContainer = sec.t(90, 10),
		tertiary = ter.t(80, 40),
		onTertiary = ter.t(20, 100),
		tertiaryContainer = ter.t(30, 90),
		onTertiaryContainer = ter.t(90, 10),
		background = surface,
		onBackground = n.t(90, 10),
		surface = surface,
		onSurface = n.t(90, 10),
		surfaceTint = p.t(80, 40),
		surfaceVariant = nv.t(30, 90),
		onSurfaceVariant = nv.t(80, 30),
		inverseSurface = n.t(90, 20),
		inverseOnSurface = n.t(20, 95),
		error = e.t(80, 40),
		onError = e.t(20, 100),
		errorContainer = e.t(30, 90),
		onErrorContainer = e.t(90, 10),
		outline = nv.t(60, 50),
		outlineVariant = nv.t(30, 80),
		scrim = Color.Black,
		surfaceBright = n.t(24, 98),
		surfaceDim = base(6, 85),
		surfaceContainerLowest = base(4, 100),
		surfaceContainerLow = n.t(10, 95),
		surfaceContainer = n.t(13, 93),
		surfaceContainerHigh = n.t(17, 90),
		surfaceContainerHighest = n.t(22, 87)
	)
}

/**
 * Container and content of a checked tonal button. Light primary and secondary containers are the same color, as sRGB
 * has too little chroma at tone 90 to tell them apart.
 */
val ColorScheme.checkedTonal
	get() = if (surface.luminance() < 0.5f) primaryContainer to onPrimaryContainer else secondary to onSecondary

fun shapes(corner: Int) = corner.dp.let { c ->
	Shapes(
		extraSmall = RoundedCornerShape(c / 3),
		small = RoundedCornerShape(c * 2 / 3),
		medium = RoundedCornerShape(c),
		large = RoundedCornerShape(c * 4 / 3),
		extraLarge = RoundedCornerShape(c * 7 / 3)
	)
}

val LocalThemeSpec = staticCompositionLocalOf { ThemeSpec.Presets[0] }

@Composable
fun Theme(
	spec: ThemeSpec,
	dark: Boolean = spec.isDark(),
	systemBars: Boolean = false,
	content: @Composable () -> Unit
) {
	if (systemBars) {
		DisposableEffect(dark) {
			setSystemBarStyle(dark)
			onDispose {}
		}
	}
	val car = LocalCarKeyboard.current != null
	CompositionLocalProvider(LocalThemeSpec provides spec) {
		MaterialTheme(
			colorScheme = remember(spec, dark) { spec.colorScheme(dark) },
			shapes = remember(spec.corner) { shapes(spec.corner) },
			typography = if (car) CarTypography else FermataTypography,
			content = content
		)
	}
}
