package com.liquidtv.app

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.liquidtv.app.data.audio.ExternalAudioCatalogRepository
import com.liquidtv.app.data.datastore.UserPreferencesDataStore
import com.liquidtv.app.data.epg.XmltvParser
import com.liquidtv.app.data.local.LiquidTVDatabase
import com.liquidtv.app.data.local.entity.CategoryEntity
import com.liquidtv.app.data.local.entity.ChannelEntity
import com.liquidtv.app.data.local.entity.SeriesEntity
import com.liquidtv.app.data.local.entity.SubscriptionEntity
import com.liquidtv.app.data.remote.LoadedExternalSubtitle
import com.liquidtv.app.data.remote.StremioAddonClient
import com.liquidtv.app.data.remote.XtreamApiService
import com.liquidtv.app.data.remote.XtreamJsonParser
import com.liquidtv.app.data.repository.ChannelRepositoryImpl
import com.liquidtv.app.domain.model.Channel
import com.liquidtv.app.domain.model.ExternalAudioCatalogResult
import com.liquidtv.app.domain.model.ExternalAudioChannel
import com.liquidtv.app.domain.model.MediaType
import com.liquidtv.app.domain.model.PlaylistInfo
import com.liquidtv.app.domain.model.Subscription
import com.liquidtv.app.domain.model.SubscriptionOrigin
import com.liquidtv.app.domain.model.SubscriptionStatus
import com.liquidtv.app.domain.model.SubscriptionType
import com.liquidtv.app.domain.model.TimedSubtitleCue
import com.liquidtv.app.domain.model.UserPreferences
import com.liquidtv.app.domain.repository.SubscriptionRepository
import com.liquidtv.app.domain.repository.UserPreferencesRepository
import com.liquidtv.app.player.ExternalAudioController
import com.liquidtv.app.player.ExternalAudioEngineState
import com.liquidtv.app.player.PlayerViewModel
import com.liquidtv.app.ui.screens.search.SearchViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.StringReader
import java.lang.reflect.Proxy

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AuditRegressionOptimizationTest {

    private lateinit var context: Context
    private lateinit var db: LiquidTVDatabase
    private val mainDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, LiquidTVDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
        Dispatchers.resetMain()
    }

    @Test
    fun `parental lock category matching is case-insensitive and trims whitespace across Live, Movies, Series`() = runTest {
        val subId = "sub_lock_test"
        db.subscriptionDao().upsertSubscription(
            SubscriptionEntity(
                id = subId,
                name = "LockTest",
                type = SubscriptionType.XTREAM.name,
                origin = SubscriptionOrigin.NORMAL_URL.name,
                serverUrl = "http://xtream.local",
                isActive = true,
                connectionStatus = SubscriptionStatus.CONNECTED.name,
            ),
        )
        db.categoryDao().upsertCategories(
            listOf(
                CategoryEntity(id = "${subId}_LIVE_1", subscriptionId = subId, name = "  Sports  ", contentType = MediaType.LIVE.name, sortOrder = 0, isLocked = false),
                CategoryEntity(id = "${subId}_MOVIE_1", subscriptionId = subId, name = "Action", contentType = MediaType.MOVIE.name, sortOrder = 0, isLocked = false),
                CategoryEntity(id = "${subId}_SERIES_1", subscriptionId = subId, name = "Drama ", contentType = MediaType.SERIES_EPISODE.name, sortOrder = 0, isLocked = false),
            ),
        )
        db.channelDao().upsertChannels(
            listOf(
                ChannelEntity(id = "ch_1", subscriptionId = subId, name = "Sport 1", streamUrl = "http://x/1", groupTitle = "sports", mediaType = MediaType.LIVE.name),
                ChannelEntity(id = "mv_1", subscriptionId = subId, name = "Action Movie", streamUrl = "http://x/2", groupTitle = " ACTION ", mediaType = MediaType.MOVIE.name),
            ),
        )
        db.seriesDao().upsertSeries(
            listOf(
                SeriesEntity(id = "sr_1", subscriptionId = subId, externalSeriesId = "10", name = "Drama Show", categoryName = "  drama"),
            ),
        )

        val okHttp = OkHttpClient()
        val fakeSubRepo = NoOpSubscriptionRepository()
        val repo = ChannelRepositoryImpl(
            subscriptionDao = db.subscriptionDao(),
            channelDao = db.channelDao(),
            seriesDao = db.seriesDao(),
            categoryDao = db.categoryDao(),
            watchHistoryDao = db.watchHistoryDao(),
            epgDao = db.epgDao(),
            subscriptionRepository = fakeSubRepo,
            xtreamApi = XtreamApiService(okHttp),
            prefs = UserPreferencesDataStore(context),
        )

        // Lock with different casing and surrounding whitespace
        repo.setCategoryLocked("sPoRtS", true)
        repo.setCategoryLocked("  action  ", true)
        repo.setCategoryLocked("DRAMA", true)

        val lockedNames = repo.getLockedCategoryNames().first()
        assertEquals(setOf("sports", "action", "drama"), lockedNames)

        val liveCats = repo.getAllCategories(MediaType.LIVE).first()
        assertTrue(liveCats.single { it.name.trim().equals("Sports", ignoreCase = true) }.isLocked)

        val movieCats = repo.getAllCategories(MediaType.MOVIE).first()
        assertTrue(movieCats.single { it.name.trim().equals("Action", ignoreCase = true) }.isLocked)

        val seriesCats = repo.getAllCategories(MediaType.SERIES_EPISODE).first()
        assertTrue(seriesCats.single { it.name.trim().equals("Drama", ignoreCase = true) }.isLocked)

        // Unlock with lowercase
        repo.setCategoryLocked("sports", false)
        assertFalse(repo.getAllCategories(MediaType.LIVE).first().single().isLocked)
    }

    @Test
    fun `XtreamJsonParser streaming Reader handles mixed types, null tokens, camel vs snake case, and malformed payloads`() {
        val catJson = """
            [
              {"category_id": 12, "category_name": "Sports"},
              {"category_id": "13", "category_name": "null"},
              {"category_id": null, "category_name": "Skipped"},
              "invalid_non_object_entry"
            ]
        """.trimIndent()
        val cats = XtreamJsonParser.parseCategories(StringReader(catJson))
        assertEquals(1, cats.size)
        assertEquals("12", cats[0].categoryId)
        assertEquals("Sports", cats[0].categoryName)

        val liveJson = """
            [
              {"stream_id": 101, "name": "beIN 1", "stream_icon": "null", "epg_channel_id": "bein1", "category_id": 5, "num": "7", "extra_nested": {"a": [1, 2]}},
              {"name": "Missing Id"}
            ]
        """.trimIndent()
        val live = XtreamJsonParser.parseLiveStreams(StringReader(liveJson))
        assertEquals(1, live.size)
        assertEquals("101", live[0].streamId)
        assertEquals("beIN 1", live[0].name)
        assertNull(live[0].streamIcon)
        assertEquals("5", live[0].categoryId)
        assertEquals(7, live[0].num)

        val vodJson = """
            [
              {"stream_id": "202", "name": null, "category_id": 9, "container_extension": "mkv", "rating": 8.5}
            ]
        """.trimIndent()
        val vods = XtreamJsonParser.parseVodStreams(StringReader(vodJson))
        assertEquals(1, vods.size)
        assertEquals("202", vods[0].streamId)
        assertEquals("Movie 202", vods[0].name)
        assertEquals("mkv", vods[0].containerExtension)
        assertEquals("8.5", vods[0].rating)

        val seriesJson = """
            [
              {"series_id": 301, "name": "Show A", "releaseDate": "2024-01-01", "last_modified": "1700000000", "category_id": 4},
              {"series_id": "302", "name": "Show B", "release_date": "2025-05-05", "last_modified": 1700000001}
            ]
        """.trimIndent()
        val series = XtreamJsonParser.parseSeriesList(StringReader(seriesJson))
        assertEquals(2, series.size)
        assertEquals("2024-01-01", series[0].releaseDate)
        assertEquals(1700000000L, series[0].lastModified)
        assertEquals("2025-05-05", series[1].releaseDate)
        assertEquals(1700000001L, series[1].lastModified)

        // Empty / non-array payloads must return emptyList safely
        assertTrue(XtreamJsonParser.parseCategories(StringReader("")).isEmpty())
        assertTrue(XtreamJsonParser.parseLiveStreams(StringReader("{}")).isEmpty())
        assertTrue(XtreamJsonParser.parseVodStreams("{\"error\":\"auth\"}").isEmpty())
        assertTrue(XtreamJsonParser.parseSeriesList(StringReader("")).isEmpty())
    }

    @Test
    fun `XmltvParser zero-regex timestamp parser matches numeric offsets, UTC, Z, GMT offsets, 12-digit, and rejects invalid inputs`() {
        val utc = XmltvParser.parseXmltvTimestamp("20261123143045 +0000")
        val utcNoTz = XmltvParser.parseXmltvTimestamp("20261123143045")
        val utcSuffix = XmltvParser.parseXmltvTimestamp("20261123143045 UTC")
        val zSuffix = XmltvParser.parseXmltvTimestamp("20261123143045 Z")
        assertEquals(utc, utcNoTz)
        assertEquals(utc, utcSuffix)
        assertEquals(utc, zSuffix)

        val plus3 = XmltvParser.parseXmltvTimestamp("20261123173045 +0300")
        assertEquals(utc, plus3)

        val minus5 = XmltvParser.parseXmltvTimestamp("20261123093045 -0500")
        assertEquals(utc, minus5)

        val namedGmt = XmltvParser.parseXmltvTimestamp("20261123163045 GMT+02:00")
        assertEquals(utc, namedGmt)

        val twelveDigit = XmltvParser.parseXmltvTimestamp("202611231430 +0000")
        assertEquals(utc!! - 45_000L, twelveDigit)

        assertNull(XmltvParser.parseXmltvTimestamp(null))
        assertNull(XmltvParser.parseXmltvTimestamp("   "))
        assertNull(XmltvParser.parseXmltvTimestamp("20261301120000 +0000")) // month 13
        assertNull(XmltvParser.parseXmltvTimestamp("20261123250000 +0000")) // hour 25
        assertNull(XmltvParser.parseXmltvTimestamp("not-a-timestamp"))
    }

    @Test
    fun `SearchViewModel persists search history ONLY once after 300ms debounce when trimmed query length is at least 2`() = runTest(mainDispatcher) {
        val recordedHistoryWrites = mutableListOf<String>()
        val prefs = object : AuditTestUserPrefsRepository() {
            override suspend fun addSearchHistory(query: String) {
                recordedHistoryWrites += query
            }
        }
        val store = ViewModelStore()
        val vm = ViewModelProvider(
            store,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    SearchViewModel(
                        channelRepository = AddonTestChannelRepository(),
                        userPreferencesRepository = prefs,
                    ) as T
            },
        )[SearchViewModel::class.java]

        try {
            // Rapid keystrokes must NOT persist intermediate prefixes
            vm.setQuery("f")
            vm.setQuery("fo")
            vm.setQuery("foo")
            runCurrent()
            assertTrue("History must not be written immediately during typing", recordedHistoryWrites.isEmpty())

            advanceTimeBy(350L)
            runCurrent()
            assertEquals(listOf("foo"), recordedHistoryWrites)

            // Single-char settled query must NOT persist
            recordedHistoryWrites.clear()
            vm.setQuery(" a ")
            advanceTimeBy(350L)
            runCurrent()
            assertTrue("1-char query must not pollute DataStore search history", recordedHistoryWrites.isEmpty())
        } finally {
            store.clear()
        }
    }

    @Test
    fun `PlayerViewModel stops 4Hz subtitle polling loop unless external subtitle is loaded and enabled`() = runBlocking {
        val movieChannel = Channel(
            id = "mv-sub-loop",
            name = "Subtitle Loop Movie",
            streamUrl = "http://stream.local/loop.mp4",
            groupTitle = "Movies",
            mediaType = MediaType.MOVIE,
        )
        val channelRepo = object : AddonTestChannelRepository() {
            override suspend fun getChannelById(id: String): Channel? = if (id == movieChannel.id) movieChannel else null
        }
        var trackParams = TrackSelectionParameters.DEFAULT_WITHOUT_CONTEXT
        val playerProxy = Proxy.newProxyInstance(
            Player::class.java.classLoader,
            arrayOf(Player::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getCurrentPosition" -> 5_000L
                "getDuration" -> 60_000L
                "isPlaying" -> true
                "getPlayWhenReady" -> true
                "getPlaybackState" -> Player.STATE_READY
                "getCurrentTracks" -> Tracks.EMPTY
                "getTrackSelectionParameters" -> trackParams
                "setTrackSelectionParameters" -> {
                    trackParams = args?.get(0) as TrackSelectionParameters
                    Unit
                }
                "addListener", "removeListener", "stop", "clearMediaItems", "setMediaItem", "setMediaItems", "prepare", "setPlayWhenReady", "play", "pause", "seekTo" -> Unit
                else -> when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    Float::class.javaPrimitiveType -> 1.0f
                    else -> null
                }
            }
        } as Player

        val vm = PlayerViewModel(
            channelRepository = channelRepo,
            userPreferencesRepository = AuditTestUserPrefsRepository(),
            addonPreferencesRepository = InMemoryAddonPreferencesRepository(),
            stremioAddonClient = StremioAddonClient(OkHttpClient(), context),
            subscriptionRepository = NoOpSubscriptionRepository(),
            externalAudioCatalogRepository = object : ExternalAudioCatalogRepository {
                override suspend fun loadCached() = ExternalAudioCatalogResult()
                override suspend fun syncFromPanel(forceRefresh: Boolean) = ExternalAudioCatalogResult()
            },
            externalAudioController = NoOpExternalAudioController(),
            context = context,
        )

        try {
            vm.attachPlayerForTesting(playerProxy)
            vm.loadItem(movieChannel.id, MediaType.MOVIE)
            delay(50L)

            // 1. Before any external subtitle is loaded: loop must NOT run
            assertFalse(vm.isSubtitleSyncLoopActiveForTesting())

            // 2. Activating external subtitle starts the sync loop
            vm.activateLoadedSubtitleZeroReload(
                LoadedExternalSubtitle(
                    label = "Arabic Test",
                    language = "ar",
                    localFilePath = "",
                    extension = "srt",
                    cues = listOf(TimedSubtitleCue(startMs = 0L, endMs = 10_000L, text = "مرحباً")),
                ),
            )
            assertTrue(vm.isSubtitleSyncLoopActiveForTesting())

            // 3. Toggling external subtitles OFF stops the sync loop immediately
            vm.toggleExternalSubtitles()
            assertFalse(vm.isSubtitleSyncLoopActiveForTesting())

            // 4. Toggling back ON restarts it, then switching to off track via selectSubtitleTrack(null) stops it
            vm.toggleExternalSubtitles()
            assertTrue(vm.isSubtitleSyncLoopActiveForTesting())
            vm.selectSubtitleTrack(null)
            assertFalse(vm.isSubtitleSyncLoopActiveForTesting())

            // 5. Re-enable and then stopAndExit must cancel the loop cleanly
            vm.toggleExternalSubtitles()
            assertTrue(vm.isSubtitleSyncLoopActiveForTesting())
            vm.stopAndExit()
            assertFalse(vm.isSubtitleSyncLoopActiveForTesting())
        } finally {
            vm.stopAndExit()
        }
    }
}

private open class AuditTestUserPrefsRepository : UserPreferencesRepository {
    private val prefs = MutableStateFlow(UserPreferences())
    override val userPreferences: Flow<UserPreferences> = prefs.asStateFlow()
    override val searchHistory: Flow<List<String>> = flowOf(emptyList())
    override fun getGlassIntensity(): Flow<Float> = flowOf(1f)
    override fun getBlurIntensity(): Flow<Float> = flowOf(1f)
    override fun getAnimationIntensity(): Flow<Float> = flowOf(1f)
    override fun getAppTheme(): Flow<String> = flowOf("aurora")
    override fun getAmbientTheme(): Flow<String> = flowOf("aurora")
    override fun getAmbientEnabled(): Flow<Boolean> = flowOf(false)
    override fun getAmbientIdleDuration(): Flow<Long> = flowOf(60_000L)
    override fun getAmbientClockVisible(): Flow<Boolean> = flowOf(true)
    override fun getAutoPlayNext(): Flow<Boolean> = flowOf(true)
    override fun getStreamTimeout(): Flow<Int> = flowOf(15)
    override fun getRetryAttempts(): Flow<Int> = flowOf(3)
    override fun getLastSearchQuery(): Flow<String> = flowOf("")
    override suspend fun setGlassIntensity(value: Float) = Unit
    override suspend fun setBlurIntensity(value: Float) = Unit
    override suspend fun setAnimationIntensity(value: Float) = Unit
    override suspend fun setAppTheme(themeId: String) = Unit
    override suspend fun setAmbientTheme(theme: String) = Unit
    override suspend fun setAmbientEnabled(enabled: Boolean) = Unit
    override suspend fun setAmbientIdleDuration(ms: Long) = Unit
    override suspend fun setAmbientClockVisible(visible: Boolean) = Unit
    override suspend fun setAutoPlayNext(enabled: Boolean) = Unit
    override suspend fun setStreamTimeout(seconds: Int) = Unit
    override suspend fun setRetryAttempts(count: Int) = Unit
    override suspend fun setDefaultQuality(quality: String) = Unit
    override suspend fun setAutoPlay(enabled: Boolean) = Unit
    override suspend fun setSubtitlesEnabled(enabled: Boolean) = Unit
    override suspend fun setPreferredSubtitleLanguage(language: String) = Unit
    override suspend fun setTheme(theme: String) = Unit
    override suspend fun setClockVisible(visible: Boolean) = Unit
    override suspend fun setScreenSaverTimeout(minutes: Int) = Unit
    override suspend fun setAutoRefreshEnabled(enabled: Boolean) = Unit
    override suspend fun setAutoRefreshInterval(hours: Int) = Unit
    override suspend fun setConnectionTimeout(seconds: Int) = Unit
    override suspend fun setMaxRetries(retries: Int) = Unit
    override suspend fun setParentalControlEnabled(enabled: Boolean) = Unit
    override suspend fun setParentalPin(pin: String) = Unit
    override suspend fun verifyParentalPin(pin: String): Boolean = false
    override suspend fun clearParentalPin() = Unit
    override suspend fun setGithubRepo(repo: String) = Unit
    override suspend fun setAutoCheckUpdates(enabled: Boolean) = Unit
    override suspend fun addSearchHistory(query: String) = Unit
    override suspend fun removeSearchHistory(query: String) = Unit
    override suspend fun clearSearchHistory() = Unit
}

private class NoOpSubscriptionRepository : SubscriptionRepository {
    override val allSubscriptions: Flow<List<Subscription>> = flowOf(emptyList())
    override val activeSubscription: Flow<Subscription?> = flowOf(null)
    override val syncInfo: Flow<PlaylistInfo> = flowOf(PlaylistInfo())
    override suspend fun getActiveSubscriptionOnce(): Subscription? = null
    override suspend fun getSubscriptionById(id: String): Subscription? = null
    override suspend fun hasAnySubscription(): Boolean = false
    override suspend fun addOrUpdateXtreamSubscription(
        existingId: String?, displayName: String, serverUrl: String, username: String, password: String,
        origin: SubscriptionOrigin, panelServerId: String?, panelServerName: String?, activate: Boolean,
    ): Result<Subscription> = Result.failure(UnsupportedOperationException())
    override suspend fun activateSubscription(subscriptionId: String): Result<Unit> = Result.success(Unit)
    override suspend fun syncSubscription(subscriptionId: String): Result<Unit> = Result.success(Unit)
    override suspend fun syncActiveSubscription(): Result<Unit> = Result.success(Unit)
    override suspend fun syncActiveEpg(): Result<Unit> = Result.success(Unit)
    override suspend fun deleteSubscription(subscriptionId: String): Result<Unit> = Result.success(Unit)
    override suspend fun getDecryptedXtreamPassword(subscriptionId: String): String? = null
}

private class NoOpExternalAudioController : ExternalAudioController {
    override val engineState: StateFlow<ExternalAudioEngineState> = MutableStateFlow(ExternalAudioEngineState())
    override fun startSession() {}
    override fun release() {}
    override fun attach(
        channel: ExternalAudioChannel, initialVideoPositionMs: Long, isVideoLive: Boolean,
        initialOffsetMs: Long, volumePercent: Int, loudnessBoostEnabled: Boolean, startPaused: Boolean,
    ) {}
    override fun pause() {}
    override fun resume() {}
    override fun setVolumePercent(percent: Int) {}
    override fun setLoudnessBoostEnabled(enabled: Boolean) {}
    override fun applySyncOffset(offsetMs: Long, videoPositionMs: Long, isVideoLive: Boolean) {}
    override fun syncWithVideoPosition(videoPositionMs: Long, isVideoLive: Boolean, videoLiveOffsetMs: Long, forceSeek: Boolean) {}
    override fun detach() {}
}
