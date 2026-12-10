package com.liquidtv.app

import android.content.Context
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.test.core.app.ApplicationProvider
import com.liquidtv.app.data.audio.AudioSourceClassifier
import com.liquidtv.app.data.audio.DefaultAddonAudioCatalogRepository
import com.liquidtv.app.data.audio.ExternalAudioCatalogRepository
import com.liquidtv.app.data.datastore.UserPreferencesDataStore
import com.liquidtv.app.data.remote.StremioAddonClient
import com.liquidtv.app.domain.model.AddonSource
import com.liquidtv.app.domain.model.AudioBrandFilter
import com.liquidtv.app.domain.model.AudioChannelBrand
import com.liquidtv.app.domain.model.Channel
import com.liquidtv.app.domain.model.ExternalAudioCatalogResult
import com.liquidtv.app.domain.model.ExternalAudioChannel
import com.liquidtv.app.domain.model.ExternalAudioSourceType
import com.liquidtv.app.domain.model.ExternalAudioStatus
import com.liquidtv.app.domain.model.MediaType
import com.liquidtv.app.domain.model.StremioAddon
import com.liquidtv.app.player.ExternalAudioController
import com.liquidtv.app.player.ExternalAudioEngineState
import com.liquidtv.app.player.Media3ExternalAudioController
import com.liquidtv.app.player.PlayerViewModel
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
    fun `DefaultAddonAudioCatalogRepository respects cfg prefix, filters Arabia sports, caches, and prioritizes NoFreeze stream with headers`() = runTest {
        val baseUrl = server.url("/").toString().trimEnd('/')
        val catalogRequests = AtomicInteger(0)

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
                              "name": "Vavoo",
                              "title": "[🏠] BEIN SPORTS 1 HD (Clean)",
                              "url": "http://138.226.249.33:8008/sunshine/token/hls/index.m3u8",
                              "behaviorHints": {
                                "isLive": true,
                                "proxyHeaders": { "request": { "User-Agent": "VAVOO/2.6" } }
                              }
                            },
                            {
                              "name": "NoFreeze",
                              "title": "[⚡] BEIN SPORTS 1 HD (No-Freeze)",
                              "url": "$baseUrl/live/manifest.m3u8?url=https%3A%2F%2Fvavoo.to%2Fvavoo-iptv%2Fplay%2F123",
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

        val installedAddon = StremioAddon(
            id = "org.stremio.vavoo.clean",
            name = "SONIX ADDONS",
            version = "5.1.0",
            url = "$baseUrl/cfg-ar/manifest.json",
            types = listOf("tv"),
            resources = listOf("catalog", "meta", "stream"),
            enabled = true,
            source = AddonSource.CUSTOM,
            // Deliberately empty catalogs to verify dynamic manifest hydration for already-installed addons
            catalogs = emptyList(),
        )
        val addonRepo = InMemoryAddonPreferencesRepository(
            initialAddons = listOf(installedAddon),
        )
        val client = StremioAddonClient(OkHttpClient(), context)
        var nowMs = 1_000_000L
        val audioAddonRepo = DefaultAddonAudioCatalogRepository(addonRepo, client) { nowMs }

        val outcome1 = audioAddonRepo.loadCatalog(forceRefresh = false)
        assertTrue(outcome1.addonInstalled)
        assertTrue(outcome1.addonEnabled)
        assertEquals(2, outcome1.channels.size)
        assertEquals(listOf("BEIN SPORTS 1 HD", "BEIN PREMUIM1 FHD"), outcome1.channels.map { it.name })
        assertEquals(1, catalogRequests.get())

        // Cached within TTL
        val outcome2 = audioAddonRepo.loadCatalog(forceRefresh = false)
        assertTrue(outcome2.fromCache)
        assertEquals(1, catalogRequests.get())

        // Forced refresh fetches again
        val outcome3 = audioAddonRepo.loadCatalog(forceRefresh = true)
        assertFalse(outcome3.fromCache)
        assertEquals(2, catalogRequests.get())

        // Stream resolution prioritizes NoFreeze first and attaches Clean as fallback with headers
        val resolved = audioAddonRepo.resolveStreamForChannel(outcome1.channels.first()).getOrThrow()
        assertTrue(resolved.streamUrl.contains("/live/manifest.m3u8"))
        assertEquals(1, resolved.fallbackCandidates.size)
        assertEquals("VAVOO/2.6", resolved.fallbackCandidates.first().httpHeaders["User-Agent"])

        // Media3 candidate builder preserves fallback candidates and avoids fake .ts swaps for ADDON
        val media3Controller = Media3ExternalAudioController(context, OkHttpClient())
        val media3Candidates = media3Controller.buildAudioCandidatesForTesting(resolved)
        assertTrue(media3Candidates.any { it.url == resolved.streamUrl })
        assertTrue(media3Candidates.any { it.url.contains("/hls/index.m3u8") && it.customHeaders["User-Agent"] == "VAVOO/2.6" })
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
        addonPrefs.setAddonEnabled("org.stremio.vavoo.clean", false)
        kotlinx.coroutines.delay(50L)
        assertTrue(detachCount >= 1)
        assertEquals(1.0f, primaryVolume, 0.001f)
        assertTrue(vm.state.value.externalAudio.addonChannels.isEmpty())
        assertFalse(vm.state.value.externalAudio.addonAudioEnabled)

        // Re-enable -> channels restore automatically when sheet is open
        addonPrefs.setAddonEnabled("org.stremio.vavoo.clean", true)
        val restoreDeadline = System.currentTimeMillis() + 5_000L
        while (vm.state.value.externalAudio.addonChannels.isEmpty() && System.currentTimeMillis() < restoreDeadline) {
            kotlinx.coroutines.delay(20L)
        }
        assertEquals(1, vm.state.value.externalAudio.addonChannels.size)

        store.clear()
    }
}
