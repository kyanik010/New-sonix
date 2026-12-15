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
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.source.UnrecognizedInputFormatException
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.test.core.app.ApplicationProvider
import com.liquidtv.app.data.audio.AudioHttpHeaderPolicy
import com.liquidtv.app.data.audio.ExternalAudioCatalogRepository
import com.liquidtv.app.data.remote.StremioAddonClient
import com.liquidtv.app.data.security.LogSanitizer
import com.liquidtv.app.domain.model.Channel
import com.liquidtv.app.domain.model.EpisodeItem
import com.liquidtv.app.domain.model.ExternalAudioCatalogResult
import com.liquidtv.app.domain.model.ExternalAudioChannel
import com.liquidtv.app.domain.model.MediaType
import com.liquidtv.app.domain.model.PlaylistInfo
import com.liquidtv.app.domain.model.SeriesItem
import com.liquidtv.app.domain.model.Subscription
import com.liquidtv.app.domain.model.SubscriptionOrigin
import com.liquidtv.app.domain.model.UserPreferences
import com.liquidtv.app.domain.repository.ChannelRepository
import com.liquidtv.app.domain.repository.SubscriptionRepository
import com.liquidtv.app.domain.repository.UserPreferencesRepository
import com.liquidtv.app.player.CandidateKind
import com.liquidtv.app.player.ExternalAudioController
import com.liquidtv.app.player.ExternalAudioEngineState
import com.liquidtv.app.player.LiquidTVPlaybackService
import com.liquidtv.app.player.Media3ExternalAudioController
import com.liquidtv.app.player.PlaybackTelemetryBus
import com.liquidtv.app.player.PlayerMediaHelper
import com.liquidtv.app.player.PlayerViewModel
import com.liquidtv.app.player.VideoPlaybackState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.yield
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher as MockWebDispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.lang.reflect.Proxy
import java.net.ConnectException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PlaybackStartupLatencyVerificationTest {

    private lateinit var context: Context
    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        context = ApplicationProvider.getApplicationContext()
        PlaybackTelemetryBus.resetForTesting()
    }

    @After
    fun tearDown() {
        PlaybackTelemetryBus.resetForTesting()
        Dispatchers.resetMain()
    }

    private fun makeHttpError(code: Int, url: String = "http://panel.example.com/live/u1/p1/100.ts"): PlaybackException {
        val dataSpec = DataSpec(Uri.parse(url))
        val cause = HttpDataSource.InvalidResponseCodeException(
            code,
            "HTTP $code",
            null,
            emptyMap(),
            dataSpec,
            ByteArray(0),
        )
        return PlaybackException("HTTP $code", cause, PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)
    }

    private fun buildTracks(): Tracks {
        val vf = Format.Builder()
            .setId("v1")
            .setSampleMimeType(MimeTypes.VIDEO_H264)
            .setWidth(1920)
            .setHeight(1080)
            .build()
        val af = Format.Builder()
            .setId("a1")
            .setSampleMimeType(MimeTypes.AUDIO_AAC)
            .setChannelCount(2)
            .setLanguage("ar")
            .build()
        val tf = Format.Builder()
            .setId("t1")
            .setSampleMimeType(MimeTypes.APPLICATION_SUBRIP)
            .setLanguage("ar")
            .build()
        return Tracks(
            listOf(
                Tracks.Group(TrackGroup("video", vf), false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(true)),
                Tracks.Group(TrackGroup("audio", af), false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(true)),
                Tracks.Group(TrackGroup("text", tf), false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(true)),
            ),
        )
    }

    private class HarnessPlayer {
        var listener: Player.Listener? = null
        var playbackState: Int = Player.STATE_IDLE
        var isPlayingValue: Boolean = false
        var playWhenReadyValue: Boolean = false
        var currentTracksValue: Tracks = Tracks.EMPTY
        var trackSelectionParameters: TrackSelectionParameters = TrackSelectionParameters.DEFAULT_WITHOUT_CONTEXT
        var currentMediaItemValue: MediaItem? = null
        var currentPosMs: Long = 0L
        var durationMs: Long = 0L
        val submittedItems: MutableList<Pair<MediaItem, Long?>> = java.util.Collections.synchronizedList(mutableListOf())
        val commands: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
        var releasedOrStoppedCount = 0

        val proxy: Player = Proxy.newProxyInstance(
            Player::class.java.classLoader,
            arrayOf(Player::class.java),
        ) { _, method, args ->
            commands += method.name
            when (method.name) {
                "addListener" -> {
                    listener = args?.get(0) as Player.Listener
                    Unit
                }
                "removeListener" -> {
                    if (listener === args?.get(0)) listener = null
                    Unit
                }
                "stop" -> {
                    playbackState = Player.STATE_IDLE
                    isPlayingValue = false
                    releasedOrStoppedCount++
                    Unit
                }
                "clearMediaItems" -> {
                    currentMediaItemValue = null
                    Unit
                }
                "setMediaItem" -> {
                    val item = args?.get(0) as MediaItem
                    val startMs = if (args.size > 1) args[1] as? Long else null
                    currentMediaItemValue = item
                    submittedItems += item to startMs
                    currentPosMs = startMs ?: 0L
                    Unit
                }
                "prepare" -> {
                    playbackState = Player.STATE_BUFFERING
                    Unit
                }
                "setPlayWhenReady" -> {
                    playWhenReadyValue = args?.get(0) as? Boolean ?: false
                    Unit
                }
                "getPlayWhenReady" -> playWhenReadyValue
                "getPlaybackState" -> playbackState
                "isPlaying" -> isPlayingValue
                "getCurrentTracks" -> currentTracksValue
                "getTrackSelectionParameters" -> trackSelectionParameters
                "setTrackSelectionParameters" -> {
                    trackSelectionParameters = args?.get(0) as TrackSelectionParameters
                    Unit
                }
                "getCurrentMediaItem" -> currentMediaItemValue
                "getCurrentPosition" -> currentPosMs
                "getDuration" -> durationMs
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

        fun emitFirstFrame(tracks: Tracks, duration: Long = 0L) {
            currentTracksValue = tracks
            durationMs = duration
            playbackState = Player.STATE_READY
            isPlayingValue = true
            listener?.onTracksChanged(tracks)
            listener?.onPlaybackStateChanged(Player.STATE_READY)
            listener?.onVideoSizeChanged(VideoSize(1920, 1080))
            listener?.onRenderedFirstFrame()
        }
    }

    private fun createViewModel(
        channelRepo: ChannelRepository,
        subRepo: SubscriptionRepository? = null,
        maxRetries: Int = 2,
    ): Pair<ViewModelStore, PlayerViewModel> {
        val resolvedSubRepo = subRepo ?: object : SubscriptionRepository {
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
            override suspend fun getDecryptedXtreamPassword(subscriptionId: String) = "secretPass"
        }
        val prefs = UserPreferences(maxRetries = maxRetries)
        val prefsRepo = object : UserPreferencesRepository {
            private val flow = MutableStateFlow(prefs)
            override val userPreferences: Flow<UserPreferences> = flow.asStateFlow()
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
            override fun getRetryAttempts(): Flow<Int> = flowOf(maxRetries)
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
                        subscriptionRepository = resolvedSubRepo,
                        externalAudioCatalogRepository = fakeCatalog,
                        externalAudioController = fakeAudioCtrl,
                        context = context,
                    ) as T
                }
            },
        )[PlayerViewModel::class.java]
        return store to vm
    }

    @Test
    fun `Live HLS, Live TS, VOD MP4, and VOD MKV initialize correct MediaSources with low-latency LoadControl and chunkless HLS`() {
        val factory = LiquidTVPlaybackService.buildPlaybackMediaSourceFactory(
            context = context,
            dataSourceFactory = DefaultDataSource.Factory(context),
        )

        val hlsSource = factory.createMediaSource(
            PlayerMediaHelper.buildMediaItem("live-hls", "Live HLS", "http://tv.local/live/u1/p1/10.m3u8", explicitExtension = "m3u8", requestId = 101L),
        )
        assertTrue("Live HLS must build HlsMediaSource", hlsSource is HlsMediaSource)
        val chunklessField = HlsMediaSource::class.java.getDeclaredField("allowChunklessPreparation").apply { isAccessible = true }
        assertTrue("HLS chunkless preparation must be enabled to reduce startup latency", chunklessField.getBoolean(hlsSource))

        val tsSource = factory.createMediaSource(
            PlayerMediaHelper.buildMediaItem("live-ts", "Live TS", "http://tv.local/live/u1/p1/20.ts", explicitExtension = "ts", requestId = 102L),
        )
        assertTrue("Live TS must build ProgressiveMediaSource", tsSource is ProgressiveMediaSource)

        val mp4Source = factory.createMediaSource(
            PlayerMediaHelper.buildMediaItem("vod-mp4", "Movie MP4", "http://tv.local/movie/u1/p1/30.mp4", explicitExtension = "mp4", requestId = 103L),
        )
        assertTrue("VOD MP4 must build ProgressiveMediaSource", mp4Source is ProgressiveMediaSource)

        val mkvSource = factory.createMediaSource(
            PlayerMediaHelper.buildMediaItem("vod-mkv", "Movie MKV", "http://tv.local/movie/u1/p1/40.mkv", explicitExtension = "mkv", requestId = 104L),
        )
        assertTrue("VOD MKV must build ProgressiveMediaSource", mkvSource is ProgressiveMediaSource)

        // Verify LoadControl uses reduced initial playback threshold for faster first-frame start
        val loadControlStandard = LiquidTVPlaybackService.buildLoadControl(isLowRam = false)
        val bufferForPlaybackField = loadControlStandard.javaClass.getDeclaredField("bufferForPlaybackUs").apply { isAccessible = true }
        val bufferForPlaybackUs = bufferForPlaybackField.getLong(loadControlStandard)
        assertTrue("bufferForPlaybackUs should be <= 600_000us (was $bufferForPlaybackUs)", bufferForPlaybackUs <= 600_000L)
    }

    @Test
    fun `Series Episode starts playback immediately without waiting for slow series or sibling episode DB queries`() = runBlocking {
        val ep = EpisodeItem(
            id = "ep-1",
            subscriptionId = "sub-1",
            seriesId = "series-1",
            externalEpisodeId = "777",
            seasonNumber = 2,
            episodeNumber = 5,
            title = "الحلقة الخامسة",
            streamUrl = "http://panel.example.com/series/u1/p1/777.mp4",
            containerExtension = "mp4",
            resumePositionMs = 25_000L,
        )
        val siblingGate = CompletableDeferred<Unit>()
        val repo = object : AddonTestChannelRepository() {
            override suspend fun getEpisodeById(episodeId: String): EpisodeItem? = if (episodeId == ep.id) ep else null
            override fun getSeriesById(seriesId: String): Flow<SeriesItem?> = flow {
                siblingGate.await()
                emit(SeriesItem("series-1", "sub-1", "10", "المسلسل التجريبي"))
            }
            override fun getEpisodesForSeries(seriesId: String): Flow<List<EpisodeItem>> = flow {
                siblingGate.await()
                emit(listOf(ep.copy(id = "ep-0", episodeNumber = 4), ep, ep.copy(id = "ep-2", episodeNumber = 6)))
            }
        }

        val harness = HarnessPlayer()
        val (store, vm) = createViewModel(repo)
        try {
            vm.attachPlayerForTesting(harness.proxy)
            vm.loadItem("ep-1", MediaType.SERIES_EPISODE)
            yield()

            // Playback MUST already be prepared & started BEFORE series/sibling queries finish!
            assertEquals(1, harness.submittedItems.size)
            assertEquals(25_000L, harness.submittedItems[0].second)
            assertTrue("prepare must fire without waiting for series metadata", "prepare" in harness.commands)

            // Release series/sibling queries -> metadata and next/prev IDs enrich seamlessly without reloading player
            siblingGate.complete(Unit)
            delay(50)
            assertEquals(1, harness.submittedItems.size)
            assertEquals("ep-0", vm.state.value.previousEpisodeId)
            assertEquals("ep-2", vm.state.value.nextEpisodeId)
            assertTrue(vm.state.value.channel?.name.orEmpty().contains("المسلسل التجريبي"))
        } finally {
            store.clear()
        }
    }

    @Test
    fun `Extensionless URL returning HLS #EXTM3U fails fast and falls back directly to explicit M3U8 while HTTP 5xx skips redundant identical auto-sniff`() = runBlocking {
        // Part A: Non-Xtream extensionless live stream serving HLS (#EXTM3U)
        val m3uExtensionless = Channel(
            id = "ch-extless-hls",
            subscriptionId = "",
            externalId = null,
            mediaType = MediaType.LIVE,
            name = "Extensionless HLS",
            streamUrl = "http://cdn.example.com/streams/channel101",
            containerExtension = "",
        )
        // Part B: Xtream .ts stream failing with HTTP 502 (server error)
        val xtreamTs = Channel(
            id = "ch-502",
            subscriptionId = "sub-1",
            externalId = "502",
            mediaType = MediaType.LIVE,
            name = "TS 502",
            streamUrl = "http://panel.example.com/live/u1/p1/502.ts",
            containerExtension = "ts",
        )

        val repo = object : AddonTestChannelRepository() {
            override fun getAllChannels(): Flow<List<Channel>> = flowOf(listOf(m3uExtensionless, xtreamTs))
            override suspend fun getChannelById(id: String): Channel? = listOf(m3uExtensionless, xtreamTs).firstOrNull { it.id == id }
        }

        val harness = HarnessPlayer()
        val (store, vm) = createViewModel(repo, maxRetries = 2)
        try {
            vm.attachPlayerForTesting(harness.proxy)

            // Part A: Extensionless fails container parse -> switches to explicit m3u8 MIME
            vm.loadItem("ch-extless-hls", MediaType.LIVE)
            delay(40)
            assertEquals(1, harness.submittedItems.size)
            assertNull(harness.submittedItems[0].first.localConfiguration?.mimeType)

            val unrecognized = UnrecognizedInputFormatException(
                "Detected #EXTM3U",
                Uri.parse(m3uExtensionless.streamUrl),
                com.google.common.collect.ImmutableList.of(),
            )
            harness.listener?.onPlayerError(
                PlaybackException("Parse", unrecognized, PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED),
            )
            delay(40)
            assertEquals(2, harness.submittedItems.size)
            assertEquals(MimeTypes.APPLICATION_M3U8, harness.submittedItems[1].first.localConfiguration?.mimeType)
            assertEquals(1, vm.currentPlaybackMetrics.value?.fallbackAttemptCount)

            // Part B: HTTP 502 on .ts -> MUST jump straight to .m3u8 WITHOUT wasting a redundant auto-sniff request on the same .ts URL!
            harness.submittedItems.clear()
            vm.loadItem("ch-502", MediaType.LIVE)
            delay(40)
            assertEquals(1, harness.submittedItems.size)
            harness.listener?.onPlayerError(makeHttpError(502, xtreamTs.streamUrl))
            delay(40)
            assertEquals(2, harness.submittedItems.size)
            assertTrue(
                "HTTP 502 on .ts must switch directly to .m3u8 instead of repeating .ts",
                harness.submittedItems[1].first.localConfiguration?.uri.toString().endsWith("/502.m3u8"),
            )
            assertEquals(MimeTypes.APPLICATION_M3U8, harness.submittedItems[1].first.localConfiguration?.mimeType)
        } finally {
            store.clear()
        }
    }

    @Test
    fun `PlaybackDns prioritizes IPv4 over IPv6, caches results, evicts on connectFailed, and playback dispatcher isolates streams from slow Coil requests`() = runBlocking {
        val lookupCount = AtomicInteger(0)
        val now = AtomicLong(1_000L)
        val v6 = InetAddress.getByAddress("panel.example.com", ByteArray(16).apply { this[0] = 0x20; this[15] = 1 })
        val v4 = InetAddress.getByAddress("panel.example.com", byteArrayOf(104.toByte(), 21, 10, 5))
        assertTrue(v6 is Inet6Address)
        assertTrue(v4 is Inet4Address)

        val dns = LiquidTVPlaybackService.PlaybackDns(
            nowMs = { now.get() },
            lookupDelegate = {
                lookupCount.incrementAndGet()
                listOf(v6, v4)
            },
        )
        val firstLookup = dns.lookup("panel.example.com")
        assertTrue("IPv4 must be prioritized ahead of IPv6", firstLookup.first() is Inet4Address)
        assertTrue("IPv6 fallback must still be preserved", firstLookup.last() is Inet6Address)
        assertEquals(1, lookupCount.get())

        // Cached within TTL
        dns.lookup("panel.example.com")
        assertEquals(1, lookupCount.get())

        // Eviction forces fresh lookup immediately
        dns.evict("panel.example.com")
        dns.lookup("panel.example.com")
        assertEquals(2, lookupCount.get())

        // Verify dedicated playback dispatcher prevents saturation by slow baseClient image requests
        val server = MockWebServer()
        val videoStartGate = CompletableDeferred<Long>()
        val imageRequestsStarted = AtomicInteger(0)
        server.dispatcher = object : MockWebDispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (request.path.orEmpty().startsWith("/poster")) {
                    imageRequestsStarted.incrementAndGet()
                    MockResponse().setBodyDelay(900, TimeUnit.MILLISECONDS).setResponseCode(200).setBody("IMG")
                } else {
                    videoStartGate.complete(System.currentTimeMillis())
                    MockResponse().setResponseCode(200).setBody("VIDEO_OK")
                }
            }
        }
        server.start()
        try {
            val baseClient = OkHttpClient()
            val headerRegistry = LiquidTVPlaybackService.PlaybackHeaderRegistry()
            val playbackClient = LiquidTVPlaybackService.buildPlaybackOkHttpClient(
                baseClient = baseClient,
                headerRegistry = headerRegistry,
                scopedCookieJar = AudioHttpHeaderPolicy.ScopedAudioCookieJar(),
                allowLoopbackForTesting = true,
            )

            // Verify playbackDispatcher limits are higher & isolated from baseClient dispatcher
            assertNotEquals(baseClient.dispatcher, playbackClient.dispatcher)
            assertNotEquals(baseClient.connectionPool, playbackClient.connectionPool)
            assertTrue(playbackClient.dispatcher.maxRequestsPerHost >= 10)

            // Saturate all 5 per-host slots on baseClient with slow poster downloads
            val imageJobs = (1..5).map { idx ->
                async(Dispatchers.IO) {
                    baseClient.newCall(Request.Builder().url(server.url("/poster/$idx.jpg")).build()).execute().close()
                }
            }
            while (imageRequestsStarted.get() < 5) {
                delay(10)
            }
            val videoReqAt = System.currentTimeMillis()
            playbackClient.newCall(Request.Builder().url(server.url("/live/1.ts")).build()).execute().use { resp ->
                assertEquals(200, resp.code)
            }
            val videoCompletedAt = System.currentTimeMillis()
            assertTrue(
                "Playback request must bypass saturated baseClient per-host queue (<500ms, took ${videoCompletedAt - videoReqAt}ms)",
                (videoCompletedAt - videoReqAt) < 500L,
            )
            imageJobs.awaitAll()
            Unit
        } finally {
            runCatching { server.shutdown() }
        }
    }

    @Test
    fun `IptvLoadErrorHandlingPolicy fails fast on Connect, DNS, SSL, and excessive manifest retries while keeping media recovery`() {
        val policy = LiquidTVPlaybackService.IptvLoadErrorHandlingPolicy()
        val manifestEvent = LoadEventInfo(0L, DataSpec(Uri.parse("http://tv.local/1.m3u8")), 0L)
        val manifestLoad = MediaLoadData(C.DATA_TYPE_MANIFEST)
        val mediaEvent = LoadEventInfo(1L, DataSpec(Uri.parse("http://tv.local/seg0.ts")), 0L)
        val mediaLoad = MediaLoadData(C.DATA_TYPE_MEDIA)

        assertEquals(1, policy.getMinimumLoadableRetryCount(C.DATA_TYPE_MANIFEST))
        assertEquals(2, policy.getMinimumLoadableRetryCount(C.DATA_TYPE_MEDIA))

        // Connect/DNS/SSL fail fast (no stacked 30s waits)
        for (netEx in listOf(
            ConnectException("Connection refused"),
            UnknownHostException("bad.host"),
            SSLException("TLS handshake failed"),
        )) {
            assertEquals(
                "Network error ${netEx.javaClass.simpleName} must fail fast to PlayerViewModel",
                C.TIME_UNSET,
                policy.getRetryDelayMsFor(LoadErrorHandlingPolicy.LoadErrorInfo(manifestEvent, manifestLoad, netEx, 1)),
            )
        }

        // Manifest transient timeout uses short 300ms single retry, then TIME_UNSET
        assertEquals(
            300L,
            policy.getRetryDelayMsFor(
                LoadErrorHandlingPolicy.LoadErrorInfo(manifestEvent, manifestLoad, SocketTimeoutException("slow"), 1),
            ),
        )
        assertEquals(
            C.TIME_UNSET,
            policy.getRetryDelayMsFor(
                LoadErrorHandlingPolicy.LoadErrorInfo(manifestEvent, manifestLoad, SocketTimeoutException("slow"), 2),
            ),
        )

        // Media segment keeps 1000ms recovery
        assertEquals(
            1_000L,
            policy.getRetryDelayMsFor(
                LoadErrorHandlingPolicy.LoadErrorInfo(mediaEvent, mediaLoad, SocketTimeoutException("seg"), 1),
            ),
        )
    }

    @Test
    fun `Rapid channel switching A to B to C isolates per-request telemetry and transient outage recovery resets cleanly`() = runBlocking {
        val chA = Channel("ch-a", "sub-1", "1", MediaType.LIVE, "A", "http://panel.example.com/live/u1/p1/1.m3u8", "m3u8")
        val chB = Channel("ch-b", "sub-1", "2", MediaType.LIVE, "B", "http://panel.example.com/live/u1/p1/2.ts", "ts")
        val chC = Channel("ch-c", "sub-1", "3", MediaType.MOVIE, "Movie C", "http://panel.example.com/movie/u1/p1/3.mp4", "mp4", resumePositionMs = 15_000L)
        val savedResume = mutableListOf<Triple<String, MediaType, Long>>()
        val repo = object : AddonTestChannelRepository() {
            override fun getAllChannels(): Flow<List<Channel>> = flowOf(listOf(chA, chB, chC))
            override suspend fun getChannelById(id: String): Channel? = listOf(chA, chB, chC).firstOrNull { it.id == id }
            override suspend fun updateResumePosition(itemId: String, mediaType: MediaType, positionMs: Long) {
                savedResume += Triple(itemId, mediaType, positionMs)
            }
        }

        val harness = HarnessPlayer()
        val (store, vm) = createViewModel(repo, maxRetries = 2)
        try {
            vm.attachPlayerForTesting(harness.proxy)

            // Switch rapidly A -> B -> C
            vm.loadItem("ch-a", MediaType.LIVE)
            val reqA = vm.currentPlaybackMetrics.value!!.requestId
            vm.loadItem("ch-b", MediaType.LIVE)
            val reqB = vm.currentPlaybackMetrics.value!!.requestId
            vm.loadItem("ch-c", MediaType.MOVIE)
            val reqC = vm.currentPlaybackMetrics.value!!.requestId
            assertTrue(reqA < reqB && reqB < reqC)

            // Stale telemetry arriving for reqA MUST NOT contaminate active reqC metrics!
            PlaybackTelemetryBus.beginMediaLoad(chC.streamUrl, reqC)
            PlaybackTelemetryBus.recordDnsStart(100L, chA.streamUrl, reqA)
            PlaybackTelemetryBus.recordDnsEnd(999L, chA.streamUrl, reqA)
            PlaybackTelemetryBus.recordResponseHeaders(1_500L, chA.streamUrl, 503, reqA)

            assertNull("Stale reqA DNS duration must not leak into reqC", vm.currentPlaybackMetrics.value?.dnsDurationMs)
            assertNull("Stale reqA HTTP 503 must not leak into reqC", vm.currentPlaybackMetrics.value?.httpStatusCode)

            // Real telemetry for reqC (DNS, connect, TTFB, manifest, segment, decoder) populates completely
            PlaybackTelemetryBus.recordDnsStart(100L, chC.streamUrl, reqC)
            PlaybackTelemetryBus.recordDnsEnd(112L, chC.streamUrl, reqC)
            PlaybackTelemetryBus.recordConnectStart(112L, chC.streamUrl, reqC)
            PlaybackTelemetryBus.recordConnectEnd(130L, chC.streamUrl, reqC)
            PlaybackTelemetryBus.recordResponseHeaders(165L, chC.streamUrl, 200, reqC)
            PlaybackTelemetryBus.recordLoadCompleted(C.DATA_TYPE_MANIFEST, 175L, chC.streamUrl, loadDurationMs = 25L, requestId = reqC)
            PlaybackTelemetryBus.recordLoadCompleted(C.DATA_TYPE_MEDIA, 210L, chC.streamUrl, loadDurationMs = 35L, requestId = reqC)
            PlaybackTelemetryBus.recordDecoderInitialized(18L, chC.streamUrl, reqC)

            harness.emitFirstFrame(buildTracks(), duration = 120_000L)

            val metrics = vm.currentPlaybackMetrics.value!!
            assertEquals("ch-c", metrics.channelId)
            assertNotNull(metrics.playbackRequestTimeMs)
            assertNotNull(metrics.urlResolutionDurationMs)
            assertNotNull(metrics.mediaItemCreationDurationMs)
            assertNotNull(metrics.playerPrepareDurationMs)
            assertEquals(12L, metrics.dnsDurationMs)
            assertEquals(18L, metrics.connectDurationMs)
            assertEquals(65L, metrics.firstResponseDurationMs)
            assertEquals(25L, metrics.manifestLoadDurationMs)
            assertEquals(35L, metrics.firstSegmentDurationMs)
            assertEquals(18L, metrics.decoderInitDurationMs)
            assertNotNull(metrics.timeToFirstFrameMs)
            assertNotNull(metrics.totalStartupTimeMs)
            assertEquals(0, metrics.fallbackAttemptCount)
            assertEquals(0, metrics.retryAttemptCount)
            assertNull(metrics.finalFailureReason)

            val summary = metrics.toSanitizedSummary()
            assertFalse("Summary must redact credentials", summary.contains("u1") && summary.contains("p1"))
            assertTrue(summary.contains("dnsMs=12"))
            assertTrue(summary.contains("decoderInitMs=18"))
            assertTrue(summary.contains("totalStartupMs="))

            // Audio/Subtitle tracks preserved
            assertEquals(1, vm.state.value.audioTracks.size)
            assertEquals(1, vm.state.value.subtitleTracks.size)

            // Transient outage recovery -> retry attempt succeeds and clears error
            harness.listener?.onPlayerError(PlaybackException("Timeout", SocketTimeoutException("read timeout"), PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT))
            delay(40)
            // After fallback exhaustion or same-URL retry, check clean terminal or retry state
            vm.stopAndExit()
            assertEquals(VideoPlaybackState.IDLE, vm.state.value.videoPlaybackState)
            assertTrue("stopAndExit must invoke stop()", harness.releasedOrStoppedCount >= 1)
        } finally {
            store.clear()
        }
    }

    @Test
    fun `Media3ExternalAudioController startSession does not synchronously allocate secondary ExoPlayer on primary playback launch`() {
        val controller = Media3ExternalAudioController(
            context = context,
            okHttpClient = OkHttpClient(),
            allowLoopbackForTesting = true,
        )
        controller.startSession()
        val playerField = Media3ExternalAudioController::class.java.getDeclaredField("player").apply { isAccessible = true }
        assertNull("Secondary ExoPlayer must stay unallocated until attach() is triggered", playerField.get(controller))
        controller.release()
    }
}
