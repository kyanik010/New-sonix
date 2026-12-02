package com.liquidtv.app

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.liquidtv.app.data.datastore.UserPreferencesDataStore
import com.liquidtv.app.data.local.LiquidTVDatabase
import com.liquidtv.app.data.local.entity.ChannelEntity
import com.liquidtv.app.data.local.entity.SubscriptionEntity
import com.liquidtv.app.data.remote.XtreamApiService
import com.liquidtv.app.data.repository.ChannelRepositoryImpl
import com.liquidtv.app.domain.model.Category
import com.liquidtv.app.domain.model.Channel
import com.liquidtv.app.domain.model.ChannelEpgSummary
import com.liquidtv.app.domain.model.Country
import com.liquidtv.app.domain.model.EpgProgram
import com.liquidtv.app.domain.model.EpisodeItem
import com.liquidtv.app.domain.model.Language
import com.liquidtv.app.domain.model.MediaType
import com.liquidtv.app.domain.model.PlaylistInfo
import com.liquidtv.app.domain.model.SeriesItem
import com.liquidtv.app.domain.model.Subscription
import com.liquidtv.app.domain.model.SubscriptionOrigin
import com.liquidtv.app.domain.model.SubscriptionStatus
import com.liquidtv.app.domain.model.SyncStage
import com.liquidtv.app.domain.repository.ChannelRepository
import com.liquidtv.app.domain.repository.SubscriptionRepository
import com.liquidtv.app.ui.screens.home.FeaturedContent
import com.liquidtv.app.ui.screens.home.FeaturedContentSelector
import com.liquidtv.app.ui.screens.home.FeaturedSessionStore
import com.liquidtv.app.ui.screens.home.FeaturedSource
import com.liquidtv.app.ui.screens.home.FeaturedSourceMatcher
import com.liquidtv.app.ui.screens.home.HomeScreen
import com.liquidtv.app.ui.screens.home.HomeViewModel
import com.liquidtv.app.ui.theme.LiquidTVTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.random.Random

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w1280dp-h720dp-xhdpi")
class FeaturedHeroSelectionAndUiTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var context: Context
    private lateinit var database: LiquidTVDatabase
    private lateinit var prefs: UserPreferencesDataStore
    private val testDispatcher = UnconfinedTestDispatcher()
    private val vmStore = ViewModelStore()
    private var vmSeq = 0
    private var composeUsed = false

    private fun <T : ViewModel> trackVm(vm: T): T {
        val owner = object : ViewModelStoreOwner {
            override val viewModelStore: ViewModelStore = vmStore
        }
        return ViewModelProvider(
            owner,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <V : ViewModel> create(modelClass: Class<V>): V = vm as V
            },
        )["featured_vm_${vmSeq++}", vm::class.java]
    }

    @Before
    fun setUp() {
        composeUsed = false
        FeaturedSessionStore.resetSession()
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(context, LiquidTVDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        prefs = UserPreferencesDataStore(context)
    }

    @After
    fun tearDown() {
        if (composeUsed) {
            runCatching {
                composeRule.setContent { }
                composeRule.waitForIdle()
                composeRule.runOnUiThread { composeRule.activity.viewModelStore.clear() }
            }
        }
        vmStore.clear()
        FeaturedSessionStore.resetSession()
        runCatching { org.robolectric.shadows.ShadowLooper.idleMainLooper() }
        runCatching { database.close() }
    }

    private fun withUnconfinedMain(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        Dispatchers.setMain(testDispatcher)
        try {
            block()
        } finally {
            vmStore.clear()
            testDispatcher.scheduler.advanceUntilIdle()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `matcher recognizes all 8 allowed sources in Arabic and English and rejects false positives`() {
        val positiveCases = listOf(
            // 1. THMANYAH
            "THMANYAH 1 HD" to FeaturedSource.THMANYAH,
            "Thamanyah Sports 4K" to FeaturedSource.THMANYAH,
            "قناة ثمانية الرياضية" to FeaturedSource.THMANYAH,
            "ثمانيه 1 مباشر" to FeaturedSource.THMANYAH,
            // 2. TOD SPORTS
            "TOD SPORTS 1" to FeaturedSource.TOD_SPORTS,
            "AR | TOD-4K" to FeaturedSource.TOD_SPORTS,
            "تود سبورت 2" to FeaturedSource.TOD_SPORTS,
            "باقة تود الرياضية" to FeaturedSource.TOD_SPORTS,
            // 3. BEIN SPORTS
            "beIN SPORTS 1 HD" to FeaturedSource.BEIN_SPORTS,
            "beIN-Sport News" to FeaturedSource.BEIN_SPORTS,
            "بي إن سبورت 1" to FeaturedSource.BEIN_SPORTS,
            "بي ان سبورتس بريميوم" to FeaturedSource.BEIN_SPORTS,
            "بين سبورت ماكس" to FeaturedSource.BEIN_SPORTS,
            // 4. STARZPLAY SPORTS
            "STARZPLAY SPORTS 1" to FeaturedSource.STARZPLAY_SPORTS,
            "Starz Play Series" to FeaturedSource.STARZPLAY_SPORTS,
            "ستارز بلاي سبورت" to FeaturedSource.STARZPLAY_SPORTS,
            "ستارزبلاي 4K" to FeaturedSource.STARZPLAY_SPORTS,
            // 5. DAZN
            "DAZN 1 HD" to FeaturedSource.DAZN,
            "DAZN-LaLiga" to FeaturedSource.DAZN,
            "دازن الرياضية" to FeaturedSource.DAZN,
            "دا زن 1" to FeaturedSource.DAZN,
            // 6. NETFLIX
            "NETFLIX Movies 4K" to FeaturedSource.NETFLIX,
            "Net-Flix Originals" to FeaturedSource.NETFLIX,
            "نتفلكس أصلية" to FeaturedSource.NETFLIX,
            "أفلام نت فلكس" to FeaturedSource.NETFLIX,
            "نتفليكس مسلسلات" to FeaturedSource.NETFLIX,
            // 7. PRIME VIDEO
            "PRIME VIDEO 4K" to FeaturedSource.PRIME_VIDEO,
            "Amazon Prime Movies" to FeaturedSource.PRIME_VIDEO,
            "برايم فيديو أصلية" to FeaturedSource.PRIME_VIDEO,
            "أمازون برايم" to FeaturedSource.PRIME_VIDEO,
            "امازون برايم مسلسلات" to FeaturedSource.PRIME_VIDEO,
            // 8. SKY SPORTS
            "SKY SPORTS Premier League" to FeaturedSource.SKY_SPORTS,
            "Sky Sport F1" to FeaturedSource.SKY_SPORTS,
            "سكاي سبورت 1" to FeaturedSource.SKY_SPORTS,
            "سكاي سبورتس الإنجليزية" to FeaturedSource.SKY_SPORTS,
        )

        for ((label, expectedSource) in positiveCases) {
            val matched = FeaturedSourceMatcher.matchText(label)
            assertEquals("Expected $label to match $expectedSource", expectedSource, matched)
        }

        val negativeAndFalsePositives = listOf(
            "Today News HD",
            "Method TV",
            "Custody Drama",
            "Toddler Cartoons",
            "توديع الأحبة",
            "مستودع الأفلام",
            "موجود مباشر",
            "Sky News Arabia",
            "Skyline Action",
            "أخبار سكاي",
            "Prime Time Show",
            "Transformers Prime",
            "بين القصرين",
            "ما بين السطور",
            "To Be In Love",
            "Star TV Gold",
            "MBC 1 HD",
            "Rotana Cinema",
            "Al Jazeera Documentary",
            "OSN Yahala",
            "ثمانين دقيقة",
            "الساعة الثامنة",
        )

        for (label in negativeAndFalsePositives) {
            val matched = FeaturedSourceMatcher.matchText(label)
            assertNull("Expected '$label' NOT to match any allowed source, but matched $matched", matched)
        }

        // Category/group-based matching without mutating original channel name
        val rawTitle = "دوري أبطال أوروبا - المباراة 4"
        val channelByGroup = Channel(
            id = "ch-grp",
            name = rawTitle,
            streamUrl = "http://test/1.ts",
            groupTitle = "قنوات بي إن سبورتس",
            mediaType = MediaType.LIVE,
        )
        assertEquals(FeaturedSource.BEIN_SPORTS, FeaturedSourceMatcher.matchChannel(channelByGroup))
        assertEquals(rawTitle, channelByGroup.name)
    }

    @Test
    fun `selection scans full catalog beyond first 60 channels and includes movies and series`() {
        val channels = (1..80).map { idx ->
            Channel(
                id = "live-$idx",
                subscriptionId = "sub-1",
                name = if (idx == 75) "DAZN LaLiga HD" else "Generic TV $idx",
                streamUrl = "http://test/live/$idx.ts",
                groupTitle = "General",
                mediaType = MediaType.LIVE,
            )
        }
        val movies = listOf(
            Channel(
                id = "mov-1",
                subscriptionId = "sub-1",
                name = "فيلم حركة أصلي",
                streamUrl = "http://test/mov/1.mp4",
                groupTitle = "أفلام نتفلكس",
                mediaType = MediaType.MOVIE,
            ),
        )
        val series = listOf(
            SeriesItem(
                id = "ser-1",
                subscriptionId = "sub-1",
                externalSeriesId = "901",
                name = "مسلسل درامي حصري",
                categoryName = "أمازون برايم",
            ),
        )

        val pickedIds = mutableSetOf<String>()
        val random = Random(42)
        repeat(40) {
            val outcome = FeaturedContentSelector.selectForNewSession(
                liveChannels = channels,
                movies = movies,
                series = series,
                parentalControlEnabled = false,
                lockedCategories = emptySet(),
                lastFeaturedKey = null,
                random = random,
            )
            assertFalse(outcome.isFallback)
            val chosen = requireNotNull(outcome.content)
            pickedIds += chosen.selectionKey
        }

        assertTrue("Expected item beyond index 60 (live-75) to be eligible", "LIVE:live-75" in pickedIds)
        assertTrue("Expected matching MOVIE to be eligible", "MOVIE:mov-1" in pickedIds)
        assertTrue("Expected matching SERIES to be eligible", "SERIES:ser-1" in pickedIds)
        assertEquals(3, pickedIds.size)
    }

    @Test
    fun `non repeat across new sessions excludes last persisted item when alternatives exist`() {
        val channels = listOf(
            Channel(id = "ch-1", name = "beIN SPORTS 1", streamUrl = "http://test/1.ts", mediaType = MediaType.LIVE),
            Channel(id = "ch-2", name = "TOD SPORTS 1", streamUrl = "http://test/2.ts", mediaType = MediaType.LIVE),
        )

        repeat(20) { seed ->
            val outcome = FeaturedContentSelector.selectForNewSession(
                liveChannels = channels,
                movies = emptyList(),
                series = emptyList(),
                parentalControlEnabled = false,
                lockedCategories = emptySet(),
                lastFeaturedKey = "LIVE:ch-1",
                random = Random(seed),
            )
            assertEquals("LIVE:ch-2", outcome.content?.selectionKey)
        }

        // Single eligible item still resolves cleanly even if it matches lastFeaturedKey
        val singleOutcome = FeaturedContentSelector.selectForNewSession(
            liveChannels = listOf(channels.first()),
            movies = emptyList(),
            series = emptyList(),
            parentalControlEnabled = false,
            lockedCategories = emptySet(),
            lastFeaturedKey = "LIVE:ch-1",
        )
        assertEquals("LIVE:ch-1", singleOutcome.content?.selectionKey)
    }

    @Test
    fun `parental control excludes locked categories even if they match allowed sources`() {
        val channels = listOf(
            Channel(
                id = "locked-bein",
                name = "beIN SPORTS 1",
                streamUrl = "http://test/1.ts",
                groupTitle = "VIP Sports",
                mediaType = MediaType.LIVE,
            ),
            Channel(
                id = "allowed-sky",
                name = "SKY SPORTS Main Event",
                streamUrl = "http://test/2.ts",
                groupTitle = "UK Sports",
                mediaType = MediaType.LIVE,
            ),
        )

        val outcome = FeaturedContentSelector.selectForNewSession(
            liveChannels = channels,
            movies = emptyList(),
            series = emptyList(),
            parentalControlEnabled = true,
            lockedCategories = setOf("vip sports"),
            lastFeaturedKey = null,
        )
        assertFalse(outcome.isFallback)
        assertEquals("LIVE:allowed-sky", outcome.content?.selectionKey)

        // When ALL matching items are locked, falls back to visible non-locked channels
        val fallbackChannels = channels + Channel(
            id = "open-generic",
            name = "Al Jazeera",
            streamUrl = "http://test/3.ts",
            groupTitle = "News",
            logoUrl = "http://cdn/aj.png",
            mediaType = MediaType.LIVE,
        )
        val fallbackOutcome = FeaturedContentSelector.selectForNewSession(
            liveChannels = fallbackChannels,
            movies = emptyList(),
            series = emptyList(),
            parentalControlEnabled = true,
            lockedCategories = setOf("vip sports", "uk sports"),
            lastFeaturedKey = null,
        )
        assertTrue(fallbackOutcome.isFallback)
        assertEquals("LIVE:open-generic", fallbackOutcome.content?.selectionKey)
    }

    @Test
    fun `Room plus DataStore integration selects beyond 60, persists session, updates favorite reactively, and avoids repeat on relaunch`() = withUnconfinedMain {
        val subId = "sub-room"
        database.subscriptionDao().upsertSubscription(
            SubscriptionEntity(
                id = subId,
                name = "SONIX VIP",
                serverUrl = "http://panel.test",
                isActive = true,
                connectionStatus = "CONNECTED",
            ),
        )

        val liveEntities = (1..75).map { idx ->
            ChannelEntity(
                id = "ch_$idx",
                subscriptionId = subId,
                externalId = "$idx",
                mediaType = MediaType.LIVE.name,
                name = when (idx) {
                    72 -> "THMANYAH 1 HD"
                    73 -> "TOD SPORTS 4K"
                    else -> "Channel $idx"
                },
                streamUrl = "http://panel.test/live/$idx.ts",
                groupTitle = if (idx >= 72) "الباقة الرياضية" else "عامة",
                sourceOrder = idx,
            )
        }
        database.channelDao().upsertChannels(liveEntities)

        val fakeSubRepo = RoomBackedSubRepo(database, subId)
        val repo = ChannelRepositoryImpl(
            subscriptionDao = database.subscriptionDao(),
            channelDao = database.channelDao(),
            seriesDao = database.seriesDao(),
            categoryDao = database.categoryDao(),
            watchHistoryDao = database.watchHistoryDao(),
            epgDao = database.epgDao(),
            subscriptionRepository = fakeSubRepo,
            xtreamApi = XtreamApiService(OkHttpClient()),
            prefs = prefs,
        )

        // Session 1
        val vm1 = trackVm(HomeViewModel(repo, fakeSubRepo, prefs))
        val state1 = withTimeout(5_000) {
            vm1.state.first { it.featuredContent != null && !it.isLoading }
        }
        val firstSelection = requireNotNull(state1.featuredContent)
        assertTrue(
            "Expected eligible item from index > 60, got ${firstSelection.id}",
            firstSelection.id == "ch_72" || firstSelection.id == "ch_73",
        )
        assertFalse(firstSelection.isFavorite)

        // Toggling favorite updates UI state reactively while keeping the SAME featured item
        vm1.toggleFeaturedFavorite()
        val stateAfterFav = withTimeout(5_000) {
            vm1.state.first { it.featuredContent?.isFavorite == true }
        }
        assertEquals(firstSelection.selectionKey, stateAfterFav.featuredContent?.selectionKey)

        // Creating another HomeViewModel in the SAME app session keeps the exact same featured item
        val vmSameSession = trackVm(HomeViewModel(repo, fakeSubRepo, prefs))
        val sameSessionState = withTimeout(5_000) {
            vmSameSession.state.first { it.featuredContent != null && !it.isLoading }
        }
        assertEquals(firstSelection.selectionKey, sameSessionState.featuredContent?.selectionKey)

        // Simulated cold app restart -> resets in-memory session cache while keeping DataStore persisted key
        FeaturedSessionStore.resetSession()
        val vmSession2 = trackVm(HomeViewModel(repo, fakeSubRepo, prefs))
        val stateSession2 = withTimeout(5_000) {
            vmSession2.state.first { it.featuredContent != null && !it.isLoading }
        }
        val secondSelection = requireNotNull(stateSession2.featuredContent)
        assertNotEquals(
            "Expected non-repeat selection across app restart when an alternate exists",
            firstSelection.selectionKey,
            secondSelection.selectionKey,
        )
        assertTrue(secondSelection.id == "ch_72" || secondSelection.id == "ch_73")
    }

    @Test
    fun `Compose UI renders HeroPanel 3-zone RTL layout with EPG progress, watch action, favorite toggle, and Movie or Series real media types`() {
        val nowMs = System.currentTimeMillis()
        val liveChannel = Channel(
            id = "live-thmanyah",
            subscriptionId = "sub-ui",
            name = "قناة ثمانية الرياضية",
            streamUrl = "http://test/thmanyah.ts",
            groupTitle = "قنوات رياضية",
            tvgId = "thmanyah_tvg",
            mediaType = MediaType.LIVE,
        )
        val liveEpg = ChannelEpgSummary(
            current = EpgProgram(
                id = 1L,
                subscriptionId = "sub-ui",
                channelTvgId = "thmanyah_tvg",
                title = "الاستوديو التحليلي للمباراة",
                startTimeMs = nowMs - 1_800_000L,
                endTimeMs = nowMs + 1_800_000L,
            ),
        )

        val fakeChannels = ConfigurableHeroChannelRepo(
            live = listOf(liveChannel),
            epgByChannelId = mapOf("live-thmanyah" to liveEpg),
        )
        val fakeSub = ConfigurableSubRepo(subId = "sub-ui")
        val vm = trackVm(HomeViewModel(fakeChannels, fakeSub, prefs))

        val clickedChannels = mutableListOf<Pair<String, MediaType>>()
        val clickedSeries = mutableListOf<String>()

        composeUsed = true
        composeRule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                LiquidTVTheme {
                    Box(Modifier.width(1280.dp).height(720.dp)) {
                        HomeScreen(
                            viewModel = vm,
                            onChannelClick = { id, type -> clickedChannels += id to type },
                            onCategoryClick = {},
                            onSeriesClick = { id -> clickedSeries += id },
                            onSearchClick = {},
                            onSubscriptionsClick = {},
                        )
                    }
                }
            }
        }

        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodes(hasTestTag("hero_panel")).fetchSemanticsNodes().isNotEmpty()
        }

        composeRule.onNodeWithTag("hero_panel").assertIsDisplayed()
        composeRule.onNodeWithTag("hero_logo_box").assertIsDisplayed()
        composeRule.onNode(hasTestTag("hero_title") and hasText("قناة ثمانية الرياضية")).assertIsDisplayed()
        composeRule.onNode(hasText("قنوات رياضية") and hasAnyAncestor(hasTestTag("hero_panel"))).assertIsDisplayed()
        composeRule.onNode(hasText("مباشر") and hasAnyAncestor(hasTestTag("hero_media_badge"))).assertIsDisplayed()
        composeRule.onNode(hasText("البث المباشر") and hasAnyAncestor(hasTestTag("hero_panel"))).assertIsDisplayed()
        composeRule.onNode(hasTestTag("hero_epg_program") and hasText("الاستوديو التحليلي للمباراة")).assertIsDisplayed()
        composeRule.onNode(hasText("تقدم البرنامج") and hasAnyAncestor(hasTestTag("hero_panel"))).assertIsDisplayed()
        composeRule.onNodeWithTag("hero_epg_progress").assertIsDisplayed()
        composeRule.onNode(hasTestTag("hero_watch_button") and hasText("شاهد الآن")).assertIsDisplayed()
        composeRule.onNode(hasTestTag("hero_favorite_button") and hasText("إضافة للمفضلة")).assertIsDisplayed()
        composeRule.onNodeWithTag("hero_watch_button").assertIsFocused()

        // Verify 3-zone RTL geometry: Logo box is to the RIGHT of Title/Left content, and action buttons are BELOW Title/EPG
        val logoBounds = composeRule.onNodeWithTag("hero_logo_box").getUnclippedBoundsInRoot()
        val titleBounds = composeRule.onNodeWithTag("hero_title").getUnclippedBoundsInRoot()
        val watchBounds = composeRule.onNodeWithTag("hero_watch_button").getUnclippedBoundsInRoot()
        val favBounds = composeRule.onNodeWithTag("hero_favorite_button").getUnclippedBoundsInRoot()

        assertTrue(
            "In RTL, right-side logo (${logoBounds.left}) must sit to the right of left-side title (${titleBounds.right})",
            logoBounds.left >= titleBounds.right,
        )
        assertTrue(
            "Action buttons (${watchBounds.top}) must sit below title (${titleBounds.bottom})",
            watchBounds.top >= titleBounds.bottom,
        )
        assertTrue(
            "Watch and favorite buttons must sit side by side vertically aligned",
            kotlin.math.abs(watchBounds.top.value - favBounds.top.value) < 8f,
        )

        // Click Favorite -> toggles to "في المفضلة" on same hero card
        composeRule.onNodeWithTag("hero_favorite_button").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithText("في المفضلة").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("في المفضلة").assertIsDisplayed()

        // Click Watch -> navigates with MediaType.LIVE
        composeRule.onNodeWithTag("hero_watch_button").performClick()
        assertEquals(listOf("live-thmanyah" to MediaType.LIVE), clickedChannels)
    }

    @Test
    fun `Compose UI routes MOVIE to MediaType MOVIE with accurate movie badge and favorite toggle`() {
        val movie = Channel(
            id = "mv-netflix",
            subscriptionId = "sub-mv",
            name = "The Original Movie",
            streamUrl = "http://test/movie.mp4",
            groupTitle = "Netflix 4K",
            mediaType = MediaType.MOVIE,
            releaseYear = "2025",
            rating = "8.8",
        )
        val movieRepo = ConfigurableHeroChannelRepo(movies = listOf(movie))
        val movieSub = ConfigurableSubRepo(subId = "sub-mv")
        val movieVm = trackVm(HomeViewModel(movieRepo, movieSub, prefs))
        val clickedChannels = mutableListOf<Pair<String, MediaType>>()

        composeUsed = true
        composeRule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                LiquidTVTheme {
                    Box(Modifier.width(1280.dp).height(720.dp)) {
                        HomeScreen(
                            viewModel = movieVm,
                            onChannelClick = { id, type -> clickedChannels += id to type },
                            onCategoryClick = {},
                            onSeriesClick = {},
                            onSearchClick = {},
                            onSubscriptionsClick = {},
                        )
                    }
                }
            }
        }

        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodes(hasTestTag("hero_panel")).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNode(hasTestTag("hero_title") and hasText("The Original Movie")).assertIsDisplayed()
        composeRule.onNode(hasText("فيلم") and hasAnyAncestor(hasTestTag("hero_media_badge"))).assertIsDisplayed()
        composeRule.onNode(hasText("Netflix 4K") and hasAnyAncestor(hasTestTag("hero_panel"))).assertIsDisplayed()
        assertTrue(
            "Movie hero must NOT show LIVE badge",
            composeRule.onAllNodes(hasText("مباشر") and hasAnyAncestor(hasTestTag("hero_panel"))).fetchSemanticsNodes().isEmpty(),
        )
        composeRule.onNodeWithTag("hero_favorite_button").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodes(hasTestTag("hero_favorite_button") and hasText("في المفضلة")).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("hero_watch_button").performClick()
        assertEquals(listOf("mv-netflix" to MediaType.MOVIE), clickedChannels)
    }

    @Test
    fun `Compose UI routes SERIES to onSeriesClick with accurate series badge and favorite toggle`() {
        val series = SeriesItem(
            id = "sr-prime",
            subscriptionId = "sub-sr",
            externalSeriesId = "505",
            name = "مسلسل الفضاء",
            categoryName = "Prime Video Originals",
            rating = "9.1",
        )
        val seriesRepo = ConfigurableHeroChannelRepo(series = listOf(series))
        val seriesSub = ConfigurableSubRepo(subId = "sub-sr")
        val seriesVm = trackVm(HomeViewModel(seriesRepo, seriesSub, prefs))
        val clickedSeries = mutableListOf<String>()

        composeUsed = true
        composeRule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                LiquidTVTheme {
                    Box(Modifier.width(1280.dp).height(720.dp)) {
                        HomeScreen(
                            viewModel = seriesVm,
                            onChannelClick = { _, _ -> },
                            onCategoryClick = {},
                            onSeriesClick = { id -> clickedSeries += id },
                            onSearchClick = {},
                            onSubscriptionsClick = {},
                        )
                    }
                }
            }
        }

        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodes(hasTestTag("hero_panel")).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNode(hasTestTag("hero_title") and hasText("مسلسل الفضاء")).assertIsDisplayed()
        composeRule.onNode(hasText("مسلسل") and hasAnyAncestor(hasTestTag("hero_media_badge"))).assertIsDisplayed()
        composeRule.onNode(hasText("Prime Video Originals") and hasAnyAncestor(hasTestTag("hero_panel"))).assertIsDisplayed()
        assertTrue(
            "Series hero must NOT show LIVE badge",
            composeRule.onAllNodes(hasText("مباشر") and hasAnyAncestor(hasTestTag("hero_panel"))).fetchSemanticsNodes().isEmpty(),
        )

        composeRule.onNodeWithTag("hero_favorite_button").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodes(hasTestTag("hero_favorite_button") and hasText("في المفضلة")).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNode(hasTestTag("hero_favorite_button") and hasText("في المفضلة")).assertIsDisplayed()

        composeRule.onNodeWithTag("hero_watch_button").performClick()
        assertEquals(listOf("sr-prime"), clickedSeries)
    }

    @Test
    fun `HeroPanel keeps fixed 380dp cinematic poster height and full-bleed backdrop for Movie with real metadata and focus stability`() {
        val localBackdropUri = "android.resource://${context.packageName}/${R.drawable.liquid_logo_horizontal}"
        val movie = Channel(
            id = "mv-full-backdrop",
            subscriptionId = "sub-mv-fb",
            name = "رحلة إلى أفق المجرة البعيدة في عرض سينمائي طويل جداً لاختبار الحد الأقصى لسطرين فقط 4K",
            streamUrl = "http://test/movie_fb.mp4",
            logoUrl = localBackdropUri,
            groupTitle = "Netflix 4K",
            mediaType = MediaType.MOVIE,
            releaseYear = "2025",
            rating = "8.9",
            plot = "وصف تفصيلي طويل لفيلم سينمائي يدور حول استكشاف الكواكب البعيدة والمهام المستحيلة في الفضاء العميق مع طاقم دولي متكامل.",
        )
        val vm = trackVm(
            HomeViewModel(
                ConfigurableHeroChannelRepo(movies = listOf(movie)),
                ConfigurableSubRepo(subId = "sub-mv-fb"),
                prefs,
            ),
        )

        composeUsed = true
        composeRule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                LiquidTVTheme {
                    Box(Modifier.width(1280.dp).height(720.dp)) {
                        HomeScreen(
                            viewModel = vm,
                            onChannelClick = { _, _ -> },
                            onCategoryClick = {},
                            onSeriesClick = {},
                            onSearchClick = {},
                            onSubscriptionsClick = {},
                        )
                    }
                }
            }
        }

        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodes(hasTestTag("hero_panel")).fetchSemanticsNodes().isNotEmpty()
        }

        val panelBounds = composeRule.onNodeWithTag("hero_panel").getUnclippedBoundsInRoot()
        val titleBounds = composeRule.onNodeWithTag("hero_title").getUnclippedBoundsInRoot()
        val descBounds = composeRule.onNodeWithTag("hero_description").getUnclippedBoundsInRoot()
        val watchBounds = composeRule.onNodeWithTag("hero_watch_button").getUnclippedBoundsInRoot()
        val favBounds = composeRule.onNodeWithTag("hero_favorite_button").getUnclippedBoundsInRoot()

        val panelHeightDp = panelBounds.bottom.value - panelBounds.top.value
        assertEquals("Wide Movie HeroPanel height must be fixed at 380dp", 380f, panelHeightDp, 1.5f)

        val backdropBounds = composeRule.onNodeWithTag("hero_backdrop_image").getBoundsInRoot()
        assertTrue(
            "Backdrop image ($backdropBounds) must span HeroPanel ($panelBounds)",
            backdropBounds.left.value <= panelBounds.left.value + 2f &&
                backdropBounds.right.value >= panelBounds.right.value - 2f &&
                backdropBounds.top.value <= panelBounds.top.value + 2f &&
                backdropBounds.bottom.value >= panelBounds.bottom.value - 2f,
        )
        composeRule.onNode(androidx.compose.ui.test.hasContentDescription(movie.name) and hasAnyAncestor(hasTestTag("hero_panel"))).assertIsDisplayed()

        // Movie must NOT render an enclosed Live logo box
        assertTrue(
            "Movie hero must keep backdrop unobstructed without Live logo box",
            composeRule.onAllNodes(hasTestTag("hero_logo_box")).fetchSemanticsNodes().isEmpty(),
        )

        // Real metadata present
        composeRule.onNode(hasText("4K") and hasAnyAncestor(hasTestTag("hero_panel"))).assertIsDisplayed()
        composeRule.onNode(hasText("2025") and hasAnyAncestor(hasTestTag("hero_panel"))).assertIsDisplayed()
        composeRule.onNode(hasText("★ 8.9") and hasAnyAncestor(hasTestTag("hero_panel"))).assertIsDisplayed()
        composeRule.onNodeWithTag("hero_description").assertIsDisplayed()

        // Visually LEFT info + non-overlapping side-by-side buttons
        assertTrue("Info title must sit within visually left 66% zone", titleBounds.right.value <= panelBounds.left.value + (panelBounds.right.value - panelBounds.left.value) * 0.68f)
        assertTrue("Action buttons must sit below description without overlap", watchBounds.top.value >= descBounds.bottom.value)
        assertTrue("Watch and favorite buttons must stay side by side", kotlin.math.abs(watchBounds.top.value - favBounds.top.value) < 8f)
        assertTrue("Buttons must remain completely inside HeroPanel", watchBounds.bottom.value <= panelBounds.bottom.value && favBounds.bottom.value <= panelBounds.bottom.value)

        // Focus check without any height jump
        composeRule.onNodeWithTag("hero_watch_button").assertIsFocused()
        val afterFocusBounds = composeRule.onNodeWithTag("hero_panel").getUnclippedBoundsInRoot()
        assertEquals(panelHeightDp, afterFocusBounds.bottom.value - afterFocusBounds.top.value, 0.5f)
    }

    @Test
    fun `HeroPanel keeps fixed 380dp height, blurred backdrop, and 2x3 poster for Series with coverUrl`() {
        val localBackdropUri = "android.resource://${context.packageName}/${R.drawable.liquid_logo_horizontal}"
        val series = SeriesItem(
            id = "sr-backdrop",
            subscriptionId = "sub-sr-fb",
            externalSeriesId = "777",
            name = "مسلسل الدراما الملحمي 4K",
            categoryName = "Netflix Originals",
            coverUrl = localBackdropUri,
            releaseDate = "2024-09-12",
            rating = "9.3",
            plot = "حكاية مشوقة تمتد عبر مواسم متعددة وتكشف أسرار المدينة القديمة.",
        )
        val vm = trackVm(
            HomeViewModel(
                ConfigurableHeroChannelRepo(series = listOf(series)),
                ConfigurableSubRepo(subId = "sub-sr-fb"),
                prefs,
            ),
        )

        composeUsed = true
        composeRule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                LiquidTVTheme {
                    Box(Modifier.width(1280.dp).height(720.dp)) {
                        HomeScreen(
                            viewModel = vm,
                            onChannelClick = { _, _ -> },
                            onCategoryClick = {},
                            onSeriesClick = {},
                            onSearchClick = {},
                            onSubscriptionsClick = {},
                        )
                    }
                }
            }
        }

        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodes(hasTestTag("hero_panel")).fetchSemanticsNodes().isNotEmpty()
        }

        val panelBounds = composeRule.onNodeWithTag("hero_panel").getUnclippedBoundsInRoot()
        val backdropBounds = composeRule.onNodeWithTag("hero_backdrop_image").getBoundsInRoot()
        assertEquals(380f, panelBounds.bottom.value - panelBounds.top.value, 1.5f)
        assertTrue(
            "Series backdrop ($backdropBounds) must span HeroPanel ($panelBounds)",
            backdropBounds.left.value <= panelBounds.left.value + 2f &&
                backdropBounds.right.value >= panelBounds.right.value - 2f,
        )
        composeRule.onNode(androidx.compose.ui.test.hasContentDescription(series.name) and hasAnyAncestor(hasTestTag("hero_panel"))).assertIsDisplayed()
        composeRule.onNode(hasText("مسلسل") and hasAnyAncestor(hasTestTag("hero_media_badge"))).assertIsDisplayed()
        composeRule.onNode(hasText("2024") and hasAnyAncestor(hasTestTag("hero_panel"))).assertIsDisplayed()
        composeRule.onNode(hasText("★ 9.3") and hasAnyAncestor(hasTestTag("hero_panel"))).assertIsDisplayed()
        composeRule.onNodeWithTag("hero_description").assertIsDisplayed()
        assertTrue(composeRule.onAllNodes(hasTestTag("hero_logo_box")).fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun `HeroPanel falls back gracefully on broken backdrop URL without shifting 380dp height or hiding actions`() {
        val brokenMovie = Channel(
            id = "mv-broken-backdrop",
            subscriptionId = "sub-broken",
            name = "فيلم اختبار فشل الصورة",
            streamUrl = "http://test/broken.mp4",
            logoUrl = "https://invalid.example.invalid/broken_poster.jpg",
            groupTitle = "Netflix",
            mediaType = MediaType.MOVIE,
            plot = "وصف مختصر يظهر فوق الخلفية البديلة المتدرجة.",
        )
        val vm = trackVm(
            HomeViewModel(
                ConfigurableHeroChannelRepo(movies = listOf(brokenMovie)),
                ConfigurableSubRepo(subId = "sub-broken"),
                prefs,
            ),
        )

        composeUsed = true
        composeRule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                LiquidTVTheme {
                    Box(Modifier.width(1280.dp).height(720.dp)) {
                        HomeScreen(
                            viewModel = vm,
                            onChannelClick = { _, _ -> },
                            onCategoryClick = {},
                            onSeriesClick = {},
                            onSearchClick = {},
                            onSubscriptionsClick = {},
                        )
                    }
                }
            }
        }

        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodes(hasTestTag("hero_panel")).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodes(hasTestTag("hero_backdrop_image")).fetchSemanticsNodes().isEmpty()
        }

        val panelBounds = composeRule.onNodeWithTag("hero_panel").getUnclippedBoundsInRoot()
        assertEquals(380f, panelBounds.bottom.value - panelBounds.top.value, 1.5f)
        composeRule.onNodeWithTag("hero_title").assertIsDisplayed()
        composeRule.onNodeWithTag("hero_description").assertIsDisplayed()
        composeRule.onNodeWithTag("hero_watch_button").assertIsDisplayed()
        composeRule.onNodeWithTag("hero_favorite_button").assertIsDisplayed()
    }

    @Test
    fun `HeroPanel keeps fixed 220dp height and non-overlapping zones even with 2-line title, full EPG, and missing image`() {
        val nowMs = System.currentTimeMillis()
        val longLiveChannel = Channel(
            id = "live-long-bein",
            subscriptionId = "sub-long",
            name = "AR: beIN SPORTS PREMIUM 1 ULTRA HD 4K LIVE STREAM CHAMPIONSHIP SPECIAL EDITION",
            streamUrl = "http://test/bein1.ts",
            logoUrl = null,
            groupTitle = "الباقة الرياضية الحصرية للمباريات والدوريات العالمية",
            tvgId = "bein1_tvg",
            country = "Qatar",
            language = "Arabic",
            mediaType = MediaType.LIVE,
        )
        val liveEpg = ChannelEpgSummary(
            current = EpgProgram(
                id = 2L,
                subscriptionId = "sub-long",
                channelTvgId = "bein1_tvg",
                title = "دوري أبطال أوروبا - الاستوديو التحليلي المباشر",
                startTimeMs = nowMs - 1_200_000L,
                endTimeMs = nowMs + 2_400_000L,
            ),
        )
        val vm = trackVm(
            HomeViewModel(
                ConfigurableHeroChannelRepo(
                    live = listOf(longLiveChannel),
                    epgByChannelId = mapOf("live-long-bein" to liveEpg),
                ),
                ConfigurableSubRepo(subId = "sub-long"),
                prefs,
            ),
        )

        composeUsed = true
        composeRule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                LiquidTVTheme {
                    Box(Modifier.width(1280.dp).height(720.dp)) {
                        HomeScreen(
                            viewModel = vm,
                            onChannelClick = { _, _ -> },
                            onCategoryClick = {},
                            onSeriesClick = {},
                            onSearchClick = {},
                            onSubscriptionsClick = {},
                        )
                    }
                }
            }
        }

        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodes(hasTestTag("hero_panel")).fetchSemanticsNodes().isNotEmpty()
        }

        val panelBounds = composeRule.onNodeWithTag("hero_panel").getUnclippedBoundsInRoot()
        val epgProgressBounds = composeRule.onNodeWithTag("hero_epg_progress").getUnclippedBoundsInRoot()
        val watchBounds = composeRule.onNodeWithTag("hero_watch_button").getUnclippedBoundsInRoot()
        val favBounds = composeRule.onNodeWithTag("hero_favorite_button").getUnclippedBoundsInRoot()

        val panelHeightDp = panelBounds.bottom.value - panelBounds.top.value
        assertEquals(
            "HeroPanel height (${panelHeightDp}dp) must remain fixed at 220dp even with 2-line title, full EPG, and missing image",
            220f,
            panelHeightDp,
            1.5f,
        )
        assertTrue(
            "Watch button (${watchBounds.top}) must not overlap EPG progress (${epgProgressBounds.bottom})",
            watchBounds.top >= epgProgressBounds.bottom,
        )
        assertTrue(
            "Watch and favorite buttons must stay fully inside HeroPanel bottom (${panelBounds.bottom})",
            watchBounds.bottom <= panelBounds.bottom && favBounds.bottom <= panelBounds.bottom,
        )
        composeRule.onNodeWithTag("hero_logo_box").assertIsDisplayed()
    }

    @Test
    @Config(sdk = [36], qualifiers = "w1920dp-h1080dp-xhdpi")
    fun `HeroPanel preserves exact 220dp height on 1920x1080 TV screen even without EPG or image`() {
        val sparseChannel = Channel(
            id = "live-tv-1080",
            subscriptionId = "sub-1080",
            name = "DAZN 1",
            streamUrl = "http://test/dazn1.ts",
            logoUrl = null,
            groupTitle = null,
            mediaType = MediaType.LIVE,
        )
        val vm = trackVm(
            HomeViewModel(
                ConfigurableHeroChannelRepo(live = listOf(sparseChannel)),
                ConfigurableSubRepo(subId = "sub-1080"),
                prefs,
            ),
        )

        composeUsed = true
        composeRule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                LiquidTVTheme {
                    Box(Modifier.width(1920.dp).height(1080.dp)) {
                        HomeScreen(
                            viewModel = vm,
                            onChannelClick = { _, _ -> },
                            onCategoryClick = {},
                            onSeriesClick = {},
                            onSearchClick = {},
                            onSubscriptionsClick = {},
                        )
                    }
                }
            }
        }

        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodes(hasTestTag("hero_panel")).fetchSemanticsNodes().isNotEmpty()
        }

        val panelBounds = composeRule.onNodeWithTag("hero_panel").getUnclippedBoundsInRoot()
        assertEquals(220f, panelBounds.bottom.value - panelBounds.top.value, 1.5f)
        composeRule.onNodeWithTag("hero_watch_button").assertIsDisplayed()
        composeRule.onNodeWithTag("hero_favorite_button").assertIsDisplayed()
        assertTrue(composeRule.onAllNodes(hasTestTag("hero_epg_program")).fetchSemanticsNodes().isEmpty())
    }

    @Test
    @Config(sdk = [36], qualifiers = "w640dp-h360dp-xhdpi")
    fun `HeroPanel preserves fixed 220dp height on 640x360 landscape width`() {
        val channel = Channel(
            id = "live-640",
            subscriptionId = "sub-640",
            name = "SKY SPORTS MAIN EVENT",
            streamUrl = "http://test/sky.ts",
            logoUrl = "https://cdn.example.com/sky_logo.png",
            groupTitle = "UK Sports",
            mediaType = MediaType.LIVE,
        )
        val vm = trackVm(
            HomeViewModel(
                ConfigurableHeroChannelRepo(live = listOf(channel)),
                ConfigurableSubRepo(subId = "sub-640"),
                prefs,
            ),
        )

        composeUsed = true
        composeRule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                LiquidTVTheme {
                    Box(Modifier.width(640.dp).height(360.dp)) {
                        HomeScreen(
                            viewModel = vm,
                            onChannelClick = { _, _ -> },
                            onCategoryClick = {},
                            onSeriesClick = {},
                            onSearchClick = {},
                            onSubscriptionsClick = {},
                        )
                    }
                }
            }
        }

        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodes(hasTestTag("hero_panel")).fetchSemanticsNodes().isNotEmpty()
        }

        val panelBounds = composeRule.onNodeWithTag("hero_panel").getUnclippedBoundsInRoot()
        val watchBounds = composeRule.onNodeWithTag("hero_watch_button").getUnclippedBoundsInRoot()
        val favBounds = composeRule.onNodeWithTag("hero_favorite_button").getUnclippedBoundsInRoot()
        assertEquals(220f, panelBounds.bottom.value - panelBounds.top.value, 1.5f)
        assertTrue(kotlin.math.abs(watchBounds.top.value - favBounds.top.value) < 8f)
    }

    @Test
    @Config(sdk = [36], qualifiers = "w360dp-h720dp-xhdpi")
    fun `HeroPanel renders cleanly at fixed 190dp height on compact 360dp phone with side-by-side action buttons`() {
        val nowMs = System.currentTimeMillis()
        val channel = Channel(
            id = "live-compact-dazn",
            subscriptionId = "sub-compact",
            name = "دازن الرياضية 1 مباشر بتغطية كاملة للدوريات الكبرى",
            streamUrl = "http://test/dazn1.ts",
            groupTitle = "DAZN SPORTS",
            tvgId = "dazn1_tvg",
            mediaType = MediaType.LIVE,
        )
        val epg = ChannelEpgSummary(
            current = EpgProgram(
                id = 9L,
                subscriptionId = "sub-compact",
                channelTvgId = "dazn1_tvg",
                title = "البث المباشر للمباراة النهائية",
                startTimeMs = nowMs - 900_000L,
                endTimeMs = nowMs + 900_000L,
            ),
        )
        val vm = trackVm(
            HomeViewModel(
                ConfigurableHeroChannelRepo(
                    live = listOf(channel),
                    epgByChannelId = mapOf("live-compact-dazn" to epg),
                ),
                ConfigurableSubRepo(subId = "sub-compact"),
                prefs,
            ),
        )

        composeUsed = true
        composeRule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                LiquidTVTheme {
                    Box(Modifier.width(360.dp).height(720.dp)) {
                        HomeScreen(
                            viewModel = vm,
                            onChannelClick = { _, _ -> },
                            onCategoryClick = {},
                            onSeriesClick = {},
                            onSearchClick = {},
                            onSubscriptionsClick = {},
                        )
                    }
                }
            }
        }

        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodes(hasTestTag("hero_panel")).fetchSemanticsNodes().isNotEmpty()
        }

        composeRule.onNodeWithTag("hero_logo_box").assertIsDisplayed()
        composeRule.onNodeWithTag("hero_title").assertIsDisplayed()
        composeRule.onNodeWithTag("hero_watch_button").assertIsDisplayed()
        composeRule.onNodeWithTag("hero_favorite_button").assertIsDisplayed()

        val panelBounds = composeRule.onNodeWithTag("hero_panel").getUnclippedBoundsInRoot()
        val epgProgressBounds = composeRule.onNodeWithTag("hero_epg_progress").getUnclippedBoundsInRoot()
        val watchBounds = composeRule.onNodeWithTag("hero_watch_button").getUnclippedBoundsInRoot()
        val favBounds = composeRule.onNodeWithTag("hero_favorite_button").getUnclippedBoundsInRoot()

        assertEquals(190f, panelBounds.bottom.value - panelBounds.top.value, 1.5f)
        assertTrue(
            "Compact HeroPanel buttons must sit side by side without wrapping",
            kotlin.math.abs(watchBounds.top.value - favBounds.top.value) < 8f,
        )
        assertTrue(
            "Compact buttons must not overlap EPG progress or clip outside panel bottom",
            watchBounds.top.value >= epgProgressBounds.bottom.value &&
                watchBounds.bottom.value <= panelBounds.bottom.value &&
                favBounds.bottom.value <= panelBounds.bottom.value,
        )
    }
}

private class ConfigurableSubRepo(
    subId: String,
) : SubscriptionRepository {
    private val sub = Subscription(
        id = subId,
        name = "Test Sub",
        serverUrl = "http://test.local",
        isActive = true,
        connectionStatus = SubscriptionStatus.CONNECTED,
    )
    override val allSubscriptions: Flow<List<Subscription>> = flowOf(listOf(sub))
    override val activeSubscription: Flow<Subscription?> = flowOf(sub)
    override val syncInfo: Flow<PlaylistInfo> = flowOf(
        PlaylistInfo(subscriptionId = subId, stage = SyncStage.COMPLETED, isLoading = false),
    )
    override suspend fun getActiveSubscriptionOnce(): Subscription = sub
    override suspend fun getSubscriptionById(id: String): Subscription? = sub.takeIf { it.id == id }
    override suspend fun hasAnySubscription(): Boolean = true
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
    ): Result<Subscription> = Result.success(sub)
    override suspend fun activateSubscription(subscriptionId: String): Result<Unit> = Result.success(Unit)
    override suspend fun syncSubscription(subscriptionId: String): Result<Unit> = Result.success(Unit)
    override suspend fun syncActiveSubscription(): Result<Unit> = Result.success(Unit)
    override suspend fun syncActiveEpg(): Result<Unit> = Result.success(Unit)
    override suspend fun deleteSubscription(subscriptionId: String): Result<Unit> = Result.success(Unit)
    override suspend fun getDecryptedXtreamPassword(subscriptionId: String): String = "pass"
}

private class RoomBackedSubRepo(
    private val database: LiquidTVDatabase,
    private val subId: String,
) : SubscriptionRepository {
    private val sub = Subscription(
        id = subId,
        name = "SONIX VIP",
        serverUrl = "http://panel.test",
        isActive = true,
        connectionStatus = SubscriptionStatus.CONNECTED,
    )
    override val allSubscriptions: Flow<List<Subscription>> = flowOf(listOf(sub))
    override val activeSubscription: Flow<Subscription?> =
        database.subscriptionDao().getActiveSubscription().map { ent ->
            ent?.let {
                Subscription(
                    id = it.id,
                    name = it.name,
                    serverUrl = it.serverUrl,
                    isActive = it.isActive,
                    connectionStatus = SubscriptionStatus.CONNECTED,
                )
            }
        }
    override val syncInfo: Flow<PlaylistInfo> = flowOf(
        PlaylistInfo(subscriptionId = subId, stage = SyncStage.COMPLETED, isLoading = false),
    )
    override suspend fun getActiveSubscriptionOnce(): Subscription = sub
    override suspend fun getSubscriptionById(id: String): Subscription? = sub.takeIf { it.id == id }
    override suspend fun hasAnySubscription(): Boolean = true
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
    ): Result<Subscription> = Result.success(sub)
    override suspend fun activateSubscription(subscriptionId: String): Result<Unit> = Result.success(Unit)
    override suspend fun syncSubscription(subscriptionId: String): Result<Unit> = Result.success(Unit)
    override suspend fun syncActiveSubscription(): Result<Unit> = Result.success(Unit)
    override suspend fun syncActiveEpg(): Result<Unit> = Result.success(Unit)
    override suspend fun deleteSubscription(subscriptionId: String): Result<Unit> = Result.success(Unit)
    override suspend fun getDecryptedXtreamPassword(subscriptionId: String): String = "pass"
}

private class ConfigurableHeroChannelRepo(
    live: List<Channel> = emptyList(),
    movies: List<Channel> = emptyList(),
    series: List<SeriesItem> = emptyList(),
    private val epgByChannelId: Map<String, ChannelEpgSummary> = emptyMap(),
) : ChannelRepository {
    private val liveFlow = MutableStateFlow(live)
    private val moviesFlow = MutableStateFlow(movies)
    private val seriesFlow = MutableStateFlow(series)

    override fun getAllChannels(): Flow<List<Channel>> = liveFlow
    override fun getMovies(): Flow<List<Channel>> = moviesFlow
    override fun getSeries(): Flow<List<SeriesItem>> = seriesFlow
    override fun getSeriesById(seriesId: String): Flow<SeriesItem?> =
        seriesFlow.map { list -> list.firstOrNull { it.id == seriesId } }
    override fun getEpisodesForSeries(seriesId: String): Flow<List<EpisodeItem>> = flowOf(emptyList())
    override suspend fun loadSeriesDetails(seriesId: String): Result<Unit> = Result.success(Unit)
    override fun getFavoriteChannels(): Flow<List<Channel>> =
        liveFlow.map { l -> l.filter { it.isFavorite } }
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
    override suspend fun getChannelById(id: String): Channel? =
        liveFlow.value.firstOrNull { it.id == id } ?: moviesFlow.value.firstOrNull { it.id == id }
    override suspend fun getEpisodeById(episodeId: String): EpisodeItem? = null
    override suspend fun toggleFavorite(channelId: String) {
        liveFlow.update { list -> list.map { if (it.id == channelId) it.copy(isFavorite = !it.isFavorite) else it } }
        moviesFlow.update { list -> list.map { if (it.id == channelId) it.copy(isFavorite = !it.isFavorite) else it } }
    }
    override suspend fun toggleSeriesFavorite(seriesId: String) {
        seriesFlow.update { list -> list.map { if (it.id == seriesId) it.copy(isFavorite = !it.isFavorite) else it } }
    }
    override suspend fun recordWatch(channelId: String, positionMs: Long, durationMs: Long) = Unit
    override suspend fun recordEpisodeWatch(episodeId: String, positionMs: Long, durationMs: Long) = Unit
    override suspend fun updateResumePosition(itemId: String, mediaType: MediaType, positionMs: Long) = Unit
    override fun observeChannelEpg(channel: Channel): Flow<ChannelEpgSummary> =
        flowOf(epgByChannelId[channel.id] ?: ChannelEpgSummary())
    override suspend fun fetchShortEpgIfNeeded(channel: Channel): ChannelEpgSummary =
        epgByChannelId[channel.id] ?: ChannelEpgSummary()
    override suspend fun refreshPlaylists(): Result<Unit> = Result.success(Unit)
    override suspend fun clearWatchHistory() = Unit
    override fun getPlaylistInfo(): Flow<PlaylistInfo> =
        flowOf(PlaylistInfo(stage = SyncStage.COMPLETED, isLoading = false))
}
