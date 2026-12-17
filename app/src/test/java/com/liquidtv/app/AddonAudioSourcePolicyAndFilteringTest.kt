package com.liquidtv.app

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.liquidtv.app.data.audio.AddonAudioSourcePolicy
import com.liquidtv.app.data.audio.AddonStreamProbe
import com.liquidtv.app.data.audio.AddonStreamProbeVerdict
import com.liquidtv.app.data.audio.AddonStreamSourceKind
import com.liquidtv.app.data.audio.DefaultAddonAudioCatalogRepository
import com.liquidtv.app.data.audio.NoOpAddonStreamProbe
import com.liquidtv.app.data.audio.OkHttpAddonStreamProbe
import com.liquidtv.app.data.remote.StremioAddonClient
import com.liquidtv.app.data.remote.StremioStreamItem
import com.liquidtv.app.data.security.CredentialCrypto
import com.liquidtv.app.domain.model.AddonSource
import com.liquidtv.app.domain.model.AudioChannelBrand
import com.liquidtv.app.domain.model.ExternalAudioChannel
import com.liquidtv.app.domain.model.ExternalAudioSourceType
import com.liquidtv.app.domain.model.ExternalAudioStatus
import com.liquidtv.app.domain.model.ExternalAudioStreamCandidate
import com.liquidtv.app.domain.model.MediaType
import com.liquidtv.app.domain.model.StremioAddon
import com.liquidtv.app.domain.model.StremioCatalogDescriptor
import com.liquidtv.app.domain.model.SubtitleMediaMetadata
import com.liquidtv.app.player.Media3ExternalAudioController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.util.Base64
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AddonAudioSourcePolicyAndFilteringTest {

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

    private fun audioAddon(baseUrl: String) = StremioAddon(
        id = "org.stremio.vavoo.clean",
        name = "SONIX ADDONS",
        version = "5.1.0",
        url = "$baseUrl/manifest.json",
        types = listOf("tv"),
        resources = listOf("catalog", "meta", "stream"),
        enabled = true,
        source = AddonSource.CUSTOM,
        catalogs = listOf(StremioCatalogDescriptor("tv", "vavoo_tv_ar", "Arabia")),
    )

    private fun addonChannel(id: String = "addon:test:ch1") = ExternalAudioChannel(
        id = id,
        name = "BEIN SPORTS 1 HD",
        number = "1",
        streamUrl = "",
        brand = AudioChannelBrand.BEIN_SPORTS,
        categoryName = "Audio Addons • Arabia",
        sourceType = ExternalAudioSourceType.ADDON,
        addonId = "org.stremio.vavoo.clean",
        addonItemId = "vavoo_BEIN%20SPORTS%201%20HD|group:ar",
    )

    @Test
    fun `addon catalog is encrypted on disk and restored by a fresh repository instance`() = runTest {
        val baseUrl = server.url("/").toString().trimEnd('/')
        val cacheFile = File(context.filesDir, "sonix_addon_audio_catalog_v1.enc")
        cacheFile.delete()
        val catalogRequests = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/manifest.json" -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "id":"org.stremio.vavoo.clean",
                          "name":"SONIX ADDONS",
                          "version":"5.1.0",
                          "types":["tv"],
                          "resources":["catalog","meta","stream"],
                          "catalogs":[{"type":"tv","id":"vavoo_tv_ar","name":"Arabia"}]
                        }
                        """.trimIndent(),
                    )
                    "/catalog/tv/vavoo_tv_ar.json" -> {
                        catalogRequests.incrementAndGet()
                        MockResponse().setResponseCode(200).setBody(
                            """{"metas":[{"id":"vavoo_BEIN%20SPORTS%201|group:ar","type":"tv","name":"BEIN SPORTS 1 HD","genres":["Sport"]}]}""",
                        )
                    }
                    else -> MockResponse().setResponseCode(503)
                }
            }
        }

        val crypto = object : CredentialCrypto {
            override fun encrypt(plaintext: String): String =
                "test:" + Base64.getEncoder().encodeToString(plaintext.toByteArray(Charsets.UTF_8))

            override fun decrypt(ciphertext: String): String =
                String(Base64.getDecoder().decode(ciphertext.removePrefix("test:")), Charsets.UTF_8)
        }
        val addonRepo = InMemoryAddonPreferencesRepository(listOf(audioAddon(baseUrl)))
        val client = StremioAddonClient(OkHttpClient(), context)
        val firstRepo = DefaultAddonAudioCatalogRepository(
            addonPreferencesRepository = addonRepo,
            stremioAddonClient = client,
            addonStreamProbe = NoOpAddonStreamProbe,
            clockMs = { 1_000L },
            context = context,
            credentialCrypto = crypto,
        )

        val fresh = firstRepo.loadCatalog(forceRefresh = true)
        assertEquals(1, fresh.channels.size)
        assertTrue(cacheFile.isFile)
        assertFalse(cacheFile.readText().contains("BEIN SPORTS 1 HD"))
        assertEquals(1, catalogRequests.get())

        // Simulate a process restart: the second repository has no in-memory cache.
        val restartedRepo = DefaultAddonAudioCatalogRepository(
            addonPreferencesRepository = addonRepo,
            stremioAddonClient = client,
            addonStreamProbe = NoOpAddonStreamProbe,
            clockMs = { 2_000L },
            context = context,
            credentialCrypto = crypto,
        )
        val restored = restartedRepo.loadCatalog(forceRefresh = false)
        assertTrue(restored.fromCache)
        assertEquals(listOf("BEIN SPORTS 1 HD"), restored.channels.map { it.name })
        assertEquals(1, catalogRequests.get())
    }

    // Case 1: Clean-only streams -> accepted (ActiveSourceLabel = Clean)
    @Test
    fun `case 1 clean-only streams pass policy and resolve with Clean label`() = runTest {
        val baseUrl = server.url("/").toString().trimEnd('/')
        val validTs = buildTestMpegTsPacketPair(includeAudio = true)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/stream/tv/") -> MockResponse().setResponseCode(200).setBody(
                        """
                        {"streams":[{"name":"Vavoo","title":"[🏠] BEIN SPORTS 1 HD (Clean)","url":"$baseUrl/sunshine/token/hls/index.m3u8","behaviorHints":{"notWebReady":true,"proxyHeaders":{"request":{"User-Agent":"VAVOO/2.6"}}}}]}
                        """.trimIndent(),
                    )
                    path == "/sunshine/token/hls/index.m3u8" -> MockResponse().setResponseCode(200)
                        .setBody("#EXTM3U\n#EXTINF:4.0,\n$baseUrl/seg/clean.ts\n")
                    path == "/seg/clean.ts" -> MockResponse().setResponseCode(200).setBody(okio.Buffer().write(validTs))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val addonRepo = InMemoryAddonPreferencesRepository(listOf(audioAddon(baseUrl)))
        val client = StremioAddonClient(OkHttpClient(), context)
        val probe = OkHttpAddonStreamProbe(OkHttpClient(), allowLoopbackForTesting = true, probeBudgetMs = 2_000L)
        val repo = DefaultAddonAudioCatalogRepository(addonRepo, client, probe)

        val resolved = repo.resolveStreamForChannel(addonChannel()).getOrThrow()
        assertEquals("Clean", resolved.activeSourceLabel)
        assertEquals("$baseUrl/sunshine/token/hls/index.m3u8", resolved.streamUrl)
        assertTrue(resolved.fallbackCandidates.isEmpty())
    }

    // Case 2: NoFreeze-only streams -> accepted (ActiveSourceLabel = NoFreeze)
    @Test
    fun `case 2 no-freeze-only streams pass policy and resolve with NoFreeze label`() = runTest {
        val baseUrl = server.url("/").toString().trimEnd('/')
        val validTs = buildTestMpegTsPacketPair(includeAudio = true)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/stream/tv/") -> MockResponse().setResponseCode(200).setBody(
                        """
                        {"streams":[{"name":"NoFreeze","title":"[⚡] BEIN SPORTS 1 HD (No-Freeze)","url":"$baseUrl/live/manifest.m3u8?url=1","behaviorHints":{"isLive":true}}]}
                        """.trimIndent(),
                    )
                    path == "/live/manifest.m3u8?url=1" -> MockResponse().setResponseCode(200)
                        .setBody("#EXTM3U\n#EXTINF:4.0,\n$baseUrl/seg/nf.ts\n")
                    path == "/seg/nf.ts" -> MockResponse().setResponseCode(200).setBody(okio.Buffer().write(validTs))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val addonRepo = InMemoryAddonPreferencesRepository(listOf(audioAddon(baseUrl)))
        val client = StremioAddonClient(OkHttpClient(), context)
        val probe = OkHttpAddonStreamProbe(OkHttpClient(), allowLoopbackForTesting = true, probeBudgetMs = 2_000L)
        val repo = DefaultAddonAudioCatalogRepository(addonRepo, client, probe)

        val resolved = repo.resolveStreamForChannel(addonChannel()).getOrThrow()
        assertEquals("NoFreeze", resolved.activeSourceLabel)
        assertEquals("$baseUrl/live/manifest.m3u8?url=1", resolved.streamUrl)
    }

    // Case 3: Clean + NoFreeze -> both accepted, Clean primary & NoFreeze fallback
    @Test
    fun `case 3 clean and no-freeze both pass with Clean primary and NoFreeze fallback`() = runTest {
        val baseUrl = server.url("/").toString().trimEnd('/')
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/stream/tv/") -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "streams": [
                            {"name":"NoFreeze","title":"[⚡] (No-Freeze)","url":"$baseUrl/live/manifest.m3u8?url=2"},
                            {"name":"Vavoo","title":"[🏠] (Clean)","url":"$baseUrl/sunshine/t/hls/index.m3u8"}
                          ]
                        }
                        """.trimIndent(),
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val addonRepo = InMemoryAddonPreferencesRepository(listOf(audioAddon(baseUrl)))
        val client = StremioAddonClient(OkHttpClient(), context)
        val repo = DefaultAddonAudioCatalogRepository(addonRepo, client, NoOpAddonStreamProbe)

        val resolved = repo.resolveStreamForChannel(addonChannel()).getOrThrow()
        assertEquals("Clean", resolved.activeSourceLabel)
        assertEquals(1, resolved.fallbackCandidates.size)
        assertEquals("NoFreeze", resolved.fallbackCandidates.first().sourceLabel)
    }

    // Case 4: V2-only -> strictly blocked across all layers
    @Test
    fun `case 4 V2-only streams are blocked at probe, client, repository, and playback controller`() = runBlocking {
        val baseUrl = server.url("/").toString().trimEnd('/')
        val forbiddenHits = Collections.synchronizedList(mutableListOf<String>())
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (path.contains("v2")) forbiddenHits += path
                return when {
                    path.startsWith("/stream/tv/") -> MockResponse().setResponseCode(200).setBody(
                        """{"streams":[{"name":"V2","title":"[🏠] (V2)","url":"$baseUrl/v2/stream.m3u8"}]}""",
                    )
                    else -> MockResponse().setResponseCode(200)
                }
            }
        }

        val item = StremioStreamItem(name = "V2", title = "(V2)", url = "$baseUrl/v2/stream.m3u8")
        assertEquals(AddonStreamSourceKind.V2, AddonStreamProbe.classifySourceKind(item))
        assertFalse(AddonAudioSourcePolicy.isAllowedStreamItem(item))

        val probeOutcome = OkHttpAddonStreamProbe(OkHttpClient(), allowLoopbackForTesting = true, probeBudgetMs = 2_000L).evaluateAndOrder(listOf(item))
        assertTrue(probeOutcome.orderedResults.isEmpty())
        assertEquals(AddonAudioSourcePolicy.NO_ALLOWED_SOURCES_ERROR_AR, probeOutcome.failureMessageAr)
        assertTrue("Probe must never request blocked V2 stream", forbiddenHits.isEmpty())

        val addon = audioAddon(baseUrl)
        val client = StremioAddonClient(OkHttpClient(), context)
        assertTrue(client.fetchAddonStreams(addon, "tv", "vavoo_1").isEmpty())

        val repo = DefaultAddonAudioCatalogRepository(InMemoryAddonPreferencesRepository(listOf(addon)), client, NoOpAddonStreamProbe)
        val res = repo.resolveStreamForChannel(addonChannel())
        assertTrue(res.isFailure)

        val controller = Media3ExternalAudioController(context, OkHttpClient(), allowLoopbackForTesting = true)
        val blockedChannel = addonChannel().copy(
            streamUrl = "$baseUrl/v2/stream.m3u8",
            activeSourceLabel = "V2",
        )
        controller.attach(blockedChannel, 0L, true, 0L, 100, false, startPaused = true)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(ExternalAudioStatus.ERROR, controller.engineState.value.status)
        assertEquals(AddonAudioSourcePolicy.NO_ALLOWED_SOURCES_ERROR_AR, controller.engineState.value.errorMessage)
        assertTrue("Playback controller must never touch blocked V2 stream", forbiddenHits.isEmpty())
        controller.release()
    }

    // Case 5: Play3-only -> strictly blocked across all layers
    @Test
    fun `case 5 Play3-only streams are blocked across all layers`() = runBlocking {
        val baseUrl = server.url("/").toString().trimEnd('/')
        val forbiddenHits = Collections.synchronizedList(mutableListOf<String>())
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (path.contains("play3")) forbiddenHits += path
                return when {
                    path.startsWith("/stream/tv/") -> MockResponse().setResponseCode(200).setBody(
                        """{"streams":[{"name":"Play3","title":"[🏠] (Play3)","url":"$baseUrl/live2/play3/123.m3u8"}]}""",
                    )
                    else -> MockResponse().setResponseCode(200)
                }
            }
        }

        val item = StremioStreamItem(name = "Play3", title = "(Play3)", url = "$baseUrl/live2/play3/123.m3u8")
        assertEquals(AddonStreamSourceKind.PLAY3, AddonStreamProbe.classifySourceKind(item))
        assertFalse(AddonAudioSourcePolicy.isAllowedStreamItem(item))

        val probeOutcome = OkHttpAddonStreamProbe(OkHttpClient(), allowLoopbackForTesting = true, probeBudgetMs = 2_000L).evaluateAndOrder(listOf(item))
        assertTrue(probeOutcome.orderedResults.isEmpty())
        assertTrue(forbiddenHits.isEmpty())

        val addon = audioAddon(baseUrl)
        val client = StremioAddonClient(OkHttpClient(), context)
        assertTrue(client.fetchAddonStreams(addon, "tv", "vavoo_1").isEmpty())

        val repo = DefaultAddonAudioCatalogRepository(InMemoryAddonPreferencesRepository(listOf(addon)), client, NoOpAddonStreamProbe)
        assertTrue(repo.resolveStreamForChannel(addonChannel()).isFailure)
    }

    // Case 6: Proxy-only -> strictly blocked across all layers
    @Test
    fun `case 6 Proxy-only streams are blocked across all layers`() = runBlocking {
        val baseUrl = server.url("/").toString().trimEnd('/')
        val forbiddenHits = Collections.synchronizedList(mutableListOf<String>())
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (path.contains("proxy")) forbiddenHits += path
                return when {
                    path.startsWith("/stream/tv/") -> MockResponse().setResponseCode(200).setBody(
                        """{"streams":[{"name":"Proxy","title":"[P] (Proxy)","url":"$baseUrl/proxy/stream.m3u8"}]}""",
                    )
                    else -> MockResponse().setResponseCode(200)
                }
            }
        }

        val item = StremioStreamItem(name = "Proxy", title = "(Proxy)", url = "$baseUrl/proxy/stream.m3u8")
        assertEquals(AddonStreamSourceKind.PROXY, AddonStreamProbe.classifySourceKind(item))
        assertFalse(AddonAudioSourcePolicy.isAllowedStreamItem(item))

        val probeOutcome = OkHttpAddonStreamProbe(OkHttpClient(), allowLoopbackForTesting = true, probeBudgetMs = 2_000L).evaluateAndOrder(listOf(item))
        assertTrue(probeOutcome.orderedResults.isEmpty())
        assertTrue(forbiddenHits.isEmpty())

        val addon = audioAddon(baseUrl)
        val client = StremioAddonClient(OkHttpClient(), context)
        assertTrue(client.fetchAddonStreams(addon, "tv", "vavoo_1").isEmpty())
    }

    // Case 7: Mixed stream list (V2, Play3, Proxy, Direct/Other, Clean, NoFreeze) -> ONLY Clean and NoFreeze pass
    @Test
    fun `case 7 mixed streams strictly retain ONLY Clean and NoFreeze and never hit disallowed URLs`() = runTest {
        val baseUrl = server.url("/").toString().trimEnd('/')
        val requestedPaths = Collections.synchronizedList(mutableListOf<String>())
        val validTs = buildTestMpegTsPacketPair(includeAudio = true)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                requestedPaths += path
                return when {
                    path.startsWith("/stream/tv/") -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "streams": [
                            {"name":"Vavoo","title":"[🏠] (V2)","url":"$baseUrl/v2/bad.m3u8"},
                            {"name":"Vavoo","title":"[🏠] (Play3)","url":"$baseUrl/live2/play3/bad.m3u8"},
                            {"name":"Proxy","title":"(Proxy)","url":"$baseUrl/proxy/bad.m3u8"},
                            {"name":"Direct","title":"Direct Mirror","url":"$baseUrl/direct/bad.m3u8"},
                            {"name":"NoFreeze","title":"[⚡] (No-Freeze)","url":"$baseUrl/live/manifest.m3u8?url=1"},
                            {"name":"Vavoo","title":"[🏠] (Clean)","url":"$baseUrl/sunshine/token/hls/index.m3u8"}
                          ]
                        }
                        """.trimIndent(),
                    )
                    path == "/sunshine/token/hls/index.m3u8" -> MockResponse().setResponseCode(200)
                        .setBody("#EXTM3U\n#EXTINF:4.0,\n$baseUrl/seg/ok.ts\n")
                    path.startsWith("/live/manifest.m3u8") -> MockResponse().setResponseCode(200)
                        .setBody("#EXTM3U\n#EXTINF:4.0,\n$baseUrl/seg/ok.ts\n")
                    path == "/seg/ok.ts" -> MockResponse().setResponseCode(200).setBody(okio.Buffer().write(validTs))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val addon = audioAddon(baseUrl)
        val client = StremioAddonClient(OkHttpClient(), context)
        val probe = OkHttpAddonStreamProbe(OkHttpClient(), allowLoopbackForTesting = true, probeBudgetMs = 2_500L)
        val repo = DefaultAddonAudioCatalogRepository(InMemoryAddonPreferencesRepository(listOf(addon)), client, probe)

        val resolved = repo.resolveStreamForChannel(addonChannel()).getOrThrow()
        repo.awaitPendingProbesForTesting()

        val allLabels = listOf(resolved.activeSourceLabel) + resolved.fallbackCandidates.map { it.sourceLabel }
        assertTrue(allLabels.all { it in setOf("Clean", "NoFreeze") })
        assertEquals(2, allLabels.size)
        assertTrue(requestedPaths.none { it.contains("/v2/") || it.contains("/play3/") || it.contains("/proxy/") || it.contains("/direct/") })
    }

    // Case 8: Adversarial Vavoo + /hls/ disguise carrying (V2) or (Play3) tokens
    @Test
    fun `case 8 adversarial Vavoo plus hls URL carrying V2 or Play3 tokens is strictly classified as blocked`() {
        val v2Hls = StremioStreamItem(
            name = "Vavoo",
            title = "[🏠] Al Yawm (V2)",
            url = "https://edge.example/sunshine/token/hls/v2/index.m3u8",
        )
        val play3Hls = StremioStreamItem(
            name = "Vavoo",
            title = "[🏠] Channel (Play3)",
            url = "https://edge.example/live2/play3/hls/index.m3u8",
        )
        val titlePlay3 = StremioStreamItem(
            name = "Vavoo",
            title = "[🏠] BEIN SPORTS 1 (Play3)",
            url = "https://edge.example/sunshine/token/hls/index.m3u8",
        )
        val genuineClean = StremioStreamItem(
            name = "Vavoo",
            title = "[🏠] BEIN SPORTS 1 (Clean)",
            url = "https://edge.example/sunshine/token/hls/index.m3u8",
        )

        assertEquals(AddonStreamSourceKind.V2, AddonStreamProbe.classifySourceKind(v2Hls))
        assertEquals(AddonStreamSourceKind.PLAY3, AddonStreamProbe.classifySourceKind(play3Hls))
        assertEquals(AddonStreamSourceKind.PLAY3, AddonStreamProbe.classifySourceKind(titlePlay3))
        assertEquals(AddonStreamSourceKind.CLEAN, AddonStreamProbe.classifySourceKind(genuineClean))

        assertFalse(AddonAudioSourcePolicy.isAllowedStreamItem(v2Hls))
        assertFalse(AddonAudioSourcePolicy.isAllowedStreamItem(play3Hls))
        assertFalse(AddonAudioSourcePolicy.isAllowedStreamItem(titlePlay3))
        assertTrue(AddonAudioSourcePolicy.isAllowedStreamItem(genuineClean))
    }

    // Case 9: Defense-in-depth in controller updatePendingAddonCandidates, renewal refresher, and filterAllowedChannel
    @Test
    fun `case 9 defense-in-depth blocks Play3 or V2 in updatePendingAddonCandidates and renewal refresher`() = runBlocking {
        val controller = Media3ExternalAudioController(context, OkHttpClient())
        val refreshCount = AtomicInteger(0)

        // Renewal refresher tries to smuggle a Play3 stream -> must be rejected cleanly and stop at ERROR
        controller.setAddonStreamRefresher { ch ->
            refreshCount.incrementAndGet()
            Result.success(
                ch.copy(
                    streamUrl = "https://edge.example/live2/play3/sneaky.m3u8",
                    activeSourceLabel = "Play3",
                    fallbackCandidates = emptyList(),
                ),
            )
        }

        val initialCh = addonChannel().copy(
            streamUrl = "https://93.184.216.34/sunshine/clean/hls/index.m3u8",
            activeSourceLabel = "Clean",
        )
        controller.attach(initialCh, 0L, true, 0L, 100, false, startPaused = true)
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        // Calling updatePendingAddonCandidates with only Play3/V2 must NOT pollute pending candidates
        controller.updatePendingAddonCandidates(
            initialCh.copy(
                streamUrl = "https://edge.example/v2/bad.m3u8",
                activeSourceLabel = "V2",
                fallbackCandidates = listOf(
                    ExternalAudioStreamCandidate("https://edge.example/play3/bad.m3u8", emptyMap(), "m3u8", "Play3"),
                ),
            ),
        )
        assertEquals("Clean", controller.engineState.value.activeSourceLabel)

        // Trigger permanent error -> refresher returns Play3 -> rejected by AddonAudioSourcePolicy -> ERROR
        controller.simulateErrorForTesting(
            message = "HTTP 403",
            isPermanent = true,
            tryAlternateCandidate = true,
        )
        val deadline = System.currentTimeMillis() + 5_000L
        while (controller.engineState.value.status != ExternalAudioStatus.ERROR && System.currentTimeMillis() < deadline) {
            delay(20L)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
        assertEquals(1, refreshCount.get())
        assertEquals(ExternalAudioStatus.ERROR, controller.engineState.value.status)
        controller.release()
    }

    // Case 10: Isolation - M3U external audio & non-Audio-Addon Stremio addons remain completely unrestricted
    @Test
    fun `case 10 policy does NOT restrict M3U external audio or non-Audio Stremio subtitle addons`() = runTest {
        val m3uWithV2InUrl = ExternalAudioChannel(
            id = "http://m3u.example/v2/play3/bein1.m3u8",
            name = "beIN SPORTS 1 HD",
            number = "1",
            streamUrl = "http://m3u.example/v2/play3/bein1.m3u8",
            brand = AudioChannelBrand.BEIN_SPORTS,
            categoryName = "beIN",
            sourceType = ExternalAudioSourceType.M3U,
            activeSourceLabel = "Direct",
        )
        val filteredM3u = AddonAudioSourcePolicy.filterAllowedChannel(m3uWithV2InUrl)
        assertNotNull("M3U channel must remain untouched by addon source policy", filteredM3u)
        assertEquals(m3uWithV2InUrl.streamUrl, filteredM3u?.streamUrl)

        val media3Controller = Media3ExternalAudioController(context, OkHttpClient())
        val m3uCandidates = media3Controller.buildAudioCandidatesForTesting(m3uWithV2InUrl)
        assertTrue("M3U candidates must NOT be dropped by addon policy", m3uCandidates.isNotEmpty())
        assertTrue(m3uCandidates.any { it.url == m3uWithV2InUrl.streamUrl })

        // Non-Audio-Addon (OpenSubtitles) must NOT be treated as Audio Addon and stream fetching remains unrestricted
        val baseUrl = server.url("/").toString().trimEnd('/')
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path?.startsWith("/subtitles/") == true -> MockResponse().setResponseCode(200).setBody(
                    """{"subtitles":[{"id":"s1","url":"$baseUrl/sub/v2/ar.srt","lang":"ara"}]}""",
                )
                else -> MockResponse().setResponseCode(404)
            }
        }
        val subtitleAddon = StremioAddon(
            id = "org.stremio.opensubtitles.v3",
            name = "OpenSubtitles V3",
            version = "1.0.0",
            url = "$baseUrl/manifest.json",
            types = listOf("movie", "series"),
            resources = listOf("subtitles"),
            enabled = true,
            source = AddonSource.OFFICIAL,
        )
        assertFalse(AddonAudioSourcePolicy.isAudioAddon(subtitleAddon))

        val client = StremioAddonClient(OkHttpClient(), context)
        val subOutcome = client.searchSubtitles(
            metadata = SubtitleMediaMetadata(title = "Test", mediaType = MediaType.MOVIE, imdbId = "tt1234567"),
            preferredLanguage = "ar",
            installedAddons = listOf(subtitleAddon),
        )
        assertEquals(1, subOutcome.results.size)
    }

    private fun buildTestMpegTsPacketPair(includeAudio: Boolean): ByteArray {
        val pat = ByteArray(188) { 0xFF.toByte() }
        pat[0] = 0x47; pat[1] = 0x40; pat[2] = 0x00; pat[3] = 0x10; pat[4] = 0x00
        pat[5] = 0x00; pat[6] = 0xB0.toByte(); pat[7] = 0x0D; pat[8] = 0x00; pat[9] = 0x01
        pat[10] = 0xC1.toByte(); pat[11] = 0x00; pat[12] = 0x00
        pat[13] = 0x00; pat[14] = 0x01; pat[15] = 0xE1.toByte(); pat[16] = 0x00

        val pmt = ByteArray(188) { 0xFF.toByte() }
        pmt[0] = 0x47; pmt[1] = 0x41; pmt[2] = 0x00; pmt[3] = 0x10; pmt[4] = 0x00
        val esLen = if (includeAudio) 10 else 5
        pmt[5] = 0x02; pmt[6] = 0xB0.toByte(); pmt[7] = (9 + esLen + 4).toByte()
        pmt[8] = 0x00; pmt[9] = 0x01; pmt[10] = 0xC1.toByte(); pmt[11] = 0x00; pmt[12] = 0x00
        pmt[13] = 0xE1.toByte(); pmt[14] = 0x01; pmt[15] = 0xF0.toByte(); pmt[16] = 0x00
        pmt[17] = 0x1B; pmt[18] = 0xE1.toByte(); pmt[19] = 0x01; pmt[20] = 0xF0.toByte(); pmt[21] = 0x00
        if (includeAudio) {
            pmt[22] = 0x0F; pmt[23] = 0xE1.toByte(); pmt[24] = 0x02; pmt[25] = 0xF0.toByte(); pmt[26] = 0x00
        }
        return pat + pmt
    }
}
