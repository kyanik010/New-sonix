package com.liquidtv.app.ui.screens.ambient

import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.liquidtv.app.ambient.AmbientViewModel
import com.liquidtv.app.ui.components.AppSurface
import com.liquidtv.app.ui.theme.AppTheme
import com.liquidtv.app.ui.theme.LiquidColors
import com.liquidtv.app.ui.theme.LiquidTypography
import java.text.SimpleDateFormat
import java.util.*
import kotlin.math.cos
import kotlin.math.sin

@Composable
fun AmbientScreen(
    onExit: () -> Unit,
    viewModel: AmbientViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val colors = AppTheme.colors
    val focusRequester = remember { FocusRequester() }
    val view = LocalView.current

    DisposableEffect(view) {
        val previousKeepScreenOn = view.keepScreenOn
        view.keepScreenOn = true
        onDispose {
            view.keepScreenOn = previousKeepScreenOn
        }
    }

    BackHandler {
        onExit()
    }

    LaunchedEffect(Unit) {
        try {
            focusRequester.requestFocus()
        } catch (_: Exception) {}
    }

    val timeFormat = remember { SimpleDateFormat("HH:mm", Locale.US) }
    val dateFormat = remember { SimpleDateFormat("EEEE، d MMMM", Locale.forLanguageTag("ar")) }
    var currentTime by remember { mutableStateOf(timeFormat.format(Calendar.getInstance().time)) }
    var currentDate by remember { mutableStateOf(dateFormat.format(Calendar.getInstance().time)) }

    LaunchedEffect(Unit) {
        while (true) {
            val now = Calendar.getInstance().time
            currentTime = timeFormat.format(now)
            currentDate = dateFormat.format(now)
            kotlinx.coroutines.delay(10_000)
        }
    }

    // Gentle drift prevents burn-in on TV panels with zero radial shader allocations
    val infiniteTransition = rememberInfiniteTransition(label = "ambientMotion")
    val phase1State = infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 6.28318f,
        animationSpec = infiniteRepeatable(
            animation = tween(28000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "phase1",
    )
    val phase2State = infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 6.28318f,
        animationSpec = infiniteRepeatable(
            animation = tween(38000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "phase2",
    )

    val ambientBackground = when (uiState.theme.lowercase()) {
        "aurora" -> LiquidColors.AmbientAuroraStart
        "ocean" -> LiquidColors.AmbientOceanStart
        "cosmic" -> LiquidColors.AmbientCosmicStart
        "minimal" -> LiquidColors.AmbientMinimalStart
        else -> colors.background
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(ambientBackground)
            .focusRequester(focusRequester)
            .focusable()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onExit,
            )
            .onKeyEvent { keyEvent ->
                if (keyEvent.nativeKeyEvent.action == KeyEvent.ACTION_DOWN) {
                    onExit()
                    true
                } else {
                    false
                }
            },
    ) {
        if (uiState.favoriteChannels.isNotEmpty()) {
            val featured = uiState.favoriteChannels.firstOrNull { !it.logoUrl.isNullOrBlank() }
            if (featured != null) {
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .graphicsLayer {
                            translationX = (-120f + sin(phase1State.value) * 40f).dp.toPx()
                            translationY = (cos(phase2State.value) * 30f).dp.toPx()
                        }
                        .alpha(0.65f),
                ) {
                    AppSurface(
                        cornerRadius = 24.dp,
                        surfaceColor = colors.card,
                        borderColor = colors.border,
                    ) {
                        AsyncImage(
                            model = featured.logoUrl,
                            contentDescription = featured.name,
                            modifier = Modifier
                                .size(160.dp)
                                .padding(24.dp)
                                .clip(RoundedCornerShape(16.dp)),
                            contentScale = ContentScale.Fit,
                        )
                    }
                }
            }
        }

        if (uiState.clockVisible) {
            Column(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = 48.dp, bottom = 56.dp, end = 48.dp)
                    .graphicsLayer {
                        translationX = (sin(phase1State.value.toDouble()) * 18.0).toFloat().dp.toPx()
                        translationY = (cos(phase2State.value.toDouble()) * 14.0).toFloat().dp.toPx()
                    },
            ) {
                Text(
                    text = currentTime,
                    style = LiquidTypography.ClockLarge,
                    color = colors.text,
                )
                Text(
                    text = currentDate,
                    style = LiquidTypography.ClockSmall,
                    color = colors.muted,
                )
            }
        }

        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .windowInsetsPadding(WindowInsets.statusBars)
                .padding(24.dp),
        ) {
            AppSurface(
                cornerRadius = 20.dp,
                surfaceColor = colors.surface,
                borderColor = colors.border,
            ) {
                Text(
                    text = "اضغط في أي مكان للعودة",
                    style = LiquidTypography.LabelSmall,
                    color = colors.muted,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
        }
    }
}
