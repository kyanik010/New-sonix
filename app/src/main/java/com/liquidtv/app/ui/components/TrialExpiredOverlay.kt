package com.liquidtv.app.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.liquidtv.app.domain.model.TrialConstants
import com.liquidtv.app.ui.theme.AppTheme
import com.liquidtv.app.ui.theme.LiquidTypography

@Composable
fun TrialExpiredOverlay(
    modifier: Modifier = Modifier,
) {
    val colors = AppTheme.colors
    val context = LocalContext.current
    val clipboardManager = LocalClipboardManager.current
    val buttonFocusRequester = remember { FocusRequester() }
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    var fallbackMessage by remember { mutableStateOf<String?>(null) }

    // Non-dismissible full-screen trial lock: consume hardware Back key as well.
    BackHandler(enabled = true) {}

    LaunchedEffect(Unit) {
        runCatching { buttonFocusRequester.requestFocus() }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(
                        Color(0xFF04060C),
                        Color(0xFF090D18),
                        Color(0xFF04060C),
                    ),
                ),
            )
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        awaitPointerEvent()
                    }
                }
            }
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(24.dp)
            .testTag("trial_expired_overlay"),
        contentAlignment = Alignment.Center,
    ) {
        LiquidGlassSurface(
            modifier = Modifier
                .widthIn(max = 520.dp)
                .fillMaxWidth(),
            cornerRadius = 26.dp,
            glassColor = colors.panel,
            glassAlpha = 0.88f,
            borderColor = colors.danger.copy(alpha = 0.65f),
            borderAlpha = 0.85f,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(64.dp)
                        .clip(CircleShape)
                        .background(colors.danger.copy(alpha = 0.18f))
                        .border(1.5.dp, colors.danger.copy(alpha = 0.7f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Filled.Lock,
                        contentDescription = TrialConstants.TRIAL_EXPIRED_TITLE,
                        tint = colors.danger,
                        modifier = Modifier.size(30.dp),
                    )
                }

                Text(
                    text = TrialConstants.TRIAL_EXPIRED_TITLE,
                    style = LiquidTypography.HeadlineSmall.copy(
                        fontWeight = FontWeight.ExtraBold,
                        fontSize = 24.sp,
                    ),
                    color = Color.White,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.testTag("trial_expired_title"),
                )

                Text(
                    text = TrialConstants.TRIAL_EXPIRED_SUBTITLE,
                    style = LiquidTypography.TitleSmall.copy(fontWeight = FontWeight.Medium),
                    color = Color.White.copy(alpha = 0.85f),
                    textAlign = TextAlign.Center,
                    modifier = Modifier.testTag("trial_expired_subtitle"),
                )

                Spacer(modifier = Modifier.height(4.dp))

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(
                            Brush.linearGradient(
                                listOf(
                                    Color(0xFF16A34A),
                                    Color(0xFF15803D),
                                ),
                            ),
                        )
                        .border(
                            width = if (isFocused) 2.5.dp else 1.dp,
                            color = if (isFocused) colors.focus else Color(0xFF4ADE80).copy(alpha = 0.7f),
                            shape = RoundedCornerShape(16.dp),
                        )
                        .focusRequester(buttonFocusRequester)
                        .clickable(
                            interactionSource = interactionSource,
                            indication = null,
                        ) {
                            val opened = openExternalUrl(
                                context = context,
                                url = TrialConstants.WHATSAPP_SUPPORT_URL,
                                preferredPackages = listOf("com.whatsapp", "com.whatsapp.w4b"),
                            )
                            if (!opened) {
                                clipboardManager.setText(AnnotatedString(TrialConstants.WHATSAPP_DISPLAY_NUMBER))
                                fallbackMessage = "تم نسخ الرقم ${TrialConstants.WHATSAPP_DISPLAY_NUMBER} لعدم توفر متصفح أو واتساب"
                            } else {
                                fallbackMessage = null
                            }
                        }
                        .focusable(interactionSource = interactionSource)
                        .padding(horizontal = 18.dp, vertical = 14.dp)
                        .testTag("trial_expired_whatsapp_button"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = TrialConstants.WHATSAPP_DISPLAY_NUMBER,
                            style = LiquidTypography.TitleMedium.copy(
                                fontWeight = FontWeight.ExtraBold,
                                fontSize = 18.sp,
                            ),
                            color = Color.White,
                        )
                        Text(
                            text = TrialConstants.WHATSAPP_SUPPORT_URL,
                            style = LiquidTypography.LabelMedium,
                            color = Color.White.copy(alpha = 0.9f),
                        )
                    }

                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                        contentDescription = "فتح واتساب",
                        tint = Color.White,
                        modifier = Modifier.size(22.dp),
                    )
                }

                fallbackMessage?.let { msg ->
                    Text(
                        text = msg,
                        style = LiquidTypography.LabelSmall,
                        color = colors.accentText,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
}
