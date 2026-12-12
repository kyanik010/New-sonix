package com.liquidtv.app.ui.screens.player

import android.view.KeyEvent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.LiveTv
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.SubcomposeAsyncImage
import com.liquidtv.app.domain.model.Channel
import com.liquidtv.app.domain.model.ChannelEpgSummary
import com.liquidtv.app.domain.model.MediaType
import com.liquidtv.app.player.PlayerUiState
import com.liquidtv.app.player.PlayerViewModel
import com.liquidtv.app.ui.components.LiquidGlassSurface
import com.liquidtv.app.ui.components.LiveBadge
import com.liquidtv.app.ui.theme.AppTheme
import com.liquidtv.app.ui.theme.LiquidTypography
import com.liquidtv.app.ui.utils.calculateEpgProgress
import com.liquidtv.app.ui.utils.formatEpgTimeRange
import java.util.Locale

@Composable
fun PlayerChannelInfoOverlay(
    channel: Channel,
    mediaType: MediaType,
    channelNumber: Int?,
    epgSummary: ChannelEpgSummary,
    isPlaying: Boolean,
    isBuffering: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = AppTheme.colors
    LiquidGlassSurface(
        modifier = modifier
            .widthIn(min = 280.dp, max = 560.dp)
            .testTag("player_channel_info_overlay"),
        cornerRadius = 20.dp,
        glassAlpha = 0.88f,
        glassColor = colors.panel,
        borderAlpha = 0.65f,
        borderColor = colors.border,
        lightweight = true,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                ChannelLogoBox(
                    logoUrl = channel.logoUrl,
                    contentDescription = channel.name,
                    mediaType = mediaType,
                    size = 52.dp,
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (channelNumber != null && mediaType == MediaType.LIVE) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(colors.accent.copy(alpha = 0.22f))
                                    .border(1.dp, colors.accent.copy(alpha = 0.5f), RoundedCornerShape(8.dp))
                                    .padding(horizontal = 7.dp, vertical = 2.dp)
                                    .testTag("channel_info_number"),
                            ) {
                                Text(
                                    text = String.format(Locale.US, "%03d", channelNumber),
                                    style = LiquidTypography.LabelMedium.copy(fontWeight = FontWeight.Bold),
                                    color = colors.accentText,
                                    maxLines = 1,
                                )
                            }
                        }
                        Text(
                            text = channel.name,
                            style = LiquidTypography.TitleMedium.copy(fontWeight = FontWeight.Bold),
                            color = colors.text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (mediaType == MediaType.LIVE) {
                            LiveBadge()
                        } else {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(colors.surface.copy(alpha = 0.85f))
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                            ) {
                                Text(
                                    text = if (mediaType == MediaType.SERIES_EPISODE) "حلقة" else "فيلم",
                                    style = LiquidTypography.LabelSmall,
                                    color = colors.accentText,
                                )
                            }
                        }

                        if (!channel.groupTitle.isNullOrBlank()) {
                            Text(
                                text = channel.groupTitle,
                                style = LiquidTypography.LabelMedium,
                                color = colors.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                        }

                        val statusText = when {
                            isBuffering -> "• جاري التحميل"
                            isPlaying -> "• قيد التشغيل"
                            else -> "• متوقف مؤقتاً"
                        }
                        Text(
                            text = statusText,
                            style = LiquidTypography.LabelSmall,
                            color = if (isBuffering) colors.warning else colors.textSecondary,
                            maxLines = 1,
                        )
                    }
                }
            }

            val currentProgram = epgSummary.current
            val nextProgram = epgSummary.next
            if (currentProgram != null || nextProgram != null) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(colors.border.copy(alpha = 0.35f)),
                )
            }
            if (currentProgram != null) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("channel_info_epg_current"),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "الآن: ${currentProgram.title}",
                            style = LiquidTypography.BodySmall.copy(fontWeight = FontWeight.SemiBold),
                            color = colors.text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = formatEpgTimeRange(currentProgram.startTimeMs, currentProgram.endTimeMs),
                            style = LiquidTypography.LabelSmall,
                            color = colors.accentText,
                            maxLines = 1,
                        )
                    }
                    LinearProgressIndicator(
                        progress = {
                            calculateEpgProgress(
                                startMs = currentProgram.startTimeMs,
                                endMs = currentProgram.endTimeMs,
                            )
                        },
                        color = colors.accent,
                        trackColor = colors.border.copy(alpha = 0.35f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .clip(RoundedCornerShape(2.dp)),
                    )
                }
            }
            if (nextProgram != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("channel_info_epg_next"),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "التالي: ${nextProgram.title}",
                        style = LiquidTypography.LabelMedium,
                        color = colors.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = formatEpgTimeRange(nextProgram.startTimeMs, nextProgram.endTimeMs),
                        style = LiquidTypography.LabelSmall,
                        color = colors.muted,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

data class GuideGroupTab(
    val key: String?,
    val label: String,
    val count: Int,
)

@Composable
fun MiniChannelGuideOverlay(
    uiState: PlayerUiState,
    onSelectGroup: (String?) -> Unit,
    onFocusChannel: (Channel) -> Unit,
    onSelectChannel: (channel: Channel, scrollIndex: Int, scrollOffset: Int) -> Unit,
    onClose: (scrollIndex: Int, scrollOffset: Int) -> Unit,
) {
    val colors = AppTheme.colors
    val allChannels = uiState.allChannels

    val channelNumbersById = remember(allChannels) {
        buildMap {
            allChannels.forEachIndexed { idx, ch ->
                put(ch.id, ch.channelNumber?.takeIf { it > 0 } ?: (idx + 1))
            }
        }
    }

    val groupTabs = remember(allChannels) {
        buildList {
            add(GuideGroupTab(key = null, label = "الكل", count = allChannels.size))
            val favCount = allChannels.count { it.isFavorite }
            if (favCount > 0) {
                add(GuideGroupTab(key = PlayerViewModel.GUIDE_GROUP_FAVORITES, label = "المفضلة", count = favCount))
            }
            val seenGroups = LinkedHashMap<String, Int>()
            allChannels.forEach { ch ->
                val g = ch.groupTitle?.trim()?.takeIf { it.isNotEmpty() } ?: return@forEach
                seenGroups[g] = (seenGroups[g] ?: 0) + 1
            }
            seenGroups.forEach { (g, count) ->
                add(GuideGroupTab(key = g, label = g, count = count))
            }
        }
    }

    val filteredChannels = remember(allChannels, uiState.guideSelectedGroup) {
        when (uiState.guideSelectedGroup) {
            null -> allChannels
            PlayerViewModel.GUIDE_GROUP_FAVORITES -> allChannels.filter { it.isFavorite }
            else -> allChannels.filter { it.groupTitle?.trim() == uiState.guideSelectedGroup?.trim() }
        }
    }

    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = uiState.guideScrollIndex.coerceIn(0, (filteredChannels.size - 1).coerceAtLeast(0)),
        initialFirstVisibleItemScrollOffset = uiState.guideScrollOffset.coerceAtLeast(0),
    )

    val focusedChannel = remember(filteredChannels, uiState.guideFocusedChannelId, uiState.channel) {
        filteredChannels.firstOrNull { it.id == uiState.guideFocusedChannelId }
            ?: filteredChannels.firstOrNull { it.id == uiState.channel?.id }
            ?: filteredChannels.firstOrNull()
    }

    val initialFocusRequester = remember { FocusRequester() }
    LaunchedEffect(uiState.showChannelGuide, uiState.guideSelectedGroup) {
        if (uiState.showChannelGuide && filteredChannels.isNotEmpty()) {
            val targetIdx = filteredChannels.indexOfFirst { it.id == focusedChannel?.id }
                .takeIf { it >= 0 } ?: 0
            if (targetIdx !in listState.firstVisibleItemIndex..(listState.firstVisibleItemIndex + 6)) {
                listState.scrollToItem(targetIdx)
            }
            try {
                initialFocusRequester.requestFocus()
            } catch (_: Exception) {}
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.horizontalGradient(
                    colors = listOf(
                        colors.background.copy(alpha = 0.84f),
                        colors.background.copy(alpha = 0.58f),
                        Color.Black.copy(alpha = 0.42f),
                    ),
                ),
            )
            .onKeyEvent { event ->
                if (event.nativeKeyEvent.action == KeyEvent.ACTION_DOWN) {
                    when (event.nativeKeyEvent.keyCode) {
                        KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                            onClose(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset)
                            true
                        }
                        else -> false
                    }
                } else false
            }
            .testTag("mini_channel_guide_overlay"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = 24.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Header + Close
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.LiveTv,
                        contentDescription = null,
                        tint = colors.accentText,
                        modifier = Modifier.size(24.dp),
                    )
                    Text(
                        text = "دليل القنوات السريع",
                        style = LiquidTypography.TitleLarge.copy(fontWeight = FontWeight.Bold),
                        color = colors.text,
                    )
                    Text(
                        text = "(${filteredChannels.size} قناة)",
                        style = LiquidTypography.LabelMedium,
                        color = colors.textSecondary,
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = "موافق للتشغيل • رجوع للإغلاق",
                        style = LiquidTypography.LabelSmall,
                        color = colors.textSecondary,
                    )
                    IconButton(
                        onClick = {
                            onClose(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset)
                        },
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("mini_guide_close_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = "إغلاق دليل القنوات",
                            tint = colors.text,
                        )
                    }
                }
            }

            // Group Tabs Row
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(horizontal = 2.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("mini_guide_group_tabs"),
            ) {
                items(groupTabs, key = { it.key ?: "__all__" }) { tab ->
                    val selected = tab.key == uiState.guideSelectedGroup
                    GuideGroupChip(
                        label = "${tab.label} (${tab.count})",
                        selected = selected,
                        onClick = { onSelectGroup(tab.key) },
                        modifier = Modifier.testTag("guide_tab_${tab.key ?: "all"}"),
                    )
                }
            }

            // Main Split Pane: Channel List + Focused Channel Preview
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                val showPreviewPane = maxWidth >= 680.dp
                Row(
                    modifier = Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    LiquidGlassSurface(
                        modifier = Modifier
                            .weight(if (showPreviewPane) 0.56f else 1f)
                            .fillMaxHeight(),
                        cornerRadius = 20.dp,
                        glassAlpha = 0.84f,
                        glassColor = colors.panel,
                        borderAlpha = 0.55f,
                        borderColor = colors.border,
                        lightweight = true,
                    ) {
                        if (filteredChannels.isEmpty()) {
                            Box(
                                modifier = Modifier.fillMaxSize(),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = "لا توجد قنوات ضمن هذه المجموعة.",
                                    style = LiquidTypography.BodyMedium,
                                    color = colors.textSecondary,
                                )
                            }
                        } else {
                            LazyColumn(
                                state = listState,
                                contentPadding = PaddingValues(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier
                                    .fillMaxSize()
                                    .testTag("mini_guide_channel_list"),
                            ) {
                                itemsIndexed(
                                    items = filteredChannels,
                                    key = { _, ch -> ch.id },
                                ) { idx, ch ->
                                    val isCurrentPlaying = ch.id == uiState.channel?.id
                                    val isFocusedTarget = ch.id == focusedChannel?.id
                                    val displayNum = channelNumbersById[ch.id] ?: (idx + 1)
                                    val rowModifier = if (isFocusedTarget) {
                                        Modifier.focusRequester(initialFocusRequester)
                                    } else {
                                        Modifier
                                    }
                                    MiniGuideChannelRow(
                                        channel = ch,
                                        displayNumber = displayNum,
                                        isPlaying = isCurrentPlaying,
                                        isFocusedTarget = isFocusedTarget,
                                        onFocused = { onFocusChannel(ch) },
                                        onClick = {
                                            onSelectChannel(
                                                ch,
                                                listState.firstVisibleItemIndex,
                                                listState.firstVisibleItemScrollOffset,
                                            )
                                        },
                                        modifier = rowModifier.testTag("guide_channel_row_${ch.id}"),
                                    )
                                }
                            }
                        }
                    }

                    if (showPreviewPane && focusedChannel != null) {
                        MiniGuidePreviewCard(
                            channel = focusedChannel,
                            channelNumber = channelNumbersById[focusedChannel.id],
                            isCurrentlyPlaying = focusedChannel.id == uiState.channel?.id,
                            epgSummary = if (focusedChannel.id == uiState.channel?.id &&
                                uiState.guideFocusedEpg.current == null &&
                                uiState.guideFocusedEpg.next == null
                            ) {
                                uiState.epgSummary
                            } else {
                                uiState.guideFocusedEpg
                            },
                            modifier = Modifier
                                .weight(0.44f)
                                .fillMaxHeight(),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MiniGuideChannelRow(
    channel: Channel,
    displayNumber: Int,
    isPlaying: Boolean,
    isFocusedTarget: Boolean,
    onFocused: () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = AppTheme.colors
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()

    val bgColor = when {
        isFocused -> colors.selected
        isPlaying -> colors.accent.copy(alpha = 0.18f)
        isFocusedTarget -> colors.surface.copy(alpha = 0.72f)
        else -> colors.surface.copy(alpha = 0.48f)
    }
    val borderColor = when {
        isFocused -> colors.focus
        isPlaying -> colors.accent
        else -> colors.border.copy(alpha = 0.35f)
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 54.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(bgColor)
            .border(if (isFocused) 2.dp else 1.dp, borderColor, RoundedCornerShape(14.dp))
            .onFocusChanged { focusState ->
                if (focusState.isFocused) {
                    onFocused()
                }
            }
            .focusable(interactionSource = interactionSource)
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = String.format(Locale.US, "%03d", displayNumber),
            style = LiquidTypography.LabelMedium.copy(fontWeight = FontWeight.Bold),
            color = if (isPlaying || isFocused) colors.accentText else colors.textSecondary,
        )

        ChannelLogoBox(
            logoUrl = channel.logoUrl,
            contentDescription = channel.name,
            mediaType = MediaType.LIVE,
            size = 36.dp,
        )

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = channel.name,
                style = LiquidTypography.BodyMedium.copy(
                    fontWeight = if (isPlaying || isFocused) FontWeight.Bold else FontWeight.Medium,
                ),
                color = colors.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!channel.groupTitle.isNullOrBlank()) {
                Text(
                    text = channel.groupTitle,
                    style = LiquidTypography.LabelSmall,
                    color = colors.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        if (channel.isFavorite) {
            Icon(
                imageVector = Icons.Filled.Favorite,
                contentDescription = "مفضلة",
                tint = colors.danger,
                modifier = Modifier.size(16.dp),
            )
        }

        if (isPlaying) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(colors.accent.copy(alpha = 0.24f))
                    .padding(horizontal = 6.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Icon(
                    imageVector = Icons.Filled.PlayArrow,
                    contentDescription = null,
                    tint = colors.accentText,
                    modifier = Modifier.size(14.dp),
                )
                Text(
                    text = "يُعرض الآن",
                    style = LiquidTypography.LabelSmall.copy(fontSize = 10.sp, fontWeight = FontWeight.Bold),
                    color = colors.accentText,
                )
            }
        }
    }
}

@Composable
private fun MiniGuidePreviewCard(
    channel: Channel,
    channelNumber: Int?,
    isCurrentlyPlaying: Boolean,
    epgSummary: ChannelEpgSummary,
    modifier: Modifier = Modifier,
) {
    val colors = AppTheme.colors
    LiquidGlassSurface(
        modifier = modifier.testTag("mini_guide_preview_card"),
        cornerRadius = 20.dp,
        glassAlpha = 0.82f,
        glassColor = colors.panel,
        borderAlpha = 0.55f,
        borderColor = colors.border,
        lightweight = true,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                ChannelLogoBox(
                    logoUrl = channel.logoUrl,
                    contentDescription = channel.name,
                    mediaType = MediaType.LIVE,
                    size = 64.dp,
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (channelNumber != null) {
                            Text(
                                text = "#${String.format(Locale.US, "%03d", channelNumber)}",
                                style = LiquidTypography.LabelMedium.copy(fontWeight = FontWeight.Bold),
                                color = colors.accentText,
                            )
                        }
                        if (isCurrentlyPlaying) {
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(colors.accent.copy(alpha = 0.24f))
                                    .border(1.dp, colors.accent.copy(alpha = 0.55f), RoundedCornerShape(50))
                                    .padding(horizontal = 8.dp, vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.PlayArrow,
                                    contentDescription = null,
                                    tint = colors.accentText,
                                    modifier = Modifier.size(12.dp),
                                )
                                Text(
                                    text = "يُعرض الآن",
                                    style = LiquidTypography.LabelSmall.copy(fontWeight = FontWeight.Bold),
                                    color = colors.accentText,
                                )
                            }
                        }
                    }
                    Text(
                        text = channel.name,
                        style = LiquidTypography.TitleMedium.copy(fontWeight = FontWeight.Bold),
                        color = colors.text,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!channel.groupTitle.isNullOrBlank()) {
                        Text(
                            text = channel.groupTitle,
                            style = LiquidTypography.BodySmall,
                            color = colors.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(colors.border.copy(alpha = 0.35f)),
            )

            val currentProgram = epgSummary.current
            val nextProgram = epgSummary.next
            if (currentProgram == null && nextProgram == null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Schedule,
                        contentDescription = null,
                        tint = colors.muted,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = "دليل البرامج غير متوفر لهذه القناة حالياً",
                        style = LiquidTypography.BodySmall,
                        color = colors.muted,
                    )
                }
            } else {
                if (currentProgram != null) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "البرنامج الحالي",
                            style = LiquidTypography.LabelSmall,
                            color = colors.accentText,
                        )
                        Text(
                            text = currentProgram.title,
                            style = LiquidTypography.TitleSmall.copy(fontWeight = FontWeight.Bold),
                            color = colors.text,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = formatEpgTimeRange(currentProgram.startTimeMs, currentProgram.endTimeMs),
                            style = LiquidTypography.LabelSmall,
                            color = colors.textSecondary,
                        )
                        LinearProgressIndicator(
                            progress = {
                                calculateEpgProgress(
                                    startMs = currentProgram.startTimeMs,
                                    endMs = currentProgram.endTimeMs,
                                )
                            },
                            color = colors.accent,
                            trackColor = colors.border.copy(alpha = 0.35f),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(5.dp)
                                .clip(RoundedCornerShape(3.dp)),
                        )
                        if (!currentProgram.description.isNullOrBlank()) {
                            Text(
                                text = currentProgram.description,
                                style = LiquidTypography.BodySmall,
                                color = colors.textSecondary,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                if (nextProgram != null) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "التالي • ${formatEpgTimeRange(nextProgram.startTimeMs, nextProgram.endTimeMs)}",
                            style = LiquidTypography.LabelSmall,
                            color = colors.muted,
                        )
                        Text(
                            text = nextProgram.title,
                            style = LiquidTypography.BodyMedium,
                            color = colors.text,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun GuideGroupChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = AppTheme.colors
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()

    Box(
        modifier = modifier
            .heightIn(min = 42.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(
                when {
                    isFocused -> colors.accent
                    selected -> colors.selected
                    else -> colors.surface.copy(alpha = 0.72f)
                },
            )
            .border(
                BorderStroke(
                    width = if (isFocused) 2.5.dp else 1.dp,
                    color = if (isFocused) colors.focus else if (selected) colors.accent else colors.border,
                ),
                RoundedCornerShape(14.dp),
            )
            .focusable(interactionSource = interactionSource)
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = LiquidTypography.LabelMedium.copy(
                fontWeight = if (selected || isFocused) FontWeight.Bold else FontWeight.Medium,
            ),
            color = if (isFocused) colors.onAccent else colors.text,
            maxLines = 1,
        )
    }
}

@Composable
fun ChannelLogoBox(
    logoUrl: String?,
    contentDescription: String,
    mediaType: MediaType,
    size: androidx.compose.ui.unit.Dp,
    modifier: Modifier = Modifier,
) {
    val colors = AppTheme.colors
    val fallbackIcon = if (mediaType == MediaType.LIVE) Icons.Filled.Tv else Icons.Filled.Movie
    Box(
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(12.dp))
            .background(colors.surface.copy(alpha = 0.85f))
            .border(1.dp, colors.border.copy(alpha = 0.45f), RoundedCornerShape(12.dp)),
        contentAlignment = Alignment.Center,
    ) {
        if (!logoUrl.isNullOrBlank()) {
            SubcomposeAsyncImage(
                model = logoUrl,
                contentDescription = contentDescription,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(4.dp),
                loading = {
                    Icon(
                        imageVector = fallbackIcon,
                        contentDescription = null,
                        tint = colors.muted,
                        modifier = Modifier.size(size * 0.5f),
                    )
                },
                error = {
                    Icon(
                        imageVector = fallbackIcon,
                        contentDescription = null,
                        tint = colors.muted,
                        modifier = Modifier.size(size * 0.5f),
                    )
                },
            )
        } else {
            Icon(
                imageVector = fallbackIcon,
                contentDescription = null,
                tint = colors.muted,
                modifier = Modifier.size(size * 0.5f),
            )
        }
    }
}
