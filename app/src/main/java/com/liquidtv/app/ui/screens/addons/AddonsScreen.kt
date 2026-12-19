package com.liquidtv.app.ui.screens.addons

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AddLink
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.liquidtv.app.domain.model.DefaultAddonsRegistry
import com.liquidtv.app.domain.model.StremioAddon
import com.liquidtv.app.ui.components.AppBackground
import com.liquidtv.app.ui.components.LiquidGlassSurface
import com.liquidtv.app.ui.theme.AppTheme
import com.liquidtv.app.ui.theme.LiquidTypography

@Composable
fun AddonsScreen(
    onBack: () -> Unit,
    viewModel: AddonsViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val colors = AppTheme.colors
    val context = LocalContext.current
    var showManualInstall by rememberSaveable { mutableStateOf(false) }

    BackHandler(onBack = {
        if (showManualInstall) {
            showManualInstall = false
        } else {
            onBack()
        }
    })

    LaunchedEffect(state.pendingConfigureUrl) {
        val url = state.pendingConfigureUrl ?: return@LaunchedEffect
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
        viewModel.consumeConfigureUrl()
    }

    AppBackground(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.statusBars)
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            // Compact Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 40.dp)
                    .testTag("addons_header"),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier
                            .size(36.dp)
                            .testTag("addons_back_button"),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "رجوع",
                            tint = colors.text,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    Icon(
                        imageVector = Icons.Filled.Extension,
                        contentDescription = null,
                        tint = colors.accentText,
                        modifier = Modifier.size(22.dp),
                    )
                    Text(
                        text = "الإضافات",
                        style = LiquidTypography.TitleMedium.copy(fontWeight = FontWeight.Bold),
                        color = colors.text,
                        maxLines = 1,
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CompactHeaderActionButton(
                        label = "إضافة رابط",
                        icon = Icons.Filled.AddLink,
                        trailingIcon = if (showManualInstall) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                        active = showManualInstall,
                        onClick = { showManualInstall = !showManualInstall },
                        modifier = Modifier.testTag("addons_toggle_manual_url_button"),
                    )

                    CompactHeaderActionButton(
                        label = "تحديث السوق",
                        icon = Icons.Filled.Refresh,
                        isLoading = state.isLoadingMarket,
                        enabled = !state.isLoadingMarket,
                        onClick = { viewModel.loadMarket(force = true) },
                        modifier = Modifier.testTag("addons_refresh_market_button"),
                    )
                }
            }

            // Combined Compact Tabs + Search Toolbar (1 row on wide TV, 2 slim rows on narrow screens)
            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                val wideToolbar = maxWidth >= 680.dp
                if (wideToolbar) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AddonsTabsRow(
                            state = state,
                            onSelectTab = viewModel::selectTab,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        CompactSearchBar(
                            value = state.searchQuery,
                            onValueChange = viewModel::onSearchQueryChanged,
                            modifier = Modifier
                                .weight(1f)
                                .widthIn(min = 220.dp, max = 380.dp),
                        )
                    }
                } else {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        AddonsTabsRow(
                            state = state,
                            onSelectTab = viewModel::selectTab,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        CompactSearchBar(
                            value = state.searchQuery,
                            onValueChange = viewModel::onSearchQueryChanged,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            // Collapsible Manual Manifest URL Installer (zero height when collapsed)
            AnimatedVisibility(
                visible = showManualInstall,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut(),
            ) {
                LiquidGlassSurface(
                    cornerRadius = 12.dp,
                    glassColor = colors.panel,
                    glassAlpha = 0.28f,
                    borderColor = colors.accent.copy(alpha = 0.65f),
                    borderAlpha = 0.6f,
                    modifier = Modifier.testTag("addons_manual_url_section"),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CompactTextFieldBox(
                            value = state.manifestUrlInput,
                            onValueChange = viewModel::onManifestUrlChanged,
                            placeholder = "https://example.com/manifest.json",
                            leadingIcon = Icons.Filled.AddLink,
                            imeAction = ImeAction.Done,
                            onDone = viewModel::installManualManifestUrl,
                            inputModifier = Modifier.testTag("addons_manifest_url_input"),
                            modifier = Modifier.weight(1f),
                        )
                        Button(
                            onClick = viewModel::installManualManifestUrl,
                            enabled = !state.isInstallingManualUrl,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = colors.accent,
                                contentColor = colors.onAccent,
                            ),
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp),
                            modifier = Modifier
                                .height(36.dp)
                                .testTag("addons_install_manifest_button"),
                        ) {
                            if (state.isInstallingManualUrl) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    color = colors.onAccent,
                                    strokeWidth = 2.dp,
                                )
                            } else {
                                Text(
                                    text = "تثبيت الإضافة",
                                    style = LiquidTypography.LabelMedium.copy(fontWeight = FontWeight.Bold),
                                )
                            }
                        }
                    }
                }
            }

            // Compact Non-Intrusive Error / Status Banner
            val bannerError = state.errorMessage
            val bannerStatus = if (bannerError == null) state.statusMessage else null
            if (bannerError != null || bannerStatus != null) {
                val isError = bannerError != null
                val bannerText = bannerError ?: bannerStatus.orEmpty()
                val borderTint = if (isError) colors.danger else colors.accent
                val bgTint = if (isError) colors.danger else colors.panel
                LiquidGlassSurface(
                    cornerRadius = 10.dp,
                    glassColor = bgTint,
                    glassAlpha = if (isError) 0.24f else 0.26f,
                    borderColor = borderTint,
                    borderAlpha = 0.65f,
                    modifier = Modifier.testTag(if (isError) "addons_error_banner" else "addons_status_banner"),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = bannerText,
                            style = LiquidTypography.LabelSmall.copy(fontSize = 11.sp),
                            color = colors.text,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(
                            onClick = viewModel::dismissMessages,
                            modifier = Modifier.size(26.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Close,
                                contentDescription = if (isError) "إغلاق" else "حسناً",
                                tint = colors.accentText,
                                modifier = Modifier.size(15.dp),
                            )
                        }
                    }
                }
            }

            // Maximized Addons List Area
            val visibleList = state.visibleAddons()

            if (state.isLoadingMarket && state.activeTab != AddonsTab.INSTALLED && visibleList.isEmpty()) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CircularProgressIndicator(color = colors.accent)
                        Text(
                            text = "جارٍ تحميل الإضافات...",
                            style = LiquidTypography.BodyMedium,
                            color = colors.textSecondary,
                        )
                    }
                }
            } else if (visibleList.isEmpty()) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .testTag("addons_empty_state"),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = if (state.activeTab == AddonsTab.INSTALLED) {
                                "لا توجد إضافات مطابقة لبحثك"
                            } else {
                                "لا توجد نتائج في هذا المتجر حالياً. جرّب التحديث أو أدخل رابط الإضافة يدوياً."
                            },
                            style = LiquidTypography.BodyMedium,
                            color = colors.textSecondary,
                        )
                        if (!showManualInstall) {
                            OutlinedButton(
                                onClick = { showManualInstall = true },
                                modifier = Modifier.height(36.dp),
                            ) {
                                Icon(Icons.Filled.AddLink, contentDescription = null, modifier = Modifier.size(16.dp), tint = colors.accentText)
                                Spacer(Modifier.width(6.dp))
                                Text("إدخال رابط يدوياً", style = LiquidTypography.LabelMedium, color = colors.text)
                            }
                        }
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .testTag("addons_list"),
                    contentPadding = PaddingValues(top = 2.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(visibleList, key = { "${state.activeTab.name}_${it.id}_${it.url}" }) { addon ->
                        AddonCard(
                            addon = addon,
                            isInstalledTab = state.activeTab == AddonsTab.INSTALLED,
                            alreadyInstalled = state.isInstalled(addon),
                            isBusy = state.busyAddonId == addon.id,
                            onToggleEnabled = { viewModel.toggleAddonEnabled(addon) },
                            onRefreshManifest = { viewModel.refreshInstalledAddon(addon) },
                            onRemove = { viewModel.removeAddon(addon) },
                            onInstall = { viewModel.installFromMarket(addon) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AddonsTabsRow(
    state: AddonsUiState,
    onSelectTab: (AddonsTab) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier.testTag("addons_tabs_row"),
    ) {
        items(AddonsTab.entries, key = { it.name }) { tab ->
            val selected = state.activeTab == tab
            val count = when (tab) {
                AddonsTab.INSTALLED -> state.installedAddons.size
                AddonsTab.OFFICIAL -> state.officialMarket.size
                AddonsTab.COMMUNITY -> state.communityMarket.size
            }
            AddonTabPill(
                label = "${tab.titleAr} ($count)",
                selected = selected,
                onClick = { onSelectTab(tab) },
                modifier = Modifier.testTag("addons_tab_${tab.name.lowercase()}"),
            )
        }
    }
}

@Composable
private fun CompactHeaderActionButton(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    trailingIcon: androidx.compose.ui.graphics.vector.ImageVector? = null,
    active: Boolean = false,
    isLoading: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = AppTheme.colors
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val bg = when {
        active -> colors.selected.copy(alpha = 0.35f)
        isFocused -> colors.surface.copy(alpha = 0.65f)
        else -> colors.surface.copy(alpha = 0.25f)
    }
    val borderColor = when {
        isFocused -> colors.focus
        active -> colors.accent
        else -> colors.border.copy(alpha = 0.65f)
    }
    Row(
        modifier = modifier
            .height(36.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(bg)
            .border(if (isFocused) 2.dp else 1.dp, borderColor, RoundedCornerShape(18.dp))
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                onClick = onClick,
            )
            .focusable(interactionSource = interactionSource)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (isLoading) {
            CircularProgressIndicator(
                modifier = Modifier.size(14.dp),
                color = colors.accent,
                strokeWidth = 2.dp,
            )
        } else {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = colors.accentText,
                modifier = Modifier.size(16.dp),
            )
        }
        Text(
            text = label,
            style = LiquidTypography.LabelMedium.copy(fontWeight = FontWeight.SemiBold),
            color = colors.text,
            maxLines = 1,
        )
        if (trailingIcon != null) {
            Icon(
                imageVector = trailingIcon,
                contentDescription = null,
                tint = colors.textSecondary,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

@Composable
private fun CompactSearchBar(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    CompactTextFieldBox(
        value = value,
        onValueChange = onValueChange,
        placeholder = "ابحث بالاسم أو الوصف أو المعرّف...",
        leadingIcon = Icons.Filled.Search,
        inputModifier = Modifier.testTag("addons_search_input"),
        modifier = modifier,
    )
}

@Composable
private fun CompactTextFieldBox(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    leadingIcon: androidx.compose.ui.graphics.vector.ImageVector,
    imeAction: ImeAction = ImeAction.Search,
    onDone: (() -> Unit)? = null,
    inputModifier: Modifier = Modifier,
    modifier: Modifier = Modifier,
) {
    val colors = AppTheme.colors
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    Row(
        modifier = modifier
            .height(36.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(colors.panel.copy(alpha = 0.55f))
            .border(
                width = if (isFocused) 2.dp else 1.dp,
                color = if (isFocused) colors.focus else colors.border.copy(alpha = 0.55f),
                shape = RoundedCornerShape(10.dp),
            )
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(
            imageVector = leadingIcon,
            contentDescription = null,
            tint = colors.accentText,
            modifier = Modifier.size(16.dp),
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
                singleLine = true,
                textStyle = LiquidTypography.BodySmall.copy(color = colors.text),
                cursorBrush = SolidColor(colors.accent),
                keyboardOptions = KeyboardOptions(imeAction = imeAction),
                keyboardActions = KeyboardActions(onDone = { onDone?.invoke() }),
                interactionSource = interactionSource,
                modifier = inputModifier.fillMaxWidth(),
            )
        }
        if (value.isNotEmpty()) {
            IconButton(
                onClick = { onValueChange("") },
                modifier = Modifier.size(24.dp),
            ) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = "مسح",
                    tint = colors.textSecondary,
                    modifier = Modifier.size(14.dp),
                )
            }
        }
    }
}

@Composable
private fun AddonTabPill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = AppTheme.colors
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    LiquidGlassSurface(
        modifier = modifier
            .height(36.dp)
            .clickable(interactionSource, null, onClick = onClick)
            .focusable(interactionSource = interactionSource),
        cornerRadius = 18.dp,
        glassColor = if (selected) colors.selected else colors.surface,
        glassAlpha = if (selected) 0.30f else 0.14f,
        borderColor = when {
            isFocused -> colors.focus
            selected -> colors.accent
            else -> colors.border
        },
        borderAlpha = if (selected || isFocused) 0.95f else 0.5f,
        isFocused = isFocused,
        lightweight = true,
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                style = LiquidTypography.LabelMedium.copy(fontWeight = FontWeight.Bold),
                color = if (selected) colors.text else colors.textSecondary,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun AddonCard(
    addon: StremioAddon,
    isInstalledTab: Boolean,
    alreadyInstalled: Boolean,
    isBusy: Boolean,
    onToggleEnabled: () -> Unit,
    onRefreshManifest: () -> Unit,
    onRemove: () -> Unit,
    onInstall: () -> Unit,
) {
    val colors = AppTheme.colors
    val isDefault = DefaultAddonsRegistry.isDefaultAddon(addon.id)

    LiquidGlassSurface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("addon_card_${addon.id}"),
        cornerRadius = 14.dp,
        glassColor = colors.card,
        glassAlpha = 0.20f,
        borderColor = if (addon.enabled || !isInstalledTab) colors.border else colors.muted,
        borderAlpha = 0.55f,
        lightweight = true,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = addon.name,
                            style = LiquidTypography.TitleMedium.copy(fontWeight = FontWeight.Bold),
                            color = colors.text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (addon.version.isNotBlank()) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(colors.surface)
                                    .padding(horizontal = 8.dp, vertical = 2.dp),
                            ) {
                                Text(
                                    text = "v${addon.version}",
                                    style = LiquidTypography.LabelSmall,
                                    color = colors.accentText,
                                )
                            }
                        }
                        if (addon.configurationRequired || addon.url.contains("/[config]/")) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(colors.warning.copy(alpha = 0.2f))
                                    .border(1.dp, colors.warning.copy(alpha = 0.6f), RoundedCornerShape(50))
                                    .padding(horizontal = 8.dp, vertical = 2.dp),
                            ) {
                                Text(
                                    text = "يتطلب تهيئة",
                                    style = LiquidTypography.LabelSmall,
                                    color = colors.warning,
                                )
                            }
                        }
                    }

                    val roles = remember(addon) { addon.roles() }
                    val compatIssue = remember(addon) { addon.compatibilityIssueAr() }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(top = 4.dp),
                    ) {
                        if (isDefault) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(colors.accent.copy(alpha = 0.22f))
                                    .border(1.dp, colors.accent.copy(alpha = 0.65f), RoundedCornerShape(50))
                                    .padding(horizontal = 8.dp, vertical = 2.dp),
                            ) {
                                Text(
                                    text = "محمية",
                                    style = LiquidTypography.LabelSmall,
                                    color = colors.accentText,
                                )
                            }
                        }
                        roles.forEach { role ->
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(colors.surface.copy(alpha = 0.72f))
                                    .padding(horizontal = 7.dp, vertical = 2.dp),
                            ) {
                                Text(
                                    text = role.labelAr,
                                    style = LiquidTypography.LabelSmall,
                                    color = colors.textSecondary,
                                )
                            }
                        }
                    }

                    Text(
                        text = addon.description.ifBlank { "إضافة متوافقة مع البث والترجمة والمحتوى" },
                        style = LiquidTypography.BodySmall,
                        color = colors.textSecondary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                    if (compatIssue != null) {
                        Text(
                            text = compatIssue,
                            style = LiquidTypography.LabelSmall,
                            color = colors.warning,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 3.dp),
                        )
                    }
                }

                if (isInstalledTab) {
                    Switch(
                        checked = addon.enabled,
                        onCheckedChange = { onToggleEnabled() },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = colors.onAccent,
                            checkedTrackColor = colors.accent,
                            uncheckedThumbColor = colors.muted,
                            uncheckedTrackColor = colors.surface,
                            uncheckedBorderColor = colors.border,
                        ),
                        modifier = Modifier.testTag("addon_toggle_${addon.id}"),
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val resSummary = buildString {
                    if (addon.resources.isNotEmpty()) {
                        append(addon.resources.joinToString(" • "))
                    }
                    if (addon.types.isNotEmpty()) {
                        if (isNotEmpty()) append(" | ")
                        append(addon.types.joinToString(", "))
                    }
                }
                Text(
                    text = resSummary.ifBlank { addon.id },
                    style = LiquidTypography.LabelSmall,
                    color = colors.muted,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (isInstalledTab) {
                        OutlinedButton(
                            onClick = onRefreshManifest,
                            enabled = !isBusy,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                            modifier = Modifier
                                .heightIn(min = 38.dp)
                                .testTag("addon_refresh_${addon.id}"),
                        ) {
                            if (isBusy) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(14.dp),
                                    color = colors.accent,
                                    strokeWidth = 2.dp,
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Filled.Refresh,
                                    contentDescription = "تحديث",
                                    tint = colors.accentText,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                            Spacer(Modifier.width(4.dp))
                            Text("تحديث", style = LiquidTypography.LabelMedium, color = colors.text)
                        }
                        if (!isDefault) {
                            OutlinedButton(
                                onClick = onRemove,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                modifier = Modifier
                                    .heightIn(min = 38.dp)
                                    .testTag("addon_remove_${addon.id}"),
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Delete,
                                    contentDescription = "إزالة",
                                    tint = colors.danger,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(Modifier.width(4.dp))
                                Text("إزالة", style = LiquidTypography.LabelMedium, color = colors.danger)
                            }
                        }
                    } else {
                        Button(
                            onClick = onInstall,
                            enabled = !alreadyInstalled && !isBusy,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (alreadyInstalled) colors.surface else colors.accent,
                                contentColor = if (alreadyInstalled) colors.textSecondary else colors.onAccent,
                            ),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
                            modifier = Modifier
                                .heightIn(min = 38.dp)
                                .testTag("addon_install_${addon.id}"),
                        ) {
                            if (isBusy) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(14.dp),
                                    color = colors.onAccent,
                                    strokeWidth = 2.dp,
                                )
                            } else if (addon.configurationRequired || addon.url.contains("/[config]/")) {
                                Icon(Icons.Filled.OpenInBrowser, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("تهيئة", style = LiquidTypography.LabelMedium)
                            } else {
                                Text(
                                    text = if (alreadyInstalled) "مثبّتة" else "تثبيت",
                                    style = LiquidTypography.LabelMedium.copy(fontWeight = FontWeight.Bold),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
