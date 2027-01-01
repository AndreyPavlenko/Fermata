package me.aap.fermata.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** Tabular figures: fixed-width digits for durations, timestamps, EPG ranges, bitrates and speeds. */
val TextStyle.tnum get() = copy(fontFeatureSettings = "tnum")

val FermataTypography =
	Typography(
		headlineLarge =
			TextStyle(
				fontWeight = FontWeight.SemiBold,
				fontSize = 32.sp,
				lineHeight = 40.sp,
				letterSpacing = 0.sp
			),
		headlineMedium =
			TextStyle(
				fontWeight = FontWeight.SemiBold,
				fontSize = 28.sp,
				lineHeight = 36.sp,
				letterSpacing = 0.sp
			),
		titleLarge =
			TextStyle(
				fontWeight = FontWeight.Medium,
				fontSize = 22.sp,
				lineHeight = 28.sp,
				letterSpacing = 0.sp
			),
		titleMedium =
			TextStyle(
				fontWeight = FontWeight.Medium,
				fontSize = 16.sp,
				lineHeight = 24.sp,
				letterSpacing = 0.15.sp
			),
		titleSmall =
			TextStyle(
				fontWeight = FontWeight.Medium,
				fontSize = 14.sp,
				lineHeight = 20.sp,
				letterSpacing = 0.1.sp
			),
		bodyLarge =
			TextStyle(
				fontWeight = FontWeight.Normal,
				fontSize = 16.sp,
				lineHeight = 24.sp,
				letterSpacing = 0.5.sp
			),
		bodyMedium =
			TextStyle(
				fontWeight = FontWeight.Normal,
				fontSize = 14.sp,
				lineHeight = 20.sp,
				letterSpacing = 0.25.sp
			),
		labelLarge =
			TextStyle(
				fontWeight = FontWeight.Medium,
				fontSize = 14.sp,
				lineHeight = 20.sp,
				letterSpacing = 0.1.sp
			),
		labelMedium =
			TextStyle(
				fontWeight = FontWeight.Medium,
				fontSize = 12.sp,
				lineHeight = 16.sp,
				letterSpacing = 0.5.sp
			),
		labelSmall =
			TextStyle(
				fontWeight = FontWeight.Medium,
				fontSize = 11.sp,
				lineHeight = 16.sp,
				letterSpacing = 0.5.sp
			)
	)

/** Car-mode typography: raises the 11–12 sp floor to 14–16 sp for glanceability while driving. */
val CarTypography =
	FermataTypography.copy(
		titleMedium = FermataTypography.titleMedium.copy(fontSize = 18.sp, lineHeight = 24.sp),
		titleSmall = FermataTypography.titleSmall.copy(fontSize = 16.sp, lineHeight = 22.sp),
		bodyLarge = FermataTypography.bodyLarge.copy(fontSize = 17.sp, lineHeight = 24.sp),
		bodyMedium = FermataTypography.bodyMedium.copy(fontSize = 16.sp, lineHeight = 22.sp),
		bodySmall = FermataTypography.bodySmall.copy(fontSize = 14.sp, lineHeight = 20.sp),
		labelLarge = FermataTypography.labelLarge.copy(fontSize = 16.sp, lineHeight = 22.sp),
		labelMedium = FermataTypography.labelMedium.copy(fontSize = 15.sp, lineHeight = 20.sp),
		labelSmall = FermataTypography.labelSmall.copy(fontSize = 14.sp, lineHeight = 18.sp)
	)
