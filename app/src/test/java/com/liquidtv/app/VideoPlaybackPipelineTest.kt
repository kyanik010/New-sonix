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
import androidx.media3.datasource.HttpDataSource
import androidx.test.core.app.ApplicationProvider
import com.liquidtv.app.data.addons.AddonContentRepository
import com.liquidtv.app.data.audio.AudioHttpHeaderPolicy
import com.liquidtv.app.data.audio.ExternalAudioCatalogRepository
import com.liquidtv.app.data.remote.StremioAddonClient
import com.liquidtv.app.data.remote.StremioStreamItem
import com.liquidtv.app.domain.model.AddonSource
import com.liquidtv.app.domain.model.Channel
import com.liquidtv.app.domain.model.DefaultAddonsRegistry
import com.liquidtv.app.domain.model.ExternalAudioCatalogResult
import com.liquidtv.app.domain.model.ExternalAudioChannel
import com.liquidtv.app.domain.model.MediaType
import com.liquidtv.app.domain.model.PlaylistInfo
import com.liquidtv.app.domain.model.StremioAddon
import com.liquidtv.app.domain.model.StremioCatalogDescriptor
import com.liquidtv.app.domain.model.Subscription
import com.liquidtv.app.domain.model.SubscriptionOrigin
import com.liquidtv.app.domain.model.UserPreferences
import com.liquidtv.app.domain.repository.SubscriptionRepository
import com.liquidtv.app.domain.repository.UserPreferencesRepository
import com.liquidtv.app.player.ExternalAudioController
import com.liquidtv.app.player.ExternalAudioEngineState
import com.liquidtv.app.player.LiquidTVPlaybackService
import com.liquidtv.app.player.PlaybackFailureCategory
import com.liquidtv.app.player.PlayerMediaHelper
import com.liquidtv.app.player.PlayerViewModel
import com.liquidtv.app.player.VideoHttpHeaderPolicy
import com.liquidtv.app.player.VideoPlaybackState
import com.liquidtv.app.ui.screens.addons.AddonsUiState
import java.lang.reflect.Proxy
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
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VideoPlaybackPipelineTest {

    private lateinit var context: Context
    private val server = MockWebServer()
    private val testDispatcher = UnconfinedTestDispatcher()
    private val isolatedDefaults = DefaultAddonsRegistry.defaultAddons.map {
        if (it.id == DefaultAddonsRegistry.SONIX_ADDONS_ID) it.copy(enabled = false) else it
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        context = ApplicationProvider.getApplicationContext()
        server.start()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
        Dispatchers.resetMain()
    }

    private fun makeHttpError(code: Int, url: String): PlaybackException {
        val cause = HttpDataSource.InvalidResponseCodeException(
            code,
            "HTTP $code",
            null,
            emptyMap(),
            DataSpec(Uri.parse(url)),
            ByteArray(0),
        )
        return PlaybackException("HTTP $code", cause, PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)
    }

    private fun buildTracks(
        hasVideo: Boolean,
        videoSupported: Boolean = true,
        videoSelected: Boolean = true,
    ): Tracks {
        val groups = mutableListOf<Tracks.Group>()
        if (hasVideo) {
            val vf = Format.Builder()
                .setId("v1")
                .setSampleMimeType(MimeTypes.VIDEO_H264)
                .setWidth(1280)
                .setHeight(720)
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

    private class HarnessPlayer {
        var listener: Player.Listener? = null
        var playbackState: Int = Player.STATE_IDLE
        var isPlayingValue: Boolean = false
        var playWhenReadyValue: Boolean = false
        var currentTracksValue: Tracks = Tracks.EMPTY
        var trackSelectionParameters: TrackSelectionParameters = TrackSelectionParameters.DEFAULT_WITHOUT_CONTEXT
        var currentMediaItemValue: MediaItem? = null
        val submittedItems: MutableList<MediaItem> = java.util.Collections.synchronizedList(mutableListOf())

        val proxy: Player = Proxy.newProxyInstance(
            Player::class.java.classLoader,
            arrayOf(Player::class.java),
        ) { _, method, args ->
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

        fun emitReady(tracks: Tracks, emitFirstFrame: Boolean = false) {
            currentTracksValue = tracks
            playbackState = Player.STATE_READY
            isPlayingValue = true
            listener?.onPlaybackStateChanged(Player.STATE_READY)
            if (playbackState == Player.STATE_READY) {
                listener?.onTracksChanged(tracks)
            }
            if (playbackState == Player.STATE_READY && emitFirstFrame) {
                listener?.onVideoSizeChanged(VideoSize(1280, 720))
                listener?.onRenderedFirstFrame()
            }
        }
    }

    private fun createViewModel(
        channelRepo: AddonTestChannelRepository,
        maxRetries: Int = 0,
    ): Pair<ViewModelStore, PlayerViewModel> {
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
        val subRepo = object : SubscriptionRepository {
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
            override suspend fun activateSubscription(subscriptionId: String) = Result.success(Unit)
            override suspend fun syncSubscription(subscriptionId: String) = Result.success(Unit)
            override suspend fun syncActiveSubscription() = Result.success(Unit)
            override suspend fun syncActiveEpg() = Result.success(Unit)
            override suspend fun deleteSubscription(subscriptionId: String) = Result.success(Unit)
            override suspend fun getDecryptedXtreamPassword(subscriptionId: String): String? = null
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
                        addonPreferencesRepository = InMemoryAddonPreferencesRepository(isolatedDefaults),
                        stremioAddonClient = StremioAddonClient(OkHttpClient(), context),
                        subscriptionRepository = subRepo,
                        externalAudioCatalogRepository = fakeCatalog,
                        externalAudioController = fakeAudioCtrl,
                        context = context,
                    ) as T
                }
            },
        )[PlayerViewModel::class.java]
        return store to vm
    }

    private fun createContentRepo(addons: List<StremioAddon>): AddonContentRepository {
        val prefs = InMemoryAddonPreferencesRepository(isolatedDefaults + addons)
        val client = StremioAddonClient(OkHttpClient(), context)
        return AddonContentRepository(prefs, client)
    }

    private fun placeholderAddonChannel(
        id: String = "addon-ch-1",
        addonId: String = "com.test.tv",
        itemId: String = "tv_101",
        itemType: String = "tv",
        name: String = "Test Live TV",
    ) = Channel(
        id = id,
        subscriptionId = AddonContentRepository.ADDON_SOURCE_SUBSCRIPTION_ID,
        externalId = itemId,
        mediaType = MediaType.LIVE,
        name = name,
        streamUrl = AddonContentRepository.buildAddonStreamPlaceholder(itemType, addonId, itemId),
        addonId = addonId,
        addonItemId = itemId,
        addonItemType = itemType,
    )

    // ------------------------------------------------------------------
    // 1. Metadata, Headers & Audio-Only Detection
    // ------------------------------------------------------------------

    @Test
    fun `fetchAddonContentStreams extracts description isLive filename mimeType headers and audioOnly flag`() = runBlocking {
        val baseUrl = server.url("/").toString().trimEnd('/')
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (request.path?.startsWith("/stream/tv/") == true) {
                    MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "streams": [
                            {
                              "name": "SONIX | NoFreeze Audio",
                              "title": "AL SHARQIYA",
                              "description": "Audio only relay",
                              "url": "$baseUrl/live/audio/nofreeze/manifest.m3u8?id=1",
                              "behaviorHints": {
                                "isLive": true,
                                "notWebReady": true,
                                "filename": "channel.m3u8",
                                "proxyHeaders": {
                                  "request": {
                                    "user-agent": "Mozilla/5.0 Chrome/116",
                                    "referer": "https://vavoo.to/"
                                  }
                                }
                              }
                            },
                            {
                              "name": "HD Video",
                              "title": "AL SHARQIYA 1080p",
                              "url": "$baseUrl/live/video/stream",
                              "mimeType": "application/vnd.apple.mpegurl; charset=utf-8",
                              "behaviorHints": {
                                "isLive": true,
                                "proxyHeaders": {
                                  "request": {
                                    "User-Agent": "SonixVideo/2.0"
                                  }
                                }
                              }
                            }
                          ]
                        }
                        """.trimIndent(),
                    )
                } else {
                    MockResponse().setResponseCode(404)
                }
            }
        }

        val addon = StremioAddon(
            id = "org.test.vavoo",
            name = "Test Vavoo",
            url = "$baseUrl/manifest.json",
            types = listOf("tv"),
            resources = listOf("stream"),
            source = AddonSource.CUSTOM,
        )
        val client = StremioAddonClient(OkHttpClient(), context)
        val streams = client.fetchAddonContentStreams(addon, "tv", "vavoo_AL SHARQIYA|group:ar")
        assertEquals(2, streams.size)

        val audioStream = streams[0]
        assertTrue(audioStream.isLikelyAudioOnly)
        assertEquals(true, audioStream.isLive)
        assertEquals("Audio only relay", audioStream.description)
        assertEquals("channel.m3u8", audioStream.filename)
        assertEquals("Mozilla/5.0 Chrome/116", audioStream.headers["User-Agent"])
        assertEquals("https://vavoo.to/", audioStream.headers["Referer"])

        val videoStream = streams[1]
        assertFalse(videoStream.isLikelyAudioOnly)
        assertEquals(true, videoStream.isLive)
        assertEquals("application/x-mpegURL", videoStream.mimeType)
        assertEquals("SonixVideo/2.0", videoStream.headers["User-Agent"])
    }

    @Test
    fun `VideoHttpHeaderPolicy detects audio-only accurately without misclassifying HD video channels`() {
        assertTrue(VideoHttpHeaderPolicy.isLikelyAudioOnlyStream("https://a.example/live/audio/nofreeze/manifest.m3u8", "SONIX | NoFreeze Audio"))
        assertTrue(VideoHttpHeaderPolicy.isLikelyAudioOnlyStream("https://a.example/stream", "Channel", "صوت فقط"))
        assertTrue(VideoHttpHeaderPolicy.isLikelyAudioOnlyStream("https://a.example/stream", mimeType = "audio/aac"))
        assertFalse(VideoHttpHeaderPolicy.isLikelyAudioOnlyStream("https://a.example/live/101.m3u8", "beIN SPORTS 1 HD", "Arabic Audio 1080p"))
        assertFalse(VideoHttpHeaderPolicy.isLikelyAudioOnlyStream("https://a.example/live/101.ts", "LIVE TV HD", mimeType = "video/mp2t"))
    }

    @Test
    fun `VideoHttpHeaderPolicy strips Authorization and Cookie cross-origin and on HTTPS downgrade while keeping Referer and UA`() {
        val raw = mapOf(
            "authorization" to "Bearer secret123",
            "cookie" to "sid=xyz",
            "user-agent" to "SonixPlayer/1.0",
            "referrer" to "https://vavoo.to/",
        )
        val crossOrigin = VideoHttpHeaderPolicy.filterHeadersForTargetUrl(
            headers = raw,
            originUrl = "https://addon.example.com/stream.m3u8",
            targetUrl = "https://cdn-other.net/seg0.ts",
        )
        assertNull(crossOrigin["Authorization"])
        assertNull(crossOrigin["Cookie"])
        assertEquals("SonixPlayer/1.0", crossOrigin["User-Agent"])
        assertEquals("https://vavoo.to/", crossOrigin["Referer"])

        val downgrade = VideoHttpHeaderPolicy.filterHeadersForTargetUrl(
            headers = raw,
            originUrl = "https://addon.example.com/stream.m3u8",
            targetUrl = "http://addon.example.com/seg0.ts",
        )
        assertNull(downgrade["Authorization"])
        assertNull(downgrade["Cookie"])
        assertEquals("SonixPlayer/1.0", downgrade["User-Agent"])
    }

    @Test
    fun `PlaybackHeaderRegistry preserves true originUrl across multi-hop redirects without leaking secrets`() {
        val registry = LiquidTVPlaybackService.PlaybackHeaderRegistry(AudioHttpHeaderPolicy.ScopedAudioCookieJar())
        val originUrl = "https://origin.example.com/live/1.m3u8"
        val hop1Url = "https://cdn1.other.net/live/1.m3u8"
        val hop2Url = "https://cdn2.third.org/live/seg0.ts"
        val item = PlayerMediaHelper.buildMediaItem(
            mediaId = "ch-multi-hop",
            title = "Multi Hop",
            streamUrl = originUrl,
            headers = mapOf(
                "Authorization" to "Bearer topSecret",
                "Cookie" to "token=secretCookie",
                "User-Agent" to "Sonix/1.0",
                "Referer" to "https://vavoo.to/",
            ),
        )
        registry.registerMediaItems(listOf(item), clearPrevious = true)
        registry.recordRedirectTarget(originUrl, hop1Url)
        registry.recordRedirectTarget(hop1Url, hop2Url)

        val hop2Ctx = registry.buildRequestHeaderContext(hop2Url)
        assertNotNull(hop2Ctx)
        assertEquals(originUrl, hop2Ctx?.originUrl)
        assertNull(hop2Ctx?.baseHeaders?.get("Authorization"))
        assertNull(hop2Ctx?.baseHeaders?.get("Cookie"))
        assertEquals("Sonix/1.0", hop2Ctx?.baseHeaders?.get("User-Agent"))
        assertEquals("https://vavoo.to/", hop2Ctx?.baseHeaders?.get("Referer"))
    }

    // ------------------------------------------------------------------
    // 2. AddonContentRepository Discovery, Ranking & Diagnostics
    // ------------------------------------------------------------------

    @Test
    fun `resolvePlayableStreams ranks video streams before audio-only and merges metadata on duplicate URLs`() {
        val repo = createContentRepo(emptyList())
        val ranked = repo.rankVideoStreamCandidates(
            candidates = listOf(
                StremioStreamItem(
                    name = "SONIX Audio",
                    title = "SONIX | NoFreeze Audio",
                    url = "https://a.example/live/audio/nofreeze/manifest.m3u8",
                    isLikelyAudioOnly = true,
                    sourceAddonId = "src-addon",
                ),
                StremioStreamItem(
                    name = "Backup MP4",
                    title = "Vavoo — BEIN SPORTS 4 HD (BACKUP) (V2)",
                    url = "https://b.example/live/1.mp4",
                    sourceAddonId = "other-addon",
                ),
                StremioStreamItem(
                    name = "Clean Variant",
                    title = "Vavoo — BEIN SPORTS 4 HD (BACKUP) (Clean)",
                    url = "https://b.example/live/clean.m3u8",
                    sourceAddonId = "other-addon",
                ),
                StremioStreamItem(
                    name = "Play3 Variant",
                    title = "Vavoo — BEIN SPORTS 4 HD (BACKUP) (Play3)",
                    url = "https://b.example/live2/play3/1.m3u8",
                    sourceAddonId = "other-addon",
                ),
                StremioStreamItem(
                    name = "Primary HLS (NoFreeze)",
                    url = "https://b.example/live/1.m3u8",
                    headers = mapOf("User-Agent" to "UA1"),
                    sourceAddonId = "other-addon",
                ),
                StremioStreamItem(
                    name = "Primary HLS Duplicate",
                    url = "https://b.example/live/1.m3u8",
                    mimeType = "application/x-mpegURL",
                    description = "Rich desc",
                    isLive = true,
                    sourceAddonId = "other-addon",
                ),
                StremioStreamItem(
                    name = "Source TS (NoFreeze)",
                    url = "https://a.example/live/1.ts",
                    sourceAddonId = "src-addon",
                ),
            ),
            preferredSourceAddonId = "src-addon",
        )
        assertEquals(2, ranked.size)
        assertEquals("https://a.example/live/1.ts", ranked[0].url)
        assertEquals("https://b.example/live/1.m3u8", ranked[1].url)
        assertEquals("application/x-mpegURL", ranked[1].mimeType)
        assertEquals("Rich desc", ranked[1].description)
        assertEquals("UA1", ranked[1].headers["User-Agent"])
    }

    @Test
    fun `resolvePlayableStreams supports cross-addon channel resolution and skips empty addon 1 for addon 2`() = runBlocking {
        val baseUrl = server.url("/").toString().trimEnd('/')
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path?.startsWith("/addon1/stream/channel/") == true ->
                    MockResponse().setResponseCode(200).setBody("""{"streams":[]}""")
                request.path?.startsWith("/addon2/stream/channel/") == true ->
                    MockResponse().setResponseCode(200).setBody(
                        """{"streams":[{"name":"Alt Channel (NoFreeze)","url":"$baseUrl/live/alt-nofreeze.m3u8"}]}""",
                    )
                else -> MockResponse().setResponseCode(200).setBody("""{"metas":[]}""")
            }
        }
        val addon1 = StremioAddon(
            id = "com.test.catonly",
            name = "Catalog Addon",
            url = "$baseUrl/addon1/manifest.json",
            types = listOf("channel"),
            resources = listOf("catalog", "stream"),
            source = AddonSource.CUSTOM,
            catalogs = listOf(StremioCatalogDescriptor("channel", "live", "Live")),
        )
        val addon2 = StremioAddon(
            id = "com.test.stream2",
            name = "Stream Addon 2",
            url = "$baseUrl/addon2/manifest.json",
            types = listOf("channel"),
            resources = listOf("stream"),
            source = AddonSource.CUSTOM,
        )
        val repo = createContentRepo(listOf(addon1, addon2))
        val result = repo.resolvePlayableStreams(
            placeholderAddonChannel(addonId = addon1.id, itemId = "ch_42", itemType = "channel"),
        )
        assertTrue(result.isSuccess)
        val streams = result.getOrThrow()
        assertEquals(1, streams.size)
        assertEquals("$baseUrl/live/alt-nofreeze.m3u8", streams[0].url)
        assertEquals(addon2.id, streams[0].sourceAddonId)
    }

    @Test
    fun `resolvePlayableStreams reports clear idPrefixes mismatch and disabled source addon messages`() = runBlocking {
        val baseUrl = server.url("/").toString().trimEnd('/')
        val prefixAddon = StremioAddon(
            id = "com.test.tt_only",
            name = "TT Only Addon",
            url = "$baseUrl/manifest.json",
            types = listOf("tv"),
            resources = listOf("stream"),
            idPrefixes = listOf("tt"),
            source = AddonSource.CUSTOM,
        )
        val repoMismatch = createContentRepo(listOf(prefixAddon))
        val mismatchResult = repoMismatch.resolvePlayableStreams(
            placeholderAddonChannel(addonId = "com.test.missing", itemId = "vavoo_123", itemType = "tv"),
        )
        assertTrue(mismatchResult.isFailure)
        assertTrue(mismatchResult.exceptionOrNull()?.message.orEmpty().contains("idPrefixes"))

        val disabledAddon = StremioAddon(
            id = "com.test.disabled",
            name = "My Disabled TV",
            url = "$baseUrl/disabled/manifest.json",
            types = listOf("tv"),
            resources = listOf("stream"),
            enabled = false,
            source = AddonSource.CUSTOM,
        )
        val repoDisabled = createContentRepo(listOf(disabledAddon))
        val disabledResult = repoDisabled.resolvePlayableStreams(
            placeholderAddonChannel(addonId = disabledAddon.id, itemId = "ch_1", itemType = "tv"),
        )
        assertTrue(disabledResult.isFailure)
        assertTrue(disabledResult.exceptionOrNull()?.message.orEmpty().contains("My Disabled TV"))
    }

    // ------------------------------------------------------------------
    // 3. MIME Detection, LiveConfiguration & Track Reset
    // ------------------------------------------------------------------

    @Test
    fun `PlayerMediaHelper detects explicit MIME headers m3u m2ts mts while ignoring query fragments`() {
        assertEquals(
            MimeTypes.APPLICATION_M3U8,
            PlayerMediaHelper.detectMimeType("https://cdn.example/stream", explicitMimeType = "application/vnd.apple.mpegurl; charset=utf-8"),
        )
        assertEquals(
            MimeTypes.APPLICATION_MPD,
            PlayerMediaHelper.detectMimeType("https://cdn.example/stream", explicitMimeType = "video/vnd.mpeg.dash.mpd"),
        )
        assertEquals(MimeTypes.APPLICATION_M3U8, PlayerMediaHelper.detectMimeType("https://cdn.example/live/playlist.m3u"))
        assertEquals(MimeTypes.VIDEO_MP2T, PlayerMediaHelper.detectMimeType("https://cdn.example/live/stream.m2ts"))
        assertEquals(MimeTypes.VIDEO_MP2T, PlayerMediaHelper.detectMimeType("https://cdn.example/live/stream.mts"))
        assertNull(PlayerMediaHelper.detectMimeType("https://cdn.example/live/stream?ref=fake.m3u8#x.mpd"))

        val liveItem = PlayerMediaHelper.buildMediaItem(
            mediaId = "live-1",
            title = "Live",
            streamUrl = "https://cdn.example/opaque",
            explicitMimeType = "application/vnd.apple.mpegurl",
            isLive = true,
        )
        assertEquals(MimeTypes.APPLICATION_M3U8, liveItem.localConfiguration?.mimeType)
        assertNotNull(liveItem.liveConfiguration)

        val disabledParams = TrackSelectionParameters.DEFAULT_WITHOUT_CONTEXT.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
            .build()
        val resetParams = PlayerMediaHelper.buildChannelResetTrackParameters(disabledParams, UserPreferences())
        assertFalse(resetParams.disabledTrackTypes.contains(C.TRACK_TYPE_VIDEO))
    }

    // ------------------------------------------------------------------
    // 4. PlayerViewModel Audio-Only Fallback, Alternate Switching & Extensionless Override
    // ------------------------------------------------------------------

    @Test
    fun `addon audio-only stream switches to alternate video candidate and succeeds`() = runBlocking {
        val ch = placeholderAddonChannel(id = "addon-audio-fb", addonId = "com.test.a")
        val repo = object : AddonTestChannelRepository() {
            override fun getAllChannels(): Flow<List<Channel>> = flowOf(listOf(ch))
            override suspend fun getChannelById(id: String): Channel? = if (id == ch.id) ch else null
            override suspend fun resolveAddonStreams(channel: Channel): Result<List<StremioStreamItem>> =
                Result.success(
                    listOf(
                        StremioStreamItem(
                            name = "SONIX Audio",
                            title = "SONIX | NoFreeze Audio",
                            url = "https://a.example/live/audio/nofreeze/manifest.m3u8",
                            sourceAddonId = "com.test.a",
                            isLikelyAudioOnly = true,
                        ),
                        StremioStreamItem(
                            name = "Video Mirror (NoFreeze)",
                            url = "https://b.example/live/video-nofreeze.m3u8",
                            sourceAddonId = "com.test.b",
                            isLikelyAudioOnly = false,
                        ),
                    ),
                )
        }
        val harness = HarnessPlayer()
        val (store, vm) = createViewModel(repo)
        try {
            vm.attachPlayerForTesting(harness.proxy)
            vm.loadItem(ch.id, MediaType.LIVE)
            delay(40)
            // Strict NoFreeze-only video policy skips audio-only completely and submits NoFreeze video directly.
            assertEquals(1, harness.submittedItems.size)
            assertEquals("https://b.example/live/video-nofreeze.m3u8", harness.submittedItems[0].localConfiguration?.uri.toString())
            assertEquals(true, vm.currentPlaybackMetrics.value?.isNoFreezeSelected)

            harness.emitReady(buildTracks(hasVideo = true, videoSelected = true), emitFirstFrame = true)
            assertFalse(vm.state.value.isError)
            assertTrue(vm.state.value.hasRenderedFirstFrame)
            assertEquals(VideoPlaybackState.RENDERING_FIRST_FRAME, vm.state.value.videoPlaybackState)
        } finally {
            store.clear()
        }
    }

    @Test
    fun `addon audio-only stream with no video alternates reports explicit terminal error`() = runBlocking {
        val ch = placeholderAddonChannel(id = "addon-audio-only", addonId = "com.test.a")
        val repo = object : AddonTestChannelRepository() {
            override fun getAllChannels(): Flow<List<Channel>> = flowOf(listOf(ch))
            override suspend fun getChannelById(id: String): Channel? = if (id == ch.id) ch else null
            override suspend fun resolveAddonStreams(channel: Channel): Result<List<StremioStreamItem>> =
                Result.success(
                    listOf(
                        StremioStreamItem(
                            name = "SONIX Audio",
                            title = "SONIX | NoFreeze Audio",
                            url = "https://a.example/live/audio/nofreeze/manifest.m3u8",
                            sourceAddonId = "com.test.a",
                            isLikelyAudioOnly = true,
                        ),
                    ),
                )
        }
        val harness = HarnessPlayer()
        val (store, vm) = createViewModel(repo)
        try {
            vm.attachPlayerForTesting(harness.proxy)
            vm.loadItem(ch.id, MediaType.LIVE)
            delay(40)
            assertEquals(0, harness.submittedItems.size)
            assertTrue(vm.state.value.isError)
            assertFalse(vm.state.value.isBuffering)
            assertTrue(vm.state.value.errorMessage.orEmpty().contains("NoFreeze"))
        } finally {
            store.clear()
        }
    }

    @Test
    fun `addon stream HTTP 403 switches to alternate addon on different origin host without retrying rejected host`() = runBlocking {
        val err403 = makeHttpError(403, "https://rejected.example.com/live/1.m3u8")
        assertFalse(PlayerMediaHelper.classifyPlaybackFailure(err403).shouldTryAlternateCandidate)

        val ch = placeholderAddonChannel(id = "addon-403", addonId = "com.test.a")
        val repo = object : AddonTestChannelRepository() {
            override fun getAllChannels(): Flow<List<Channel>> = flowOf(listOf(ch))
            override suspend fun getChannelById(id: String): Channel? = if (id == ch.id) ch else null
            override suspend fun resolveAddonStreams(channel: Channel): Result<List<StremioStreamItem>> =
                Result.success(
                    listOf(
                        StremioStreamItem(
                            name = "Blocked 1 (NoFreeze)",
                            url = "https://rejected.example.com/live/1.m3u8",
                            headers = mapOf("User-Agent" to "UA-A"),
                            sourceAddonId = "com.test.a",
                        ),
                        StremioStreamItem(
                            name = "Same Host Mirror (NoFreeze)",
                            url = "https://rejected.example.com/live/2.m3u8",
                            headers = mapOf("User-Agent" to "UA-B"),
                            sourceAddonId = "com.test.b",
                        ),
                        StremioStreamItem(
                            name = "Working Other Host (NoFreeze)",
                            url = "https://working.other.net/live/1.m3u8",
                            headers = mapOf("User-Agent" to "UA-C"),
                            sourceAddonId = "com.test.c",
                        ),
                    ),
                )
        }
        val harness = HarnessPlayer()
        val (store, vm) = createViewModel(repo)
        try {
            vm.attachPlayerForTesting(harness.proxy)
            vm.loadItem(ch.id, MediaType.LIVE)
            delay(40)
            assertEquals("https://rejected.example.com/live/1.m3u8", harness.submittedItems[0].localConfiguration?.uri.toString())

            harness.listener?.onPlayerError(err403)
            delay(60)

            assertEquals(2, harness.submittedItems.size)
            assertEquals("https://working.other.net/live/1.m3u8", harness.submittedItems[1].localConfiguration?.uri.toString())
            assertEquals("UA-C", PlayerMediaHelper.extractHeaders(harness.submittedItems[1])["User-Agent"])

            harness.emitReady(buildTracks(hasVideo = true, videoSelected = true), emitFirstFrame = true)
            assertFalse(vm.state.value.isError)
            assertTrue(vm.state.value.hasRenderedFirstFrame)
        } finally {
            store.clear()
        }
    }

    @Test
    fun `addon audio-only candidate is never restored after alternate fails with HTTP 502`() = runBlocking {
        val ch = placeholderAddonChannel(id = "addon-no-restore", addonId = "com.test.a")
        val repo = object : AddonTestChannelRepository() {
            override fun getAllChannels(): Flow<List<Channel>> = flowOf(listOf(ch))
            override suspend fun getChannelById(id: String): Channel? = if (id == ch.id) ch else null
            override suspend fun resolveAddonStreams(channel: Channel): Result<List<StremioStreamItem>> =
                Result.success(
                    listOf(
                        StremioStreamItem(
                            name = "SONIX Audio",
                            title = "SONIX | NoFreeze Audio",
                            url = "https://a.example/live/audio/nofreeze/manifest.m3u8",
                            sourceAddonId = "com.test.a",
                            isLikelyAudioOnly = true,
                        ),
                        StremioStreamItem(
                            name = "Broken Video (NoFreeze)",
                            url = "https://b.example/live/video-nofreeze.m3u8",
                            sourceAddonId = "com.test.b",
                        ),
                    ),
                )
        }
        val harness = HarnessPlayer()
        val (store, vm) = createViewModel(repo, maxRetries = 0)
        try {
            vm.attachPlayerForTesting(harness.proxy)
            vm.loadItem(ch.id, MediaType.LIVE)
            delay(40)
            assertEquals(1, harness.submittedItems.size)
            assertEquals("https://b.example/live/video-nofreeze.m3u8", harness.submittedItems[0].localConfiguration?.uri.toString())

            harness.listener?.onPlayerError(makeHttpError(502, "https://b.example/live/video-nofreeze.m3u8"))
            delay(60)

            assertEquals(1, harness.submittedItems.size)
            assertTrue(vm.state.value.isError)
            assertEquals(PlaybackFailureCategory.HTTP_5XX_SERVER, vm.currentPlaybackMetrics.value?.failureCategory)
        } finally {
            store.clear()
        }
    }

    @Test
    fun `extensionless addon URL retries with HLS then DASH MIME overrides on container parse failure`() = runBlocking {
        val ch = placeholderAddonChannel(id = "addon-extless", addonId = "com.test.a")
        val repo = object : AddonTestChannelRepository() {
            override fun getAllChannels(): Flow<List<Channel>> = flowOf(listOf(ch))
            override suspend fun getChannelById(id: String): Channel? = if (id == ch.id) ch else null
            override suspend fun resolveAddonStreams(channel: Channel): Result<List<StremioStreamItem>> =
                Result.success(
                    listOf(
                        StremioStreamItem(
                            name = "Opaque Live (NoFreeze)",
                            url = "https://stream.example.com/play/channel123",
                            sourceAddonId = "com.test.a",
                        ),
                    ),
                )
        }
        val harness = HarnessPlayer()
        val (store, vm) = createViewModel(repo, maxRetries = 0)
        try {
            vm.attachPlayerForTesting(harness.proxy)
            vm.loadItem(ch.id, MediaType.LIVE)
            delay(40)
            assertNull(harness.submittedItems[0].localConfiguration?.mimeType)

            harness.listener?.onPlayerError(
                PlaybackException("Unsupported container", null, PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED),
            )
            delay(60)
            assertEquals(2, harness.submittedItems.size)
            assertEquals(MimeTypes.APPLICATION_M3U8, harness.submittedItems[1].localConfiguration?.mimeType)

            harness.listener?.onPlayerError(
                PlaybackException("Unsupported HLS", null, PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED),
            )
            delay(60)
            assertEquals(3, harness.submittedItems.size)
            assertEquals(MimeTypes.APPLICATION_MPD, harness.submittedItems[2].localConfiguration?.mimeType)
        } finally {
            store.clear()
        }
    }

    // ------------------------------------------------------------------
    // 5. Strict NoFreeze-Only Video Policy & Audio Addons Protection
    // ------------------------------------------------------------------

    @Test
    fun `NoFreeze classifier excludes Clean V2 Play3 Backup and all Audio Addon streams`() {
        // Excluded video formats listed by user
        assertFalse(VideoHttpHeaderPolicy.isNoFreezeVideoStream("https://cdn.example/live/1.m3u8", "Vavoo — BEIN SPORTS 4 HD (BACKUP) (Clean)"))
        assertFalse(VideoHttpHeaderPolicy.isNoFreezeVideoStream("https://cdn.example/live/1.m3u8", "Vavoo — BEIN SPORTS 4 HD (BACKUP) (V2)"))
        assertFalse(VideoHttpHeaderPolicy.isNoFreezeVideoStream("https://cdn.example/live/1.m3u8", "Vavoo — BEIN SPORTS 4 HD (BACKUP) (Play3)"))
        assertFalse(VideoHttpHeaderPolicy.isNoFreezeVideoStream("https://cdn.example/live/1.m3u8", "Vavoo — BEIN SPORTS 4 HD (BACKUP)"))
        assertFalse(VideoHttpHeaderPolicy.isNoFreezeVideoStream("https://cdn.example/live/v2/1.m3u8", "NoFreeze"))
        assertFalse(VideoHttpHeaderPolicy.isNoFreezeVideoStream("https://cdn.example/live2/play3/1.m3u8", "NoFreeze"))
        assertFalse(VideoHttpHeaderPolicy.isNoFreezeVideoStream("https://cdn.example/live/clean/1.m3u8", "NoFreeze"))
        assertFalse(VideoHttpHeaderPolicy.isNoFreezeVideoStream("https://cdn.example/live/backup/1.m3u8", "NoFreeze"))
        assertFalse(VideoHttpHeaderPolicy.isNoFreezeVideoStream("https://cdn.example/live/1.m3u8", "BEIN SPORTS 4 HD (NoFreeze) (Backup)"))
        assertFalse(VideoHttpHeaderPolicy.isNoFreezeVideoStream("https://cdn.example/live/1.m3u8", "BEIN SPORTS 4 HD (NoFreeze) (Clean)"))

        // Audio Addon streams MUST NEVER be classified as video NoFreeze
        assertFalse(VideoHttpHeaderPolicy.isNoFreezeVideoStream("https://addon.example/live/audio/nofreeze/manifest.m3u8", "SONIX Audio", "SONIX | NoFreeze Audio"))
        assertFalse(VideoHttpHeaderPolicy.isNoFreezeVideoStream("https://addon.example/live/audio/clean/manifest.m3u8", "SONIX Audio", "SONIX | Vavoo Clean Audio"))
        assertFalse(VideoHttpHeaderPolicy.isNoFreezeVideoStream("https://addon.example/stream.m3u8", "SONIX Audio", "BEIN SPORTS 4 HD (NoFreeze)"))
        assertTrue(VideoHttpHeaderPolicy.isAudioAddonStream("https://addon.example/live/audio/nofreeze/manifest.m3u8", "SONIX Audio", "SONIX | NoFreeze Audio"))
        assertTrue(VideoHttpHeaderPolicy.isAudioAddonStream("https://addon.example/live/audio/clean/manifest.m3u8", "SONIX Audio", "SONIX | Vavoo Clean Audio"))

        // Genuine NoFreeze video streams MUST be accepted (including catalog channel containing (BACKUP) or (BACKUP 2)/(BACKUP 3) before (No-Freeze))
        assertTrue(VideoHttpHeaderPolicy.isNoFreezeVideoStream("https://cdn.example/live/nofreeze/manifest.m3u8", "Vavoo — BEIN SPORTS 4 HD (NoFreeze)"))
        assertTrue(VideoHttpHeaderPolicy.isNoFreezeVideoStream("https://cdn.example/live/stream.m3u8", "Vavoo — BEIN SPORTS 4 HD (BACKUP) (NoFreeze)"))
        assertTrue(
            VideoHttpHeaderPolicy.isNoFreezeVideoStream(
                "https://tvvoo.stremio-italia.eu/live/manifest.m3u8?url=https%3A%2F%2Fvavoo.to%2Fvavoo-iptv%2Fplay%2F270755383000000000000",
                "NoFreeze",
                "[⚡] BEIN SPORTS 4 HD (BACKUP 2) (No-Freeze)",
            ),
        )
        assertTrue(
            VideoHttpHeaderPolicy.isNoFreezeVideoStream(
                "https://tvvoo.stremio-italia.eu/live/manifest.m3u8?url=https%3A%2F%2Fvavoo.to%2Fvavoo-iptv%2Fplay%2F1",
                "NoFreeze",
                "[⚡] BEIN SPORTS 1 HD (BACKUP 3) (No-Freeze)",
            ),
        )
        assertFalse(
            VideoHttpHeaderPolicy.isNoFreezeVideoStream(
                "https://tvvoo.stremio-italia.eu/live/manifest.m3u8?url=https%3A%2F%2Fvavoo.to%2Fvavoo-iptv%2Fplay%2F1",
                "Vavoo",
                "[🏠] BEIN SPORTS 4 HD (BACKUP 2) (Clean)",
            ),
        )
        assertFalse(
            VideoHttpHeaderPolicy.isNoFreezeVideoStream(
                "https://tvvoo.stremio-italia.eu/live/manifest.m3u8?url=https%3A%2F%2Fvavoo.to%2Fvavoo-iptv%2Fplay%2F1",
                "Vavoo",
                "[🔓] BEIN SPORTS 4 HD (BACKUP 2) (V2)",
            ),
        )
        assertTrue(VideoHttpHeaderPolicy.isNoFreezeVideoStream("https://cdn.example/live/nofreeze/manifest.m3u8", "SKY NEWS ARABIA HD"))
    }

    @Test
    fun `resolvePlayableStreams returns clear diagnostic error when only excluded or audio-only streams exist`() = runBlocking {
        val baseUrl = server.url("/").toString().trimEnd('/')
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path?.contains("only_excluded") == true -> MockResponse().setResponseCode(200).setBody(
                    """
                    {"streams":[
                      {"name":"Vavoo — BEIN SPORTS 4 HD (BACKUP) (Clean)","url":"$baseUrl/clean.m3u8"},
                      {"name":"Vavoo — BEIN SPORTS 4 HD (BACKUP) (V2)","url":"$baseUrl/v2.m3u8"},
                      {"name":"Vavoo — BEIN SPORTS 4 HD (BACKUP) (Play3)","url":"$baseUrl/play3.m3u8"}
                    ]}
                    """.trimIndent(),
                )
                request.path?.contains("only_audio") == true -> MockResponse().setResponseCode(200).setBody(
                    """
                    {"streams":[
                      {"name":"SONIX Audio","title":"SONIX | NoFreeze Audio","url":"$baseUrl/live/audio/nofreeze/manifest.m3u8"},
                      {"name":"SONIX Audio","title":"SONIX | Vavoo Clean Audio","url":"$baseUrl/live/audio/clean/manifest.m3u8"}
                    ]}
                    """.trimIndent(),
                )
                else -> MockResponse().setResponseCode(200).setBody("""{"streams":[]}""")
            }
        }
        val addon = StremioAddon(
            id = "com.test.vavoo",
            name = "Test Vavoo Video",
            url = "$baseUrl/manifest.json",
            types = listOf("tv"),
            resources = listOf("stream"),
            source = AddonSource.CUSTOM,
        )
        val repo = createContentRepo(listOf(addon))

        val excludedRes = repo.resolvePlayableStreams(
            placeholderAddonChannel(addonId = addon.id, itemId = "only_excluded", itemType = "tv"),
        )
        assertTrue(excludedRes.isFailure)
        assertTrue(excludedRes.exceptionOrNull()?.message.orEmpty().contains("NoFreeze"))
        assertFalse(repo.lastVideoResolutionDiagnostic?.isNoFreezeSelected ?: true)

        val audioOnlyRes = repo.resolvePlayableStreams(
            placeholderAddonChannel(addonId = addon.id, itemId = "only_audio", itemType = "tv"),
        )
        assertTrue(audioOnlyRes.isFailure)
        assertTrue(audioOnlyRes.exceptionOrNull()?.message.orEmpty().contains("صوتية فقط"))
        assertTrue(audioOnlyRes.exceptionOrNull()?.message.orEmpty().contains("NoFreeze"))

        val emptyRes = repo.resolvePlayableStreams(
            placeholderAddonChannel(addonId = addon.id, itemId = "empty_ch", itemType = "tv"),
        )
        assertTrue(emptyRes.isFailure)
        assertTrue(emptyRes.exceptionOrNull()?.message.orEmpty().contains("أي روابط"))
    }

    @Test
    fun `NoFreeze URL and proxyHeaders reach ExoPlayer while excluded formats never run as fallback`() = runBlocking {
        val ch = placeholderAddonChannel(id = "addon-nf-only", addonId = "com.test.vavoo")
        val repo = object : AddonTestChannelRepository() {
            override fun getAllChannels(): Flow<List<Channel>> = flowOf(listOf(ch))
            override suspend fun getChannelById(id: String): Channel? = if (id == ch.id) ch else null
            override suspend fun resolveAddonStreams(channel: Channel): Result<List<StremioStreamItem>> =
                Result.success(
                    listOf(
                        StremioStreamItem(
                            name = "Vavoo — BEIN SPORTS 4 HD (BACKUP) (Clean)",
                            url = "https://cdn.example.com/clean.m3u8",
                            sourceAddonId = "com.test.vavoo",
                        ),
                        StremioStreamItem(
                            name = "Vavoo — BEIN SPORTS 4 HD (BACKUP) (V2)",
                            url = "https://cdn.example.com/v2.m3u8",
                            sourceAddonId = "com.test.vavoo",
                        ),
                        StremioStreamItem(
                            name = "Vavoo — BEIN SPORTS 4 HD (BACKUP) (Play3)",
                            url = "https://cdn.example.com/play3.m3u8",
                            sourceAddonId = "com.test.vavoo",
                        ),
                        StremioStreamItem(
                            name = "Vavoo — BEIN SPORTS 4 HD (NoFreeze)",
                            url = "https://cdn.example.com/nofreeze/manifest.m3u8",
                            headers = mapOf(
                                "User-Agent" to "Mozilla/5.0 Chrome/116",
                                "Referer" to "https://vavoo.to/",
                                "Origin" to "https://vavoo.to",
                            ),
                            sourceAddonId = "com.test.vavoo",
                            sourceAddonName = "Test Vavoo",
                        ),
                    ),
                )
        }
        val harness = HarnessPlayer()
        val (store, vm) = createViewModel(repo, maxRetries = 0)
        try {
            vm.attachPlayerForTesting(harness.proxy)
            vm.loadItem(ch.id, MediaType.LIVE)
            delay(40)
            assertEquals(1, harness.submittedItems.size)
            val submitted = harness.submittedItems[0]
            assertEquals("https://cdn.example.com/nofreeze/manifest.m3u8", submitted.localConfiguration?.uri.toString())
            val sentHeaders = PlayerMediaHelper.extractHeaders(submitted)
            assertEquals("Mozilla/5.0 Chrome/116", sentHeaders["User-Agent"])
            assertEquals("https://vavoo.to/", sentHeaders["Referer"])
            assertEquals("https://vavoo.to", sentHeaders["Origin"])

            // When NoFreeze fails with 403, Clean/V2/Play3 MUST NEVER be attempted as fallbacks
            harness.listener?.onPlayerError(makeHttpError(403, "https://cdn.example.com/nofreeze/manifest.m3u8"))
            delay(60)
            assertEquals(1, harness.submittedItems.size)
            assertTrue(vm.state.value.isError)
            assertTrue(vm.state.value.errorMessage.orEmpty().contains("NoFreeze"))
            assertTrue(vm.state.value.errorMessage.orEmpty().contains("403"))
        } finally {
            store.clear()
        }
    }

    @Test
    fun `retry re-resolves fresh NoFreeze URL instead of sending stale URL or addon placeholder`() = runBlocking {
        var callCount = 0
        val ch = placeholderAddonChannel(id = "addon-retry-fresh", addonId = "com.test.vavoo", itemId = "vavoo_ch_9")
        val repo = object : AddonTestChannelRepository() {
            override fun getAllChannels(): Flow<List<Channel>> = flowOf(listOf(ch))
            override suspend fun getChannelById(id: String): Channel? = if (id == ch.id) ch else null
            override suspend fun resolveAddonStreams(channel: Channel): Result<List<StremioStreamItem>> {
                callCount++
                return Result.success(
                    listOf(
                        StremioStreamItem(
                            name = "Vavoo — Channel (NoFreeze)",
                            url = "https://cdn.example.com/nofreeze/rev$callCount/manifest.m3u8",
                            headers = mapOf("Referer" to "https://vavoo.to/"),
                            sourceAddonId = "com.test.vavoo",
                        ),
                    ),
                )
            }
        }
        val harness = HarnessPlayer()
        val (store, vm) = createViewModel(repo, maxRetries = 0)
        try {
            vm.attachPlayerForTesting(harness.proxy)
            vm.loadItem(ch.id, MediaType.LIVE)
            delay(40)
            assertEquals(1, callCount)
            assertEquals("https://cdn.example.com/nofreeze/rev1/manifest.m3u8", harness.submittedItems[0].localConfiguration?.uri.toString())

            harness.listener?.onPlayerError(makeHttpError(403, "https://cdn.example.com/nofreeze/rev1/manifest.m3u8"))
            delay(60)
            assertTrue(vm.state.value.isError)

            vm.retry()
            delay(60)
            assertEquals(2, callCount)
            assertEquals("https://cdn.example.com/nofreeze/rev2/manifest.m3u8", harness.submittedItems[1].localConfiguration?.uri.toString())
        } finally {
            store.clear()
        }
    }

    @Test
    fun `encodeVideoStreamItemId avoids double encoding percent-20 while encoding pipe and colon`() {
        assertEquals(
            "vavoo_BEIN%20SPORTS%204%7Cgroup%3Aar",
            StremioAddonClient.encodeVideoStreamItemId("vavoo_BEIN%20SPORTS%204|group:ar"),
        )
        assertEquals(
            "vavoo_SKY%20NEWS%20ARABIC%20HD%7Cgroup%3Aar",
            StremioAddonClient.encodeVideoStreamItemId("vavoo_SKY NEWS ARABIC HD|group:ar"),
        )
        assertEquals("ch_42", StremioAddonClient.encodeVideoStreamItemId("ch_42"))
    }

    @Test
    fun `VideoSafeRedirectInterceptor records intermediate hops preserves non-sensitive headers and strips secrets cross-origin`() {
        val hop2Server = MockWebServer()
        val hop1Server = MockWebServer()
        hop1Server.start()
        hop2Server.start()
        try {
            server.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", hop1Server.url("/redir/mid.m3u8").toString()),
            )
            hop1Server.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", hop2Server.url("/live/final.m3u8").toString()),
            )
            hop2Server.enqueue(
                MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Type", "application/vnd.apple.mpegurl")
                    .setHeader("Accept-Ranges", "bytes")
                    .setHeader("Content-Range", "bytes 0-15/100")
                    .setBody("#EXTM3U\n"),
            )

            val recordedHops = mutableListOf<Pair<String, String>>()
            var capturedDiag: VideoHttpHeaderPolicy.VideoTransportDiagnostics? = null
            val interceptor = VideoHttpHeaderPolicy.VideoSafeRedirectInterceptor(
                allowLoopbackForTesting = true,
                onRedirectHop = { from, to -> recordedHops += from to to },
                onTransportResponse = { diag -> capturedDiag = diag },
            )
            val client = OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .addInterceptor(interceptor)
                .build()

            val startUrl = server.url("/start/nofreeze.m3u8").toString()
            val req = Request.Builder()
                .url(startUrl)
                .header("User-Agent", "Mozilla/5.0 Chrome/116")
                .header("Referer", "https://vavoo.to/")
                .header("Origin", "https://vavoo.to")
                .header("Range", "bytes=0-15")
                .header("Authorization", "Bearer secretToken")
                .header("Cookie", "sid=secretCookie")
                .build()

            client.newCall(req).execute().use { resp ->
                assertEquals(206, resp.code)
            }

            assertEquals(2, recordedHops.size)
            val finalReq = hop2Server.takeRequest()
            assertEquals("Mozilla/5.0 Chrome/116", finalReq.getHeader("User-Agent"))
            assertEquals("https://vavoo.to/", finalReq.getHeader("Referer"))
            assertEquals("https://vavoo.to", finalReq.getHeader("Origin"))
            assertEquals("bytes=0-15", finalReq.getHeader("Range"))
            assertNull(finalReq.getHeader("Authorization"))
            assertNull(finalReq.getHeader("Cookie"))

            assertNotNull(capturedDiag)
            assertEquals(206, capturedDiag?.httpCode)
            assertEquals(2, capturedDiag?.redirectCount)
            assertEquals(true, capturedDiag?.rangeSupported)
            assertEquals("application/vnd.apple.mpegurl", capturedDiag?.contentType)
            assertFalse(capturedDiag?.sentHeaderNames.orEmpty().contains("Authorization"))
            assertFalse(capturedDiag?.sentHeaderNames.orEmpty().contains("Cookie"))
        } finally {
            runCatching { hop1Server.shutdown() }
            runCatching { hop2Server.shutdown() }
        }
    }

    @Test
    fun `TvVoo colliding org_stremio_vavoo_clean uses manifestUrl and resolves NoFreeze video alongside SONIX ADDONS`() = runBlocking {
        val baseUrl = server.url("/").toString().trimEnd('/')
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/sonix/stream/tv/") -> MockResponse().setResponseCode(200).setBody(
                        """
                        {"streams":[
                          {"name":"SONIX Audio","title":"SONIX | NoFreeze Audio","url":"$baseUrl/live/audio/nofreeze/manifest.m3u8"},
                          {"name":"SONIX Audio","title":"SONIX | Vavoo Clean Audio","url":"$baseUrl/live/audio/clean/manifest.m3u8"}
                        ]}
                        """.trimIndent(),
                    )
                    path.startsWith("/tvvoo/stream/tv/") -> MockResponse().setResponseCode(200).setBody(
                        """
                        {"streams":[
                          {"name":"NoFreeze","title":"[⚡] BEIN SPORTS 4 HD (BACKUP 2) (No-Freeze)","url":"$baseUrl/tvvoo/live/manifest.m3u8?url=vavoo","behaviorHints":{"isLive":true}},
                          {"name":"Vavoo","title":"[🏠] BEIN SPORTS 4 HD (BACKUP 2) (Clean)","url":"$baseUrl/tvvoo/clean.m3u8"},
                          {"name":"Vavoo","title":"[🔓] BEIN SPORTS 4 HD (BACKUP 2) (V2)","url":"$baseUrl/tvvoo/v2.m3u8"}
                        ]}
                        """.trimIndent(),
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val client = StremioAddonClient(OkHttpClient(), context)
        val marketPayload = """
            {"addons":[
              {
                "url":"https://stremio-addons.net/addons/tvvoo",
                "manifestUrl":"$baseUrl/tvvoo/manifest.json",
                "manifest":{
                  "id":"org.stremio.vavoo.clean",
                  "name":"TvVoo | ElfHosted",
                  "version":"5.1.0",
                  "types":["tv"],
                  "resources":["catalog","meta","stream"],
                  "idPrefixes":["vavoo","vavoo_"]
                }
              }
            ]}
        """.trimIndent()
        val tvVoo = client.parseCatalogList(marketPayload, AddonSource.COMMUNITY).single()
        assertEquals("$baseUrl/tvvoo/manifest.json", tvVoo.url)
        assertFalse(tvVoo.id.equals(DefaultAddonsRegistry.SONIX_ADDONS_ID, ignoreCase = true))
        assertTrue(tvVoo.isDedicatedVideoAddon())
        assertFalse(tvVoo.isDedicatedExternalAudioAddon())

        // Even with raw colliding ID, UI must not falsely block installing TvVoo when canonical SONIX ADDONS is installed
        val uiState = AddonsUiState(installedAddons = DefaultAddonsRegistry.defaultAddons)
        assertFalse(uiState.isInstalled(tvVoo.copy(id = DefaultAddonsRegistry.SONIX_ADDONS_ID)))
        assertTrue(uiState.isInstalled(DefaultAddonsRegistry.defaultAddons.first { it.id == DefaultAddonsRegistry.SONIX_ADDONS_ID }))

        val sonixAudioAddon = DefaultAddonsRegistry.defaultAddons
            .first { it.id == DefaultAddonsRegistry.SONIX_ADDONS_ID }
            .copy(url = "$baseUrl/sonix/manifest.json", enabled = true, idPrefixes = listOf("vavoo", "vavoo_"))

        val repo = AddonContentRepository(
            InMemoryAddonPreferencesRepository(listOf(sonixAudioAddon, tvVoo)),
            client,
        )
        val ch = placeholderAddonChannel(
            id = "sonix-ch-backup2",
            addonId = sonixAudioAddon.id,
            itemId = "vavoo_BEIN SPORTS 4 HD (BACKUP 2)|group:ar",
            itemType = "tv",
            name = "BEIN SPORTS 4 HD (BACKUP 2)",
        )
        val resolved = repo.resolvePlayableStreams(ch).getOrThrow()
        assertEquals(1, resolved.size)
        assertEquals("$baseUrl/tvvoo/live/manifest.m3u8?url=vavoo", resolved.single().url)
        assertEquals(tvVoo.id, resolved.single().sourceAddonId)
        assertTrue(repo.lastVideoResolutionDiagnostic?.isNoFreezeSelected == true)

        // When only the audio-only addon is installed, the error tells the user clearly to install a video addon
        val audioOnlyRepo = AddonContentRepository(
            InMemoryAddonPreferencesRepository(listOf(sonixAudioAddon)),
            client,
        )
        val audioOnlyFailure = audioOnlyRepo.resolvePlayableStreams(ch)
        assertTrue(audioOnlyFailure.isFailure)
        val msg = audioOnlyFailure.exceptionOrNull()?.message.orEmpty()
        assertTrue(msg.contains("صوتية فقط"))
        assertTrue(msg.contains("NoFreeze"))
        assertTrue(msg.contains("TvVoo"))
    }
}
