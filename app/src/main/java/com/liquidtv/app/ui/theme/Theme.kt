package com.liquidtv.app.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection

val LocalAppTheme = staticCompositionLocalOf { AppThemeCatalog.defaultTheme }

object AppTheme {
    val current: ThemeDefinition
        @Composable
        @ReadOnlyComposable
        get() = LocalAppTheme.current

    val colors: ThemePalette
        @Composable
        @ReadOnlyComposable
        get() = LocalAppTheme.current.palette
}

private fun ThemeDefinition.toMaterialColorScheme(): ColorScheme {
    val p = palette
    return darkColorScheme(
        primary = p.accent,
        onPrimary = p.onAccent,
        primaryContainer = p.card2,
        onPrimaryContainer = p.text,
        secondary = p.accent2,
        onSecondary = p.onAccent,
        secondaryContainer = p.card,
        onSecondaryContainer = p.muted,
        tertiary = p.border2,
        onTertiary = p.text,
        background = p.background,
        onBackground = p.text,
        surface = p.surface,
        onSurface = p.text,
        surfaceVariant = p.card,
        onSurfaceVariant = p.muted,
        surfaceContainerHighest = p.card2,
        error = p.danger,
        onError = p.onDanger,
        outline = p.border,
        outlineVariant = p.border2,
        scrim = p.dialogScrim,
    )
}

@Composable
fun LiquidTVTheme(
    theme: ThemeDefinition = AppThemeCatalog.defaultTheme,
    content: @Composable () -> Unit,
) {
    val colorScheme = remember(theme) { theme.toMaterialColorScheme() }

    CompositionLocalProvider(
        LocalLayoutDirection provides LayoutDirection.Rtl,
        LocalAppTheme provides theme,
        LocalContentColor provides theme.palette.text,
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = LiquidMaterialTypography,
            content = content,
        )
    }
}
