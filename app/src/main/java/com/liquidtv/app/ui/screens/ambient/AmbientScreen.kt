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
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.liquidtv.app.ambient.AmbientViewModel
import com.liquidtv.app.ui.components.LiquidGlassSurface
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

    val (startColor, midColor, accentOrbColor) = when (uiState.theme.lowercase()) {
        "aurora" -> Triple(
            LiquidColors.AmbientAuroraStart,
            Color(0xFF04292B),
            LiquidColors.AmbientAuroraGreen,
        )
        "ocean" -> Triple(
            LiquidColors.AmbientOceanStart,
            Color(0xFF001F3F),
            LiquidColors.AmbientOceanBlue,
        )
        "cosmic" -> Triple(
            LiquidColors.AmbientCosmicStart,
            Color(0xFF1E0B36),
            LiquidColors.AmbientCosmicPurple,
        )
        "minimal" -> Triple(
            LiquidColors.AmbientMinimalStart,
            Color(0xFF000000),
            Color(0xFF222222),
        )
        else -> Triple(
            LiquidColors.AmbientMidnightStart,
            Color(0xFF0A1020),
            LiquidColors.AccentBlueDark,
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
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
        // Single GPU-cached canvas avoids per-frame Compose recompositions & radial Brush allocations
        Box(
            modifier = Modifier
                .fillMaxSize()
                .drawWithCache {
                    val bgColors = listOf(midColor, startColor, Color.Black)
                    val orb1SizePx = 320.dp.toPx()
                    val orb1Radius = orb1SizePx * 0.5f
                    val orb1Brush = Brush.radialGradient(
                        colors = listOf(accentOrbColor.copy(alpha = 0.5f), Color.Transparent),
                        center = Offset(orb1Radius, orb1Radius),
                        radius = orb1Radius,
                    )
                    val orb2SizePx = 400.dp.toPx()
                    val orb2Radius = orb2SizePx * 0.5f
                    val orb2Brush = Brush.radialGradient(
                        colors = listOf(LiquidColors.AccentViolet.copy(alpha = 0.45f), Color.Transparent),
                        center = Offset(orb2Radius, orb2Radius),
                        radius = orb2Radius,
                    )

                    onDrawBehind {
                        val p1 = phase1State.value
                        val p2 = phase2State.value

                        drawRect(
                            brush = Brush.radialGradient(
                                colors = bgColors,
                                center = Offset(900f + sin(p1) * 200f, 500f + cos(p2) * 150f),
                                radius = 1200f,
                            ),
                        )

                        val orb1X = (200f + cos(p1) * 180f).dp.toPx()
                        val orb1Y = (150f + sin(p2) * 120f).dp.toPx()
                        translate(left = orb1X, top = orb1Y) {
                            drawCircle(
                                brush = orb1Brush,
                                radius = orb1Radius,
                                center = Offset(orb1Radius, orb1Radius),
                                alpha = 0.35f,
                            )
                        }

                        val orb2X = size.width - orb2SizePx + (-160f + sin(p2) * 140f).dp.toPx()
                        val orb2Y = size.height - orb2SizePx + (-100f + cos(p1) * 100f).dp.toPx()
                        translate(left = orb2X, top = orb2Y) {
                            drawCircle(
                                brush = orb2Brush,
                                radius = orb2Radius,
                                center = Offset(orb2Radius, orb2Radius),
                                alpha = 0.28f,
                            )
                        }
                    }
                },
        )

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
                        .alpha(0.45f),
                ) {
                    LiquidGlassSurface(
                        cornerRadius = 24.dp,
                        glassAlpha = 0.45f,
                        borderAlpha = 0.25f,
                        glassColor = Color(0xFF0E1624),
                        borderColor = Color.White,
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
                    color = Color.White.copy(alpha = 0.88f),
                )
                Text(
                    text = currentDate,
                    style = LiquidTypography.ClockSmall,
                    color = Color.White.copy(alpha = 0.55f),
                )
            }
        }

        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .windowInsetsPadding(WindowInsets.statusBars)
                .padding(24.dp),
        ) {
            LiquidGlassSurface(
                cornerRadius = 20.dp,
                glassAlpha = 0.45f,
                borderAlpha = 0.20f,
                glassColor = Color(0xFF0E1624),
                borderColor = Color.White,
            ) {
                Text(
                    text = "اضغط في أي مكان للعودة",
                    style = LiquidTypography.LabelSmall,
                    color = Color.White.copy(alpha = 0.55f),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
        }
    }
}
