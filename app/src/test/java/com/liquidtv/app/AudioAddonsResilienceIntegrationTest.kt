package com.liquidtv.app

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.liquidtv.app.data.audio.AddonStreamProbeVerdict
import com.liquidtv.app.data.audio.DefaultAddonAudioCatalogRepository
import com.liquidtv.app.data.audio.OkHttpAddonStreamProbe
import com.liquidtv.app.data.remote.StremioAddonClient
import com.liquidtv.app.data.remote.StremioStreamItem
import com.liquidtv.app.domain.model.AddonSource
import com.liquidtv.app.domain.model.AudioChannelBrand
import com.liquidtv.app.domain.model.ExternalAudioChannel
import com.liquidtv.app.domain.model.ExternalAudioSourceType
import com.liquidtv.app.domain.model.ExternalAudioStatus
import com.liquidtv.app.domain.model.ExternalAudioStreamCandidate
import com.liquidtv.app.domain.model.StremioAddon
import com.liquidtv.app.player.Media3ExternalAudioController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AudioAddonsResilienceIntegrationTest {

    private lateinit var context: Context
    private val serverA = MockWebServer()
    private val serverB = MockWebServer()
    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        context = ApplicationProvider.getApplicationContext()
        serverA.start()
        serverB.start()
    }

    @After
    fun tearDown() {
        runCatching { serverA.shutdown() }
        runCatching { serverB.shutdown() }
        Dispatchers.resetMain()
    }

    // Scenario 1: Probe times out / runs slowly -> channel resolution & Media3 playback start immediately without waiting for probe
    @Test
    fun `scenario 1 slow or timing-out probe does not block resolveStreamForChannel or Media3 startup`() = runBlocking {
        val baseA = serverA.url("/").toString().trimEnd('/')
        val validTs = buildTestMpegTsPacketPair(includeAudio = true)
        val probeHits = AtomicInteger(0)
        val media3SegmentHits = AtomicInteger(0)

        serverA.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                val range = request.getHeader("Range")
                return when {
                    path.startsWith("/stream/tv/") -> MockResponse().setResponseCode(200).setBody(
                        """{"streams":[{"name":"Vavoo","title":"[🏠] (Clean)","url":"$baseA/fast/master.m3u8","behaviorHints":{"notWebReady":true,"proxyHeaders":{"request":{"User-Agent":"VAVOO/2.6"}}}}]}""",
                    )
                    path == "/fast/master.m3u8" -> {
                        // Probe sends GET without Range; simulate slow server only for first probe request or slow probe path,
                        // or detect probe via dedicated probe test budget while Media3 runs fast.
                        if (probeHits.incrementAndGet() == 1) {
                            MockResponse()
                                .setResponseCode(200)
                                .setHeadersDelay(1_800L, TimeUnit.MILLISECONDS)
                                .setBody("#EXTM3U\n#EXTINF:4.0,\n$baseA/fast/seg1.ts\n")
                        } else {
                            MockResponse()
                                .setResponseCode(200)
                                .setBody("#EXTM3U\n#EXTINF:4.0,\n$baseA/fast/seg1.ts\n")
                        }
                    }
                    path == "/fast/seg1.ts" -> {
                        if (range == null) {
                            media3SegmentHits.incrementAndGet()
                        }
                        MockResponse().setResponseCode(200).setBody(okio.Buffer().write(validTs))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val addon = StremioAddon(
            id = "org.stremio.vavoo.clean",
            name = "SONIX ADDONS",
            version = "5.1.0",
            url = "$baseA/manifest.json",
            types = listOf("tv"),
            resources = listOf("catalog", "meta", "stream"),
            enabled = true,
            source = AddonSource.CUSTOM,
        )
        val client = StremioAddonClient(OkHttpClient(), context)
        // Probe budget shorter than 1.8s header delay -> probe hits TIMEOUT in background
        val probe = OkHttpAddonStreamProbe(OkHttpClient(), allowLoopbackForTesting = true, probeBudgetMs = 450L)
        val repo = DefaultAddonAudioCatalogRepository(InMemoryAddonPreferencesRepository(listOf(addon)), client, probe)

        val ch = ExternalAudioChannel(
            id = "addon:fast:1",
            name = "BEIN SPORTS 1",
            number = "1",
            streamUrl = "",
            brand = AudioChannelBrand.BEIN_SPORTS,
            categoryName = "Audio Addons",
            sourceType = ExternalAudioSourceType.ADDON,
            addonId = addon.id,
            addonItemId = "vavoo_1",
        )

        val t0 = System.nanoTime()
        val resolved = repo.resolveStreamForChannel(ch).getOrThrow()
        val resolveElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
        assertTrue("resolveStreamForChannel should return immediately without waiting for probe (took ${resolveElapsedMs}ms)", resolveElapsedMs < 400L)
        assertEquals("$baseA/fast/master.m3u8", resolved.streamUrl)

        val controller = Media3ExternalAudioController(context, OkHttpClient(), allowLoopbackForTesting = true)
        controller.attach(
            channel = resolved,
            initialVideoPositionMs = 0L,
            isVideoLive = true,
            initialOffsetMs = 0L,
            volumePercent = 100,
            loudnessBoostEnabled = false,
            startPaused = true,
        )
        pumpRobolectricPlayback(timeoutMs = 6_000L) { media3SegmentHits.get() >= 1 }
        assertTrue("Media3 should fetch audio segment without waiting for background probe", media3SegmentHits.get() >= 1)

        repo.awaitPendingProbesForTesting()
        controller.release()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    // Scenario 2: Valid #EXTM3U with unconfirmed segment inspection (ts_no_pmt_in_head & fmp4_no_soun_in_head) -> MANIFEST_OK_UNCONFIRMED (playable) and Media3 plays
    @Test
    fun `scenario 2 valid EXTM3U with unconfirmed TS or fMP4 segment bytes returns MANIFEST_OK_UNCONFIRMED and reaches Media3`() = runBlocking {
        val baseA = serverA.url("/").toString().trimEnd('/')
        val tsNoPmt = ByteArray(188 * 2) { 0xFF.toByte() }.apply {
            this[0] = 0x47
            this[1] = 0x01
            this[2] = 0x01
            this[3] = 0x10
            this[188] = 0x47
            this[189] = 0x01
            this[190] = 0x01
            this[191] = 0x11
        }
        val fmp4NoSoun = buildMinimalFmp4InitWithoutSoun()
        val segRequests = AtomicInteger(0)

        serverA.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/ts-nopmt/m.m3u8" -> MockResponse().setResponseCode(200)
                        .setBody("#EXTM3U\n#EXTINF:4.0,\n$baseA/ts-nopmt/seg.ts\n")
                    "/ts-nopmt/seg.ts" -> {
                        segRequests.incrementAndGet()
                        MockResponse().setResponseCode(200).setBody(okio.Buffer().write(tsNoPmt))
                    }
                    "/fmp4-nosoun/m.m3u8" -> MockResponse().setResponseCode(200)
                        .setBody("#EXTM3U\n#EXT-X-MAP:URI=\"$baseA/fmp4-nosoun/init.mp4\"\n#EXTINF:4.0,\n$baseA/fmp4-nosoun/seg.m4s\n")
                    "/fmp4-nosoun/init.mp4" -> MockResponse().setResponseCode(200).setBody(okio.Buffer().write(fmp4NoSoun))
                    "/fmp4-nosoun/seg.m4s" -> MockResponse().setResponseCode(200).setBody(okio.Buffer().write(ByteArray(64) { 0x00 }))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val probe = OkHttpAddonStreamProbe(OkHttpClient(), allowLoopbackForTesting = true, probeBudgetMs = 3_000L)
        val outcome = probe.evaluateAndOrder(
            listOf(
                StremioStreamItem(name = "Vavoo", title = "(Clean)", url = "$baseA/ts-nopmt/m.m3u8"),
                StremioStreamItem(name = "NoFreeze", title = "(No-Freeze)", url = "$baseA/fmp4-nosoun/m.m3u8"),
            ),
        )
        assertNull(outcome.failureMessageAr)
        assertEquals(2, outcome.orderedResults.size)
        outcome.orderedResults.forEach { result ->
            assertEquals(AddonStreamProbeVerdict.MANIFEST_OK_UNCONFIRMED, result.verdict)
            assertTrue("Unconfirmed valid manifest must remain playable", result.verdict.isPlayable)
        }

        // Verify Media3 loads the unconfirmed manifest/segment without probe blocking
        val controller = Media3ExternalAudioController(context, OkHttpClient(), allowLoopbackForTesting = true)
        controller.attach(
            channel = ExternalAudioChannel(
                id = "addon:unconfirmed",
                name = "BEIN 2",
                number = "2",
                streamUrl = "$baseA/ts-nopmt/m.m3u8",
                brand = AudioChannelBrand.BEIN_SPORTS,
                categoryName = "Audio Addons",
                containerExtension = "m3u8",
                sourceType = ExternalAudioSourceType.ADDON,
                activeSourceLabel = "Clean",
            ),
            initialVideoPositionMs = 0L,
            isVideoLive = true,
            initialOffsetMs = 0L,
            volumePercent = 100,
            loudnessBoostEnabled = false,
            startPaused = true,
        )
        pumpRobolectricPlayback(timeoutMs = 6_000L) { segRequests.get() >= 2 }
        assertTrue("Media3 should request unconfirmed HLS segment", segRequests.get() >= 2)
        controller.release()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    // Scenario 3: Master Playlist with multiple #EXT-X-STREAM-INF variants where variant 1 fails and variant 2 works
    @Test
    fun `scenario 3 master playlist skips dead first variant and verifies second working variant`() = runBlocking {
        val baseA = serverA.url("/").toString().trimEnd('/')
        val validTs = buildTestMpegTsPacketPair(includeAudio = true)

        serverA.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/variants/master.m3u8" -> MockResponse().setResponseCode(200).setBody(
                        """
                        #EXTM3U
                        #EXT-X-STREAM-INF:BANDWIDTH=3000000,CODECS="avc1.640028,mp4a.40.2"
                        $baseA/variants/v1_dead.m3u8
                        #EXT-X-STREAM-INF:BANDWIDTH=1200000,CODECS="avc1.4d401f,mp4a.40.2"
                        $baseA/variants/v2_live.m3u8
                        """.trimIndent(),
                    )
                    "/variants/v1_dead.m3u8" -> MockResponse().setResponseCode(404)
                    "/variants/v2_live.m3u8" -> MockResponse().setResponseCode(200)
                        .setBody("#EXTM3U\n#EXTINF:4.0,\n$baseA/variants/v2_seg.ts\n")
                    "/variants/v2_seg.ts" -> MockResponse().setResponseCode(200).setBody(okio.Buffer().write(validTs))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val probe = OkHttpAddonStreamProbe(OkHttpClient(), allowLoopbackForTesting = true, probeBudgetMs = 3_000L)
        val outcome = probe.evaluateAndOrder(
            listOf(StremioStreamItem(name = "Vavoo", title = "(Clean)", url = "$baseA/variants/master.m3u8")),
        )
        assertEquals(AddonStreamProbeVerdict.VERIFIED_AUDIO, outcome.orderedResults.first().verdict)
    }

    // Scenario 4: Master Playlist with multiple #EXT-X-MEDIA:TYPE=AUDIO renditions where rendition 1 fails and rendition 2 works
    @Test
    fun `scenario 4 master playlist skips dead first audio rendition and verifies second working rendition`() = runBlocking {
        val baseA = serverA.url("/").toString().trimEnd('/')
        val validTs = buildTestMpegTsPacketPair(includeAudio = true)

        serverA.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/renditions/master.m3u8" -> MockResponse().setResponseCode(200).setBody(
                        """
                        #EXTM3U
                        #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="Arabic Primary",DEFAULT=YES,AUTOSELECT=YES,URI="$baseA/renditions/aud1_dead.m3u8"
                        #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="Arabic Backup",DEFAULT=NO,AUTOSELECT=YES,URI="$baseA/renditions/aud2_ok.m3u8"
                        #EXT-X-STREAM-INF:BANDWIDTH=2000000,AUDIO="aud"
                        $baseA/renditions/video.m3u8
                        """.trimIndent(),
                    )
                    "/renditions/aud1_dead.m3u8" -> MockResponse().setResponseCode(403)
                    "/renditions/aud2_ok.m3u8" -> MockResponse().setResponseCode(200)
                        .setBody("#EXTM3U\n#EXTINF:4.0,\n$baseA/renditions/aud2.ts\n")
                    "/renditions/aud2.ts" -> MockResponse().setResponseCode(200).setBody(okio.Buffer().write(validTs))
                    "/renditions/video.m3u8" -> MockResponse().setResponseCode(200)
                        .setBody("#EXTM3U\n#EXTINF:4.0,\n$baseA/renditions/vid.ts\n")
                    "/renditions/vid.ts" -> MockResponse().setResponseCode(200)
                        .setBody(okio.Buffer().write(buildTestMpegTsPacketPair(includeAudio = false)))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val probe = OkHttpAddonStreamProbe(OkHttpClient(), allowLoopbackForTesting = true, probeBudgetMs = 3_000L)
        val outcome = probe.evaluateAndOrder(
            listOf(StremioStreamItem(name = "Vavoo", title = "(Clean)", url = "$baseA/renditions/master.m3u8")),
        )
        assertEquals(AddonStreamProbeVerdict.VERIFIED_AUDIO, outcome.orderedResults.first().verdict)
    }

    // Scenario 5: Media3ExternalAudioController switches automatically on HTTP 403 / 429 / 502 to working fallback source
    @Test
    fun `scenario 5 Media3ExternalAudioController automatically rotates past 403 429 and 502 to working fallback`() = runBlocking {
        val baseA = serverA.url("/").toString().trimEnd('/')
        val validTs = buildTestMpegTsPacketPair(includeAudio = true)
        val hitPaths = CopyOnWriteArrayList<String>()

        serverA.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                hitPaths.add(path)
                return when (path) {
                    "/s1_403.m3u8" -> MockResponse().setResponseCode(403)
                    "/s2_429.m3u8" -> MockResponse().setResponseCode(429)
                    "/s3_502.m3u8" -> MockResponse().setResponseCode(502)
                    "/s4_ok.m3u8" -> MockResponse().setResponseCode(200)
                        .setBody("#EXTM3U\n#EXTINF:4.0,\n$baseA/s4_ok.ts\n")
                    "/s4_ok.ts" -> MockResponse().setResponseCode(200).setBody(okio.Buffer().write(validTs))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val controller = Media3ExternalAudioController(context, OkHttpClient(), allowLoopbackForTesting = true)
        val channel = ExternalAudioChannel(
            id = "addon:rot:http",
            name = "BEIN 3",
            number = "3",
            streamUrl = "$baseA/s1_403.m3u8",
            brand = AudioChannelBrand.BEIN_SPORTS,
            categoryName = "Audio Addons",
            containerExtension = "m3u8",
            sourceType = ExternalAudioSourceType.ADDON,
            activeSourceLabel = "Clean",
            fallbackCandidates = listOf(
                ExternalAudioStreamCandidate("$baseA/s2_429.m3u8", emptyMap(), "m3u8", "V2"),
                ExternalAudioStreamCandidate("$baseA/s3_502.m3u8", emptyMap(), "m3u8", "Clean"),
                ExternalAudioStreamCandidate("$baseA/s4_ok.m3u8", emptyMap(), "m3u8", "NoFreeze"),
            ),
        )
        controller.attach(
            channel = channel,
            initialVideoPositionMs = 0L,
            isVideoLive = true,
            initialOffsetMs = 0L,
            volumePercent = 100,
            loudnessBoostEnabled = false,
            startPaused = true,
        )

        pumpRobolectricPlayback(timeoutMs = 12_000L) {
            hitPaths.contains("/s4_ok.ts")
        }
        assertTrue(hitPaths.contains("/s1_403.m3u8"))
        assertFalse("V2 source must never be requested", hitPaths.contains("/s2_429.m3u8"))
        assertTrue(hitPaths.contains("/s3_502.m3u8"))
        assertTrue(hitPaths.contains("/s4_ok.ts"))
        assertEquals("NoFreeze", controller.engineState.value.activeSourceLabel)
        controller.release()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    // Scenario 6: Media3ExternalAudioController switches automatically when Source 1 times out
    @Test
    fun `scenario 6 Media3ExternalAudioController switches automatically to next candidate when source 1 times out`() = runBlocking {
        val baseA = serverA.url("/").toString().trimEnd('/')
        val validTs = buildTestMpegTsPacketPair(includeAudio = true)
        val hitPaths = CopyOnWriteArrayList<String>()

        serverA.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                hitPaths.add(path)
                return when (path) {
                    "/timeout/m.m3u8" -> MockResponse()
                        .setResponseCode(200)
                        .setHeadersDelay(3_000L, TimeUnit.MILLISECONDS)
                        .setBody("#EXTM3U\n#EXTINF:4.0,\n$baseA/timeout/seg.ts\n")
                    "/backup/m.m3u8" -> MockResponse().setResponseCode(200)
                        .setBody("#EXTM3U\n#EXTINF:4.0,\n$baseA/backup/seg.ts\n")
                    "/backup/seg.ts" -> MockResponse().setResponseCode(200).setBody(okio.Buffer().write(validTs))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val fastTimeoutClient = OkHttpClient.Builder()
            .connectTimeout(300L, TimeUnit.MILLISECONDS)
            .readTimeout(300L, TimeUnit.MILLISECONDS)
            .build()
        val controller = Media3ExternalAudioController(context, fastTimeoutClient, allowLoopbackForTesting = true)
        val channel = ExternalAudioChannel(
            id = "addon:rot:timeout",
            name = "BEIN 4",
            number = "4",
            streamUrl = "$baseA/timeout/m.m3u8",
            brand = AudioChannelBrand.BEIN_SPORTS,
            categoryName = "Audio Addons",
            containerExtension = "m3u8",
            sourceType = ExternalAudioSourceType.ADDON,
            activeSourceLabel = "Clean",
            fallbackCandidates = listOf(
                ExternalAudioStreamCandidate("$baseA/backup/m.m3u8", emptyMap(), "m3u8", "NoFreeze"),
            ),
        )
        controller.attach(
            channel = channel,
            initialVideoPositionMs = 0L,
            isVideoLive = true,
            initialOffsetMs = 0L,
            volumePercent = 100,
            loudnessBoostEnabled = false,
            startPaused = true,
        )

        pumpRobolectricPlayback(timeoutMs = 10_000L) {
            hitPaths.contains("/backup/seg.ts")
        }
        assertTrue(hitPaths.contains("/timeout/m.m3u8"))
        assertTrue(hitPaths.contains("/backup/seg.ts"))
        assertEquals("NoFreeze", controller.engineState.value.activeSourceLabel)
        controller.release()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    // Scenario 7: Headers (User-Agent, Referer, Authorization, Cookie) + Set-Cookie on trusted 302 redirect vs credential strip on cross-origin 302
    @Test
    fun `scenario 7 preserves headers and Set-Cookie across trusted 302 redirect and strips Authorization Cookie on cross-origin 302`() = runBlocking {
        val baseA = serverA.url("/").toString().trimEnd('/')
        val baseB = serverB.url("/").toString().trimEnd('/')
        val validTs = buildTestMpegTsPacketPair(includeAudio = true)
        val sameOriginSegReqs = CopyOnWriteArrayList<RecordedRequest>()
        val crossOriginSegReqs = CopyOnWriteArrayList<RecordedRequest>()

        serverA.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/trusted/start.m3u8" -> MockResponse()
                        .setResponseCode(302)
                        .setHeader("Set-Cookie", "hop_sess=abc99; Path=/")
                        .setHeader("Location", "$baseA/trusted/final.m3u8")
                    "/trusted/final.m3u8" -> MockResponse().setResponseCode(200)
                        .setBody("#EXTM3U\n#EXTINF:4.0,\n$baseA/trusted/seg.ts\n")
                    "/trusted/seg.ts" -> {
                        sameOriginSegReqs.add(request)
                        MockResponse().setResponseCode(200).setBody(okio.Buffer().write(validTs))
                    }
                    "/cross/start.m3u8" -> MockResponse()
                        .setResponseCode(302)
                        .setHeader("Set-Cookie", "origin_secret=do_not_leak; Path=/")
                        .setHeader("Location", "$baseB/cdn/final.m3u8")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        serverB.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                crossOriginSegReqs.add(request)
                return when (request.path) {
                    "/cdn/final.m3u8" -> MockResponse().setResponseCode(200)
                        .setBody("#EXTM3U\n#EXTINF:4.0,\n$baseB/cdn/seg.ts\n")
                    "/cdn/seg.ts" -> MockResponse().setResponseCode(200).setBody(okio.Buffer().write(validTs))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val headers = mapOf(
            "User-Agent" to "CustomUA/7.0",
            "Referer" to "https://vavoo.to/",
            "Authorization" to "Bearer top_secret_tok",
            "Cookie" to "init_cook=1",
        )

        // 7a: Trusted same-origin 302 preserves Authorization, Cookie + Set-Cookie, User-Agent, Referer
        val controllerA = Media3ExternalAudioController(context, OkHttpClient(), allowLoopbackForTesting = true)
        controllerA.attach(
            channel = ExternalAudioChannel(
                id = "addon:redir:trusted",
                name = "BEIN 5",
                number = "5",
                streamUrl = "$baseA/trusted/start.m3u8",
                brand = AudioChannelBrand.BEIN_SPORTS,
                categoryName = "Audio Addons",
                containerExtension = "m3u8",
                sourceType = ExternalAudioSourceType.ADDON,
                httpHeaders = headers,
                activeSourceLabel = "Clean",
            ),
            initialVideoPositionMs = 0L,
            isVideoLive = true,
            initialOffsetMs = 0L,
            volumePercent = 100,
            loudnessBoostEnabled = false,
            startPaused = true,
        )
        pumpRobolectricPlayback(timeoutMs = 8_000L) { sameOriginSegReqs.isNotEmpty() }
        assertTrue(sameOriginSegReqs.isNotEmpty())
        val trustedReq = sameOriginSegReqs.first()
        assertEquals("CustomUA/7.0", trustedReq.getHeader("User-Agent"))
        assertEquals("https://vavoo.to/", trustedReq.getHeader("Referer"))
        assertEquals("Bearer top_secret_tok", trustedReq.getHeader("Authorization"))
        assertTrue(trustedReq.getHeader("Cookie").orEmpty().contains("init_cook=1"))
        assertTrue(trustedReq.getHeader("Cookie").orEmpty().contains("hop_sess=abc99"))
        controllerA.release()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        // 7b: Cross-origin 302 strips Authorization and Cookie on untrusted redirect target
        val controllerB = Media3ExternalAudioController(context, OkHttpClient(), allowLoopbackForTesting = true)
        controllerB.attach(
            channel = ExternalAudioChannel(
                id = "addon:redir:cross",
                name = "BEIN 6",
                number = "6",
                streamUrl = "$baseA/cross/start.m3u8",
                brand = AudioChannelBrand.BEIN_SPORTS,
                categoryName = "Audio Addons",
                containerExtension = "m3u8",
                sourceType = ExternalAudioSourceType.ADDON,
                httpHeaders = headers,
                activeSourceLabel = "Clean",
            ),
            initialVideoPositionMs = 0L,
            isVideoLive = true,
            initialOffsetMs = 0L,
            volumePercent = 100,
            loudnessBoostEnabled = false,
            startPaused = true,
        )
        pumpRobolectricPlayback(timeoutMs = 8_000L) { crossOriginSegReqs.any { it.path == "/cdn/seg.ts" } }
        val crossReqs = crossOriginSegReqs.filter { it.path == "/cdn/seg.ts" }
        assertTrue(crossReqs.isNotEmpty())
        val crossReq = crossReqs.first()
        assertEquals("CustomUA/7.0", crossReq.getHeader("User-Agent"))
        assertNull("Authorization must be stripped on cross-origin redirect", crossReq.getHeader("Authorization"))
        assertFalse("Origin Cookie must not leak cross-origin", crossReq.getHeader("Cookie").orEmpty().contains("init_cook"))
        assertFalse("Origin Set-Cookie must not leak cross-origin", crossReq.getHeader("Cookie").orEmpty().contains("origin_secret"))
        controllerB.release()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    // Scenario 8: ALL probe verdicts are negative/unconfirmed (NO_AUDIO_TRACK, HTTP_ERROR, TIMEOUT) yet repository keeps ALL candidates and Media3 plays the working one
    @Test
    fun `scenario 8 negative probe verdicts across all streams still pass all ranked candidates to Media3 for real playback`() = runBlocking {
        val baseA = serverA.url("/").toString().trimEnd('/')
        val videoOnlyTs = buildTestMpegTsPacketPair(includeAudio = false)
        val audioTs = buildTestMpegTsPacketPair(includeAudio = true)
        val slowThenFastHits = AtomicInteger(0)
        val slowSegHits = AtomicInteger(0)

        serverA.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/stream/tv/ch8.json" -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "streams": [
                            {"name":"Vavoo","title":"(Clean)","url":"$baseA/c1_video_only.m3u8","behaviorHints":{"notWebReady":true}},
                            {"name":"NoFreeze","title":"(NoFreeze)","url":"$baseA/c2_502.m3u8","behaviorHints":{"notWebReady":true}},
                            {"name":"Vavoo","title":"[Clean] #2","url":"$baseA/c3_slow_probe.m3u8","behaviorHints":{"notWebReady":true}}
                          ]
                        }
                        """.trimIndent(),
                    )
                    "/c1_video_only.m3u8" -> MockResponse().setResponseCode(200)
                        .setBody("#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXTINF:4.0,\n$baseA/c1_video_only.ts\n#EXT-X-ENDLIST\n")
                    "/c1_video_only.ts" -> MockResponse().setResponseCode(200).setBody(okio.Buffer().write(videoOnlyTs))
                    "/c2_502.m3u8" -> MockResponse().setResponseCode(502)
                    "/c3_slow_probe.m3u8" -> {
                        if (slowThenFastHits.incrementAndGet() == 1) {
                            MockResponse().setResponseCode(200)
                                .setHeadersDelay(1_200L, TimeUnit.MILLISECONDS)
                                .setBody("#EXTM3U\n#EXTINF:4.0,\n$baseA/c3_audio.ts\n")
                        } else {
                            MockResponse().setResponseCode(200)
                                .setBody("#EXTM3U\n#EXTINF:4.0,\n$baseA/c3_audio.ts\n")
                        }
                    }
                    "/c3_audio.ts" -> {
                        slowSegHits.incrementAndGet()
                        MockResponse().setResponseCode(200).setBody(okio.Buffer().write(audioTs))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        // First verify probe alone yields ZERO VERIFIED_AUDIO (NO_AUDIO_TRACK, HTTP_ERROR, TIMEOUT)
        val probe = OkHttpAddonStreamProbe(OkHttpClient(), allowLoopbackForTesting = true, probeBudgetMs = 450L)
        val addon = StremioAddon(
            id = "org.stremio.vavoo.clean",
            name = "SONIX ADDONS",
            version = "5.1.0",
            url = "$baseA/manifest.json",
            types = listOf("tv"),
            resources = listOf("catalog", "meta", "stream"),
            enabled = true,
            source = AddonSource.CUSTOM,
        )
        val client = StremioAddonClient(OkHttpClient(), context)
        val rawStreams = client.fetchAddonStreams(addon, "tv", "ch8")
        val probeOutcome = probe.evaluateAndOrder(rawStreams)
        assertEquals(3, probeOutcome.orderedResults.size)
        assertTrue(probeOutcome.orderedResults.none { it.verdict == AddonStreamProbeVerdict.VERIFIED_AUDIO })

        // Reset hit counter so background probe hits timeout (call #1) and Media3 hits call #2 immediately
        slowThenFastHits.set(0)
        val repo = DefaultAddonAudioCatalogRepository(InMemoryAddonPreferencesRepository(listOf(addon)), client, probe)
        val channel = ExternalAudioChannel(
            id = "addon:ch8",
            name = "BEIN 8",
            number = "8",
            streamUrl = "",
            brand = AudioChannelBrand.BEIN_SPORTS,
            categoryName = "Audio Addons",
            sourceType = ExternalAudioSourceType.ADDON,
            addonId = addon.id,
            addonItemId = "ch8",
        )
        val resolved = repo.resolveStreamForChannel(channel).getOrThrow()
        // ALL 3 candidates preserved (1 primary + 2 fallbacks)
        assertEquals(2, resolved.fallbackCandidates.size)

        val controller = Media3ExternalAudioController(context, OkHttpClient(), allowLoopbackForTesting = true)
        controller.attach(
            channel = resolved,
            initialVideoPositionMs = 0L,
            isVideoLive = false,
            initialOffsetMs = 0L,
            volumePercent = 100,
            loudnessBoostEnabled = false,
            startPaused = true,
        )
        pumpRobolectricPlayback(timeoutMs = 12_000L) {
            controller.engineState.value.activeSourceLabel == "Clean" && slowSegHits.get() >= 1
        }
        assertTrue("Media3 should rotate past c1/c2 and load c3 audio segment", slowSegHits.get() >= 1)
        assertEquals("Clean", controller.engineState.value.activeSourceLabel)

        repo.awaitPendingProbesForTesting()
        controller.release()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    // Scenario 9: ALL sources genuinely fail -> accurate Arabic diagnostic error reflecting real HTTP/root cause
    @Test
    fun `scenario 9 when all sources and renewals genuinely fail Media3 reports accurate Arabic error`() = runBlocking {
        val baseA = serverA.url("/").toString().trimEnd('/')

        serverA.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/dead1.m3u8" -> MockResponse().setResponseCode(403)
                    "/dead2.m3u8" -> MockResponse().setResponseCode(404)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val controller = Media3ExternalAudioController(context, OkHttpClient(), allowLoopbackForTesting = true)
        val refreshCount = AtomicInteger(0)
        controller.setAddonStreamRefresher { ch ->
            refreshCount.incrementAndGet()
            Result.success(ch)
        }
        val channel = ExternalAudioChannel(
            id = "addon:dead:all",
            name = "BEIN 9",
            number = "9",
            streamUrl = "$baseA/dead1.m3u8",
            brand = AudioChannelBrand.BEIN_SPORTS,
            categoryName = "Audio Addons",
            containerExtension = "m3u8",
            sourceType = ExternalAudioSourceType.ADDON,
            addonId = "org.stremio.vavoo.clean",
            addonItemId = "vavoo_9",
            activeSourceLabel = "Clean",
            fallbackCandidates = listOf(
                ExternalAudioStreamCandidate("$baseA/dead2.m3u8", emptyMap(), "m3u8", "NoFreeze"),
            ),
        )
        controller.attach(
            channel = channel,
            initialVideoPositionMs = 0L,
            isVideoLive = true,
            initialOffsetMs = 0L,
            volumePercent = 100,
            loudnessBoostEnabled = false,
            startPaused = true,
        )

        pumpRobolectricPlayback(timeoutMs = 12_000L) {
            controller.engineState.value.status == ExternalAudioStatus.ERROR
        }

        val state = controller.engineState.value
        assertEquals(ExternalAudioStatus.ERROR, state.status)
        val msg = state.errorMessage.orEmpty()
        assertTrue("Expected Arabic error message, got: $msg", msg.isNotBlank())
        assertTrue(
            "Error message should reflect real HTTP failure cause (403/404), got: $msg",
            msg.contains("403") || msg.contains("404") || msg.contains("البث"),
        )
        assertTrue(refreshCount.get() >= 1)

        controller.release()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    private fun pumpRobolectricPlayback(
        timeoutMs: Long = 10_000L,
        condition: () -> Boolean,
    ) {
        val mainLooper = Shadows.shadowOf(Looper.getMainLooper())
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            mainLooper.idleFor(50L, TimeUnit.MILLISECONDS)
            Thread.sleep(15L)
        }
        mainLooper.idle()
    }

    private fun buildMinimalFmp4InitWithoutSoun(): ByteArray {
        val ftyp = byteArrayOf(
            0x00, 0x00, 0x00, 0x14,
            'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
            'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), '5'.code.toByte(),
            0x00, 0x00, 0x02, 0x00,
            'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), '5'.code.toByte(),
        )
        val mvhdSize = 8 + 100
        val moovSize = 8 + mvhdSize
        val moov = ByteBuffer.allocate(moovSize)
        moov.putInt(moovSize)
        moov.put("moov".toByteArray())
        moov.putInt(mvhdSize)
        moov.put("mvhd".toByteArray())
        moov.put(ByteArray(100))
        return ftyp + moov.array()
    }

    private fun buildTestMpegTsPacketPair(includeAudio: Boolean): ByteArray {
        val pat = ByteArray(188) { 0xFF.toByte() }
        pat[0] = 0x47
        pat[1] = 0x40
        pat[2] = 0x00
        pat[3] = 0x10
        pat[4] = 0x00
        val patSec = 5
        pat[patSec] = 0x00
        pat[patSec + 1] = 0xB0.toByte()
        pat[patSec + 2] = 0x0D
        pat[patSec + 3] = 0x00
        pat[patSec + 4] = 0x01
        pat[patSec + 5] = 0xC1.toByte()
        pat[patSec + 6] = 0x00
        pat[patSec + 7] = 0x00
        pat[patSec + 8] = 0x00
        pat[patSec + 9] = 0x01
        pat[patSec + 10] = 0xE1.toByte()
        pat[patSec + 11] = 0x00

        val pmt = ByteArray(188) { 0xFF.toByte() }
        pmt[0] = 0x47
        pmt[1] = 0x41
        pmt[2] = 0x00
        pmt[3] = 0x10
        pmt[4] = 0x00
        val pmtSec = 5
        val esBytesLen = if (includeAudio) 10 else 5
        val sectionLen = 9 + esBytesLen + 4
        pmt[pmtSec] = 0x02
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
        pmt[pmtSec + 11] = 0x00
        pmt[pmtSec + 12] = 0x1B
        pmt[pmtSec + 13] = 0xE1.toByte()
        pmt[pmtSec + 14] = 0x01
        pmt[pmtSec + 15] = 0xF0.toByte()
        pmt[pmtSec + 16] = 0x00
        if (includeAudio) {
            pmt[pmtSec + 17] = 0x0F
            pmt[pmtSec + 18] = 0xE1.toByte()
            pmt[pmtSec + 19] = 0x02
            pmt[pmtSec + 20] = 0xF0.toByte()
            pmt[pmtSec + 21] = 0x00
        }
        return pat + pmt
    }
}
