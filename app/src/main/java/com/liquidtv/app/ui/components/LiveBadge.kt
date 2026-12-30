package com.liquidtv.app.ui.components

import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.liquidtv.app.ui.theme.AppTheme

@Composable
fun LoadingSpinner(
    modifier: Modifier = Modifier,
    size: Dp = 48.dp,
    strokeWidth: Dp = 4.dp,
    color: Color = Color.Unspecified,
    trackColor: Color = Color.Unspecified,
) {
    val colors = AppTheme.colors
    val resolvedColor = if (color != Color.Unspecified) color else colors.accent
    val resolvedTrack = if (trackColor != Color.Unspecified) trackColor else colors.border2

    CircularProgressIndicator(
        modifier = modifier.size(size),
        color = resolvedColor,
        trackColor = resolvedTrack,
        strokeWidth = strokeWidth,
        strokeCap = StrokeCap.Round,
    )
}
