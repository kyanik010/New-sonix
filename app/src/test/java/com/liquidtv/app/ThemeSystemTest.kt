package com.liquidtv.app

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.liquidtv.app.data.datastore.UserPreferencesDataStore
import com.liquidtv.app.domain.model.Category
import com.liquidtv.app.domain.model.Channel
import com.liquidtv.app.domain.model.ChannelEpgSummary
import com.liquidtv.app.domain.model.Country
import com.liquidtv.app.domain.model.EpisodeItem
import com.liquidtv.app.domain.model.Language
import com.liquidtv.app.domain.model.MediaType
import com.liquidtv.app.domain.model.PlaylistInfo
import com.liquidtv.app.domain.model.SeriesItem
import com.liquidtv.app.domain.model.Subscription
import com.liquidtv.app.domain.model.SubscriptionOrigin
import com.liquidtv.app.domain.model.UserPreferences
import com.liquidtv.app.domain.repository.ChannelRepository
import com.liquidtv.app.domain.repository.SubscriptionRepository
import com.liquidtv.app.ui.screens.settings.SettingsScreen
import com.liquidtv.app.ui.screens.settings.SettingsViewModel
import com.liquidtv.app.ui.theme.AppTheme
import com.liquidtv.app.ui.theme.AppThemeCatalog
import com.liquidtv.app.ui.theme.LiquidColors
import com.liquidtv.app.ui.theme.LiquidTVTheme
import com.liquidtv.app.updater.AppUpdateManager
import com.liquidtv.app.updater.AppUpdateViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.max
import kotlin.math.min

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w1280dp-h720dp-xhdpi")
class ThemeSystemTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var context: Context
    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        context = ApplicationProvider.getApplicationContext()
        runBlocking {
            UserPreferencesDataStore(context).setAppTheme(AppThemeCatalog.DEFAULT_THEME_ID)
        }
    }

    @After
    fun tearDown() {
        runBlocking {
            UserPreferencesDataStore(context).setAppTheme(AppThemeCatalog.DEFAULT_THEME_ID)
        }
        Dispatchers.resetMain()
    }

    @Test
    fun `AppThemeCatalog exposes strictly the 5 SONIX themes with exact IDs names order default and HEX tokens`() {
        val themes = AppThemeCatalog.allThemes
        assertEquals(5, themes.size)
        assertEquals(listOf(1, 2, 3, 4, 5), themes.map { it.sortOrder })
        assertTrue(themes.all { it.isActive })
        assertTrue(themes.all { !it.isLight })
        assertEquals(listOf("azure"), themes.filter { it.isDefault }.map { it.id })
        assertEquals("azure", AppThemeCatalog.DEFAULT_THEME_ID)
        assertEquals("azure", AppThemeCatalog.defaultTheme.id)

        val expectedIds = listOf("azure", "cobalt", "night", "steel", "carbon")
        assertEquals(expectedIds, themes.map { it.id })

        val expectedNames = mapOf(
            "azure" to ("أزور" to "Azure"),
            "cobalt" to ("كوبالت" to "Cobalt"),
            "night" to ("نايت" to "Night"),
            "steel" to ("ستيل" to "Steel"),
            "carbon" to ("كاربون" to "Carbon"),
        )
        themes.forEach { theme ->
            assertEquals("Name mismatch for ${theme.id}", expectedNames.getValue(theme.id), theme.arabicName to theme.englishName)
        }

        val expectedHexTokens = mapOf(
            "azure" to listOf(
                0xFF060E1A, 0xFF0D1828, 0xFF132236, 0xFF1B2E47,
                0xFF3B82F6, 0xFF60A5FA, 0xFFFFFFFF, 0xFFEFF5FB,
                0xFF7E92A9, 0xFF4F6075, 0xFF1A2B41, 0xFF263C56,
            ),
            "cobalt" to listOf(
                0xFF030710, 0xFF080F1C, 0xFF0D1928, 0xFF122340,
                0xFF1D7FF5, 0xFF4DA0FF, 0xFFFFFFFF, 0xFFEDF3FA,
                0xFF6E87A0, 0xFF3F566E, 0xFF132338, 0xFF1F3654,
            ),
            "night" to listOf(
                0xFF040810, 0xFF0A1220, 0xFF0F1A2E, 0xFF16263F,
                0xFFBAE6FD, 0xFFE0F2FE, 0xFF0A1220, 0xFFF0F9FF,
                0xFF7891A8, 0xFF485A6E, 0xFF142338, 0xFF203653,
            ),
            "steel" to listOf(
                0xFF0B1015, 0xFF121922, 0xFF1A2330, 0xFF243040,
                0xFF6B8CAE, 0xFF8FAECB, 0xFFFFFFFF, 0xFFE5EBF1,
                0xFF8294A5, 0xFF556373, 0xFF212D3A, 0xFF2F3E4F,
            ),
            "carbon" to listOf(
                0xFF0A0A0A, 0xFF141414, 0xFF1C1C1E, 0xFF28282B,
                0xFFE4E4E7, 0xFFFFFFFF, 0xFF0A0A0A, 0xFFF5F5F7,
                0xFF8E8E93, 0xFF5A5A5F, 0xFF26262A, 0xFF3A3A3F,
            ),
        )

        themes.forEach { theme ->
            val p = theme.palette
            val actual = listOf(
                p.background, p.surface, p.card, p.card2,
                p.accent, p.accent2, p.onAccent, p.text,
                p.muted, p.muted2, p.border, p.border2,
            ).map { it.toArgb() }
            val expected = expectedHexTokens.getValue(theme.id).map { it.toInt() }
            assertEquals("Exact HEX token mismatch for ${theme.id}", expected, actual)

            // Verify functional palette mapping aliases
            assertEquals(p.surface, p.panel)
            assertEquals(p.card2, p.selected)
            assertEquals(p.muted, p.textSecondary)
            assertEquals(p.accent2, p.focus)
            assertEquals(p.accent2, p.accentText)

            // Verify functional semantic status colors remain intact
            assertEquals(LiquidColors.ErrorRed.toArgb(), p.danger.toArgb())
            assertEquals(LiquidColors.SuccessGreen.toArgb(), p.success.toArgb())
            assertEquals(LiquidColors.WarningAmber.toArgb(), p.warning.toArgb())
        }
    }

    @Test
    fun `No legacy theme IDs exist in AppThemeCatalog and resolve falls back safely to Azure`() {
        val legacyIds = listOf(
            "royal-navy",
            "celestial-cyan",
            "ruby-velvet",
            "pearl-marble",
            "emerald-palace",
            "midnight-sapphire",
            "carrara-marble",
            "imperial-amethyst",
            "imperial-bronze",
            "black-onyx",
        )
        val activeIds = AppThemeCatalog.allThemes.map { it.id }.toSet()
        legacyIds.forEach { legacyId ->
            assertFalse("Legacy theme $legacyId must not exist in catalog", legacyId in activeIds)
            assertEquals("azure", AppThemeCatalog.resolve(legacyId).id)
        }
        assertEquals("azure", AppThemeCatalog.resolve(null).id)
        assertEquals("azure", AppThemeCatalog.resolve("   ").id)
        assertEquals("azure", AppThemeCatalog.resolve("unknown-theme").id)
    }

    @Test
    fun `All 5 themes preserve strong text and functional contrast`() {
        AppThemeCatalog.allThemes.forEach { theme ->
            val p = theme.palette
            assertTrue("${theme.id}: text on background", contrastRatio(p.text, p.background) >= 4.5f)
            assertTrue("${theme.id}: text on surface", contrastRatio(p.text, p.surface) >= 4.5f)
            assertTrue("${theme.id}: text on card", contrastRatio(p.text, p.card) >= 4.5f)
            assertTrue("${theme.id}: text on card2", contrastRatio(p.text, p.card2) >= 4.5f)
            assertTrue("${theme.id}: muted on card", contrastRatio(p.muted, p.card) >= 4.5f)
            assertTrue("${theme.id}: accent2 on card", contrastRatio(p.accent2, p.card) >= 4.5f)
            assertTrue("${theme.id}: accent2 on background", contrastRatio(p.accent2, p.background) >= 4.5f)
            assertTrue("${theme.id}: onAccent on accent", contrastRatio(p.onAccent, p.accent) >= 3.5f)
            assertTrue("${theme.id}: onDanger on danger", contrastRatio(p.onDanger, p.danger) >= 4.5f)
            assertTrue("${theme.id}: onSuccess on success", contrastRatio(p.onSuccess, p.success) >= 4.5f)
        }
    }

    @Test
    fun `UserPreferencesDataStore persists all 5 themes independently and recovers safely from legacy IDs`() = runTest {
        val store = UserPreferencesDataStore(context)

        assertEquals("azure", UserPreferences().appTheme)
        assertEquals("azure", store.getAppTheme().first())
        val initialAmbient = store.getAmbientTheme().first()

        AppThemeCatalog.allThemes.forEach { theme ->
            store.setAppTheme(theme.id)
            val prefs = store.userPreferences.first()
            assertEquals(theme.id, prefs.appTheme)
            assertEquals(initialAmbient, prefs.theme)
        }

        // Legacy or corrupted IDs safely fall back to Azure without clearing other settings
        store.setAppTheme("midnight-sapphire")
        assertEquals("azure", store.getAppTheme().first())
        assertEquals(initialAmbient, store.getAmbientTheme().first())

        store.setAppTheme("emerald-palace")
        assertEquals("azure", store.getAppTheme().first())

        // Restoring saved selection across fresh DataStore instances
        store.setAppTheme("night")
        val freshStoreInstance = UserPreferencesDataStore(context)
        assertEquals("night", freshStoreInstance.getAppTheme().first())
        assertEquals("night", freshStoreInstance.userPreferences.first().appTheme)

        store.setAppTheme(AppThemeCatalog.DEFAULT_THEME_ID)
    }

    @Test
    fun `Settings Themes section displays only the 5 themes and switches global AppTheme immediately`() {
        val store = UserPreferencesDataStore(context)
        runBlocking {
            store.setAppTheme(AppThemeCatalog.DEFAULT_THEME_ID)
        }

        val settingsVm = SettingsViewModel(
            context = context,
            userPreferencesRepository = store,
            channelRepository = StubChannelRepository(),
            subscriptionRepository = StubSubscriptionRepository(),
        )
        val updateVm = AppUpdateViewModel(AppUpdateManager(context, OkHttpClient(), store), store)

        var activeThemeId = ""
        var activeIsLight = false
        var activeBgArgb = 0

        composeRule.setContent {
            val prefs by store.userPreferences.collectAsState(initial = UserPreferences())
            val resolvedTheme = AppThemeCatalog.resolve(prefs.appTheme)
            LiquidTVTheme(theme = resolvedTheme) {
                activeThemeId = AppTheme.current.id
                activeIsLight = AppTheme.current.isLight
                activeBgArgb = AppTheme.colors.background.toArgb()

                Box(Modifier.width(1080.dp).height(700.dp)) {
                    SettingsScreen(
                        viewModel = settingsVm,
                        updateViewModel = updateVm,
                    )
                }
            }
        }

        composeRule.waitUntil(timeoutMillis = 5_000) { activeThemeId == "azure" }
        composeRule.waitForIdle()
        assertEquals("azure", activeThemeId)
        assertFalse(activeIsLight)
        assertEquals(0xFF060E1A.toInt(), activeBgArgb)

        composeRule.onNodeWithTag("settings_section_themes").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("الثيم المفعّل حالياً", substring = true).assertIsDisplayed()

        // Legacy theme cards must not exist
        composeRule.onAllNodesWithTag("theme_card_midnight-sapphire").fetchSemanticsNodes().let {
            assertTrue(it.isEmpty())
        }
        composeRule.onAllNodesWithTag("theme_card_emerald-palace").fetchSemanticsNodes().let {
            assertTrue(it.isEmpty())
        }

        // Switch to Cobalt
        composeRule.onNodeWithTag("settings_content_list")
            .performScrollToNode(hasTestTag("theme_card_cobalt"))
        composeRule.onNodeWithTag("theme_card_cobalt").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            activeThemeId == "cobalt" && settingsVm.uiState.value.appTheme == "cobalt"
        }
        composeRule.waitForIdle()
        assertEquals(0xFF030710.toInt(), activeBgArgb)
        composeRule.onNodeWithTag("theme_card_cobalt").assertIsDisplayed().assertIsSelected()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag("theme_active_badge_cobalt", useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }

        // Switch to Night
        composeRule.onNodeWithTag("settings_content_list")
            .performScrollToNode(hasTestTag("theme_card_night"))
        composeRule.onNodeWithTag("theme_card_night").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            activeThemeId == "night" && settingsVm.uiState.value.appTheme == "night"
        }
        composeRule.waitForIdle()
        assertEquals(0xFF040810.toInt(), activeBgArgb)
        composeRule.onNodeWithTag("theme_card_night").assertIsDisplayed().assertIsSelected()

        // Switch to Carbon
        composeRule.onNodeWithTag("settings_content_list")
            .performScrollToNode(hasTestTag("theme_card_carbon"))
        composeRule.onNodeWithTag("theme_card_carbon").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            activeThemeId == "carbon" && settingsVm.uiState.value.appTheme == "carbon"
        }
        composeRule.waitForIdle()
        assertEquals(0xFF0A0A0A.toInt(), activeBgArgb)
        composeRule.onNodeWithTag("theme_card_carbon").assertIsDisplayed().assertIsSelected()

        // Switch to Steel
        composeRule.onNodeWithTag("settings_content_list")
            .performScrollToNode(hasTestTag("theme_card_steel"))
        composeRule.onNodeWithTag("theme_card_steel").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            activeThemeId == "steel" && settingsVm.uiState.value.appTheme == "steel"
        }
        composeRule.waitForIdle()
        assertEquals(0xFF0B1015.toInt(), activeBgArgb)
        composeRule.onNodeWithTag("theme_card_steel").assertIsDisplayed().assertIsSelected()
    }

    private fun contrastRatio(fg: Color, bg: Color): Float {
        val l1 = fg.luminance()
        val l2 = bg.luminance()
        val lighter = max(l1, l2)
        val darker = min(l1, l2)
        return (lighter + 0.05f) / (darker + 0.05f)
    }
}

private class StubSubscriptionRepository : SubscriptionRepository {
    override val allSubscriptions: Flow<List<Subscription>> = flowOf(emptyList())
    override val activeSubscription: Flow<Subscription?> = flowOf(null)
    override val syncInfo: Flow<PlaylistInfo> = flowOf(PlaylistInfo())
    override suspend fun getActiveSubscriptionOnce(): Subscription? = null
    override suspend fun getSubscriptionById(id: String): Subscription? = null
    override suspend fun hasAnySubscription(): Boolean = false
    override suspend fun addOrUpdateXtreamSubscription(
        existingId: String?,
        displayName: String,
        serverUrl: String,
        username: String,
        password: String,
        origin: SubscriptionOrigin,
        panelServerId: String?,
        panelServerName: String?,
        activate: Boolean,
    ): Result<Subscription> = Result.failure(UnsupportedOperationException())

    override suspend fun activateSubscription(subscriptionId: String): Result<Unit> = Result.success(Unit)
    override suspend fun syncSubscription(subscriptionId: String): Result<Unit> = Result.success(Unit)
    override suspend fun syncActiveSubscription(): Result<Unit> = Result.success(Unit)
    override suspend fun syncActiveEpg(): Result<Unit> = Result.success(Unit)
    override suspend fun deleteSubscription(subscriptionId: String): Result<Unit> = Result.success(Unit)
    override suspend fun getDecryptedXtreamPassword(subscriptionId: String): String? = null
}

private class StubChannelRepository : ChannelRepository {
    override fun getAllChannels(): Flow<List<Channel>> = flowOf(emptyList())
    override fun getMovies(): Flow<List<Channel>> = flowOf(emptyList())
    override fun getSeries(): Flow<List<SeriesItem>> = flowOf(emptyList())
    override fun getSeriesById(seriesId: String): Flow<SeriesItem?> = flowOf(null)
    override fun getEpisodesForSeries(seriesId: String): Flow<List<EpisodeItem>> = flowOf(emptyList())
    override suspend fun loadSeriesDetails(seriesId: String): Result<Unit> = Result.success(Unit)
    override fun getFavoriteChannels(): Flow<List<Channel>> = flowOf(emptyList())
    override fun getRecentlyWatched(): Flow<List<Channel>> = flowOf(emptyList())
    override fun getChannelsByCategory(category: String, mediaType: MediaType): Flow<List<Channel>> = flowOf(emptyList())
    override fun getChannelsByLanguage(language: String): Flow<List<Channel>> = flowOf(emptyList())
    override fun getChannelsByCountry(country: String): Flow<List<Channel>> = flowOf(emptyList())
    override fun searchChannels(query: String): Flow<List<Channel>> = flowOf(emptyList())
    override fun searchSeries(query: String): Flow<List<SeriesItem>> = flowOf(emptyList())
    override fun getAllCategories(mediaType: MediaType): Flow<List<Category>> = flowOf(emptyList())
    override fun getAllLanguages(): Flow<List<Language>> = flowOf(emptyList())
    override fun getAllCountries(): Flow<List<Country>> = flowOf(emptyList())
    override fun getLockedCategoryNames(): Flow<Set<String>> = flowOf(emptySet())
    override suspend fun setCategoryLocked(categoryName: String, locked: Boolean) = Unit
    override suspend fun getChannelById(id: String): Channel? = null
    override suspend fun getEpisodeById(episodeId: String): EpisodeItem? = null
    override suspend fun toggleFavorite(channelId: String) = Unit
    override suspend fun toggleSeriesFavorite(seriesId: String) = Unit
    override suspend fun recordWatch(channelId: String, positionMs: Long, durationMs: Long) = Unit
    override suspend fun recordEpisodeWatch(episodeId: String, positionMs: Long, durationMs: Long) = Unit
    override suspend fun updateResumePosition(itemId: String, mediaType: MediaType, positionMs: Long) = Unit
    override fun observeChannelEpg(channel: Channel): Flow<ChannelEpgSummary> = flowOf(ChannelEpgSummary())
    override suspend fun fetchShortEpgIfNeeded(channel: Channel): ChannelEpgSummary = ChannelEpgSummary()
    override suspend fun refreshPlaylists(): Result<Unit> = Result.success(Unit)
    override suspend fun clearWatchHistory() = Unit
    override fun getPlaylistInfo(): Flow<PlaylistInfo> = flowOf(PlaylistInfo())
}
