package com.liquidtv.app.ui.navigation

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.liquidtv.app.R
import com.liquidtv.app.ui.theme.AppTheme
import com.liquidtv.app.ui.theme.LiquidTypography

/**
 * Navigation destinations mapped to the Mirror Bubble nav bar.
 */
enum class NavDestination(
    @StringRes val labelRes: Int,
    val icon: ImageVector,
) {
    Home(R.string.nav_home, Icons.Default.Home),
    LiveTV(R.string.nav_live_tv, Icons.Default.LiveTv),
    Movies(R.string.nav_movies, Icons.Default.Movie),
    Series(R.string.nav_series, Icons.Default.VideoLibrary),
    Categories(R.string.nav_categories, Icons.Default.GridView),
    Favorites(R.string.nav_favorites, Icons.Default.Favorite),
    Search(R.string.nav_search, Icons.Default.Search),
    Settings(R.string.nav_settings, Icons.Default.Settings),
}

private val NAV_ITEMS = NavDestination.entries
private val PillShape = RoundedCornerShape(50)

/**
 * Floating Mirror Bubble navigation bar — calm Navy/Gold identity with zero-jank cached drawing.
 */
@Composable
fun MirrorBubbleNavigation(
    selectedDestination: NavDestination,
    onDestinationSelected: (NavDestination) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scrollState = rememberScrollState()
    val colors = AppTheme.colors
    val isLight = colors.isLight

    Box(
        modifier = modifier
            .padding(horizontal = 12.dp)
            .wrapContentWidth()
            .height(52.dp)
            .drawWithCache {
                val h = size.height
                val cr = CornerRadius(h / 2f)
                val pillFill = colors.panel.copy(alpha = if (isLight) 0.92f else 0.90f)
                val borderColor = colors.border.copy(alpha = if (isLight) 0.72f else 0.65f)
                val borderStroke = Stroke(width = 1.dp.toPx())
                val topSheen = Brush.verticalGradient(
                    colors = listOf(Color.White.copy(alpha = if (isLight) 0.25f else 0.08f), Color.Transparent),
                    startY = 0f,
                    endY = h * 0.40f,
                )

                onDrawBehind {
                    drawRoundRect(color = pillFill, cornerRadius = cr)
                    drawRoundRect(brush = topSheen, cornerRadius = cr)
                    drawRoundRect(color = borderColor, cornerRadius = cr, style = borderStroke)
                }
            }
            .clip(PillShape),
        contentAlignment = Alignment.CenterStart,
    ) {
        Row(
            modifier = Modifier
                .wrapContentWidth()
                .horizontalScroll(scrollState)
                .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            NAV_ITEMS.forEach { destination ->
                NavTab(
                    destination = destination,
                    isSelected = destination == selectedDestination,
                    onSelected = { onDestinationSelected(destination) },
                )
            }
        }
    }
}

@Composable
private fun NavTab(
    destination: NavDestination,
    isSelected: Boolean,
    onSelected: () -> Unit,
) {
    val colors = AppTheme.colors
    val isLight = colors.isLight
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val labelText = stringResource(destination.labelRes)

    val activeTint = when {
        isSelected -> colors.text
        isFocused -> colors.focus
        else -> colors.textSecondary
    }

    Box(
        modifier = Modifier
            .widthIn(min = if (isSelected) 110.dp else 46.dp)
            .height(44.dp)
            .drawWithCache {
                val w = size.width
                val h = size.height
                val cr = CornerRadius(h / 2f)
                val showBubble = isSelected || isFocused
                val activeFill = if (isSelected) {
                    Brush.horizontalGradient(
                        listOf(
                            colors.selected.copy(alpha = if (isLight) 0.94f else 0.92f),
                            colors.accent.copy(alpha = if (isLight) 0.22f else 0.18f),
                        )
                    )
                } else {
                    null
                }
                val focusFill = colors.selected.copy(alpha = 0.65f)
                val strokeColor = if (isFocused) colors.focus else colors.accent.copy(alpha = 0.72f)
                val stroke = Stroke(width = if (isFocused) 1.8.dp.toPx() else 1.dp.toPx())

                onDrawBehind {
                    if (showBubble) {
                        if (activeFill != null) {
                            drawRoundRect(brush = activeFill, cornerRadius = cr, size = Size(w, h))
                        } else {
                            drawRoundRect(color = focusFill, cornerRadius = cr, size = Size(w, h))
                        }
                        drawRoundRect(color = strokeColor, cornerRadius = cr, style = stroke)
                    }
                }
            }
            .clip(PillShape)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onSelected,
            )
            .focusable(interactionSource = interactionSource)
            .padding(horizontal = if (isSelected) 14.dp else 10.dp)
            .testTag("nav_tab_${destination.name.lowercase()}"),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = destination.icon,
                contentDescription = labelText,
                tint = activeTint,
                modifier = Modifier.size(20.dp),
            )
            if (isSelected) {
                Text(
                    text = labelText,
                    style = LiquidTypography.NavLabel,
                    color = colors.text,
                    maxLines = 1,
                )
            }
        }
    }
}
