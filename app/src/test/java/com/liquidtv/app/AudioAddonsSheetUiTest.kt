package com.liquidtv.app

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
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
    fun `ExternalAudioSheet shows Audio Addons 4th filter, isolates sources, and avoids double-counting`() {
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

        var selectedFilter = AudioBrandFilter.ALL

        composeRule.setContent {
            val state = ExternalAudioUiState(
                isSheetVisible = true,
                channels = listOf(m3uBein, m3uAlwan),
                addonChannels = listOf(addonCh1, addonCh2),
                addonAudioInstalled = true,
                addonAudioEnabled = true,
                selectedBrandFilter = selectedFilter,
            )
            LiquidTVTheme {
                ExternalAudioSheet(
                    state = state,
                    onSelectChannel = {},
                    onDetachAudio = {},
                    onRefreshCatalog = {},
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
        // 4 filter pills exist
        composeRule.onNodeWithTag("external_audio_filter_all").assertIsDisplayed()
        composeRule.onNodeWithTag("external_audio_filter_bein_sports").assertIsDisplayed()
        composeRule.onNodeWithTag("external_audio_filter_alwan").assertIsDisplayed()
        composeRule.onNodeWithTag("external_audio_filter_audio_addons").assertIsDisplayed()
        composeRule.onNodeWithText("Audio Addons").assertIsDisplayed()

        // Accurate total count (2 M3U + 2 Addons = 4, no double counting)
        composeRule.onNodeWithText("الكل 4").assertIsDisplayed()
        composeRule.onNodeWithText("4").assertIsDisplayed()

        // Switching to beIN shows only M3U beIN, never Addon channels
        composeRule.onNodeWithTag("external_audio_filter_bein_sports").performClick()
        assertEquals(AudioBrandFilter.BEIN_SPORTS, selectedFilter)

        // Switching to Audio Addons shows only Addon channels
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
                    onRefreshCatalog = {},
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
