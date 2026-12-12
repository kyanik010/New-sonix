package com.liquidtv.app.ui.components

import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.liquidtv.app.ui.theme.AppTheme
import com.liquidtv.app.ui.theme.LocalLiquidGlassTokens

/**
 * Highly-optimized Liquid Glass surface composable for Android TV & Mobile.
 *
 * Resolves colors dynamically from [AppTheme.colors] when parameters are omitted
 * (`Color.Unspecified`), adapting seamlessly across both dark obsidian/jewel themes
 * and light marble themes.
 */
@Composable
fun LiquidGlassSurface(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 16.dp,
    glassAlpha: Float = 0.14f,
    borderAlpha: Float = 0.22f,
    highlightAlpha: Float = 0.45f,
    shadowAlpha: Float = 0.3f,
    glassColor: Color = Color.Unspecified,
    borderColor: Color = Color.Unspecified,
    accentGlowColor: Color = Color.Unspecified,
    isFocused: Boolean = false,
    isPressed: Boolean = false,
    lightweight: Boolean = false,
    onClick: (() -> Unit)? = null,
    interactionSource: MutableInteractionSource = remember { MutableInteractionSource() },
    content: @Composable BoxScope.() -> Unit,
) {
    val tokens = LocalLiquidGlassTokens.current
    val colors = AppTheme.colors
    val isLight = colors.isLight

    val resolvedGlassColor = if (glassColor != Color.Unspecified) glassColor else colors.card
    val resolvedBaseBorder = if (borderColor != Color.Unspecified) borderColor else colors.border
    val resolvedFocusBorder = colors.focus
    val resolvedGlowColor = if (accentGlowColor != Color.Unspecified) accentGlowColor else colors.focusGlow

    val scaledBaseGlassAlpha = glassAlpha.coerceIn(0.06f, 0.96f)
    val scaledBaseBorderAlpha = borderAlpha.coerceIn(0.08f, 0.92f)
    val shape = remember(cornerRadius) { RoundedCornerShape(cornerRadius) }

    if (lightweight) {
        val activeGlassAlpha = if (isFocused) (scaledBaseGlassAlpha + 0.08f).coerceIn(0f, 0.96f) else scaledBaseGlassAlpha
        val activeBorderColor = if (isFocused) {
            resolvedFocusBorder.copy(alpha = tokens.focusBorderAlpha.coerceIn(0f, 1f))
        } else {
            resolvedBaseBorder.copy(alpha = scaledBaseBorderAlpha)
        }

        Box(
            modifier = modifier
                .clip(shape)
                .drawWithCache {
                    val w = size.width
                    val h = size.height
                    val cr = cornerRadius.toPx().coerceAtMost(minOf(w, h) / 2f)
                    val cRadius = CornerRadius(cr)
                    val strokeWidth = if (isFocused) 2.dp.toPx() else 1.dp.toPx()
                    val fillColor = resolvedGlassColor.copy(alpha = activeGlassAlpha)

                    onDrawBehind {
                        drawRoundRect(color = fillColor, cornerRadius = cRadius)
                        drawRoundRect(
                            color = activeBorderColor,
                            cornerRadius = cRadius,
                            style = Stroke(width = strokeWidth),
                        )
                    }
                }
                .then(
                    if (onClick != null) Modifier.clickable(
                        interactionSource = interactionSource,
                        indication = null,
                        onClick = onClick,
                    ) else Modifier
                ),
            content = content,
        )
        return
    }

    // Fast tween animations read strictly in graphicsLayer/draw phases to avoid relayout and sluggish bounce
    val focusProgressState = animateFloatAsState(
        targetValue = if (isFocused) 1f else 0f,
        animationSpec = tween(durationMillis = 90),
        label = "glass_focus",
    )

    val scaleState = animateFloatAsState(
        targetValue = when {
            isPressed -> 0.98f
            isFocused -> tokens.focusScale
            else -> 1.0f
        },
        animationSpec = tween(durationMillis = 90),
        label = "glass_scale",
    )

    val depthColor = if (isLight) colors.muted.copy(alpha = 0.10f) else Color.Black.copy(alpha = 0.14f)
    val sheenAlphaScale = if (isLight) 0.45f else 0.20f

    Box(
        modifier = modifier
            .graphicsLayer {
                val s = scaleState.value
                scaleX = s
                scaleY = s
            }
            .clip(shape)
            .drawWithCache {
                val w = size.width
                val h = size.height
                val cr = cornerRadius.toPx().coerceAtMost(minOf(w, h) / 2f)
                val cRadius = CornerRadius(cr)
                val sheenBrush = Brush.verticalGradient(
                    0.0f to Color.White,
                    0.45f to Color.Transparent,
                    startY = 0f,
                    endY = h,
                )
                val depthBrush = Brush.verticalGradient(
                    0.72f to Color.Transparent,
                    1.0f to depthColor,
                    startY = 0f,
                    endY = h,
                )
                val glowSpread = 4.dp.toPx()
                val focusedStrokeWidth = 2.dp.toPx()
                val defaultStrokeWidth = 1.dp.toPx()

                onDrawBehind {
                    val focusProgress = focusProgressState.value
                    val activeBorderAlpha = scaledBaseBorderAlpha + focusProgress * (tokens.focusBorderAlpha - scaledBaseBorderAlpha)
                    val activeGlassAlpha = (scaledBaseGlassAlpha + focusProgress * 0.08f).coerceIn(0f, 0.96f)
                    val activeHighlightAlpha = highlightAlpha + focusProgress * 0.10f

                    if (focusProgress > 0.01f) {
                        val spread = glowSpread * focusProgress
                        drawRoundRect(
                            color = resolvedGlowColor.copy(alpha = 0.14f * focusProgress),
                            topLeft = Offset(-spread, -spread),
                            size = Size(w + spread * 2f, h + spread * 2f),
                            cornerRadius = CornerRadius(cr + spread * 0.5f),
                        )
                    }

                    drawRoundRect(
                        color = resolvedGlassColor.copy(alpha = activeGlassAlpha.coerceIn(0f, 1f)),
                        cornerRadius = cRadius,
                    )

                    val topSheen = (activeHighlightAlpha * sheenAlphaScale).coerceIn(0f, 0.35f)
                    if (topSheen > 0.01f) {
                        drawRoundRect(
                            brush = sheenBrush,
                            cornerRadius = cRadius,
                            alpha = topSheen,
                        )
                    }

                    drawRoundRect(
                        brush = depthBrush,
                        cornerRadius = cRadius,
                    )

                    val borderColorToDraw = if (isFocused) resolvedFocusBorder else resolvedBaseBorder
                    drawRoundRect(
                        color = borderColorToDraw.copy(alpha = activeBorderAlpha.coerceIn(0f, 1f)),
                        cornerRadius = cRadius,
                        style = Stroke(width = if (isFocused) focusedStrokeWidth else defaultStrokeWidth),
                    )
                }
            }
            .then(
                if (onClick != null) Modifier.clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    onClick = onClick,
                ) else Modifier
            ),
        content = content,
    )
}
