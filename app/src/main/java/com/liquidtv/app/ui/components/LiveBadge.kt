package com.liquidtv.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.liquidtv.app.ui.theme.AppTheme
import com.liquidtv.app.ui.theme.LiquidTypography

/**
 * Crisp static LIVE indicator pill badge using theme danger/onDanger tokens.
 */
@Composable
fun LiveBadge(modifier: Modifier = Modifier) {
    val colors = AppTheme.colors
    val shape = RoundedCornerShape(50)

    Box(
        modifier = modifier
            .clip(shape)
            .background(colors.danger)
            .padding(horizontal = 7.dp, vertical = 3.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(colors.onDanger),
            )

            Text(
                text = "مباشر",
                style = LiquidTypography.LabelSmall,
                color = colors.onDanger,
            )
        }
    }
}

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
