package me.aap.fermata.auto.addons.speedcam

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.aap.fermata.R

@Composable
fun SpeedCamOverlay(alert: Alert?) {
	if (alert == null) return
	Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(8.dp), Alignment.TopCenter) {
		val colors = MaterialTheme.colorScheme
		Card(
			colors =
				if (alert.over) {
					CardDefaults.cardColors(colors.errorContainer, colors.onErrorContainer)
				} else {
					CardDefaults.cardColors()
				}
		) {
			Row(Modifier.padding(12.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
				Box(
					Modifier.size(56.dp).background(Color.White, CircleShape).border(6.dp, Color.Red, CircleShape),
					Alignment.Center
				) {
					if (alert.limit > 0) {
						Text(alert.limit.toString(), color = Color.Black, fontSize = 20.sp, fontWeight = FontWeight.Bold)
					} else {
						Icon(Icons.Filled.PhotoCamera, null, tint = Color.Black)
					}
				}
				Column {
					Text(stringResource(alert.type.title), style = MaterialTheme.typography.titleMedium)
					Text(stringResource(R.string.speedcam_distance, alert.distance), style = MaterialTheme.typography.bodyLarge)
					Text(
						stringResource(R.string.speedcam_speed, alert.speed),
						color = if (alert.over) colors.error else Color.Unspecified,
						style = MaterialTheme.typography.bodyMedium,
						fontWeight = FontWeight.Bold
					)
				}
			}
		}
	}
}
