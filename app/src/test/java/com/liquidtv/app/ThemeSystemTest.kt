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
import com.liquidtv.app.domain.repository.ChannelRepository
import com.liquidtv.app.domain.repository.SubscriptionRepository
import com.liquidtv.app.ui.screens.settings.SettingsScreen
import com.liquidtv.app.ui.screens.settings.SettingsViewModel
import com.liquidtv.app.ui.theme.AppTheme
import com.liquidtv.app.ui.theme.AppThemeCatalog
import com.liquidtv.app.ui.theme.LiquidTVTheme
import com.liquidtv.app.ui.theme.ThemeAtmosphere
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
    fun `AppThemeCatalog exposes all 10 premium dark themes with exact sort order default names and HEX tokens`() {
        val themes = AppThemeCatalog.allThemes
        assertEquals(10, themes.size)
        assertEquals((10..19).toList(), themes.map { it.sortOrder })
        assertTrue(themes.all { it.isActive })
        assertEquals(listOf("midnight-sapphire"), themes.filter { it.isDefault }.map { it.id })
        assertEquals("midnight-sapphire", AppThemeCatalog.DEFAULT_THEME_ID)
        assertEquals("midnight-sapphire", AppThemeCatalog.defaultTheme.id)

        val expectedIds = listOf(
            "royal-navy",
            "emerald-palace",
            "black-onyx",
            "ruby-velvet",
            "celestial-cyan",
            "imperial-amethyst",
            "carrara-marble",
            "imperial-bronze",
            "midnight-sapphire",
            "pearl-marble",
        )
        assertEquals(expectedIds, themes.map { it.id })
        assertEquals(10, themes.map { it.atmosphere }.toSet().size)
        assertEquals(
            setOf(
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
            ),
            ThemeAtmosphere.entries.map { it.slug }.toSet(),
        )

        val expectedNames = mapOf(
            "royal-navy" to ("الأوبسيديان الملكي" to "Royal Obsidian"),
            "celestial-cyan" to ("المحيط العميق" to "Deep Ocean"),
            "emerald-palace" to ("الغابة المخملية" to "Velvet Forest"),
            "imperial-amethyst" to ("الأرجواني الملكي" to "Royal Purple"),
            "ruby-velvet" to ("العقيق الدموي" to "Blood Garnet"),
            "carrara-marble" to ("التيتانيوم المتطور" to "Titanium Tech"),
            "black-onyx" to ("الشمبانيا الذهبية" to "Golden Champagne"),
            "imperial-bronze" to ("البترولي الفاخر" to "Luxury Petrol"),
            "pearl-marble" to ("الورد المخملي" to "Velvet Rose"),
            "midnight-sapphire" to ("النيلي الكهربائي" to "Electric Indigo"),
        )
        themes.forEach { theme ->
            assertEquals("Name mismatch for ${theme.id}", expectedNames.getValue(theme.id), theme.arabicName to theme.englishName)
        }

        // All ten app themes are dark; Ambient has its own independent preference.
        assertTrue(themes.all { !it.isLight })

        // Exact ARGB token verification for all ten palettes (Electric Indigo unchanged verbatim)
        val expectedHexTokens = mapOf(
            "royal-navy" to listOf(
                0xFF0B0D12, 0xFF141923, 0xFF07090D, 0xFF1C2230, 0xFFF4F6FA, 0xFFC5CDDC,
                0xFF8B96AB, 0xFF10131B, 0xFF171C27, 0xFF9AB4E8, 0xFF344057, 0xFFDCE6FA,
                0xFF263044, 0xFFF07381, 0xFF5CD19C, 0xFF24324D, 0xFF6F8CC7,
            ),
            "emerald-palace" to listOf(
                0xFF07100C, 0xFF11251C, 0xFF0A1912, 0xFF162F23, 0xFFF2FAF6, 0xFFBEDBCD,
                0xFF84A897, 0xFF0B1A13, 0xFF12271D, 0xFF4CC991, 0xFF2E5944, 0xFFB2F0D3,
                0xFF204433, 0xFFEC7A7F, 0xFF63D69A, 0xFF1A573C, 0xFF44B07F,
            ),
            "black-onyx" to listOf(
                0xFF0C0A08, 0xFF1E1912, 0xFF13100B, 0xFF262018, 0xFFFAF7F0, 0xFFDCD3C2,
                0xFFA39780, 0xFF14110D, 0xFF1E1913, 0xFFDFC086, 0xFF594A35, 0xFFF7E8C6,
                0xFF393023, 0xFFEC7D72, 0xFF70C999, 0xFF6E5631, 0xFFC7A66B,
            ),
            "ruby-velvet" to listOf(
                0xFF100709, 0xFF291016, 0xFF180A0D, 0xFF2D161C, 0xFFFDF3F4, 0xFFE2C2C7,
                0xFFAE888F, 0xFF180B0E, 0xFF251217, 0xFFE8687B, 0xFF63323E, 0xFFFFC2CB,
                0xFF45212A, 0xFFFF7082, 0xFF68CF9F, 0xFF6B2130, 0xFFC95065,
            ),
            "celestial-cyan" to listOf(
                0xFF050D1A, 0xFF0B2240, 0xFF08172E, 0xFF102744, 0xFFF0F8FF, 0xFFBDD8F0,
                0xFF80A3C4, 0xFF081529, 0xFF0D2038, 0xFF38C2EB, 0xFF244E78, 0xFFA6E8FA,
                0xFF17375E, 0xFFF27A8A, 0xFF59D4A5, 0xFF124A7A, 0xFF2DA3CC,
            ),
            "imperial-amethyst" to listOf(
                0xFF0C0814, 0xFF1E1330, 0xFF130D21, 0xFF231938, 0xFFF7F3FF, 0xFFD3C6E8,
                0xFF9A8AB5, 0xFF130D1F, 0xFF1D152E, 0xFFB18CFA, 0xFF4D3970, 0xFFE2D1FF,
                0xFF342552, 0xFFF27996, 0xFF65CFA6, 0xFF4A2B7A, 0xFF956EE0,
            ),
            "carrara-marble" to listOf(
                0xFF0A0D10, 0xFF192028, 0xFF10141A, 0xFF202933, 0xFFF4F7FA, 0xFFC7D0DA,
                0xFF8E9AA8, 0xFF11161C, 0xFF192028, 0xFFA9C0D6, 0xFF455466, 0xFFE2ECF5,
                0xFF2D3947, 0xFFE87A82, 0xFF68CC9D, 0xFF3C4D61, 0xFF87A2BC,
            ),
            "imperial-bronze" to listOf(
                0xFF061111, 0xFF0E2827, 0xFF0A1D1C, 0xFF13302F, 0xFFEFF9F8, 0xFFBBDAD8,
                0xFF7FA6A4, 0xFF091A19, 0xFF0F2726, 0xFF4BBFB3, 0xFF2B5957, 0xFFAEEBE4,
                0xFF1B403E, 0xFFEC7C7E, 0xFF63D1A0, 0xFF15524F, 0xFF3D9E95,
            ),
            "midnight-sapphire" to listOf(
                0xFF07091B, 0xFF171D4B, 0xFF293A75, 0xFF171C3A, 0xFFF5F6FF, 0xFFCDD2F4,
                0xFF969FC9, 0xFF10142D, 0xFF1D2550, 0xFF7185FF, 0xFF4653A0, 0xFFC0C8FF,
                0xFF2D3973, 0xFFEF7889, 0xFF68D2A2, 0xFF4659CC, 0xFF7788F0,
            ),
            "pearl-marble" to listOf(
                0xFF10090E, 0xFF281722, 0xFF1A0E16, 0xFF2B1B26, 0xFFFCF4F6, 0xFFDFC7CE,
                0xFFA88D96, 0xFF170E14, 0xFF23151F, 0xFFE29EB2, 0xFF5F3E53, 0xFFF9D5DF,
                0xFF402938, 0xFFF5768C, 0xFF6ACDA1, 0xFF663450, 0xFFC98298,
            ),
        )

        themes.forEach { theme ->
            val p = theme.palette
            val actual = listOf(
                p.background, p.backgroundTop, p.backgroundBottom, p.card, p.text, p.textSecondary,
                p.muted, p.panel, p.surface, p.accent, p.border, p.focus,
                p.selected, p.danger, p.success, p.waveOne, p.waveTwo,
            ).map { it.toArgb() }
            val expected = expectedHexTokens.getValue(theme.id).map { it.toInt() }
            assertEquals("Exact SONIX token mismatch for ${theme.id}", expected, actual)
        }
    }

    @Test
    fun `All 10 premium dark themes preserve strong text, button, and accent contrast`() {
        AppThemeCatalog.allThemes.forEach { theme ->
            val p = theme.palette
            assertTrue("${theme.id}: text on background", contrastRatio(p.text, p.background) >= 4.5f)
            assertTrue("${theme.id}: text on card", contrastRatio(p.text, p.card) >= 4.5f)
            assertTrue("${theme.id}: text on panel", contrastRatio(p.text, p.panel) >= 4.5f)
            assertTrue("${theme.id}: text on surface", contrastRatio(p.text, p.surface) >= 4.5f)
            assertTrue("${theme.id}: text on selected", contrastRatio(p.text, p.selected) >= 4.5f)
            assertTrue("${theme.id}: textSecondary on card", contrastRatio(p.textSecondary, p.card) >= 4.0f)
            assertTrue("${theme.id}: onAccent on accent", contrastRatio(p.onAccent, p.accent) >= 4.5f)
            assertTrue("${theme.id}: onDanger on danger", contrastRatio(p.onDanger, p.danger) >= 4.0f)
            assertTrue("${theme.id}: onSuccess on success", contrastRatio(p.onSuccess, p.success) >= 4.0f)
            assertTrue("${theme.id}: accentText on card", contrastRatio(p.accentText, p.card) >= 3.5f)
            assertTrue("${theme.id}: accentText on background", contrastRatio(p.accentText, p.background) >= 3.5f)
        }
        assertEquals(ThemeAtmosphere.entries.size, 10)
    }

    @Test
    fun `UserPreferencesDataStore persists global app theme independently from screensaver ambient theme`() = runTest {
        val store = UserPreferencesDataStore(context)

        // Fresh UserPreferences defaults to Electric Indigo (midnight-sapphire)
        assertEquals("midnight-sapphire", com.liquidtv.app.domain.model.UserPreferences().appTheme)
        assertEquals("midnight-sapphire", store.getAppTheme().first())
        val initialAmbient = store.getAmbientTheme().first()

        // Persisting every SONIX theme leaves ambient theme untouched
        AppThemeCatalog.allThemes.forEach { theme ->
            store.setAppTheme(theme.id)
            val prefs = store.userPreferences.first()
            assertEquals(theme.id, prefs.appTheme)
            assertEquals(initialAmbient, prefs.theme)
        }

        // Unknown / corrupted ID falls back safely to Electric Indigo
        store.setAppTheme("non_existent_theme")
        assertEquals("midnight-sapphire", store.getAppTheme().first())
        assertEquals("midnight-sapphire", AppThemeCatalog.resolve(null).id)
        assertEquals("midnight-sapphire", AppThemeCatalog.resolve("  ").id)
        store.setAppTheme(AppThemeCatalog.DEFAULT_THEME_ID)
    }

    @Test
    fun `Existing saved user theme selection is preserved and not overridden by new default`() = runTest {
        val store = UserPreferencesDataStore(context)
        store.setAppTheme("emerald-palace")

        val freshStoreInstance = UserPreferencesDataStore(context)
        assertEquals("emerald-palace", freshStoreInstance.getAppTheme().first())
        assertEquals("emerald-palace", freshStoreInstance.userPreferences.first().appTheme)
        store.setAppTheme(AppThemeCatalog.DEFAULT_THEME_ID)
    }

    @Test
    fun `Settings Themes section displays all 10 themes and switches global AppTheme immediately`() {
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
            val prefs by store.userPreferences.collectAsState(initial = com.liquidtv.app.domain.model.UserPreferences())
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

        composeRule.waitUntil(timeoutMillis = 5_000) { activeThemeId == "midnight-sapphire" }
        composeRule.waitForIdle()
        assertEquals("midnight-sapphire", activeThemeId)
        assertFalse(activeIsLight)
        assertEquals(0xFF07091B.toInt(), activeBgArgb)

        // Open the "الثيمات" tab in Settings
        composeRule.onNodeWithTag("settings_section_themes").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("الثيم المفعّل حالياً", substring = true).assertIsDisplayed()

        // Select Velvet Rose (stable stored ID: pearl-marble)
        composeRule.onNodeWithTag("settings_content_list")
            .performScrollToNode(hasTestTag("theme_card_pearl-marble"))
        composeRule.onNodeWithTag("theme_card_pearl-marble").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            activeThemeId == "pearl-marble" && settingsVm.uiState.value.appTheme == "pearl-marble"
        }
        composeRule.waitForIdle()

        assertEquals("pearl-marble", activeThemeId)
        assertFalse(activeIsLight)
        assertEquals(0xFF10090E.toInt(), activeBgArgb)
        composeRule.onNodeWithTag("settings_content_list")
            .performScrollToNode(hasTestTag("theme_card_pearl-marble"))
        composeRule.onNodeWithTag("theme_card_pearl-marble")
            .assertIsDisplayed()
            .assertIsSelected()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag("theme_active_badge_pearl-marble", useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("theme_active_badge_pearl-marble", useUnmergedTree = true)
            .assertIsDisplayed()

        // Switch immediately to Dark theme "العقيق الدموي" (Blood Garnet)
        composeRule.onNodeWithTag("settings_content_list")
            .performScrollToNode(hasTestTag("theme_card_ruby-velvet"))
        composeRule.onNodeWithTag("theme_card_ruby-velvet").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            activeThemeId == "ruby-velvet" && settingsVm.uiState.value.appTheme == "ruby-velvet"
        }
        composeRule.waitForIdle()

        assertEquals("ruby-velvet", activeThemeId)
        assertFalse(activeIsLight)
        assertEquals(0xFF100709.toInt(), activeBgArgb)
        composeRule.onNodeWithTag("settings_content_list")
            .performScrollToNode(hasTestTag("theme_card_ruby-velvet"))
        composeRule.onNodeWithTag("theme_card_ruby-velvet")
            .assertIsDisplayed()
            .assertIsSelected()

        // Switch to "الشمبانيا الذهبية" (Golden Champagne, stable ID: black-onyx)
        composeRule.onNodeWithTag("settings_content_list")
            .performScrollToNode(hasTestTag("theme_card_black-onyx"))
        composeRule.onNodeWithTag("theme_card_black-onyx").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            activeThemeId == "black-onyx" && settingsVm.uiState.value.appTheme == "black-onyx"
        }
        composeRule.waitForIdle()

        assertEquals("black-onyx", activeThemeId)
        assertEquals(0xFF0C0A08.toInt(), activeBgArgb)
        composeRule.onNodeWithTag("settings_content_list")
            .performScrollToNode(hasTestTag("theme_card_black-onyx"))
        composeRule.onNodeWithTag("theme_card_black-onyx")
            .assertIsDisplayed()
            .assertIsSelected()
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
