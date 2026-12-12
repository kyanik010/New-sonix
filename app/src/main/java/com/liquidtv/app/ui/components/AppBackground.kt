package com.liquidtv.app.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import com.liquidtv.app.ui.theme.AppTheme
import com.liquidtv.app.ui.theme.ThemeAtmosphere

/**
 * Shared atmospheric background used by all LIQUID TV screens.
 *
 * Renders a calm cached vertical gradient plus a subtle single ambient glow
 * to keep GPU overdraw minimal on Android TV / Google TV hardware.
 */
@Composable
fun AppBackground(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val theme = AppTheme.current
    val colors = theme.palette
    val isLight = theme.isLight

    Box(
        modifier = modifier
            .fillMaxSize()
            .drawWithCache {
                val w = size.width.coerceAtLeast(1f)
                val h = size.height.coerceAtLeast(1f)

                val baseBrush = Brush.verticalGradient(
                    0.0f to colors.backgroundTop,
                    0.48f to colors.background,
                    1.0f to colors.backgroundBottom,
                    startY = 0f,
                    endY = h,
                )

                val glowCenter = when (theme.atmosphere) {
                    ThemeAtmosphere.ROYAL_NAVY -> Offset(w * 0.18f, h * 0.12f)
                    ThemeAtmosphere.CELESTIAL_CYAN -> Offset(w * 0.80f, h * 0.14f)
                    ThemeAtmosphere.RUBY_VELVET -> Offset(w * 0.22f, h * 0.15f)
                    ThemeAtmosphere.PEARL_MARBLE -> Offset(w * 0.74f, h * 0.12f)
                    ThemeAtmosphere.EMERALD_PALACE -> Offset(w * 0.20f, h * 0.16f)
                    ThemeAtmosphere.MIDNIGHT_SAPPHIRE -> Offset(w * 0.25f, h * 0.12f)
                    ThemeAtmosphere.CARRARA_MARBLE -> Offset(w * 0.20f, h * 0.14f)
                    ThemeAtmosphere.IMPERIAL_AMETHYST -> Offset(w * 0.78f, h * 0.14f)
                    ThemeAtmosphere.IMPERIAL_BRONZE -> Offset(w * 0.16f, h * 0.16f)
                    ThemeAtmosphere.BLACK_ONYX -> Offset(w * 0.72f, h * 0.14f)
                }

                val glowAlpha = if (isLight) 0.10f else 0.11f
                val subtleRadialGlow = Brush.radialGradient(
                    colors = listOf(colors.waveOne.copy(alpha = glowAlpha), Color.Transparent),
                    center = glowCenter,
                    radius = maxOf(w, h) * 0.62f,
                )

                onDrawBehind {
                    drawRect(brush = baseBrush)
                    drawRect(brush = subtleRadialGlow)
                }
            },
        content = content,
    )
}

