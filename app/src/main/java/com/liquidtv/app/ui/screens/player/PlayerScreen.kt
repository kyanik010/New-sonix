package com.liquidtv.app.ui.screens.player

import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.liquidtv.app.domain.model.AudioBrandFilter
import com.liquidtv.app.domain.model.Channel
import com.liquidtv.app.domain.model.ChannelEpgSummary
import com.liquidtv.app.domain.model.ExternalAudioStatus
import com.liquidtv.app.domain.model.ExternalAudioUiState
import com.liquidtv.app.domain.model.MediaType
import com.liquidtv.app.player.PlayerUiState
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import com.liquidtv.app.player.ExternalAudioSyncPolicy
import com.liquidtv.app.player.PlayerViewModel
import com.liquidtv.app.ui.components.LiquidGlassSurface
import com.liquidtv.app.ui.theme.AppTheme
import com.liquidtv.app.ui.theme.LiquidTypography
import kotlinx.coroutines.delay
import java.util.Locale

@OptIn(UnstableApi::class)
@Composable
fun PlayerScreen(
    channelId: String,
    mediaType: MediaType = MediaType.LIVE,
    onBack: () -> Unit,
    onAmbientMode: () -> Unit,
    viewModel: PlayerViewModel = hiltViewModel(),
) {
    // Exclude high-frequency currentPositionMs / activeExternalCueText from root PlayerScreen composition
    // so AndroidView and controls never recompose on 1s playback ticks or 10Hz subtitle updates.
    val uiState by remember(viewModel) {
        viewModel.state
            .map { s ->
                PlayerChromeSnapshot(
                    mediaType = s.mediaType,
                    channel = s.channel,
                    channelDisplayNumber = s.channelDisplayNumber,
                    epgSummary = s.epgSummary,
                    isPlaying = s.isPlaying,
                    isBuffering = s.isBuffering,
                    isRetrying = s.isRetrying,
                    isError = s.isError,
                    errorMessage = s.errorMessage,
                    showControls = s.showControls,
                    showTrackSheet = s.showTrackSheet,
                    showChannelGuide = s.showChannelGuide,
                    hasLiveChannels = s.allChannels.isNotEmpty(),
                    hasVideoTracksInStream = s.hasVideoTracksInStream,
                    hasSelectedVideoTrack = s.hasSelectedVideoTrack,
                    hasRenderedFirstFrame = s.hasRenderedFirstFrame,
                    hasSeekableDuration = s.durationMs > 0L,
                    externalAudio = s.externalAudio,
                )
            }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = PlayerChromeSnapshot.from(viewModel.state.value))
    val boundPlayer by viewModel.boundPlayer.collectAsStateWithLifecycle()
    val colors = AppTheme.colors

    val screenFocusRequester = remember { FocusRequester() }
    val playPauseFocusRequester = remember { FocusRequester() }
    val timelineFocusRequester = remember { FocusRequester() }
    var playerViewRef by remember { mutableStateOf<PlayerView?>(null) }

    var focusedActionText by remember { mutableStateOf<String?>("تشغيل / إيقاف مؤقت") }
    var interactionCounter by remember { mutableIntStateOf(0) }

    // Hide and detach the rendered surface synchronously before navigation.
    // This prevents the last decoded frame from remaining above the destination screen.
    val handleExit = {
        playerViewRef?.let { view ->
            view.visibility = View.INVISIBLE
            view.player = null
        }
        viewModel.stopAndExit()
        onBack()
    }

    BackHandler {
        when {
            uiState.externalAudio.isSheetVisible -> viewModel.closeExternalAudioSheet()
            uiState.showTrackSheet -> viewModel.closeTrackSheet()
            uiState.showChannelGuide -> viewModel.closeChannelGuide()
            uiState.showControls -> viewModel.hideControls()
            else -> handleExit()
        }
    }

    LaunchedEffect(channelId, mediaType) {
        viewModel.loadItem(channelId, mediaType)
    }

    LaunchedEffect(Unit) {
        try {
            screenFocusRequester.requestFocus()
        } catch (_: Exception) {}
    }

    val anySheetOpen = uiState.showTrackSheet || uiState.externalAudio.isSheetVisible
    val anyOverlayOpen = anySheetOpen || uiState.showChannelGuide
    LaunchedEffect(uiState.showControls, anyOverlayOpen, interactionCounter) {
        if (uiState.showControls && !anyOverlayOpen) {
            delay(6000)
            viewModel.hideControls()
        }
    }

    LaunchedEffect(uiState.showControls, anyOverlayOpen) {
        if (uiState.showControls && !anyOverlayOpen) {
            delay(150)
            try {
                playPauseFocusRequester.requestFocus()
            } catch (_: Exception) {}
        } else if (!uiState.showChannelGuide && !anySheetOpen) {
            try {
                screenFocusRequester.requestFocus()
            } catch (_: Exception) {}
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .focusRequester(screenFocusRequester)
            .focusable()
            .onKeyEvent { keyEvent ->
                if (keyEvent.nativeKeyEvent.action == KeyEvent.ACTION_DOWN) {
                    interactionCounter++
                    val keyCode = keyEvent.nativeKeyEvent.keyCode
                    if (uiState.showChannelGuide) {
                        return@onKeyEvent when (keyCode) {
                            KeyEvent.KEYCODE_GUIDE,
                            KeyEvent.KEYCODE_TV_DATA_SERVICE,
                            KeyEvent.KEYCODE_MENU -> {
                                viewModel.closeChannelGuide()
                                true
                            }
                            else -> false
                        }
                    }
                    when (keyCode) {
                        KeyEvent.KEYCODE_GUIDE,
                        KeyEvent.KEYCODE_TV_DATA_SERVICE,
                        KeyEvent.KEYCODE_MENU -> {
                            if (!anySheetOpen && uiState.mediaType == MediaType.LIVE && uiState.hasLiveChannels) {
                                viewModel.openChannelGuide()
                                true
                            } else {
                                false
                            }
                        }
                        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
                        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                            if (!uiState.showControls && !anySheetOpen) {
                                viewModel.showControls()
                                true
                            } else {
                                false
                            }
                        }
                        KeyEvent.KEYCODE_DPAD_RIGHT -> {
                            if (!uiState.showControls && !anySheetOpen) {
                                if (uiState.mediaType == MediaType.LIVE && uiState.hasLiveChannels) {
                                    viewModel.openChannelGuide()
                                    true
                                } else if (uiState.mediaType != MediaType.LIVE) {
                                    viewModel.seekBy(5_000L)
                                    viewModel.showControls()
                                    true
                                } else false
                            } else false
                        }
                        KeyEvent.KEYCODE_DPAD_LEFT -> {
                            if (!uiState.showControls && !anySheetOpen) {
                                if (uiState.mediaType == MediaType.LIVE && uiState.hasLiveChannels) {
                                    viewModel.openChannelGuide()
                                    true
                                } else if (uiState.mediaType != MediaType.LIVE) {
                                    viewModel.seekBy(-5_000L)
                                    viewModel.showControls()
                                    true
                                } else false
                            } else false
                        }
                        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                            if (uiState.isPlaying) viewModel.pause() else viewModel.play()
                            true
                        }
                        KeyEvent.KEYCODE_MEDIA_PLAY -> {
                            viewModel.play()
                            true
                        }
                        KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                            viewModel.pause()
                            true
                        }
                        KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_CHANNEL_UP -> {
                            viewModel.nextChannel()
                            viewModel.showControls()
                            true
                        }
                        KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                            viewModel.previousChannel()
                            viewModel.showControls()
                            true
                        }
                        else -> false
                    }
                } else {
                    false
                }
            },
    ) {
        // Unified Media3 PlayerView bound cleanly to MediaController without detach/rebind races
        AndroidView(
            modifier = Modifier
                .fillMaxSize()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) {
                    interactionCounter++
                    if (uiState.showControls) viewModel.hideControls() else viewModel.showControls()
                },
            factory = { ctx ->
                PlayerView(ctx).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    useController = false
                    keepScreenOn = true
                    resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                    setShutterBackgroundColor(android.graphics.Color.BLACK)
                    setEnableComposeSurfaceSyncWorkaround(true)
                    player = boundPlayer
                    playerViewRef = this
                    boundPlayer?.let { viewModel.onVideoSurfaceAttached(it) }
                }
            },
            onRelease = { view ->
                view.visibility = View.INVISIBLE
                view.player = null
                if (playerViewRef === view) playerViewRef = null
                viewModel.onVideoSurfaceDetached()
            },
            update = { view ->
                if (view.visibility != View.INVISIBLE && view.player !== boundPlayer) {
                    view.player = boundPlayer
                }
                boundPlayer?.let { viewModel.onVideoSurfaceAttached(it) }
            },
        )

        PlayerSubtitleOverlayHost(
            stateFlow = viewModel.state,
            controlsVisible = uiState.showControls,
        )

        // Coordinated Top HUD (Channel Info Overlay + External Audio status pill) with zero overlap
        val extAudio = uiState.externalAudio
        val showChannelInfoBanner = uiState.showControls &&
            !uiState.showChannelGuide &&
            !anySheetOpen &&
            uiState.channel != null
        val showExtAudioPill = extAudio.isAttached &&
            !extAudio.isSheetVisible &&
            !uiState.showChannelGuide &&
            (uiState.showControls || extAudio.status != ExternalAudioStatus.ACTIVE)

        if (showChannelInfoBanner || showExtAudioPill) {
            Column(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                AnimatedVisibility(
                    visible = showChannelInfoBanner,
                    enter = fadeIn(animationSpec = androidx.compose.animation.core.tween(durationMillis = 120)),
                    exit = fadeOut(animationSpec = androidx.compose.animation.core.tween(durationMillis = 100)),
                ) {
                    uiState.channel?.let { currentChannel ->
                        PlayerChannelInfoOverlay(
                            channel = currentChannel,
                            mediaType = uiState.mediaType,
                            channelNumber = uiState.channelDisplayNumber,
                            epgSummary = uiState.epgSummary,
                            isPlaying = uiState.isPlaying,
                            isBuffering = uiState.isBuffering,
                        )
                    }
                }

                if (showExtAudioPill) {
                    val pillAccent = when (extAudio.status) {
                        ExternalAudioStatus.ACTIVE -> colors.success
                        ExternalAudioStatus.ERROR -> colors.danger
                        else -> colors.accent
                    }
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(20.dp))
                            .background(colors.panel.copy(alpha = 0.88f))
                            .border(1.dp, pillAccent.copy(alpha = 0.75f), RoundedCornerShape(20.dp))
                            .clickable { viewModel.openExternalAudioSheet() }
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                            .testTag("external_audio_status_pill"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.GraphicEq,
                            contentDescription = "حالة الصوت الخارجي",
                            tint = pillAccent,
                            modifier = Modifier.size(16.dp),
                        )
                        val pillText = when (extAudio.status) {
                            ExternalAudioStatus.ACTIVE ->
                                "صوت خارجي: ${extAudio.activeChannel?.name.orEmpty()} (${ExternalAudioSyncPolicy.formatOffsetAr(extAudio.syncOffsetMs)})"
                            ExternalAudioStatus.ERROR ->
                                extAudio.errorMessage ?: "تعذّر تشغيل الصوت الخارجي"
                            else ->
                                extAudio.statusMessage ?: "جارٍ توصيل الصوت الخارجي..."
                        }
                        Text(
                            text = pillText,
                            style = LiquidTypography.LabelSmall,
                            color = colors.text,
                            maxLines = 1,
                        )
                    }
                }
            }
        }

        // Buffering / Auto-Reconnecting / Awaiting First Video Frame Indicator
        val isAwaitingFirstVideoFrame = uiState.hasVideoTracksInStream &&
            uiState.hasSelectedVideoTrack &&
            !uiState.hasRenderedFirstFrame &&
            uiState.channel != null
        if ((uiState.isBuffering || uiState.isRetrying || isAwaitingFirstVideoFrame) && !uiState.isError) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                LiquidGlassSurface(
                    cornerRadius = 24.dp,
                    glassAlpha = 0.88f,
                    borderAlpha = 0.65f,
                    borderColor = colors.border,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 28.dp, vertical = 20.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        CircularProgressIndicator(
                            color = colors.accent,
                            modifier = Modifier.size(28.dp),
                            strokeWidth = 3.dp,
                        )
                        Text(
                            text = if (uiState.isRetrying) {
                                uiState.errorMessage ?: "جارٍ إعادة الاتصال بالبث…"
                            } else {
                                "جارٍ تحميل البث…"
                            },
                            style = LiquidTypography.TitleMedium,
                            color = colors.text,
                        )
                    }
                }
            }
        }

        // Error Glass Overlay
        if (uiState.isError) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                LiquidGlassSurface(
                    modifier = Modifier.widthIn(min = 300.dp, max = 520.dp).padding(20.dp),
                    cornerRadius = 24.dp,
                    glassAlpha = 0.94f,
                    glassColor = colors.panel,
                    borderAlpha = 0.85f,
                    borderColor = colors.danger,
                ) {
                    Column(
                        modifier = Modifier.padding(28.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Warning,
                            contentDescription = null,
                            tint = colors.warning,
                            modifier = Modifier.size(48.dp),
                        )
                        Text(
                            text = "مشكلة في التشغيل",
                            style = LiquidTypography.TitleLarge,
                            color = colors.text,
                        )
                        Text(
                            text = uiState.errorMessage ?: "رابط البث غير متاح أو تعذر الوصول إليه.",
                            style = LiquidTypography.BodySmall,
                            color = colors.textSecondary,
                            textAlign = TextAlign.Center,
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                        ) {
                            HighVisButton(
                                icon = Icons.Filled.Refresh,
                                text = "إعادة المحاولة",
                                onClick = { viewModel.retry() },
                            )
                            HighVisButton(
                                icon = Icons.Filled.SkipNext,
                                text = "التالي",
                                onClick = { viewModel.nextChannel() },
                            )
                            HighVisButton(
                                icon = Icons.AutoMirrored.Filled.ArrowBack,
                                text = "خروج",
                                onClick = handleExit,
                            )
                        }
                    }
                }
            }
        }

        // Overlay Controls
        AnimatedVisibility(
            visible = uiState.showControls,
            enter = fadeIn(animationSpec = androidx.compose.animation.core.tween(durationMillis = 100)),
            exit = fadeOut(animationSpec = androidx.compose.animation.core.tween(durationMillis = 100)),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing),
            ) {
                // Bottom Dock
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 16.dp, start = 16.dp, end = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    // نص الزر المحدد (يظهر فوق شريط الوقت)
                    focusedActionText?.let { actionText ->
                        Box(
                            modifier = Modifier
                                .background(
                                    color = colors.panel.copy(alpha = 0.92f),
                                    shape = RoundedCornerShape(20.dp),
                                )
                                .border(1.dp, colors.focus.copy(alpha = 0.75f), RoundedCornerShape(20.dp))
                                .padding(horizontal = 16.dp, vertical = 4.dp),
                        ) {
                            Text(
                                text = actionText,
                                style = LiquidTypography.LabelMedium.copy(fontWeight = FontWeight.Bold, fontSize = 13.sp),
                                color = colors.text,
                            )
                        }
                    }

                    // شريط الوقت (VOD فقط) - معزول لتجنب إعادة تركيب المشغّل كل ثانية
                    val canFocusTimeline = uiState.mediaType != MediaType.LIVE && uiState.hasSeekableDuration
                    val timelineTarget = if (canFocusTimeline) timelineFocusRequester else null
                    if (uiState.mediaType != MediaType.LIVE) {
                        PlayerVodTimelineBar(
                            stateFlow = viewModel.state,
                            onSeekTo = { viewModel.seekTo(it) },
                            focusRequester = timelineFocusRequester,
                            downFocusRequester = playPauseFocusRequester,
                            onFocused = { focusedActionText = "شريط التقدم" },
                            onUserInteraction = { interactionCounter++ },
                        )
                    }

                    // شريط الأدوات (مباشرة تحت شريط الوقت)
                    LiquidGlassSurface(
                        modifier = Modifier.wrapContentWidth(),
                        cornerRadius = 40.dp,
                        glassAlpha = 0.88f,
                        borderAlpha = 0.65f,
                        borderColor = colors.border,
                        lightweight = true,
                    ) {
                        Row(
                            modifier = Modifier
                                .horizontalScroll(rememberScrollState())
                                .padding(horizontal = 14.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            PlayerControlButton(
                                icon = Icons.AutoMirrored.Filled.ArrowBack,
                                description = "رجوع إلى القائمة",
                                upFocusRequester = timelineTarget,
                                onFocused = { focusedActionText = "رجوع" },
                                onClick = handleExit,
                            )

                            PlayerControlButton(
                                icon = Icons.Filled.SkipPrevious,
                                description = "السابق",
                                upFocusRequester = timelineTarget,
                                onFocused = { focusedActionText = "السابق" },
                                onClick = {
                                    viewModel.previousChannel()
                                    interactionCounter++
                                },
                            )

                            PlayerControlButton(
                                icon = if (uiState.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                                description = if (uiState.isPlaying) "إيقاف مؤقت" else "تشغيل",
                                isPrimary = true,
                                focusRequester = playPauseFocusRequester,
                                upFocusRequester = timelineTarget,
                                onFocused = {
                                    focusedActionText = if (uiState.isPlaying) "إيقاف مؤقت" else "تشغيل"
                                },
                                onClick = {
                                    if (uiState.isPlaying) viewModel.pause() else viewModel.play()
                                    interactionCounter++
                                },
                                modifier = Modifier.testTag("player_play_pause_button"),
                            )

                            PlayerControlButton(
                                icon = Icons.Filled.SkipNext,
                                description = "التالي",
                                upFocusRequester = timelineTarget,
                                onFocused = { focusedActionText = "التالي" },
                                onClick = {
                                    viewModel.nextChannel()
                                    interactionCounter++
                                },
                            )

                            if (uiState.mediaType == MediaType.LIVE && uiState.hasLiveChannels) {
                                PlayerControlButton(
                                    icon = Icons.Filled.LiveTv,
                                    description = "دليل القنوات",
                                    upFocusRequester = timelineTarget,
                                    onFocused = { focusedActionText = "دليل القنوات" },
                                    onClick = {
                                        viewModel.openChannelGuide()
                                        interactionCounter++
                                    },
                                    modifier = Modifier.testTag("player_channel_guide_button"),
                                )
                            }

                            PlayerControlButton(
                                icon = Icons.Filled.Subtitles,
                                description = "الصوت والترجمة",
                                upFocusRequester = timelineTarget,
                                onFocused = { focusedActionText = "الصوت والترجمة" },
                                onClick = {
                                    viewModel.openTrackSheet()
                                    interactionCounter++
                                },
                                modifier = Modifier.testTag("player_tracks_button"),
                            )
                            val extActiveTint = when (uiState.externalAudio.status) {
                                ExternalAudioStatus.ACTIVE -> colors.success
                                ExternalAudioStatus.CONNECTING,
                                ExternalAudioStatus.BUFFERING,
                                ExternalAudioStatus.RECOVERING -> colors.accent
                                ExternalAudioStatus.ERROR -> colors.danger
                                else -> colors.text
                            }
                            PlayerControlButton(
                                icon = Icons.Filled.GraphicEq,
                                description = "الصوت الخارجي",
                                iconTint = extActiveTint,
                                upFocusRequester = timelineTarget,
                                onFocused = { focusedActionText = "الصوت الخارجي" },
                                onClick = {
                                    viewModel.openExternalAudioSheet()
                                    interactionCounter++
                                },
                                modifier = Modifier.testTag("player_external_audio_button"),
                            )

                            if (uiState.mediaType != MediaType.SERIES_EPISODE) {
                                PlayerControlButton(
                                    icon = if (uiState.channel?.isFavorite == true) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                                    description = if (uiState.channel?.isFavorite == true) "إزالة من المفضلة" else "إضافة للمفضلة",
                                    iconTint = if (uiState.channel?.isFavorite == true) colors.danger else colors.text,
                                    upFocusRequester = timelineTarget,
                                    onFocused = {
                                        focusedActionText = if (uiState.channel?.isFavorite == true) "إزالة من المفضلة" else "إضافة للمفضلة"
                                    },
                                    onClick = {
                                        viewModel.toggleFavorite()
                                        interactionCounter++
                                    },
                                )
                            }

                            PlayerControlButton(
                                icon = Icons.Filled.NightlightRound,
                                description = "الوضع المحيطي",
                                upFocusRequester = timelineTarget,
                                onFocused = { focusedActionText = "الوضع المحيطي" },
                                onClick = onAmbientMode,
                            )
                        }
                    }
                }
            }
        }

        // Fullscreen Mini Channel Guide Overlay (overlaps live PlayerView without stopping playback)
        if (uiState.showChannelGuide) {
            PlayerChannelGuideHost(viewModel = viewModel)
        }

        // Audio, Embedded Subtitles, Online Stremio Search & Subtitle Appearance Dialog
        if (uiState.showTrackSheet) {
            PlayerTracksSheetHost(
                viewModel = viewModel,
            )
        }

        // External Audio Sheet (beIN SPORTS / ALWAN)
        if (uiState.externalAudio.isSheetVisible) {
            ExternalAudioSheet(
                state = uiState.externalAudio,
                onSelectChannel = { viewModel.selectExternalAudioChannel(it) },
                onDetachAudio = { viewModel.detachExternalAudio() },
                onSyncAddonAudio = { viewModel.syncAddonAudioCatalog(forceRefresh = true) },
                onSyncM3uAudio = { viewModel.syncExternalAudioCatalog(forceRefresh = true) },
                onSearchQueryChange = { viewModel.setExternalAudioSearchQuery(it) },
                onSelectBrandFilter = { viewModel.setExternalAudioBrandFilter(it) },
                onVolumeChange = { viewModel.setExternalAudioVolume(it) },
                onToggleLoudnessBoost = { viewModel.toggleExternalAudioLoudnessBoost() },
                onAdjustSyncOffset = { viewModel.adjustExternalAudioOffset(it) },
                onResetSyncOffset = { viewModel.resetExternalAudioOffset() },
                onClose = { viewModel.closeExternalAudioSheet() },
            )
        }
    }
}

private fun formatDuration(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val hrs = totalSec / 3600
    val mins = (totalSec % 3600) / 60
    val secs = totalSec % 60
    return if (hrs > 0) {
        String.format(Locale.US, "%d:%02d:%02d", hrs, mins, secs)
    } else {
        String.format(Locale.US, "%02d:%02d", mins, secs)
    }
}

@Composable
private fun PlayerControlButton(
    icon: ImageVector,
    description: String,
    isPrimary: Boolean = false,
    iconTint: Color = Color.Unspecified,
    focusRequester: FocusRequester? = null,
    upFocusRequester: FocusRequester? = null,
    onFocused: () -> Unit = {},
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = AppTheme.colors
    val resolvedTint = if (iconTint != Color.Unspecified) iconTint else colors.text
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()

    LaunchedEffect(isFocused) {
        if (isFocused) onFocused()
    }

    val scaleState = animateFloatAsState(
        targetValue = if (isFocused) 1.08f else 1f,
        animationSpec = androidx.compose.animation.core.tween(durationMillis = 90),
        label = "btnScale",
    )

    val buttonSize = if (isPrimary) 46.dp else 40.dp

    Box(
        modifier = modifier
            .size(buttonSize)
            .graphicsLayer {
                val s = scaleState.value
                scaleX = s
                scaleY = s
            }
            .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
            .then(if (upFocusRequester != null) Modifier.focusProperties { up = upFocusRequester } else Modifier)
            .clip(CircleShape)
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .then(
                if (isFocused) {
                    Modifier
                        .background(
                            brush = Brush.linearGradient(
                                colors = listOf(colors.accent, colors.accentSecondary)
                            )
                        )
                        .border(BorderStroke(3.5.dp, colors.focus), CircleShape)
                } else if (isPrimary) {
                    Modifier
                        .background(colors.accent.copy(alpha = 0.90f))
                        .border(BorderStroke(1.5.dp, colors.focus.copy(alpha = 0.55f)), CircleShape)
                } else {
                    Modifier
                        .background(colors.surface.copy(alpha = 0.88f))
                        .border(BorderStroke(1.dp, colors.border.copy(alpha = 0.65f)), CircleShape)
                }
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = description,
            tint = if (isFocused || isPrimary) colors.onAccent else resolvedTint,
            modifier = Modifier.size(if (isPrimary) 24.dp else 20.dp),
        )
    }
}

@Composable
private fun HighVisButton(
    icon: ImageVector,
    text: String,
    onClick: () -> Unit,
) {
    val colors = AppTheme.colors
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()

    Box(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .focusable(interactionSource = interactionSource)
            .clip(RoundedCornerShape(20.dp))
            .then(
                if (isFocused) {
                    Modifier
                        .background(colors.accent)
                        .border(BorderStroke(3.dp, colors.focus), RoundedCornerShape(20.dp))
                } else {
                    Modifier
                        .background(colors.surface)
                        .border(BorderStroke(1.dp, colors.border), RoundedCornerShape(20.dp))
                }
            )
            .padding(horizontal = 18.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val fg = if (isFocused) colors.onAccent else colors.text
            Icon(icon, null, tint = fg, modifier = Modifier.size(20.dp))
            Text(
                text = text,
                style = LiquidTypography.LabelMedium.copy(fontWeight = FontWeight.Bold),
                color = fg,
            )
        }
    }
}


private data class PlayerChromeSnapshot(
    val mediaType: MediaType,
    val channel: Channel?,
    val channelDisplayNumber: Int?,
    val epgSummary: ChannelEpgSummary,
    val isPlaying: Boolean,
    val isBuffering: Boolean,
    val isRetrying: Boolean,
    val isError: Boolean,
    val errorMessage: String?,
    val showControls: Boolean,
    val showTrackSheet: Boolean,
    val showChannelGuide: Boolean,
    val hasLiveChannels: Boolean,
    val hasVideoTracksInStream: Boolean,
    val hasSelectedVideoTrack: Boolean,
    val hasRenderedFirstFrame: Boolean,
    val hasSeekableDuration: Boolean,
    val externalAudio: ExternalAudioUiState,
) {
    companion object {
        fun from(s: PlayerUiState) = PlayerChromeSnapshot(
            mediaType = s.mediaType,
            channel = s.channel,
            channelDisplayNumber = s.channelDisplayNumber,
            epgSummary = s.epgSummary,
            isPlaying = s.isPlaying,
            isBuffering = s.isBuffering,
            isRetrying = s.isRetrying,
            isError = s.isError,
            errorMessage = s.errorMessage,
            showControls = s.showControls,
            showTrackSheet = s.showTrackSheet,
            showChannelGuide = s.showChannelGuide,
            hasLiveChannels = s.allChannels.isNotEmpty(),
            hasVideoTracksInStream = s.hasVideoTracksInStream,
            hasSelectedVideoTrack = s.hasSelectedVideoTrack,
            hasRenderedFirstFrame = s.hasRenderedFirstFrame,
            hasSeekableDuration = s.durationMs > 0L,
            externalAudio = s.externalAudio,
        )
    }
}

@Composable
private fun PlayerSubtitleOverlayHost(
    stateFlow: StateFlow<PlayerUiState>,
    controlsVisible: Boolean,
) {
    val subState by remember(stateFlow) {
        stateFlow.map { it.activeExternalCueText to it.subtitleStyle }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = stateFlow.value.activeExternalCueText to stateFlow.value.subtitleStyle)

    SubtitleOverlay(
        cueText = subState.first,
        style = subState.second,
        controlsVisible = controlsVisible,
    )
}

@Composable
internal fun PlayerVodTimelineBar(
    stateFlow: StateFlow<PlayerUiState>,
    onSeekTo: (Long) -> Unit,
    focusRequester: FocusRequester = remember { FocusRequester() },
    downFocusRequester: FocusRequester? = null,
    seekStepMs: Long = 10_000L,
    onFocused: () -> Unit = {},
    onUserInteraction: () -> Unit = {},
) {
    val colors = AppTheme.colors
    val progress by remember(stateFlow) {
        stateFlow.map { it.currentPositionMs to it.durationMs }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = stateFlow.value.currentPositionMs to stateFlow.value.durationMs)
    val currentPositionMs = progress.first
    val durationMs = progress.second
    if (durationMs <= 0L) return

    var sliderDrag by remember { mutableStateOf<Float?>(null) }
    var optimisticPositionMs by remember(durationMs) { mutableStateOf<Long?>(null) }
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()

    LaunchedEffect(currentPositionMs) {
        optimisticPositionMs = null
    }

    LaunchedEffect(isFocused) {
        if (isFocused) onFocused()
    }

    val maxDurationFloat = durationMs.toFloat().coerceAtLeast(1f)
    val shownPosition = (sliderDrag?.toLong() ?: optimisticPositionMs ?: currentPositionMs)
        .coerceIn(0L, durationMs)

    fun performStepSeek(deltaMs: Long) {
        val basePos = (sliderDrag?.toLong() ?: optimisticPositionMs ?: currentPositionMs)
            .coerceIn(0L, durationMs)
        val target = (basePos + deltaMs).coerceIn(0L, durationMs)
        sliderDrag = null
        optimisticPositionMs = target
        onSeekTo(target)
        onUserInteraction()
    }

    // Video timelines stay LTR even inside RTL UI so Right=Forward and Left=Rewind match thumb motion.
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Row(
            modifier = Modifier
                .widthIn(max = 620.dp)
                .fillMaxWidth()
                .focusRequester(focusRequester)
                .focusProperties {
                    if (downFocusRequester != null) {
                        down = downFocusRequester
                    }
                }
                .onPreviewKeyEvent { keyEvent ->
                    val nativeCode = keyEvent.nativeKeyEvent.keyCode
                    val isRight = keyEvent.key == Key.DirectionRight || nativeCode == KeyEvent.KEYCODE_DPAD_RIGHT
                    val isLeft = keyEvent.key == Key.DirectionLeft || nativeCode == KeyEvent.KEYCODE_DPAD_LEFT
                    val isDown = keyEvent.key == Key.DirectionDown || nativeCode == KeyEvent.KEYCODE_DPAD_DOWN
                    val isUp = keyEvent.key == Key.DirectionUp || nativeCode == KeyEvent.KEYCODE_DPAD_UP
                    val isCenter = keyEvent.key == Key.DirectionCenter ||
                        keyEvent.key == Key.Enter ||
                        nativeCode == KeyEvent.KEYCODE_DPAD_CENTER ||
                        nativeCode == KeyEvent.KEYCODE_ENTER

                    when (keyEvent.type) {
                        KeyEventType.KeyDown -> when {
                            isRight -> {
                                val step = if (keyEvent.nativeKeyEvent.repeatCount >= 3) seekStepMs * 3L else seekStepMs
                                performStepSeek(step)
                                true
                            }
                            isLeft -> {
                                val step = if (keyEvent.nativeKeyEvent.repeatCount >= 3) seekStepMs * 3L else seekStepMs
                                performStepSeek(-step)
                                true
                            }
                            isDown -> {
                                onUserInteraction()
                                if (downFocusRequester != null) {
                                    runCatching { downFocusRequester.requestFocus() }
                                    true
                                } else {
                                    false
                                }
                            }
                            isUp -> {
                                onUserInteraction()
                                true
                            }
                            isCenter -> {
                                onUserInteraction()
                                true
                            }
                            else -> false
                        }
                        KeyEventType.KeyUp -> isRight || isLeft || isDown || isUp || isCenter
                        else -> false
                    }
                }
                .clip(RoundedCornerShape(16.dp))
                .background(colors.panel.copy(alpha = if (isFocused) 0.94f else 0.84f), RoundedCornerShape(16.dp))
                .border(
                    width = if (isFocused) 2.5.dp else 1.dp,
                    color = if (isFocused) colors.focus else colors.border.copy(alpha = 0.50f),
                    shape = RoundedCornerShape(16.dp),
                )
                .focusable(interactionSource = interactionSource)
                .semantics {
                    stateDescription = if (isFocused) "focused" else "unfocused"
                }
                .testTag("player_vod_timeline_bar")
                .padding(horizontal = 14.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = formatDuration(shownPosition),
                style = LiquidTypography.LabelSmall,
                color = if (isFocused) colors.focus else colors.text,
                modifier = Modifier.testTag("player_vod_current_time"),
            )
            Slider(
                value = (sliderDrag ?: shownPosition.toFloat()).coerceIn(0f, maxDurationFloat),
                onValueChange = {
                    sliderDrag = it.coerceIn(0f, maxDurationFloat)
                    onUserInteraction()
                },
                onValueChangeFinished = {
                    sliderDrag?.let {
                        val target = it.toLong().coerceIn(0L, durationMs)
                        optimisticPositionMs = target
                        onSeekTo(target)
                    }
                    sliderDrag = null
                },
                valueRange = 0f..maxDurationFloat,
                colors = SliderDefaults.colors(
                    thumbColor = if (isFocused) colors.focus else colors.accent,
                    activeTrackColor = if (isFocused) colors.focus else colors.accent,
                    inactiveTrackColor = colors.border.copy(alpha = if (isFocused) 0.70f else 0.45f),
                ),
                modifier = Modifier
                    .weight(1f)
                    .focusProperties { canFocus = false }
                    .testTag("player_vod_timeline_slider"),
            )
            Text(
                text = formatDuration(durationMs),
                style = LiquidTypography.LabelSmall,
                color = colors.text,
                modifier = Modifier.testTag("player_vod_duration_time"),
            )
        }
    }
}

@Composable
private fun PlayerTracksSheetHost(
    viewModel: PlayerViewModel,
) {
    val sheetUiState by viewModel.state.collectAsStateWithLifecycle()
    PlayerSubtitlesAndTracksSheet(
        uiState = sheetUiState,
        onSelectAudio = { viewModel.selectAudioTrack(it) },
        onSelectSubtitle = { viewModel.selectSubtitleTrack(it) },
        onToggleExternalSubtitles = { viewModel.toggleExternalSubtitles() },
        onLoadExternalSubtitleUrl = { url, lang -> viewModel.loadExternalSubtitle(url, lang) },
        onPickLocalSubtitleUri = { uri -> viewModel.applyLocalSubtitleUri(uri) },
        onSelectSearchLanguage = { lang -> viewModel.setSubtitleSearchLanguage(lang) },
        onSearchOnlineSubtitles = { viewModel.searchOnlineSubtitles() },
        onApplyOnlineSubtitle = { res -> viewModel.applyOnlineSubtitle(res) },
        onUpdateStyle = { transform -> viewModel.updateSubtitleStyle(transform) },
        onAdjustDelay = { delta -> viewModel.adjustSubtitleDelay(delta) },
        onSetDelay = { delayMs -> viewModel.setSubtitleDelay(delayMs) },
        onClose = { viewModel.closeTrackSheet() },
    )
}

@Composable
private fun PlayerChannelGuideHost(
    viewModel: PlayerViewModel,
) {
    val guideState by viewModel.state.collectAsStateWithLifecycle()
    MiniChannelGuideOverlay(
        uiState = guideState,
        onSelectGroup = { viewModel.selectGuideGroup(it) },
        onFocusChannel = { viewModel.setGuideFocusedChannel(it) },
        onSelectChannel = { channel, idx, offset ->
            viewModel.selectChannelFromGuide(channel, idx, offset)
        },
        onClose = { idx, offset ->
            viewModel.closeChannelGuide(idx, offset)
        },
    )
}
