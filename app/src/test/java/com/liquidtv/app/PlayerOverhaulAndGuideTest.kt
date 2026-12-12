package com.liquidtv.app

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.test.core.app.ApplicationProvider
import com.liquidtv.app.data.audio.ExternalAudioCatalogRepository
import com.liquidtv.app.data.remote.StremioAddonClient
import com.liquidtv.app.domain.model.Channel
import com.liquidtv.app.domain.model.ChannelEpgSummary
import com.liquidtv.app.domain.model.EpgProgram
import com.liquidtv.app.domain.model.ExternalAudioCatalogResult
import com.liquidtv.app.domain.model.ExternalAudioChannel
import com.liquidtv.app.domain.model.MediaType
import com.liquidtv.app.domain.model.PlaylistInfo
import com.liquidtv.app.domain.model.Subscription
import com.liquidtv.app.domain.model.SubscriptionOrigin
import com.liquidtv.app.domain.model.TrackInfo
import com.liquidtv.app.domain.model.UserPreferences
import com.liquidtv.app.domain.repository.ChannelRepository
import com.liquidtv.app.domain.repository.SubscriptionRepository
import com.liquidtv.app.domain.repository.UserPreferencesRepository
import com.liquidtv.app.player.ExternalAudioController
import com.liquidtv.app.player.ExternalAudioEngineState
import com.liquidtv.app.player.LiquidTVPlaybackService
import com.liquidtv.app.player.PlayerMediaHelper
import com.liquidtv.app.player.PlayerViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PlayerOverhaulAndGuideTest {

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

    private fun createViewModel(
        channelRepo: ChannelRepository,
        prefsRepo: UserPreferencesRepository = TestUserPrefsRepository(),
    ): Pair<ViewModelStore, PlayerViewModel> {
        val fakeSubRepo = object : SubscriptionRepository {
            val sub = Subscription(id = "sub-1", name = "Main", serverUrl = "http://panel.example.com", username = "u1")
            override val allSubscriptions: Flow<List<Subscription>> = flowOf(listOf(sub))
            override val activeSubscription: Flow<Subscription?> = flowOf(sub)
            override val syncInfo: Flow<PlaylistInfo> = flowOf(PlaylistInfo())
            override suspend fun getActiveSubscriptionOnce() = sub
            override suspend fun getSubscriptionById(id: String) = sub
            override suspend fun hasAnySubscription() = true
            override suspend fun addOrUpdateXtreamSubscription(
                existingId: String?, displayName: String, serverUrl: String, username: String, password: String,
                origin: SubscriptionOrigin, panelServerId: String?, panelServerName: String?, activate: Boolean,
            ): Result<Subscription> = Result.failure(UnsupportedOperationException())
            override suspend fun activateSubscription(subscriptionId: String) = Result.success(Unit)
            override suspend fun syncSubscription(subscriptionId: String) = Result.success(Unit)
            override suspend fun syncActiveSubscription() = Result.success(Unit)
            override suspend fun syncActiveEpg() = Result.success(Unit)
            override suspend fun deleteSubscription(subscriptionId: String) = Result.success(Unit)
            override suspend fun getDecryptedXtreamPassword(subscriptionId: String) = "p1"
        }
        val fakeCatalog = object : ExternalAudioCatalogRepository {
            override suspend fun loadCached() = ExternalAudioCatalogResult()
            override suspend fun syncFromPanel(forceRefresh: Boolean) = ExternalAudioCatalogResult()
        }
        val fakeAudioCtrl = object : ExternalAudioController {
            override val engineState = MutableStateFlow(ExternalAudioEngineState()).asStateFlow()
            override fun startSession() {}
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
            override fun release() {}
        }
        val store = ViewModelStore()
        val vm = ViewModelProvider(
            store,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return PlayerViewModel(
                        channelRepository = channelRepo,
                        userPreferencesRepository = prefsRepo,
                        addonPreferencesRepository = InMemoryAddonPreferencesRepository(),
                        stremioAddonClient = StremioAddonClient(OkHttpClient(), context),
                        subscriptionRepository = fakeSubRepo,
                        externalAudioCatalogRepository = fakeCatalog,
                        externalAudioController = fakeAudioCtrl,
                        context = context,
                    ) as T
                }
            },
        )[PlayerViewModel::class.java]
        return store to vm
    }

    private class FakePlayerWithTracks {
        var listener: Player.Listener? = null
        var trackSelectionParameters: TrackSelectionParameters = TrackSelectionParameters.DEFAULT_WITHOUT_CONTEXT
        var currentTracksValue: Tracks = Tracks.EMPTY
        val commands = mutableListOf<String>()

        val proxy: Player = Proxy.newProxyInstance(
            Player::class.java.classLoader,
            arrayOf(Player::class.java),
        ) { _, method, args ->
            if (method.name in setOf("stop", "clearMediaItems", "setMediaItem", "prepare")) {
                commands += method.name
            }
            when (method.name) {
                "addListener" -> { listener = args?.get(0) as Player.Listener; Unit }
                "removeListener" -> { if (listener === args?.get(0)) listener = null; Unit }
                "getTrackSelectionParameters" -> trackSelectionParameters
                "setTrackSelectionParameters" -> { trackSelectionParameters = args?.get(0) as TrackSelectionParameters; Unit }
                "getCurrentTracks" -> currentTracksValue
                "isPlaying" -> true
                "getPlayWhenReady" -> true
                "getPlaybackState" -> Player.STATE_READY
                "getCurrentPosition" -> 1_000L
                "getDuration" -> 60_000L
                "getVolume" -> 1.0f
                else -> when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    Float::class.javaPrimitiveType -> 1.0f
                    else -> null
                }
            }
        } as Player
    }

    @Test
    fun `loadItem computes channelDisplayNumber fallback and clears stale EPG before async lookup`() = runBlocking {
        val ch1 = Channel("ch-1", "sub-1", "10", MediaType.LIVE, "Sports 1", "http://s.local/1.m3u8", groupTitle = "Sports", channelNumber = 7)
        val ch2 = Channel("ch-2", "sub-1", "20", MediaType.LIVE, "News 2", "http://s.local/2.m3u8", groupTitle = "News", channelNumber = null)
        val ch1Epg = ChannelEpgSummary(
            current = EpgProgram(id = 1L, subscriptionId = "sub-1", channelTvgId = "10", title = "Match Live", startTimeMs = System.currentTimeMillis() - 600_000L, endTimeMs = System.currentTimeMillis() + 600_000L),
            next = EpgProgram(id = 2L, subscriptionId = "sub-1", channelTvgId = "10", title = "Studio Post", startTimeMs = System.currentTimeMillis() + 600_000L, endTimeMs = System.currentTimeMillis() + 1_200_000L),
        )
        val repo = object : AddonTestChannelRepository() {
            override fun getAllChannels(): Flow<List<Channel>> = flowOf(listOf(ch1, ch2))
            override suspend fun getChannelById(id: String): Channel? = listOf(ch1, ch2).firstOrNull { it.id == id }
            override suspend fun fetchShortEpgIfNeeded(channel: Channel): ChannelEpgSummary {
                if (channel.id == "ch-2") delay(120L)
                return if (channel.id == "ch-1") ch1Epg else ChannelEpgSummary()
            }
            override fun observeChannelEpg(channel: Channel): Flow<ChannelEpgSummary> =
                flowOf(if (channel.id == "ch-1") ch1Epg else ChannelEpgSummary())
        }

        val player = FakePlayerWithTracks()
        val (store, vm) = createViewModel(repo)
        try {
            vm.attachPlayerForTesting(player.proxy)
            vm.loadItem("ch-1", MediaType.LIVE)
            delay(60L)
            assertEquals(7, vm.state.value.channelDisplayNumber)
            assertEquals("Match Live", vm.state.value.epgSummary.current?.title)
            assertEquals("Studio Post", vm.state.value.epgSummary.next?.title)

            vm.loadItem("ch-2", MediaType.LIVE)
            assertNull("Stale EPG current must be cleared immediately on switch", vm.state.value.epgSummary.current)
            assertNull("Stale EPG next must be cleared immediately on switch", vm.state.value.epgSummary.next)
            delay(180L)
            assertEquals(2, vm.state.value.channelDisplayNumber)
            assertNull(vm.state.value.epgSummary.current)
        } finally {
            store.clear()
        }
    }

    @Test
    fun `extractTracks captures isDefault, isForced, and readable language names`() {
        val arAudio = Format.Builder()
            .setId("a_ar")
            .setSampleMimeType(MimeTypes.AUDIO_AAC)
            .setLanguage("ar")
            .setChannelCount(2)
            .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
            .build()
        val enAudio = Format.Builder()
            .setId("a_en")
            .setSampleMimeType(MimeTypes.AUDIO_AAC)
            .setLanguage("en")
            .setChannelCount(6)
            .build()
        val arSubForced = Format.Builder()
            .setId("s_ar")
            .setSampleMimeType(MimeTypes.TEXT_VTT)
            .setLanguage("ar")
            .setSelectionFlags(C.SELECTION_FLAG_DEFAULT or C.SELECTION_FLAG_FORCED)
            .build()

        val tracks = Tracks(
            listOf(
                Tracks.Group(TrackGroup("audio", arAudio, enAudio), false, intArrayOf(C.FORMAT_HANDLED, C.FORMAT_HANDLED), booleanArrayOf(true, false)),
                Tracks.Group(TrackGroup("sub", arSubForced), false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(true)),
            ),
        )

        val audioList = PlayerMediaHelper.extractTracks(tracks, C.TRACK_TYPE_AUDIO)
        assertEquals(2, audioList.size)
        assertTrue(audioList[0].isDefault)
        assertTrue(audioList[0].label.contains("العربية"))
        assertTrue(audioList[0].label.contains("2 قناة"))
        assertFalse(audioList[1].isDefault)
        assertTrue(audioList[1].label.contains("English"))
        assertTrue(audioList[1].label.contains("6 قناة"))

        val subList = PlayerMediaHelper.extractTracks(tracks, C.TRACK_TYPE_TEXT)
        assertEquals(1, subList.size)
        assertTrue(subList[0].isDefault)
        assertTrue(subList[0].isForced)
        assertEquals("العربية", subList[0].label)
    }

    @Test
    fun `buildChannelResetTrackParameters honors preferences and clears prior channel manual audio & subtitle overrides`() {
        val dummyFormat = Format.Builder().setId("a2").setSampleMimeType(MimeTypes.AUDIO_AAC).setLanguage("fr").build()
        val dummySubFormat = Format.Builder().setId("s2").setSampleMimeType(MimeTypes.TEXT_VTT).setLanguage("en").build()
        val dirtyParams = TrackSelectionParameters.DEFAULT_WITHOUT_CONTEXT
            .buildUpon()
            .setOverrideForType(TrackSelectionOverride(TrackGroup("a", dummyFormat), 0))
            .setOverrideForType(TrackSelectionOverride(TrackGroup("s", dummySubFormat), 0))
            .setPreferredAudioLanguages("fr")
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .build()

        val resetWithSubs = PlayerMediaHelper.buildChannelResetTrackParameters(
            current = dirtyParams,
            prefs = UserPreferences(subtitlesEnabled = true, preferredSubtitleLanguage = "ar"),
        )
        assertTrue("Previous audio override must be cleared", resetWithSubs.overrides.isEmpty())
        assertTrue("Preferred audio languages must be cleared so stream DEFAULT flag wins", resetWithSubs.preferredAudioLanguages.isEmpty())
        assertFalse("Subtitles track type must be enabled when prefs.subtitlesEnabled=true", C.TRACK_TYPE_TEXT in resetWithSubs.disabledTrackTypes)
        assertEquals(listOf("ar"), resetWithSubs.preferredTextLanguages)

        val resetSubsOff = PlayerMediaHelper.buildChannelResetTrackParameters(
            current = dirtyParams,
            prefs = UserPreferences(subtitlesEnabled = false, preferredSubtitleLanguage = "ar"),
        )
        assertTrue("Subtitles track type must be disabled when prefs.subtitlesEnabled=false", C.TRACK_TYPE_TEXT in resetSubsOff.disabledTrackTypes)
    }

    @Test
    fun `PlayerViewModel clears track overrides on channel switch and supports manual audio selection`() = runBlocking {
        val ch1 = Channel("ch-1", "sub-1", "1", MediaType.LIVE, "Ch 1", "http://s.local/1.m3u8")
        val ch2 = Channel("ch-2", "sub-1", "2", MediaType.LIVE, "Ch 2", "http://s.local/2.m3u8")
        val repo = object : AddonTestChannelRepository() {
            override fun getAllChannels(): Flow<List<Channel>> = flowOf(listOf(ch1, ch2))
            override suspend fun getChannelById(id: String): Channel? = listOf(ch1, ch2).firstOrNull { it.id == id }
        }
        val f1 = Format.Builder().setId("a1").setSampleMimeType(MimeTypes.AUDIO_AAC).setLanguage("ar").build()
        val f2 = Format.Builder().setId("a2").setSampleMimeType(MimeTypes.AUDIO_AAC).setLanguage("en").build()
        val tracks = Tracks(
            listOf(Tracks.Group(TrackGroup("audio", f1, f2), false, intArrayOf(C.FORMAT_HANDLED, C.FORMAT_HANDLED), booleanArrayOf(true, false))),
        )
        val player = FakePlayerWithTracks()
        val (store, vm) = createViewModel(repo, TestUserPrefsRepository(UserPreferences(subtitlesEnabled = true, preferredSubtitleLanguage = "ar")))
        try {
            vm.attachPlayerForTesting(player.proxy)
            vm.loadItem("ch-1", MediaType.LIVE)
            delay(40L)
            player.currentTracksValue = tracks
            vm.selectAudioTrack(TrackInfo(groupIndex = 0, trackIndex = 1, label = "English", language = "en", isSelected = false))
            assertTrue("Manual audio override must be applied", player.trackSelectionParameters.overrides.isNotEmpty())

            vm.loadItem("ch-2", MediaType.LIVE)
            delay(40L)
            assertTrue("Switching channels must reset previous audio override", player.trackSelectionParameters.overrides.isEmpty())
            assertTrue(vm.state.value.audioTracks.isEmpty())
        } finally {
            store.clear()
        }
    }

    @Test
    fun `MiniChannelGuide open, group filter, focus navigation NEVER interrupts playback and tunes ONLY on OK`() = runBlocking {
        val chB = Channel("ch-b", "sub-1", "1", MediaType.LIVE, "Channel B", "http://s.local/b.m3u8", groupTitle = "Sports", channelNumber = 10)
        val chA = Channel("ch-a", "sub-1", "2", MediaType.LIVE, "Channel A", "http://s.local/a.m3u8", groupTitle = "News", channelNumber = 20)
        val chC = Channel("ch-c", "sub-1", "3", MediaType.LIVE, "Channel C", "http://s.local/c.m3u8", groupTitle = "Sports", isFavorite = true, channelNumber = 30)

        val repo = object : AddonTestChannelRepository() {
            override fun getAllChannels(): Flow<List<Channel>> = flowOf(listOf(chB, chA, chC))
            override suspend fun getChannelById(id: String): Channel? = listOf(chB, chA, chC).firstOrNull { it.id == id }
        }
        val player = FakePlayerWithTracks()
        val (store, vm) = createViewModel(repo)
        try {
            vm.attachPlayerForTesting(player.proxy)
            vm.loadItem("ch-b", MediaType.LIVE)
            delay(40L)

            player.commands.clear()

            vm.openChannelGuide()
            assertTrue(vm.state.value.showChannelGuide)
            assertEquals("ch-b", vm.state.value.guideFocusedChannelId)
            assertTrue("Opening guide must not issue player stop/prepare commands", player.commands.isEmpty())

            vm.setGuideFocusedChannel(chC)
            delay(130L)
            assertEquals("ch-c", vm.state.value.guideFocusedChannelId)
            assertEquals("ch-b", vm.state.value.channel?.id)
            assertTrue("Focusing channel in guide must not interrupt playback", player.commands.isEmpty())

            vm.selectGuideGroup("Sports")
            vm.closeChannelGuide(scrollIndex = 2, scrollOffset = 18)
            assertFalse(vm.state.value.showChannelGuide)
            assertEquals("Sports", vm.state.value.guideSelectedGroup)
            assertEquals(2, vm.state.value.guideScrollIndex)
            assertEquals(18, vm.state.value.guideScrollOffset)
            assertTrue("Closing guide must not interrupt playback", player.commands.isEmpty())

            vm.openChannelGuide()
            assertEquals("Sports", vm.state.value.guideSelectedGroup)
            assertEquals(2, vm.state.value.guideScrollIndex)

            vm.selectChannelFromGuide(chC, scrollIndex = 1, scrollOffset = 4)
            delay(40L)
            assertFalse(vm.state.value.showChannelGuide)
            assertEquals("ch-c", vm.state.value.channel?.id)
            assertTrue("Selecting channel from guide must tune player", "setMediaItem" in player.commands)
        } finally {
            store.clear()
        }
    }

    @Test
    fun `PlayerMediaHelper and LiquidTVPlaybackService route HLS and DASH streams properly`() {
        assertEquals(MimeTypes.APPLICATION_M3U8, PlayerMediaHelper.detectMimeType("https://cdn.example/live/master.m3u8?token=1"))
        assertEquals(MimeTypes.APPLICATION_MPD, PlayerMediaHelper.detectMimeType("https://cdn.example/dash/manifest.mpd"))

        val factory = LiquidTVPlaybackService.buildPlaybackMediaSourceFactory(
            context = context,
            dataSourceFactory = DefaultDataSource.Factory(context),
        )
        val hlsSource = factory.createMediaSource(
            MediaItem.Builder()
                .setUri(Uri.parse("https://cdn.example/live/master.m3u8"))
                .setMimeType(MimeTypes.APPLICATION_M3U8)
                .build(),
        )
        val dashSource = factory.createMediaSource(
            MediaItem.Builder()
                .setUri(Uri.parse("https://cdn.example/dash/manifest.mpd"))
                .setMimeType(MimeTypes.APPLICATION_MPD)
                .build(),
        )
        assertTrue("HLS must produce HlsMediaSource", hlsSource is HlsMediaSource)
        assertTrue("DASH must produce DashMediaSource", dashSource is DashMediaSource)
        assertNotNull(hlsSource)
        assertNotNull(dashSource)
    }
}

private class TestUserPrefsRepository(
    initial: UserPreferences = UserPreferences(),
) : UserPreferencesRepository {
    private val prefs = MutableStateFlow(initial)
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
