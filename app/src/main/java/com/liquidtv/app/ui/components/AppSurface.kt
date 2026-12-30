package com.liquidtv.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.liquidtv.app.ui.theme.AppTheme

/**
 * Lightweight flat surface container.
 * Uses solid theme surface colors ([AppTheme.colors.card] / [AppTheme.colors.surface] / [AppTheme.colors.card2])
 * and crisp borders with no blur, glow, gradients, sheen, or animated draw layers.
 */
@Composable
fun AppSurface(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 16.dp,
    surfaceColor: Color = Color.Unspecified,
    borderColor: Color = Color.Unspecified,
    isFocused: Boolean = false,
    onClick: (() -> Unit)? = null,
    interactionSource: MutableInteractionSource = remember { MutableInteractionSource() },
    content: @Composable BoxScope.() -> Unit,
) {
    val colors = AppTheme.colors
    val resolvedSurface = if (surfaceColor != Color.Unspecified) surfaceColor else colors.card
    val resolvedBorder = when {
        isFocused -> colors.accent2
        borderColor != Color.Unspecified -> borderColor
        else -> colors.border
    }
    val shape = remember(cornerRadius) { RoundedCornerShape(cornerRadius) }
    val borderWidth = if (isFocused) 2.dp else 1.dp

    Box(
        modifier = modifier
            .clip(shape)
            .background(resolvedSurface, shape)
            .border(borderWidth, resolvedBorder, shape)
            .then(
                if (onClick != null) {
                    Modifier.clickable(
                        interactionSource = interactionSource,
                        indication = null,
                        onClick = onClick,
                    )
                } else {
                    Modifier
                },
            ),
        content = content,
    )
}
