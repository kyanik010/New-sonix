package com.liquidtv.app

import android.app.Application
import android.content.Intent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.liquidtv.app.ui.components.SonixCommunityLinks
import com.liquidtv.app.ui.components.SonixTelegramWelcomeDialog
import com.liquidtv.app.ui.components.openExternalUrl
import com.liquidtv.app.ui.screens.home.HomeHeader
import com.liquidtv.app.ui.theme.LiquidTVTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HomeTelegramAndStoreCardsTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun homeHeader_rendersTelegramAndStoreCards_andNoWhatsAppNumber() {
        var telegramClicks = 0
        var storeClicks = 0
        composeRule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                LiquidTVTheme {
                    Box(modifier = Modifier.width(1280.dp)) {
                        HomeHeader(
                            subscription = null,
                            clockVisible = true,
                            isCompact = false,
                            onTelegramClick = { telegramClicks++ },
                            onStoreClick = { storeClicks++ },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }

        composeRule.onNodeWithTag("home_telegram_card").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("home_store_card").assertIsDisplayed().performClick()
        composeRule.onNodeWithText(SonixCommunityLinks.TELEGRAM_CARD_TITLE).assertIsDisplayed()
        composeRule.onNodeWithText(SonixCommunityLinks.STORE_CARD_TITLE).assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithText("+966548295936").fetchSemanticsNodes().isEmpty())
        assertEquals(1, telegramClicks)
        assertEquals(1, storeClicks)
    }

    @Test
    fun homeHeader_responsiveWidths_showBothCards() {
        val widths = listOf(1280.dp, 800.dp, 640.dp, 390.dp)
        val currentWidth = androidx.compose.runtime.mutableStateOf(widths.first())
        composeRule.setContent {
            val w = currentWidth.value
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                LiquidTVTheme {
                    Box(modifier = Modifier.width(w)) {
                        HomeHeader(
                            subscription = null,
                            clockVisible = true,
                            isCompact = w < 600.dp,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
        for (w in widths) {
            composeRule.runOnIdle { currentWidth.value = w }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("home_telegram_card").assertIsDisplayed()
            composeRule.onNodeWithTag("home_store_card").assertIsDisplayed()
            composeRule.onAllNodesWithText("+966548295936").fetchSemanticsNodes().let {
                assertTrue("Phone number must not appear at width $w", it.isEmpty())
            }
        }
    }

    @Test
    fun welcomeDialog_displaysExactCopy_andHandlesButtons() {
        var joined = false
        var dismissed = false
        composeRule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                LiquidTVTheme {
                    SonixTelegramWelcomeDialog(
                        onJoinClick = { joined = true },
                        onLaterClick = { dismissed = true },
                    )
                }
            }
        }

        composeRule.onNodeWithText(SonixCommunityLinks.WELCOME_TITLE).assertIsDisplayed()
        composeRule.onNodeWithText(SonixCommunityLinks.WELCOME_BODY).assertIsDisplayed()
        composeRule.onNodeWithTag("sonix_welcome_later_button").performClick()
        assertTrue(dismissed)
        composeRule.onNodeWithTag("sonix_welcome_join_button").performClick()
        assertTrue(joined)
    }

    @Test
    fun openExternalUrl_launchesExpectedTargetUris() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        openExternalUrl(app, SonixCommunityLinks.TELEGRAM_CHANNEL_URL, SonixCommunityLinks.TELEGRAM_PACKAGES)
        val telegramIntent: Intent = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, telegramIntent.action)
        assertEquals(SonixCommunityLinks.TELEGRAM_CHANNEL_URL, telegramIntent.dataString)

        openExternalUrl(app, SonixCommunityLinks.STORE_URL)
        val storeIntent: Intent = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, storeIntent.action)
        assertEquals(SonixCommunityLinks.STORE_URL, storeIntent.dataString)
    }
}
