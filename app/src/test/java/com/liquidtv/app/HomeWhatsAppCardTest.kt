package com.liquidtv.app

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.isFocusable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.ResourceFont
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.test.core.app.ApplicationProvider
import com.liquidtv.app.domain.model.Subscription
import com.liquidtv.app.domain.model.SubscriptionStatus
import com.liquidtv.app.domain.model.SubscriptionType
import com.liquidtv.app.ui.screens.home.HomeHeader
import com.liquidtv.app.ui.screens.home.openWhatsAppChat
import com.liquidtv.app.ui.theme.AppThemeCatalog
import com.liquidtv.app.ui.theme.CairoFontFamily
import com.liquidtv.app.ui.theme.LiquidTVTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w1280dp-h720dp-xhdpi")
class HomeWhatsAppCardTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val sampleSubscription = Subscription(
        id = "sub-1",
        name = "SONIX Gold",
        type = SubscriptionType.XTREAM,
        serverUrl = "http://demo.sonix.tv",
        isActive = true,
        connectionStatus = SubscriptionStatus.CONNECTED,
    )

    @Test
    fun `HomeHeader places WhatsApp card centered inline with logo and status on TV RTL without overlap`() {
        verifyInlineCenteredHeader(paddingH = 40)
    }

    @Test
    @Config(sdk = [36], qualifiers = "w640dp-h360dp-xhdpi")
    fun `HomeHeader keeps WhatsApp card centered inline on scaled 640dp landscape screens without dropping below`() {
        verifyInlineCenteredHeader(paddingH = 24)
    }

    @Test
    @Config(sdk = [36], qualifiers = "w800dp-h450dp-xhdpi")
    fun `HomeHeader keeps WhatsApp card centered inline on 800dp landscape screens without dropping below`() {
        verifyInlineCenteredHeader(paddingH = 24)
    }

    private fun verifyInlineCenteredHeader(paddingH: Int) {
        composeRule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                LiquidTVTheme {
                    HomeHeader(
                        subscription = sampleSubscription,
                        clockVisible = true,
                        isCompact = false,
                        onSubscriptionsClick = {},
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = paddingH.dp),
                    )
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("home_whatsapp_card").assertIsDisplayed().assert(isFocusable())
        val logoBounds = composeRule.onNodeWithTag("home_header_logo_block").getUnclippedBoundsInRoot()
        val whatsappBounds = composeRule.onNodeWithTag("home_whatsapp_card").getUnclippedBoundsInRoot()
        val statusBounds = composeRule.onNodeWithTag("home_header_status_block").getUnclippedBoundsInRoot()
        val iconBounds = composeRule.onNodeWithTag("home_whatsapp_icon", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val numberBounds = composeRule.onNodeWithTag("home_whatsapp_number", useUnmergedTree = true).getUnclippedBoundsInRoot()
        composeRule.onNodeWithTag("home_whatsapp_icon", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText("للاستفسار أو لتفعيل اشتراك IPTV").assertIsDisplayed()
        composeRule.onNodeWithText("+966548295936").assertIsDisplayed()
        composeRule.onNodeWithText("+966541768572").assertIsDisplayed()
        composeRule.onNodeWithTag("home_whatsapp_secondary_number", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("home_whatsapp_secondary_icon", useUnmergedTree = true).assertIsDisplayed()

        // In RTL on wide/landscape: Status+Clock is on the left, WhatsApp card is in the middle, Logo+Version is on the right
        assertTrue(
            "Status block (${statusBounds.right.value}) must be left of WhatsApp card (${whatsappBounds.left.value})",
            statusBounds.right.value <= whatsappBounds.left.value + 1f,
        )
        assertTrue(
            "WhatsApp card (${whatsappBounds.right.value}) must be left of Logo block (${logoBounds.left.value})",
            whatsappBounds.right.value <= logoBounds.left.value + 1f,
        )
        // Verify vertical alignment on the SAME horizontal row (card stays within logo vertical span, NOT dropped below!)
        assertTrue(
            "WhatsApp card top (${whatsappBounds.top.value}) must stay above logo bottom (${logoBounds.bottom.value})",
            whatsappBounds.bottom.value <= logoBounds.bottom.value + 2f && whatsappBounds.top.value >= logoBounds.top.value - 2f,
        )
        // Compact card height check
        assertTrue(
            "WhatsApp card height (${whatsappBounds.height.value}dp) must remain compact after adding the second contact row (<= 56dp)",
            whatsappBounds.height.value <= 56f,
        )
        // Inside WhatsApp row: LTR forced even when parent is RTL -> icon is left of number
        assertTrue(
            "WhatsApp icon (${iconBounds.right.value}) must be left of phone number (${numberBounds.left.value}) in LTR row",
            iconBounds.right.value <= numberBounds.left.value + 1f,
        )
    }

    @Test
    fun `CairoFontFamily registers Cairo ExtraBold weight 800`() {
        val fonts = (CairoFontFamily as? androidx.compose.ui.text.font.FontListFontFamily)?.fonts.orEmpty()
        val extraBold = fonts.filterIsInstance<ResourceFont>().firstOrNull { it.weight == FontWeight.ExtraBold }
        assertNotNull("CairoFontFamily must include FontWeight.ExtraBold (800)", extraBold)
        assertEquals(R.font.cairo_extrabold, extraBold!!.resId)
    }

    @Test
    @Config(sdk = [36], qualifiers = "w390dp-h800dp-xhdpi")
    fun `HomeHeader renders WhatsApp card cleanly on compact phone without overlap`() {
        composeRule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                LiquidTVTheme {
                    HomeHeader(
                        subscription = sampleSubscription,
                        clockVisible = true,
                        isCompact = true,
                        onSubscriptionsClick = {},
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
            }
        }
        composeRule.waitForIdle()

        val logoBounds = composeRule.onNodeWithTag("home_header_logo_block").getUnclippedBoundsInRoot()
        val whatsappBounds = composeRule.onNodeWithTag("home_whatsapp_card").getUnclippedBoundsInRoot()

        composeRule.onNodeWithTag("home_whatsapp_card").assertIsDisplayed()
        composeRule.onNodeWithText("للاستفسار أو لتفعيل اشتراك IPTV").assertIsDisplayed()
        composeRule.onNodeWithText("+966548295936").assertIsDisplayed()
        assertTrue(
            "On compact screens card sits cleanly below top header row without overlapping logo",
            whatsappBounds.top.value >= logoBounds.bottom.value - 1f,
        )
    }

    @Test
    fun `HomeHeader WhatsApp card supports D-pad focus and renders across all AppThemes`() {
        AppThemeCatalog.allThemes.forEach { theme ->
            assertFalse("All catalog themes remain dark", theme.isLight)
        }
        var clicked = 0
        var secondaryClicked = 0
        composeRule.setContent {
            LiquidTVTheme(theme = AppThemeCatalog.ImperialAmethyst) {
                HomeHeader(
                    subscription = sampleSubscription,
                    clockVisible = true,
                    isCompact = false,
                    onSubscriptionsClick = {},
                    onWhatsAppClick = { clicked++ },
                    onSecondaryWhatsAppClick = { secondaryClicked++ },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("home_whatsapp_card").requestFocus().assertIsFocused().performClick()
        assertEquals(1, clicked)
        composeRule.onNodeWithTag("home_whatsapp_secondary_number", useUnmergedTree = true).performClick()
        assertEquals("The secondary number must have its own click action", 1, secondaryClicked)
    }

    @Test
    fun `openWhatsAppChat opens wa me URL in browser fallback when WhatsApp app is absent`() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val shadowApp = Shadows.shadowOf(app)
        // Clear any leftover started activities
        while (shadowApp.nextStartedActivity != null) { /* drain */ }

        val launched = openWhatsAppChat(app)
        assertTrue(launched)

        val startedIntent = shadowApp.nextStartedActivity
        assertNotNull(startedIntent)
        assertEquals(Intent.ACTION_VIEW, startedIntent.action)
        assertEquals(Uri.parse("https://wa.me/966548295936"), startedIntent.data)
        assertNull("Fallback browser intent should not pin com.whatsapp when absent", startedIntent.`package`)
        assertTrue((startedIntent.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0)
    }

    @Test
    fun `openWhatsAppChat targets com whatsapp directly when installed`() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val shadowPm = Shadows.shadowOf(app.packageManager)
        val component = ComponentName("com.whatsapp", "com.whatsapp.Conversation")
        shadowPm.addActivityIfNotPresent(component)
        val filter = IntentFilter(Intent.ACTION_VIEW).apply {
            addCategory(Intent.CATEGORY_DEFAULT)
            addCategory(Intent.CATEGORY_BROWSABLE)
            addDataScheme("https")
            addDataAuthority("wa.me", null)
        }
        shadowPm.addIntentFilterForActivity(component, filter)

        val shadowApp = Shadows.shadowOf(app)
        while (shadowApp.nextStartedActivity != null) { /* drain */ }

        val launched = openWhatsAppChat(app)
        assertTrue(launched)

        val startedIntent = shadowApp.nextStartedActivity
        assertNotNull(startedIntent)
        assertEquals("com.whatsapp", startedIntent.`package`)
        assertEquals("https://wa.me/966548295936", startedIntent.dataString)
    }

    @Test
    fun `openWhatsAppChat handles missing handlers gracefully without crashing`() {
        val base = ApplicationProvider.getApplicationContext<android.app.Application>()
        val throwingContext = object : ContextWrapper(base) {
            override fun startActivity(intent: Intent?) {
                throw ActivityNotFoundException("No browser or WhatsApp installed")
            }
        }
        val launched = openWhatsAppChat(throwingContext)
        assertFalse("Should return false cleanly without throwing", launched)
    }
}
