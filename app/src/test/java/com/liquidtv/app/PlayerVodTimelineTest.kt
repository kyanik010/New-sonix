package com.liquidtv.app

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.unit.dp
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.test.core.app.ApplicationProvider
import com.liquidtv.app.data.audio.ExternalAudioCatalogRepository
import com.liquidtv.app.data.remote.StremioAddonClient
import com.liquidtv.app.domain.model.AudioChannelBrand
import com.liquidtv.app.domain.model.Category
import com.liquidtv.app.domain.model.Channel
import com.liquidtv.app.domain.model.ChannelEpgSummary
import com.liquidtv.app.domain.model.Country
import com.liquidtv.app.domain.model.EpisodeItem
import com.liquidtv.app.domain.model.ExternalAudioCatalogResult
import com.liquidtv.app.domain.model.ExternalAudioChannel
import com.liquidtv.app.domain.model.ExternalAudioStatus
import com.liquidtv.app.domain.model.Language
import com.liquidtv.app.domain.model.MediaType
import com.liquidtv.app.domain.model.PlaylistInfo
import com.liquidtv.app.domain.model.SeriesItem
import com.liquidtv.app.domain.model.Subscription
import com.liquidtv.app.domain.model.SubscriptionOrigin
import com.liquidtv.app.domain.model.UserPreferences
import com.liquidtv.app.domain.repository.ChannelRepository
import com.liquidtv.app.domain.repository.SubscriptionRepository
import com.liquidtv.app.domain.repository.UserPreferencesRepository
import com.liquidtv.app.player.ExternalAudioController
import com.liquidtv.app.player.ExternalAudioEngineState
import com.liquidtv.app.player.PlayerUiState
import com.liquidtv.app.player.PlayerViewModel
import com.liquidtv.app.ui.screens.player.PlayerVodTimelineBar
import com.liquidtv.app.ui.theme.LiquidTVTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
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
import java.lang.reflect.Proxy

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w1280dp-h720dp-xhdpi")
class PlayerVodTimelineTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var context: Context
    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        context = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `PlayerVodTimelineBar renders for valid VOD duration and hides when duration is invalid`() {
        val stateFlow = MutableStateFlow(
            PlayerUiState(
                mediaType = MediaType.MOVIE,
                currentPositionMs = 20_000L,
                durationMs = 120_000L,
            ),
        )
        var seekCalled = false

        composeRule.setContent {
            LiquidTVTheme {
                PlayerVodTimelineBar(
                    stateFlow = stateFlow,
                    onSeekTo = { seekCalled = true },
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("player_vod_timeline_bar").assertIsDisplayed()
        composeRule.onNodeWithText("00:20").assertIsDisplayed()
        composeRule.onNodeWithText("02:00").assertIsDisplayed()

        stateFlow.value = stateFlow.value.copy(durationMs = 0L)
        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithTag("player_vod_timeline_bar").fetchSemanticsNodes().isEmpty())
        assertFalse(seekCalled)
    }

    @Test
    fun `D-pad UP moves focus from dock button to timeline bar and DOWN returns focus`() {
        val stateFlow = MutableStateFlow(
            PlayerUiState(
                mediaType = MediaType.MOVIE,
                currentPositionMs = 30_000L,
                durationMs = 180_000L,
            ),
        )
        var timelineFocused = false

        composeRule.setContent {
            LiquidTVTheme {
                val timelineRequester = remember { FocusRequester() }
                val playPauseRequester = remember { FocusRequester() }
                Column {
                    PlayerVodTimelineBar(
                        stateFlow = stateFlow,
                        onSeekTo = {},
                        focusRequester = timelineRequester,
                        downFocusRequester = playPauseRequester,
                        onFocused = { timelineFocused = true },
                    )
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .focusRequester(playPauseRequester)
                            .focusProperties { up = timelineRequester }
                            .clickable { }
                            .testTag("dock_play_pause"),
                    )
                }
            }
        }

        composeRule.onNodeWithTag("dock_play_pause").requestFocus().assertIsFocused()
        composeRule.onNodeWithTag("player_vod_timeline_bar")
            .assertIsNotFocused()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "unfocused"))

        composeRule.onNodeWithTag("dock_play_pause").performKeyInput {
            pressKey(Key.DirectionUp)
        }
        composeRule.waitForIdle()

        assertTrue(timelineFocused)
        composeRule.onNodeWithTag("player_vod_timeline_bar")
            .assertIsFocused()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "focused"))

        composeRule.onNodeWithTag("player_vod_timeline_bar").performKeyInput {
            pressKey(Key.DirectionDown)
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("dock_play_pause").assertIsFocused()
    }

    @Test
    fun `D-pad RIGHT seeks forward and LEFT seeks backward in RTL layout without OK and clamps bounds`() {
        val stateFlow = MutableStateFlow(
            PlayerUiState(
                mediaType = MediaType.SERIES_EPISODE,
                currentPositionMs = 20_000L,
                durationMs = 35_000L,
            ),
        )
        val seekTargets = mutableListOf<Long>()
        var interactions = 0

        composeRule.setContent {
            LiquidTVTheme {
                PlayerVodTimelineBar(
                    stateFlow = stateFlow,
                    onSeekTo = { target ->
                        seekTargets += target
                        stateFlow.value = stateFlow.value.copy(currentPositionMs = target)
                    },
                    seekStepMs = 10_000L,
                    onUserInteraction = { interactions++ },
                )
            }
        }

        composeRule.onNodeWithTag("player_vod_timeline_bar").requestFocus().assertIsFocused()

        // RIGHT -> forward (+10s)
        composeRule.onNodeWithTag("player_vod_timeline_bar").performKeyInput {
            pressKey(Key.DirectionRight)
        }
        composeRule.waitForIdle()
        assertEquals(listOf(30_000L), seekTargets)
        composeRule.onNodeWithText("00:30").assertIsDisplayed()

        // RIGHT again -> clamps to duration (35s)
        composeRule.onNodeWithTag("player_vod_timeline_bar").performKeyInput {
            pressKey(Key.DirectionRight)
        }
        composeRule.waitForIdle()
        assertEquals(listOf(30_000L, 35_000L), seekTargets)
        composeRule.onNodeWithTag("player_vod_current_time").assertIsDisplayed()

        // LEFT -> backward (-10s) -> 25s
        composeRule.onNodeWithTag("player_vod_timeline_bar").performKeyInput {
            pressKey(Key.DirectionLeft)
        }
        composeRule.waitForIdle()
        assertEquals(listOf(30_000L, 35_000L, 25_000L), seekTargets)
        composeRule.onNodeWithText("00:25").assertIsDisplayed()

        // Multiple LEFT presses clamp at 0
        composeRule.onNodeWithTag("player_vod_timeline_bar").performKeyInput {
            pressKey(Key.DirectionLeft)
            pressKey(Key.DirectionLeft)
            pressKey(Key.DirectionLeft)
        }
        composeRule.waitForIdle()
        assertEquals(0L, seekTargets.last())
        assertEquals(6, interactions)
    }

    @Test
    fun `Timeline keeps focus across periodic position updates and re-shows cleanly`() {
        val stateFlow = MutableStateFlow(
            PlayerUiState(
                mediaType = MediaType.MOVIE,
                currentPositionMs = 10_000L,
                durationMs = 120_000L,
            ),
        )
        var visible by mutableStateOf(true)
        var lastSeek: Long? = null

        composeRule.setContent {
            LiquidTVTheme {
                if (visible) {
                    PlayerVodTimelineBar(
                        stateFlow = stateFlow,
                        onSeekTo = { lastSeek = it },
                    )
                }
            }
        }

        composeRule.onNodeWithTag("player_vod_timeline_bar").requestFocus().assertIsFocused()

        // Simulate 1s playback ticks
        for (sec in 11..15) {
            stateFlow.value = stateFlow.value.copy(currentPositionMs = sec * 1_000L)
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("player_vod_timeline_bar").assertIsFocused()
        }

        // Hide and re-show controls
        visible = false
        composeRule.waitForIdle()
        visible = true
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("player_vod_timeline_bar")
            .requestFocus()
            .assertIsFocused()
            .performKeyInput { pressKey(Key.DirectionRight) }
        composeRule.waitForIdle()
        assertEquals(25_000L, lastSeek)
    }

    @Test
    fun `Rapid D-pad presses accumulate before upstream position updates`() {
        val stateFlow = MutableStateFlow(
            PlayerUiState(
                mediaType = MediaType.MOVIE,
                currentPositionMs = 10_000L,
                durationMs = 120_000L,
            ),
        )
        val seekTargets = mutableListOf<Long>()

        composeRule.setContent {
            LiquidTVTheme {
                PlayerVodTimelineBar(
                    stateFlow = stateFlow,
                    // Intentionally do not update stateFlow immediately to simulate async Media3 seek
                    onSeekTo = { seekTargets += it },
                    seekStepMs = 10_000L,
                )
            }
        }

        composeRule.onNodeWithTag("player_vod_timeline_bar").requestFocus().performKeyInput {
            pressKey(Key.DirectionRight)
            pressKey(Key.DirectionRight)
        }
        composeRule.waitForIdle()

        assertEquals(listOf(20_000L, 30_000L), seekTargets)
        composeRule.onNodeWithText("00:30").assertIsDisplayed()
    }

    @Test
    fun `PlayerViewModel seekTo and seekBy update position immediately guard invalid duration and preserve external audio sync`() {
        var playerPos = 15_000L
        var playerDuration = 120_000L
        val recordedSeeks = mutableListOf<Long>()
        val trackParams = TrackSelectionParameters.DEFAULT_WITHOUT_CONTEXT

        val playerProxy = Proxy.newProxyInstance(
            Player::class.java.classLoader,
            arrayOf(Player::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getCurrentPosition" -> playerPos
                "getDuration" -> playerDuration
                "isPlaying" -> true
                "getPlayWhenReady" -> true
                "getPlaybackState" -> Player.STATE_READY
                "getCurrentTracks" -> Tracks.EMPTY
                "getTrackSelectionParameters" -> trackParams
                "seekTo" -> {
                    val target = (args?.firstOrNull() as? Long) ?: 0L
                    recordedSeeks += target
                    playerPos = target
                    Unit
                }
                "addListener", "removeListener", "stop", "clearMediaItems", "setMediaItem", "setMediaItems", "prepare", "setPlayWhenReady", "play", "pause", "setTrackSelectionParameters" -> Unit
                else -> when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    Float::class.javaPrimitiveType -> 1.0f
                    else -> null
                }
            }
        } as Player

        val movieChannel = Channel(
            id = "movie-1",
            mediaType = MediaType.MOVIE,
            name = "Test Movie",
            streamUrl = "http://stream.local/movie/1.mp4",
            containerExtension = "mp4",
            durationSec = 120,
        )
        val liveChannel = Channel(
            id = "live-1",
            mediaType = MediaType.LIVE,
            name = "Test Live",
            streamUrl = "http://stream.local/live/1.ts",
            containerExtension = "ts",
        )
        val externalAudioChannel = ExternalAudioChannel(
            id = "ext-1",
            name = "Arabic Commentary",
            number = "1",
            streamUrl = "http://audio.local/1.m3u8",
            brand = AudioChannelBrand.OTHER,
            categoryName = "Commentary",
        )

        val extAudio = TimelineTestExternalAudioController()
        val vm = PlayerViewModel(
            channelRepository = TimelineTestChannelRepo(
                channelsById = mapOf(
                    movieChannel.id to movieChannel,
                    liveChannel.id to liveChannel,
                ),
            ),
            userPreferencesRepository = TimelineTestPrefsRepo(),
            addonPreferencesRepository = InMemoryAddonPreferencesRepository(),
            stremioAddonClient = StremioAddonClient(OkHttpClient(), context),
            subscriptionRepository = TimelineTestSubscriptionRepo(),
            externalAudioCatalogRepository = object : ExternalAudioCatalogRepository {
                override suspend fun loadCached() = ExternalAudioCatalogResult()
                override suspend fun syncFromPanel(forceRefresh: Boolean) = ExternalAudioCatalogResult()
            },
            externalAudioController = extAudio,
            context = context,
            autoConnectMediaController = false,
        )

        try {
            vm.attachPlayerForTesting(playerProxy)
            vm.loadItem(movieChannel.id, MediaType.MOVIE)
            assertEquals(MediaType.MOVIE, vm.state.value.mediaType)

            vm.selectExternalAudioChannel(externalAudioChannel)
            assertTrue(vm.state.value.externalAudio.isAttached)
            extAudio.syncCalls.clear()

            // Valid duration seekTo updates state immediately, clamps within [0, duration], and syncs external audio
            vm.seekTo(50_000L)
            assertEquals(listOf(50_000L), recordedSeeks)
            assertEquals(50_000L, vm.state.value.currentPositionMs)
            assertEquals(120_000L, vm.state.value.durationMs)
            assertEquals(listOf(SyncCall(50_000L, isVideoLive = false, forceSeek = true)), extAudio.syncCalls)

            vm.seekTo(999_000L)
            assertEquals(120_000L, recordedSeeks.last())
            assertEquals(120_000L, vm.state.value.currentPositionMs)
            assertEquals(SyncCall(120_000L, isVideoLive = false, forceSeek = true), extAudio.syncCalls.last())

            // seekBy updates position immediately, clamps cleanly, and syncs external audio
            vm.seekBy(-20_000L)
            assertEquals(100_000L, recordedSeeks.last())
            assertEquals(100_000L, vm.state.value.currentPositionMs)
            assertEquals(SyncCall(100_000L, isVideoLive = false, forceSeek = true), extAudio.syncCalls.last())

            vm.seekTo(-5_000L)
            assertEquals(0L, recordedSeeks.last())
            assertEquals(0L, vm.state.value.currentPositionMs)
            assertEquals(SyncCall(0L, isVideoLive = false, forceSeek = true), extAudio.syncCalls.last())

            // Invalid/unset duration prevents calling player.seekTo or syncing external audio
            recordedSeeks.clear()
            extAudio.syncCalls.clear()
            playerDuration = C.TIME_UNSET
            vm.seekTo(30_000L)
            vm.seekBy(10_000L)
            assertTrue(recordedSeeks.isEmpty())
            assertTrue(extAudio.syncCalls.isEmpty())
            assertEquals(0L, vm.state.value.currentPositionMs)

            playerDuration = 0L
            vm.seekTo(30_000L)
            vm.seekBy(10_000L)
            assertTrue(recordedSeeks.isEmpty())
            assertTrue(extAudio.syncCalls.isEmpty())
            assertEquals(0L, vm.state.value.currentPositionMs)

            // LIVE playback must not force-seek external audio on seekTo/seekBy
            playerDuration = 120_000L
            vm.loadItem(liveChannel.id, MediaType.LIVE)
            assertEquals(MediaType.LIVE, vm.state.value.mediaType)
            vm.selectExternalAudioChannel(externalAudioChannel)
            assertTrue(vm.state.value.externalAudio.isAttached)
            extAudio.syncCalls.clear()
            vm.seekTo(40_000L)
            assertEquals(40_000L, recordedSeeks.last())
            assertEquals(40_000L, vm.state.value.currentPositionMs)
            assertTrue(extAudio.syncCalls.isEmpty())
        } finally {
            vm.stopAndExit()
        }
    }
}

private class TimelineTestPrefsRepo : UserPreferencesRepository {
    private val prefs = MutableStateFlow(UserPreferences())
    override val userPreferences: Flow<UserPreferences> = prefs.asStateFlow()
    override val searchHistory: Flow<List<String>> = flowOf(emptyList())
    override fun getGlassIntensity(): Flow<Float> = flowOf(1f)
    override fun getBlurIntensity(): Flow<Float> = flowOf(1f)
    override fun getAnimationIntensity(): Flow<Float> = flowOf(1f)
    override fun getAppTheme(): Flow<String> = flowOf(prefs.value.appTheme)
    override fun getAmbientTheme(): Flow<String> = flowOf(prefs.value.theme)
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

private class TimelineTestSubscriptionRepo : SubscriptionRepository {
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

private class TimelineTestChannelRepo(
    private val channelsById: Map<String, Channel> = emptyMap(),
) : ChannelRepository {
    override fun getAllChannels(): Flow<List<Channel>> = flowOf(channelsById.values.toList())
    override fun getMovies(): Flow<List<Channel>> = flowOf(channelsById.values.filter { it.mediaType == MediaType.MOVIE })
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
    override suspend fun getChannelById(id: String): Channel? = channelsById[id]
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

private data class SyncCall(
    val videoPositionMs: Long,
    val isVideoLive: Boolean,
    val forceSeek: Boolean,
)

private class TimelineTestExternalAudioController : ExternalAudioController {
    private val _engineState = MutableStateFlow(ExternalAudioEngineState())
    override val engineState: StateFlow<ExternalAudioEngineState> = _engineState.asStateFlow()
    val syncCalls = mutableListOf<SyncCall>()
    override fun startSession() {}
    override fun release() {
        _engineState.value = ExternalAudioEngineState()
    }
    override fun attach(
        channel: ExternalAudioChannel, initialVideoPositionMs: Long, isVideoLive: Boolean,
        initialOffsetMs: Long, volumePercent: Int, loudnessBoostEnabled: Boolean, startPaused: Boolean,
    ) {
        _engineState.value = ExternalAudioEngineState(
            channelId = channel.id,
            status = ExternalAudioStatus.ACTIVE,
            isPcmVerified = true,
        )
    }
    override fun pause() {}
    override fun resume() {}
    override fun setVolumePercent(percent: Int) {}
    override fun setLoudnessBoostEnabled(enabled: Boolean) {}
    override fun applySyncOffset(offsetMs: Long, videoPositionMs: Long, isVideoLive: Boolean) {}
    override fun syncWithVideoPosition(videoPositionMs: Long, isVideoLive: Boolean, videoLiveOffsetMs: Long, forceSeek: Boolean) {
        syncCalls += SyncCall(
            videoPositionMs = videoPositionMs,
            isVideoLive = isVideoLive,
            forceSeek = forceSeek,
        )
    }
    override fun detach() {
        _engineState.value = ExternalAudioEngineState()
    }
}
