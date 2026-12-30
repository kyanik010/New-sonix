package com.liquidtv.app.ui.navigation

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.liquidtv.app.R
import com.liquidtv.app.ui.theme.AppTheme
import com.liquidtv.app.ui.theme.LiquidTypography

/**
 * Navigation destinations mapped to the top navigation bar.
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
 * Flat top navigation bar using solid theme surface/card2/border tokens with zero glass sheen or gradients.
 */
@Composable
fun MirrorBubbleNavigation(
    selectedDestination: NavDestination,
    onDestinationSelected: (NavDestination) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scrollState = rememberScrollState()
    val colors = AppTheme.colors

    Box(
        modifier = modifier
            .padding(horizontal = 12.dp)
            .wrapContentWidth()
            .height(52.dp)
            .clip(PillShape)
            .background(colors.surface, PillShape)
            .border(1.dp, colors.border, PillShape),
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
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val labelText = stringResource(destination.labelRes)

    val activeTint = when {
        isSelected -> colors.text
        isFocused -> colors.accent2
        else -> colors.muted
    }

    val tabBackground = when {
        isSelected -> colors.card2
        isFocused -> colors.card
        else -> colors.surface
    }

    Box(
        modifier = Modifier
            .widthIn(min = if (isSelected) 110.dp else 46.dp)
            .height(44.dp)
            .clip(PillShape)
            .background(tabBackground, PillShape)
            .then(
                if (isSelected || isFocused) {
                    Modifier.border(
                        width = if (isFocused) 2.dp else 1.dp,
                        color = if (isFocused) colors.accent2 else colors.accent,
                        shape = PillShape,
                    )
                } else {
                    Modifier
                },
            )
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
