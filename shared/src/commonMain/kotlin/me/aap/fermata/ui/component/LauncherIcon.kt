package me.aap.fermata.ui.component

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Spacer
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.decodeToImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalDensity
import kotlin.coroutines.cancellation.CancellationException
import me.aap.fermata.nav.IconRef
import org.jetbrains.compose.resources.decodeToImageVector
import org.jetbrains.compose.resources.painterResource

/** Resource and vector XML icons are tinted, bitmaps are shown as is. */
@Composable
fun LauncherIcon(icon: IconRef, description: String?, tint: Color, modifier: Modifier = Modifier) = when (icon) {
	is IconRef.Res -> {
		Icon(painterResource(icon.res), description, modifier, tint)
	}

	is IconRef.Image -> {
		val density = LocalDensity.current
		val image by produceState<Any?>(null, icon, density) {
			value =
				runCatching {
					val b = icon.load()
					if (isXmlIcon(b)) {
						b.decodeToImageVector(density)
					} else {
						b.decodeToImageBitmap().takeIf { it.width > 0 && it.height > 0 }
					}
				}.onFailure { if (it is CancellationException) throw it }
					.getOrNull()
		}
		when (val i = image) {
			is ImageVector -> Icon(rememberVectorPainter(i), description, modifier, tint)
			is ImageBitmap -> Image(i, description, modifier)
			else -> Spacer(modifier) // Keeps the layout stable while loading.
		}
	}
}

/** Android vector XML, else an encoded bitmap: the first byte after a BOM and whitespace is `<`. */
fun isXmlIcon(bytes: ByteArray) =
	bytes.decodeToString(0, minOf(bytes.size, 256)).trimStart { it.isWhitespace() || it == '\uFEFF' }.startsWith('<')
