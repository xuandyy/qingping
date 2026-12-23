package com.qingping.app.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

@Immutable
data class QingPingColors(
    val canvas: Color,
    val surface: Color,
    val subtleBlock: Color,
    val segmentSelected: Color,
    val switchOffTrack: Color,
    val switchOffThumb: Color,
    val hairline: Color,
    val inkPrimary: Color,
    val inkSecondary: Color,
    val inkTertiary: Color,
    val cobalt: Color,
    val cobaltSoft: Color,
    val cobaltOnAccent: Color,
    val pendingText: Color,
    val pendingBg: Color,
    val danger: Color
)

private val LightQingPingColors = QingPingColors(
    canvas = Color(0xFFF4F6F9),
    surface = Color(0xFFFFFFFF),
    subtleBlock = Color(0xFFECEFF4),
    segmentSelected = Color(0xFFFFFFFF),
    switchOffTrack = Color(0xFFCBD5E1),
    switchOffThumb = Color(0xFFFFFFFF),
    hairline = Color(0xFFE2E8F0),
    inkPrimary = Color(0xFF0F172A),
    inkSecondary = Color(0xFF64748B),
    inkTertiary = Color(0xFF94A3B8),
    cobalt = Color(0xFF1D4ED8),
    cobaltSoft = Color(0xFFEFF6FF),
    cobaltOnAccent = Color(0xFFFFFFFF),
    pendingText = Color(0xFFB45309),
    pendingBg = Color(0xFFFEF3C7),
    danger = Color(0xFFB91C1C)
)

private val DarkQingPingColors = QingPingColors(
    canvas = Color(0xFF0B1120),
    surface = Color(0xFF111827),
    subtleBlock = Color(0xFF1E293B),
    segmentSelected = Color(0xFF283548),
    switchOffTrack = Color(0xFF334155),
    switchOffThumb = Color(0xFFE2E8F0),
    hairline = Color(0xFF1F2937),
    inkPrimary = Color(0xFFF8FAFC),
    inkSecondary = Color(0xFF94A3B8),
    inkTertiary = Color(0xFF64748B),
    cobalt = Color(0xFF3B82F6),
    cobaltSoft = Color(0xFF172554),
    cobaltOnAccent = Color(0xFFFFFFFF),
    pendingText = Color(0xFFFBBF24),
    pendingBg = Color(0xFF451A03),
    danger = Color(0xFFF87171)
)

val LocalQingPingColors = staticCompositionLocalOf { LightQingPingColors }

private val QingPingTypography = Typography(
    headlineLarge = TextStyle(
        fontSize = 28.sp,
        lineHeight = 34.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = (-0.4).sp
    ),
    headlineMedium = TextStyle(
        fontSize = 22.sp,
        lineHeight = 28.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.2).sp
    ),
    titleMedium = TextStyle(
        fontSize = 16.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.SemiBold
    ),
    bodyMedium = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Normal
    ),
    bodySmall = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Normal
    ),
    labelMedium = TextStyle(
        fontSize = 13.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.Medium
    )
)

@Composable
fun QingPingTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val palette = if (darkTheme) DarkQingPingColors else LightQingPingColors
    val materialScheme = if (darkTheme) {
        darkColorScheme(
            primary = palette.cobalt,
            onPrimary = palette.cobaltOnAccent,
            background = palette.canvas,
            onBackground = palette.inkPrimary,
            surface = palette.surface,
            onSurface = palette.inkPrimary,
            surfaceVariant = palette.subtleBlock,
            onSurfaceVariant = palette.inkSecondary,
            outline = palette.hairline,
            error = palette.danger
        )
    } else {
        lightColorScheme(
            primary = palette.cobalt,
            onPrimary = palette.cobaltOnAccent,
            background = palette.canvas,
            onBackground = palette.inkPrimary,
            surface = palette.surface,
            onSurface = palette.inkPrimary,
            surfaceVariant = palette.subtleBlock,
            onSurfaceVariant = palette.inkSecondary,
            outline = palette.hairline,
            error = palette.danger
        )
    }

    CompositionLocalProvider(LocalQingPingColors provides palette) {
        MaterialTheme(
            colorScheme = materialScheme,
            typography = QingPingTypography,
            content = content
        )
    }
}
