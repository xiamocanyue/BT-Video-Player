package com.btplayer.app.ui.theme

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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.btplayer.app.data.settings.ThemeMode

data class AccentPreset(
    val key: String,
    val label: String,
    val swatch: Color,
    val lightAccent: Color,
    val lightOnAccent: Color,
    val darkAccent: Color,
    val darkOnAccent: Color,
)

val AccentPresets: List<AccentPreset> = listOf(
    AccentPreset("blue", "蓝", Color(0xFF2563EB), Color(0xFF2563EB), Color.White, Color(0xFF60A5FA), Color(0xFF0A0A0C)),
    AccentPreset("purple", "紫", Color(0xFF7C3AED), Color(0xFF7C3AED), Color.White, Color(0xFFA78BFA), Color(0xFF0A0A0C)),
    AccentPreset("cyan", "青", Color(0xFF0E7490), Color(0xFF0E7490), Color.White, Color(0xFF22D3EE), Color(0xFF0A0A0C)),
    AccentPreset("green", "绿", Color(0xFF166534), Color(0xFF166534), Color.White, Color(0xFF4ADE80), Color(0xFF0A0A0C)),
    AccentPreset("amber", "橙", Color(0xFFB45309), Color(0xFFB45309), Color.White, Color(0xFFFBBF24), Color(0xFF0A0A0C)),
    AccentPreset("pink", "粉", Color(0xFFBE185D), Color(0xFFBE185D), Color.White, Color(0xFFF472B6), Color(0xFF0A0A0C)),
    AccentPreset("default", "默认", Color(0xFF52525B), Color(0xFF18181B), Color.White, Color(0xFFE4E4E7), Color(0xFF0E0E11)),
)

@Immutable
data class BtPalette(
    val isDark: Boolean,
    val windowBg: Color,
    val cardSurface: Color,
    val insetSurface: Color,
    val hairline: Color,
    val borderStrong: Color,
    val inkPrimary: Color,
    val inkBody: Color,
    val inkSecondary: Color,
    val inkMuted: Color,
    val accent: Color,
    val onAccent: Color,
    val accentTint: Color,
    val glassBg: Color,
    val glassBorder: Color,
    val success: Color,
    val warning: Color,
    val danger: Color,
)

val LocalBtPalette = staticCompositionLocalOf<BtPalette> {
    error("BtPalette not provided")
}

private fun buildPalette(dark: Boolean, accentKey: String): BtPalette {
    val preset = AccentPresets.firstOrNull { it.key == accentKey } ?: AccentPresets.first()
    val accent = if (dark) preset.darkAccent else preset.lightAccent
    val onAccent = if (dark) preset.darkOnAccent else preset.lightOnAccent
    return if (dark) {
        BtPalette(
            isDark = true,
            windowBg = Color(0xFF0E0E11),
            cardSurface = Color(0xFF19191E),
            insetSurface = Color(0xFF151519),
            hairline = Color(0xFF2D2D33),
            borderStrong = Color(0xFF363B40),
            inkPrimary = Color(0xFFD6D6DC),
            inkBody = Color(0xFFB8B8C0),
            inkSecondary = Color(0xFFA1A1AA),
            inkMuted = Color(0xFF7D8287),
            accent = accent,
            onAccent = onAccent,
            accentTint = accent.copy(alpha = 0.14f),
            glassBg = Color(0xEB19191E),
            glassBorder = Color(0xFF2D2D33),
            success = Color(0xFF4ADE80),
            warning = Color(0xFFFBBF24),
            danger = Color(0xFFF87171),
        )
    } else {
        BtPalette(
            isDark = false,
            windowBg = Color(0xFFF3F1EC),
            cardSurface = Color(0xFFFAF9F5),
            insetSurface = Color(0xFFEDEAE3),
            hairline = Color(0xFFE2DFD8),
            borderStrong = Color(0xFFD1D1D6),
            inkPrimary = Color(0xFF262629),
            inkBody = Color(0xFF4A4A4F),
            inkSecondary = Color(0xFF71717A),
            inkMuted = Color(0xFF82828C),
            accent = accent,
            onAccent = onAccent,
            accentTint = accent.copy(alpha = 0.11f),
            glassBg = Color(0xEDFAF9F5),
            glassBorder = Color(0xFFE2DFD8),
            success = Color(0xFF15803D),
            warning = Color(0xFFB45309),
            danger = Color(0xFFDC2626),
        )
    }
}

private val BtTypography = Typography(
    titleLarge = TextStyle(fontSize = 20.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold),
    titleMedium = TextStyle(fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold),
    titleSmall = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium),
    bodyMedium = TextStyle(fontSize = 13.sp, lineHeight = 19.sp, fontWeight = FontWeight.Normal),
    bodySmall = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Normal),
    labelMedium = TextStyle(fontSize = 11.sp, lineHeight = 14.sp, fontWeight = FontWeight.Medium),
    labelSmall = TextStyle(
        fontSize = 10.sp,
        lineHeight = 13.sp,
        fontWeight = FontWeight.Medium,
        fontFamily = FontFamily.Monospace,
    ),
)

@Composable
fun BtPlayerTheme(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    accentKey: String = "blue",
    content: @Composable () -> Unit,
) {
    val isDark = when (themeMode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    val palette = buildPalette(isDark, accentKey)
    val colorScheme = if (isDark) {
        darkColorScheme(
            primary = palette.accent,
            onPrimary = palette.onAccent,
            background = palette.windowBg,
            onBackground = palette.inkPrimary,
            surface = palette.cardSurface,
            onSurface = palette.inkPrimary,
            surfaceVariant = palette.insetSurface,
            onSurfaceVariant = palette.inkSecondary,
            outline = palette.hairline,
            error = palette.danger,
        )
    } else {
        lightColorScheme(
            primary = palette.accent,
            onPrimary = palette.onAccent,
            background = palette.windowBg,
            onBackground = palette.inkPrimary,
            surface = palette.cardSurface,
            onSurface = palette.inkPrimary,
            surfaceVariant = palette.insetSurface,
            onSurfaceVariant = palette.inkSecondary,
            outline = palette.hairline,
            error = palette.danger,
        )
    }

    CompositionLocalProvider(LocalBtPalette provides palette) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = BtTypography,
            content = content,
        )
    }
}
