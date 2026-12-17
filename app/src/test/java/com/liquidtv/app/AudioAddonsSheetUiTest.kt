package com.liquidtv.app

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.liquidtv.app.domain.model.AudioBrandFilter
import com.liquidtv.app.domain.model.AudioChannelBrand
import com.liquidtv.app.domain.model.ExternalAudioChannel
import com.liquidtv.app.domain.model.ExternalAudioSourceType
import com.liquidtv.app.domain.model.ExternalAudioUiState
import com.liquidtv.app.ui.screens.player.ExternalAudioSheet
import com.liquidtv.app.ui.theme.LiquidTVTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w1280dp-h720dp-xhdpi")
class AudioAddonsSheetUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `ExternalAudioSheet defaults to Audio Addons, removes ALL tab, orders tabs Audio Addons - beIN - ALWAN, and isolates sources`() {
        val m3uBein = ExternalAudioChannel(
            id = "http://m3u/1.m3u8",
            name = "M3U beIN SPORTS 1",
            number = "1",
            streamUrl = "http://m3u/1.m3u8",
            brand = AudioChannelBrand.BEIN_SPORTS,
            categoryName = "beIN M3U",
            sourceType = ExternalAudioSourceType.M3U,
        )
        val m3uAlwan = ExternalAudioChannel(
            id = "http://m3u/2.m3u8",
            name = "ALWAN 1 HD",
            number = "2",
            streamUrl = "http://m3u/2.m3u8",
            brand = AudioChannelBrand.ALWAN,
            categoryName = "ALWAN",
            sourceType = ExternalAudioSourceType.M3U,
        )
        val addonCh1 = ExternalAudioChannel(
            id = "addon:org.stremio.vavoo.clean:c1",
            name = "Addon BEIN SPORTS 1 4K",
            number = "1",
            streamUrl = "",
            brand = AudioChannelBrand.BEIN_SPORTS,
            categoryName = "Audio Addons • Arabia",
            sourceType = ExternalAudioSourceType.ADDON,
        )
        val addonCh2 = ExternalAudioChannel(
            id = "addon:org.stremio.vavoo.clean:c2",
            name = "Addon BEIN SPORTS 2 FHD",
            number = "2",
            streamUrl = "",
            brand = AudioChannelBrand.BEIN_SPORTS,
            categoryName = "Audio Addons • Arabia",
            sourceType = ExternalAudioSourceType.ADDON,
        )

        val defaultState = ExternalAudioUiState(
            isSheetVisible = true,
            channels = listOf(m3uBein, m3uAlwan),
            addonChannels = listOf(addonCh1, addonCh2),
            addonAudioInstalled = true,
            addonAudioEnabled = true,
        )
        assertEquals(AudioBrandFilter.AUDIO_ADDONS, defaultState.selectedBrandFilter)

        var selectedFilter = defaultState.selectedBrandFilter

        composeRule.setContent {
            val state = defaultState.copy(selectedBrandFilter = selectedFilter)
            LiquidTVTheme {
                ExternalAudioSheet(
                    state = state,
                    onSelectChannel = {},
                    onDetachAudio = {},
                    onSyncAddonAudio = {},
                    onSyncM3uAudio = {},
                    onSearchQueryChange = {},
                    onSelectBrandFilter = { selectedFilter = it },
                    onVolumeChange = {},
                    onToggleLoudnessBoost = {},
                    onAdjustSyncOffset = {},
                    onResetSyncOffset = {},
                    onClose = {},
                )
            }
        }

        composeRule.waitForIdle()
        // ALL tab is completely absent from UI
        assertTrue(composeRule.onAllNodesWithTag("external_audio_filter_all").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("الكل", substring = true).fetchSemanticsNodes().isEmpty())

        // Only 3 filter pills exist: Audio Addons, beIN, ALWAN
        composeRule.onNodeWithTag("external_audio_filter_audio_addons").assertIsDisplayed()
        composeRule.onNodeWithTag("external_audio_filter_bein_sports").assertIsDisplayed()
        composeRule.onNodeWithTag("external_audio_filter_alwan").assertIsDisplayed()
        composeRule.onNodeWithText("Audio Addons").assertIsDisplayed()
        composeRule.onNodeWithText("beIN").assertIsDisplayed()
        composeRule.onNodeWithText("ALWAN").assertIsDisplayed()

        // RTL visual order: Audio Addons (rightmost / 1st) -> beIN (2nd) -> ALWAN (3rd)
        val addonsBounds = composeRule.onNodeWithTag("external_audio_filter_audio_addons").getUnclippedBoundsInRoot()
        val beinBounds = composeRule.onNodeWithTag("external_audio_filter_bein_sports").getUnclippedBoundsInRoot()
        val alwanBounds = composeRule.onNodeWithTag("external_audio_filter_alwan").getUnclippedBoundsInRoot()
        assertTrue("Expected Audio Addons before beIN in RTL", addonsBounds.left.value >= beinBounds.right.value - 1f)
        assertTrue("Expected beIN before ALWAN in RTL", beinBounds.left.value >= alwanBounds.right.value - 1f)

        // Default open shows Addon channels and does not show M3U channels
        composeRule.onNodeWithText("Addon BEIN SPORTS 1 4K").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithText("M3U beIN SPORTS 1").fetchSemanticsNodes().isEmpty())

        // Accurate total count (2 M3U + 2 Addons = 4, no double counting)
        composeRule.onNodeWithText("4").assertIsDisplayed()

        // Switching to beIN and ALWAN triggers the expected filter selections
        composeRule.onNodeWithTag("external_audio_filter_bein_sports").performClick()
        assertEquals(AudioBrandFilter.BEIN_SPORTS, selectedFilter)

        composeRule.onNodeWithTag("external_audio_filter_alwan").performClick()
        assertEquals(AudioBrandFilter.ALWAN, selectedFilter)

        composeRule.onNodeWithTag("external_audio_filter_audio_addons").performClick()
        assertEquals(AudioBrandFilter.AUDIO_ADDONS, selectedFilter)
    }

    @Test
    fun `ExternalAudioSheet Audio Addons tab isolates state when viewing AUDIO_ADDONS filter`() {
        val m3uBein = ExternalAudioChannel(
            id = "http://m3u/1.m3u8",
            name = "M3U beIN SPORTS 1",
            number = "1",
            streamUrl = "http://m3u/1.m3u8",
            brand = AudioChannelBrand.BEIN_SPORTS,
            categoryName = "beIN M3U",
            sourceType = ExternalAudioSourceType.M3U,
        )
        val addonCh1 = ExternalAudioChannel(
            id = "addon:org.stremio.vavoo.clean:c1",
            name = "Addon BEIN SPORTS MAX",
            number = "1",
            streamUrl = "",
            brand = AudioChannelBrand.BEIN_SPORTS,
            categoryName = "Audio Addons • Arabia",
            sourceType = ExternalAudioSourceType.ADDON,
        )

        composeRule.setContent {
            LiquidTVTheme {
                ExternalAudioSheet(
                    state = ExternalAudioUiState(
                        isSheetVisible = true,
                        channels = listOf(m3uBein),
                        addonChannels = listOf(addonCh1),
                        addonAudioInstalled = true,
                        addonAudioEnabled = true,
                        selectedBrandFilter = AudioBrandFilter.AUDIO_ADDONS,
                    ),
                    onSelectChannel = {},
                    onDetachAudio = {},
                    onSyncAddonAudio = {},
                    onSyncM3uAudio = {},
                    onSearchQueryChange = {},
                    onSelectBrandFilter = {},
                    onVolumeChange = {},
                    onToggleLoudnessBoost = {},
                    onAdjustSyncOffset = {},
                    onResetSyncOffset = {},
                    onClose = {},
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithText("Addon BEIN SPORTS MAX").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithText("M3U beIN SPORTS 1").fetchSemanticsNodes().isEmpty())
    }
}
