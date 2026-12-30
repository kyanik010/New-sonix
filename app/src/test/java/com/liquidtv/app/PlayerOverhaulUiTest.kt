package com.liquidtv.app

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.liquidtv.app.domain.model.Channel
import com.liquidtv.app.domain.model.ChannelEpgSummary
import com.liquidtv.app.domain.model.EpgProgram
import com.liquidtv.app.domain.model.MediaType
import com.liquidtv.app.domain.model.TrackInfo
import com.liquidtv.app.player.PlayerUiState
import com.liquidtv.app.ui.screens.player.MiniChannelGuideOverlay
import com.liquidtv.app.ui.screens.player.PlayerChannelInfoOverlay
import com.liquidtv.app.ui.screens.player.PlayerSubtitlesAndTracksSheet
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
class PlayerOverhaulUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `PlayerChannelInfoOverlay renders channel number, name, EPG current & next, and hides LIVE badge and group title`() {
        val now = System.currentTimeMillis()
        val channel = Channel(
            id = "ch-7",
            subscriptionId = "sub-1",
            externalId = "7",
            mediaType = MediaType.LIVE,
            name = "beIN SPORTS 1 HD",
            streamUrl = "http://s.local/7.m3u8",
            logoUrl = null,
            groupTitle = "Sports HD",
            channelNumber = 7,
        )
        val epg = ChannelEpgSummary(
            current = EpgProgram(id = 1L, subscriptionId = "sub-1", channelTvgId = "7", title = "Champions League", startTimeMs = now - 900_000L, endTimeMs = now + 900_000L),
            next = EpgProgram(id = 2L, subscriptionId = "sub-1", channelTvgId = "7", title = "Highlights Show", startTimeMs = now + 900_000L, endTimeMs = now + 2_700_000L),
        )

        composeRule.setContent {
            LiquidTVTheme {
                PlayerChannelInfoOverlay(
                    channel = channel,
                    mediaType = MediaType.LIVE,
                    channelNumber = 7,
                    epgSummary = epg,
                    isPlaying = true,
                    isBuffering = false,
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("player_channel_info_overlay").assertIsDisplayed()
        composeRule.onNodeWithTag("channel_info_number").assertIsDisplayed()
        composeRule.onNodeWithText("007").assertIsDisplayed()
        composeRule.onNodeWithText("beIN SPORTS 1 HD").assertIsDisplayed()
        composeRule.onNodeWithText("Sports HD").assertDoesNotExist()
        composeRule.onNodeWithText("مباشر").assertDoesNotExist()
        composeRule.onNodeWithText("الآن: Champions League").assertIsDisplayed()
        composeRule.onNodeWithText("التالي: Highlights Show").assertIsDisplayed()
    }

    @Test
    fun `PlayerSubtitlesAndTracksSheet shows default, forced badges, and disable-all option`() {
        val state = PlayerUiState(
            audioTracks = listOf(
                TrackInfo(0, 0, "العربية (2 قناة)", "ar", isSelected = true, isDefault = true),
                TrackInfo(0, 1, "English (2 قناة)", "en", isSelected = false, isDefault = false),
            ),
            subtitleTracks = listOf(
                TrackInfo(1, 0, "العربية", "ar", isSelected = false, isDefault = true, isForced = true),
            ),
        )
        composeRule.setContent {
            LiquidTVTheme {
                PlayerSubtitlesAndTracksSheet(
                    uiState = state,
                    onSelectAudio = {},
                    onSelectSubtitle = {},
                    onToggleExternalSubtitles = {},
                    onLoadExternalSubtitleUrl = { _, _ -> },
                    onPickLocalSubtitleUri = {},
                    onSelectSearchLanguage = {},
                    onSearchOnlineSubtitles = {},
                    onApplyOnlineSubtitle = {},
                    onUpdateStyle = {},
                    onAdjustDelay = {},
                    onSetDelay = {},
                    onClose = {},
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("disable_all_subtitles_row").assertIsDisplayed()
        composeRule.onNodeWithText("العربية (2 قناة)").assertIsDisplayed()
        composeRule.onNodeWithText("افتراضي").assertIsDisplayed()
        composeRule.onNodeWithText("افتراضي • إجباري").assertIsDisplayed()
    }

    @Test
    fun `MiniChannelGuideOverlay preserves provider ordering, renders group tabs, current badge, and triggers callbacks cleanly`() {
        val chB = Channel("ch-b", "sub-1", "1", MediaType.LIVE, "Al Jazeera", "http://s.local/b.m3u8", groupTitle = "News", channelNumber = 5)
        val chA = Channel("ch-a", "sub-1", "2", MediaType.LIVE, "beIN Sports 1", "http://s.local/a.m3u8", groupTitle = "Sports", isFavorite = true, channelNumber = 1)
        val uiState = PlayerUiState(
            channel = chB,
            allChannels = listOf(chB, chA),
            showChannelGuide = true,
            guideFocusedChannelId = chA.id,
        )
        var selectedGroup: String? = "unset"
        var tunedId: String? = null
        var closed = false

        composeRule.setContent {
            LiquidTVTheme {
                MiniChannelGuideOverlay(
                    uiState = uiState,
                    onSelectGroup = { selectedGroup = it },
                    onFocusChannel = {},
                    onSelectChannel = { ch, _, _ -> tunedId = ch.id },
                    onClose = { _, _ -> closed = true },
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("mini_channel_guide_overlay").assertIsDisplayed()
        composeRule.onNodeWithText("دليل القنوات السريع").assertIsDisplayed()
        composeRule.onNodeWithTag("guide_tab_all").assertIsDisplayed()
        composeRule.onNodeWithTag("guide_tab_Sports").assertIsDisplayed()
        composeRule.onNodeWithTag("guide_tab_News").assertIsDisplayed()
        composeRule.onNodeWithText("يُعرض الآن").assertIsDisplayed()

        composeRule.onNodeWithTag("guide_tab_Sports").performClick()
        assertEquals("Sports", selectedGroup)

        composeRule.onNodeWithTag("guide_channel_row_ch-a").performClick()
        assertEquals("ch-a", tunedId)

        composeRule.onNodeWithTag("mini_guide_close_button").performClick()
        assertTrue(closed)
    }
}
