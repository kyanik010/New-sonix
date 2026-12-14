package com.liquidtv.app.ui.screens.login

import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Label
import androidx.compose.material.icons.automirrored.filled.PlaylistPlay
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.navigation.compose.hiltViewModel
import com.liquidtv.app.R
import com.liquidtv.app.data.sonix.SonixAssignedServer
import com.liquidtv.app.domain.model.Subscription
import com.liquidtv.app.domain.model.SubscriptionOrigin
import com.liquidtv.app.ui.components.AppBackground
import com.liquidtv.app.ui.components.LiquidGlassSurface
import com.liquidtv.app.ui.components.PlaylistBadgeChip
import com.liquidtv.app.ui.components.PlaylistSubscriptionCard
import com.liquidtv.app.ui.theme.AppTheme
import com.liquidtv.app.ui.theme.LiquidTypography
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

private enum class LoginDialogTrigger {
    CUSTOM_SERVERS,
    MANUAL_URL,
    PLAYLIST_EDIT,
}

/**
 * Login & Subscription Setup screen:
 * 1. Centered brand identity: prominent SONIX logo + "SONIX IPTV"
 * 2. Centered "WELCOME TO SONIX" directly below the brand group
 * 3. Three independent adjacent horizontal cards (responsive stack on narrow portrait phones):
 *    - Card 1: السيرفرات المخصصة -> «اختيار سيرفر» (opens standalone ServerCatalogDialog)
 *    - Card 2: الإضافة اليدوية -> «إضافة اشتراك» (opens standalone Manual URL Login Dialog)
 *    - Card 3: اشتراكاتي -> Saved playlists with Activate / Sync / Edit / Delete
 * 4. Standalone Device ID bar below the cards with Copy button
 */
@Composable
fun LoginScreen(
    editingSubscriptionId: String? = null,
    allowBack: Boolean = false,
    viewModel: LoginViewModel = hiltViewModel(),
    onLoginSuccess: () -> Unit,
    onBack: () -> Unit = {},
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val selectorToggleRequester = remember { FocusRequester() }
    val manualAddRequester = remember { FocusRequester() }
    val playlistsSectionRequester = remember { FocusRequester() }
    val primaryInputRequester = remember { FocusRequester() }
    val scrollState = rememberScrollState()
    val clipboardManager = LocalClipboardManager.current
    var pendingDelete by remember { mutableStateOf<Subscription?>(null) }
    var hasNavigatedOnSuccess by remember { mutableStateOf(false) }
    var wasOverlayOpen by remember { mutableStateOf(false) }
    var savedScrollBeforeOverlay by remember { mutableIntStateOf(0) }
    var lastTrigger by remember { mutableStateOf(LoginDialogTrigger.CUSTOM_SERVERS) }

    val sonix = state.sonixState
    val isPanelLockedEdit = state.editingOrigin == SubscriptionOrigin.PANEL_SERVER
    val catalogServers = remember(sonix.hasLoadedCatalog, sonix.availableServers, sonix.assignedServers) {
        if (sonix.hasLoadedCatalog) {
            sonix.availableServers
        } else {
            sonix.availableServers.ifEmpty { sonix.assignedServers }
        }
    }
    val lockedFallbackServer = remember(isPanelLockedEdit, catalogServers, state.selectedPanelServerId, state.selectedPanelServerName) {
        val selId = state.selectedPanelServerId
        if (isPanelLockedEdit && !selId.isNullOrBlank() && catalogServers.none { it.id == selId }) {
            SonixAssignedServer(
                id = selId,
                name = state.selectedPanelServerName?.takeIf { it.isNotBlank() } ?: "سيرفر مخصص",
            )
        } else {
            null
        }
    }
    val displayServers = remember(catalogServers, lockedFallbackServer) {
        if (lockedFallbackServer != null) catalogServers + lockedFallbackServer else catalogServers
    }
    val showNormalUrlOption = !isPanelLockedEdit
    val showPanelServersOption = false

    val isNormalUrlOpen = !isPanelLockedEdit &&
        state.isServerFormDialogOpen &&
        state.isNormalUrlSelected
    val activePanelServer = remember(
        state.isServerFormDialogOpen,
        isNormalUrlOpen,
        state.serverMode,
        state.selectedPanelServerId,
        displayServers,
    ) {
        if (state.isServerFormDialogOpen &&
            !isNormalUrlOpen &&
            state.serverMode == SubscriptionOrigin.PANEL_SERVER &&
            !state.selectedPanelServerId.isNullOrBlank()
        ) {
            displayServers.firstOrNull { it.id == state.selectedPanelServerId }
        } else {
            null
        }
    }
    val isFormDialogVisible = isNormalUrlOpen || activePanelServer != null

    LaunchedEffect(editingSubscriptionId) {
        viewModel.loadForEdit(editingSubscriptionId)
    }

    LaunchedEffect(state.isSuccess) {
        if (state.isSuccess && !hasNavigatedOnSuccess) {
            hasNavigatedOnSuccess = true
            onLoginSuccess()
        } else if (!state.isSuccess) {
            hasNavigatedOnSuccess = false
        }
    }

    // Snapshot scroll position before overlay opens and restore D-pad focus cleanly on close
    // without letting BringIntoView relocate or shift the main screen container.
    LaunchedEffect(state.isServerSelectorExpanded, isFormDialogVisible) {
        val currentlyOpen = state.isServerSelectorExpanded || isFormDialogVisible
        if (!wasOverlayOpen && currentlyOpen) {
            savedScrollBeforeOverlay = scrollState.value
        } else if (wasOverlayOpen && !currentlyOpen) {
            val target = when (lastTrigger) {
                LoginDialogTrigger.MANUAL_URL -> manualAddRequester
                LoginDialogTrigger.CUSTOM_SERVERS -> selectorToggleRequester
                LoginDialogTrigger.PLAYLIST_EDIT -> playlistsSectionRequester
            }
            runCatching { target.requestFocus() }
            withFrameNanos { }
            if (scrollState.value != savedScrollBeforeOverlay) {
                scrollState.scrollTo(savedScrollBeforeOverlay)
            }
        }
        wasOverlayOpen = currentlyOpen
    }

    BackHandler(enabled = !state.isConnecting && (isFormDialogVisible || state.isServerSelectorExpanded || allowBack)) {
        when {
            isFormDialogVisible -> viewModel.dismissServerFormDialog()
            state.isServerSelectorExpanded -> viewModel.collapseServerSelector()
            allowBack -> onBack()
        }
    }

    AppBackground(modifier = Modifier.fillMaxSize()) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                // Exclude IME insets so soft keyboard opening inside dialogs never shifts the main screen layout.
                .windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout)),
        ) {
            val viewportWidth = maxWidth
            val viewportHeight = maxHeight
            val isCompactHeight = viewportHeight < 480.dp
            val isCompactWidth = viewportWidth < 520.dp
            val isLargeScreen = viewportWidth >= 1400.dp && viewportHeight >= 800.dp
            val useHorizontalThreeCards = viewportWidth >= 600.dp
            val isCompactCards = viewportWidth < 760.dp || isCompactHeight
            val maxContainerWidth = when {
                viewportWidth < 680.dp -> viewportWidth
                viewportWidth < 1100.dp -> minOf(viewportWidth * 0.96f, 980.dp)
                else -> minOf(viewportWidth * 0.90f, 1140.dp)
            }
            val fieldInputHeight = when {
                isCompactHeight -> 36.dp
                isCompactWidth -> 38.dp
                else -> 42.dp
            }
            val cardsGap = when {
                isCompactWidth -> 8.dp
                viewportWidth < 900.dp -> 10.dp
                else -> 14.dp
            }
            val outerHorizontalPadding = if (isCompactWidth) 10.dp else 20.dp
            val outerVerticalPadding = if (isCompactHeight) 8.dp else 14.dp
            val sectionSpacing = if (isCompactHeight) 8.dp else 14.dp
            val stackDeviceIdVertically = viewportWidth < 340.dp
            val playlistsMaxListHeight = when {
                isCompactHeight -> 150.dp
                viewportHeight < 760.dp -> 210.dp
                else -> 260.dp
            }

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(scrollState)
                    .padding(horizontal = outerHorizontalPadding, vertical = outerVerticalPadding),
                contentAlignment = Alignment.Center,
            ) {
                val colors = AppTheme.colors
                Column(
                    modifier = Modifier
                        .widthIn(max = maxContainerWidth)
                        .fillMaxWidth()
                        .testTag("login_card"),
                    verticalArrangement = Arrangement.spacedBy(sectionSpacing),
                ) {
                    // 1 & 2. Centered brand header (Logo + SONIX IPTV) + centered WELCOME TO SONIX directly underneath
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(if (isCompactHeight) 4.dp else 6.dp),
                    ) {
                        LoginTopBar(
                            allowBack = allowBack,
                            isConnecting = state.isConnecting,
                            isCompactWidth = isCompactWidth,
                            isCompactHeight = isCompactHeight,
                            isLargeScreen = isLargeScreen,
                            onBack = onBack,
                        )

                        LoginWelcomeSection(
                            isCompactHeight = isCompactHeight,
                            isCompactWidth = isCompactWidth,
                            isLargeScreen = isLargeScreen,
                        )
                    }

                    if (!isFormDialogVisible && !state.isServerSelectorExpanded && !state.errorMessage.isNullOrBlank()) {
                        LoginErrorBanner(message = state.errorMessage.orEmpty())
                    }

                    // 3. Three independent adjacent cards
                    if (useHorizontalThreeCards) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(IntrinsicSize.Min)
                                .testTag("login_three_cards_row"),
                            horizontalArrangement = Arrangement.spacedBy(cardsGap),
                            verticalAlignment = Alignment.Top,
                        ) {
                            CustomServersMainCard(
                                state = state,
                                serversCount = displayServers.size,
                                enabled = showPanelServersOption && !state.isConnecting,
                                selectedSummary = if (activePanelServer != null) activePanelServer.name else null,
                                isCompactHeight = isCompactHeight,
                                isCompactCards = isCompactCards,
                                buttonFocusRequester = selectorToggleRequester,
                                onOpenServerCatalog = {
                                    lastTrigger = LoginDialogTrigger.CUSTOM_SERVERS
                                    viewModel.toggleServerSelector()
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight(),
                            )

                            ManualAdditionMainCard(
                                enabled = showNormalUrlOption && !state.isConnecting,
                                policyBlocked = !showNormalUrlOption && !isPanelLockedEdit,
                                isCompactHeight = isCompactHeight,
                                isCompactCards = isCompactCards,
                                buttonFocusRequester = manualAddRequester,
                                onOpenManualDialog = {
                                    lastTrigger = LoginDialogTrigger.MANUAL_URL
                                    viewModel.toggleNormalUrlSection()
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight(),
                            )

                            PlaylistsSection(
                                state = state,
                                isCompactHeight = isCompactHeight,
                                isCompactCards = isCompactCards,
                                maxListHeight = playlistsMaxListHeight,
                                viewModel = viewModel,
                                focusRequester = playlistsSectionRequester,
                                onBeforeEdit = { lastTrigger = LoginDialogTrigger.PLAYLIST_EDIT },
                                onRequestDelete = { pendingDelete = it },
                                modifier = Modifier
                                    .weight(1.15f)
                                    .fillMaxHeight(),
                            )
                        }
                    } else {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("login_three_cards_row"),
                            verticalArrangement = Arrangement.spacedBy(cardsGap),
                        ) {
                            CustomServersMainCard(
                                state = state,
                                serversCount = displayServers.size,
                                enabled = showPanelServersOption && !state.isConnecting,
                                selectedSummary = if (activePanelServer != null) activePanelServer.name else null,
                                isCompactHeight = isCompactHeight,
                                isCompactCards = isCompactCards,
                                buttonFocusRequester = selectorToggleRequester,
                                onOpenServerCatalog = {
                                    lastTrigger = LoginDialogTrigger.CUSTOM_SERVERS
                                    viewModel.toggleServerSelector()
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )

                            ManualAdditionMainCard(
                                enabled = showNormalUrlOption && !state.isConnecting,
                                policyBlocked = !showNormalUrlOption && !isPanelLockedEdit,
                                isCompactHeight = isCompactHeight,
                                isCompactCards = isCompactCards,
                                buttonFocusRequester = manualAddRequester,
                                onOpenManualDialog = {
                                    lastTrigger = LoginDialogTrigger.MANUAL_URL
                                    viewModel.toggleNormalUrlSection()
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )

                            PlaylistsSection(
                                state = state,
                                isCompactHeight = isCompactHeight,
                                isCompactCards = isCompactCards,
                                maxListHeight = playlistsMaxListHeight,
                                viewModel = viewModel,
                                focusRequester = playlistsSectionRequester,
                                onBeforeEdit = { lastTrigger = LoginDialogTrigger.PLAYLIST_EDIT },
                                onRequestDelete = { pendingDelete = it },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }

                    // Feedback banner for playlist actions and Device ID copy
                    state.playlistMessage?.let { msg ->
                        LiquidGlassSurface(
                            modifier = Modifier.testTag("playlist_feedback_banner"),
                            cornerRadius = 12.dp,
                            glassAlpha = 0.22f,
                            borderAlpha = 0.45f,
                            glassColor = colors.success,
                            borderColor = colors.success,
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = msg,
                                    style = LiquidTypography.LabelSmall,
                                    color = colors.text,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(onClick = viewModel::clearError) {
                                    Text("إغلاق", style = LiquidTypography.LabelSmall, color = colors.accentText)
                                }
                            }
                        }
                    }
                }
            }

            if (state.isServerSelectorExpanded) {
                ServerCatalogDialog(
                    state = state,
                    displayServers = displayServers,
                    isPanelLockedEdit = isPanelLockedEdit,
                    isCompactHeight = isCompactHeight,
                    isCompactCards = isCompactCards,
                    viewModel = viewModel,
                )
            }

            if (isFormDialogVisible) {
                ServerLoginFormDialog(
                    state = state,
                    isNormalUrlOpen = isNormalUrlOpen,
                    activePanelServer = activePanelServer,
                    isPanelLockedEdit = isPanelLockedEdit,
                    fieldInputHeight = fieldInputHeight,
                    isCompactHeight = isCompactHeight,
                    isCompactCards = isCompactCards,
                    primaryInputRequester = primaryInputRequester,
                    viewModel = viewModel,
                )
            }

            pendingDelete?.let { sub ->
                AlertDialog(
                    onDismissRequest = { pendingDelete = null },
                    title = { Text("حذف قائمة التشغيل", color = AppTheme.colors.text) },
                    text = {
                        Text(
                            "هل تريد حذف \"${sub.name}\" وجميع قنواته وتصنيفاته ومفضلته ودليل البرامج المخزن؟",
                            color = AppTheme.colors.textSecondary,
                        )
                    },
                    confirmButton = {
                        TextButton(
                            onClick = {
                                viewModel.deletePlaylist(sub.id)
                                pendingDelete = null
                            },
                        ) {
                            Text("حذف", color = AppTheme.colors.danger)
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { pendingDelete = null }) {
                            Text("إلغاء", color = AppTheme.colors.accentText)
                        }
                    },
                    containerColor = AppTheme.colors.panel,
                )
            }
        }
    }
}

@Composable
private fun SonixEmblemLogo(
    height: Dp,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val emblemBitmap = remember(context) {
        runCatching {
            ImageBitmap.imageResource(context.resources, R.drawable.ic_launcher_foreground)
        }.getOrNull()
    }
    // Crop the pure Hexagon + Waves emblem from the official transparent adaptive foreground asset
    // (1024x1024) above the stacked text gap (y = 622..662), keeping exact proportions without repeating text.
    val emblemAspectRatio = 520f / 440f

    Canvas(
        modifier = modifier
            .height(height)
            .aspectRatio(emblemAspectRatio)
            .semantics { contentDescription = "شعار SONIX" },
    ) {
        val bmp = emblemBitmap ?: return@Canvas
        val scaleX = bmp.width / 1024f
        val scaleY = bmp.height / 1024f
        val srcOffset = IntOffset(
            x = (248f * scaleX).roundToInt().coerceIn(0, bmp.width - 1),
            y = (184f * scaleY).roundToInt().coerceIn(0, bmp.height - 1),
        )
        val srcSize = IntSize(
            width = (520f * scaleX).roundToInt().coerceIn(1, bmp.width - srcOffset.x),
            height = (440f * scaleY).roundToInt().coerceIn(1, bmp.height - srcOffset.y),
        )
        drawImage(
            image = bmp,
            srcOffset = srcOffset,
            srcSize = srcSize,
            dstOffset = IntOffset.Zero,
            dstSize = IntSize(
                width = size.width.roundToInt().coerceAtLeast(1),
                height = size.height.roundToInt().coerceAtLeast(1),
            ),
        )
    }
}

@Composable
private fun LoginTopBar(
    allowBack: Boolean,
    isConnecting: Boolean,
    isCompactWidth: Boolean,
    isCompactHeight: Boolean,
    isLargeScreen: Boolean,
    onBack: () -> Unit,
) {
    val colors = AppTheme.colors
    val logoHeight = when {
        isCompactHeight -> 46.dp
        isCompactWidth -> 50.dp
        isLargeScreen -> 72.dp
        else -> 62.dp
    }
    val brandTextSize = when {
        isCompactHeight -> 22.sp
        isCompactWidth -> 23.sp
        isLargeScreen -> 30.sp
        else -> 28.sp
    }
    val brandGap = when {
        isCompactHeight || isCompactWidth -> 10.dp
        else -> 14.dp
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("login_top_bar"),
    ) {
        if (allowBack) {
            IconButton(
                onClick = { if (!isConnecting) onBack() },
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(colors.surface.copy(alpha = 0.82f))
                    .border(1.dp, colors.border.copy(alpha = 0.55f), CircleShape)
                    .testTag("login_back_button"),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "رجوع",
                    tint = colors.text,
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        // Keep Logo + "SONIX IPTV" strictly centered at the horizontal middle of the screen.
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(brandGap),
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = if (allowBack) 52.dp else 0.dp)
                    .testTag("login_brand_group"),
            ) {
                SonixEmblemLogo(
                    height = logoHeight,
                    modifier = Modifier.testTag("login_brand_logo"),
                )
                Text(
                    text = "SONIX IPTV",
                    style = LiquidTypography.HeadlineMedium.copy(
                        fontSize = brandTextSize,
                        lineHeight = (brandTextSize.value + 4f).sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 1.sp,
                        brush = Brush.linearGradient(
                            listOf(colors.text, colors.accentText),
                        ),
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("login_brand_title"),
                )
            }
        }
    }
}

@Composable
private fun LoginWelcomeSection(
    isCompactHeight: Boolean,
    isCompactWidth: Boolean,
    isLargeScreen: Boolean,
) {
    val colors = AppTheme.colors
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp)
            .testTag("login_welcome_section"),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "WELCOME TO SONIX",
            style = LiquidTypography.LabelMedium.copy(
                fontSize = when {
                    isCompactHeight -> 11.5.sp
                    isCompactWidth -> 12.sp
                    isLargeScreen -> 13.5.sp
                    else -> 13.sp
                },
                fontWeight = FontWeight.Bold,
                letterSpacing = 2.6.sp,
            ),
            color = colors.accentText,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.testTag("login_welcome_text"),
        )
    }
}

@Composable
private fun CustomServersMainCard(
    state: LoginUiState,
    serversCount: Int,
    enabled: Boolean,
    selectedSummary: String?,
    isCompactHeight: Boolean,
    isCompactCards: Boolean,
    buttonFocusRequester: FocusRequester,
    onOpenServerCatalog: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = AppTheme.colors
    val sonix = state.sonixState
    val statusText = when {
        sonix.isBlockedOrRevoked -> "الجهاز موقوف حالياً"
        sonix.isPanelExpired -> "انتهت صلاحية الجهاز"
        !sonix.settings.allowPanelServers && state.editingOrigin != SubscriptionOrigin.PANEL_SERVER -> "معطّل من لوحة التحكم"
        !selectedSummary.isNullOrBlank() -> "المحدد: $selectedSummary"
        sonix.isCatalogLoading && serversCount == 0 -> "جارٍ تحميل السيرفرات..."
        serversCount > 0 -> "$serversCount سيرفر متاح من لوحة التحكم"
        else -> "تصفّح السيرفرات المتاحة من لوحة التحكم"
    }

    LiquidGlassSurface(
        modifier = modifier
            .fillMaxWidth()
            .focusProperties {
                canFocus = false
            }
            .testTag("custom_servers_card"),
        cornerRadius = 18.dp,
        glassColor = colors.panel,
        glassAlpha = 0.54f,
        borderColor = colors.border,
        borderAlpha = 0.45f,
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(
                        horizontal = if (isCompactCards) 10.dp else 14.dp,
                        vertical = if (isCompactHeight) 10.dp else 14.dp,
                    ),
                verticalArrangement = Arrangement.spacedBy(if (isCompactHeight) 6.dp else 8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(if (isCompactCards) 32.dp else 36.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(colors.accent.copy(alpha = 0.16f))
                            .border(1.dp, colors.accent.copy(alpha = 0.42f), RoundedCornerShape(10.dp)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Dns,
                            contentDescription = null,
                            tint = colors.accentText,
                            modifier = Modifier.size(if (isCompactCards) 16.dp else 18.dp),
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "السيرفرات المخصصة",
                            style = (if (isCompactCards) LiquidTypography.LabelLarge else LiquidTypography.TitleSmall)
                                .copy(fontWeight = FontWeight.Bold),
                            color = colors.text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = statusText,
                            style = LiquidTypography.LabelSmall,
                            color = colors.accentText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                Text(
                    text = "اختر سيرفراً مخصصاً من قائمة لوحة التحكم وسجّل الدخول باسم المستخدم وكلمة المرور.",
                    style = if (isCompactCards) LiquidTypography.LabelSmall else LiquidTypography.BodySmall,
                    color = colors.textSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )

                Spacer(modifier = Modifier.weight(1f, fill = false))

                CardActionButton(
                    text = "اختيار سيرفر",
                    icon = Icons.Filled.Tune,
                    isPrimary = true,
                    enabled = false,
                    isCompactCards = isCompactCards,
                    focusRequester = buttonFocusRequester,
                    onClick = {},
                    modifier = Modifier.testTag("server_selector_toggle"),
                )
            }

            // Premium lock overlay preserving original card bounds and layout
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .clip(RoundedCornerShape(18.dp))
                    .background(Color.Black.copy(alpha = 0.80f))
                    .focusProperties { canFocus = false }
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                awaitPointerEvent()
                            }
                        }
                    }
                    .padding(12.dp)
                    .testTag("custom_servers_premium_lock"),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.12f))
                            .border(1.dp, Color.White.copy(alpha = 0.28f), CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Lock,
                            contentDescription = com.liquidtv.app.domain.model.TrialConstants.PREMIUM_CUSTOM_SERVERS_LOCK_MESSAGE,
                            tint = Color.White,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    Text(
                        text = com.liquidtv.app.domain.model.TrialConstants.PREMIUM_CUSTOM_SERVERS_LOCK_MESSAGE,
                        style = (if (isCompactCards) LiquidTypography.LabelLarge else LiquidTypography.TitleSmall)
                            .copy(fontWeight = FontWeight.Bold),
                        color = Color.White,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
}

@Composable
private fun ManualAdditionMainCard(
    enabled: Boolean,
    policyBlocked: Boolean,
    isCompactHeight: Boolean,
    isCompactCards: Boolean,
    buttonFocusRequester: FocusRequester,
    onOpenManualDialog: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = AppTheme.colors
    LiquidGlassSurface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("manual_url_card"),
        cornerRadius = 18.dp,
        glassColor = colors.panel,
        glassAlpha = 0.54f,
        borderColor = colors.border,
        borderAlpha = 0.45f,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    horizontal = if (isCompactCards) 10.dp else 14.dp,
                    vertical = if (isCompactHeight) 10.dp else 14.dp,
                ),
            verticalArrangement = Arrangement.spacedBy(if (isCompactHeight) 6.dp else 8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(if (isCompactCards) 32.dp else 36.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(colors.accentSecondary.copy(alpha = 0.16f))
                        .border(1.dp, colors.accentSecondary.copy(alpha = 0.42f), RoundedCornerShape(10.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Filled.Language,
                        contentDescription = null,
                        tint = colors.accentText,
                        modifier = Modifier.size(if (isCompactCards) 16.dp else 18.dp),
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "الإضافة اليدوية",
                        style = (if (isCompactCards) LiquidTypography.LabelLarge else LiquidTypography.TitleSmall)
                            .copy(fontWeight = FontWeight.Bold),
                        color = colors.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = if (policyBlocked) "غير متاح وفق سياسة اللوحة" else "إدخال بيانات الاشتراك يدوياً",
                        style = LiquidTypography.LabelSmall,
                        color = if (policyBlocked) colors.muted else colors.accentText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Text(
                text = "أضف اشتراكك يدوياً بإدخال اسم القائمة واسم المستخدم وكلمة المرور ورابط الخادم.",
                style = if (isCompactCards) LiquidTypography.LabelSmall else LiquidTypography.BodySmall,
                color = colors.textSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )

            Spacer(modifier = Modifier.weight(1f, fill = false))

            CardActionButton(
                text = "إضافة اشتراك",
                icon = Icons.Filled.AddCircleOutline,
                isPrimary = false,
                enabled = enabled,
                isCompactCards = isCompactCards,
                focusRequester = buttonFocusRequester,
                onClick = onOpenManualDialog,
                modifier = Modifier.testTag("tab_normal_url"),
            )
        }
    }
}

@Composable
private fun CardActionButton(
    text: String,
    icon: ImageVector,
    isPrimary: Boolean,
    enabled: Boolean,
    isCompactCards: Boolean,
    focusRequester: FocusRequester,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = AppTheme.colors
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val bgColor = when {
        !enabled -> colors.surface.copy(alpha = 0.45f)
        isPrimary -> colors.accent
        isFocused -> colors.selected
        else -> colors.surface.copy(alpha = 0.85f)
    }
    val contentColor = when {
        !enabled -> colors.muted
        isPrimary -> colors.onAccent
        else -> colors.text
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(44.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(bgColor)
            .border(
                width = if (isFocused) 2.dp else 1.dp,
                color = when {
                    isFocused -> colors.focus
                    isPrimary && enabled -> colors.accent
                    else -> colors.border.copy(alpha = 0.55f)
                },
                shape = RoundedCornerShape(12.dp),
            )
            .focusRequester(focusRequester)
            .focusProperties { canFocus = enabled }
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                onClick = onClick,
            )
            .then(
                if (enabled) Modifier.focusable(interactionSource = interactionSource) else Modifier,
            )
            .padding(horizontal = if (isCompactCards) 10.dp else 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (isPrimary || !enabled) contentColor else colors.accentText,
            modifier = Modifier.size(if (isCompactCards) 16.dp else 18.dp),
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = text,
            style = (if (isCompactCards) LiquidTypography.LabelLarge else LiquidTypography.TitleSmall)
                .copy(fontWeight = FontWeight.Bold),
            color = contentColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ServerCatalogDialog(
    state: LoginUiState,
    displayServers: List<SonixAssignedServer>,
    isPanelLockedEdit: Boolean,
    isCompactHeight: Boolean,
    isCompactCards: Boolean,
    viewModel: LoginViewModel,
) {
    val colors = AppTheme.colors
    val sonix = state.sonixState
    val isRefreshing = sonix.isSyncing || sonix.isCatalogLoading
    val firstOptionRequester = remember { FocusRequester() }
    val closeFooterRequester = remember { FocusRequester() }
    val dialogScroll = rememberScrollState()

    LaunchedEffect(displayServers.firstOrNull()?.id, sonix.isBlockedOrRevoked, sonix.isPanelExpired) {
        if (!sonix.isBlockedOrRevoked && !sonix.isPanelExpired && displayServers.isNotEmpty()) {
            runCatching { firstOptionRequester.requestFocus() }
        } else {
            runCatching { closeFooterRequester.requestFocus() }
        }
    }

    Dialog(
        onDismissRequest = {
            if (!state.isConnecting) {
                viewModel.collapseServerSelector()
            }
        },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = !state.isConnecting,
            dismissOnClickOutside = !state.isConnecting,
        ),
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.62f))
                .pointerInput(state.isConnecting) {
                    detectTapGestures {
                        if (!state.isConnecting) {
                            viewModel.collapseServerSelector()
                        }
                    }
                }
                .padding(horizontal = 14.dp, vertical = 14.dp),
            contentAlignment = Alignment.Center,
        ) {
            val dialogMaxWidth = if (maxWidth < 520.dp) {
                minOf(maxWidth, 430.dp)
            } else {
                minOf(maxWidth * 0.62f, 520.dp)
            }
            val dialogMaxHeight = (maxHeight - 12.dp).coerceAtLeast(220.dp).coerceAtMost(540.dp)

            LiquidGlassSurface(
                modifier = Modifier
                    .widthIn(max = dialogMaxWidth)
                    .fillMaxWidth()
                    .heightIn(max = dialogMaxHeight)
                    .pointerInput(Unit) {
                        detectTapGestures { /* Consume taps inside the dialog card */ }
                    }
                    .testTag("server_selector_list"),
                cornerRadius = 20.dp,
                glassColor = colors.panel,
                glassAlpha = 0.96f,
                borderColor = colors.accent,
                borderAlpha = 0.68f,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            horizontal = if (isCompactCards) 12.dp else 18.dp,
                            vertical = if (isCompactHeight) 12.dp else 16.dp,
                        ),
                    verticalArrangement = Arrangement.spacedBy(if (isCompactHeight) 8.dp else 10.dp),
                ) {
                    // Header
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Dns,
                            contentDescription = null,
                            tint = colors.accentText,
                            modifier = Modifier.size(20.dp),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "اختيار السيرفر",
                                style = LiquidTypography.TitleSmall.copy(fontWeight = FontWeight.Bold),
                                color = colors.text,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "اختر السيرفر المطلوب للمتابعة إلى تسجيل الدخول",
                                style = LiquidTypography.LabelSmall,
                                color = colors.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        val refreshInteraction = remember { MutableInteractionSource() }
                        val refreshFocused by refreshInteraction.collectIsFocusedAsState()
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier
                                .heightIn(min = 38.dp)
                                .clip(RoundedCornerShape(50))
                                .background(if (refreshFocused) colors.selected else colors.surface.copy(alpha = 0.80f))
                                .border(
                                    width = if (refreshFocused) 2.dp else 1.dp,
                                    color = if (refreshFocused) colors.focus else colors.border.copy(alpha = 0.55f),
                                    shape = RoundedCornerShape(50),
                                )
                                .clickable(
                                    interactionSource = refreshInteraction,
                                    indication = null,
                                    enabled = !isRefreshing && !state.isConnecting,
                                    onClick = viewModel::refreshPanelServers,
                                )
                                .focusable(interactionSource = refreshInteraction)
                                .padding(horizontal = 10.dp, vertical = 6.dp)
                                .testTag("refresh_panel_servers_button"),
                        ) {
                            if (isRefreshing) {
                                CircularProgressIndicator(
                                    color = colors.accent,
                                    strokeWidth = 2.dp,
                                    modifier = Modifier.size(13.dp),
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Filled.Refresh,
                                    contentDescription = "تحديث السيرفرات",
                                    tint = colors.accentText,
                                    modifier = Modifier.size(14.dp),
                                )
                            }
                            Text(
                                text = if (isRefreshing) "تحديث..." else "تحديث",
                                style = LiquidTypography.LabelSmall,
                                color = colors.text,
                                maxLines = 1,
                            )
                        }

                        OverlayCloseIconButton(
                            contentDescription = "إغلاق نافذة السيرفرات",
                            testTag = "close_server_selector_button",
                            enabled = !state.isConnecting,
                            onClick = viewModel::collapseServerSelector,
                        )
                    }

                    // Server list & states
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false)
                            .verticalScroll(dialogScroll)
                            .testTag("panel_servers_container"),
                        verticalArrangement = Arrangement.spacedBy(if (isCompactCards) 6.dp else 8.dp),
                    ) {
                        when {
                            sonix.isBlockedOrRevoked -> {
                                LiquidGlassSurface(
                                    cornerRadius = 12.dp,
                                    glassColor = colors.danger,
                                    glassAlpha = 0.22f,
                                    borderColor = colors.danger,
                                    modifier = Modifier.testTag("panel_servers_blocked"),
                                ) {
                                    Text(
                                        text = "تم إيقاف هذا الجهاز حالياً. لا يمكن استخدام السيرفرات المخصصة.",
                                        style = LiquidTypography.BodySmall,
                                        color = colors.text,
                                        modifier = Modifier.padding(12.dp),
                                    )
                                }
                            }

                            sonix.isPanelExpired -> {
                                LiquidGlassSurface(
                                    cornerRadius = 12.dp,
                                    glassColor = colors.warning,
                                    glassAlpha = 0.22f,
                                    borderColor = colors.warning,
                                    modifier = Modifier.testTag("panel_servers_expired"),
                                ) {
                                    Text(
                                        text = "انتهت صلاحية اشتراك الجهاز (${sonix.deviceCode ?: ""}). يمكنك استخدام الإضافة اليدوية.",
                                        style = LiquidTypography.BodySmall,
                                        color = colors.text,
                                        modifier = Modifier.padding(12.dp),
                                    )
                                }
                            }

                            sonix.isCatalogLoading && displayServers.isEmpty() -> {
                                LiquidGlassSurface(
                                    cornerRadius = 12.dp,
                                    glassColor = colors.surface,
                                    glassAlpha = 0.68f,
                                    borderColor = colors.border,
                                    modifier = Modifier.testTag("panel_servers_loading"),
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        CircularProgressIndicator(
                                            color = colors.accent,
                                            strokeWidth = 2.dp,
                                            modifier = Modifier.size(18.dp),
                                        )
                                        Text(
                                            text = "جارٍ تحميل السيرفرات المتاحة...",
                                            style = LiquidTypography.BodySmall,
                                            color = colors.textSecondary,
                                        )
                                    }
                                }
                            }

                            !sonix.catalogError.isNullOrBlank() -> {
                                LiquidGlassSurface(
                                    cornerRadius = 12.dp,
                                    glassColor = colors.warning,
                                    glassAlpha = 0.20f,
                                    borderColor = colors.warning,
                                    modifier = Modifier.testTag("panel_servers_error"),
                                ) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(12.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text(
                                            text = sonix.catalogError,
                                            style = LiquidTypography.BodySmall,
                                            color = colors.text,
                                        )
                                        Text(
                                            text = "يمكنك إعادة التحديث أو الرجوع لاستخدام الإضافة اليدوية.",
                                            style = LiquidTypography.LabelSmall,
                                            color = colors.textSecondary,
                                        )
                                    }
                                }
                            }

                            displayServers.isEmpty() -> {
                                LiquidGlassSurface(
                                    cornerRadius = 12.dp,
                                    glassColor = colors.surface,
                                    glassAlpha = 0.65f,
                                    borderColor = colors.border,
                                    modifier = Modifier.testTag("panel_servers_empty"),
                                ) {
                                    Text(
                                        text = "لا توجد سيرفرات متاحة لهذا الجهاز حالياً (${sonix.deviceCode ?: "—"}).",
                                        style = LiquidTypography.BodySmall,
                                        color = colors.textSecondary,
                                        modifier = Modifier.padding(12.dp),
                                    )
                                }
                            }
                        }

                        if (!sonix.isBlockedOrRevoked && !sonix.isPanelExpired && displayServers.isNotEmpty()) {
                            displayServers.forEachIndexed { index, server ->
                                val isSelectedServer = state.selectedPanelServerId == server.id && !state.isNormalUrlSelected
                                val isItemEnabled = !state.isConnecting && (!isPanelLockedEdit || isSelectedServer)
                                val interaction = remember { MutableInteractionSource() }
                                val focused by interaction.collectIsFocusedAsState()
                                val firstServerMod = if (index == 0) {
                                    Modifier.focusRequester(firstOptionRequester)
                                } else {
                                    Modifier
                                }

                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 52.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(
                                            if (isSelectedServer) colors.selected.copy(alpha = 0.72f) else colors.surface.copy(alpha = 0.78f),
                                        )
                                        .border(
                                            width = if (focused) 2.dp else if (isSelectedServer) 1.5.dp else 1.dp,
                                            color = when {
                                                focused -> colors.focus
                                                isSelectedServer -> colors.accent
                                                else -> colors.border.copy(alpha = 0.45f)
                                            },
                                            shape = RoundedCornerShape(12.dp),
                                        )
                                        .then(firstServerMod)
                                        .clickable(
                                            interactionSource = interaction,
                                            indication = null,
                                            enabled = isItemEnabled,
                                            onClick = { viewModel.selectPanelServer(server.id, server.name) },
                                        )
                                        .focusable(interactionSource = interaction)
                                        .padding(
                                            horizontal = if (isCompactCards) 10.dp else 14.dp,
                                            vertical = if (isCompactCards) 8.dp else 10.dp,
                                        )
                                        .testTag("panel_server_item_${server.id}"),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(if (isCompactCards) 8.dp else 10.dp),
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Icon(
                                            imageVector = if (isSelectedServer) Icons.Filled.CheckCircle else Icons.Filled.Dns,
                                            contentDescription = null,
                                            tint = if (isSelectedServer) colors.accent else colors.accentText,
                                            modifier = Modifier.size(if (isCompactCards) 18.dp else 20.dp),
                                        )
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = server.name,
                                                style = (if (isCompactCards) LiquidTypography.LabelLarge else LiquidTypography.TitleSmall)
                                                    .copy(fontWeight = FontWeight.SemiBold),
                                                color = colors.text,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            server.region?.takeIf { it.isNotBlank() }?.let { region ->
                                                Text(
                                                    text = "المنطقة: $region",
                                                    style = LiquidTypography.LabelSmall,
                                                    color = colors.muted,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                        }
                                    }
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        when {
                                            isSelectedServer -> {
                                                PlaylistBadgeChip(text = "محدد", color = colors.accentText, compactMode = true)
                                            }
                                            !isItemEnabled -> {
                                                PlaylistBadgeChip(text = "مقفل", color = colors.muted, compactMode = true)
                                            }
                                            else -> {
                                                PlaylistBadgeChip(text = "متاح", color = colors.success, compactMode = true)
                                            }
                                        }
                                        Icon(
                                            imageVector = Icons.Filled.ChevronLeft,
                                            contentDescription = "فتح ${server.name}",
                                            tint = colors.accentText,
                                            modifier = Modifier.size(if (isCompactCards) 18.dp else 20.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Bottom cancel / back button
                    DialogSecondaryButton(
                        text = "إلغاء",
                        enabled = !state.isConnecting,
                        focusRequester = closeFooterRequester,
                        onClick = viewModel::collapseServerSelector,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("server_catalog_cancel_button"),
                    )
                }
            }
        }
    }
}

@Composable
private fun ServerLoginFormDialog(
    state: LoginUiState,
    isNormalUrlOpen: Boolean,
    activePanelServer: SonixAssignedServer?,
    isPanelLockedEdit: Boolean,
    fieldInputHeight: Dp,
    isCompactHeight: Boolean,
    isCompactCards: Boolean,
    primaryInputRequester: FocusRequester,
    viewModel: LoginViewModel,
) {
    val colors = AppTheme.colors
    val dialogScroll = rememberScrollState()

    LaunchedEffect(isNormalUrlOpen, activePanelServer?.id, state.editingSubscriptionId) {
        runCatching { primaryInputRequester.requestFocus() }
    }

    Dialog(
        onDismissRequest = {
            if (!state.isConnecting) {
                viewModel.dismissServerFormDialog()
            }
        },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = !state.isConnecting,
            dismissOnClickOutside = !state.isConnecting,
        ),
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.62f))
                .pointerInput(state.isConnecting) {
                    detectTapGestures {
                        if (!state.isConnecting) {
                            viewModel.dismissServerFormDialog()
                        }
                    }
                }
                .padding(horizontal = 12.dp, vertical = 14.dp),
            contentAlignment = Alignment.Center,
        ) {
            val dialogMaxWidth = if (maxWidth < 520.dp) {
                minOf(maxWidth, 430.dp)
            } else {
                minOf(maxWidth * 0.65f, 490.dp)
            }
            val dialogMaxHeight = (maxHeight - 8.dp).coerceAtLeast(240.dp).coerceAtMost(590.dp)

            LiquidGlassSurface(
                modifier = Modifier
                    .widthIn(max = dialogMaxWidth)
                    .fillMaxWidth()
                    .heightIn(max = dialogMaxHeight)
                    .pointerInput(Unit) {
                        detectTapGestures { /* Consume taps inside the dialog card without merging semantics */ }
                    }
                    .testTag("server_login_form_dialog"),
                cornerRadius = 20.dp,
                glassColor = colors.panel,
                glassAlpha = 0.96f,
                borderColor = colors.accent,
                borderAlpha = 0.68f,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            horizontal = if (isCompactCards) 12.dp else 18.dp,
                            vertical = if (isCompactHeight) 12.dp else 16.dp,
                        ),
                    verticalArrangement = Arrangement.spacedBy(if (isCompactHeight) 8.dp else 10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = if (isNormalUrlOpen) Icons.Filled.Language else Icons.Filled.Dns,
                            contentDescription = null,
                            tint = colors.accentText,
                            modifier = Modifier.size(20.dp),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            val titleText = when {
                                state.editingSubscriptionId != null && isNormalUrlOpen -> "تعديل الاشتراك اليدوي"
                                state.editingSubscriptionId != null && activePanelServer != null -> "تعديل: ${activePanelServer.name}"
                                isNormalUrlOpen -> "إضافة اشتراك يدوي"
                                else -> activePanelServer?.name ?: "تسجيل الدخول"
                            }
                            Text(
                                text = titleText,
                                style = LiquidTypography.TitleSmall.copy(fontWeight = FontWeight.Bold),
                                color = colors.text,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val subtitleText = when {
                                isNormalUrlOpen -> "أدخل بيانات الاشتراك ورابط الخادم يدوياً"
                                !activePanelServer?.region.isNullOrBlank() -> "المنطقة: ${activePanelServer.region}"
                                else -> "تسجيل الدخول عبر السيرفر المخصص"
                            }
                            Text(
                                text = subtitleText,
                                style = LiquidTypography.LabelSmall,
                                color = colors.muted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        if (!isNormalUrlOpen && !isPanelLockedEdit) {
                            val switchInteraction = remember { MutableInteractionSource() }
                            val switchFocused by switchInteraction.collectIsFocusedAsState()
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                modifier = Modifier
                                    .heightIn(min = 44.dp)
                                    .clip(RoundedCornerShape(50))
                                    .background(if (switchFocused) colors.selected else colors.surface.copy(alpha = 0.80f))
                                    .border(
                                        width = if (switchFocused) 2.dp else 1.dp,
                                        color = if (switchFocused) colors.focus else colors.border.copy(alpha = 0.55f),
                                        shape = RoundedCornerShape(50),
                                    )
                                    .clickable(
                                        interactionSource = switchInteraction,
                                        indication = null,
                                        enabled = !state.isConnecting,
                                        onClick = viewModel::switchServerFromDialog,
                                    )
                                    .focusable(interactionSource = switchInteraction)
                                    .padding(horizontal = 10.dp)
                                    .testTag("dialog_switch_server_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Tune,
                                    contentDescription = null,
                                    tint = colors.accentText,
                                    modifier = Modifier.size(14.dp),
                                )
                                Text(
                                    text = "تغيير السيرفر",
                                    style = LiquidTypography.LabelSmall,
                                    color = colors.text,
                                    maxLines = 1,
                                )
                            }
                        }

                        OverlayCloseIconButton(
                            contentDescription = "إغلاق نافذة تسجيل الدخول",
                            testTag = "close_server_form_dialog_button",
                            enabled = !state.isConnecting,
                            onClick = viewModel::dismissServerFormDialog,
                        )
                    }

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false)
                            .verticalScroll(dialogScroll),
                        verticalArrangement = Arrangement.spacedBy(if (isCompactCards) 7.dp else 9.dp),
                    ) {
                        if (isNormalUrlOpen) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("default_url_form"),
                                verticalArrangement = Arrangement.spacedBy(if (isCompactCards) 6.dp else 8.dp),
                            ) {
                                // 4 fields in strict order: Name -> Username -> Password -> Host URL
                                CompactGlassTextField(
                                    value = state.displayName,
                                    onValueChange = viewModel::setDisplayName,
                                    label = "اسم قائمة التشغيل",
                                    placeholder = "مثال: قائمة المنزل",
                                    leadingIcon = Icons.AutoMirrored.Filled.Label,
                                    enabled = !state.isConnecting,
                                    imeAction = ImeAction.Next,
                                    inputHeight = fieldInputHeight,
                                    isCompactCards = isCompactCards,
                                    fieldModifier = Modifier
                                        .focusRequester(primaryInputRequester)
                                        .testTag("input_subscription_name"),
                                )

                                CompactGlassTextField(
                                    value = state.username,
                                    onValueChange = viewModel::setUsername,
                                    label = "اسم المستخدم",
                                    placeholder = "username",
                                    leadingIcon = Icons.Filled.Person,
                                    enabled = !state.isConnecting,
                                    imeAction = ImeAction.Next,
                                    inputHeight = fieldInputHeight,
                                    isCompactCards = isCompactCards,
                                    fieldModifier = Modifier.testTag("input_xtream_username"),
                                )

                                PasswordGlassTextField(
                                    value = state.password,
                                    onValueChange = viewModel::setPassword,
                                    showPassword = state.showPassword,
                                    onToggleVisibility = viewModel::togglePasswordVisibility,
                                    enabled = !state.isConnecting,
                                    imeAction = ImeAction.Next,
                                    onDone = null,
                                    inputHeight = fieldInputHeight,
                                    isCompactCards = isCompactCards,
                                )

                                CompactGlassTextField(
                                    value = state.serverUrl,
                                    onValueChange = viewModel::setServerUrl,
                                    label = "Host URL",
                                    placeholder = "https://example.com:8080 أو http://...",
                                    leadingIcon = Icons.Filled.Language,
                                    enabled = !state.isConnecting,
                                    keyboardType = KeyboardType.Uri,
                                    imeAction = ImeAction.Done,
                                    onDone = viewModel::connect,
                                    inputHeight = fieldInputHeight,
                                    isCompactCards = isCompactCards,
                                    fieldModifier = Modifier.testTag("input_xtream_url"),
                                )

                                LoginStatusAndSubmitBlock(
                                    state = state,
                                    isCompactHeight = isCompactHeight,
                                    isCompactCards = isCompactCards,
                                    onConnect = viewModel::connect,
                                    onCancel = viewModel::dismissServerFormDialog,
                                )
                            }
                        } else if (activePanelServer != null) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("panel_server_form_${activePanelServer.id}"),
                                verticalArrangement = Arrangement.spacedBy(if (isCompactCards) 6.dp else 8.dp),
                            ) {
                                // Strictly 3 fields for custom servers (NEVER Host URL).
                                CompactGlassTextField(
                                    value = state.displayName,
                                    onValueChange = viewModel::setDisplayName,
                                    label = "اسم قائمة التشغيل",
                                    placeholder = "مثال: اشتراكي الرئيسي",
                                    leadingIcon = Icons.AutoMirrored.Filled.Label,
                                    enabled = !state.isConnecting,
                                    imeAction = ImeAction.Next,
                                    inputHeight = fieldInputHeight,
                                    isCompactCards = isCompactCards,
                                    fieldModifier = Modifier
                                        .focusRequester(primaryInputRequester)
                                        .testTag("input_subscription_name"),
                                )

                                CompactGlassTextField(
                                    value = state.username,
                                    onValueChange = viewModel::setUsername,
                                    label = "اسم المستخدم",
                                    placeholder = "username",
                                    leadingIcon = Icons.Filled.Person,
                                    enabled = !state.isConnecting,
                                    imeAction = ImeAction.Next,
                                    inputHeight = fieldInputHeight,
                                    isCompactCards = isCompactCards,
                                    fieldModifier = Modifier.testTag("input_xtream_username"),
                                )

                                PasswordGlassTextField(
                                    value = state.password,
                                    onValueChange = viewModel::setPassword,
                                    showPassword = state.showPassword,
                                    onToggleVisibility = viewModel::togglePasswordVisibility,
                                    enabled = !state.isConnecting,
                                    imeAction = ImeAction.Done,
                                    onDone = viewModel::connect,
                                    inputHeight = fieldInputHeight,
                                    isCompactCards = isCompactCards,
                                )

                                LoginStatusAndSubmitBlock(
                                    state = state,
                                    isCompactHeight = isCompactHeight,
                                    isCompactCards = isCompactCards,
                                    onConnect = viewModel::connect,
                                    onCancel = viewModel::dismissServerFormDialog,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OverlayCloseIconButton(
    contentDescription: String,
    testTag: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = AppTheme.colors
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(44.dp)
            .clip(CircleShape)
            .background(if (focused) colors.selected else colors.surface.copy(alpha = 0.78f))
            .border(
                width = if (focused) 2.dp else 1.dp,
                color = if (focused) colors.focus else colors.border.copy(alpha = 0.50f),
                shape = CircleShape,
            )
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                onClick = onClick,
            )
            .focusable(interactionSource = interaction)
            .testTag(testTag),
    ) {
        Icon(
            imageVector = Icons.Filled.Close,
            contentDescription = contentDescription,
            tint = colors.text,
            modifier = Modifier.size(18.dp),
        )
    }
}

@Composable
private fun DialogSecondaryButton(
    text: String,
    enabled: Boolean,
    focusRequester: FocusRequester? = null,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = AppTheme.colors
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val focusModifier = if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier

    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .height(44.dp)
            .clip(RoundedCornerShape(50))
            .background(if (focused) colors.selected else colors.surface.copy(alpha = 0.80f))
            .border(
                width = if (focused) 2.dp else 1.dp,
                color = if (focused) colors.focus else colors.border.copy(alpha = 0.55f),
                shape = RoundedCornerShape(50),
            )
            .then(focusModifier)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                onClick = onClick,
            )
            .focusable(interactionSource = interaction)
            .padding(horizontal = 12.dp),
    ) {
        Text(
            text = text,
            style = LiquidTypography.LabelLarge.copy(fontWeight = FontWeight.SemiBold),
            color = if (enabled) colors.text else colors.muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun PasswordGlassTextField(
    value: String,
    onValueChange: (String) -> Unit,
    showPassword: Boolean,
    onToggleVisibility: () -> Unit,
    enabled: Boolean,
    imeAction: ImeAction,
    onDone: (() -> Unit)?,
    inputHeight: Dp,
    isCompactCards: Boolean,
) {
    val colors = AppTheme.colors
    CompactGlassTextField(
        value = value,
        onValueChange = onValueChange,
        label = "كلمة المرور",
        placeholder = "password",
        leadingIcon = Icons.Filled.Lock,
        enabled = enabled,
        visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardType = KeyboardType.Password,
        imeAction = imeAction,
        onDone = onDone,
        inputHeight = inputHeight,
        isCompactCards = isCompactCards,
        fieldModifier = Modifier.testTag("input_xtream_password"),
        trailingContent = {
            IconButton(
                onClick = onToggleVisibility,
                modifier = Modifier
                    .size(if (isCompactCards) 30.dp else 36.dp)
                    .testTag("toggle_password_visibility"),
            ) {
                Icon(
                    imageVector = if (showPassword) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                    contentDescription = "إظهار أو إخفاء كلمة المرور",
                    tint = colors.muted,
                    modifier = Modifier.size(if (isCompactCards) 14.dp else 16.dp),
                )
            }
        },
    )
}

@Composable
private fun LoginStatusAndSubmitBlock(
    state: LoginUiState,
    isCompactHeight: Boolean,
    isCompactCards: Boolean,
    onConnect: () -> Unit,
    onCancel: () -> Unit,
) {
    val colors = AppTheme.colors

    AnimatedVisibility(visible = state.isConnecting) {
        LiquidGlassSurface(
            modifier = Modifier.testTag("login_progress_card"),
            cornerRadius = 12.dp,
            glassAlpha = 0.72f,
            borderAlpha = 0.45f,
            glassColor = colors.surface,
            borderColor = colors.accent,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(
                        color = colors.accent,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = state.statusMessage ?: "جارٍ الاتصال...",
                        style = LiquidTypography.LabelMedium,
                        color = colors.text,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                LinearProgressIndicator(
                    progress = { state.progress.coerceIn(0.05f, 1f) },
                    color = colors.accent,
                    trackColor = colors.border.copy(alpha = 0.30f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp)),
                )
            }
        }
    }

    AnimatedVisibility(visible = !state.errorMessage.isNullOrBlank()) {
        LoginErrorBanner(message = state.errorMessage.orEmpty())
    }

    val connectInteraction = remember { MutableInteractionSource() }
    val connectFocused by connectInteraction.collectIsFocusedAsState()
    val btnHeight = if (isCompactHeight) 42.dp else 46.dp

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .weight(1.45f)
                .height(btnHeight)
                .clip(RoundedCornerShape(50))
                .background(
                    if (state.isConnecting) colors.accent.copy(alpha = 0.55f) else colors.accent,
                )
                .border(
                    width = if (connectFocused) 2.5.dp else 1.dp,
                    color = if (connectFocused) colors.focus else colors.border.copy(alpha = 0.55f),
                    shape = RoundedCornerShape(50),
                )
                .clickable(
                    interactionSource = connectInteraction,
                    indication = null,
                    enabled = !state.isConnecting,
                    onClick = onConnect,
                )
                .focusable(interactionSource = connectInteraction)
                .padding(horizontal = 10.dp)
                .testTag("connect_button"),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = when {
                    state.isConnecting -> "جارٍ الاتصال..."
                    state.editingSubscriptionId != null -> "حفظ وإعادة الاتصال"
                    else -> "تسجيل الدخول"
                },
                style = (if (isCompactCards) LiquidTypography.LabelLarge else LiquidTypography.TitleSmall)
                    .copy(fontWeight = FontWeight.Bold),
                color = colors.onAccent,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        DialogSecondaryButton(
            text = "إلغاء",
            enabled = !state.isConnecting,
            onClick = onCancel,
            modifier = Modifier
                .weight(0.85f)
                .height(btnHeight)
                .testTag("dialog_cancel_button"),
        )
    }
}

@Composable
private fun LoginErrorBanner(message: String) {
    val colors = AppTheme.colors
    LiquidGlassSurface(
        modifier = Modifier.testTag("login_error_banner"),
        cornerRadius = 10.dp,
        glassAlpha = 0.25f,
        borderAlpha = 0.55f,
        glassColor = colors.danger,
        borderColor = colors.danger,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.ErrorOutline,
                contentDescription = "خطأ",
                tint = colors.danger,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = message,
                style = LiquidTypography.LabelMedium,
                color = colors.text,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun DeviceIdCompactCard(
    deviceCode: String?,
    deviceUid: String,
    stackVertically: Boolean,
    onCopy: (String) -> Unit,
) {
    val colors = AppTheme.colors
    val validCode = deviceCode?.takeIf { it.isNotBlank() } ?: deviceUid.takeIf { it.isNotBlank() }
    var copiedFeedback by remember(validCode) { mutableStateOf(false) }

    LaunchedEffect(copiedFeedback) {
        if (copiedFeedback) {
            delay(2000L)
            copiedFeedback = false
        }
    }

    LiquidGlassSurface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("device_id_compact_card"),
        cornerRadius = 14.dp,
        glassColor = colors.surface,
        glassAlpha = 0.68f,
        borderColor = colors.border,
        borderAlpha = 0.52f,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 8.dp),
        ) {
            if (stackVertically) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Devices,
                                contentDescription = "Device ID",
                                tint = colors.accentText,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = "Device ID",
                                style = LiquidTypography.LabelSmall,
                                color = colors.muted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        DeviceIdCopyButton(
                            enabled = validCode != null,
                            copiedFeedback = copiedFeedback,
                            onClick = {
                                if (validCode != null) {
                                    onCopy(validCode)
                                    copiedFeedback = true
                                }
                            },
                        )
                    }
                    Text(
                        text = validCode ?: "جارٍ تسجيل الجهاز...",
                        style = LiquidTypography.LabelMedium.copy(fontWeight = FontWeight.Bold),
                        color = colors.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("device_id_value"),
                    )
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Devices,
                        contentDescription = "Device ID",
                        tint = colors.accentText,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = "Device ID",
                        style = LiquidTypography.LabelMedium,
                        color = colors.muted,
                        maxLines = 1,
                    )
                    Text(
                        text = validCode ?: "جارٍ تسجيل الجهاز...",
                        style = LiquidTypography.TitleSmall.copy(fontWeight = FontWeight.Bold),
                        color = colors.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("device_id_value"),
                    )
                    DeviceIdCopyButton(
                        enabled = validCode != null,
                        copiedFeedback = copiedFeedback,
                        onClick = {
                            if (validCode != null) {
                                onCopy(validCode)
                                copiedFeedback = true
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun DeviceIdCopyButton(
    enabled: Boolean,
    copiedFeedback: Boolean,
    onClick: () -> Unit,
) {
    val colors = AppTheme.colors
    val copyInteraction = remember { MutableInteractionSource() }
    val copyFocused by copyInteraction.collectIsFocusedAsState()
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier
            .heightIn(min = 38.dp)
            .clip(RoundedCornerShape(50))
            .background(
                when {
                    copiedFeedback -> colors.success.copy(alpha = 0.24f)
                    copyFocused -> colors.selected
                    else -> colors.panel.copy(alpha = 0.85f)
                },
            )
            .border(
                width = if (copyFocused) 2.dp else 1.dp,
                color = when {
                    copyFocused -> colors.focus
                    copiedFeedback -> colors.success
                    else -> colors.border.copy(alpha = 0.6f)
                },
                shape = RoundedCornerShape(50),
            )
            .clickable(
                interactionSource = copyInteraction,
                indication = null,
                enabled = enabled,
                onClick = onClick,
            )
            .focusable(interactionSource = copyInteraction)
            .padding(horizontal = 12.dp)
            .testTag("copy_device_id_button"),
    ) {
        Icon(
            imageVector = if (copiedFeedback) Icons.Filled.Check else Icons.Filled.ContentCopy,
            contentDescription = "نسخ Device ID",
            tint = if (copiedFeedback) colors.success else colors.accentText,
            modifier = Modifier.size(14.dp),
        )
        Text(
            text = if (copiedFeedback) "تم النسخ" else "نسخ",
            style = LiquidTypography.LabelSmall,
            color = if (copiedFeedback) colors.success else colors.text,
            maxLines = 1,
        )
    }
}

@Composable
private fun PlaylistsSection(
    state: LoginUiState,
    isCompactHeight: Boolean,
    isCompactCards: Boolean,
    maxListHeight: Dp,
    viewModel: LoginViewModel,
    focusRequester: FocusRequester,
    onBeforeEdit: () -> Unit,
    onRequestDelete: (Subscription) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = AppTheme.colors
    val listScrollState = rememberScrollState()

    LiquidGlassSurface(
        modifier = modifier
            .fillMaxWidth()
            .focusRequester(focusRequester)
            .focusable()
            .testTag("playlists_main_card"),
        cornerRadius = 18.dp,
        glassColor = colors.panel,
        glassAlpha = 0.54f,
        borderColor = colors.border,
        borderAlpha = 0.45f,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    horizontal = if (isCompactCards) 10.dp else 14.dp,
                    vertical = if (isCompactHeight) 10.dp else 14.dp,
                )
                .testTag("login_playlists_section"),
            verticalArrangement = Arrangement.spacedBy(if (isCompactHeight) 6.dp else 8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(if (isCompactCards) 32.dp else 36.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(colors.accent.copy(alpha = 0.16f))
                        .border(1.dp, colors.accent.copy(alpha = 0.42f), RoundedCornerShape(10.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.PlaylistPlay,
                        contentDescription = null,
                        tint = colors.accentText,
                        modifier = Modifier.size(if (isCompactCards) 16.dp else 18.dp),
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "اشتراكاتي (${state.savedPlaylists.size})",
                        style = (if (isCompactCards) LiquidTypography.LabelLarge else LiquidTypography.TitleSmall)
                            .copy(fontWeight = FontWeight.Bold),
                        color = colors.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = if (state.savedPlaylists.isEmpty()) "لا توجد اشتراكات محفوظة" else "الاشتراكات وقوائم التشغيل المحفوظة",
                        style = LiquidTypography.LabelSmall,
                        color = colors.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (state.savedPlaylists.isEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 6.dp)
                        .testTag("playlists_empty_state"),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
                ) {
                    Text(
                        text = "لا توجد قوائم تشغيل محفوظة",
                        style = if (isCompactCards) LiquidTypography.LabelMedium else LiquidTypography.TitleSmall,
                        color = colors.text,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                    )
                    Text(
                        text = "استخدم بطاقة السيرفرات المخصصة أو الإضافة اليدوية لإضافة اشتراكك الأول.",
                        style = LiquidTypography.LabelSmall,
                        color = colors.textSecondary,
                        textAlign = TextAlign.Center,
                    )
                }
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = maxListHeight)
                        .verticalScroll(listScrollState)
                        .testTag("playlists_list_container"),
                    verticalArrangement = Arrangement.spacedBy(if (isCompactCards) 6.dp else 8.dp),
                ) {
                    state.savedPlaylists.forEach { sub ->
                        PlaylistSubscriptionCard(
                            subscription = sub,
                            deviceCode = null,
                            isBusy = state.busyPlaylistId == sub.id,
                            onConnectOrActivate = { viewModel.activatePlaylist(sub.id) },
                            onSync = { viewModel.syncPlaylist(sub.id) },
                            onEdit = {
                                onBeforeEdit()
                                viewModel.startEditingPlaylist(sub)
                            },
                            onDelete = { onRequestDelete(sub) },
                            compactMode = true,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CompactGlassTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    placeholder: String,
    leadingIcon: ImageVector,
    enabled: Boolean = true,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardType: KeyboardType = KeyboardType.Text,
    imeAction: ImeAction = ImeAction.Next,
    onDone: (() -> Unit)? = null,
    inputHeight: Dp = 38.dp,
    isCompactCards: Boolean = false,
    trailingContent: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier,
    fieldModifier: Modifier = Modifier,
) {
    val colors = AppTheme.colors
    var isFocused by remember { mutableStateOf(false) }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = label,
            style = LiquidTypography.LabelSmall,
            color = if (isFocused) colors.accentText else colors.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 4.dp),
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(inputHeight)
                .clip(RoundedCornerShape(10.dp))
                .background(colors.surface.copy(alpha = if (isFocused) 0.92f else 0.72f))
                .border(
                    width = if (isFocused) 1.5.dp else 1.dp,
                    color = if (isFocused) colors.focus else colors.border,
                    shape = RoundedCornerShape(10.dp),
                )
                .padding(horizontal = if (isCompactCards) 7.dp else 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (isCompactCards) 5.dp else 7.dp),
        ) {
            Icon(
                imageVector = leadingIcon,
                contentDescription = null,
                tint = colors.accentText,
                modifier = Modifier.size(if (isCompactCards) 14.dp else 16.dp),
            )

            Box(
                modifier = Modifier.weight(1f),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (value.isEmpty()) {
                    Text(
                        text = placeholder,
                        style = LiquidTypography.BodySmall,
                        color = colors.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    enabled = enabled,
                    singleLine = true,
                    textStyle = LiquidTypography.BodySmall.copy(
                        color = if (enabled) colors.text else colors.muted,
                    ),
                    cursorBrush = SolidColor(colors.accent),
                    visualTransformation = visualTransformation,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = keyboardType,
                        imeAction = imeAction,
                    ),
                    keyboardActions = KeyboardActions(
                        onDone = { onDone?.invoke() },
                    ),
                    modifier = fieldModifier
                        .fillMaxWidth()
                        .onFocusChanged { isFocused = it.isFocused },
                )
            }

            if (trailingContent != null) {
                trailingContent()
            }
        }
    }
}
