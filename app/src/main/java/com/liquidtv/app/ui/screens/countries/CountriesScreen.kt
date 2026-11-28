package com.liquidtv.app.ui.screens.countries

import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.liquidtv.app.domain.model.Country
import com.liquidtv.app.ui.components.AppBackground
import com.liquidtv.app.ui.components.LiquidGlassSurface
import com.liquidtv.app.ui.theme.AppTheme
import com.liquidtv.app.ui.theme.LiquidTypography

@Composable
fun CountriesScreen(
    onCountryClick: (String) -> Unit,
    viewModel: CountriesViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val colors = AppTheme.colors

    AppBackground(modifier = Modifier.fillMaxSize()) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.statusBars),
        ) {
            val isCompact = maxWidth < 600.dp
            val hPad = if (isCompact) 16.dp else 36.dp

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(top = if (isCompact) 76.dp else 88.dp, start = hPad, end = hPad),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column {
                        Text(
                            text = "تصفح حسب الدولة",
                            style = LiquidTypography.HeadlineMedium.copy(
                                brush = Brush.linearGradient(
                                    listOf(colors.text, colors.accentText)
                                )
                            ),
                        )
                        Text(
                            text = if (uiState.isLoading) {
                                uiState.loadingMessage ?: "جارٍ تحميل الدول…"
                            } else {
                                "${uiState.countries.size} دولة وإقليم"
                            },
                            style = LiquidTypography.BodySmall,
                            color = colors.muted,
                        )
                    }
                }

                if (uiState.isLoading && uiState.countries.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            CircularProgressIndicator(color = colors.accent)
                            Text(
                                text = uiState.loadingMessage ?: "جارٍ جلب وفهرسة الدول…",
                                style = LiquidTypography.BodyMedium,
                                color = colors.textSecondary,
                            )
                        }
                    }
                } else if (uiState.countries.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            Text(
                                text = "لا توجد وسوم دول في القائمة النشطة",
                                style = LiquidTypography.HeadlineSmall,
                                color = colors.textSecondary,
                            )
                            LiquidGlassSurface(
                                modifier = Modifier
                                    .clickable { viewModel.refresh() }
                                    .padding(horizontal = 24.dp, vertical = 12.dp),
                                cornerRadius = 14.dp,
                                glassAlpha = 0.85f,
                                borderColor = colors.accent,
                            ) {
                                Text("تحديث القائمة", style = LiquidTypography.LabelLarge, color = colors.accentText)
                            }
                        }
                    }
                } else {
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(minSize = if (isCompact) 160.dp else 230.dp),
                        contentPadding = PaddingValues(bottom = if (isCompact) 96.dp else 32.dp, top = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        items(uiState.countries, key = { it.name }, contentType = { "country_card" }) { country ->
                            CountryGridTile(
                                country = country,
                                onClick = { onCountryClick(country.name) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CountryGridTile(
    country: Country,
    onClick: () -> Unit,
) {
    val colors = AppTheme.colors
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()

    val accentSeed = remember(country.name, colors) {
        val h = country.name.hashCode()
        listOf(
            colors.accent, colors.waveOne, colors.waveTwo,
            colors.success, colors.focus, colors.accentSecondary,
        )[(h and 0x7FFFFFFF) % 6]
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(116.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(
                if (isFocused) colors.selected else colors.card.copy(alpha = if (colors.isLight) 0.94f else 0.78f)
            )
            .background(
                Brush.linearGradient(
                    listOf(
                        accentSeed.copy(alpha = if (isFocused) 0.24f else 0.12f),
                        colors.surface.copy(alpha = if (colors.isLight) 0.45f else 0.30f),
                    )
                )
            )
            .border(
                width = if (isFocused) 2.dp else 1.dp,
                color = if (isFocused) colors.focus else colors.border.copy(alpha = if (colors.isLight) 0.72f else 0.48f),
                shape = RoundedCornerShape(18.dp),
            )
            .clickable(interactionSource, null, onClick = onClick)
            .focusable(interactionSource = interactionSource),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp)
                .background(
                    Brush.verticalGradient(
                        listOf(
                            (if (colors.isLight) Color.White else colors.text).copy(alpha = if (isFocused) 0.20f else 0.08f),
                            Color.Transparent,
                        )
                    )
                ),
        )

        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.CenterEnd,
        ) {
            Text(
                text = "🌐",
                style = LiquidTypography.DisplayMedium,
                color = colors.muted.copy(alpha = 0.08f),
                modifier = Modifier.padding(end = 10.dp),
            )
        }

        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(if (isFocused) 56.dp else 50.dp)
                    .background(
                        Brush.radialGradient(
                            listOf(accentSeed.copy(alpha = 0.28f), colors.surface.copy(alpha = 0.90f))
                        ),
                        CircleShape,
                    )
                    .border(1.dp, accentSeed.copy(alpha = 0.55f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = country.flagEmoji ?: "🌐",
                    style = LiquidTypography.HeadlineSmall,
                )
            }

            Column(
                verticalArrangement = Arrangement.Center,
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    text = country.name,
                    style = LiquidTypography.TitleMedium,
                    color = colors.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    text = "${country.channelCount} قناة",
                    style = LiquidTypography.LabelSmall,
                    color = if (isFocused) colors.accentText else colors.muted,
                )
            }
        }
    }
}
