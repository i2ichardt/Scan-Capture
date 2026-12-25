package com.example.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable

private val ScanCaptureDarkScheme = darkColorScheme(
    primary = SurveyCyan,
    onPrimary = ObsidianBg,
    primaryContainer = SurveyCyanDim,
    onPrimaryContainer = TextPrimary,
    secondary = SignalEmerald,
    onSecondary = ObsidianBg,
    secondaryContainer = SignalEmeraldDark,
    onSecondaryContainer = TextPrimary,
    tertiary = AmberGold,
    onTertiary = ObsidianBg,
    tertiaryContainer = AmberGoldDark,
    onTertiaryContainer = TextPrimary,
    error = CrimsonAlert,
    onError = TextPrimary,
    errorContainer = CrimsonAlertDark,
    onErrorContainer = TextPrimary,
    background = ObsidianBg,
    onBackground = TextPrimary,
    surface = SlateSurface,
    onSurface = TextPrimary,
    surfaceVariant = SlateSurfaceHigh,
    onSurfaceVariant = TextSecondary,
    outline = SlateBorder,
    outlineVariant = SlateSurfaceHigh,
)

@Composable
fun ScanCaptureTheme(
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = ScanCaptureDarkScheme,
        typography = ScanCaptureTypography,
        content = content,
    )
}
