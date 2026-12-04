package com.awd.teledrive.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.awd.teledrive.R

/**
 * Inter for reading text, Plus Jakarta Sans for headings. Both are SIL OFL 1.1 (see /licenses).
 * Scripts these fonts do not cover (e.g. Bengali) fall back to the system font automatically.
 */
val InterFamily = FontFamily(
    Font(R.font.inter_regular, FontWeight.Normal),
    Font(R.font.inter_medium, FontWeight.Medium),
    Font(R.font.inter_semibold, FontWeight.SemiBold),
    Font(R.font.inter_semibold, FontWeight.Bold)
)

val JakartaFamily = FontFamily(
    Font(R.font.jakarta_semibold, FontWeight.Normal),
    Font(R.font.jakarta_semibold, FontWeight.Medium),
    Font(R.font.jakarta_semibold, FontWeight.SemiBold),
    Font(R.font.jakarta_bold, FontWeight.Bold),
    Font(R.font.jakarta_bold, FontWeight.ExtraBold)
)

private fun display(size: Int, line: Int, spacing: Double = 0.0) = TextStyle(
    fontFamily = JakartaFamily,
    fontWeight = FontWeight.Bold,
    fontSize = size.sp,
    lineHeight = line.sp,
    letterSpacing = spacing.sp
)

private fun text(size: Int, line: Int, weight: FontWeight, spacing: Double) = TextStyle(
    fontFamily = InterFamily,
    fontWeight = weight,
    fontSize = size.sp,
    lineHeight = line.sp,
    letterSpacing = spacing.sp
)

val Typography = Typography(
    displayLarge = display(52, 60, -0.5),
    displayMedium = display(42, 50, -0.4),
    displaySmall = display(34, 42, -0.3),
    headlineLarge = display(30, 38, -0.3),
    headlineMedium = display(26, 34, -0.2),
    headlineSmall = display(22, 30, -0.1),
    titleLarge = display(20, 28, -0.1).copy(fontWeight = FontWeight.SemiBold),
    titleMedium = text(16, 24, FontWeight.SemiBold, 0.0),
    titleSmall = text(14, 20, FontWeight.SemiBold, 0.05),
    bodyLarge = text(16, 24, FontWeight.Normal, 0.1),
    bodyMedium = text(14, 20, FontWeight.Normal, 0.1),
    bodySmall = text(12, 17, FontWeight.Normal, 0.15),
    labelLarge = text(14, 20, FontWeight.Medium, 0.1),
    labelMedium = text(12, 16, FontWeight.Medium, 0.3),
    labelSmall = text(11, 16, FontWeight.Medium, 0.4)
)
