package com.example.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable

private val LumiaTelemetryColorScheme = darkColorScheme(
    primary = LumiaCyan,
    onPrimary = LumiaDeepBg,
    primaryContainer = LumiaSurfaceElevated,
    onPrimaryContainer = LumiaCyan,
    secondary = TelemetryGreen,
    onSecondary = LumiaDeepBg,
    secondaryContainer = LumiaSurfaceElevated,
    onSecondaryContainer = TelemetryGreen,
    tertiary = TelemetryAmber,
    onTertiary = LumiaDeepBg,
    background = LumiaDeepBg,
    onBackground = TextPrimary,
    surface = LumiaSurface,
    onSurface = TextPrimary,
    surfaceVariant = LumiaSurfaceElevated,
    onSurfaceVariant = TextSecondary,
    outline = LumiaBorder,
    error = TelemetryRed,
    onError = LumiaDeepBg
)

@Composable
fun MyApplicationTheme(
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = LumiaTelemetryColorScheme,
        typography = Typography,
        content = content
    )
}
