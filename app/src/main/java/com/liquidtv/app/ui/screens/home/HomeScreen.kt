package com.liquidtv.app.ui.screens.home

import androidx.compose.ui.graphics.graphicsLayer
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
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
import com.liquidtv.app.ui.theme.AppTheme
import com.liquidtv.app.ui.theme.CairoFontFamily
import com.liquidtv.app.ui.theme.LiquidColors
import com.liquidtv.app.ui.theme.LiquidTypography
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

private const val WHATSAPP_DISPLAY_NUMBER = "+966548295936"
private const val WHATSAPP_SUPPORT_URL = "https://wa.me/966548295936"
private val WHATSAPP_GREEN = Color(0xFF25D366)

@Composable
fun HomeScreen(
    viewModel: HomeViewModel = hiltViewModel(),
    onChannelClick: (String, MediaType) -> Unit,
    onCategoryClick: (String) -> Unit,
    onSeriesClick: (String) -> Unit,
    onSearchClick: () -> Unit,
    onSubscriptionsClick: () -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val initialFocusRequester = remember { FocusRequester() }

    LaunchedEffect(state.featuredContent?.selectionKey) {
        if (state.featuredContent != null) {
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
                        subscription = state.activeSubscription,
                        clockVisible = state.clockVisible,
                        isCompact = isCompact,
                        onSubscriptionsClick = onSubscriptionsClick,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = hPad),
                    )
                }

                // Hero panel
                state.featuredContent?.let { featured ->
                    item {
                        HeroPanel(
                            featured = featured,
                            epg = state.featuredEpg,
                            isCompact = isCompact,
                            onWatchClick = {
                                when (featured) {
                                    is FeaturedContent.LiveChannel -> onChannelClick(featured.id, MediaType.LIVE)
                                    is FeaturedContent.Movie -> onChannelClick(featured.id, MediaType.MOVIE)
                                    is FeaturedContent.Series -> onSeriesClick(featured.id)
                                }
                            },
                            onFavoriteClick = { viewModel.toggleFeaturedFavorite() },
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
                                message = state.loadingMessage ?: "جارٍ مزامنة البث والقوائم…",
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
                                        text = "تعذّرت مزامنة الاشتراك",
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
                                            text = "الاشتراكات",
                                            icon = Icons.Filled.Subscriptions,
                                            isPrimary = false,
                                            onClick = onSubscriptionsClick,
                                        )
                                    }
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
                                        text = "لا توجد قنوات محمّلة لهذا الاشتراك",
                                        style = LiquidTypography.TitleMedium,
                                        color = colors.text,
                                    )
                                    Text(
                                        text = "قم بتحديث الاشتراك النشط أو إدارة حسابات IPTV الخاصة بك.",
                                        style = LiquidTypography.BodySmall,
                                        color = colors.textSecondary,
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                        GlassButton(
                                            text = "تحديث",
                                            icon = Icons.Filled.Refresh,
                                            isPrimary = true,
                                            onClick = { viewModel.refreshPlaylists() },
                                        )
                                        GlassButton(
                                            text = "الاشتراكات",
                                            icon = Icons.Filled.Subscriptions,
                                            isPrimary = false,
                                            onClick = onSubscriptionsClick,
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
                        onSubscriptions = onSubscriptionsClick,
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
    subscription: Subscription?,
    clockVisible: Boolean,
    isCompact: Boolean,
    onSubscriptionsClick: () -> Unit,
    modifier: Modifier = Modifier,
    onWhatsAppClick: (() -> Unit)? = null,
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
    val handleWhatsAppClick: () -> Unit = {
        if (onWhatsAppClick != null) {
            onWhatsAppClick()
        } else {
            openWhatsAppChat(context)
        }
    }

    BoxWithConstraints(modifier = modifier) {
        val showInlineMiddleCard = !isCompact && maxWidth >= 480.dp
        val isTightInline = showInlineMiddleCard && maxWidth < 760.dp
        val logoBlock: @Composable () -> Unit = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(if (isTightInline) 6.dp else 10.dp),
                modifier = Modifier.testTag("home_header_logo_block"),
            ) {
                Image(
                    painter = painterResource(id = R.drawable.liquid_logo_horizontal),
                    contentDescription = "SONIX IPTV",
                    modifier = Modifier
                        .width(
                            when {
                                isCompact -> 138.dp
                                isTightInline -> 134.dp
                                else -> 168.dp
                            },
                        )
                        .height(
                            when {
                                isCompact -> 74.dp
                                isTightInline -> 72.dp
                                else -> 86.dp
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
        val statusAndClockBlock: @Composable () -> Unit = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(if (isTightInline) 8.dp else 14.dp),
                modifier = Modifier.testTag("home_header_status_block"),
            ) {
                subscription?.let { sub ->
                    val statusColor = when (sub.connectionStatus) {
                        SubscriptionStatus.CONNECTED -> colors.success
                        SubscriptionStatus.EXPIRED -> colors.warning
                        SubscriptionStatus.ERROR -> colors.danger
                        SubscriptionStatus.DISCONNECTED -> colors.muted
                    }
                    val subInteraction = remember { MutableInteractionSource() }
                    val subFocused by subInteraction.collectIsFocusedAsState()
                    LiquidGlassSurface(
                        modifier = Modifier
                            .height(if (isTightInline) 40.dp else 44.dp)
                            .clickable(subInteraction, null, onClick = onSubscriptionsClick)
                            .focusable(interactionSource = subInteraction)
                            .testTag("home_subscription_pill"),
                        cornerRadius = 22.dp,
                        glassAlpha = if (subFocused) 0.34f else 0.20f,
                        borderAlpha = if (subFocused) 0.85f else 0.35f,
                        isFocused = subFocused,
                    ) {
                        Row(
                            modifier = Modifier.padding(
                                horizontal = if (isTightInline) 10.dp else 14.dp,
                                vertical = if (isTightInline) 7.dp else 9.dp,
                            ),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(if (isTightInline) 6.dp else 8.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .background(statusColor, CircleShape),
                            )
                            Text(
                                text = sub.name,
                                style = LiquidTypography.LabelMedium,
                                color = colors.text,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.widthIn(max = if (isTightInline) 96.dp else 140.dp),
                            )
                            Icon(
                                imageVector = Icons.Filled.SwapHoriz,
                                contentDescription = "إدارة الاشتراكات",
                                tint = colors.accentText,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }

                if (clockVisible && !isCompact) {
                    Column(horizontalAlignment = Alignment.End) {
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
        }

        if (showInlineMiddleCard) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(if (isTightInline) 8.dp else 16.dp),
            ) {
                logoBlock()
                Box(
                    modifier = Modifier.weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    WhatsAppContactCard(
                        onClick = handleWhatsAppClick,
                        compact = isTightInline,
                        modifier = Modifier.widthIn(
                            min = if (isTightInline) 168.dp else 206.dp,
                            max = if (isTightInline) 256.dp else 296.dp,
                        ),
                    )
                }
                statusAndClockBlock()
            }
        } else {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    logoBlock()
                    statusAndClockBlock()
                }
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    WhatsAppContactCard(
                        onClick = handleWhatsAppClick,
                        compact = true,
                        modifier = Modifier.widthIn(min = 196.dp, max = 290.dp),
                    )
                }
            }
        }
    }
}

@Composable
internal fun WhatsAppContactCard(
    onClick: () -> Unit,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = AppTheme.colors
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val borderTint = if (isFocused) colors.focus else colors.accent.copy(alpha = 0.72f)

    LiquidGlassSurface(
        modifier = modifier
            .focusable(interactionSource = interactionSource)
            .testTag("home_whatsapp_card"),
        cornerRadius = 14.dp,
        glassAlpha = if (isFocused) 0.64f else 0.46f,
        borderAlpha = if (isFocused) 0.92f else 0.58f,
        highlightAlpha = 0.44f,
        glassColor = colors.panel,
        borderColor = borderTint,
        accentGlowColor = colors.accent,
        isFocused = isFocused,
        onClick = onClick,
        interactionSource = interactionSource,
    ) {
        Column(
            modifier = Modifier.padding(
                horizontal = if (compact) 11.dp else 15.dp,
                vertical = if (compact) 2.dp else 3.dp,
            ),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            Text(
                text = "للاستفسار أو لتفعيل اشتراك IPTV",
                style = LiquidTypography.LabelMedium.copy(
                    fontFamily = CairoFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = if (compact) 9.5.sp else 11.sp,
                    lineHeight = if (compact) 12.sp else 13.5.sp,
                ),
                color = colors.text,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("home_whatsapp_title"),
            )

            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    WhatsAppBrandIcon(
                        modifier = Modifier
                            .size(if (compact) 14.dp else 16.dp)
                            .testTag("home_whatsapp_icon"),
                    )
                    Text(
                        text = WHATSAPP_DISPLAY_NUMBER,
                        style = LiquidTypography.TitleSmall.copy(
                            fontFamily = CairoFontFamily,
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = if (compact) 11.5.sp else 12.5.sp,
                            lineHeight = if (compact) 14.sp else 15.sp,
                            letterSpacing = 0.4.sp,
                        ),
                        color = Color.White,
                        maxLines = 1,
                        modifier = Modifier.testTag("home_whatsapp_number"),
                    )
                }
            }
        }
    }
}

@Composable
private fun WhatsAppBrandIcon(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val cx = w * 0.52f
        val cy = h * 0.48f
        val r = minOf(w, h) * 0.44f

        // Official WhatsApp green bubble with bottom-left speech tail
        drawCircle(
            color = WHATSAPP_GREEN,
            radius = r,
            center = Offset(cx, cy),
        )
        val tailPath = Path().apply {
            moveTo(cx - r * 0.52f, cy + r * 0.62f)
            lineTo(cx - r * 0.96f, cy + r * 0.98f)
            lineTo(cx - r * 0.16f, cy + r * 0.88f)
            close()
        }
        drawPath(path = tailPath, color = WHATSAPP_GREEN)

        // Subtle crisp white inner rim matching official WhatsApp emblem
        drawCircle(
            color = Color.White.copy(alpha = 0.22f),
            radius = r - 0.8.dp.toPx(),
            center = Offset(cx, cy),
            style = Stroke(width = 1.dp.toPx()),
        )

        // Telephone handset silhouette inside the bubble
        val phonePath = Path().apply {
            moveTo(cx - r * 0.34f, cy - r * 0.38f)
            cubicTo(
                cx - r * 0.48f, cy - r * 0.18f,
                cx - r * 0.36f, cy + r * 0.24f,
                cx - r * 0.08f, cy + r * 0.40f,
            )
            cubicTo(
                cx + r * 0.14f, cy + r * 0.52f,
                cx + r * 0.38f, cy + r * 0.48f,
                cx + r * 0.44f, cy + r * 0.30f,
            )
        }
        drawPath(
            path = phonePath,
            color = Color.White,
            style = Stroke(
                width = r * 0.22f,
                cap = StrokeCap.Round,
                join = StrokeJoin.Round,
            ),
        )
        // Earpiece & mouthpiece caps
        drawCircle(
            color = Color.White,
            radius = r * 0.15f,
            center = Offset(cx - r * 0.26f, cy - r * 0.32f),
        )
        drawCircle(
            color = Color.White,
            radius = r * 0.15f,
            center = Offset(cx + r * 0.36f, cy + r * 0.24f),
        )
    }
}

internal fun openWhatsAppChat(
    context: Context,
    url: String = WHATSAPP_SUPPORT_URL,
): Boolean {
    val uri = Uri.parse(url)
    val pm = context.packageManager
    val whatsappPackages = listOf("com.whatsapp", "com.whatsapp.w4b")
    for (pkg in whatsappPackages) {
        val targetedIntent = Intent(Intent.ACTION_VIEW, uri).apply {
            setPackage(pkg)
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        if (targetedIntent.resolveActivity(pm) != null) {
            try {
                context.startActivity(targetedIntent)
                return true
            } catch (_: ActivityNotFoundException) {
            } catch (_: SecurityException) {
            } catch (_: Exception) {
            }
        }
    }

    val browserIntent = Intent(Intent.ACTION_VIEW, uri).apply {
        if (context !is Activity) {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }
    return try {
        context.startActivity(browserIntent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    } catch (_: Exception) {
        false
    }
}

@Composable
private fun HeroPanel(
    featured: FeaturedContent,
    epg: ChannelEpgSummary,
    isCompact: Boolean,
    onWatchClick: () -> Unit,
    onFavoriteClick: () -> Unit,
    modifier: Modifier = Modifier,
    focusRequester: FocusRequester,
) {
    val watchInteraction = remember { MutableInteractionSource() }
    val colors = AppTheme.colors
    val currentProgram = if (featured is FeaturedContent.LiveChannel) epg.current else null

    LiquidGlassSurface(
        modifier = modifier.testTag("hero_panel"),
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
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        HeroLogoBox(featured = featured, size = 76.dp)
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            HeroBadgeRow(featured = featured)
                            Text(
                                text = featured.name,
                                style = LiquidTypography.TitleLarge,
                                color = colors.text,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.testTag("hero_title"),
                            )
                        }
                    }

                    HeroStatusAndEpgSection(
                        featured = featured,
                        currentProgramTitle = currentProgram?.title,
                        currentProgramProgress = currentProgram?.progressFraction(),
                        isCompact = true,
                    )

                    HeroActionButtonsRow(
                        isFavorite = featured.isFavorite,
                        onWatchClick = onWatchClick,
                        onFavoriteClick = onFavoriteClick,
                        watchInteraction = watchInteraction,
                        focusRequester = focusRequester,
                        spacing = 10.dp,
                    )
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
                    // Right zone (Start in RTL): fixed proportional logo container
                    HeroLogoBox(featured = featured, size = 160.dp)

                    // Left zone (End in RTL): top metadata/title/status+EPG + bottom action buttons
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 214.dp),
                        verticalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            HeroBadgeRow(featured = featured)

                            Text(
                                text = featured.name,
                                style = LiquidTypography.DisplayMedium,
                                color = colors.text,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.testTag("hero_title"),
                            )

                            HeroStatusAndEpgSection(
                                featured = featured,
                                currentProgramTitle = currentProgram?.title,
                                currentProgramProgress = currentProgram?.progressFraction(),
                                isCompact = false,
                            )
                        }

                        HeroActionButtonsRow(
                            isFavorite = featured.isFavorite,
                            onWatchClick = onWatchClick,
                            onFavoriteClick = onFavoriteClick,
                            watchInteraction = watchInteraction,
                            focusRequester = focusRequester,
                            spacing = 12.dp,
                            modifier = Modifier.padding(top = 10.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HeroBadgeRow(featured: FeaturedContent) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        when (featured) {
            is FeaturedContent.LiveChannel -> {
                LiveBadge(modifier = Modifier.testTag("hero_media_badge"))
            }
            is FeaturedContent.Movie, is FeaturedContent.Series -> {
                HeroMediaTypePill(
                    label = featured.typeBadgeLabel,
                    modifier = Modifier.testTag("hero_media_badge"),
                )
            }
        }
        featured.categoryName?.takeIf { it.isNotBlank() }?.let { group ->
            HeroCategoryPill(group)
        }
    }
}

@Composable
private fun HeroMediaTypePill(label: String, modifier: Modifier = Modifier) {
    val colors = AppTheme.colors
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(50))
            .background(colors.accent)
            .border(0.8.dp, colors.onAccent.copy(alpha = 0.25f), RoundedCornerShape(50))
            .padding(horizontal = 10.dp, vertical = 3.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = LiquidTypography.LabelSmall,
            color = colors.onAccent,
            maxLines = 1,
        )
    }
}

@Composable
private fun HeroStatusAndEpgSection(
    featured: FeaturedContent,
    currentProgramTitle: String?,
    currentProgramProgress: Float?,
    isCompact: Boolean,
) {
    val colors = AppTheme.colors
    val statusIcon = when (featured) {
        is FeaturedContent.LiveChannel -> Icons.Filled.LiveTv
        is FeaturedContent.Movie -> Icons.Filled.Movie
        is FeaturedContent.Series -> Icons.Filled.Tv
    }
    val statusLabel = when (featured) {
        is FeaturedContent.LiveChannel -> "البث المباشر"
        is FeaturedContent.Movie -> buildList {
            add("فيلم")
            featured.channel.releaseYear?.takeIf { it.isNotBlank() }?.let { add(it) }
            featured.channel.rating?.takeIf { it.isNotBlank() }?.let { add("★ $it") }
        }.joinToString(" • ")
        is FeaturedContent.Series -> buildList {
            add("مسلسل")
            featured.series.releaseDate?.take(4)?.takeIf { it.isNotBlank() }?.let { add(it) }
            featured.series.rating?.takeIf { it.isNotBlank() }?.let { add("★ $it") }
        }.joinToString(" • ")
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = statusIcon,
                contentDescription = null,
                tint = colors.accentText,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = statusLabel,
                style = LiquidTypography.BodySmall,
                color = colors.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (featured is FeaturedContent.LiveChannel && !isCompact) {
                featured.channel.country?.takeIf { it.isNotBlank() }?.let { InfoChip(it) }
                featured.channel.language?.takeIf { it.isNotBlank() }?.let { InfoChip(it) }
            }
        }

        if (featured is FeaturedContent.LiveChannel && !currentProgramTitle.isNullOrBlank()) {
            Text(
                text = currentProgramTitle,
                style = LiquidTypography.BodySmall,
                color = colors.accentText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("hero_epg_program"),
            )
            if (currentProgramProgress != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("hero_epg_progress"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "تقدم البرنامج",
                        style = LiquidTypography.LabelSmall,
                        color = colors.textSecondary,
                        maxLines = 1,
                    )
                    LinearProgressIndicator(
                        progress = { currentProgramProgress.coerceIn(0f, 1f) },
                        color = colors.accent,
                        trackColor = colors.surface.copy(alpha = 0.65f),
                        modifier = Modifier
                            .weight(1f)
                            .height(6.dp)
                            .clip(RoundedCornerShape(50)),
                    )
                }
            }
        } else if (featured is FeaturedContent.Movie && !featured.channel.plot.isNullOrBlank()) {
            Text(
                text = featured.channel.plot,
                style = LiquidTypography.BodySmall,
                color = colors.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        } else if (featured is FeaturedContent.Series && !featured.series.plot.isNullOrBlank()) {
            Text(
                text = featured.series.plot,
                style = LiquidTypography.BodySmall,
                color = colors.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun HeroActionButtonsRow(
    isFavorite: Boolean,
    onWatchClick: () -> Unit,
    onFavoriteClick: () -> Unit,
    watchInteraction: MutableInteractionSource,
    focusRequester: FocusRequester,
    spacing: Dp,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(spacing),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        GlassButton(
            text = "شاهد الآن",
            icon = Icons.Filled.PlayArrow,
            isPrimary = true,
            onClick = onWatchClick,
            interactionSource = watchInteraction,
            modifier = Modifier
                .focusRequester(focusRequester)
                .testTag("hero_watch_button"),
        )
        GlassButton(
            text = if (isFavorite) "في المفضلة" else "إضافة للمفضلة",
            icon = if (isFavorite) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
            isPrimary = false,
            onClick = onFavoriteClick,
            modifier = Modifier.testTag("hero_favorite_button"),
        )
    }
}

@Composable
private fun HeroLogoBox(featured: FeaturedContent, size: Dp) {
    val colors = AppTheme.colors
    val fallbackIcon = when (featured) {
        is FeaturedContent.LiveChannel -> Icons.Filled.LiveTv
        is FeaturedContent.Movie -> Icons.Filled.Movie
        is FeaturedContent.Series -> Icons.Filled.Tv
    }
    Box(
        modifier = Modifier.testTag("hero_logo_box"),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(size + 24.dp)
                .background(
                    Brush.radialGradient(
                        listOf(colors.accent.copy(alpha = 0.28f), Color.Transparent)
                    ),
                    CircleShape,
                ),
        )
        Box(
            modifier = Modifier
                .size(size)
                .background(
                    Brush.radialGradient(
                        listOf(
                            colors.accent.copy(alpha = 0.18f),
                            colors.surface.copy(alpha = 0.85f),
                        )
                    ),
                    RoundedCornerShape(22.dp),
                )
                .border(1.dp, colors.border.copy(alpha = 0.7f), RoundedCornerShape(22.dp))
                .padding(10.dp),
            contentAlignment = Alignment.Center,
        ) {
            val imageUrl = featured.imageUrl
            if (!imageUrl.isNullOrBlank()) {
                AsyncImage(
                    model = imageUrl,
                    contentDescription = featured.name,
                    modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(14.dp)),
                    contentScale = ContentScale.Fit,
                )
            } else {
                Icon(
                    imageVector = fallbackIcon,
                    contentDescription = null,
                    tint = colors.accentText.copy(alpha = 0.6f),
                    modifier = Modifier.size(size * 0.44f),
                )
            }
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
    val scaleState = animateFloatAsState(if (isFocused) 1.05f else 1f, label = "btn_scale")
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
                        Brush.verticalGradient(
                            listOf(
                                colors.accent.copy(alpha = if (isFocused) 0.22f else 0.10f),
                                colors.surface.copy(alpha = 0.85f),
                            )
                        ),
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

    val catColors = getCategoryCardColors(category.name)

    Box(
        modifier = Modifier
            .width(150.dp)
            .height(90.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(colors.card.copy(alpha = if (colors.isLight) 0.94f else 0.78f))
            .background(
                Brush.linearGradient(
                    listOf(
                        catColors.first.copy(alpha = if (isFocused) 0.36f else 0.18f),
                        catColors.second.copy(alpha = if (isFocused) 0.28f else 0.12f),
                    )
                )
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
                Text("الحسابات", color = colors.text)
            }
            TextButton(onClick = onRetry) {
                Text("إعادة المحاولة", color = colors.accentText)
            }
        }
    }
}
