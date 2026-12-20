package com.liquidtv.app.ui.screens.home

import androidx.compose.ui.graphics.graphicsLayer
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import coil.compose.AsyncImage
import com.liquidtv.app.R
import com.liquidtv.app.BuildConfig
import com.liquidtv.app.domain.model.Category
import com.liquidtv.app.domain.model.Channel
import com.liquidtv.app.domain.model.ChannelEpgSummary
import com.liquidtv.app.domain.model.MediaType
import com.liquidtv.app.domain.model.SeriesItem
import com.liquidtv.app.domain.model.Subscription
import com.liquidtv.app.domain.model.SubscriptionStatus
import com.liquidtv.app.ui.components.AppBackground
import com.liquidtv.app.ui.components.LiquidGlassSurface
import com.liquidtv.app.ui.components.LiveBadge
import com.liquidtv.app.ui.components.SonixCommunityLinks
import com.liquidtv.app.ui.components.TelegramBrandIcon
import com.liquidtv.app.ui.components.openExternalUrl
import com.liquidtv.app.ui.theme.AppTheme
import com.liquidtv.app.ui.theme.CairoFontFamily
import com.liquidtv.app.ui.theme.LiquidColors
import com.liquidtv.app.ui.theme.LiquidTypography
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

@Composable
fun HomeScreen(
    viewModel: HomeViewModel = hiltViewModel(),
    onChannelClick: (String, MediaType) -> Unit,
    onCategoryClick: (String) -> Unit,
    onSeriesClick: (String) -> Unit,
    onSearchClick: () -> Unit,
    onSubscriptionsClick: () -> Unit = {},
    onOpenAddons: () -> Unit = onSubscriptionsClick,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val initialFocusRequester = remember { FocusRequester() }

    LaunchedEffect(state.featuredChannel?.id) {
        if (state.featuredChannel != null) {
            try { initialFocusRequester.requestFocus() } catch (_: Exception) {}
        }
    }

    AppBackground(modifier = Modifier.fillMaxSize()) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.statusBars),
        ) {
            val isCompact = maxWidth < 600.dp
            val hPad = when {
                isCompact -> 16.dp
                maxWidth < 900.dp -> 24.dp
                else -> 40.dp
            }
            val topNavSpace = if (isCompact) 72.dp else 74.dp

            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(top = topNavSpace),
                contentPadding = PaddingValues(bottom = if (isCompact) 96.dp else 32.dp),
                verticalArrangement = Arrangement.spacedBy(if (isCompact) 14.dp else 16.dp),
            ) {
                // Header
                item {
                    HomeHeader(
                        subscription = null,
                        clockVisible = state.clockVisible,
                        isCompact = isCompact,
                        onSubscriptionsClick = onOpenAddons,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = hPad),
                    )
                }

                // Hero panel
                state.featuredChannel?.let { channel ->
                    item {
                        HeroPanel(
                            channel = channel,
                            epg = state.featuredEpg,
                            isCompact = isCompact,
                            onWatchClick = { onChannelClick(channel.id, channel.mediaType) },
                            onFavoriteClick = { viewModel.toggleFavorite(channel.id) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = hPad),
                            focusRequester = initialFocusRequester,
                        )
                    }
                }

                val hasNoContent = state.allChannels.isEmpty() &&
                    state.featuredMovies.isEmpty() &&
                    state.featuredSeries.isEmpty()

                // Loading state
                if (state.isLoading && hasNoContent) {
                    item {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("home_loading_state"),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Spacer(Modifier.height(32.dp))
                            LoadingIndicator(
                                message = state.loadingMessage ?: "جارٍ تحميل المحتوى من الإضافات…",
                                progress = state.loadingProgress,
                            )
                        }
                    }
                } else if (hasNoContent && !state.error.isNullOrBlank()) {
                    item {
                        val colors = AppTheme.colors
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = hPad, vertical = 20.dp)
                                .testTag("home_sync_error_card"),
                            contentAlignment = Alignment.Center,
                        ) {
                            LiquidGlassSurface(
                                cornerRadius = 24.dp,
                                glassAlpha = 0.25f,
                                borderAlpha = 0.45f,
                                glassColor = colors.danger,
                                borderColor = colors.danger,
                            ) {
                                Column(
                                    modifier = Modifier.padding(28.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(14.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.ErrorOutline,
                                        contentDescription = null,
                                        tint = colors.danger,
                                        modifier = Modifier.size(48.dp),
                                    )
                                    Text(
                                        text = "تعذّر الاتصال بإضافات المحتوى",
                                        style = LiquidTypography.TitleMedium,
                                        color = colors.text,
                                    )
                                    Text(
                                        text = state.error.orEmpty(),
                                        style = LiquidTypography.BodySmall,
                                        color = colors.textSecondary,
                                        textAlign = TextAlign.Center,
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                        GlassButton(
                                            text = "إعادة المحاولة",
                                            icon = Icons.Filled.Refresh,
                                            isPrimary = true,
                                            onClick = { viewModel.refreshPlaylists() },
                                        )
                                        GlassButton(
                                            text = "الإعدادات والإضافات",
                                            icon = Icons.Filled.Extension,
                                            isPrimary = false,
                                            onClick = onOpenAddons,
                                        )
                                    }
                                }
                            }
                        }
                    }
                } else if (hasNoContent && state.isNoContentAddonsEnabled) {
                    item {
                        val colors = AppTheme.colors
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = hPad, vertical = 20.dp)
                                .testTag("home_no_addons_state_card"),
                            contentAlignment = Alignment.Center,
                        ) {
                            LiquidGlassSurface(
                                cornerRadius = 24.dp,
                                glassAlpha = 0.24f,
                                borderAlpha = 0.42f,
                                accentGlowColor = colors.accent,
                            ) {
                                Column(
                                    modifier = Modifier
                                        .widthIn(max = 560.dp)
                                        .padding(28.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(14.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Extension,
                                        contentDescription = null,
                                        tint = colors.accentText,
                                        modifier = Modifier.size(50.dp),
                                    )
                                    val noAddonsInstalled = !state.hasInstalledAddons
                                    val disabledOnly = state.hasInstalledAddons && state.hasDisabledContentAddons
                                    val titleText = when {
                                        noAddonsInstalled -> "لا توجد إضافات مثبّتة حالياً"
                                        disabledOnly -> "توجد إضافات مثبّتة لكنها غير مفعّلة"
                                        else -> "الإضافات المثبّتة لا توفّر كتالوجات فيديو متوافقة"
                                    }
                                    val bodyText = when {
                                        noAddonsInstalled -> "توجّه إلى قسم الإعدادات والإضافات، وقم بتفعيل إضافتك المفضلة للاستمتاع بمحتوى القنوات والأفلام والمسلسلات."
                                        disabledOnly -> "إضافة المحتوى مثبّتة بالفعل لكنها معطّلة. فعّلها من قسم الإعدادات والإضافات لعرض القنوات والأفلام والمسلسلات."
                                        else -> "توجد إضافات مثبّتة لكنها لا تعلن عن كتالوجات فيديو متوافقة حالياً. أضف أو فعّل إضافة تدعم tv أو channel أو movie أو series."
                                    }
                                    Text(
                                        text = titleText,
                                        style = LiquidTypography.TitleMedium.copy(
                                            fontFamily = CairoFontFamily,
                                            fontWeight = FontWeight.ExtraBold,
                                        ),
                                        color = colors.text,
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier.testTag("home_no_addons_title"),
                                    )
                                    Text(
                                        text = bodyText,
                                        style = LiquidTypography.BodySmall.copy(
                                            fontFamily = CairoFontFamily,
                                            lineHeight = 20.sp,
                                        ),
                                        color = colors.textSecondary,
                                        textAlign = TextAlign.Center,
                                    )
                                    GlassButton(
                                        text = "الذهاب إلى الإعدادات والإضافات",
                                        icon = Icons.Filled.Extension,
                                        isPrimary = true,
                                        onClick = onOpenAddons,
                                        modifier = Modifier.testTag("home_go_to_addons_button"),
                                    )
                                }
                            }
                        }
                    }
                } else if (hasNoContent) {
                    item {
                        val colors = AppTheme.colors
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = hPad, vertical = 20.dp)
                                .testTag("home_empty_state_card"),
                            contentAlignment = Alignment.Center,
                        ) {
                            LiquidGlassSurface(
                                cornerRadius = 24.dp,
                                glassAlpha = 0.22f,
                                borderAlpha = 0.40f,
                            ) {
                                Column(
                                    modifier = Modifier.padding(28.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(14.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.LiveTv,
                                        contentDescription = null,
                                        tint = colors.accentText,
                                        modifier = Modifier.size(48.dp),
                                    )
                                    Text(
                                        text = "تم تحميل الكتالوج بنجاح لكنه فارغ حالياً",
                                        style = LiquidTypography.TitleMedium,
                                        color = colors.text,
                                        textAlign = TextAlign.Center,
                                    )
                                    Text(
                                        text = "تحقق من إعدادات الإضافات أو جرّب تحديث المحتوى لاحقاً.",
                                        style = LiquidTypography.BodySmall,
                                        color = colors.textSecondary,
                                        textAlign = TextAlign.Center,
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                        GlassButton(
                                            text = "تحديث",
                                            icon = Icons.Filled.Refresh,
                                            isPrimary = true,
                                            onClick = { viewModel.refreshPlaylists() },
                                        )
                                        GlassButton(
                                            text = "الإضافات",
                                            icon = Icons.Filled.Extension,
                                            isPrimary = false,
                                            onClick = onOpenAddons,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Continue Watching
                if (state.recentlyWatched.isNotEmpty()) {
                    item {
                        ChannelRow(
                            title = "متابعة المشاهدة",
                            channels = state.recentlyWatched,
                            horizontalPadding = hPad,
                            onChannelClick = { ch -> onChannelClick(ch.id, ch.mediaType) },
                        )
                    }
                }

                // Favorites
                if (state.favoriteChannels.isNotEmpty()) {
                    item {
                        ChannelRow(
                            title = "المفضلة",
                            channels = state.favoriteChannels,
                            horizontalPadding = hPad,
                            onChannelClick = { ch -> onChannelClick(ch.id, ch.mediaType) },
                        )
                    }
                }

                // Popular Categories
                if (state.popularCategories.isNotEmpty()) {
                    item {
                        CategoryRow(
                            title = "تصفح التصنيفات",
                            categories = state.popularCategories,
                            horizontalPadding = hPad,
                            onCategoryClick = onCategoryClick,
                        )
                    }
                }

                // All Channels preview
                if (state.allChannels.isNotEmpty()) {
                    item {
                        ChannelRow(
                            title = "القنوات المباشرة",
                            channels = state.allChannels,
                            horizontalPadding = hPad,
                            onChannelClick = { ch -> onChannelClick(ch.id, ch.mediaType) },
                        )
                    }
                }

                // Movies VOD preview
                if (state.featuredMovies.isNotEmpty()) {
                    item {
                        ChannelRow(
                            title = "الأفلام",
                            channels = state.featuredMovies,
                            horizontalPadding = hPad,
                            onChannelClick = { ch -> onChannelClick(ch.id, MediaType.MOVIE) },
                        )
                    }
                }

                // Series preview
                if (state.featuredSeries.isNotEmpty()) {
                    item {
                        SeriesRow(
                            title = "المسلسلات",
                            series = state.featuredSeries,
                            horizontalPadding = hPad,
                            onSeriesClick = onSeriesClick,
                        )
                    }
                }
            }

            val hasAnyContent = state.allChannels.isNotEmpty() ||
                state.featuredMovies.isNotEmpty() ||
                state.featuredSeries.isNotEmpty()

            // Error state banner for partial failures when content is present
            if (hasAnyContent) {
                state.error?.let { error ->
                    GlassErrorBanner(
                        message = error,
                        onRetry = { viewModel.refreshPlaylists() },
                        onSubscriptions = onOpenAddons,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(horizontal = hPad, vertical = 20.dp),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun HomeHeader(
    @Suppress("UNUSED_PARAMETER") subscription: Subscription?,
    clockVisible: Boolean,
    isCompact: Boolean,
    @Suppress("UNUSED_PARAMETER") onSubscriptionsClick: () -> Unit = {},
    modifier: Modifier = Modifier,
    onTelegramClick: (() -> Unit)? = null,
    onStoreClick: (() -> Unit)? = null,
) {
    val now = remember { Calendar.getInstance() }
    val timeFormat = remember { SimpleDateFormat("HH:mm", Locale.US) }
    val dateFormat = remember { SimpleDateFormat("EEEE، d MMMM", Locale.forLanguageTag("ar")) }
    val context = LocalContext.current

    var currentTime by remember { mutableStateOf(timeFormat.format(now.time)) }
    LaunchedEffect(Unit) {
        while (true) {
            currentTime = timeFormat.format(Calendar.getInstance().time)
            kotlinx.coroutines.delay(30_000)
        }
    }

    val colors = AppTheme.colors
    val handleTelegramClick: () -> Unit = {
        if (onTelegramClick != null) {
            onTelegramClick()
        } else {
            openExternalUrl(
                context = context,
                url = SonixCommunityLinks.TELEGRAM_CHANNEL_URL,
                preferredPackages = SonixCommunityLinks.TELEGRAM_PACKAGES,
            )
        }
    }
    val handleStoreClick: () -> Unit = {
        if (onStoreClick != null) {
            onStoreClick()
        } else {
            openExternalUrl(
                context = context,
                url = SonixCommunityLinks.STORE_URL,
            )
        }
    }

    BoxWithConstraints(modifier = modifier) {
        val availableWidth = maxWidth
        val showInlineMiddleCards = !isCompact && availableWidth >= 600.dp
        val isTightInline = showInlineMiddleCards && availableWidth < 860.dp

        val logoBlock: @Composable () -> Unit = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(if (isTightInline) 6.dp else 10.dp),
                modifier = Modifier.testTag("home_header_logo_block"),
            ) {
                Image(
                    painter = painterResource(id = R.drawable.liquid_logo_horizontal),
                    contentDescription = "SONIX ADDONS",
                    modifier = Modifier
                        .width(
                            when {
                                isCompact -> 132.dp
                                isTightInline -> 124.dp
                                else -> 162.dp
                            },
                        )
                        .height(
                            when {
                                isCompact -> 66.dp
                                isTightInline -> 66.dp
                                else -> 80.dp
                            },
                        ),
                    contentScale = ContentScale.Fit,
                )
                Text(
                    text = "الإصدار ${BuildConfig.VERSION_NAME}",
                    style = LiquidTypography.LabelSmall,
                    color = colors.accentText.copy(alpha = 0.88f),
                    maxLines = 1,
                )
            }
        }

        val clockBlock: @Composable () -> Unit = {
            if (clockVisible && !isCompact) {
                Column(
                    horizontalAlignment = Alignment.End,
                    modifier = Modifier.testTag("home_header_status_block"),
                ) {
                    Text(
                        text = currentTime,
                        style = if (isTightInline) LiquidTypography.HeadlineSmall else LiquidTypography.HeadlineMedium,
                        color = colors.text,
                    )
                    Text(
                        text = dateFormat.format(Calendar.getInstance().time),
                        style = LiquidTypography.BodySmall.copy(fontSize = if (isTightInline) 10.sp else 12.sp),
                        color = colors.textSecondary,
                        maxLines = 1,
                    )
                }
            }
        }

        val cardsRow: @Composable (Boolean) -> Unit = { stacked ->
            if (stacked) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("home_community_cards_stacked"),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TelegramChannelCard(
                        onClick = handleTelegramClick,
                        compact = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    SonixStoreCard(
                        onClick = handleStoreClick,
                        compact = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            } else {
                Row(
                    modifier = Modifier.testTag("home_community_cards_row"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(if (isTightInline) 8.dp else 12.dp),
                ) {
                    TelegramChannelCard(
                        onClick = handleTelegramClick,
                        compact = isTightInline,
                        modifier = Modifier.weight(1f),
                    )
                    SonixStoreCard(
                        onClick = handleStoreClick,
                        compact = isTightInline,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        if (showInlineMiddleCards) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(if (isTightInline) 10.dp else 18.dp),
            ) {
                logoBlock()
                Box(
                    modifier = Modifier.weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    cardsRow(false)
                }
                clockBlock()
            }
        } else {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    logoBlock()
                    clockBlock()
                }
                cardsRow(availableWidth < 460.dp)
            }
        }
    }
}

@Composable
internal fun TelegramChannelCard(
    onClick: () -> Unit,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = AppTheme.colors
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val borderTint = if (isFocused) colors.focus else SonixCommunityLinks.TELEGRAM_BLUE.copy(alpha = 0.75f)

    LiquidGlassSurface(
        modifier = modifier
            .heightIn(min = if (compact) 46.dp else 54.dp)
            .focusable(interactionSource = interactionSource)
            .testTag("home_telegram_card"),
        cornerRadius = 15.dp,
        glassAlpha = if (isFocused) 0.68f else 0.44f,
        borderAlpha = if (isFocused) 0.94f else 0.58f,
        highlightAlpha = 0.44f,
        glassColor = colors.panel,
        borderColor = borderTint,
        accentGlowColor = SonixCommunityLinks.TELEGRAM_BLUE,
        isFocused = isFocused,
        onClick = onClick,
        interactionSource = interactionSource,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = if (compact) 11.dp else 16.dp,
                    vertical = if (compact) 9.dp else 11.dp,
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            TelegramBrandIcon(
                modifier = Modifier
                    .size(if (compact) 20.dp else 24.dp)
                    .testTag("home_telegram_icon"),
            )
            Spacer(modifier = Modifier.width(if (compact) 7.dp else 9.dp))
            Text(
                text = SonixCommunityLinks.TELEGRAM_CARD_TITLE,
                style = LiquidTypography.LabelMedium.copy(
                    fontFamily = CairoFontFamily,
                    fontWeight = FontWeight.Bold,
                    fontSize = if (compact) 11.sp else 12.5.sp,
                    lineHeight = if (compact) 14.sp else 16.sp,
                ),
                color = colors.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier.testTag("home_telegram_title"),
            )
        }
    }
}

@Composable
internal fun SonixStoreCard(
    onClick: () -> Unit,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = AppTheme.colors
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val borderTint = if (isFocused) colors.focus else colors.accent.copy(alpha = 0.78f)

    LiquidGlassSurface(
        modifier = modifier
            .heightIn(min = if (compact) 46.dp else 54.dp)
            .focusable(interactionSource = interactionSource)
            .testTag("home_store_card"),
        cornerRadius = 15.dp,
        glassAlpha = if (isFocused) 0.68f else 0.44f,
        borderAlpha = if (isFocused) 0.94f else 0.58f,
        highlightAlpha = 0.44f,
        glassColor = colors.panel,
        borderColor = borderTint,
        accentGlowColor = colors.accent,
        isFocused = isFocused,
        onClick = onClick,
        interactionSource = interactionSource,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = if (compact) 11.dp else 16.dp,
                    vertical = if (compact) 9.dp else 11.dp,
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(if (compact) 20.dp else 24.dp)
                    .clip(CircleShape)
                    .background(colors.accent.copy(alpha = 0.24f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Filled.Storefront,
                    contentDescription = null,
                    tint = colors.accentText,
                    modifier = Modifier
                        .size(if (compact) 13.dp else 15.dp)
                        .testTag("home_store_icon"),
                )
            }
            Spacer(modifier = Modifier.width(if (compact) 7.dp else 9.dp))
            Text(
                text = SonixCommunityLinks.STORE_CARD_TITLE,
                style = LiquidTypography.LabelMedium.copy(
                    fontFamily = CairoFontFamily,
                    fontWeight = FontWeight.Bold,
                    fontSize = if (compact) 11.sp else 12.5.sp,
                    lineHeight = if (compact) 14.sp else 16.sp,
                ),
                color = colors.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier.testTag("home_store_title"),
            )
        }
    }
}

@Composable
private fun HeroPanel(
    channel: Channel,
    epg: ChannelEpgSummary,
    isCompact: Boolean,
    onWatchClick: () -> Unit,
    onFavoriteClick: () -> Unit,
    modifier: Modifier = Modifier,
    focusRequester: FocusRequester,
) {
    val watchInteraction = remember { MutableInteractionSource() }
    val colors = AppTheme.colors

    LiquidGlassSurface(
        modifier = modifier,
        cornerRadius = 24.dp,
        glassAlpha = 0.22f,
        borderAlpha = 0.35f,
        highlightAlpha = 0.45f,
        accentGlowColor = colors.accent,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Brush.horizontalGradient(
                        0.0f to Color.Transparent,
                        0.45f to Color.Transparent,
                        1.0f to colors.panel.copy(alpha = if (colors.isLight) 0.42f else 0.55f),
                    )
                ),
        ) {
            if (isCompact) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        HeroLogoBox(channel = channel, size = 76.dp)
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                LiveBadge()
                                channel.groupTitle?.let { group ->
                                    HeroCategoryPill(group)
                                }
                            }
                            Text(
                                text = channel.name,
                                style = LiquidTypography.TitleLarge,
                                color = colors.text,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    epg.current?.let { nowProg ->
                        Text(
                            text = "الآن: ${nowProg.title}",
                            style = LiquidTypography.BodySmall,
                            color = colors.accentText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        GlassButton(
                            text = "شاهد الآن",
                            icon = Icons.Filled.PlayArrow,
                            isPrimary = true,
                            onClick = onWatchClick,
                            interactionSource = watchInteraction,
                            modifier = Modifier.focusRequester(focusRequester),
                        )
                        GlassButton(
                            text = if (channel.isFavorite) "في المفضلة" else "إضافة للمفضلة",
                            icon = if (channel.isFavorite) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                            isPrimary = false,
                            onClick = onFavoriteClick,
                        )
                    }
                }
            } else {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 270.dp, max = 340.dp)
                        .padding(28.dp),
                    horizontalArrangement = Arrangement.spacedBy(28.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    HeroLogoBox(channel = channel, size = 160.dp)

                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            LiveBadge()
                            channel.groupTitle?.let { group ->
                                HeroCategoryPill(group)
                            }
                        }
                        Text(
                            text = channel.name,
                            style = LiquidTypography.DisplayMedium,
                            color = colors.text,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        epg.current?.let { nowProg ->
                            Text(
                                text = "الآن: ${nowProg.title}",
                                style = LiquidTypography.BodySmall,
                                color = colors.accentText,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            channel.country?.let { InfoChip(it) }
                            channel.language?.let { InfoChip(it) }
                        }

                        Spacer(Modifier.height(4.dp))

                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            GlassButton(
                                text = "شاهد الآن",
                                icon = Icons.Filled.PlayArrow,
                                isPrimary = true,
                                onClick = onWatchClick,
                                interactionSource = watchInteraction,
                                modifier = Modifier.focusRequester(focusRequester),
                            )
                            GlassButton(
                                text = if (channel.isFavorite) "في المفضلة" else "إضافة للمفضلة",
                                icon = if (channel.isFavorite) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                                isPrimary = false,
                                onClick = onFavoriteClick,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HeroLogoBox(channel: Channel, size: Dp) {
    val colors = AppTheme.colors
    Box(
        modifier = Modifier
            .size(size)
            .background(colors.surface.copy(alpha = 0.88f), RoundedCornerShape(22.dp))
            .border(1.dp, colors.border.copy(alpha = 0.7f), RoundedCornerShape(22.dp))
            .padding(10.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (!channel.logoUrl.isNullOrBlank()) {
            AsyncImage(
                model = channel.logoUrl,
                contentDescription = channel.name,
                modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(14.dp)),
                contentScale = ContentScale.Fit,
            )
        } else {
            Icon(Icons.Filled.LiveTv, null, tint = colors.accentText.copy(alpha = 0.6f), modifier = Modifier.size(size * 0.44f))
        }
    }
}

@Composable
private fun HeroCategoryPill(group: String) {
    val colors = AppTheme.colors
    Box(
        modifier = Modifier
            .background(colors.accent.copy(alpha = if (colors.isLight) 0.18f else 0.22f), RoundedCornerShape(50.dp))
            .border(1.dp, colors.accent.copy(alpha = 0.55f), RoundedCornerShape(50.dp))
            .padding(horizontal = 10.dp, vertical = 3.dp),
    ) {
        Text(
            text = group,
            style = LiquidTypography.LabelMedium,
            color = colors.accentText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun InfoChip(text: String) {
    val colors = AppTheme.colors
    Box(
        modifier = Modifier
            .background(colors.surface.copy(alpha = 0.85f), RoundedCornerShape(20.dp))
            .border(1.dp, colors.border.copy(alpha = 0.45f), RoundedCornerShape(20.dp))
            .padding(horizontal = 10.dp, vertical = 4.dp),
    ) {
        Text(text, style = LiquidTypography.LabelSmall, color = colors.textSecondary)
    }
}

@Composable
private fun GlassButton(
    text: String,
    icon: ImageVector,
    isPrimary: Boolean,
    onClick: () -> Unit,
    interactionSource: MutableInteractionSource = remember { MutableInteractionSource() },
    modifier: Modifier = Modifier,
) {
    val colors = AppTheme.colors
    val isFocused by interactionSource.collectIsFocusedAsState()
    val scaleState = animateFloatAsState(
        targetValue = if (isFocused) 1.02f else 1f,
        animationSpec = androidx.compose.animation.core.tween(durationMillis = 90),
        label = "btn_scale",
    )
    val fgColor = if (isPrimary) colors.onAccent else colors.text

    Box(
        modifier = modifier
            .heightIn(min = 48.dp)
            .graphicsLayer {
                val s = scaleState.value
                scaleX = s
                scaleY = s
            }
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .focusable(interactionSource = interactionSource)
            .then(
                if (isPrimary) Modifier
                    .background(colors.accent, RoundedCornerShape(50.dp))
                    .border(
                        width = if (isFocused) 2.5.dp else 1.dp,
                        color = if (isFocused) colors.focus else colors.border.copy(alpha = 0.5f),
                        shape = RoundedCornerShape(50.dp),
                    )
                else Modifier
                    .background(colors.surface.copy(alpha = if (isFocused) 0.95f else 0.82f), RoundedCornerShape(50.dp))
                    .border(
                        width = if (isFocused) 2.dp else 1.dp,
                        color = if (isFocused) colors.focus else colors.border,
                        shape = RoundedCornerShape(50.dp),
                    )
            )
            .padding(horizontal = 18.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, tint = fgColor, modifier = Modifier.size(18.dp))
            Text(text, style = LiquidTypography.LabelLarge, color = fgColor, maxLines = 1)
        }
    }
}

@Composable
private fun ChannelRow(
    title: String,
    channels: List<Channel>,
    horizontalPadding: Dp,
    onChannelClick: (Channel) -> Unit,
) {
    val colors = AppTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(
            modifier = Modifier.padding(horizontal = horizontalPadding),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .width(4.dp)
                    .height(22.dp)
                    .background(
                        Brush.verticalGradient(listOf(colors.accent, colors.waveOne)),
                        RoundedCornerShape(2.dp),
                    ),
            )
            Text(
                text = title,
                style = LiquidTypography.HeadlineSmall,
                color = colors.text,
            )
        }
        LazyRow(
            contentPadding = PaddingValues(horizontal = horizontalPadding),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            items(channels, key = { it.id }, contentType = { "home_channel" }) { channel ->
                MiniChannelCard(
                    channel = channel,
                    onClick = { onChannelClick(channel) },
                )
            }
        }
    }
}

@Composable
private fun SeriesRow(
    title: String,
    series: List<SeriesItem>,
    horizontalPadding: Dp,
    onSeriesClick: (String) -> Unit,
) {
    val colors = AppTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(
            modifier = Modifier.padding(horizontal = horizontalPadding),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .width(4.dp)
                    .height(22.dp)
                    .background(
                        Brush.verticalGradient(listOf(colors.waveTwo, colors.accent)),
                        RoundedCornerShape(2.dp),
                    ),
            )
            Text(
                text = title,
                style = LiquidTypography.HeadlineSmall,
                color = colors.text,
            )
        }
        LazyRow(
            contentPadding = PaddingValues(horizontal = horizontalPadding),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            items(series, key = { it.id }, contentType = { "home_series" }) { item ->
                val interactionSource = remember { MutableInteractionSource() }
                val isFocused by interactionSource.collectIsFocusedAsState()
                LiquidGlassSurface(
                    modifier = Modifier
                        .width(156.dp)
                        .height(235.dp)
                        .clickable(interactionSource = interactionSource, indication = null) { onSeriesClick(item.id) }
                        .focusable(interactionSource = interactionSource),
                    cornerRadius = 18.dp,
                    glassAlpha = if (isFocused) 0.34f else 0.18f,
                    borderAlpha = if (isFocused) 0.90f else 0.28f,
                    isFocused = isFocused,
                    lightweight = true,
                ) {
                    Column(modifier = Modifier.fillMaxSize()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(155.dp)
                                .background(colors.surface.copy(alpha = 0.85f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (!item.coverUrl.isNullOrBlank()) {
                                AsyncImage(
                                    model = item.coverUrl,
                                    contentDescription = item.name,
                                    modifier = Modifier.fillMaxSize(),
                                    contentScale = ContentScale.Crop,
                                )
                            } else {
                                Icon(Icons.Filled.VideoLibrary, null, tint = colors.accentText.copy(alpha = 0.65f), modifier = Modifier.size(40.dp))
                            }
                        }
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = item.name,
                                style = LiquidTypography.TitleSmall,
                                color = colors.text,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            item.categoryName?.let {
                                Text(it, style = LiquidTypography.LabelSmall, color = colors.accentText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CategoryRow(
    title: String,
    categories: List<Category>,
    horizontalPadding: Dp,
    onCategoryClick: (String) -> Unit,
) {
    val colors = AppTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(
            modifier = Modifier.padding(horizontal = horizontalPadding),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .width(4.dp)
                    .height(22.dp)
                    .background(
                        Brush.verticalGradient(listOf(colors.waveOne, colors.accent)),
                        RoundedCornerShape(2.dp),
                    ),
            )
            Text(title, style = LiquidTypography.HeadlineSmall, color = colors.text)
        }
        LazyRow(
            contentPadding = PaddingValues(horizontal = horizontalPadding),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            items(categories, key = { it.id }, contentType = { "home_category" }) { category ->
                MiniCategoryCard(category = category, onClick = { onCategoryClick(category.name) })
            }
        }
    }
}

@Composable
private fun MiniChannelCard(
    channel: Channel,
    onClick: () -> Unit,
) {
    val colors = AppTheme.colors
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()

    LiquidGlassSurface(
        modifier = Modifier
            .width(170.dp)
            .height(195.dp)
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .focusable(interactionSource = interactionSource),
        cornerRadius = 18.dp,
        glassAlpha = if (isFocused) 0.34f else 0.18f,
        borderAlpha = if (isFocused) 0.90f else 0.28f,
        isFocused = isFocused,
        lightweight = true,
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.Top,
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(105.dp)
                    .background(
                        colors.surface.copy(alpha = 0.85f),
                        RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp),
                    )
                    .padding(10.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (!channel.logoUrl.isNullOrBlank()) {
                    AsyncImage(
                        model = channel.logoUrl,
                        contentDescription = channel.name,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Fit,
                    )
                } else {
                    Icon(Icons.Filled.LiveTv, null, tint = colors.accentText.copy(alpha = 0.55f), modifier = Modifier.size(36.dp))
                }
                if (channel.mediaType == MediaType.LIVE) {
                    LiveBadge(modifier = Modifier.align(Alignment.TopStart))
                } else {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .background(colors.accent, RoundedCornerShape(6.dp))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        Text("فيلم", style = LiquidTypography.LabelSmall, color = colors.onAccent)
                    }
                }
            }

            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(channel.name, style = LiquidTypography.TitleSmall, color = colors.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                channel.groupTitle?.let {
                    Text(it, style = LiquidTypography.LabelSmall, color = colors.accentText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun MiniCategoryCard(category: Category, onClick: () -> Unit) {
    val colors = AppTheme.colors
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()

    Box(
        modifier = Modifier
            .width(150.dp)
            .height(90.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(
                if (isFocused) colors.selected else colors.card.copy(alpha = if (colors.isLight) 0.94f else 0.85f)
            )
            .border(
                width = if (isFocused) 2.dp else 1.dp,
                color = if (isFocused) colors.focus else colors.border.copy(alpha = 0.6f),
                shape = RoundedCornerShape(16.dp),
            )
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .focusable(interactionSource = interactionSource),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.padding(horizontal = 10.dp),
        ) {
            Text(category.name, style = LiquidTypography.TitleSmall, color = colors.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("${category.channelCount} قناة", style = LiquidTypography.LabelSmall, color = colors.textSecondary)
        }
    }
}

private fun getCategoryCardColors(name: String): Pair<Color, Color> = when {
    name.contains("sport", ignoreCase = true) || name.contains("رياض") -> LiquidColors.CategorySports to LiquidColors.CategorySportsEnd
    name.contains("news", ignoreCase = true) || name.contains("اخبار") || name.contains("أخبار") -> LiquidColors.CategoryNews to LiquidColors.CategoryNewsEnd
    name.contains("movie", ignoreCase = true) || name.contains("film", ignoreCase = true) || name.contains("cinema", ignoreCase = true) || name.contains("أفلام") -> LiquidColors.CategoryMovies to LiquidColors.CategoryMoviesEnd
    name.contains("music", ignoreCase = true) || name.contains("موسيق") -> LiquidColors.CategoryMusic to LiquidColors.CategoryMusicEnd
    name.contains("kid", ignoreCase = true) || name.contains("child", ignoreCase = true) || name.contains("cartoon", ignoreCase = true) || name.contains("أطفال") -> LiquidColors.CategoryKids to LiquidColors.CategoryKidsEnd
    name.contains("doc", ignoreCase = true) || name.contains("وثائق") -> LiquidColors.CategoryDoc to LiquidColors.CategoryDocEnd
    name.contains("entertain", ignoreCase = true) || name.contains("general", ignoreCase = true) || name.contains("ترفيه") -> LiquidColors.CategoryEnt to LiquidColors.CategoryEntEnd
    else -> LiquidColors.AccentBlue to LiquidColors.AccentViolet
}

@Composable
private fun LoadingIndicator(message: String, progress: Float) {
    val colors = AppTheme.colors
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        CircularProgressIndicator(
            progress = { if (progress > 0f) progress else 0f },
            color = colors.accent,
            modifier = Modifier.size(48.dp),
        )
        Text(message, style = LiquidTypography.BodyMedium, color = colors.textSecondary)
        if (progress > 0f) {
            LinearProgressIndicator(
                progress = { progress },
                color = colors.accent,
                trackColor = colors.surface.copy(alpha = 0.65f),
                modifier = Modifier.width(200.dp),
            )
        }
    }
}

@Composable
private fun GlassErrorBanner(
    message: String,
    onRetry: () -> Unit,
    onSubscriptions: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = AppTheme.colors
    LiquidGlassSurface(
        modifier = modifier,
        cornerRadius = 14.dp,
        glassAlpha = 0.25f,
        borderAlpha = 0.45f,
        glassColor = colors.danger,
        borderColor = colors.danger,
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Filled.ErrorOutline, null, tint = colors.danger)
            Text(message, style = LiquidTypography.BodyMedium, color = colors.text, modifier = Modifier.weight(1f))
            TextButton(onClick = onSubscriptions) {
                Text("الإضافات", color = colors.text)
            }
            TextButton(onClick = onRetry) {
                Text("إعادة المحاولة", color = colors.accentText)
            }
        }
    }
}
