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
import androidx.media3.exoplayer.dash.DashMediaSource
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
import com.liquidtv.app.domain.model.ExternalAudioCatalogResult
import com.liquidtv.app.domain.model.ExternalAudioChannel
import com.liquidtv.app.domain.model.MediaType
import com.liquidtv.app.domain.model.PlaylistInfo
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
import com.liquidtv.app.player.PlaybackFailureCategory
import com.liquidtv.app.player.PlaybackTelemetryBus
import com.liquidtv.app.player.PlayerMediaHelper
import com.liquidtv.app.player.PlayerViewModel
import com.liquidtv.app.player.VideoPlaybackState
import kotlinx.coroutines.CompletableDeferred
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
import kotlinx.coroutines.yield
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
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
import java.io.EOFException
import java.io.IOException
import java.lang.reflect.Proxy
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PlaybackEngineOverhaulTest {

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

    private fun makeHttpError(
        code: Int,
        headers: Map<String, List<String>> = emptyMap(),
        url: String = "http://panel.example.com/live/u1/p1/100.ts",
    ): PlaybackException {
        val dataSpec = DataSpec(Uri.parse(url))
        val cause = HttpDataSource.InvalidResponseCodeException(
            code,
            "HTTP $code",
            null,
            headers,
            dataSpec,
            ByteArray(0),
        )
        return PlaybackException("HTTP $code", cause, PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)
    }

    private class TestHarnessPlayer {
        var listener: Player.Listener? = null
        var playbackState: Int = Player.STATE_IDLE
        var isPlayingValue: Boolean = false
        var playWhenReadyValue: Boolean = false
        var currentTracksValue: Tracks = Tracks.EMPTY
        var trackSelectionParameters: TrackSelectionParameters = TrackSelectionParameters.DEFAULT_WITHOUT_CONTEXT
        var currentMediaItemValue: MediaItem? = null
        val submittedItems: MutableList<MediaItem> = java.util.Collections.synchronizedList(mutableListOf())
        val commands: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())

        val proxy: Player = Proxy.newProxyInstance(
            Player::class.java.classLoader,
            arrayOf(Player::class.java),
        ) { _, method, args ->
            if (method.name in setOf("stop", "clearMediaItems", "setMediaItem", "prepare")) {
                commands += method.name
            }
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
                    currentTracksValue = Tracks.EMPTY
                    Unit
                }
                "clearMediaItems" -> {
                    currentMediaItemValue = null
                    Unit
                }
                "setMediaItem" -> {
                    val item = args?.get(0) as MediaItem
                    currentMediaItemValue = item
                    submittedItems += item
                    currentTracksValue = Tracks.EMPTY
                    Unit
                }
                "prepare" -> {
                    playbackState = Player.STATE_BUFFERING
                    Unit
                }
                "getCurrentMediaItem" -> currentMediaItemValue
                "setPlayWhenReady" -> {
                    playWhenReadyValue = args?.get(0) as Boolean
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
                "getDuration" -> 0L
                "getCurrentPosition" -> 0L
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

        fun emitReady(
            tracks: Tracks,
            width: Int = 1920,
            height: Int = 1080,
            emitFirstFrame: Boolean = true,
        ) {
            currentTracksValue = tracks
            playbackState = Player.STATE_READY
            isPlayingValue = true
            listener?.onPlaybackStateChanged(Player.STATE_READY)
            if (playbackState == Player.STATE_READY) {
                listener?.onTracksChanged(tracks)
            }
            if (playbackState == Player.STATE_READY && width > 0 && height > 0) {
                listener?.onVideoSizeChanged(VideoSize(width, height))
            }
            if (playbackState == Player.STATE_READY && emitFirstFrame) {
                listener?.onRenderedFirstFrame()
            }
        }
    }

    private fun buildVideoTracks(
        hasVideo: Boolean = true,
        videoSupported: Boolean = true,
        videoSelected: Boolean = true,
    ): Tracks {
        val groups = mutableListOf<Tracks.Group>()
        if (hasVideo) {
            val vf = Format.Builder()
                .setId("v1")
                .setSampleMimeType(MimeTypes.VIDEO_H264)
                .setWidth(1920)
                .setHeight(1080)
                .build()
            groups += Tracks.Group(
                TrackGroup("video", vf),
                false,
                intArrayOf(if (videoSupported) C.FORMAT_HANDLED else C.FORMAT_EXCEEDS_CAPABILITIES),
                booleanArrayOf(videoSelected),
            )
        }
        val af = Format.Builder()
            .setId("a1")
            .setSampleMimeType(MimeTypes.AUDIO_AAC)
            .setChannelCount(2)
            .build()
        groups += Tracks.Group(
            TrackGroup("audio", af),
            false,
            intArrayOf(C.FORMAT_HANDLED),
            booleanArrayOf(true),
        )
        return Tracks(groups)
    }

    private fun createViewModel(
        channelRepo: ChannelRepository,
        subRepo: SubscriptionRepository? = null,
        maxRetries: Int = 3,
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
            override suspend fun getDecryptedXtreamPassword(subscriptionId: String) = "secretPass99"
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
    fun `HTTP and IO failure classification is consistent across 401 403 404 410 429 5xx DNS timeout and manifest errors`() {
        val c401 = PlayerMediaHelper.classifyPlaybackFailure(makeHttpError(401))
        assertEquals(PlaybackFailureCategory.HTTP_401_UNAUTHORIZED, c401.category)
        assertTrue(c401.isPermanent)
        assertFalse(c401.canRetrySameUrl)
        assertFalse(c401.shouldTryAlternateCandidate)
        assertFalse(PlayerMediaHelper.shouldTryAlternateCandidate(makeHttpError(401)))

        val c403 = PlayerMediaHelper.classifyPlaybackFailure(makeHttpError(403))
        assertEquals(PlaybackFailureCategory.HTTP_403_FORBIDDEN, c403.category)
        assertTrue(c403.isPermanent)
        assertFalse(c403.canRetrySameUrl)
        assertFalse(c403.shouldTryAlternateCandidate)
        assertTrue(c403.allowUserAgentFallback)

        for (code in listOf(404, 410, 451)) {
            val err = makeHttpError(code)
            val cls = PlayerMediaHelper.classifyPlaybackFailure(err)
            assertTrue("HTTP $code must be permanent", cls.isPermanent)
            assertFalse("HTTP $code must not retry same URL", cls.canRetrySameUrl)
            assertFalse("HTTP $code must not try alternate candidates", cls.shouldTryAlternateCandidate)
            assertFalse(PlayerMediaHelper.shouldTryAlternateCandidate(err))
        }

        // HTTP 429 with numeric Retry-After and HTTP-date Retry-After
        val err429Num = makeHttpError(429, headers = mapOf("Retry-After" to listOf("7")))
        val c429Num = PlayerMediaHelper.classifyPlaybackFailure(err429Num)
        assertEquals(PlaybackFailureCategory.HTTP_429_RATE_LIMITED, c429Num.category)
        assertFalse(c429Num.isPermanent)
        assertTrue(c429Num.canRetrySameUrl)
        assertFalse(c429Num.shouldTryAlternateCandidate)
        assertEquals(7_000L, c429Num.retryAfterMs)
        assertEquals(7_000L, PlayerMediaHelper.effectiveRetryDelayMs(1, c429Num))

        // Clamp extreme Retry-After cleanly to 30_000L
        val err429Huge = makeHttpError(429, headers = mapOf("Retry-After" to listOf("600")))
        assertEquals(30_000L, PlayerMediaHelper.classifyPlaybackFailure(err429Huge).retryAfterMs)

        // 5xx transient
        val c503 = PlayerMediaHelper.classifyPlaybackFailure(makeHttpError(503))
        assertEquals(PlaybackFailureCategory.HTTP_5XX_SERVER, c503.category)
        assertFalse(c503.isPermanent)
        assertTrue(c503.canRetrySameUrl)
        assertTrue(c503.shouldTryAlternateCandidate)

        // Timeout
        val cTimeout = PlayerMediaHelper.classifyPlaybackFailure(
            PlaybackException("timeout", SocketTimeoutException("timed out"), PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT),
        )
        assertEquals(PlaybackFailureCategory.TIMEOUT, cTimeout.category)
        assertFalse(cTimeout.isPermanent)
        assertTrue(cTimeout.canRetrySameUrl)

        // DNS disables same-host alternate thrashing
        val cDns = PlayerMediaHelper.classifyPlaybackFailure(
            PlaybackException("dns", IOException(UnknownHostException("bad.host")), PlaybackException.ERROR_CODE_IO_UNSPECIFIED),
        )
        assertEquals(PlaybackFailureCategory.DNS_FAILURE, cDns.category)
        assertFalse(cDns.sameHostAlternatesViable)

        // Connection reset / EOF
        val cConn = PlayerMediaHelper.classifyPlaybackFailure(
            PlaybackException("eof", ConnectException("refused"), PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED),
        )
        assertEquals(PlaybackFailureCategory.CONNECTION_FAILED, cConn.category)
        assertTrue(cConn.canRetrySameUrl)

        val cEof = PlayerMediaHelper.classifyPlaybackFailure(
            PlaybackException("eof", EOFException("unexpected eof"), PlaybackException.ERROR_CODE_IO_UNSPECIFIED),
        )
        assertEquals(PlaybackFailureCategory.CONNECTION_FAILED, cEof.category)

        // Invalid manifest / UnrecognizedInputFormat
        val cManifest = PlayerMediaHelper.classifyPlaybackFailure(
            PlaybackException(
                "bad manifest",
                UnrecognizedInputFormatException("invalid", Uri.parse("http://x/1"), com.google.common.collect.ImmutableList.of()),
                PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
            ),
        )
        assertEquals(PlaybackFailureCategory.INVALID_MANIFEST_OR_CONTAINER, cManifest.category)
        assertTrue(cManifest.isPermanent)
        assertFalse(cManifest.canRetrySameUrl)
        assertTrue(cManifest.shouldTryAlternateCandidate)

        // Decoder failure
        val cDec = PlayerMediaHelper.classifyPlaybackFailure(
            PlaybackException("dec", null, PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED),
        )
        assertEquals(PlaybackFailureCategory.DECODER_UNSUPPORTED, cDec.category)
        assertTrue(cDec.isPermanent)
        assertFalse(cDec.shouldTryAlternateCandidate)
    }

    @Test
    fun `detectMimeType ignores query params and fragments and MediaSource Factory exposes complete supportedTypes`() {
        // Query parameters containing ".m3u8" or ".mpd" must NEVER poison MIME detection
        assertNull(PlayerMediaHelper.detectMimeType("http://tv.local/live/u1/p1/123?next=foo.m3u8&backup=bar.mpd"))
        assertEquals(MimeTypes.VIDEO_MP2T, PlayerMediaHelper.detectMimeType("http://tv.local/live/u1/p1/123.ts?redirect=other.m3u8#live"))
        assertEquals(MimeTypes.APPLICATION_M3U8, PlayerMediaHelper.detectMimeType("https://cdn.example/live/master.m3u8?token=xyz"))
        assertEquals(MimeTypes.APPLICATION_M3U8, PlayerMediaHelper.detectMimeType("http://tv.local/live/u1/p1/123", explicitExtension = "m3u8"))
        assertEquals(MimeTypes.APPLICATION_MPD, PlayerMediaHelper.detectMimeType("https://cdn.example/dash/manifest.mpd?id=1"))

        val factory = LiquidTVPlaybackService.buildPlaybackMediaSourceFactory(
            context = context,
            dataSourceFactory = DefaultDataSource.Factory(context),
        )
        val supported = factory.supportedTypes.toSet()
        assertTrue("Factory contract must advertise HLS", C.CONTENT_TYPE_HLS in supported)
        assertTrue("Factory contract must advertise OTHER", C.CONTENT_TYPE_OTHER in supported)
        assertTrue("Factory contract must advertise DASH", C.CONTENT_TYPE_DASH in supported)

        // Extensionless stream with malicious query param `.m3u8` MUST NOT misroute into HlsMediaSource
        val autoSniffTsSource = factory.createMediaSource(
            MediaItem.Builder().setUri(Uri.parse("http://tv.local/live/u1/p1/123?token=foo.m3u8")).build(),
        )
        assertTrue(autoSniffTsSource is ProgressiveMediaSource)

        val hlsWithHint = factory.createMediaSource(
            MediaItem.Builder().setUri(Uri.parse("http://tv.local/live/u1/p1/123")).setMimeType(MimeTypes.APPLICATION_M3U8).build(),
        )
        assertTrue(hlsWithHint is HlsMediaSource)

        val dash = factory.createMediaSource(
            MediaItem.Builder().setUri(Uri.parse("http://tv.local/manifest.mpd")).build(),
        )
        assertTrue(dash is DashMediaSource)
    }

    @Test
    fun `IptvLoadErrorHandlingPolicy fails fast on 401 403 404 406 and respects 429 Retry-After`() {
        val policy = LiquidTVPlaybackService.IptvLoadErrorHandlingPolicy()
        val dummyLoadEvent = LoadEventInfo(0L, DataSpec(Uri.parse("http://tv.local/1.ts")), System.currentTimeMillis())
        val dummyMediaLoad = MediaLoadData(C.DATA_TYPE_MEDIA)

        for (code in listOf(401, 403, 404, 406, 410, 415, 451)) {
            val httpEx = HttpDataSource.InvalidResponseCodeException(
                code, "Err", null, emptyMap(), DataSpec(Uri.parse("http://tv.local/1.ts")), ByteArray(0),
            )
            val delayMs = policy.getRetryDelayMsFor(
                LoadErrorHandlingPolicy.LoadErrorInfo(dummyLoadEvent, dummyMediaLoad, httpEx, 1),
            )
            assertEquals("HTTP $code must fail fast inside Media3", C.TIME_UNSET, delayMs)
        }

        val http429 = HttpDataSource.InvalidResponseCodeException(
            429, "Too Many", null, mapOf("Retry-After" to listOf("4")), DataSpec(Uri.parse("http://tv.local/1.ts")), ByteArray(0),
        )
        val retryAfterMs = policy.getRetryDelayMsFor(
            LoadErrorHandlingPolicy.LoadErrorInfo(dummyLoadEvent, dummyMediaLoad, http429, 1),
        )
        assertEquals(4_000L, retryAfterMs)

        val timeoutDelay = policy.getRetryDelayMsFor(
            LoadErrorHandlingPolicy.LoadErrorInfo(dummyLoadEvent, dummyMediaLoad, SocketTimeoutException("read timeout"), 1),
        )
        assertEquals(1_000L, timeoutDelay)
        assertEquals(2, policy.getMinimumLoadableRetryCount(C.DATA_TYPE_MEDIA))
    }

    @Test
    fun `HTTP 401 and 404 stop immediately with zero candidate thrashing and HTTP 403 does at most single UA fallback`() = runBlocking {
        val ch401 = Channel("ch-401", "sub-1", "10", MediaType.LIVE, "Auth Fail", "http://panel.example.com/live/u1/p1/10.ts", containerExtension = "ts")
        val ch404 = Channel("ch-404", "sub-1", "11", MediaType.LIVE, "Missing", "http://panel.example.com/live/u1/p1/11.m3u8", containerExtension = "m3u8")
        val ch403 = Channel("ch-403", "sub-1", "12", MediaType.LIVE, "Blocked UA", "http://panel.example.com/live/u1/p1/12.ts", containerExtension = "ts")

        val repo = object : AddonTestChannelRepository() {
            override fun getAllChannels(): Flow<List<Channel>> = flowOf(listOf(ch401, ch404, ch403))
            override suspend fun getChannelById(id: String): Channel? = listOf(ch401, ch404, ch403).firstOrNull { it.id == id }
        }

        val harness = TestHarnessPlayer()
        val (store, vm) = createViewModel(repo, maxRetries = 3)
        try {
            vm.attachPlayerForTesting(harness.proxy)

            // 1. HTTP 401 -> zero alternate rotation, zero retries
            vm.loadItem("ch-401", MediaType.LIVE)
            delay(40)
            assertEquals(1, harness.submittedItems.size)
            harness.listener?.onPlayerError(makeHttpError(401))
            delay(40)
            assertEquals("HTTP 401 must NOT try alternate URLs or retry", 1, harness.submittedItems.size)
            assertTrue(vm.state.value.isError)

            // 2. HTTP 404 -> zero alternate rotation, zero retries
            harness.submittedItems.clear()
            vm.loadItem("ch-404", MediaType.LIVE)
            delay(40)
            assertEquals(1, harness.submittedItems.size)
            harness.listener?.onPlayerError(makeHttpError(404))
            delay(40)
            assertEquals("HTTP 404 must NOT cycle through formats", 1, harness.submittedItems.size)
            assertTrue(vm.state.value.isError)

            // 3. HTTP 403 without custom UA -> single bounded UA fallback, then fails permanently without cycling formats
            harness.submittedItems.clear()
            vm.loadItem("ch-403", MediaType.LIVE)
            delay(40)
            assertEquals(1, harness.submittedItems.size)
            harness.listener?.onPlayerError(makeHttpError(403))
            delay(40)
            assertEquals("HTTP 403 should try exactly 1 UA fallback candidate", 2, harness.submittedItems.size)
            val secondHeaders = PlayerMediaHelper.extractHeaders(harness.submittedItems[1])
            assertTrue(secondHeaders["User-Agent"].orEmpty().contains("VLC"))

            // Failing the UA fallback with 403 must stop immediately (no format loop)
            harness.listener?.onPlayerError(makeHttpError(403))
            delay(40)
            assertEquals(2, harness.submittedItems.size)
            assertTrue(vm.state.value.isError)
        } finally {
            store.clear()
        }
    }

    @Test
    fun `concurrency lock prevents double error prepare, isolates stale channel A events, and cleans up on stopAndExit`() = runBlocking {
        val chA = Channel("ch-a", "sub-1", "1", MediaType.LIVE, "Channel A", "http://panel.example.com/live/u1/p1/1.ts", containerExtension = "ts")
        val chB = Channel("ch-b", "sub-1", "2", MediaType.LIVE, "Channel B", "http://panel.example.com/live/u1/p1/2.m3u8", containerExtension = "m3u8")
        val repo = object : AddonTestChannelRepository() {
            override fun getAllChannels(): Flow<List<Channel>> = flowOf(listOf(chA, chB))
            override suspend fun getChannelById(id: String): Channel? = listOf(chA, chB).firstOrNull { it.id == id }
        }

        val errorResolutionStarted = CompletableDeferred<Unit>()
        val errorResolutionGate = CompletableDeferred<Unit>()
        val slowSubRepo = object : SubscriptionRepository {
            val sub = Subscription(id = "sub-1", name = "Main", serverUrl = "http://panel.example.com", username = "u1")
            override val allSubscriptions: Flow<List<Subscription>> = flowOf(listOf(sub))
            override val activeSubscription: Flow<Subscription?> = flowOf(sub)
            override val syncInfo: Flow<PlaylistInfo> = flowOf(PlaylistInfo())
            override suspend fun getActiveSubscriptionOnce() = sub
            override suspend fun getSubscriptionById(id: String): Subscription {
                errorResolutionStarted.complete(Unit)
                errorResolutionGate.await()
                return sub
            }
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
            override suspend fun getDecryptedXtreamPassword(subscriptionId: String) = "secretPass99"
        }

        val harness = TestHarnessPlayer()
        val (store, vm) = createViewModel(repo, subRepo = slowSubRepo, maxRetries = 3)
        try {
            vm.attachPlayerForTesting(harness.proxy)

            // Duplicate onPlayerError for same attempt must NOT fire parallel prepare()
            vm.loadItem("ch-a", MediaType.LIVE)
            yield()
            assertEquals(1, harness.submittedItems.size)
            val err406 = makeHttpError(406)
            harness.listener?.onPlayerError(err406)
            errorResolutionStarted.await()
            harness.listener?.onPlayerError(err406) // duplicate event while candidate resolution in flight
            errorResolutionGate.complete(Unit)
            yield()
            assertEquals("Duplicate error for same attempt must advance once", 2, harness.submittedItems.size)

            // Switch to Channel B -> late callback referencing Channel A MediaItem MUST be ignored
            vm.loadItem("ch-b", MediaType.LIVE)
            yield()
            assertEquals(3, harness.submittedItems.size)
            assertEquals("ch-b", vm.state.value.channel?.id)
            assertFalse(vm.state.value.isError)

            // Simulate late error while Player still momentarily holds ch-a MediaItem
            harness.currentMediaItemValue = MediaItem.Builder().setMediaId("ch-a").setUri(chA.streamUrl).build()
            harness.listener?.onPlayerError(makeHttpError(401))
            delay(40)
            assertFalse("Stale Channel A error must NOT corrupt Channel B state", vm.state.value.isError)
            assertEquals(3, harness.submittedItems.size)

            // Restore ch-b and render first frame -> telemetry captures full timings
            harness.currentMediaItemValue = harness.submittedItems.last()
            harness.emitReady(buildVideoTracks(), width = 1280, height = 720, emitFirstFrame = true)
            val metrics = vm.currentPlaybackMetrics.value
            assertNotNull(metrics)
            assertEquals("ch-b", metrics?.channelId)
            assertEquals(CandidateKind.PRIMARY_STORED, metrics?.candidateKind)
            assertEquals("HlsMediaSource", metrics?.mediaSourceType)
            assertEquals(VideoPlaybackState.RENDERING_FIRST_FRAME, metrics?.videoState)
            assertEquals("first_frame_rendered", metrics?.finalOutcomeReason)
            assertNotNull(metrics?.timeToStateReadyMs)
            assertNotNull(metrics?.timeToFirstFrameMs)

            // stopAndExit invalidates session and rejects subsequent callbacks
            vm.stopAndExit()
            harness.listener?.onPlayerError(makeHttpError(500))
            delay(40)
            assertFalse(vm.state.value.isError)
            assertEquals(VideoPlaybackState.IDLE, vm.state.value.videoPlaybackState)
        } finally {
            store.clear()
        }
    }

    @Test
    fun `header registry isolates channels, strips Authorization and Cookie on cross-origin redirects, and records OkHttp telemetry securely`() {
        val originServer = MockWebServer()
        val cdnServer = MockWebServer()
        originServer.start()
        cdnServer.start()
        try {
            cdnServer.enqueue(MockResponse().setResponseCode(200).setBody("#EXTM3U\n#EXTINF:4,\nseg0.ts\n"))
            cdnServer.enqueue(MockResponse().setResponseCode(200).setBody("TSDATA"))
            originServer.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", cdnServer.url("/hls/master.m3u8").toString())
                    .setHeader("Set-Cookie", "origin_cookie=secretCookie; Path=/"),
            )

            val scopedCookieJar = AudioHttpHeaderPolicy.ScopedAudioCookieJar()
            val registry = LiquidTVPlaybackService.PlaybackHeaderRegistry(scopedCookieJar)

            val channelAUrl = originServer.url("/live/uSecret/pSecret/100.m3u8?token=tokSecret").toString()
            val channelBUrl = "http://other-channel.example.com/live/200.ts"

            val itemA = PlayerMediaHelper.buildMediaItem(
                mediaId = "ch-a",
                title = "Channel A",
                streamUrl = channelAUrl,
                headers = mapOf(
                    "Authorization" to "Bearer topSecretJwt",
                    "Cookie" to "session=abcSecret",
                    "User-Agent" to "SonixTV/1.2",
                    "user-agent" to "DuplicateIgnored/0.9",
                    "Referer" to "https://portal.example.com/",
                ),
            )

            registry.registerMediaItems(listOf(itemA), clearPrevious = true)

            val client = LiquidTVPlaybackService.buildPlaybackOkHttpClient(
                baseClient = OkHttpClient(),
                headerRegistry = registry,
                scopedCookieJar = scopedCookieJar,
                allowLoopbackForTesting = true,
            )

            // 1. Perform request to origin which redirects cross-origin to cdnServer
            PlaybackTelemetryBus.beginMediaLoad(channelAUrl)
            client.newCall(Request.Builder().url(channelAUrl).build()).execute().use { resp ->
                assertEquals(200, resp.code)
            }

            val originReq = originServer.takeRequest()
            assertEquals("Bearer topSecretJwt", originReq.getHeader("Authorization"))
            assertTrue(originReq.getHeader("Cookie").orEmpty().contains("session=abcSecret"))

            // Cross-origin redirect target MUST receive User-Agent & Referer but ZERO Authorization/Cookie
            val cdnManifestReq = cdnServer.takeRequest()
            assertNull("Authorization must be stripped on cross-origin redirect", cdnManifestReq.getHeader("Authorization"))
            assertNull("Cookie must be stripped on cross-origin redirect", cdnManifestReq.getHeader("Cookie"))
            assertNotNull(cdnManifestReq.getHeader("User-Agent"))
            assertEquals("https://portal.example.com/", cdnManifestReq.getHeader("Referer"))

            // Subsequent HLS segment request on cdnServer resolves via ResolvingDataSource cleanly without secrets
            val segmentHeaders = registry.resolveHeadersForRequest(
                Uri.parse(cdnServer.url("/hls/seg0.ts").toString()),
                emptyMap(),
            )
            assertFalse(segmentHeaders.keys.any { it.equals("Authorization", ignoreCase = true) })
            assertFalse(segmentHeaders.keys.any { it.equals("Cookie", ignoreCase = true) })
            assertEquals("https://portal.example.com/", segmentHeaders["Referer"])

            // Unrelated external subtitle host gets ZERO headers
            assertTrue(
                registry.resolveHeadersForRequest(Uri.parse("https://subs.opensubtitles.org/1.srt"), emptyMap()).isEmpty(),
            )

            // OkHttp telemetry captured connect duration and response headers TTFB cleanly
            val telemetry = PlaybackTelemetryBus.peekLatest()
            assertNotNull(telemetry)
            assertNotNull(telemetry?.connectStartMs)
            assertNotNull(telemetry?.connectDurationMs)
            assertNotNull(telemetry?.responseHeadersMs)
            assertEquals(200, telemetry?.httpStatusCode)
            assertFalse(telemetry?.sanitizedUrl.orEmpty().contains("tokSecret"))

            // Switching to Channel B clears ALL previous headers/cookies
            val itemB = PlayerMediaHelper.buildMediaItem("ch-b", "Channel B", channelBUrl)
            registry.registerMediaItems(listOf(itemB), clearPrevious = true)
            assertTrue(registry.resolveHeadersForRequest(Uri.parse(channelAUrl), emptyMap()).isEmpty())
            assertTrue(registry.resolveHeadersForRequest(Uri.parse(cdnServer.url("/hls/seg0.ts").toString()), emptyMap()).isEmpty())
        } finally {
            runCatching { originServer.shutdown() }
            runCatching { cdnServer.shutdown() }
        }
    }

    @Test
    fun `LogSanitizer redacts secrets across URLs headers messages and PlaybackSessionMetrics summary`() {
        val rawUrl = "http://panel.example.com:8080/live/aliceUser/superSecretPass/445.m3u8?token=t123&sid=s999&api_key=k888"
        val cleanUrl = LogSanitizer.sanitizeUrl(rawUrl)
        assertFalse(cleanUrl.contains("aliceUser"))
        assertFalse(cleanUrl.contains("superSecretPass"))
        assertFalse(cleanUrl.contains("t123"))
        assertFalse(cleanUrl.contains("s999"))
        assertFalse(cleanUrl.contains("k888"))

        val cleanHeaders = LogSanitizer.sanitizeHeaderMap(
            mapOf(
                "Authorization" to "Bearer verySecretToken",
                "Cookie" to "session=verySecretCookie",
                "User-Agent" to "SonixTV/1.2",
            ),
        )
        assertEquals("***", cleanHeaders["Authorization"])
        assertEquals("***", cleanHeaders["Cookie"])
        assertEquals("SonixTV/1.2", cleanHeaders["User-Agent"])

        val cleanMsg = LogSanitizer.sanitizeMessage(
            "Failed $rawUrl Authorization: Bearer secretHeaderVal\nCookie: secretCookieVal",
        )
        assertFalse(cleanMsg.contains("secretHeaderVal"))
        assertFalse(cleanMsg.contains("secretCookieVal"))
        assertFalse(cleanMsg.contains("superSecretPass"))
    }

    @Test
    fun `video playback states distinguish audio-only, unsupported, unselected, awaiting-first-frame, rendering, and decoder error`() = runBlocking {
        val ch = Channel("ch-v", "sub-1", "50", MediaType.LIVE, "Video Test", "http://panel.example.com/live/u1/p1/50.m3u8", containerExtension = "m3u8")
        val repo = object : AddonTestChannelRepository() {
            override fun getAllChannels(): Flow<List<Channel>> = flowOf(listOf(ch))
            override suspend fun getChannelById(id: String): Channel? = if (id == ch.id) ch else null
        }

        val harness = TestHarnessPlayer()
        val (store, vm) = createViewModel(repo, maxRetries = 0)
        try {
            vm.attachPlayerForTesting(harness.proxy)
            vm.loadItem(ch.id, MediaType.LIVE)
            delay(40)

            // Audio-only radio stream
            harness.emitReady(buildVideoTracks(hasVideo = false), width = 0, height = 0, emitFirstFrame = false)
            assertEquals(VideoPlaybackState.NO_VIDEO_TRACKS, vm.state.value.videoPlaybackState)
            assertFalse(vm.state.value.isBuffering)

            // Supported + selected video track, before first frame
            harness.emitReady(buildVideoTracks(hasVideo = true, videoSupported = true, videoSelected = true), emitFirstFrame = false)
            assertEquals(VideoPlaybackState.SELECTED_AWAITING_FIRST_FRAME, vm.state.value.videoPlaybackState)
            assertFalse(vm.state.value.hasRenderedFirstFrame)

            // First frame rendered
            harness.listener?.onRenderedFirstFrame()
            assertEquals(VideoPlaybackState.RENDERING_FIRST_FRAME, vm.state.value.videoPlaybackState)
            assertTrue(vm.state.value.hasRenderedFirstFrame)

            // Verify PlayerMediaHelper.resolveVideoPlaybackState distinguishes UNSUPPORTED vs UNSELECTED
            val unsupportedSummary = PlayerMediaHelper.inspectVideoTracks(
                buildVideoTracks(hasVideo = true, videoSupported = false, videoSelected = false),
            )
            assertEquals(
                VideoPlaybackState.UNSUPPORTED_VIDEO_TRACK,
                PlayerMediaHelper.resolveVideoPlaybackState(Player.STATE_READY, unsupportedSummary, hasRenderedFirstFrame = false),
            )
            val unselectedSummary = PlayerMediaHelper.inspectVideoTracks(
                buildVideoTracks(hasVideo = true, videoSupported = true, videoSelected = false),
            )
            assertEquals(
                VideoPlaybackState.UNSELECTED_VIDEO_TRACK,
                PlayerMediaHelper.resolveVideoPlaybackState(Player.STATE_READY, unselectedSummary, hasRenderedFirstFrame = false),
            )

            // Unselected supported video track on active channel triggers alternate candidate once
            val prevCount = harness.submittedItems.size
            harness.emitReady(buildVideoTracks(hasVideo = true, videoSupported = true, videoSelected = false), emitFirstFrame = false)
            delay(40)
            assertTrue("Should advance to alternate candidate once", harness.submittedItems.size > prevCount)
            assertNotEquals(CandidateKind.PRIMARY_STORED, vm.currentPlaybackMetrics.value?.candidateKind)

            // Decoder error maps cleanly to DECODER_ERROR
            harness.listener?.onPlayerError(
                PlaybackException("decoder unsupported", null, PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED),
            )
            delay(40)
            assertTrue(vm.state.value.isError)
            assertEquals(VideoPlaybackState.DECODER_ERROR, vm.state.value.videoPlaybackState)
        } finally {
            store.clear()
        }
    }
}
