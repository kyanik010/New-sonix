package com.liquidtv.app

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.source.UnrecognizedInputFormatException
import androidx.test.core.app.ApplicationProvider
import com.liquidtv.app.data.audio.AddonStreamProbeVerdict
import com.liquidtv.app.data.audio.AudioSourceClassifier
import com.liquidtv.app.data.audio.DefaultAddonAudioCatalogRepository
import com.liquidtv.app.data.audio.ExternalAudioCatalogRepository
import com.liquidtv.app.data.audio.MediaStreamAudioInspector
import com.liquidtv.app.data.audio.OkHttpAddonStreamProbe
import com.liquidtv.app.data.audio.SegmentAudioStatus
import com.liquidtv.app.data.datastore.UserPreferencesDataStore
import com.liquidtv.app.data.remote.StremioAddonClient
import com.liquidtv.app.data.remote.StremioStreamItem
import com.liquidtv.app.domain.model.AddonSource
import com.liquidtv.app.domain.model.AudioBrandFilter
import com.liquidtv.app.domain.model.AudioChannelBrand
import com.liquidtv.app.domain.model.Channel
import com.liquidtv.app.domain.model.ExternalAudioCatalogResult
import com.liquidtv.app.domain.model.ExternalAudioChannel
import com.liquidtv.app.domain.model.ExternalAudioSourceType
import com.liquidtv.app.domain.model.ExternalAudioStatus
import com.liquidtv.app.domain.model.ExternalAudioStreamCandidate
import com.liquidtv.app.domain.model.MediaType
import com.liquidtv.app.domain.model.StremioAddon
import com.liquidtv.app.domain.model.SonixAddonControlState
import com.liquidtv.app.player.AudioFailureCategory
import com.liquidtv.app.player.ExternalAudioController
import com.liquidtv.app.player.ExternalAudioEngineState
import com.liquidtv.app.player.Media3ExternalAudioController
import com.liquidtv.app.player.PlayerMediaHelper
import com.liquidtv.app.player.PlayerViewModel
import org.robolectric.Shadows
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AudioAddonsIntegrationTest {

    private lateinit var context: Context
    private val server = MockWebServer()
    private val testDispatcher = UnconfinedTestDispatcher()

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

    @Test
    fun `isAddonBeinSportsChannel includes all beIN SPORTS tiers and strictly rejects non-sports channels`() {
        // Included sports variants
        assertTrue(AudioSourceClassifier.isAddonBeinSportsChannel("BEIN SPORTS 1 HD", listOf("Sport")))
        assertTrue(AudioSourceClassifier.isAddonBeinSportsChannel("BEIN SPORTS 2 4K", listOf("Sport")))
        assertTrue(AudioSourceClassifier.isAddonBeinSportsChannel("BEIN SPORTS MAX 1 FHD", listOf("Sport")))
        assertTrue(AudioSourceClassifier.isAddonBeinSportsChannel("BEIN SPORTS ENGLISH 1", listOf("Sport")))
        assertTrue(AudioSourceClassifier.isAddonBeinSportsChannel("BEIN SPORTS 3 SD (BACKUP)", listOf("Sport")))
        assertTrue(AudioSourceClassifier.isAddonBeinSportsChannel("BEIN PREMUIM1 FHD", emptyList()))
        assertTrue(AudioSourceClassifier.isAddonBeinSportsChannel("BEIN AFC1 HD", emptyList()))

        // Strictly rejected non-sports channels even though name starts with BEIN
        assertFalse(AudioSourceClassifier.isAddonBeinSportsChannel("BEIN SPORTS NEWS HD", listOf("News")))
        assertFalse(AudioSourceClassifier.isAddonBeinSportsChannel("BEIN SPORTS NEWS HD", emptyList()))
        assertFalse(AudioSourceClassifier.isAddonBeinSportsChannel("BEIN MOVIES 1 HD", listOf("Movies")))
        assertFalse(AudioSourceClassifier.isAddonBeinSportsChannel("BEIN BOX OFFICE 1 FHD", emptyList()))
        assertFalse(AudioSourceClassifier.isAddonBeinSportsChannel("BEIN DRAMA HD", emptyList()))
        assertFalse(AudioSourceClassifier.isAddonBeinSportsChannel("BEIN SERIES 1 HD", emptyList()))
        assertFalse(AudioSourceClassifier.isAddonBeinSportsChannel("BEIN JEEM HD", listOf("Kids")))
        assertFalse(AudioSourceClassifier.isAddonBeinSportsChannel("BEIN BARAEM", emptyList()))
        assertFalse(AudioSourceClassifier.isAddonBeinSportsChannel("BEIN BOOMERANG HD", emptyList()))
        assertFalse(AudioSourceClassifier.isAddonBeinSportsChannel("BEIN GOURMET HD", emptyList()))
        assertFalse(AudioSourceClassifier.isAddonBeinSportsChannel("BEIN DOCUMENTARY HD", listOf("Documentary")))
        assertFalse(AudioSourceClassifier.isAddonBeinSportsChannel("BEIN AMC HD", emptyList()))
        assertFalse(AudioSourceClassifier.isAddonBeinSportsChannel("BEIN FOX LIFE", emptyList()))
        assertFalse(AudioSourceClassifier.isAddonBeinSportsChannel("BEIN", emptyList()))
        assertFalse(AudioSourceClassifier.isAddonBeinSportsChannel("SSC SPORTS 1 HD", listOf("Sport")))
    }

    @Test
    fun `AudioSourceClassifier isolates M3U and ADDON sources across filters`() {
        val m3uBein = ExternalAudioChannel(
            id = "http://m3u.example/bein1.m3u8",
            name = "beIN SPORTS 1 HD",
            number = "1",
            streamUrl = "http://m3u.example/bein1.m3u8",
            brand = AudioChannelBrand.BEIN_SPORTS,
            categoryName = "beIN",
            sourceType = ExternalAudioSourceType.M3U,
        )
        val m3uAlwan = ExternalAudioChannel(
            id = "http://m3u.example/alwan1.m3u8",
            name = "ALWAN 1 HD",
            number = "2",
            streamUrl = "http://m3u.example/alwan1.m3u8",
            brand = AudioChannelBrand.ALWAN,
            categoryName = "ALWAN",
            sourceType = ExternalAudioSourceType.M3U,
        )
        val addonBein = ExternalAudioChannel(
            id = "addon:org.stremio.vavoo.clean:vavoo_1",
            name = "BEIN SPORTS 1 4K",
            number = "1",
            streamUrl = "",
            brand = AudioChannelBrand.BEIN_SPORTS,
            categoryName = "Audio Addons • Arabia",
            sourceType = ExternalAudioSourceType.ADDON,
            addonId = "org.stremio.vavoo.clean",
            addonItemId = "vavoo_BEIN%20SPORTS%201%204K|group:ar",
        )
        val combined = listOf(m3uBein, m3uAlwan, addonBein)

        assertEquals(listOf(m3uBein.id), AudioSourceClassifier.filterChannels(combined, AudioBrandFilter.BEIN_SPORTS, "").map { it.id })
        assertEquals(listOf(m3uAlwan.id), AudioSourceClassifier.filterChannels(combined, AudioBrandFilter.ALWAN, "").map { it.id })
        assertEquals(listOf(addonBein.id), AudioSourceClassifier.filterChannels(combined, AudioBrandFilter.AUDIO_ADDONS, "").map { it.id })
        assertEquals(3, AudioSourceClassifier.filterChannels(combined, AudioBrandFilter.ALL, "").size)
    }

    @Test
    fun `DefaultAddonAudioCatalogRepository respects cfg prefix, filters Arabia sports, probes HLS and TS audio, avoids notWebReady penalty, and ranks direct sources first`() = runTest {
        val baseUrl = server.url("/").toString().trimEnd('/')
        val catalogRequests = AtomicInteger(0)
        val tsWithAacAudio = buildTestMpegTsPacketPair(includeAudio = true)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path == "/cfg-ar/manifest.json" -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "id": "org.stremio.vavoo.clean",
                          "name": "SONIX ADDONS",
                          "version": "5.1.0",
                          "types": ["tv"],
                          "resources": ["catalog", "meta", "stream"],
                          "catalogs": [
                            { "type": "tv", "id": "vavoo_tv_fr", "name": "France" },
                            { "type": "tv", "id": "vavoo_tv_ar", "name": "Arabia" }
                          ]
                        }
                        """.trimIndent(),
                    )
                    path == "/cfg-ar/catalog/tv/vavoo_tv_ar.json" -> {
                        catalogRequests.incrementAndGet()
                        MockResponse().setResponseCode(200).setBody(
                            """
                            {
                              "metas": [
                                { "id": "vavoo_BEIN%20SPORTS%201%20HD|group:ar", "type": "tv", "name": "BEIN SPORTS 1 HD", "genres": ["Sport"] },
                                { "id": "vavoo_BEIN%20PREMUIM1%20FHD|group:ar", "type": "tv", "name": "BEIN PREMUIM1 FHD" },
                                { "id": "vavoo_BEIN%20MOVIES%201|group:ar", "type": "tv", "name": "BEIN MOVIES 1", "genres": ["Movies"] },
                                { "id": "vavoo_BEIN%20SPORTS%20NEWS|group:ar", "type": "tv", "name": "BEIN SPORTS NEWS HD", "genres": ["News"] },
                                { "id": "vavoo_BEIN%20JEEM%20HD|group:ar", "type": "tv", "name": "BEIN JEEM HD" },
                                { "id": "vavoo_BEIN%20DRAMA%20HD|group:ar", "type": "tv", "name": "BEIN DRAMA HD" },
                                { "id": "vavoo_BEIN%20GOURMET%20HD|group:ar", "type": "tv", "name": "BEIN GOURMET HD" }
                              ]
                            }
                            """.trimIndent(),
                        )
                    }
                    path.startsWith("/cfg-ar/stream/tv/") -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "streams": [
                            {
                              "name": "NoFreeze",
                              "title": "[⚡] BEIN SPORTS 1 HD (No-Freeze)",
                              "url": "$baseUrl/live/manifest.m3u8?url=https%3A%2F%2Fvavoo.to%2Fvavoo-iptv%2Fplay%2F123",
                              "behaviorHints": { "isLive": true }
                            },
                            {
                              "name": "Vavoo",
                              "title": "[🏠] BEIN SPORTS 1 HD (Clean)",
                              "url": "$baseUrl/sunshine/token/hls/index.m3u8",
                              "behaviorHints": {
                                "isLive": true,
                                "notWebReady": true,
                                "proxyHeaders": { "request": { "User-Agent": "VAVOO/2.6", "Referer": "https://vavoo.to/" } }
                              }
                            },
                            {
                              "name": "Vavoo",
                              "title": "[🏠] BEIN SPORTS 1 HD (Play3)",
                              "url": "$baseUrl/live2/play3/999.m3u8",
                              "behaviorHints": {
                                "isLive": true,
                                "notWebReady": true,
                                "proxyHeaders": { "request": { "User-Agent": "VAVOO/2.6" } }
                              }
                            }
                          ]
                        }
                        """.trimIndent(),
                    )
                    path == "/sunshine/token/hls/index.m3u8" -> {
                        if (request.getHeader("User-Agent") != "VAVOO/2.6") {
                            MockResponse().setResponseCode(403)
                        } else {
                            MockResponse().setResponseCode(200).setBody("#EXTM3U\n#EXTINF:4.0,\n$baseUrl/seg/audio_ok.ts\n")
                        }
                    }
                    path == "/live2/play3/999.m3u8" -> MockResponse().setResponseCode(200).setBody(
                        "#EXTM3U\n#EXTINF:4.0,\n$baseUrl/seg/audio_ok.ts\n",
                    )
                    path.startsWith("/live/manifest.m3u8") -> MockResponse().setResponseCode(200).setBody(
                        "#EXTM3U\n#EXTINF:4.0,\n$baseUrl/seg/audio_ok.ts\n",
                    )
                    path == "/seg/audio_ok.ts" -> MockResponse().setResponseCode(200)
                        .setBody(okio.Buffer().write(tsWithAacAudio))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val installedAddon = StremioAddon(
            id = "org.stremio.vavoo.clean",
            name = "SONIX ADDONS",
            version = "5.1.0",
            url = "$baseUrl/cfg-ar/manifest.json",
            types = listOf("tv"),
            resources = listOf("catalog", "meta", "stream"),
            enabled = true,
            source = AddonSource.CUSTOM,
            catalogs = emptyList(),
        )
        val addonRepo = InMemoryAddonPreferencesRepository(
            initialAddons = listOf(installedAddon),
        )
        val client = StremioAddonClient(OkHttpClient(), context)
        val probe = com.liquidtv.app.data.audio.OkHttpAddonStreamProbe(
            okHttpClient = OkHttpClient(),
            allowLoopbackForTesting = true,
            probeBudgetMs = 2_500L,
        )
        var nowMs = 1_000_000L
        val audioAddonRepo = DefaultAddonAudioCatalogRepository(addonRepo, client, probe) { nowMs }

        val outcome1 = audioAddonRepo.loadCatalog(forceRefresh = false)
        assertTrue(outcome1.addonInstalled)
        assertTrue(outcome1.addonEnabled)
        assertEquals(2, outcome1.channels.size)
        assertEquals(listOf("BEIN SPORTS 1 HD", "BEIN PREMUIM1 FHD"), outcome1.channels.map { it.name })
        assertEquals(1, catalogRequests.get())

        val outcome2 = audioAddonRepo.loadCatalog(forceRefresh = false)
        assertTrue(outcome2.fromCache)
        assertEquals(1, catalogRequests.get())

        val outcome3 = audioAddonRepo.loadCatalog(forceRefresh = true)
        assertFalse(outcome3.fromCache)
        assertEquals(2, catalogRequests.get())

        // Only Clean and NoFreeze are permitted; Play3/V2/Proxy are strictly blocked, and Clean ranks ahead of NoFreeze even when notWebReady=true
        val resolved = audioAddonRepo.resolveStreamForChannel(outcome1.channels.first()).getOrThrow()
        assertFalse(resolved.streamUrl.contains("/live/manifest.m3u8"))
        assertEquals("Clean", resolved.activeSourceLabel)
        assertEquals("VAVOO/2.6", resolved.httpHeaders["User-Agent"])
        assertEquals(1, resolved.fallbackCandidates.size)
        assertTrue(resolved.fallbackCandidates.any { it.url.contains("/live/manifest.m3u8") })
        assertFalse(resolved.fallbackCandidates.any { it.url.contains("/live2/play3/") })

        // Media3 candidate builder preserves ONLY allowed ADDON candidates (Clean + NoFreeze) without duplicate autoSniff entries
        val media3Controller = Media3ExternalAudioController(context, OkHttpClient())
        val media3Candidates = media3Controller.buildAudioCandidatesForTesting(resolved)
        assertEquals(2, media3Candidates.size)
        assertEquals(listOf("Clean", "NoFreeze"), media3Candidates.map { it.sourceLabel })
        assertEquals(media3Candidates.map { it.url }.distinct().size, media3Candidates.size)
        assertFalse(media3Candidates.any { it.url.contains("/live2/play3/") })
        assertFalse(media3Candidates.any { it.url.contains("/live/manifest.ts") })
    }

    @Test
    fun `PlayerViewModel wires Audio Addons, resolves stream before attach, keeps primary video unmuted until PCM, and detaches on disable or removal`() = runBlocking {
        val baseUrl = server.url("/").toString().trimEnd('/')
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path == "/catalog/tv/vavoo_tv_ar.json" -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "metas": [
                            { "id": "vavoo_BEIN%20SPORTS%201%20HD|group:ar", "type": "tv", "name": "BEIN SPORTS 1 HD", "genres": ["Sport"] }
                          ]
                        }
                        """.trimIndent(),
                    )
                    path.startsWith("/stream/tv/") -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "streams": [
                            {
                              "name": "NoFreeze",
                              "title": "[⚡] BEIN SPORTS 1 HD (No-Freeze)",
                              "url": "$baseUrl/live/manifest.m3u8?url=https%3A%2F%2Fvavoo.to%2Fvavoo-iptv%2Fplay%2F456",
                              "behaviorHints": { "isLive": true }
                            }
                          ]
                        }
                        """.trimIndent(),
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val m3uBein = ExternalAudioChannel(
            id = "http://m3u.test/bein1.m3u8",
            name = "M3U beIN 1",
            number = "1",
            streamUrl = "http://m3u.test/bein1.m3u8",
            brand = AudioChannelBrand.BEIN_SPORTS,
            categoryName = "beIN",
            sourceType = ExternalAudioSourceType.M3U,
        )
        val m3uRepo = object : ExternalAudioCatalogRepository {
            override fun peekCached() = ExternalAudioCatalogResult(channels = listOf(m3uBein))
            override suspend fun loadCached() = ExternalAudioCatalogResult(channels = listOf(m3uBein))
            override suspend fun syncFromPanel(forceRefresh: Boolean) = ExternalAudioCatalogResult(channels = listOf(m3uBein))
        }

        var primaryVolume = 1.0f
        val fakePlayer = Proxy.newProxyInstance(
            Player::class.java.classLoader,
            arrayOf(Player::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getCurrentPosition" -> 1_000L
                "getDuration" -> 0L
                "isPlaying" -> true
                "getPlayWhenReady" -> true
                "getPlaybackState" -> Player.STATE_READY
                "getCurrentTracks" -> Tracks.EMPTY
                "getVolume" -> primaryVolume
                "setVolume" -> {
                    primaryVolume = args?.get(0) as Float
                    Unit
                }
                else -> when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    Float::class.javaPrimitiveType -> 1.0f
                    else -> null
                }
            }
        } as Player

        val attachedChannels = mutableListOf<ExternalAudioChannel>()
        var detachCount = 0
        val engineFlow = MutableStateFlow(ExternalAudioEngineState())
        val fakeAudioCtrl = object : ExternalAudioController {
            override val engineState: StateFlow<ExternalAudioEngineState> = engineFlow.asStateFlow()
            override fun startSession() {}
            override fun attach(
                channel: ExternalAudioChannel,
                initialVideoPositionMs: Long,
                isVideoLive: Boolean,
                initialOffsetMs: Long,
                volumePercent: Int,
                loudnessBoostEnabled: Boolean,
                startPaused: Boolean,
            ) {
                attachedChannels += channel
                engineFlow.value = ExternalAudioEngineState(
                    channelId = channel.id,
                    status = ExternalAudioStatus.CONNECTING,
                    isPcmVerified = false,
                )
            }
            override fun pause() {}
            override fun resume() {}
            override fun setVolumePercent(percent: Int) {}
            override fun setLoudnessBoostEnabled(enabled: Boolean) {}
            override fun applySyncOffset(offsetMs: Long, videoPositionMs: Long, isVideoLive: Boolean) {}
            override fun syncWithVideoPosition(videoPositionMs: Long, isVideoLive: Boolean, videoLiveOffsetMs: Long, forceSeek: Boolean) {}
            override fun detach() {
                detachCount++
                engineFlow.value = ExternalAudioEngineState()
            }
            override fun release() {}
        }

        val installedAddon = StremioAddon(
            id = "org.stremio.vavoo.clean",
            name = "SONIX ADDONS",
            version = "5.1.0",
            url = "$baseUrl/manifest.json",
            types = listOf("tv"),
            resources = listOf("catalog", "meta", "stream"),
            enabled = true,
            source = AddonSource.CUSTOM,
            catalogs = listOf(com.liquidtv.app.domain.model.StremioCatalogDescriptor("tv", "vavoo_tv_ar", "Arabia")),
        )
        val addonPrefs = InMemoryAddonPreferencesRepository(initialAddons = listOf(installedAddon))
        val client = StremioAddonClient(OkHttpClient(), context)
        val audioAddonRepo = DefaultAddonAudioCatalogRepository(addonPrefs, client)

        val primaryChannel = Channel(
            id = "ch-live-1",
            subscriptionId = "sub-1",
            externalId = "1",
            mediaType = MediaType.LIVE,
            name = "Match Live",
            streamUrl = "http://primary.test/live/1.m3u8",
        )
        val channelRepo = object : AddonTestChannelRepository() {
            override suspend fun getChannelById(id: String): Channel = primaryChannel
        }

        val store = ViewModelStore()
        val vm = ViewModelProvider(
            store,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
                    return PlayerViewModel(
                        channelRepository = channelRepo,
                        userPreferencesRepository = UserPreferencesDataStore(context),
                        addonPreferencesRepository = addonPrefs,
                        stremioAddonClient = client,
                        subscriptionRepository = AddonTestSubscriptionRepository(),
                        externalAudioCatalogRepository = m3uRepo,
                        addonAudioCatalogRepository = audioAddonRepo,
                        externalAudioController = fakeAudioCtrl,
                        context = context,
                    ) as T
                }
            },
        )[PlayerViewModel::class.java]

        vm.attachPlayerForTesting(fakePlayer)
        vm.loadItem("ch-live-1", MediaType.LIVE)
        vm.openExternalAudioSheet()

        // Wait until addon channels load
        val deadline = System.currentTimeMillis() + 5_000L
        while (vm.state.value.externalAudio.addonChannels.isEmpty() && System.currentTimeMillis() < deadline) {
            kotlinx.coroutines.delay(20L)
        }
        assertEquals(1, vm.state.value.externalAudio.addonChannels.size)
        assertEquals(1, vm.state.value.externalAudio.channels.size) // M3U stays cleanly isolated

        val addonCh = vm.state.value.externalAudio.addonChannels.first()
        vm.selectExternalAudioChannel(addonCh)
        val attachDeadline = System.currentTimeMillis() + 5_000L
        while (attachedChannels.isEmpty() && System.currentTimeMillis() < attachDeadline) {
            kotlinx.coroutines.delay(20L)
        }
        assertNotNull(attachedChannels.firstOrNull())
        assertTrue(attachedChannels.first().streamUrl.contains("/live/manifest.m3u8"))
        // Primary video stays unmuted before PCM verification
        assertEquals(1.0f, primaryVolume, 0.001f)

        // Simulate PCM verification -> primary mutes
        engineFlow.value = ExternalAudioEngineState(
            channelId = addonCh.id,
            status = ExternalAudioStatus.ACTIVE,
            isPcmVerified = true,
        )
        kotlinx.coroutines.delay(30L)
        assertEquals(0.0f, primaryVolume, 0.001f)

        // Disable SONIX ADDONS -> automatically detaches, unmutes primary, hides addon channels
        addonPrefs.applySonixAddonControl(
            SonixAddonControlState(
                manifestUrl = "$baseUrl/manifest.json",
                isEnabled = false,
                revision = 2L,
            ),
        )
        kotlinx.coroutines.delay(50L)
        assertTrue(detachCount >= 1)
        assertEquals(1.0f, primaryVolume, 0.001f)
        assertTrue(vm.state.value.externalAudio.addonChannels.isEmpty())
        assertFalse(vm.state.value.externalAudio.addonAudioEnabled)

        // Re-enable -> channels restore automatically when sheet is open
        addonPrefs.applySonixAddonControl(
            SonixAddonControlState(
                manifestUrl = "$baseUrl/manifest.json",
                isEnabled = true,
                revision = 3L,
            ),
        )
        val restoreDeadline = System.currentTimeMillis() + 5_000L
        while (vm.state.value.externalAudio.addonChannels.isEmpty() && System.currentTimeMillis() < restoreDeadline) {
            kotlinx.coroutines.delay(20L)
        }
        assertEquals(1, vm.state.value.externalAudio.addonChannels.size)

        store.clear()
    }

    @Test
    fun `MediaStreamAudioInspector distinguishes audio-bearing PMT, video-only PMT, and fake HTML error payloads`() {
        val validTs = buildTestMpegTsPacketPair(includeAudio = true)
        val audioResult = MediaStreamAudioInspector.inspectSegmentBytes(validTs)
        assertEquals(SegmentAudioStatus.AUDIO_CONFIRMED, audioResult.kind)
        assertEquals("aac-adts", audioResult.codecHint)

        val videoOnlyTs = buildTestMpegTsPacketPair(includeAudio = false)
        val videoOnlyResult = MediaStreamAudioInspector.inspectSegmentBytes(videoOnlyTs)
        assertEquals(SegmentAudioStatus.VIDEO_ONLY_NO_AUDIO, videoOnlyResult.kind)

        val htmlError = "<!DOCTYPE html><html><body>502 Bad Gateway</body></html>".toByteArray(Charsets.UTF_8)
        val htmlResult = MediaStreamAudioInspector.inspectSegmentBytes(htmlError)
        assertEquals(SegmentAudioStatus.NOT_MEDIA, htmlResult.kind)
    }

    @Test
    fun `OkHttpAddonStreamProbe rejects HTTP 200 HTML and video-only streams, selects NoFreeze when Clean fails, and filters out Play3 V2 Proxy`() = runTest {
        val baseUrl = server.url("/").toString().trimEnd('/')
        val validTs = buildTestMpegTsPacketPair(includeAudio = true)
        val videoOnlyTs = buildTestMpegTsPacketPair(includeAudio = false)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path == "/proxy/dead.m3u8" -> MockResponse().setResponseCode(502).setBody("Bad Gateway")
                    path == "/clean/video_only.m3u8" -> MockResponse().setResponseCode(200)
                        .setBody("#EXTM3U\n#EXTINF:4.0,\n$baseUrl/seg/video_only.ts\n")
                    path == "/seg/video_only.ts" -> MockResponse().setResponseCode(200)
                        .setBody(okio.Buffer().write(videoOnlyTs))
                    path == "/live/manifest.m3u8" -> {
                        if (request.getHeader("User-Agent") == "VAVOO/2.6" &&
                            request.getHeader("Referer") == "https://vavoo.to/"
                        ) {
                            MockResponse().setResponseCode(200)
                                .setBody("#EXTM3U\n#EXTINF:4.0,\n$baseUrl/seg/valid_audio.ts\n")
                        } else {
                            MockResponse().setResponseCode(403)
                        }
                    }
                    path == "/seg/valid_audio.ts" -> MockResponse().setResponseCode(200)
                        .setBody(okio.Buffer().write(validTs))
                    path == "/live2/play3/working.m3u8" -> MockResponse().setResponseCode(200)
                        .setBody("#EXTM3U\n#EXTINF:4.0,\n$baseUrl/seg/valid_audio.ts\n")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val probe = OkHttpAddonStreamProbe(
            okHttpClient = OkHttpClient(),
            allowLoopbackForTesting = true,
            probeBudgetMs = 2_500L,
        )
        val items = listOf(
            StremioStreamItem(name = "Proxy", title = "[P] (Proxy)", url = "$baseUrl/proxy/dead.m3u8"),
            StremioStreamItem(name = "Vavoo", title = "[🏠] (Clean)", url = "$baseUrl/clean/video_only.m3u8", notWebReady = true),
            StremioStreamItem(
                name = "NoFreeze",
                title = "[⚡] (No-Freeze)",
                url = "$baseUrl/live/manifest.m3u8",
                notWebReady = true,
                headers = mapOf("User-Agent" to "VAVOO/2.6", "Referer" to "https://vavoo.to/"),
            ),
            StremioStreamItem(
                name = "Vavoo",
                title = "[🏠] (Play3)",
                url = "$baseUrl/live2/play3/working.m3u8",
                notWebReady = true,
            ),
        )

        val outcome = probe.evaluateAndOrder(items)
        val winner = outcome.orderedResults.first()
        assertEquals("NoFreeze", winner.kind.label)
        assertEquals(AddonStreamProbeVerdict.VERIFIED_AUDIO, winner.verdict)
        assertTrue(outcome.orderedResults.any { it.kind.label == "Clean" && it.verdict == AddonStreamProbeVerdict.NO_AUDIO_TRACK })
        assertTrue(outcome.orderedResults.none { it.kind.label in setOf("Play3", "V2", "Proxy", "Direct") })
        assertEquals(null, outcome.failureMessageAr)
    }

    @Test
    fun `DefaultAddonAudioCatalogRepository passes candidate to Media3 without pre-gate rejection, Media3 surfaces real 403 error, and forceRefresh bypasses cache`() = runBlocking {
        val baseUrl = server.url("/").toString().trimEnd('/')
        val validTs = buildTestMpegTsPacketPair(includeAudio = true)
        val streamHits = AtomicInteger(0)
        var serveWorkingAfterRefresh = false

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/stream/tv/") -> {
                        streamHits.incrementAndGet()
                        if (!serveWorkingAfterRefresh) {
                            MockResponse().setResponseCode(200).setBody(
                                """{"streams":[{"name":"Vavoo","title":"(Clean)","url":"$baseUrl/dead/403.m3u8","behaviorHints":{"notWebReady":true,"proxyHeaders":{"request":{"User-Agent":"VAVOO/2.6"}}}}]}""",
                            )
                        } else {
                            MockResponse().setResponseCode(200).setBody(
                                """{"streams":[{"name":"NoFreeze","title":"(No-Freeze)","url":"$baseUrl/ok/nofreeze.m3u8","behaviorHints":{"notWebReady":true,"proxyHeaders":{"request":{"User-Agent":"VAVOO/2.6"}}}}]}""",
                            )
                        }
                    }
                    path == "/dead/403.m3u8" -> MockResponse().setResponseCode(403)
                    path == "/ok/nofreeze.m3u8" -> MockResponse().setResponseCode(200).setBody("#EXTM3U\n#EXTINF:4.0,\n$baseUrl/seg/ok.ts\n")
                    path == "/seg/ok.ts" -> MockResponse().setResponseCode(200).setBody(okio.Buffer().write(validTs))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val installedAddon = StremioAddon(
            id = "org.stremio.vavoo.clean",
            name = "SONIX ADDONS",
            version = "5.1.0",
            url = "$baseUrl/manifest.json",
            types = listOf("tv"),
            resources = listOf("catalog", "meta", "stream"),
            enabled = true,
            source = AddonSource.CUSTOM,
        )
        val addonRepo = InMemoryAddonPreferencesRepository(listOf(installedAddon))
        val client = StremioAddonClient(OkHttpClient(), context)
        val probe = OkHttpAddonStreamProbe(OkHttpClient(), allowLoopbackForTesting = true, probeBudgetMs = 2_000L)
        var nowMs = 5_000_000L
        val repo = DefaultAddonAudioCatalogRepository(addonRepo, client, probe) { nowMs }

        val ch = ExternalAudioChannel(
            id = "addon:org.stremio.vavoo.clean:vavoo_1",
            name = "BEIN SPORTS 1 HD",
            number = "1",
            streamUrl = "",
            brand = AudioChannelBrand.BEIN_SPORTS,
            categoryName = "Audio Addons • Arabia",
            sourceType = ExternalAudioSourceType.ADDON,
            addonId = "org.stremio.vavoo.clean",
            addonItemId = "vavoo_1",
        )

        // Repository must NOT block or reject on 403 probe result; candidate must reach Media3 immediately.
        val initialRes = repo.resolveStreamForChannel(ch, forceRefresh = false)
        assertTrue(initialRes.isSuccess)
        val initialChannel = initialRes.getOrThrow()
        assertEquals("Clean", initialChannel.activeSourceLabel)

        val controller = Media3ExternalAudioController(context, OkHttpClient(), allowLoopbackForTesting = true)
        controller.attach(
            channel = initialChannel,
            initialVideoPositionMs = 0L,
            isVideoLive = true,
            initialOffsetMs = 0L,
            volumePercent = 100,
            loudnessBoostEnabled = false,
            startPaused = true,
        )
        val deadline = System.currentTimeMillis() + 8_000L
        val mainLooper = Shadows.shadowOf(Looper.getMainLooper())
        while (controller.engineState.value.status != ExternalAudioStatus.ERROR && System.currentTimeMillis() < deadline) {
            mainLooper.idleFor(50L, java.util.concurrent.TimeUnit.MILLISECONDS)
            Thread.sleep(15L)
        }
        mainLooper.idle()
        assertEquals(ExternalAudioStatus.ERROR, controller.engineState.value.status)
        assertTrue(controller.engineState.value.errorMessage.orEmpty().contains("403"))
        controller.release()
        mainLooper.idle()

        serveWorkingAfterRefresh = true
        val okRes1 = repo.resolveStreamForChannel(ch, forceRefresh = true)
        assertTrue(okRes1.isSuccess)
        assertEquals("NoFreeze", okRes1.getOrThrow().activeSourceLabel)
        assertEquals(2, streamHits.get())

        // Subsequent non-forced call within 25s reuses cached stream
        val okRes2 = repo.resolveStreamForChannel(ch, forceRefresh = false)
        assertTrue(okRes2.isSuccess)
        assertEquals(2, streamHits.get())

        // forceRefresh=true hits addon /stream endpoint again
        val okRes3 = repo.resolveStreamForChannel(ch, forceRefresh = true)
        assertTrue(okRes3.isSuccess)
        assertEquals(3, streamHits.get())
    }

    @Test
    fun `Media3ExternalAudioController filters ADDON candidates strictly to Clean and NoFreeze without duplicate autoSniff entries`() {
        val controller = Media3ExternalAudioController(context, OkHttpClient())
        val addonCh = ExternalAudioChannel(
            id = "addon:1",
            name = "BEIN SPORTS 1",
            number = "1",
            streamUrl = "https://edge1.example/sunshine/t1/hls/index.m3u8",
            brand = AudioChannelBrand.BEIN_SPORTS,
            categoryName = "Audio Addons",
            containerExtension = "m3u8",
            sourceType = ExternalAudioSourceType.ADDON,
            httpHeaders = mapOf("User-Agent" to "VAVOO/2.6"),
            activeSourceLabel = "Clean",
            fallbackCandidates = listOf(
                ExternalAudioStreamCandidate("https://edge2.example/v2/stream.m3u8", mapOf("User-Agent" to "VAVOO/2.6"), "m3u8", "V2"),
                ExternalAudioStreamCandidate("https://edge3.example/live2/play3/999", mapOf("User-Agent" to "VAVOO/2.6", "Referer" to "https://vavoo.to/"), "m3u8", "Play3"),
                ExternalAudioStreamCandidate("https://addon.example/live/manifest.m3u8?url=1", mapOf("Referer" to "https://vavoo.to/"), "m3u8", "NoFreeze"),
                ExternalAudioStreamCandidate("https://addon.example/proxy/1.m3u8", emptyMap(), "m3u8", "Proxy"),
            ),
        )

        val candidates = controller.buildAudioCandidatesForTesting(addonCh)
        assertEquals(2, candidates.size)
        assertEquals(listOf("Clean", "NoFreeze"), candidates.map { it.sourceLabel })
        assertTrue(candidates.none { it.forceAutoSniff })
        assertEquals("https://vavoo.to/", candidates[1].customHeaders["Referer"])
    }

    @Test
    fun `Media3ExternalAudioController renews expired ADDON stream once to allowed source, stops on identical dead URLs, and cancels cleanly on channel switch`() = runBlocking {
        val controller = Media3ExternalAudioController(context, OkHttpClient())
        val refreshCalls = AtomicInteger(0)
        var returnIdentical = false
        controller.setAddonStreamRefresher { ch ->
            val callNum = refreshCalls.incrementAndGet()
            if (returnIdentical) {
                Result.success(ch)
            } else {
                Result.success(
                    ch.copy(
                        streamUrl = "https://renewed$callNum.example/live/manifest.m3u8",
                        activeSourceLabel = "NoFreeze",
                    ),
                )
            }
        }

        val initialCh = ExternalAudioChannel(
            id = "addon:ch1",
            name = "BEIN 1",
            number = "1",
            streamUrl = "https://93.184.216.34/hls/index.m3u8",
            brand = AudioChannelBrand.BEIN_SPORTS,
            categoryName = "Audio Addons",
            sourceType = ExternalAudioSourceType.ADDON,
            addonId = "org.stremio.vavoo.clean",
            addonItemId = "vavoo_1",
            activeSourceLabel = "Clean",
        )
        controller.attach(
            channel = initialCh,
            initialVideoPositionMs = 0L,
            isVideoLive = true,
            initialOffsetMs = 0L,
            volumePercent = 100,
            loudnessBoostEnabled = false,
            startPaused = true,
        )
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        // 1) Simulate permanent HTTP 403 on expired URL -> triggers addon stream renewal to NoFreeze
        controller.simulateErrorForTesting(
            message = "HTTP 403",
            isPermanent = true,
            tryAlternateCandidate = true,
            failureCategory = AudioFailureCategory.HTTP_401_403,
        )
        val renewDeadline = System.currentTimeMillis() + 5_000L
        while ((refreshCalls.get() == 0 || controller.engineState.value.activeSourceLabel != "NoFreeze") &&
            System.currentTimeMillis() < renewDeadline
        ) {
            kotlinx.coroutines.delay(20L)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
        assertEquals(1, refreshCalls.get())
        assertEquals("NoFreeze", controller.engineState.value.activeSourceLabel)

        // 2) If renewed URL also fails permanently and refresher returns identical dead URL -> stops cleanly at ERROR without loop
        returnIdentical = true
        controller.simulateErrorForTesting(
            message = "HTTP 403",
            isPermanent = true,
            tryAlternateCandidate = true,
            failureCategory = AudioFailureCategory.HTTP_401_403,
        )
        val stopDeadline = System.currentTimeMillis() + 5_000L
        while (controller.engineState.value.status != ExternalAudioStatus.ERROR && System.currentTimeMillis() < stopDeadline) {
            kotlinx.coroutines.delay(20L)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
        assertEquals(2, refreshCalls.get())
        assertEquals(ExternalAudioStatus.ERROR, controller.engineState.value.status)

        // 3) Detach cancels cleanly to IDLE
        controller.detach()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(ExternalAudioStatus.IDLE, controller.engineState.value.status)
        controller.release()
    }

    @Test
    fun `PlayerMediaHelper classifies audio failure categories and redacts tokens and credentials in diagnostics`() {
        val ds = DataSpec(Uri.parse("https://cdn.example/sunshine/secretToken123/hls/index.m3u8?n=abc&sig=xyz"))
        val http403 = HttpDataSource.InvalidResponseCodeException(403, "Forbidden", null, emptyMap(), ds, ByteArray(0))
        val err403 = PlaybackException("403", http403, PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)
        assertEquals(AudioFailureCategory.HTTP_401_403, PlayerMediaHelper.classifyAudioFailure(err403))
        assertTrue(PlayerMediaHelper.formatExternalAudioUserError(AudioFailureCategory.HTTP_401_403, 403).contains("403"))

        val http429 = HttpDataSource.InvalidResponseCodeException(429, "Too Many Requests", null, emptyMap(), ds, ByteArray(0))
        assertEquals(
            AudioFailureCategory.HTTP_429,
            PlayerMediaHelper.classifyAudioFailure(PlaybackException("429", http429, PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)),
        )

        val http502 = HttpDataSource.InvalidResponseCodeException(502, "Bad Gateway", null, emptyMap(), ds, ByteArray(0))
        assertEquals(
            AudioFailureCategory.HTTP_5XX,
            PlayerMediaHelper.classifyAudioFailure(PlaybackException("502", http502, PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)),
        )

        val parseErr = PlaybackException(
            "Invalid",
            UnrecognizedInputFormatException("no", Uri.parse("https://cdn.example/x"), com.google.common.collect.ImmutableList.of()),
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
        )
        assertEquals(AudioFailureCategory.INVALID_MANIFEST, PlayerMediaHelper.classifyAudioFailure(parseErr))
        assertEquals(AudioFailureCategory.NO_AUDIO_TRACK, PlayerMediaHelper.classifyAudioFailure(parseErr, isNoAudioTrack = true))

        val diag = PlayerMediaHelper.formatSanitizedAudioDiagnostic(
            channelId = "addon:1",
            sourceLabel = "Play3",
            streamUrl = "https://cdn.example:8443/sunshine/secretToken123/hls/index.m3u8?n=abc&sig=xyz",
            category = AudioFailureCategory.HTTP_401_403,
            httpCode = 403,
            media3ErrorCodeName = "ERROR_CODE_IO_BAD_HTTP_STATUS",
            attempt = 1,
            candidateIndex = 0,
            candidateTotal = 4,
            timingSummary = "dnsMs=12 connectMs=28 ttfbMs=95",
        )
        assertTrue(diag.contains("source=Play3"))
        assertTrue(diag.contains("host=https://cdn.example:8443"))
        assertTrue(diag.contains("ttfbMs=95"))
        assertFalse(diag.contains("secretToken123"))
        assertFalse(diag.contains("sig=xyz"))
        assertFalse(diag.contains("index.m3u8"))
    }

    private fun buildTestMpegTsPacketPair(includeAudio: Boolean): ByteArray {
        val pat = ByteArray(188) { 0xFF.toByte() }
        // TS header: sync 0x47, PUSI=1, PID=0x0000
        pat[0] = 0x47
        pat[1] = 0x40
        pat[2] = 0x00
        pat[3] = 0x10
        pat[4] = 0x00 // pointer_field
        val patSec = 5
        pat[patSec] = 0x00 // table_id PAT
        pat[patSec + 1] = 0xB0.toByte()
        pat[patSec + 2] = 0x0D // section_length = 13 (9 header+entry + 4 CRC)
        pat[patSec + 3] = 0x00
        pat[patSec + 4] = 0x01
        pat[patSec + 5] = 0xC1.toByte()
        pat[patSec + 6] = 0x00
        pat[patSec + 7] = 0x00
        // Program 1 -> PMT PID 0x0100
        pat[patSec + 8] = 0x00
        pat[patSec + 9] = 0x01
        pat[patSec + 10] = 0xE1.toByte()
        pat[patSec + 11] = 0x00

        val pmt = ByteArray(188) { 0xFF.toByte() }
        pmt[0] = 0x47
        pmt[1] = 0x41 // PUSI + PID 0x0100
        pmt[2] = 0x00
        pmt[3] = 0x10
        pmt[4] = 0x00 // pointer_field
        val pmtSec = 5
        val esBytesLen = if (includeAudio) 10 else 5
        val sectionLen = 9 + esBytesLen + 4
        pmt[pmtSec] = 0x02 // table_id PMT
        pmt[pmtSec + 1] = 0xB0.toByte()
        pmt[pmtSec + 2] = sectionLen.toByte()
        pmt[pmtSec + 3] = 0x00
        pmt[pmtSec + 4] = 0x01
        pmt[pmtSec + 5] = 0xC1.toByte()
        pmt[pmtSec + 6] = 0x00
        pmt[pmtSec + 7] = 0x00
        pmt[pmtSec + 8] = 0xE1.toByte()
        pmt[pmtSec + 9] = 0x01
        pmt[pmtSec + 10] = 0xF0.toByte()
        pmt[pmtSec + 11] = 0x00 // program_info_length = 0
        // ES 1: Video H.264 (0x1B) on PID 0x0101
        pmt[pmtSec + 12] = 0x1B
        pmt[pmtSec + 13] = 0xE1.toByte()
        pmt[pmtSec + 14] = 0x01
        pmt[pmtSec + 15] = 0xF0.toByte()
        pmt[pmtSec + 16] = 0x00
        if (includeAudio) {
            // ES 2: Audio AAC ADTS (0x0F) on PID 0x0102
            pmt[pmtSec + 17] = 0x0F
            pmt[pmtSec + 18] = 0xE1.toByte()
            pmt[pmtSec + 19] = 0x02
            pmt[pmtSec + 20] = 0xF0.toByte()
            pmt[pmtSec + 21] = 0x00
        }

        return pat + pmt
    }
}
