package com.liquidtv.app

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.test.core.app.ApplicationProvider
import com.liquidtv.app.data.addons.AddonContentRepository
import com.liquidtv.app.data.addons.SonixVideoStreamSelector
import com.liquidtv.app.data.addons.VideoStreamTier
import com.liquidtv.app.data.audio.ExternalAudioCatalogRepository
import com.liquidtv.app.data.remote.StremioAddonClient
import com.liquidtv.app.data.remote.StremioStreamItem
import com.liquidtv.app.domain.model.Category
import com.liquidtv.app.domain.model.Channel
import com.liquidtv.app.domain.model.ChannelEpgSummary
import com.liquidtv.app.domain.model.Country
import com.liquidtv.app.domain.model.DefaultAddonsRegistry
import com.liquidtv.app.domain.model.EpisodeItem
import com.liquidtv.app.domain.model.ExternalAudioCatalogResult
import com.liquidtv.app.domain.model.ExternalAudioChannel
import com.liquidtv.app.domain.model.Language
import com.liquidtv.app.domain.model.MediaType
import com.liquidtv.app.domain.model.PlaylistInfo
import com.liquidtv.app.domain.model.SeriesItem
import com.liquidtv.app.domain.model.StremioAddon
import com.liquidtv.app.domain.model.StremioCatalogDescriptor
import com.liquidtv.app.domain.model.Subscription
import com.liquidtv.app.domain.model.SubscriptionOrigin
import com.liquidtv.app.domain.model.UserPreferences
import com.liquidtv.app.domain.repository.ChannelRepository
import com.liquidtv.app.domain.repository.SubscriptionRepository
import com.liquidtv.app.domain.repository.UserPreferencesRepository
import com.liquidtv.app.player.ExternalAudioController
import com.liquidtv.app.player.ExternalAudioEngineState
import com.liquidtv.app.player.PlaybackTelemetryBus
import com.liquidtv.app.player.PlayerMediaHelper
import com.liquidtv.app.player.PlayerViewModel
import com.liquidtv.app.ui.navigation.Screen
import com.liquidtv.app.ui.navigation.encodeRouteArg
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.yield
import okhttp3.OkHttpClient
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
import java.lang.reflect.Proxy
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SonixPlaybackRootFixTest {

    private lateinit var context: Context
    private lateinit var server: MockWebServer
    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        context = ApplicationProvider.getApplicationContext()
        PlaybackTelemetryBus.resetForTesting()
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
        PlaybackTelemetryBus.resetForTesting()
        Dispatchers.resetMain()
    }

    // ------------------------------------------------------------------
    // 1. NavGraph ID Round-Trip (root cause of "تعذّر العثور على البث.")
    // ------------------------------------------------------------------

    @Test
    fun `route encoding preserves canonical SONIX VIDEO IDs with percent escapes, pipes, plus, spaces, ampersands, and Arabic after single Compose decode`() {
        val ids = listOf(
            "addon:org.stremio.sonix.video:tv:snxvid_4K%20TR%3A%20EUROSPORT%201%20HD|group:tr",
            "addon:org.stremio.sonix.video:tv:snxvid_SKY%20NEWS%20ARABIA|group:ar",
            "addon:org.stremio.sonix.video:tv:snxvid_HBO%2B|group:ar",
            "addon:org.stremio.sonix.video:tv:snxvid_KSA%7C%20KSA%20SPORTS%20%2B1|group:ar",
            "addon:org.stremio.sonix.video:tv:snxvid_A%26E|group:ar",
            "addon:org.stremio.sonix.video:tv:snxvid_RAW+PLUS SPACE&AMP/SLASH?Q=1#H|group:tr",
            "addon:org.stremio.sonix.video:tv:snxvid_الجزيرة%20مباشر|group:ar",
        )
        for (originalId in ids) {
            val route = Screen.Player.createRoute(originalId, MediaType.LIVE)
            val encodedSegment = route.removePrefix("player/").substringBefore("?mediaType=")
            // Simulate AndroidX Navigation's single Uri.decode() pass
            val singleDecoded = Uri.decode(encodedSegment)
            assertEquals("Canonical ID must survive single Navigation decode: $originalId", originalId, singleDecoded)
            assertFalse("encodeRouteArg must not emit raw '+' for spaces", encodedSegment.contains('+'))

            // Demonstrate that legacy double-decoding broke percent-escaped SONIX VIDEO IDs
            val doubleDecoded = URLDecoder.decode(singleDecoded, "UTF-8")
            if (originalId.contains("%20") || originalId.contains("%3A") || originalId.contains("+")) {
                assertTrue("Expected legacy double decode to corrupt ID: $originalId", doubleDecoded != originalId)
            }

            // Also verify encodeRouteArg directly
            assertEquals(originalId, Uri.decode(encodeRouteArg(originalId)))
        }
    }

    // ------------------------------------------------------------------
    // 2. AddonContentRepository lookup retention & stream resolution
    // ------------------------------------------------------------------

    @Test
    fun `getChannelById retains recently opened channel even after catalog refresh replaces list`() = runBlocking {
        val baseUrl = server.url("/").toString().trimEnd('/')
        val catalogVersion = AtomicInteger(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (catalogVersion.get() == 1) {
                    MockResponse().setResponseCode(200).setBody(
                        """{"metas":[{"id":"snxvid_SKY%20NEWS%20ARABIA|group:ar","type":"tv","name":"SKY NEWS ARABIA"}]}""",
                    )
                } else {
                    MockResponse().setResponseCode(200).setBody(
                        """{"metas":[{"id":"snxvid_OTHER%20CH|group:ar","type":"tv","name":"OTHER CH"}]}""",
                    )
                }
            }
        }
        val videoAddon = DefaultAddonsRegistry.defaultAddons
            .first { it.id == DefaultAddonsRegistry.SONIX_VIDEO_ADDON_ID }
            .copy(
                url = "$baseUrl/manifest.json",
                catalogs = listOf(StremioCatalogDescriptor("tv", "snxvid_tv_ar", "SONIX • Arabic")),
            )
        val repo = AddonContentRepository(
            InMemoryAddonPreferencesRepository(listOf(videoAddon)),
            StremioAddonClient(OkHttpClient(), context),
        )
        assertTrue(repo.refreshAll(force = true).isSuccess)
        val canonicalId = AddonContentRepository.buildContentItemId(
            videoAddon.id,
            "tv",
            "snxvid_SKY%20NEWS%20ARABIA|group:ar",
        )
        assertNotNull(repo.getChannelById(canonicalId))

        // Refresh returns different catalog; recently accessed channel must still resolve
        catalogVersion.set(2)
        assertTrue(repo.refreshAll(force = true).isSuccess)
        assertNotNull(repo.getChannelById(canonicalId))
    }

    @Test
    fun `resolvePlayableStreams distinguishes externalUrl-only promo items and preserves same-URL distinct-header streams across addons`() = runBlocking {
        val baseUrl = server.url("/").toString().trimEnd('/')
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.contains("snxvid_sonix_premium") -> MockResponse().setResponseCode(200).setBody(
                        """{"streams":[{"name":"PROMO","title":"Subscribe","externalUrl":"https://example.com/store"}]}""",
                    )
                    path.contains("/a1/stream/tv/") -> MockResponse().setResponseCode(200).setBody(
                        """{"streams":[{"name":"A1","url":"https://cdn.example.com/live/stream.m3u8","behaviorHints":{"filename":"live.m3u8","proxyHeaders":{"request":{"User-Agent":"AgentOne/1.0"}}}}]}""",
                    )
                    path.contains("/a2/stream/tv/") -> MockResponse().setResponseCode(200).setBody(
                        """{"streams":[{"name":"A2","url":"https://cdn.example.com/live/stream.m3u8","behaviorHints":{"proxyHeaders":{"request":{"User-Agent":"AgentTwo/2.0"}}}}]}""",
                    )
                    path.contains("/a3/stream/tv/") -> MockResponse().setResponseCode(500).setBody("server error")
                    else -> MockResponse().setResponseCode(200).setBody("""{"streams":[]}""")
                }
            }
        }
        val videoAddon = DefaultAddonsRegistry.defaultAddons
            .first { it.id == DefaultAddonsRegistry.SONIX_VIDEO_ADDON_ID }
            .copy(url = "$baseUrl/manifest.json")
        val addon1 = StremioAddon(
            id = "addon.one",
            name = "Addon One",
            url = "$baseUrl/a1/manifest.json",
            types = listOf("tv"),
            resources = listOf("stream"),
            enabled = true,
        )
        val addon2 = StremioAddon(
            id = "addon.two",
            name = "Addon Two",
            url = "$baseUrl/a2/manifest.json",
            types = listOf("tv"),
            resources = listOf("stream"),
            enabled = true,
        )
        val addon3Broken = StremioAddon(
            id = "addon.broken",
            name = "Addon Broken",
            url = "$baseUrl/a3/manifest.json",
            types = listOf("tv"),
            resources = listOf("stream"),
            enabled = true,
        )
        val repo = AddonContentRepository(
            InMemoryAddonPreferencesRepository(listOf(videoAddon, addon1, addon2, addon3Broken)),
            StremioAddonClient(OkHttpClient(), context),
        )

        val promoChannel = Channel(
            id = "addon:${videoAddon.id}:tv:snxvid_sonix_premium",
            subscriptionId = AddonContentRepository.ADDON_SOURCE_SUBSCRIPTION_ID,
            externalId = "snxvid_sonix_premium",
            mediaType = MediaType.LIVE,
            name = "PROMO",
            streamUrl = AddonContentRepository.buildAddonStreamPlaceholder("tv", videoAddon.id, "snxvid_sonix_premium"),
            addonId = videoAddon.id,
            addonItemId = "snxvid_sonix_premium",
            addonItemType = "tv",
        )
        val promoResult = repo.resolvePlayableStreams(promoChannel)
        assertTrue(promoResult.isFailure)
        assertTrue(promoResult.exceptionOrNull()?.message.orEmpty().contains("رابط خارجي"))

        val multiAddonChannel = Channel(
            id = "addon:addon.one:tv:ch_1",
            subscriptionId = AddonContentRepository.ADDON_SOURCE_SUBSCRIPTION_ID,
            externalId = "ch_1",
            mediaType = MediaType.LIVE,
            name = "Multi Addon CH",
            streamUrl = AddonContentRepository.buildAddonStreamPlaceholder("tv", "addon.one", "ch_1"),
            addonId = "addon.one",
            addonItemId = "ch_1",
            addonItemType = "tv",
        )
        val streams = repo.resolvePlayableStreams(multiAddonChannel).getOrThrow()
        assertEquals("Same URL with distinct headers across addons must both be kept", 2, streams.size)
        assertEquals("live.m3u8", streams[0].filename)
        assertEquals("AgentOne/1.0", streams[0].headers["User-Agent"])
        assertEquals("AgentTwo/2.0", streams[1].headers["User-Agent"])
    }

    // ------------------------------------------------------------------
    // 3. SonixVideoStreamSelector edge cases (extensionless, filename, unescaped query)
    // ------------------------------------------------------------------

    @Test
    fun `selector accepts extensionless URLs, uses filename hint, and tolerates unescaped query characters`() {
        val streams = listOf(
            StremioStreamItem(
                name = "Fallback",
                title = "Extensionless stream",
                url = "https://stream.example.com/live/channel123",
                filename = "channel123.m3u8",
            ),
            StremioStreamItem(
                name = "NoFreeze",
                title = "[⚡] Test (No-Freeze)",
                url = "https://proxy.example.com/live/manifest.m3u8?meta=a|b",
                headers = mapOf("User-Agent" to "UA"),
            ),
            StremioStreamItem(
                name = "Vavoo",
                title = "[🔓] 4K TR: EUROSPORT 1 HD (V2)",
                url = "http://31.43.191.202:8008/sunshine/v2/hls/index.m3u8",
            ),
            StremioStreamItem(
                name = "Vavoo",
                title = "[▶️] 4K TR: EUROSPORT 1 HD (Play3)",
                url = "https://vavoo.to/live2/play3/2078862937.m3u8",
            ),
        )
        val report = SonixVideoStreamSelector.rankStreams("Test", streams)
        assertEquals("Both V2 and Play3 must remain excluded", 2, report.excluded.size)
        assertEquals(2, report.ranked.size)
        assertEquals(VideoStreamTier.NO_FREEZE, report.ranked[0].tier)
        assertEquals("m3u8", SonixVideoStreamSelector.inferExplicitExtension(streams[0].url, streams[0].filename))
        assertEquals("hls", report.ranked[1].streamFormat)
    }

    // ------------------------------------------------------------------
    // 4. PlayerViewModel dynamic queue (>6 candidates), failover, retry, rapid switching
    // ------------------------------------------------------------------

    @Test
    fun `PlayerViewModel queues 15 candidates without cap, plays 7th after 6 fail and 11th after 10 fail with no intermediate error screen`() = runBlocking {
        for (failCount in listOf(6, 10)) {
            val totalStreams = 15
            val channel = makeAddonChannel("snxvid_CH_${failCount}|group:tr", "Channel $failCount")
            val streamList = (1..totalStreams).map { idx ->
                StremioStreamItem(
                    name = "Source$idx",
                    title = "Stream $idx",
                    url = "https://host$idx.example.com/live/s$idx.m3u8",
                    headers = mapOf("User-Agent" to "UA-$idx", "Referer" to "https://vavoo.to/"),
                )
            }
            val repo = FakePlaybackChannelRepo(
                channels = listOf(channel),
                streamsProvider = { Result.success(streamList) },
            )
            val harness = createFakePlayer()
            val (store, vm) = createViewModel(repo)
            try {
                vm.attachPlayerForTesting(harness.player)
                vm.loadItem(channel.id, MediaType.LIVE)
                yield()
                assertEquals(1, harness.submitted.size)
                assertEquals(streamList[0].url, harness.submitted[0].localConfiguration?.uri?.toString())
                assertEquals("UA-1", PlayerMediaHelper.extractHeaders(harness.submitted[0])["User-Agent"])

                for (i in 0 until failCount) {
                    val err = makeHttpError(502, url = streamList[i].url)
                    harness.listener?.onPlayerError(err)
                    yield()
                    assertFalse(
                        "Intermediate failover must NEVER show error screen (failed ${i + 1}/$failCount)",
                        vm.state.value.isError,
                    )
                }

                assertEquals(failCount + 1, harness.submitted.size)
                assertEquals(
                    "Expected candidate #${failCount + 1} to be submitted",
                    streamList[failCount].url,
                    harness.submitted.last().localConfiguration?.uri?.toString(),
                )
                assertEquals(
                    "UA-${failCount + 1}",
                    PlayerMediaHelper.extractHeaders(harness.submitted.last())["User-Agent"],
                )

                // Winning candidate becomes ready -> stops failover
                harness.playbackState = Player.STATE_READY
                harness.listener?.onPlaybackStateChanged(Player.STATE_READY)
                harness.listener?.onRenderedFirstFrame()
                yield()
                assertFalse(vm.state.value.isError)
                assertTrue(vm.state.value.hasRenderedFirstFrame)
                assertEquals(failCount + 1, harness.submitted.size)
            } finally {
                store.clear()
            }
        }
    }

    @Test
    fun `PlayerViewModel tries same-URL distinct-header candidates sequentially and re-resolves streams on retry`() = runBlocking {
        val channel = makeAddonChannel("snxvid_SAME_URL|group:ar", "Same URL CH")
        val resolveCalls = AtomicInteger(0)
        val streams = listOf(
            StremioStreamItem(
                name = "H1",
                url = "https://shared.example.com/live/index.m3u8",
                headers = mapOf("User-Agent" to "UA-One"),
            ),
            StremioStreamItem(
                name = "H2",
                url = "https://shared.example.com/live/index.m3u8",
                headers = mapOf("User-Agent" to "UA-Two"),
            ),
        )
        val repo = FakePlaybackChannelRepo(
            channels = listOf(channel),
            streamsProvider = {
                resolveCalls.incrementAndGet()
                Result.success(streams)
            },
        )
        val harness = createFakePlayer()
        val (store, vm) = createViewModel(repo, maxRetries = 0)
        try {
            vm.attachPlayerForTesting(harness.player)
            vm.loadItem(channel.id, MediaType.LIVE)
            yield()
            assertEquals(1, resolveCalls.get())
            assertEquals(1, harness.submitted.size)
            assertEquals("UA-One", PlayerMediaHelper.extractHeaders(harness.submitted[0])["User-Agent"])

            harness.listener?.onPlayerError(makeHttpError(403, url = streams[0].url))
            yield()
            assertEquals("Second same-URL candidate with distinct header must be tried", 2, harness.submitted.size)
            assertEquals("UA-Two", PlayerMediaHelper.extractHeaders(harness.submitted[1])["User-Agent"])
            assertFalse(vm.state.value.isError)

            harness.listener?.onPlayerError(makeHttpError(403, url = streams[1].url))
            yield()
            assertTrue("Terminal error must appear only after all candidates fail", vm.state.value.isError)

            // Retry must re-resolve fresh streams from addon repository
            vm.retry()
            yield()
            assertEquals("retry() must re-resolve fresh addon streams", 2, resolveCalls.get())
            assertFalse(vm.state.value.isError)
        } finally {
            store.clear()
        }
    }

    @Test
    fun `rapid channel switching cancels stale session so old stream resolution never overrides new channel`() = runBlocking {
        val chA = makeAddonChannel("snxvid_CH_A|group:ar", "Channel A")
        val chB = makeAddonChannel("snxvid_CH_B|group:ar", "Channel B")
        val gateA = CompletableDeferred<Result<List<StremioStreamItem>>>()
        val repo = FakePlaybackChannelRepo(
            channels = listOf(chA, chB),
            streamsProvider = { ch ->
                if (ch.id == chA.id) {
                    gateA.await()
                } else {
                    Result.success(
                        listOf(
                            StremioStreamItem(
                                name = "B1",
                                url = "https://b.example.com/live/b.m3u8",
                                headers = mapOf("User-Agent" to "UA-B"),
                            ),
                        ),
                    )
                }
            },
        )
        val harness = createFakePlayer()
        val (store, vm) = createViewModel(repo)
        try {
            vm.attachPlayerForTesting(harness.player)
            vm.loadItem(chA.id, MediaType.LIVE)
            yield()
            vm.loadItem(chB.id, MediaType.LIVE)
            yield()
            assertEquals(1, harness.submitted.size)
            assertEquals("https://b.example.com/live/b.m3u8", harness.submitted[0].localConfiguration?.uri?.toString())

            // Complete stale session A with failure -> must be ignored completely!
            gateA.complete(Result.failure(IllegalStateException("stale failure")))
            yield()
            assertEquals(1, harness.submitted.size)
            assertFalse(vm.state.value.isError)
            assertEquals(chB.id, vm.state.value.channel?.id)
        } finally {
            store.clear()
        }
    }

    @Test
    fun `MIME detection handles HLS, TS, MP4, MKV, and extensionless streams accurately`() {
        assertEquals(MimeTypes.APPLICATION_M3U8, PlayerMediaHelper.detectMimeType("https://a.example.com/live/manifest.m3u8?url=foo", null))
        assertEquals(MimeTypes.VIDEO_MP2T, PlayerMediaHelper.detectMimeType("https://a.example.com/live/123.ts", null))
        assertEquals(MimeTypes.VIDEO_MP4, PlayerMediaHelper.detectMimeType("https://a.example.com/movie/123.mp4", null))
        assertEquals(MimeTypes.VIDEO_MATROSKA, PlayerMediaHelper.detectMimeType("https://a.example.com/movie/123.mkv", null))
        assertNull(PlayerMediaHelper.detectMimeType("https://a.example.com/live/extensionless?ref=fake.m3u8", null))
        assertEquals(
            MimeTypes.APPLICATION_M3U8,
            PlayerMediaHelper.detectMimeType(
                "https://a.example.com/live/extensionless",
                SonixVideoStreamSelector.inferExplicitExtension("https://a.example.com/live/extensionless", "playlist.m3u8"),
            ),
        )
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun makeAddonChannel(rawId: String, name: String): Channel {
        val addonId = DefaultAddonsRegistry.SONIX_VIDEO_ADDON_ID
        return Channel(
            id = AddonContentRepository.buildContentItemId(addonId, "tv", rawId),
            subscriptionId = AddonContentRepository.ADDON_SOURCE_SUBSCRIPTION_ID,
            externalId = rawId,
            mediaType = MediaType.LIVE,
            name = name,
            streamUrl = AddonContentRepository.buildAddonStreamPlaceholder("tv", addonId, rawId),
            addonId = addonId,
            addonItemId = rawId,
            addonItemType = "tv",
        )
    }

    private fun makeHttpError(code: Int, url: String): PlaybackException {
        val dataSpec = DataSpec(Uri.parse(url))
        val cause = HttpDataSource.InvalidResponseCodeException(
            code,
            "HTTP $code",
            null,
            emptyMap(),
            dataSpec,
            ByteArray(0),
        )
        return PlaybackException(
            "HTTP $code",
            cause,
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
        )
    }

    private class FakePlayerHarness {
        val submitted = mutableListOf<MediaItem>()
        var currentMediaItem: MediaItem? = null
        var listener: Player.Listener? = null
        var playbackState: Int = Player.STATE_BUFFERING
        val player: Player = Proxy.newProxyInstance(
            Player::class.java.classLoader,
            arrayOf(Player::class.java),
        ) { _, method, args ->
            when (method.name) {
                "addListener" -> { listener = args?.firstOrNull() as? Player.Listener; Unit }
                "removeListener" -> { if (listener === args?.firstOrNull()) listener = null; Unit }
                "setMediaItem" -> {
                    val item = args?.firstOrNull() as? MediaItem
                    currentMediaItem = item
                    if (item != null) submitted += item
                    Unit
                }
                "getCurrentMediaItem" -> currentMediaItem
                "getPlaybackState" -> playbackState
                "isPlaying" -> playbackState == Player.STATE_READY
                "getPlayWhenReady" -> true
                "getCurrentPosition" -> 0L
                "getDuration" -> 0L
                "getBufferedPosition" -> 0L
                "getVolume" -> 1f
                "stop", "clearMediaItems", "prepare", "setPlayWhenReady", "setVolume", "pause", "play" -> Unit
                "getCurrentTracks" -> androidx.media3.common.Tracks.EMPTY
                "getTrackSelectionParameters" -> androidx.media3.common.TrackSelectionParameters.DEFAULT_WITHOUT_CONTEXT
                "getPlayerError" -> null
                "toString" -> "FakePlayerHarness"
                "hashCode" -> System.identityHashCode(this)
                "equals" -> args?.firstOrNull() === this
                else -> when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    java.lang.Float.TYPE -> 0f
                    java.lang.Double.TYPE -> 0.0
                    else -> null
                }
            }
        } as Player
    }

    private fun createFakePlayer(): FakePlayerHarness = FakePlayerHarness()

    private class FakePlaybackChannelRepo(
        private val channels: List<Channel>,
        private val streamsProvider: suspend (Channel) -> Result<List<StremioStreamItem>>,
    ) : ChannelRepository {
        override fun getAllChannels(): Flow<List<Channel>> = flowOf(channels)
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
        override suspend fun getChannelById(id: String): Channel? = channels.firstOrNull { it.id == id }
        override suspend fun getEpisodeById(episodeId: String): EpisodeItem? = null
        override suspend fun toggleFavorite(channelId: String) = Unit
        override suspend fun toggleSeriesFavorite(seriesId: String) = Unit
        override suspend fun recordWatch(channelId: String, positionMs: Long, durationMs: Long) = Unit
        override suspend fun recordEpisodeWatch(episodeId: String, positionMs: Long, durationMs: Long) = Unit
        override suspend fun updateResumePosition(itemId: String, mediaType: MediaType, positionMs: Long) = Unit
        override fun observeChannelEpg(channel: Channel): Flow<ChannelEpgSummary> = flowOf(ChannelEpgSummary())
        override suspend fun fetchShortEpgIfNeeded(channel: Channel): ChannelEpgSummary = ChannelEpgSummary()
        override suspend fun resolveAddonStreams(channel: Channel): Result<List<StremioStreamItem>> = streamsProvider(channel)
        override suspend fun refreshPlaylists(): Result<Unit> = Result.success(Unit)
        override suspend fun clearWatchHistory() = Unit
        override fun getPlaylistInfo(): Flow<PlaylistInfo> = flowOf(PlaylistInfo())
    }

    private fun createViewModel(
        channelRepo: ChannelRepository,
        maxRetries: Int = 3,
    ): Pair<ViewModelStore, PlayerViewModel> {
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
            override suspend fun getDecryptedXtreamPassword(subscriptionId: String) = "secret"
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
}
