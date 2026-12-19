package com.liquidtv.app.ui.components

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.liquidtv.app.ui.theme.AppTheme
import com.liquidtv.app.ui.theme.CairoFontFamily
import com.liquidtv.app.ui.theme.LiquidTypography

object SonixCommunityLinks {
    const val TELEGRAM_CHANNEL_URL = "https://t.me/ryan001kk"
    const val STORE_URL = "https://Sonixstore.shop"
    const val WELCOME_TITLE = "مرحباً بكم في sonix addons"
    const val WELCOME_BODY = "انضم إلى قناتنا على Telegram لتتعرف على طريقة استخدام التطبيق، وتثبيت الإضافات وتفعيلها، وتتابع آخر التحديثات والأخبار."
    const val WELCOME_JOIN_LABEL = "انضمام"
    const val WELCOME_LATER_LABEL = "لاحقاً"
    const val TELEGRAM_CARD_TITLE = "الانضمام لقناة تليجرام"
    const val STORE_CARD_TITLE = "للاشتراك في iptv بريميوم"
    val TELEGRAM_PACKAGES = listOf("org.telegram.messenger", "org.telegram.messenger.web", "org.thunderdog.challegram")
    val TELEGRAM_BLUE = Color(0xFF229ED9)
}

/**
 * Opens an external URL cleanly on TV and mobile, trying preferred native packages first
 * and falling back to the default browser handler.
 */
fun openExternalUrl(
    context: Context,
    url: String,
    preferredPackages: List<String> = emptyList(),
): Boolean {
    val uri = Uri.parse(url)
    val pm = context.packageManager
    for (pkg in preferredPackages) {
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
fun TelegramBrandIcon(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val r = minOf(w, h) * 0.48f
        val cx = w / 2f
        val cy = h / 2f

        drawCircle(
            brush = Brush.linearGradient(
                colors = listOf(Color(0xFF37AEE2), Color(0xFF1E96C8)),
                start = Offset(0f, 0f),
                end = Offset(w, h),
            ),
            radius = r,
            center = Offset(cx, cy),
        )

        val planePath = Path().apply {
            moveTo(cx - r * 0.56f, cy - r * 0.02f)
            lineTo(cx + r * 0.48f, cy - r * 0.42f)
            lineTo(cx + r * 0.28f, cy + r * 0.46f)
            lineTo(cx - r * 0.06f, cy + r * 0.20f)
            lineTo(cx - r * 0.26f, cy + r * 0.34f)
            lineTo(cx - r * 0.22f, cy + r * 0.08f)
            close()
        }
        drawPath(path = planePath, color = Color.White)
    }
}

@Composable
fun SonixTelegramWelcomeDialog(
    onJoinClick: () -> Unit,
    onLaterClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val colors = AppTheme.colors
    val joinFocusRequester = remember { FocusRequester() }
    val joinInteraction = remember { MutableInteractionSource() }
    val laterInteraction = remember { MutableInteractionSource() }
    val joinFocused by joinInteraction.collectIsFocusedAsState()
    val laterFocused by laterInteraction.collectIsFocusedAsState()

    LaunchedEffect(Unit) {
        runCatching { joinFocusRequester.requestFocus() }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.62f))
            .padding(24.dp)
            .testTag("sonix_telegram_welcome_dialog"),
        contentAlignment = Alignment.Center,
    ) {
        LiquidGlassSurface(
            modifier = Modifier
                .widthIn(max = 520.dp)
                .fillMaxWidth(),
            cornerRadius = 26.dp,
            glassColor = colors.panel,
            glassAlpha = 0.90f,
            borderColor = SonixCommunityLinks.TELEGRAM_BLUE.copy(alpha = 0.65f),
            borderAlpha = 0.85f,
            accentGlowColor = SonixCommunityLinks.TELEGRAM_BLUE,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 26.dp, vertical = 26.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(64.dp)
                        .clip(CircleShape)
                        .background(SonixCommunityLinks.TELEGRAM_BLUE.copy(alpha = 0.16f))
                        .border(1.5.dp, SonixCommunityLinks.TELEGRAM_BLUE.copy(alpha = 0.6f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    TelegramBrandIcon(modifier = Modifier.size(38.dp))
                }

                Text(
                    text = SonixCommunityLinks.WELCOME_TITLE,
                    style = LiquidTypography.HeadlineSmall.copy(
                        fontFamily = CairoFontFamily,
                        fontWeight = FontWeight.ExtraBold,
                        fontSize = 22.sp,
                    ),
                    color = colors.text,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.testTag("sonix_welcome_title"),
                )

                Text(
                    text = SonixCommunityLinks.WELCOME_BODY,
                    style = LiquidTypography.BodyMedium.copy(
                        fontFamily = CairoFontFamily,
                        lineHeight = 23.sp,
                    ),
                    color = colors.textSecondary,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.testTag("sonix_welcome_body"),
                )

                Spacer(modifier = Modifier.height(4.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(14.dp))
                            .background(colors.surface.copy(alpha = if (laterFocused) 0.55f else 0.32f))
                            .border(
                                width = if (laterFocused) 2.5.dp else 1.dp,
                                color = if (laterFocused) colors.focus else colors.glassBorder,
                                shape = RoundedCornerShape(14.dp),
                            )
                            .clickable(
                                interactionSource = laterInteraction,
                                indication = null,
                                onClick = onLaterClick,
                            )
                            .focusable(interactionSource = laterInteraction)
                            .padding(vertical = 12.dp)
                            .testTag("sonix_welcome_later_button"),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = SonixCommunityLinks.WELCOME_LATER_LABEL,
                            style = LiquidTypography.TitleSmall.copy(
                                fontFamily = CairoFontFamily,
                                fontWeight = FontWeight.Bold,
                            ),
                            color = colors.text,
                        )
                    }

                    Box(
                        modifier = Modifier
                            .weight(1.3f)
                            .clip(RoundedCornerShape(14.dp))
                            .background(
                                Brush.linearGradient(
                                    listOf(Color(0xFF229ED9), Color(0xFF1A84B8)),
                                ),
                            )
                            .border(
                                width = if (joinFocused) 2.5.dp else 1.dp,
                                color = if (joinFocused) colors.focus else Color.White.copy(alpha = 0.35f),
                                shape = RoundedCornerShape(14.dp),
                            )
                            .focusRequester(joinFocusRequester)
                            .clickable(
                                interactionSource = joinInteraction,
                                indication = null,
                            ) {
                                openExternalUrl(
                                    context = context,
                                    url = SonixCommunityLinks.TELEGRAM_CHANNEL_URL,
                                    preferredPackages = SonixCommunityLinks.TELEGRAM_PACKAGES,
                                )
                                onJoinClick()
                            }
                            .focusable(interactionSource = joinInteraction)
                            .padding(vertical = 12.dp)
                            .testTag("sonix_welcome_join_button"),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = SonixCommunityLinks.WELCOME_JOIN_LABEL,
                            style = LiquidTypography.TitleSmall.copy(
                                fontFamily = CairoFontFamily,
                                fontWeight = FontWeight.ExtraBold,
                            ),
                            color = Color.White,
                        )
                    }
                }
            }
        }
    }
}
