package com.liquidtv.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import com.liquidtv.app.domain.model.AudioBrandFilter
import com.liquidtv.app.domain.model.AudioChannelBrand
import com.liquidtv.app.domain.model.ExternalAudioChannel
import com.liquidtv.app.domain.model.ExternalAudioSourceType
import com.liquidtv.app.domain.model.ExternalAudioSyncStage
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

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w1280dp-h720dp-xhdpi")
class ExternalAudioTvRemoteNavigationTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun sampleState(
        isLoadingAddonCatalog: Boolean = false,
        isLoadingCatalog: Boolean = false,
        addonSyncStage: ExternalAudioSyncStage = ExternalAudioSyncStage.IDLE,
        addonSyncStageMessage: String? = null,
        addonAudioError: String? = null,
        syncStage: ExternalAudioSyncStage = ExternalAudioSyncStage.IDLE,
        syncStageMessage: String? = null,
        catalogError: String? = null,
        selectedFilter: AudioBrandFilter = AudioBrandFilter.AUDIO_ADDONS,
    ): ExternalAudioUiState {
        val addonChannel = ExternalAudioChannel(
            id = "addon:1",
            name = "Addon BEIN SPORTS 1 4K",
            number = "1",
            streamUrl = "",
            brand = AudioChannelBrand.BEIN_SPORTS,
            categoryName = "Audio Addons • Arabia",
            sourceType = ExternalAudioSourceType.ADDON,
        )
        val m3uChannel = ExternalAudioChannel(
            id = "http://m3u/1.m3u8",
            name = "M3U beIN SPORTS 1 HD",
            number = "2",
            streamUrl = "http://m3u/1.m3u8",
            brand = AudioChannelBrand.BEIN_SPORTS,
            categoryName = "beIN SPORTS",
            sourceType = ExternalAudioSourceType.M3U,
        )
        return ExternalAudioUiState(
            isSheetVisible = true,
            channels = listOf(m3uChannel),
            addonChannels = listOf(addonChannel),
            addonAudioInstalled = true,
            addonAudioEnabled = true,
            isLoadingAddonCatalog = isLoadingAddonCatalog,
            isLoadingCatalog = isLoadingCatalog,
            addonSyncStage = addonSyncStage,
            addonSyncStageMessage = addonSyncStageMessage,
            addonAudioError = addonAudioError,
            syncStage = syncStage,
            syncStageMessage = syncStageMessage,
            catalogError = catalogError,
            selectedBrandFilter = selectedFilter,
        )
    }

    private fun renderSheet(
        stateProvider: () -> ExternalAudioUiState,
        onSyncAddonAudio: () -> Unit = {},
        onSyncM3uAudio: () -> Unit = {},
        onSelectBrandFilter: (AudioBrandFilter) -> Unit = {},
    ) {
        composeRule.setContent {
            LiquidTVTheme {
                ExternalAudioSheet(
                    state = stateProvider(),
                    onSelectChannel = {},
                    onDetachAudio = {},
                    onSyncAddonAudio = onSyncAddonAudio,
                    onSyncM3uAudio = onSyncM3uAudio,
                    onSearchQueryChange = {},
                    onSelectBrandFilter = onSelectBrandFilter,
                    onVolumeChange = {},
                    onToggleLoudnessBoost = {},
                    onAdjustSyncOffset = {},
                    onResetSyncOffset = {},
                    onClose = {},
                )
            }
        }
        composeRule.waitForIdle()
    }

    @Test
    fun `01 displays both independent sync rectangles in header with exact Arabic labels`() {
        renderSheet(stateProvider = { sampleState() })

        composeRule.onNodeWithTag("external_audio_sync_addons_button").assertIsDisplayed()
        composeRule.onNodeWithText("مزامنة Audio Addons").assertIsDisplayed()
        composeRule.onNodeWithTag("external_audio_sync_m3u_button").assertIsDisplayed()
        composeRule.onNodeWithText("مزامنة M3U").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithText("مزامنة الصوتيات", substring = true).fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun `02 reaches both sync buttons via D-pad Up, Left, Right navigation in RTL`() {
        renderSheet(stateProvider = { sampleState() })

        // Focus Audio Addons filter pill -> D-pad Up jumps to sync Addons button
        composeRule.onNodeWithTag("external_audio_filter_audio_addons")
            .performSemanticsAction(SemanticsActions.RequestFocus)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("external_audio_filter_audio_addons").assertIsFocused()
        composeRule.onNodeWithTag("external_audio_filter_audio_addons").performKeyInput {
            pressKey(Key.DirectionUp)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("external_audio_sync_addons_button").assertIsFocused()

        // D-pad Left moves in RTL to M3U sync button
        composeRule.onNodeWithTag("external_audio_sync_addons_button").performKeyInput {
            pressKey(Key.DirectionLeft)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("external_audio_sync_m3u_button").assertIsFocused()

        // D-pad Right moves back to Audio Addons sync button
        composeRule.onNodeWithTag("external_audio_sync_m3u_button").performKeyInput {
            pressKey(Key.DirectionRight)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("external_audio_sync_addons_button").assertIsFocused()
    }

    @Test
    fun `03 allows direct focus on both sync buttons`() {
        renderSheet(stateProvider = { sampleState() })

        composeRule.onNodeWithTag("external_audio_sync_addons_button")
            .performSemanticsAction(SemanticsActions.RequestFocus)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("external_audio_sync_addons_button").assertIsFocused()

        composeRule.onNodeWithTag("external_audio_sync_m3u_button")
            .performSemanticsAction(SemanticsActions.RequestFocus)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("external_audio_sync_m3u_button").assertIsFocused()
    }

    @Test
    fun `04 pressing OK Center on Audio Addons sync button triggers onSyncAddonAudio only`() {
        var addonCalls = 0
        var m3uCalls = 0
        renderSheet(
            stateProvider = { sampleState() },
            onSyncAddonAudio = { addonCalls++ },
            onSyncM3uAudio = { m3uCalls++ },
        )

        composeRule.onNodeWithTag("external_audio_sync_addons_button")
            .performSemanticsAction(SemanticsActions.RequestFocus)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("external_audio_sync_addons_button").performKeyInput {
            pressKey(Key.DirectionCenter)
        }
        composeRule.waitForIdle()

        assertEquals(1, addonCalls)
        assertEquals(0, m3uCalls)
    }

    @Test
    fun `05 pressing Enter Center on M3U sync button triggers onSyncM3uAudio only`() {
        var addonCalls = 0
        var m3uCalls = 0
        renderSheet(
            stateProvider = { sampleState() },
            onSyncAddonAudio = { addonCalls++ },
            onSyncM3uAudio = { m3uCalls++ },
        )

        composeRule.onNodeWithTag("external_audio_sync_m3u_button")
            .performSemanticsAction(SemanticsActions.RequestFocus)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("external_audio_sync_m3u_button").performKeyInput {
            pressKey(Key.Enter)
        }
        composeRule.waitForIdle()

        assertEquals(0, addonCalls)
        assertEquals(1, m3uCalls)
    }

    @Test
    fun `06 focuses only one sync button at a time when navigating with D-pad`() {
        renderSheet(stateProvider = { sampleState() })

        composeRule.onNodeWithTag("external_audio_sync_addons_button")
            .performSemanticsAction(SemanticsActions.RequestFocus)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("external_audio_sync_addons_button").assertIsFocused()
        composeRule.onNodeWithTag("external_audio_sync_m3u_button").assertIsNotFocused()
        composeRule.onNodeWithTag("external_audio_close_button").assertIsNotFocused()

        composeRule.onNodeWithTag("external_audio_sync_addons_button").performKeyInput {
            pressKey(Key.DirectionLeft)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("external_audio_sync_m3u_button").assertIsFocused()
        composeRule.onNodeWithTag("external_audio_sync_addons_button").assertIsNotFocused()
        composeRule.onNodeWithTag("external_audio_close_button").assertIsNotFocused()
    }

    @Test
    fun `07 preserves focus on focused sync button across loading, succeeded, and failed state changes`() {
        var uiState by mutableStateOf(sampleState())
        renderSheet(
            stateProvider = { uiState },
            onSyncAddonAudio = {
                uiState = sampleState(
                    isLoadingAddonCatalog = true,
                    addonSyncStage = ExternalAudioSyncStage.DOWNLOADING_PLAYLIST,
                    addonSyncStageMessage = "جارٍ مزامنة Audio Addons...",
                )
            },
        )

        composeRule.onNodeWithTag("external_audio_sync_addons_button")
            .performSemanticsAction(SemanticsActions.RequestFocus)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("external_audio_sync_addons_button").performKeyInput {
            pressKey(Key.DirectionCenter)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("external_audio_sync_addons_button").assertIsFocused()

        uiState = sampleState(
            isLoadingAddonCatalog = false,
            addonSyncStage = ExternalAudioSyncStage.SUCCEEDED,
            addonSyncStageMessage = "تمت مزامنة Audio Addons بنجاح",
        )
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("external_audio_sync_addons_button").assertIsFocused()

        uiState = sampleState(
            isLoadingAddonCatalog = false,
            addonSyncStage = ExternalAudioSyncStage.FAILED,
            addonSyncStageMessage = "فشلت مزامنة Audio Addons: خطأ شبكة",
            addonAudioError = "خطأ شبكة",
        )
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("external_audio_sync_addons_button").assertIsFocused()
    }

    @Test
    fun `08 allows moving focus to M3U sync button via D-pad and activating while Audio Addons is syncing`() {
        var m3uCalls = 0
        renderSheet(
            stateProvider = {
                sampleState(
                    isLoadingAddonCatalog = true,
                    addonSyncStage = ExternalAudioSyncStage.DOWNLOADING_PLAYLIST,
                    addonSyncStageMessage = "جارٍ مزامنة Audio Addons...",
                )
            },
            onSyncM3uAudio = { m3uCalls++ },
        )

        composeRule.onNodeWithTag("external_audio_sync_addons_button")
            .performSemanticsAction(SemanticsActions.RequestFocus)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("external_audio_sync_addons_button").assertIsFocused()

        composeRule.onNodeWithTag("external_audio_sync_addons_button").performKeyInput {
            pressKey(Key.DirectionLeft)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("external_audio_sync_m3u_button").assertIsFocused()

        composeRule.onNodeWithTag("external_audio_sync_m3u_button").performKeyInput {
            pressKey(Key.DirectionCenter)
        }
        composeRule.waitForIdle()
        assertEquals(1, m3uCalls)
    }

    @Test
    fun `09 blocks repeated OK Center presses during active sync without dropping focus`() {
        var addonCalls = 0
        var uiState by mutableStateOf(sampleState())
        renderSheet(
            stateProvider = { uiState },
            onSyncAddonAudio = {
                addonCalls++
                uiState = sampleState(
                    isLoadingAddonCatalog = true,
                    addonSyncStage = ExternalAudioSyncStage.DOWNLOADING_PLAYLIST,
                    addonSyncStageMessage = "جارٍ مزامنة Audio Addons...",
                )
            },
        )

        composeRule.onNodeWithTag("external_audio_sync_addons_button")
            .performSemanticsAction(SemanticsActions.RequestFocus)
        composeRule.waitForIdle()

        repeat(3) {
            composeRule.onNodeWithTag("external_audio_sync_addons_button").performKeyInput {
                pressKey(Key.DirectionCenter)
            }
            composeRule.waitForIdle()
        }

        assertEquals(1, addonCalls)
        composeRule.onNodeWithTag("external_audio_sync_addons_button").assertIsFocused()
    }

    @Test
    fun `10 enforces RTL button bounds alignment and isolates M3U HTTP 512 error from Audio Addons status`() {
        renderSheet(
            stateProvider = {
                sampleState(
                    addonSyncStage = ExternalAudioSyncStage.SUCCEEDED,
                    addonSyncStageMessage = "تمت مزامنة Audio Addons بنجاح",
                    syncStage = ExternalAudioSyncStage.FAILED,
                    syncStageMessage = "فشلت المزامنة: فشل جلب قائمة الصوتيات من الخادم (رمز 512)",
                    catalogError = "فشل جلب قائمة الصوتيات من الخادم (رمز 512)",
                    selectedFilter = AudioBrandFilter.AUDIO_ADDONS,
                )
            },
        )

        val addonsBtnBounds = composeRule.onNodeWithTag("external_audio_sync_addons_button").getUnclippedBoundsInRoot()
        val m3uBtnBounds = composeRule.onNodeWithTag("external_audio_sync_m3u_button").getUnclippedBoundsInRoot()
        val closeBtnBounds = composeRule.onNodeWithTag("external_audio_close_button").getUnclippedBoundsInRoot()

        // RTL visual layout: Audio Addons button is right of M3U button, which is right of Close button
        assertTrue(
            "Expected Addons sync button (${addonsBtnBounds.left.value}) right of M3U sync button (${m3uBtnBounds.right.value})",
            addonsBtnBounds.left.value >= m3uBtnBounds.right.value - 1f,
        )
        assertTrue(
            "Expected M3U sync button (${m3uBtnBounds.left.value}) right of Close button (${closeBtnBounds.right.value})",
            m3uBtnBounds.left.value >= closeBtnBounds.right.value - 1f,
        )

        // Independent alerts in control panel clearly identify source
        composeRule.onNodeWithTag("external_audio_addons_sync_status").assertIsDisplayed()
        composeRule.onNodeWithTag("external_audio_addons_sync_status").assert(hasText("Audio Addons:", substring = true))
        composeRule.onNodeWithTag("external_audio_m3u_sync_status").assertIsDisplayed()
        composeRule.onNodeWithTag("external_audio_m3u_sync_status").assert(hasText("512", substring = true))

        // Footer status badge on Audio Addons tab shows Audio Addons success and NEVER leaks M3U HTTP 512
        composeRule.onNodeWithTag("external_audio_sync_status_bar").assertIsDisplayed()
        composeRule.onNode(
            hasText("تمت مزامنة Audio Addons بنجاح", substring = true) and
                hasAnyAncestor(hasTestTag("external_audio_sync_status_bar")),
            useUnmergedTree = true,
        ).assertIsDisplayed()
        composeRule.onAllNodesWithText("512", substring = true).assertCountEquals(1)
    }
}
