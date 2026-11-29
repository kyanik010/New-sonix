package com.liquidtv.app

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.source.UnrecognizedInputFormatException
import androidx.test.core.app.ApplicationProvider
import com.liquidtv.app.data.audio.AudioM3uParser
import com.liquidtv.app.data.audio.ExternalAudioCatalogRepository
import com.liquidtv.app.data.datastore.UserPreferencesDataStore
import com.liquidtv.app.data.remote.StremioAddonClient
import com.liquidtv.app.data.remote.XtreamJsonParser
import com.liquidtv.app.data.remote.XtreamUrlBuilder
import com.liquidtv.app.data.security.LogSanitizer
import com.liquidtv.app.di.InMemoryCookieJar
import com.liquidtv.app.domain.model.Channel
import com.liquidtv.app.domain.model.EpisodeItem
import com.liquidtv.app.domain.model.ExternalAudioCatalogResult
import com.liquidtv.app.domain.model.ExternalAudioChannel
import com.liquidtv.app.domain.model.MediaType
import com.liquidtv.app.domain.model.PlaylistInfo
import com.liquidtv.app.domain.model.SeriesItem
import com.liquidtv.app.domain.model.Subscription
import com.liquidtv.app.domain.model.SubscriptionOrigin
import com.liquidtv.app.domain.repository.SubscriptionRepository
import com.liquidtv.app.player.ExternalAudioController
import com.liquidtv.app.player.ExternalAudioEngineState
import com.liquidtv.app.player.ExternalAudioSyncPolicy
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
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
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
import java.io.ByteArrayInputStream
import java.io.IOException
import java.lang.reflect.Proxy
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PlaybackResilienceAndAudioStabilityTest {

    private lateinit var context: Context
    private lateinit var server: MockWebServer
    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        context = ApplicationProvider.getApplicationContext()
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
        Dispatchers.resetMain()
    }

    @Test
    fun `InMemoryCookieJar preserves cookies across 302 redirects and expires stale cookies`() {
        var nowMs = 1_000_000L
        val cookieJar = InMemoryCookieJar(clockMs = { nowMs })
        val url = "http://cdn.example.com/live/stream.m3u8".toHttpUrl()
        val cookie = Cookie.Builder()
            .name("cdn_session")
            .value("tok123")
            .domain("cdn.example.com")
            .path("/")
            .expiresAt(nowMs + 5_000L)
            .build()

        cookieJar.saveFromResponse(url, listOf(cookie))
        assertEquals(1, cookieJar.loadForRequest(url).size)
        assertEquals("cdn_session=tok123", cookieJar.loadForRequest(url).joinToString { "${it.name}=${it.value}" })

        nowMs += 10_000L
        assertTrue(cookieJar.loadForRequest(url).isEmpty())

        // Integration check with OkHttpClient + 302 redirect
        val client = OkHttpClient.Builder()
            .cookieJar(InMemoryCookieJar())
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .setHeader("Location", "/edge/segment.ts")
                .setHeader("Set-Cookie", "edge_auth=xyz789; Path=/"),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("OK"))

        val response = client.newCall(
            Request.Builder().url(server.url("/live/10.m3u8")).build(),
        ).execute()
        response.close()

        val firstReq = server.takeRequest()
        val redirectedReq = server.takeRequest()
        assertEquals("/live/10.m3u8", firstReq.path)
        assertEquals("/edge/segment.ts", redirectedReq.path)
        assertTrue(redirectedReq.getHeader("Cookie").orEmpty().contains("edge_auth=xyz789"))
    }

    @Test
    fun `XtreamJsonParser reads allowed_output_formats from server_info and user_info`() {
        val raw = """
            {
              "user_info": {
                "username": "u1",
                "status": "Active",
                "auth": 1,
                "max_connections": 2
              },
              "server_info": {
                "url": "panel.example.com",
                "port": "8080",
                "allowed_output_formats": ["m3u8", "ts"]
              }
            }
        """.trimIndent()
        val parsed = XtreamJsonParser.parseAuth(raw)
        assertEquals(listOf("m3u8", "ts"), parsed.userInfo?.allowedOutputFormats)
    }

    @Test
    fun `XtreamUrlBuilder encodes credentials, ignores broken directSource as primary, and provides fallback candidates`() {
        val liveUrl = XtreamUrlBuilder.buildLiveStreamUrl(
            serverUrl = "http://panel.example.com:8080/",
            username = "user+1@mail",
            password = "p@ss word",
            streamId = "445",
            allowedFormats = listOf("m3u8", "ts"),
            directSource = "http://10.0.0.5:8000/internal_origin/445",
        )
        assertTrue(liveUrl.startsWith("http://panel.example.com:8080/live/"))
        assertTrue(liveUrl.endsWith("/445.m3u8"))
        assertFalse(liveUrl.contains("10.0.0.5"))
        assertFalse(liveUrl.contains(" "))

        val candidates = XtreamUrlBuilder.buildLiveStreamCandidates(
            serverUrl = "http://panel.example.com:8080",
            username = "alice",
            password = "secret",
            streamId = "445",
            allowedFormats = listOf("ts", "m3u8"),
            directSource = "http://origin.example.net/live/445.ts",
            storedPrimaryUrl = "http://panel.example.com:8080/live/alice/secret/445.ts",
        )
        assertEquals("http://panel.example.com:8080/live/alice/secret/445.ts", candidates.first().url)
        assertTrue(candidates.any { it.forceAutoSniff && it.url == candidates.first().url })
        assertTrue(candidates.any { it.url.endsWith("/445.m3u8") })
        assertTrue(candidates.any { it.url.endsWith("/445") && it.forceAutoSniff })
        assertTrue(candidates.any { it.url == "http://origin.example.net/live/445.ts" })
    }

    @Test
    fun `PlayerMediaHelper unwraps deep nested causes and supports forceAutoSniff`() {
        val autoItem = PlayerMediaHelper.buildMediaItem(
            mediaId = "1",
            title = "Live",
            streamUrl = "http://panel.example.com/live/u/p/1.ts",
            explicitExtension = "ts",
            forceAutoSniff = true,
        )
        assertNull(autoItem.localConfiguration?.mimeType)

        val dataSpec = DataSpec(Uri.parse("http://panel.example.com/live/1.ts"))
        val http406 = HttpDataSource.InvalidResponseCodeException(406, "Not Acceptable", null, emptyMap(), dataSpec, ByteArray(0))
        val nested406 = PlaybackException("Wrapper", IOException("Wrapped", http406), PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)
        assertEquals(406, PlayerMediaHelper.extractHttpStatusCode(nested406))
        assertTrue(PlayerMediaHelper.shouldTryAlternateCandidate(nested406))
        assertTrue(PlayerMediaHelper.formatPlaybackError(nested406).contains("صيغة البث"))
        assertTrue(PlayerMediaHelper.describeRootCause(nested406).contains("http=406"))

        val nestedDns = PlaybackException(
            "IO",
            IOException(UnknownHostException("nxdomain.example")),
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
        )
        assertTrue(PlayerMediaHelper.formatPlaybackError(nestedDns).contains("DNS"))

        val nestedTimeout = PlaybackException(
            "IO",
            IOException(SocketTimeoutException("read timed out")),
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
        )
        assertTrue(PlayerMediaHelper.formatPlaybackError(nestedTimeout).contains("انتهت مهلة"))

        val formatErr = PlaybackException(
            "Parse",
            UnrecognizedInputFormatException("no extractor", Uri.parse("http://x/1"), com.google.common.collect.ImmutableList.of()),
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
        )
        assertTrue(PlayerMediaHelper.isPermanentError(formatErr))
        assertTrue(PlayerMediaHelper.shouldTryAlternateCandidate(formatErr))
    }

    @Test
    fun `LogSanitizer redacts Xtream path credentials and query secrets`() {
        val livePath = "http://panel.example.com:8080/live/alice/supersecret/1234.ts?token=abc"
        val sanitized = LogSanitizer.sanitizeUrl(livePath)
        assertFalse(sanitized.contains("alice"))
        assertFalse(sanitized.contains("supersecret"))
        assertFalse(sanitized.contains("abc"))
        assertTrue(sanitized.contains("/live/***/***/1234.ts"))

        val twoSeg = "http://panel.example.com:8080/live/1234.ts"
        assertEquals(twoSeg, LogSanitizer.sanitizeUrl(twoSeg))
    }

    @Test
    fun `PlayerViewModel rotates through alternate Xtream candidates and preserves VOD resume position`() = runBlocking {
        val submittedItems = mutableListOf<Pair<MediaItem, Long?>>()
        var capturedListener: Player.Listener? = null
        val playerProxy = Proxy.newProxyInstance(
            Player::class.java.classLoader,
            arrayOf(Player::class.java),
        ) { _, method, args ->
            when (method.name) {
                "addListener" -> {
                    capturedListener = args?.get(0) as Player.Listener
                    Unit
                }
                "setMediaItem" -> {
                    val item = args?.get(0) as MediaItem
                    val startMs = if ((args.size) > 1) args[1] as? Long else null
                    submittedItems += item to startMs
                    Unit
                }
                "getCurrentPosition" -> 0L
                "getDuration" -> 0L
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

        val vodEpisode = EpisodeItem(
            id = "ep-1",
            subscriptionId = "sub-1",
            seriesId = "series-1",
            externalEpisodeId = "777",
            seasonNumber = 1,
            episodeNumber = 1,
            title = "Ep 1",
            streamUrl = "http://panel.example.com/series/u1/p1/777.mp4",
            containerExtension = "mp4",
            resumePositionMs = 42_000L,
        )
        val channelRepo = object : AddonTestChannelRepository() {
            override suspend fun getEpisodeById(episodeId: String): EpisodeItem? = if (episodeId == "ep-1") vodEpisode else null
            override fun getSeriesById(seriesId: String): Flow<SeriesItem?> = flowOf(null)
            override fun getEpisodesForSeries(seriesId: String): Flow<List<EpisodeItem>> = flowOf(listOf(vodEpisode))
        }
        val subRepo = object : SubscriptionRepository {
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
            override suspend fun getDecryptedXtreamPassword(subscriptionId: String): String = "p1"
        }
        val fakeCatalog = object : ExternalAudioCatalogRepository {
            override suspend fun loadCached() = ExternalAudioCatalogResult(channels = emptyList())
            override suspend fun syncFromPanel(forceRefresh: Boolean) = ExternalAudioCatalogResult(channels = emptyList())
        }
        val fakeAudioCtrl = object : ExternalAudioController {
            override val engineState = MutableStateFlow(ExternalAudioEngineState()).asStateFlow()
            override fun startSession() {}
            override fun attach(channel: ExternalAudioChannel, initialVideoPositionMs: Long, isVideoLive: Boolean, initialOffsetMs: Long, volumePercent: Int, loudnessBoostEnabled: Boolean, startPaused: Boolean) {}
            override fun pause() {}
            override fun resume() {}
            override fun setVolumePercent(percent: Int) {}
            override fun setLoudnessBoostEnabled(enabled: Boolean) {}
            override fun applySyncOffset(offsetMs: Long, videoPositionMs: Long, isVideoLive: Boolean) {}
            override fun syncWithVideoPosition(videoPositionMs: Long, isVideoLive: Boolean, videoLiveOffsetMs: Long, forceSeek: Boolean) {}
            override fun detach() {}
            override fun release() {}
        }

        val vmStore = ViewModelStore()
        val vm = ViewModelProvider(
            vmStore,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
                    return PlayerViewModel(
                        channelRepository = channelRepo,
                        userPreferencesRepository = UserPreferencesDataStore(context),
                        addonPreferencesRepository = InMemoryAddonPreferencesRepository(),
                        stremioAddonClient = StremioAddonClient(OkHttpClient(), context),
                        subscriptionRepository = subRepo,
                        externalAudioCatalogRepository = fakeCatalog,
                        externalAudioController = fakeAudioCtrl,
                        context = context,
                    ) as T
                }
            },
        )[PlayerViewModel::class.java]

        try {
            vm.attachPlayerForTesting(playerProxy)
            vm.loadItem("ep-1", MediaType.SERIES_EPISODE)
            delay(50)

            assertEquals(1, submittedItems.size)
            assertEquals("http://panel.example.com/series/u1/p1/777.mp4", submittedItems[0].first.localConfiguration?.uri.toString())
            assertEquals(MimeTypes.VIDEO_MP4, submittedItems[0].first.localConfiguration?.mimeType)
            assertEquals(42_000L, submittedItems[0].second)

            // Simulate container/406 error on .mp4 -> ViewModel rotates to auto-sniff (null mimeType), then .mkv, keeping 42_000L resume!
            val ds = DataSpec(Uri.parse("http://panel.example.com/series/u1/p1/777.mp4"))
            val http406 = HttpDataSource.InvalidResponseCodeException(406, "Not Acceptable", null, emptyMap(), ds, ByteArray(0))
            val err1 = PlaybackException("406", http406, PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)
            capturedListener?.onPlayerError(err1)
            delay(50)

            assertEquals(2, submittedItems.size)
            assertNull("Second candidate should clear mimeType for auto-sniff", submittedItems[1].first.localConfiguration?.mimeType)
            assertEquals("VOD resume position must be preserved across fallback candidate rotation", 42_000L, submittedItems[1].second)

            capturedListener?.onPlayerError(err1)
            delay(50)

            assertEquals(3, submittedItems.size)
            assertTrue(submittedItems[2].first.localConfiguration?.uri.toString().endsWith("/777.mkv"))
            assertEquals(42_000L, submittedItems[2].second)
        } finally {
            vmStore.clear()
        }
    }

    @Test
    fun `AudioM3uParser leaves extensionless audio URLs empty instead of forcing m3u8`() {
        val m3u = """
            #EXTM3U
            #EXTINF:-1 tvg-chno="1" group-title="beIN SPORTS",beIN SPORTS 1
            http://audio.example.com/live/u1/p1/101
            #EXTINF:-1 tvg-chno="2" group-title="ALWAN",ALWAN 1
            http://audio.example.com/live/u1/p1/202.ts
            #EXTINF:-1 tvg-chno="3" group-title="beIN SPORTS",beIN SPORTS 3
            http://audio.example.com/live/u1/p1/303.m3u8
        """.trimIndent()

        val channels = AudioM3uParser.parse(
            input = ByteArrayInputStream(m3u.toByteArray(Charsets.UTF_8)),
            baseUrl = "https://panel.example.com/audio.m3u",
            dnsResolver = { arrayOf(InetAddress.getByAddress(byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34))) },
        )

        assertEquals(3, channels.size)
        val noExt = channels.first { it.number == "1" }
        val tsCh = channels.first { it.number == "2" }
        val hlsCh = channels.first { it.number == "3" }
        assertEquals("", noExt.containerExtension)
        assertEquals("ts", tsCh.containerExtension)
        assertEquals("m3u8", hlsCh.containerExtension)
    }

    @Test
    fun `ExternalAudioSyncPolicy enforces 30s stability threshold and capped in-place live refresh`() {
        assertFalse(ExternalAudioSyncPolicy.shouldResetRetryAfterStability(8_000L))
        assertFalse(ExternalAudioSyncPolicy.shouldResetRetryAfterStability(10_000L))
        assertFalse(ExternalAudioSyncPolicy.shouldResetRetryAfterStability(29_999L))
        assertTrue(ExternalAudioSyncPolicy.shouldResetRetryAfterStability(30_000L))

        assertTrue(ExternalAudioSyncPolicy.shouldRefreshLiveEndedInPlace(0, 2_000L))
        assertTrue(ExternalAudioSyncPolicy.shouldRefreshLiveEndedInPlace(1, 9_000L))
        assertFalse(ExternalAudioSyncPolicy.shouldRefreshLiveEndedInPlace(2, 10_000L))
        // Once > RAPID_LIVE_ENDED_WINDOW_MS passes cleanly, budget resets
        assertTrue(ExternalAudioSyncPolicy.shouldRefreshLiveEndedInPlace(2, 25_000L))
    }
}
