package com.liquidtv.app.ui.screens.player

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeDown
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.RocketLaunch
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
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
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.liquidtv.app.data.audio.AudioSourceClassifier
import com.liquidtv.app.domain.model.AudioBrandFilter
import com.liquidtv.app.domain.model.AudioChannelBrand
import com.liquidtv.app.domain.model.ExternalAudioChannel
import com.liquidtv.app.domain.model.ExternalAudioStatus
import com.liquidtv.app.domain.model.ExternalAudioSyncStage
import com.liquidtv.app.domain.model.ExternalAudioUiState
import com.liquidtv.app.player.ExternalAudioSyncPolicy
import com.liquidtv.app.ui.components.LiquidGlassSurface
import com.liquidtv.app.ui.theme.AppTheme
import com.liquidtv.app.ui.theme.LiquidTypography
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val FINE_SYNC_STEP_MS = 100L

@Composable
fun ExternalAudioSheet(
    state: ExternalAudioUiState,
    onSelectChannel: (ExternalAudioChannel) -> Unit,
    onDetachAudio: () -> Unit,
    onSyncAddonAudio: () -> Unit,
    onSyncM3uAudio: () -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onSelectBrandFilter: (AudioBrandFilter) -> Unit,
    onVolumeChange: (Int) -> Unit,
    onToggleLoudnessBoost: () -> Unit,
    onAdjustSyncOffset: (Long) -> Unit,
    onResetSyncOffset: () -> Unit,
    onClose: () -> Unit,
) {
    val colors = AppTheme.colors
    val initialFilterFocus = remember { FocusRequester() }
    val syncAddonsFocus = remember { FocusRequester() }
    val syncM3uFocus = remember { FocusRequester() }
    val closeButtonFocus = remember { FocusRequester() }
    val allCombinedChannels = remember(state.channels, state.addonChannels) {
        (state.channels + state.addonChannels).distinctBy { it.id }
    }
    val filteredChannels = remember(
        state.channels,
        state.addonChannels,
        allCombinedChannels,
        state.selectedBrandFilter,
        state.searchQuery,
    ) {
        val pool = when (state.selectedBrandFilter) {
            AudioBrandFilter.ALL -> allCombinedChannels
            AudioBrandFilter.BEIN_SPORTS,
            AudioBrandFilter.ALWAN -> state.channels
            AudioBrandFilter.AUDIO_ADDONS -> state.addonChannels
        }
        AudioSourceClassifier.filterChannels(
            channels = pool,
            brandFilter = state.selectedBrandFilter,
            query = state.searchQuery,
        )
    }
    val beinCount = remember(state.channels) {
        state.channels.count { it.brand == AudioChannelBrand.BEIN_SPORTS }
    }
    val alwanCount = remember(state.channels) {
        state.channels.count { it.brand == AudioChannelBrand.ALWAN }
    }
    val totalCount = allCombinedChannels.size

    LaunchedEffect(Unit) {
        try {
            initialFilterFocus.requestFocus()
        } catch (_: Exception) {
        }
    }

    BoxWithConstraints(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        val isWideViewport = maxWidth >= 540.dp
        val isShortViewport = maxHeight < 440.dp
        val horizontalMargin = if (isWideViewport) {
            (maxWidth * 0.055f).coerceIn(22.dp, 72.dp)
        } else {
            14.dp
        }
        val verticalMargin = if (isWideViewport) {
            (maxHeight * 0.085f).coerceIn(18.dp, 64.dp)
        } else {
            (maxHeight * 0.055f).coerceIn(18.dp, 48.dp)
        }
        val cardWidth = if (isWideViewport) {
            (maxWidth - horizontalMargin * 2).coerceIn(480.dp, 840.dp)
        } else {
            (maxWidth - horizontalMargin * 2).coerceIn(280.dp, 500.dp)
        }
        val cardHeight = if (isWideViewport) {
            (maxHeight - verticalMargin * 2).coerceIn(336.dp, 505.dp)
        } else {
            (maxHeight - verticalMargin * 2).coerceIn(420.dp, 680.dp)
        }

        // Translucent backdrop scrim that keeps the underlying video clearly visible around all edges
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = if (colors.isLight) 0.28f else 0.38f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onClose,
                ),
        )

        LiquidGlassSurface(
            modifier = Modifier
                .width(cardWidth)
                .height(cardHeight)
                .testTag("external_audio_sheet"),
            cornerRadius = 22.dp,
            glassAlpha = if (colors.isLight) 0.88f else 0.76f,
            glassColor = colors.panel,
            borderAlpha = 0.74f,
            borderColor = colors.border,
            highlightAlpha = 0.36f,
            accentGlowColor = colors.accent,
        ) {
            val outerHPad = if (isShortViewport) 12.dp else 16.dp
            val outerVPad = if (isShortViewport) 8.dp else 12.dp
            val sectionGap = if (isShortViewport) 3.dp else 7.dp
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = outerHPad, vertical = outerVPad),
                verticalArrangement = Arrangement.spacedBy(sectionGap),
            ) {
                // 1. Top Header Bar (waveform icon + title + count badge | status pill + independent sync buttons + close)
            Column(modifier = Modifier.fillMaxWidth()) {
                BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                    ExternalAudioTopHeaderBar(
                        state = state,
                        availableWidth = maxWidth,
                        compact = isShortViewport,
                        syncAddonsFocus = syncAddonsFocus,
                        syncM3uFocus = syncM3uFocus,
                        closeButtonFocus = closeButtonFocus,
                        bodyDownFocus = initialFilterFocus,
                        onSyncAddonAudio = onSyncAddonAudio,
                        onSyncM3uAudio = onSyncM3uAudio,
                        onClose = onClose,
                    )
                }
                Spacer(Modifier.height(if (isShortViewport) 2.dp else 5.dp))
                HorizontalDivider(
                    thickness = 1.dp,
                    color = colors.border.copy(alpha = 0.28f),
                )
            }

            // 2. Main Body: Right (Start in RTL) = Control Panel, Left (End in RTL) = Sources List
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                val isWideSplit = maxWidth >= 540.dp
                val compactVertical = maxHeight < 300.dp
                val bodyMaxHeight = maxHeight
                val controlPanelWidth = if (maxWidth < 760.dp) 252.dp else 274.dp
                val rowHeight = if (compactVertical) 32.dp else 43.dp
                val rowSpacing = if (compactVertical) 2.dp else 4.dp

            if (isWideSplit) {
                Row(
                    modifier = Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    // Start (Right side in RTL): Audio Control & Sync Panel
                    Column(
                        modifier = Modifier
                            .width(controlPanelWidth)
                            .fillMaxHeight()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(if (compactVertical) 5.dp else 8.dp),
                    ) {
                        AudioSheetAlerts(state = state)
                        AudioControlSectionCard(
                            volumePercent = state.volumePercent,
                            loudnessBoostEnabled = state.loudnessBoostEnabled,
                            compact = compactVertical,
                            onVolumeChange = onVolumeChange,
                            onToggleLoudnessBoost = onToggleLoudnessBoost,
                        )
                        AudioSyncSectionCard(
                            syncOffsetMs = state.syncOffsetMs,
                            compact = compactVertical,
                            onAdjustSyncOffset = onAdjustSyncOffset,
                            onResetSyncOffset = onResetSyncOffset,
                        )
                        if (state.isAttached) {
                            DetachAudioButton(
                                onClick = onDetachAudio,
                                compact = compactVertical,
                            )
                        }
                    }

                    // End (Left side in RTL): Audio Sources Container (Search + Filters on top, 6+ channels below)
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(16.dp))
                            .background(colors.surface.copy(alpha = 0.36f))
                            .border(1.dp, colors.border.copy(alpha = 0.45f), RoundedCornerShape(16.dp))
                            .padding(if (compactVertical) 4.dp else 8.dp),
                        verticalArrangement = Arrangement.spacedBy(if (compactVertical) 4.dp else 7.dp),
                    ) {
                        SourcesToolbarRow(
                            searchQuery = state.searchQuery,
                            selectedFilter = state.selectedBrandFilter,
                            allCount = totalCount,
                            beinCount = beinCount,
                            alwanCount = alwanCount,
                            initialFocusRequester = initialFilterFocus,
                            upAddonsFocusRequester = syncAddonsFocus,
                            upM3uFocusRequester = syncM3uFocus,
                            onSearchQueryChange = onSearchQueryChange,
                            onSelectBrandFilter = onSelectBrandFilter,
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                        ) {
                            ExternalAudioChannelListContent(
                                state = state,
                                filteredChannels = filteredChannels,
                                rowHeight = rowHeight,
                                rowSpacing = rowSpacing,
                                onSelectChannel = onSelectChannel,
                                onSyncAddonAudio = onSyncAddonAudio,
                                onSyncM3uAudio = onSyncM3uAudio,
                            )
                        }
                    }
                }
            } else {
                // Narrow Portrait fallback: keep all controls & 6+ channels readable with zero clipping
                val portraitRowHeight = 31.dp
                val portraitRowSpacing = 2.dp
                val minPortraitListHeight = portraitRowHeight * 6 + portraitRowSpacing * 5 + 12.dp
                val maxControlsHeight = (bodyMaxHeight - minPortraitListHeight - 96.dp)
                    .coerceAtLeast(132.dp)
                Column(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    AudioSheetAlerts(state = state)
                    SourcesToolbarRow(
                        searchQuery = state.searchQuery,
                        selectedFilter = state.selectedBrandFilter,
                        allCount = totalCount,
                        beinCount = beinCount,
                        alwanCount = alwanCount,
                        initialFocusRequester = initialFilterFocus,
                        upAddonsFocusRequester = syncAddonsFocus,
                        upM3uFocusRequester = syncM3uFocus,
                        onSearchQueryChange = onSearchQueryChange,
                        onSelectBrandFilter = onSelectBrandFilter,
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.surface.copy(alpha = 0.42f))
                            .border(1.dp, colors.border.copy(alpha = 0.42f), RoundedCornerShape(12.dp))
                            .padding(5.dp),
                    ) {
                        ExternalAudioChannelListContent(
                            state = state,
                            filteredChannels = filteredChannels,
                            rowHeight = portraitRowHeight,
                            rowSpacing = portraitRowSpacing,
                            onSelectChannel = onSelectChannel,
                            onSyncAddonAudio = onSyncAddonAudio,
                            onSyncM3uAudio = onSyncM3uAudio,
                        )
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = maxControlsHeight)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        AudioControlSectionCard(
                            volumePercent = state.volumePercent,
                            loudnessBoostEnabled = state.loudnessBoostEnabled,
                            compact = true,
                            onVolumeChange = onVolumeChange,
                            onToggleLoudnessBoost = onToggleLoudnessBoost,
                        )
                        AudioSyncSectionCard(
                            syncOffsetMs = state.syncOffsetMs,
                            compact = true,
                            onAdjustSyncOffset = onAdjustSyncOffset,
                            onResetSyncOffset = onResetSyncOffset,
                        )
                        if (state.isAttached) {
                            DetachAudioButton(
                                onClick = onDetachAudio,
                                compact = true,
                            )
                        }
                    }
                }
            }
        }

            // 3. Bottom Footer Bar: Selected source info + preserved sync status & last sync timestamp
            Column(modifier = Modifier.fillMaxWidth()) {
                HorizontalDivider(
                    thickness = 1.dp,
                    color = colors.border.copy(alpha = 0.28f),
                )
                Spacer(Modifier.height(if (isShortViewport) 2.dp else 4.dp))
                ExternalAudioFooterBar(state = state)
            }
            }
        }
    }
}

@Composable
private fun ExternalAudioTopHeaderBar(
    state: ExternalAudioUiState,
    availableWidth: Dp,
    compact: Boolean,
    syncAddonsFocus: FocusRequester,
    syncM3uFocus: FocusRequester,
    closeButtonFocus: FocusRequester,
    bodyDownFocus: FocusRequester,
    onSyncAddonAudio: () -> Unit,
    onSyncM3uAudio: () -> Unit,
    onClose: () -> Unit,
) {
    val colors = AppTheme.colors
    val isWideHeader = availableWidth >= 560.dp
    val showConnectionPill = availableWidth >= 660.dp
    val badgeCount = remember(state.channels, state.addonChannels) {
        (state.channels + state.addonChannels).distinctBy { it.id }.size
    }

    if (isWideHeader) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = if (compact) 30.dp else 40.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            // Start (Right in RTL): Waveform icon + Title + Count Pill
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier.size(30.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .background(colors.accent.copy(alpha = 0.18f)),
                    )
                    Icon(
                        imageVector = Icons.Filled.GraphicEq,
                        contentDescription = "مصدر الصوت الخارجي",
                        tint = colors.accent,
                        modifier = Modifier.size(20.dp),
                    )
                }
                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .height(16.dp)
                        .background(colors.border.copy(alpha = 0.45f)),
                )
                Text(
                    text = "مصدر الصوت الخارجي",
                    style = LiquidTypography.TitleMedium.copy(
                        fontWeight = FontWeight.Bold,
                        fontSize = 15.sp,
                    ),
                    color = colors.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.surface.copy(alpha = 0.56f))
                        .border(1.dp, colors.border.copy(alpha = 0.50f), RoundedCornerShape(12.dp))
                        .padding(horizontal = 9.dp, vertical = 2.dp)
                        .testTag("external_audio_count_badge"),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = badgeCount.toString(),
                        style = LiquidTypography.LabelSmall.copy(
                            fontWeight = FontWeight.Bold,
                            fontSize = 11.sp,
                        ),
                        color = colors.text,
                        maxLines = 1,
                    )
                }
            }

            // End (Left in RTL): Connection status badge + 2 independent sync buttons + Close button
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (showConnectionPill) {
                    ConnectionStatusPill(state = state)
                }
                AudioSourceSyncButton(
                    label = "مزامنة Audio Addons",
                    isSyncing = state.isLoadingAddonCatalog,
                    syncStage = state.addonSyncStage,
                    compact = compact,
                    focusRequester = syncAddonsFocus,
                    focusNavigationModifier = Modifier.focusProperties {
                        left = syncM3uFocus
                        down = bodyDownFocus
                    },
                    onClick = onSyncAddonAudio,
                    modifier = Modifier.testTag("external_audio_sync_addons_button"),
                )
                AudioSourceSyncButton(
                    label = "مزامنة M3U",
                    isSyncing = state.isLoadingCatalog,
                    syncStage = state.syncStage,
                    compact = compact,
                    focusRequester = syncM3uFocus,
                    focusNavigationModifier = Modifier.focusProperties {
                        right = syncAddonsFocus
                        left = closeButtonFocus
                        down = bodyDownFocus
                    },
                    onClick = onSyncM3uAudio,
                    modifier = Modifier.testTag("external_audio_sync_m3u_button"),
                )
                HeaderCloseButton(
                    compact = compact,
                    focusRequester = closeButtonFocus,
                    focusNavigationModifier = Modifier.focusProperties {
                        right = syncM3uFocus
                        down = bodyDownFocus
                    },
                    onClick = onClose,
                )
            }
        }
    } else {
        // Portrait / narrow fallback: Keep title + close on row 1 and both sync rectangles spacious on row 2
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 30.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        modifier = Modifier.size(28.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(26.dp)
                                .clip(CircleShape)
                                .background(colors.accent.copy(alpha = 0.18f)),
                        )
                        Icon(
                            imageVector = Icons.Filled.GraphicEq,
                            contentDescription = "مصدر الصوت الخارجي",
                            tint = colors.accent,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    Text(
                        text = "مصدر الصوت الخارجي",
                        style = LiquidTypography.TitleMedium.copy(
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp,
                        ),
                        color = colors.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.surface.copy(alpha = 0.56f))
                            .border(1.dp, colors.border.copy(alpha = 0.50f), RoundedCornerShape(12.dp))
                            .padding(horizontal = 8.dp, vertical = 2.dp)
                            .testTag("external_audio_count_badge"),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = badgeCount.toString(),
                            style = LiquidTypography.LabelSmall.copy(
                                fontWeight = FontWeight.Bold,
                                fontSize = 11.sp,
                            ),
                            color = colors.text,
                            maxLines = 1,
                        )
                    }
                }
                HeaderCloseButton(
                    compact = true,
                    focusRequester = closeButtonFocus,
                    focusNavigationModifier = Modifier.focusProperties {
                        down = syncAddonsFocus
                    },
                    onClick = onClose,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AudioSourceSyncButton(
                    label = "مزامنة Audio Addons",
                    isSyncing = state.isLoadingAddonCatalog,
                    syncStage = state.addonSyncStage,
                    compact = true,
                    focusRequester = syncAddonsFocus,
                    focusNavigationModifier = Modifier.focusProperties {
                        left = syncM3uFocus
                        up = closeButtonFocus
                        down = bodyDownFocus
                    },
                    onClick = onSyncAddonAudio,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("external_audio_sync_addons_button"),
                )
                AudioSourceSyncButton(
                    label = "مزامنة M3U",
                    isSyncing = state.isLoadingCatalog,
                    syncStage = state.syncStage,
                    compact = true,
                    focusRequester = syncM3uFocus,
                    focusNavigationModifier = Modifier.focusProperties {
                        right = syncAddonsFocus
                        up = closeButtonFocus
                        down = bodyDownFocus
                    },
                    onClick = onSyncM3uAudio,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("external_audio_sync_m3u_button"),
                )
            }
        }
    }
}

@Composable
private fun HeaderCloseButton(
    compact: Boolean,
    focusRequester: FocusRequester,
    focusNavigationModifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val colors = AppTheme.colors
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val sizeDp = if (compact) 30.dp else 38.dp
    Box(
        modifier = Modifier
            .size(sizeDp)
            .clip(CircleShape)
            .background(if (isFocused) colors.accent.copy(alpha = 0.24f) else colors.surface.copy(alpha = 0.48f))
            .border(
                width = if (isFocused) 2.dp else 1.dp,
                color = if (isFocused) colors.focus else colors.border.copy(alpha = 0.45f),
                shape = CircleShape,
            )
            .then(focusNavigationModifier)
            .focusRequester(focusRequester)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
            )
            .testTag("external_audio_close_button"),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = Icons.Filled.Close,
            contentDescription = "إغلاق",
            tint = colors.text,
            modifier = Modifier.size(18.dp),
        )
    }
}

@Composable
private fun ConnectionStatusPill(state: ExternalAudioUiState) {
    val colors = AppTheme.colors
    val (label, dotColor) = when (state.status) {
        ExternalAudioStatus.ACTIVE -> "متصل" to colors.success
        ExternalAudioStatus.BUFFERING -> (if (state.isPcmVerified) "تخزين مؤقت" else "جارٍ التحميل") to colors.accent
        ExternalAudioStatus.CONNECTING,
        ExternalAudioStatus.RECOVERING -> "جارٍ الاتصال" to colors.accent
        ExternalAudioStatus.ERROR -> "خطأ اتصال" to colors.danger
        ExternalAudioStatus.LOADING_CATALOG -> "مزامنة" to colors.accent
        ExternalAudioStatus.IDLE -> if (state.channels.isNotEmpty() || state.addonChannels.isNotEmpty()) {
            "متصل" to colors.success
        } else {
            "جاهز" to colors.textSecondary
        }
    }
    Row(
        modifier = Modifier
            .height(28.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(dotColor.copy(alpha = 0.16f))
            .border(1.dp, dotColor.copy(alpha = 0.55f), RoundedCornerShape(14.dp))
            .padding(horizontal = 10.dp)
            .testTag("external_audio_connection_badge"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(dotColor),
        )
        Text(
            text = label,
            style = LiquidTypography.LabelSmall.copy(
                fontWeight = FontWeight.Bold,
                fontSize = 11.sp,
            ),
            color = dotColor,
            maxLines = 1,
        )
    }
}

@Composable
private fun SourcesToolbarRow(
    searchQuery: String,
    selectedFilter: AudioBrandFilter,
    allCount: Int,
    beinCount: Int,
    alwanCount: Int,
    initialFocusRequester: FocusRequester,
    upAddonsFocusRequester: FocusRequester,
    upM3uFocusRequester: FocusRequester,
    onSearchQueryChange: (String) -> Unit,
    onSelectBrandFilter: (AudioBrandFilter) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // Start in RTL (Right): Filter Pills ("Audio Addons", "beIN", "ALWAN")
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AudioBrandFilter.uiTabs.forEach { filter ->
                val pillLabel = when (filter) {
                    AudioBrandFilter.AUDIO_ADDONS -> "Audio Addons"
                    AudioBrandFilter.BEIN_SPORTS -> "beIN"
                    AudioBrandFilter.ALWAN -> "ALWAN"
                    AudioBrandFilter.ALL -> filter.labelAr
                }
                val baseModifier = if (filter == AudioBrandFilter.AUDIO_ADDONS) {
                    Modifier.focusRequester(initialFocusRequester)
                } else {
                    Modifier
                }
                FilterPillButton(
                    label = pillLabel,
                    selected = selectedFilter == filter,
                    onClick = { onSelectBrandFilter(filter) },
                    modifier = baseModifier
                        .focusProperties { up = upAddonsFocusRequester }
                        .testTag("external_audio_filter_${filter.name.lowercase()}"),
                )
            }
        }

        // End in RTL (Left): Search Field filling remaining horizontal width
        CompactAudioSearchInput(
            value = searchQuery,
            onValueChange = onSearchQueryChange,
            modifier = Modifier
                .weight(1f)
                .focusProperties { up = upM3uFocusRequester },
        )
    }
}

@Composable
private fun AudioControlSectionCard(
    volumePercent: Int,
    loudnessBoostEnabled: Boolean,
    compact: Boolean,
    onVolumeChange: (Int) -> Unit,
    onToggleLoudnessBoost: () -> Unit,
) {
    val colors = AppTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(colors.surface.copy(alpha = 0.42f))
            .border(1.dp, colors.border.copy(alpha = 0.46f), RoundedCornerShape(16.dp))
            .padding(horizontal = 10.dp, vertical = if (compact) 6.dp else 8.dp),
        verticalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 6.dp),
    ) {
        // Card Title Row
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.GraphicEq,
                contentDescription = null,
                tint = colors.accent,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = "التحكم بالصوت",
                style = LiquidTypography.TitleSmall.copy(fontWeight = FontWeight.Bold, fontSize = 13.sp),
                color = colors.text,
                maxLines = 1,
            )
        }

        // Volume Box
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(colors.panel.copy(alpha = 0.44f))
                .border(1.dp, colors.border.copy(alpha = 0.35f), RoundedCornerShape(12.dp))
                .padding(horizontal = 8.dp, vertical = if (compact) 4.dp else 6.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "مستوى الصوت",
                    style = LiquidTypography.LabelSmall.copy(fontSize = 11.sp),
                    color = colors.textSecondary,
                )
                Text(
                    text = "$volumePercent%",
                    style = LiquidTypography.LabelSmall.copy(fontWeight = FontWeight.Bold, fontSize = 11.sp),
                    color = colors.text,
                    modifier = Modifier.testTag("external_audio_volume_text"),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                VolumeIconStepButton(
                    icon = Icons.AutoMirrored.Filled.VolumeDown,
                    contentDescription = "خفض الصوت 10%",
                    onClick = { onVolumeChange(volumePercent - 10) },
                    modifier = Modifier.testTag("external_audio_vol_down"),
                )
                Slider(
                    value = volumePercent.toFloat(),
                    onValueChange = { onVolumeChange(it.toInt()) },
                    valueRange = 0f..100f,
                    colors = SliderDefaults.colors(
                        thumbColor = colors.accent,
                        activeTrackColor = colors.accent,
                        inactiveTrackColor = colors.border.copy(alpha = 0.45f),
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .widthIn(min = 44.dp)
                        .height(24.dp),
                )
                VolumeIconStepButton(
                    icon = Icons.AutoMirrored.Filled.VolumeUp,
                    contentDescription = "رفع الصوت 10%",
                    onClick = { onVolumeChange(volumePercent + 10) },
                    modifier = Modifier.testTag("external_audio_vol_up"),
                )
            }

            HorizontalDivider(
                thickness = 1.dp,
                color = colors.border.copy(alpha = 0.25f),
            )

            // Loudness Boost Toggle Row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.RocketLaunch,
                        contentDescription = null,
                        tint = colors.accent,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        text = "تعزيز الصوت",
                        style = LiquidTypography.LabelSmall.copy(fontWeight = FontWeight.SemiBold, fontSize = 11.sp),
                        color = colors.text,
                    )
                }

                val boostBadgeColor = if (loudnessBoostEnabled) colors.success else colors.textSecondary
                val interactionSource = remember { MutableInteractionSource() }
                val isFocused by interactionSource.collectIsFocusedAsState()
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(
                            if (loudnessBoostEnabled) colors.success.copy(alpha = 0.20f) else colors.surface.copy(alpha = 0.70f),
                        )
                        .border(
                            width = if (isFocused) 2.dp else 1.dp,
                            color = if (isFocused) colors.focus else boostBadgeColor.copy(alpha = 0.65f),
                            shape = RoundedCornerShape(12.dp),
                        )
                        .clickable(
                            interactionSource = interactionSource,
                            indication = null,
                            onClick = onToggleLoudnessBoost,
                        )
                        .focusable(interactionSource = interactionSource)
                        .padding(horizontal = 12.dp, vertical = 3.dp)
                        .testTag("external_audio_boost_toggle"),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (loudnessBoostEnabled) "مفعل" else "معطّل",
                        style = LiquidTypography.LabelSmall.copy(fontWeight = FontWeight.Bold, fontSize = 10.sp),
                        color = boostBadgeColor,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun AudioSyncSectionCard(
    syncOffsetMs: Long,
    compact: Boolean,
    onAdjustSyncOffset: (Long) -> Unit,
    onResetSyncOffset: () -> Unit,
) {
    val colors = AppTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(colors.surface.copy(alpha = 0.42f))
            .border(1.dp, colors.border.copy(alpha = 0.46f), RoundedCornerShape(16.dp))
            .padding(horizontal = 10.dp, vertical = if (compact) 6.dp else 8.dp),
        verticalArrangement = Arrangement.spacedBy(if (compact) 5.dp else 7.dp),
    ) {
        // Card Title Row
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.Schedule,
                contentDescription = null,
                tint = colors.accent,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = "مزامنة الصوت",
                style = LiquidTypography.TitleSmall.copy(fontWeight = FontWeight.Bold, fontSize = 13.sp),
                color = colors.text,
                maxLines = 1,
            )
        }

        // Current Delay Row
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "التأخير الحالي",
                style = LiquidTypography.LabelSmall.copy(fontSize = 11.sp),
                color = colors.textSecondary,
            )
            Text(
                text = ExternalAudioSyncPolicy.formatOffsetAr(syncOffsetMs),
                style = LiquidTypography.LabelSmall.copy(fontWeight = FontWeight.Bold, fontSize = 11.sp),
                color = if (syncOffsetMs == 0L) colors.text else colors.accent,
                maxLines = 1,
                modifier = Modifier.testTag("external_audio_sync_value"),
            )
        }

        // 4 Sync Delay Buttons (+0.5ث, +0.1ث, -0.1ث, -0.5ث)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            SmallStepButton(
                label = "+0.5ث",
                onClick = { onAdjustSyncOffset(ExternalAudioSyncPolicy.STEP_MS) },
                modifier = Modifier
                    .weight(1f)
                    .testTag("external_audio_sync_plus"),
            )
            SmallStepButton(
                label = "+0.1ث",
                onClick = { onAdjustSyncOffset(FINE_SYNC_STEP_MS) },
                modifier = Modifier
                    .weight(1f)
                    .testTag("external_audio_sync_fine_plus"),
            )
            SmallStepButton(
                label = "-0.1ث",
                onClick = { onAdjustSyncOffset(-FINE_SYNC_STEP_MS) },
                modifier = Modifier
                    .weight(1f)
                    .testTag("external_audio_sync_fine_minus"),
            )
            SmallStepButton(
                label = "-0.5ث",
                onClick = { onAdjustSyncOffset(-ExternalAudioSyncPolicy.STEP_MS) },
                modifier = Modifier
                    .weight(1f)
                    .testTag("external_audio_sync_minus"),
            )
        }

        // Full-width Reset Delay Button
        val resetInteraction = remember { MutableInteractionSource() }
        val isResetFocused by resetInteraction.collectIsFocusedAsState()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(if (compact) 30.dp else 34.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(if (isResetFocused) colors.accent.copy(alpha = 0.22f) else colors.panel.copy(alpha = 0.85f))
                .border(
                    width = if (isResetFocused) 2.dp else 1.dp,
                    color = if (isResetFocused) colors.focus else colors.border.copy(alpha = 0.55f),
                    shape = RoundedCornerShape(10.dp),
                )
                .clickable(
                    interactionSource = resetInteraction,
                    indication = null,
                    onClick = onResetSyncOffset,
                )
                .focusable(interactionSource = resetInteraction)
                .testTag("external_audio_sync_reset"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            Icon(
                imageVector = Icons.Filled.Refresh,
                contentDescription = null,
                tint = colors.accent,
                modifier = Modifier.size(14.dp),
            )
            Spacer(Modifier.width(5.dp))
            Text(
                text = "تصفير التأخير",
                style = LiquidTypography.LabelSmall.copy(fontWeight = FontWeight.Bold, fontSize = 11.sp),
                color = colors.text,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun DetachAudioButton(
    onClick: () -> Unit,
    compact: Boolean,
) {
    val colors = AppTheme.colors
    Button(
        onClick = onClick,
        colors = ButtonDefaults.buttonColors(
            containerColor = colors.danger.copy(alpha = 0.88f),
            contentColor = Color.White,
        ),
        shape = RoundedCornerShape(10.dp),
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
        modifier = Modifier
            .fillMaxWidth()
            .height(if (compact) 30.dp else 34.dp)
            .testTag("external_audio_detach_button"),
    ) {
        Icon(
            imageVector = Icons.AutoMirrored.Filled.VolumeOff,
            contentDescription = null,
            modifier = Modifier.size(14.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = "فصل الصوت",
            style = LiquidTypography.LabelSmall.copy(fontWeight = FontWeight.Bold, fontSize = 11.sp),
            maxLines = 1,
        )
    }
}

@Composable
private fun ExternalAudioFooterBar(state: ExternalAudioUiState) {
    val colors = AppTheme.colors
    val selectedSummary = state.activeChannel?.let { ch ->
        "${ch.name} (${ch.number})"
    } ?: "لم يتم تحديد مصدر صوت"
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 2.dp)
            .testTag("external_audio_footer_bar"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        // Start (Right in RTL): Selected Source Info matching reference image
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.Info,
                contentDescription = null,
                tint = colors.accent,
                modifier = Modifier.size(15.dp),
            )
            Text(
                text = "المصدر المحدد : $selectedSummary",
                style = LiquidTypography.LabelSmall.copy(fontSize = 11.sp),
                color = colors.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("external_audio_selected_footer_text"),
            )
        }

        Spacer(Modifier.width(8.dp))

        // End (Left in RTL): Preserved Sync Status & Last Synced Date/Time
        ExternalAudioSyncStatusBadge(state = state)
    }
}

@Composable
private fun AudioSheetAlerts(state: ExternalAudioUiState) {
    val colors = AppTheme.colors
    state.connectionLimitWarning?.let { warning ->
        StatusBanner(text = warning, accent = colors.warning)
    }

    // Independent Audio Addons status / error banner (never polluted by M3U errors)
    val addonStatus: Pair<String, Color>? = when {
        state.isLoadingAddonCatalog -> {
            val msg = state.addonSyncStageMessage?.takeIf { it.isNotBlank() }
                ?: "جارٍ مزامنة Audio Addons..."
            "Audio Addons: $msg" to colors.accent
        }
        state.addonSyncStage == ExternalAudioSyncStage.FAILED -> {
            val msg = state.addonSyncStageMessage?.takeIf { it.isNotBlank() }
                ?: state.addonAudioError?.takeIf { it.isNotBlank() }
                ?: "فشلت مزامنة Audio Addons"
            "Audio Addons: $msg" to colors.danger
        }
        !state.addonAudioError.isNullOrBlank() -> {
            "Audio Addons: ${state.addonAudioError}" to colors.danger
        }
        state.addonSyncStage == ExternalAudioSyncStage.SUCCEEDED -> {
            "Audio Addons: تمت المزامنة بنجاح (${state.addonChannels.size})" to colors.success
        }
        else -> null
    }
    addonStatus?.let { (text, accent) ->
        StatusBanner(
            text = text,
            accent = accent,
            modifier = Modifier.testTag("external_audio_addons_sync_status"),
        )
    }

    // Independent M3U status / warning / error banner (never polluted by Audio Addons errors)
    val m3uStatus: Pair<String, Color>? = when {
        state.isLoadingCatalog -> {
            val msg = state.syncStageMessage?.takeIf { it.isNotBlank() }
                ?: "جارٍ مزامنة M3U..."
            "M3U: $msg" to colors.accent
        }
        state.syncStage == ExternalAudioSyncStage.FAILED -> {
            val msg = state.syncStageMessage?.takeIf { it.isNotBlank() }
                ?: state.catalogError?.takeIf { it.isNotBlank() }
                ?: state.catalogWarning?.takeIf { it.isNotBlank() }
                ?: "فشلت مزامنة M3U"
            "M3U: $msg" to colors.danger
        }
        !state.catalogError.isNullOrBlank() -> {
            "M3U: ${state.catalogError}" to colors.danger
        }
        !state.catalogWarning.isNullOrBlank() -> {
            "M3U: ${state.catalogWarning}" to colors.warning
        }
        state.syncStage == ExternalAudioSyncStage.SUCCEEDED -> {
            "M3U: تمت المزامنة بنجاح (${state.channels.size})" to colors.success
        }
        else -> null
    }
    m3uStatus?.let { (text, accent) ->
        StatusBanner(
            text = text,
            accent = accent,
            modifier = Modifier.testTag("external_audio_m3u_sync_status"),
        )
    }

    state.errorMessage?.let { playbackError ->
        StatusBanner(text = playbackError, accent = colors.danger)
    }
}

@Composable
private fun ExternalAudioChannelListContent(
    state: ExternalAudioUiState,
    filteredChannels: List<ExternalAudioChannel>,
    rowHeight: Dp,
    rowSpacing: Dp,
    onSelectChannel: (ExternalAudioChannel) -> Unit,
    onSyncAddonAudio: () -> Unit,
    onSyncM3uAudio: () -> Unit,
) {
    val colors = AppTheme.colors
    val isAddonsTab = state.selectedBrandFilter == AudioBrandFilter.AUDIO_ADDONS
    val isAllTab = state.selectedBrandFilter == AudioBrandFilter.ALL
    val isLoadingActiveSource = when {
        isAddonsTab -> state.isLoadingAddonCatalog && state.addonChannels.isEmpty()
        isAllTab -> (state.isLoadingCatalog || state.isLoadingAddonCatalog) &&
            state.channels.isEmpty() && state.addonChannels.isEmpty()
        else -> state.isLoadingCatalog && state.channels.isEmpty()
    }
    when {
        isLoadingActiveSource -> {
            Column(
                modifier = Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(26.dp),
                    strokeWidth = 2.5.dp,
                    color = colors.accent,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = if (isAddonsTab) {
                        state.addonSyncStageMessage?.takeIf { it.isNotBlank() }
                            ?: "جارٍ جلب قنوات الصوت من Audio Addons..."
                    } else {
                        state.syncStageMessage?.takeIf { it.isNotBlank() }
                            ?: "جارٍ تحميل وتصنيف قنوات M3U..."
                    },
                    style = LiquidTypography.BodySmall,
                    color = colors.textSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        filteredChannels.isEmpty() -> {
            val activeSourceEmpty = when {
                isAddonsTab -> state.addonChannels.isEmpty()
                isAllTab -> state.channels.isEmpty() && state.addonChannels.isEmpty()
                else -> state.channels.isEmpty()
            }
            val emptyMessage = when {
                isAddonsTab && !state.addonAudioInstalled ->
                    state.addonAudioError ?: "إضافة SONIX ADDONS غير متاحة حالياً."
                isAddonsTab && !state.addonAudioEnabled ->
                    state.addonAudioError ?: "إضافة SONIX ADDONS معطّلة حالياً من لوحة التحكم."
                isAddonsTab && !state.addonAudioError.isNullOrBlank() ->
                    state.addonAudioError
                isAddonsTab && state.addonChannels.isEmpty() ->
                    "لا توجد قنوات beIN SPORTS أو ALWAN متاحة في الإضافة."
                !isAddonsTab && activeSourceEmpty && !state.catalogError.isNullOrBlank() ->
                    state.catalogError
                activeSourceEmpty ->
                    "لا توجد قنوات صوت محفوظة حالياً."
                else ->
                    "لا توجد نتائج مطابقة لبحثك."
            }
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Icon(
                    imageVector = Icons.Filled.GraphicEq,
                    contentDescription = null,
                    tint = colors.muted,
                    modifier = Modifier.size(26.dp),
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = emptyMessage,
                    style = LiquidTypography.BodySmall,
                    color = colors.textSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (activeSourceEmpty && (!isAddonsTab || state.addonAudioEnabled)) {
                    Spacer(Modifier.height(6.dp))
                    val emptySyncBusy = if (isAddonsTab) state.isLoadingAddonCatalog else state.isLoadingCatalog
                    OutlinedButton(
                        onClick = {
                            if (!emptySyncBusy) {
                                if (isAddonsTab) onSyncAddonAudio() else onSyncM3uAudio()
                            }
                        },
                        modifier = Modifier
                            .height(40.dp)
                            .testTag("external_audio_empty_sync_button"),
                    ) {
                        Icon(Icons.Filled.Sync, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = if (isAddonsTab) "مزامنة Audio Addons" else "مزامنة M3U",
                            style = LiquidTypography.LabelMedium,
                        )
                    }
                }
            }
        }
        else -> {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(rowSpacing),
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("external_audio_channel_list"),
            ) {
                items(filteredChannels, key = { it.id }, contentType = { "external_audio_row" }) { channel ->
                    val isSelected = state.activeChannel?.id == channel.id
                    val isConnectingThis = isSelected &&
                        (state.status == ExternalAudioStatus.CONNECTING ||
                            state.status == ExternalAudioStatus.BUFFERING ||
                            state.status == ExternalAudioStatus.RECOVERING)
                    val isActiveThis = isSelected && state.status == ExternalAudioStatus.ACTIVE
                    ExternalAudioChannelRow(
                        channel = channel,
                        isSelected = isSelected,
                        isActive = isActiveThis,
                        isConnecting = isConnectingThis,
                        rowHeight = rowHeight,
                        onClick = { onSelectChannel(channel) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ExternalAudioChannelRow(
    channel: ExternalAudioChannel,
    isSelected: Boolean,
    isActive: Boolean,
    isConnecting: Boolean,
    rowHeight: Dp,
    onClick: () -> Unit,
) {
    val colors = AppTheme.colors
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val backgroundColor = when {
        isActive -> colors.selected.copy(alpha = 0.80f)
        isSelected -> colors.selected.copy(alpha = 0.62f)
        isFocused -> colors.surface.copy(alpha = 0.80f)
        else -> colors.card.copy(alpha = 0.48f)
    }
    val borderColor = when {
        isFocused -> colors.focus
        isActive -> colors.accent
        isSelected -> colors.accent.copy(alpha = 0.72f)
        else -> colors.border.copy(alpha = 0.34f)
    }
    val shape = RoundedCornerShape(10.dp)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(rowHeight)
            .clip(shape)
            .background(backgroundColor)
            .border(
                width = if (isFocused || isActive) 1.8.dp else 1.dp,
                color = borderColor,
                shape = shape,
            )
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .focusable(interactionSource = interactionSource)
            .padding(horizontal = 10.dp, vertical = 2.dp)
            .testTag("external_audio_channel_${channel.number}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Channel Status / Play Icon
        when {
            isConnecting -> CircularProgressIndicator(
                modifier = Modifier.size(16.dp),
                strokeWidth = 2.dp,
                color = colors.accent,
            )
            isActive -> Icon(
                imageVector = Icons.AutoMirrored.Filled.VolumeUp,
                contentDescription = "نشط",
                tint = colors.accent,
                modifier = Modifier.size(18.dp),
            )
            else -> Icon(
                imageVector = Icons.Filled.PlayArrow,
                contentDescription = "تشغيل",
                tint = colors.textSecondary,
                modifier = Modifier.size(18.dp),
            )
        }

        // Channel Name + Category Subtitle
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = channel.name,
                style = LiquidTypography.BodySmall.copy(
                    fontWeight = if (isSelected || isActive) FontWeight.Bold else FontWeight.Medium,
                    fontSize = 12.sp,
                    lineHeight = 14.sp,
                ),
                color = colors.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = channel.categoryName,
                style = LiquidTypography.LabelSmall.copy(fontSize = 10.sp, lineHeight = 12.sp),
                color = colors.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (channel.qualityLabel.isNotBlank()) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(colors.accent.copy(alpha = 0.14f))
                    .padding(horizontal = 5.dp, vertical = 1.dp),
            ) {
                Text(
                    text = channel.qualityLabel,
                    style = LiquidTypography.LabelSmall.copy(fontWeight = FontWeight.Bold, fontSize = 9.sp),
                    color = colors.accent,
                    maxLines = 1,
                )
            }
        }

        // Active Pill (mirrors reference green "نشط" badge)
        if (isActive) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(colors.success.copy(alpha = 0.22f))
                    .border(1.dp, colors.success.copy(alpha = 0.70f), RoundedCornerShape(10.dp))
                    .padding(horizontal = 8.dp, vertical = 2.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "نشط",
                    style = LiquidTypography.LabelSmall.copy(fontWeight = FontWeight.Bold, fontSize = 10.sp),
                    color = colors.success,
                    maxLines = 1,
                )
            }
        }

        // Number Pill Badge
        Box(
            modifier = Modifier
                .widthIn(min = 32.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(colors.panel.copy(alpha = 0.90f))
                .border(1.dp, colors.border.copy(alpha = 0.45f), RoundedCornerShape(8.dp))
                .padding(horizontal = 7.dp, vertical = 2.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = channel.number,
                style = LiquidTypography.LabelSmall.copy(fontWeight = FontWeight.Bold, fontSize = 10.sp),
                color = colors.accent,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun CompactAudioSearchInput(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = AppTheme.colors
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    Row(
        modifier = modifier
            .height(32.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(colors.panel.copy(alpha = 0.72f))
            .border(
                width = if (isFocused) 2.dp else 1.dp,
                color = if (isFocused) colors.focus else colors.border.copy(alpha = 0.55f),
                shape = RoundedCornerShape(16.dp),
            )
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(
            imageVector = Icons.Filled.Search,
            contentDescription = null,
            tint = colors.textSecondary,
            modifier = Modifier.size(14.dp),
        )
        Box(
            modifier = Modifier.weight(1f),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (value.isEmpty()) {
                Text(
                    text = "البحث عن مصدر صوت...",
                    style = LiquidTypography.LabelSmall.copy(fontSize = 11.sp),
                    color = colors.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                textStyle = LiquidTypography.LabelSmall.copy(color = colors.text, fontSize = 11.sp),
                cursorBrush = SolidColor(colors.accent),
                interactionSource = interactionSource,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("external_audio_search_input"),
            )
        }
        if (value.isNotEmpty()) {
            IconButton(
                onClick = { onValueChange("") },
                modifier = Modifier.size(26.dp),
            ) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = "مسح البحث",
                    tint = colors.textSecondary,
                    modifier = Modifier.size(13.dp),
                )
            }
        }
    }
}

@Composable
private fun StatusBanner(
    text: String,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(accent.copy(alpha = 0.14f))
            .border(1.dp, accent.copy(alpha = 0.55f), RoundedCornerShape(8.dp))
            .semantics(mergeDescendants = true) {}
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(
            imageVector = Icons.Filled.Warning,
            contentDescription = null,
            tint = accent,
            modifier = Modifier.size(13.dp),
        )
        Text(
            text = text,
            style = LiquidTypography.LabelSmall.copy(fontSize = 10.sp, lineHeight = 13.sp),
            color = accent,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun FilterPillButton(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = AppTheme.colors
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val bg = when {
        selected -> colors.selected
        else -> colors.panel.copy(alpha = 0.62f)
    }
    val border = when {
        isFocused -> colors.focus
        selected -> colors.accent
        else -> colors.border.copy(alpha = 0.45f)
    }
    Box(
        modifier = modifier
            .height(30.dp)
            .clip(RoundedCornerShape(15.dp))
            .background(bg)
            .border(if (isFocused) 2.dp else 1.dp, border, RoundedCornerShape(15.dp))
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = LiquidTypography.LabelSmall.copy(
                fontWeight = if (selected || isFocused) FontWeight.Bold else FontWeight.Medium,
                fontSize = 10.sp,
            ),
            color = if (selected || isFocused) colors.text else colors.textSecondary,
            maxLines = 1,
        )
    }
}

@Composable
private fun SmallStepButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = AppTheme.colors
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    Box(
        modifier = modifier
            .height(28.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (isFocused) colors.accent.copy(alpha = 0.22f) else colors.panel.copy(alpha = 0.85f))
            .border(
                width = if (isFocused) 2.dp else 1.dp,
                color = if (isFocused) colors.focus else colors.border.copy(alpha = 0.55f),
                shape = RoundedCornerShape(8.dp),
            )
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .focusable(interactionSource = interactionSource)
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = LiquidTypography.LabelSmall.copy(fontWeight = FontWeight.Bold, fontSize = 10.sp),
            color = colors.text,
            maxLines = 1,
        )
    }
}

@Composable
private fun VolumeIconStepButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = AppTheme.colors
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    Box(
        modifier = modifier
            .size(26.dp)
            .clip(CircleShape)
            .background(if (isFocused) colors.accent.copy(alpha = 0.24f) else colors.surface.copy(alpha = 0.6f))
            .border(
                width = if (isFocused) 2.dp else 1.dp,
                color = if (isFocused) colors.focus else colors.border.copy(alpha = 0.45f),
                shape = CircleShape,
            )
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .focusable(interactionSource = interactionSource),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = colors.text,
            modifier = Modifier.size(15.dp),
        )
    }
}

@Composable
private fun AudioSourceSyncButton(
    label: String,
    isSyncing: Boolean,
    syncStage: ExternalAudioSyncStage,
    compact: Boolean,
    focusRequester: FocusRequester,
    focusNavigationModifier: Modifier = Modifier,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = AppTheme.colors
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val focusScale by animateFloatAsState(
        targetValue = if (isFocused) 1.04f else 1f,
        label = "external_audio_sync_button_scale",
    )
    val shape = RoundedCornerShape(12.dp)
    val bgColor = when {
        isFocused -> colors.accent.copy(alpha = 0.34f)
        isSyncing -> colors.accent.copy(alpha = 0.22f)
        syncStage == ExternalAudioSyncStage.FAILED -> colors.danger.copy(alpha = 0.16f)
        syncStage == ExternalAudioSyncStage.SUCCEEDED -> colors.success.copy(alpha = 0.16f)
        else -> colors.surface.copy(alpha = 0.62f)
    }
    val borderColor = when {
        isFocused -> colors.focus
        syncStage == ExternalAudioSyncStage.FAILED -> colors.danger.copy(alpha = 0.78f)
        syncStage == ExternalAudioSyncStage.SUCCEEDED -> colors.success.copy(alpha = 0.78f)
        else -> colors.accent.copy(alpha = 0.68f)
    }

    Row(
        modifier = modifier
            .height(if (compact) 30.dp else 40.dp)
            .graphicsLayer {
                scaleX = focusScale
                scaleY = focusScale
            }
            .clip(shape)
            .background(bgColor)
            .border(
                width = if (isFocused) 2.2.dp else 1.dp,
                color = borderColor,
                shape = shape,
            )
            .then(focusNavigationModifier)
            .focusRequester(focusRequester)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = true,
            ) {
                if (!isSyncing) {
                    onClick()
                }
            }
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        when {
            isSyncing -> CircularProgressIndicator(
                modifier = Modifier.size(13.dp),
                strokeWidth = 2.dp,
                color = colors.accent,
            )
            syncStage == ExternalAudioSyncStage.FAILED -> Icon(
                imageVector = Icons.Filled.Warning,
                contentDescription = null,
                tint = colors.danger,
                modifier = Modifier.size(14.dp),
            )
            syncStage == ExternalAudioSyncStage.SUCCEEDED -> Icon(
                imageVector = Icons.Filled.CheckCircle,
                contentDescription = null,
                tint = colors.success,
                modifier = Modifier.size(14.dp),
            )
            else -> Icon(
                imageVector = Icons.Filled.Sync,
                contentDescription = null,
                tint = if (isFocused) colors.focus else colors.accent,
                modifier = Modifier.size(14.dp),
            )
        }
        Spacer(Modifier.width(5.dp))
        Text(
            text = label,
            style = LiquidTypography.LabelSmall.copy(
                fontWeight = FontWeight.Bold,
                fontSize = if (compact) 10.sp else 11.sp,
            ),
            color = colors.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ExternalAudioSyncStatusBadge(state: ExternalAudioUiState) {
    val colors = AppTheme.colors
    val isAddonsTab = state.selectedBrandFilter == AudioBrandFilter.AUDIO_ADDONS
    val activeStage = if (isAddonsTab) state.addonSyncStage else state.syncStage
    val activeStageMessage = if (isAddonsTab) state.addonSyncStageMessage else state.syncStageMessage
    val hasSourceChannels = if (isAddonsTab) state.addonChannels.isNotEmpty() else state.channels.isNotEmpty()
    val lastSyncedAtMs = if (isAddonsTab) state.addonLastSyncedAtMs else state.lastSyncedAtMs
    val fallbackUpdatedAt = if (isAddonsTab) null else state.lastUpdatedAt

    val accentColor = when (activeStage) {
        ExternalAudioSyncStage.FAILED -> colors.danger
        ExternalAudioSyncStage.SUCCEEDED -> colors.success
        ExternalAudioSyncStage.CONNECTING_PANEL,
        ExternalAudioSyncStage.DOWNLOADING_PLAYLIST,
        ExternalAudioSyncStage.PARSING_CHANNELS,
        ExternalAudioSyncStage.SAVING_LOCAL -> colors.accent
        ExternalAudioSyncStage.IDLE -> colors.border
    }
    val stageText = when {
        activeStage != ExternalAudioSyncStage.IDLE && !activeStageMessage.isNullOrBlank() ->
            activeStageMessage
        hasSourceChannels ->
            "محفوظ محلياً"
        else ->
            "غير متزامن"
    }
    val textColor = when (activeStage) {
        ExternalAudioSyncStage.FAILED -> colors.danger
        ExternalAudioSyncStage.SUCCEEDED -> colors.success
        ExternalAudioSyncStage.CONNECTING_PANEL,
        ExternalAudioSyncStage.DOWNLOADING_PLAYLIST,
        ExternalAudioSyncStage.PARSING_CHANNELS,
        ExternalAudioSyncStage.SAVING_LOCAL -> colors.accent
        ExternalAudioSyncStage.IDLE -> colors.textSecondary
    }
    val formattedLastSync = remember(lastSyncedAtMs, fallbackUpdatedAt) {
        formatExternalAudioSyncTime(lastSyncedAtMs, fallbackUpdatedAt)
    }

    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(
                if (activeStage == ExternalAudioSyncStage.IDLE) {
                    colors.surface.copy(alpha = 0.45f)
                } else {
                    accentColor.copy(alpha = 0.12f)
                },
            )
            .border(1.dp, accentColor.copy(alpha = 0.35f), RoundedCornerShape(8.dp))
            .padding(horizontal = 8.dp, vertical = 2.dp)
            .testTag("external_audio_sync_status_bar"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        when (activeStage) {
            ExternalAudioSyncStage.CONNECTING_PANEL,
            ExternalAudioSyncStage.DOWNLOADING_PLAYLIST,
            ExternalAudioSyncStage.PARSING_CHANNELS,
            ExternalAudioSyncStage.SAVING_LOCAL -> CircularProgressIndicator(
                modifier = Modifier.size(10.dp),
                strokeWidth = 1.5.dp,
                color = colors.accent,
            )
            ExternalAudioSyncStage.FAILED -> Icon(
                imageVector = Icons.Filled.Warning,
                contentDescription = null,
                tint = colors.danger,
                modifier = Modifier.size(11.dp),
            )
            ExternalAudioSyncStage.SUCCEEDED -> Icon(
                imageVector = Icons.Filled.CheckCircle,
                contentDescription = null,
                tint = colors.success,
                modifier = Modifier.size(11.dp),
            )
            ExternalAudioSyncStage.IDLE -> Unit
        }
        Text(
            text = stageText,
            style = LiquidTypography.LabelSmall.copy(fontSize = 10.sp),
            color = textColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = "• $formattedLastSync",
            style = LiquidTypography.LabelSmall.copy(fontSize = 9.sp),
            color = colors.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.testTag("external_audio_last_synced_text"),
        )
    }
}

private fun formatExternalAudioSyncTime(
    lastSyncedAtMs: Long?,
    fallbackUpdatedAt: String?,
): String {
    if (lastSyncedAtMs != null && lastSyncedAtMs > 0L) {
        val formatter = SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.US)
        return "آخر مزامنة: ${formatter.format(Date(lastSyncedAtMs))}"
    }
    val updated = fallbackUpdatedAt?.trim().orEmpty()
    if (updated.isNotBlank()) {
        return "آخر تحديث: $updated"
    }
    return "لم تتم المزامنة بعد"
}
