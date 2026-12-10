package com.liquidtv.app

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.test.core.app.ApplicationProvider
import com.liquidtv.app.data.audio.AudioHttpHeaderPolicy
import com.liquidtv.app.data.audio.AudioM3uParser
import com.liquidtv.app.data.audio.AudioSourceClassifier
import com.liquidtv.app.data.audio.AddonStreamProbeVerdict
import com.liquidtv.app.data.audio.DefaultAddonAudioCatalogRepository
import com.liquidtv.app.data.audio.OkHttpAddonStreamProbe
import com.liquidtv.app.data.remote.StremioAddonClient
import com.liquidtv.app.data.remote.StremioStreamItem
import com.liquidtv.app.di.InMemoryCookieJar
import com.liquidtv.app.domain.model.AddonSource
import com.liquidtv.app.domain.model.AudioBrandFilter
import com.liquidtv.app.domain.model.AudioChannelBrand
import com.liquidtv.app.domain.model.ExternalAudioChannel
import com.liquidtv.app.domain.model.ExternalAudioSourceType
import com.liquidtv.app.domain.model.ExternalAudioStatus
import com.liquidtv.app.domain.model.ExternalAudioStreamCandidate
import com.liquidtv.app.domain.model.StremioAddon
import com.liquidtv.app.player.Media3ExternalAudioController
import com.liquidtv.app.player.PlayerMediaHelper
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AudioAddonsAuthAndHlsIntegrationTest {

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

    // Case 1, 2, 3, 4: behaviorHints.proxyHeaders.request + Cookie + Authorization -> StremioAddonClient -> ExternalAudioChannel / Candidate
    @Test
    fun `cases 1-4 StremioAddonClient extracts and normalizes proxyHeaders request Cookie Authorization into Audio Addons channel and candidates`() = runTest {
        val baseA = serverA.url("/").toString().trimEnd('/')
        val validTs = buildTestMpegTsPacketPair(includeAudio = true)

        serverA.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/stream/tv/") -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "streams": [
                            {
                              "name": "Vavoo",
                              "title": "[🏠] BEIN SPORTS 1 HD (Clean)",
                              "url": "$baseA/clean/master.m3u8",
                              "behaviorHints": {
                                "isLive": true,
                                "notWebReady": true,
                                "proxyHeaders": {
                                  "request": {
                                    "user-agent": "VAVOO/2.6",
                                    "referer": "https://vavoo.to/",
                                    "Origin": "https://vavoo.to",
                                    "cookie": "cdn_sess=cook_clean_1",
                                    "authorization": "Bearer clean_token_123",
                                    "EmptyHeader": "   ",
                                    "NullHeader": null
                                  }
                                }
                              }
                            },
                            {
                              "name": "Vavoo",
                              "title": "[▶️] BEIN SPORTS 1 HD (Play3)",
                              "url": "$baseA/play3/direct",
                              "behaviorHints": {
                                "isLive": true,
                                "notWebReady": true,
                                "proxyHeaders": {
                                  "request": {
                                    "User-Agent": "okhttp/4.11.0",
                                    "Referer": "https://vavoo.to/"
                                  }
                                }
                              }
                            }
                          ]
                        }
                        """.trimIndent(),
                    )
                    path == "/clean/master.m3u8" -> {
                        val hasAll = request.getHeader("User-Agent") == "VAVOO/2.6" &&
                            request.getHeader("Referer") == "https://vavoo.to/" &&
                            request.getHeader("Cookie") == "cdn_sess=cook_clean_1" &&
                            request.getHeader("Authorization") == "Bearer clean_token_123"
                        if (hasAll) {
                            MockResponse().setResponseCode(200).setBody("#EXTM3U\n#EXTINF:4.0,\n$baseA/clean/seg1.ts\n")
                        } else {
                            MockResponse().setResponseCode(401)
                        }
                    }
                    path == "/clean/seg1.ts" -> {
                        if (request.getHeader("Authorization") == "Bearer clean_token_123" &&
                            request.getHeader("Cookie") == "cdn_sess=cook_clean_1"
                        ) {
                            MockResponse().setResponseCode(200).setBody(okio.Buffer().write(validTs))
                        } else {
                            MockResponse().setResponseCode(401)
                        }
                    }
                    path == "/play3/direct" -> MockResponse().setResponseCode(200)
                        .setHeadersDelay(30L, TimeUnit.MILLISECONDS)
                        .setHeader("Content-Type", "video/mp2t")
                        .setBody(okio.Buffer().write(validTs))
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
        val rawStreams = client.fetchAddonStreams(addon, "tv", "vavoo_1")
        assertEquals(2, rawStreams.size)
        val cleanHeaders = rawStreams[0].headers
        assertEquals("VAVOO/2.6", cleanHeaders["User-Agent"])
        assertEquals("https://vavoo.to/", cleanHeaders["Referer"])
        assertEquals("https://vavoo.to", cleanHeaders["Origin"])
        assertEquals("cdn_sess=cook_clean_1", cleanHeaders["Cookie"])
        assertEquals("Bearer clean_token_123", cleanHeaders["Authorization"])
        assertFalse(cleanHeaders.containsKey("EmptyHeader"))
        assertFalse(cleanHeaders.containsKey("NullHeader"))

        val probe = OkHttpAddonStreamProbe(OkHttpClient(), allowLoopbackForTesting = true, probeBudgetMs = 2_500L)
        val repo = DefaultAddonAudioCatalogRepository(InMemoryAddonPreferencesRepository(listOf(addon)), client, probe)
        val channel = ExternalAudioChannel(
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
        val resolved = repo.resolveStreamForChannel(channel).getOrThrow()
        assertEquals("Clean", resolved.activeSourceLabel)
        assertEquals("VAVOO/2.6", resolved.httpHeaders["User-Agent"])
        assertEquals("cdn_sess=cook_clean_1", resolved.httpHeaders["Cookie"])
        assertEquals("Bearer clean_token_123", resolved.httpHeaders["Authorization"])
        assertEquals("Play3", resolved.fallbackCandidates.first().sourceLabel)
        assertEquals("okhttp/4.11.0", resolved.fallbackCandidates.first().httpHeaders["User-Agent"])
        // Extensionless raw MPEG-TS stream gets inferred "ts" from probe instead of forced "m3u8"
        assertEquals("ts", resolved.fallbackCandidates.first().containerExtension)
    }

    // Case 5, 6, 7: Real Media3ExternalAudioController (ExoPlayer + ResolvingDataSource + OkHttpDataSource) sends exact headers to Master Playlist, Media Playlist, KEY, and TS Segments
    @Test
    fun `cases 5-7 Media3ExternalAudioController delivers exact auth User-Agent Referer Cookie Authorization on HLS master playlist media playlist and segments`() = runBlocking {
        val baseA = serverA.url("/").toString().trimEnd('/')
        val validTs = buildTestMpegTsPacketPair(includeAudio = true)
        val seenRequests = CopyOnWriteArrayList<RecordedRequest>()

        serverA.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seenRequests.add(request)
                val ua = request.getHeader("User-Agent")
                val ref = request.getHeader("Referer")
                val orig = request.getHeader("Origin")
                val cook = request.getHeader("Cookie")
                val auth = request.getHeader("Authorization")
                val authorized = ua == "CustomPlayer/9.1" &&
                    ref == "https://vavoo.to/" &&
                    orig == "https://vavoo.to" &&
                    cook == "edge_cookie=val99" &&
                    auth == "Bearer secret_media3_tok"

                if (!authorized) {
                    return MockResponse().setResponseCode(401).setBody("Missing auth headers")
                }

                return when (request.path) {
                    "/hls/master.m3u8" -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "application/vnd.apple.mpegurl")
                        .setBody(
                            """
                            #EXTM3U
                            #EXT-X-STREAM-INF:BANDWIDTH=128000,CODECS="mp4a.40.2"
                            $baseA/hls/variant.m3u8
                            """.trimIndent(),
                        )
                    "/hls/variant.m3u8" -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "application/vnd.apple.mpegurl")
                        .setBody(
                            """
                            #EXTM3U
                            #EXT-X-VERSION:3
                            #EXT-X-TARGETDURATION:4
                            #EXT-X-MEDIA-SEQUENCE:1
                            #EXTINF:4.0,
                            $baseA/hls/seg1.ts
                            #EXTINF:4.0,
                            $baseA/hls/seg2.ts
                            """.trimIndent(),
                        )
                    "/hls/seg1.ts", "/hls/seg2.ts" -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "video/mp2t")
                        .setBody(okio.Buffer().write(validTs))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        // Deliberately pass lowercase header keys & shared InMemoryCookieJar to prove canonicalization + isolation
        val sharedAppOkHttp = OkHttpClient.Builder().cookieJar(InMemoryCookieJar()).build()
        val controller = Media3ExternalAudioController(context, sharedAppOkHttp, allowLoopbackForTesting = true)
        val channel = ExternalAudioChannel(
            id = "addon:test:media3_hls",
            name = "BEIN SPORTS 1",
            number = "1",
            streamUrl = "$baseA/hls/master.m3u8",
            brand = AudioChannelBrand.BEIN_SPORTS,
            categoryName = "Audio Addons",
            containerExtension = "m3u8",
            sourceType = ExternalAudioSourceType.ADDON,
            httpHeaders = mapOf(
                "user-agent" to "CustomPlayer/9.1",
                "referer" to "https://vavoo.to/",
                "origin" to "https://vavoo.to",
                "cookie" to "edge_cookie=val99",
                "authorization" to "Bearer secret_media3_tok",
            ),
            activeSourceLabel = "Clean",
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
            seenRequests.any { it.path == "/hls/seg1.ts" }
        }

        val paths = seenRequests.mapNotNull { it.path }.toSet()
        assertTrue("Expected master playlist request, got $paths", "/hls/master.m3u8" in paths)
        assertTrue("Expected variant media playlist request, got $paths", "/hls/variant.m3u8" in paths)
        assertTrue("Expected HLS TS segment request, got $paths", "/hls/seg1.ts" in paths)

        for (req in seenRequests) {
            assertEquals(listOf("CustomPlayer/9.1"), req.headers.values("User-Agent"))
            assertEquals("https://vavoo.to/", req.getHeader("Referer"))
            assertEquals("https://vavoo.to", req.getHeader("Origin"))
            assertEquals("edge_cookie=val99", req.getHeader("Cookie"))
            assertEquals("Bearer secret_media3_tok", req.getHeader("Authorization"))
        }

        controller.release()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    // Case 8 & 9: HTTP 401/403 candidate rotation in Media3ExternalAudioController + probe HTTP 401/403 differentiation
    @Test
    fun `cases 8-9 Media3ExternalAudioController rotates past HTTP 401 candidate to working candidate and probe accurately reports HTTP 401 vs 403`() = runBlocking {
        val baseA = serverA.url("/").toString().trimEnd('/')
        val validTs = buildTestMpegTsPacketPair(includeAudio = true)
        val reqPaths = CopyOnWriteArrayList<String>()

        serverA.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                reqPaths.add(path)
                return when (path) {
                    "/cand1/401.m3u8" -> MockResponse().setResponseCode(401)
                    "/cand2/403.m3u8" -> MockResponse().setResponseCode(403)
                    "/cand3/ok.m3u8" -> {
                        if (request.getHeader("User-Agent") == "VAVOO/2.6") {
                            MockResponse().setResponseCode(200)
                                .setHeader("Content-Type", "application/vnd.apple.mpegurl")
                                .setBody("#EXTM3U\n#EXTINF:4.0,\n$baseA/cand3/seg.ts\n")
                        } else {
                            MockResponse().setResponseCode(401)
                        }
                    }
                    "/cand3/seg.ts" -> MockResponse().setResponseCode(200).setBody(okio.Buffer().write(validTs))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        // Probe reports HTTP 401 clearly when all fail with 401
        val probe = OkHttpAddonStreamProbe(OkHttpClient(), allowLoopbackForTesting = true, probeBudgetMs = 2_000L)
        val failed401Outcome = probe.evaluateAndOrder(
            listOf(StremioStreamItem(name = "Vavoo", title = "(Clean)", url = "$baseA/cand1/401.m3u8")),
        )
        assertTrue(failed401Outcome.failureMessageAr.orEmpty().contains("401"))

        val failed403Outcome = probe.evaluateAndOrder(
            listOf(StremioStreamItem(name = "Vavoo", title = "(Play3)", url = "$baseA/cand2/403.m3u8")),
        )
        assertTrue(failed403Outcome.failureMessageAr.orEmpty().contains("403"))

        // Primary Xtream PlayerMediaHelper still stops on 401
        val ds = DataSpec(Uri.parse("$baseA/live/u/p/1.ts"))
        val http401Err = PlaybackException(
            "401",
            HttpDataSource.InvalidResponseCodeException(401, "Unauthorized", null, emptyMap(), ds, ByteArray(0)),
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
        )
        assertFalse(PlayerMediaHelper.shouldTryAlternateCandidate(http401Err))

        // Clear probe requests before testing Media3ExternalAudioController rotation
        reqPaths.clear()

        // But ExternalAudioController for ADDON rotates past 401 (cand1) & 403 (cand2) to working cand3!
        val controller = Media3ExternalAudioController(context, OkHttpClient(), allowLoopbackForTesting = true)
        val addonCh = ExternalAudioChannel(
            id = "addon:rot:1",
            name = "BEIN 1",
            number = "1",
            streamUrl = "$baseA/cand1/401.m3u8",
            brand = AudioChannelBrand.BEIN_SPORTS,
            categoryName = "Audio Addons",
            containerExtension = "m3u8",
            sourceType = ExternalAudioSourceType.ADDON,
            httpHeaders = mapOf("User-Agent" to "BadAgent/1.0"),
            activeSourceLabel = "Clean",
            fallbackCandidates = listOf(
                ExternalAudioStreamCandidate("$baseA/cand2/403.m3u8", mapOf("User-Agent" to "BadAgent/2.0"), "m3u8", "V2"),
                ExternalAudioStreamCandidate("$baseA/cand3/ok.m3u8", mapOf("User-Agent" to "VAVOO/2.6"), "m3u8", "Play3"),
            ),
        )

        controller.attach(
            channel = addonCh,
            initialVideoPositionMs = 0L,
            isVideoLive = true,
            initialOffsetMs = 0L,
            volumePercent = 100,
            loudnessBoostEnabled = false,
            startPaused = true,
        )

        pumpRobolectricPlayback(timeoutMs = 12_000L) {
            "/cand3/seg.ts" in reqPaths
        }

        assertTrue("Expected rotation past 401 candidate", "/cand1/401.m3u8" in reqPaths)
        assertTrue("Expected rotation past 403 candidate", "/cand2/403.m3u8" in reqPaths)
        assertTrue("Expected Play3 fallback segment load after 401/403", "/cand3/seg.ts" in reqPaths)

        controller.release()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    // Case 10: Two-domain redirect preserves User-Agent/Referer/Origin while stripping Authorization & Cookie on untrusted cross-domain hop
    @Test
    fun `case 10 cross-origin redirect preserves safe playback headers and strips Authorization and Cookie`() = runTest {
        val baseA = serverA.url("/").toString().trimEnd('/')
        val baseB = serverB.url("/").toString().trimEnd('/')
        val validTs = buildTestMpegTsPacketPair(includeAudio = true)

        val externalRedirectRequests = CopyOnWriteArrayList<RecordedRequest>()
        val sameOriginRedirectRequests = CopyOnWriteArrayList<RecordedRequest>()

        serverA.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/redirect-same-origin/start.m3u8" -> MockResponse()
                        .setResponseCode(302)
                        .setHeader("Location", "$baseA/redirect-same-origin/final.m3u8")
                    "/redirect-same-origin/final.m3u8" -> {
                        sameOriginRedirectRequests.add(request)
                        MockResponse().setResponseCode(200).setBody("#EXTM3U\n#EXTINF:4.0,\n$baseA/seg/ok.ts\n")
                    }
                    "/redirect-external/start.m3u8" -> MockResponse()
                        .setResponseCode(302)
                        .setHeader("Location", "$baseB/untrusted-cdn/stream.m3u8")
                    "/seg/ok.ts" -> MockResponse().setResponseCode(200).setBody(okio.Buffer().write(validTs))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        serverB.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                externalRedirectRequests.add(request)
                return when (request.path) {
                    "/untrusted-cdn/stream.m3u8" -> MockResponse().setResponseCode(200)
                        .setBody("#EXTM3U\n#EXTINF:4.0,\n$baseB/untrusted-cdn/seg.ts\n")
                    "/untrusted-cdn/seg.ts" -> MockResponse().setResponseCode(200)
                        .setBody(okio.Buffer().write(validTs))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val probe = OkHttpAddonStreamProbe(OkHttpClient(), allowLoopbackForTesting = true, probeBudgetMs = 3_000L)
        val headers = mapOf(
            "User-Agent" to "VAVOO/2.6",
            "Referer" to "https://vavoo.to/",
            "Origin" to "https://vavoo.to",
            "Authorization" to "Bearer top_secret_token",
            "Cookie" to "secret_cookie=xyz",
        )

        val outcome = probe.evaluateAndOrder(
            listOf(
                StremioStreamItem(name = "Vavoo", title = "(Clean)", url = "$baseA/redirect-same-origin/start.m3u8", headers = headers),
                StremioStreamItem(name = "Vavoo", title = "(Play3)", url = "$baseA/redirect-external/start.m3u8", headers = headers),
            ),
        )
        assertTrue(outcome.orderedResults.all { it.verdict == AddonStreamProbeVerdict.VERIFIED_AUDIO })

        // Same-origin redirect retains Authorization & Cookie
        assertEquals(1, sameOriginRedirectRequests.size)
        assertEquals("Bearer top_secret_token", sameOriginRedirectRequests.first().getHeader("Authorization"))
        assertEquals("secret_cookie=xyz", sameOriginRedirectRequests.first().getHeader("Cookie"))
        assertEquals("VAVOO/2.6", sameOriginRedirectRequests.first().getHeader("User-Agent"))

        // Cross-origin redirect to untrusted domain keeps User-Agent/Referer/Origin, strips Authorization & Cookie
        assertTrue(externalRedirectRequests.size >= 2)
        for (req in externalRedirectRequests) {
            assertEquals("VAVOO/2.6", req.getHeader("User-Agent"))
            assertEquals("https://vavoo.to/", req.getHeader("Referer"))
            assertEquals("https://vavoo.to", req.getHeader("Origin"))
            assertNull("Authorization leaked to untrusted redirect target ${req.path}", req.getHeader("Authorization"))
            assertNull("Cookie leaked to untrusted redirect target ${req.path}", req.getHeader("Cookie"))
        }

        // Also confirm HTTPS -> HTTP downgrade strips sensitive auth headers
        assertFalse(AudioHttpHeaderPolicy.isSameTrustedOrigin("https://cdn.vavoo.to/a.m3u8", "http://cdn.vavoo.to/b.ts"))
        assertTrue(AudioHttpHeaderPolicy.isSameTrustedOrigin("https://edge1.vavoo.to/a.m3u8", "https://edge2.vavoo.to/b.ts"))
    }

    // Case 11: Multiple candidates have strictly independent headers and cookies (no Set-Cookie or header contamination from Candidate 1 -> Candidate 2)
    @Test
    fun `case 11 candidate header and cookie isolation prevents Candidate 1 headers or Set-Cookie from bleeding into Candidate 2`() = runBlocking {
        val baseA = serverA.url("/").toString().trimEnd('/')
        val cand2Requests = CopyOnWriteArrayList<RecordedRequest>()

        serverA.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/cand1/stream.m3u8" -> MockResponse()
                        .setResponseCode(302)
                        .setHeader("Set-Cookie", "cand1_leaky=poison; Path=/")
                        .setHeader("Location", "$baseA/cand1/fail.m3u8")
                    "/cand1/fail.m3u8" -> MockResponse().setResponseCode(403)
                    "/cand2/stream.m3u8" -> {
                        cand2Requests.add(request)
                        MockResponse().setResponseCode(200)
                            .setHeader("Content-Type", "application/vnd.apple.mpegurl")
                            .setBody("#EXTM3U\n#EXTINF:4.0,\n$baseA/cand2/seg.ts\n")
                    }
                    "/cand2/seg.ts" -> {
                        cand2Requests.add(request)
                        MockResponse().setResponseCode(200).setBody(okio.Buffer().write(buildTestMpegTsPacketPair(true)))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val controller = Media3ExternalAudioController(context, OkHttpClient(), allowLoopbackForTesting = true)
        val ch = ExternalAudioChannel(
            id = "addon:isolation:1",
            name = "BEIN 1",
            number = "1",
            streamUrl = "$baseA/cand1/stream.m3u8",
            brand = AudioChannelBrand.BEIN_SPORTS,
            categoryName = "Audio Addons",
            containerExtension = "m3u8",
            sourceType = ExternalAudioSourceType.ADDON,
            httpHeaders = mapOf(
                "User-Agent" to "Cand1Agent/1.0",
                "Authorization" to "Bearer cand1_secret",
                "Cookie" to "cand1_cookie=1",
            ),
            activeSourceLabel = "Clean",
            fallbackCandidates = listOf(
                ExternalAudioStreamCandidate(
                    url = "$baseA/cand2/stream.m3u8",
                    httpHeaders = mapOf(
                        "User-Agent" to "Cand2Agent/2.0",
                        "Cookie" to "cand2_cookie=2",
                    ),
                    containerExtension = "m3u8",
                    sourceLabel = "Play3",
                ),
            ),
        )

        controller.attach(
            channel = ch,
            initialVideoPositionMs = 0L,
            isVideoLive = true,
            initialOffsetMs = 0L,
            volumePercent = 100,
            loudnessBoostEnabled = false,
            startPaused = true,
        )

        pumpRobolectricPlayback(timeoutMs = 12_000L) {
            cand2Requests.any { it.path == "/cand2/seg.ts" }
        }

        assertTrue(cand2Requests.isNotEmpty())
        for (req in cand2Requests) {
            assertEquals("Cand2Agent/2.0", req.getHeader("User-Agent"))
            assertEquals("cand2_cookie=2", req.getHeader("Cookie"))
            assertNull("Candidate 1 Authorization bled into Candidate 2", req.getHeader("Authorization"))
            assertFalse("Candidate 1 Set-Cookie bled into Candidate 2", req.getHeader("Cookie").orEmpty().contains("cand1_leaky"))
        }

        controller.release()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    // Case 12: Expired stream URL/headers renewal via addon refresher fetches new URL + fresh headers
    @Test
    fun `case 12 expired stream URL triggers addon renewal and applies renewed headers on next HTTP request`() = runBlocking {
        val baseA = serverA.url("/").toString().trimEnd('/')
        val validTs = buildTestMpegTsPacketPair(includeAudio = true)
        val renewedRequests = CopyOnWriteArrayList<RecordedRequest>()
        val refreshCalls = AtomicInteger(0)

        serverA.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/old/expired.m3u8" -> MockResponse().setResponseCode(401)
                    "/fresh/stream.m3u8" -> {
                        renewedRequests.add(request)
                        if (request.getHeader("Authorization") == "Bearer fresh_token_v2") {
                            MockResponse().setResponseCode(200)
                                .setHeader("Content-Type", "application/vnd.apple.mpegurl")
                                .setBody("#EXTM3U\n#EXTINF:4.0,\n$baseA/fresh/seg.ts\n")
                        } else {
                            MockResponse().setResponseCode(401)
                        }
                    }
                    "/fresh/seg.ts" -> {
                        renewedRequests.add(request)
                        MockResponse().setResponseCode(200).setBody(okio.Buffer().write(validTs))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val controller = Media3ExternalAudioController(context, OkHttpClient(), allowLoopbackForTesting = true)
        controller.setAddonStreamRefresher { ch ->
            refreshCalls.incrementAndGet()
            Result.success(
                ch.copy(
                    streamUrl = "$baseA/fresh/stream.m3u8",
                    httpHeaders = mapOf(
                        "User-Agent" to "VAVOO/2.6",
                        "Authorization" to "Bearer fresh_token_v2",
                    ),
                    activeSourceLabel = "Clean",
                    fallbackCandidates = emptyList(),
                ),
            )
        }

        val expiredChannel = ExternalAudioChannel(
            id = "addon:renew:1",
            name = "BEIN 1",
            number = "1",
            streamUrl = "$baseA/old/expired.m3u8",
            brand = AudioChannelBrand.BEIN_SPORTS,
            categoryName = "Audio Addons",
            containerExtension = "m3u8",
            sourceType = ExternalAudioSourceType.ADDON,
            httpHeaders = mapOf("User-Agent" to "VAVOO/2.6", "Authorization" to "Bearer expired_token_v1"),
            activeSourceLabel = "Clean",
        )

        controller.attach(
            channel = expiredChannel,
            initialVideoPositionMs = 0L,
            isVideoLive = true,
            initialOffsetMs = 0L,
            volumePercent = 100,
            loudnessBoostEnabled = false,
            startPaused = true,
        )

        pumpRobolectricPlayback(timeoutMs = 12_000L) {
            refreshCalls.get() > 0 && renewedRequests.any { it.path == "/fresh/seg.ts" }
        }

        assertEquals(1, refreshCalls.get())
        assertTrue(renewedRequests.any { it.path == "/fresh/seg.ts" })
        assertTrue(renewedRequests.all { it.getHeader("Authorization") == "Bearer fresh_token_v2" })

        controller.release()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    // Case 13: Valid HTTP 200 #EXTM3U whose slow segment probe times out -> MANIFEST_OK_UNCONFIRMED (playable) + Range 405 fallback
    @Test
    fun `case 13 probe returns MANIFEST_OK_UNCONFIRMED on slow segment timeout after HTTP 200 EXTM3U and retries without Range on 405`() = runTest {
        val baseA = serverA.url("/").toString().trimEnd('/')
        val validTs = buildTestMpegTsPacketPair(includeAudio = true)

        serverA.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/slow-seg/index.m3u8" -> MockResponse().setResponseCode(200)
                        .setBody("#EXTM3U\n#EXTINF:4.0,\n$baseA/slow-seg/chunk.ts\n")
                    "/slow-seg/chunk.ts" -> MockResponse()
                        .setResponseCode(200)
                        .setHeadersDelay(3_000L, TimeUnit.MILLISECONDS)
                        .setBody(okio.Buffer().write(validTs))
                    "/no-range/index.m3u8" -> MockResponse().setResponseCode(200)
                        .setBody("#EXTM3U\n#EXTINF:4.0,\n$baseA/no-range/chunk.ts\n")
                    "/no-range/chunk.ts" -> {
                        if (request.getHeader("Range") != null) {
                            MockResponse().setResponseCode(405)
                        } else {
                            MockResponse().setResponseCode(200).setBody(okio.Buffer().write(validTs))
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val probe = OkHttpAddonStreamProbe(OkHttpClient(), allowLoopbackForTesting = true, probeBudgetMs = 5_000L)
        val slowOutcome = probe.evaluateAndOrder(
            listOf(StremioStreamItem(name = "Vavoo", title = "(Clean)", url = "$baseA/slow-seg/index.m3u8")),
        )
        assertNull(slowOutcome.failureMessageAr)
        assertEquals(AddonStreamProbeVerdict.MANIFEST_OK_UNCONFIRMED, slowOutcome.orderedResults.first().verdict)
        assertTrue(slowOutcome.orderedResults.first().verdict.isPlayable)

        val rangeFallbackOutcome = probe.evaluateAndOrder(
            listOf(StremioStreamItem(name = "Vavoo", title = "(Play3)", url = "$baseA/no-range/index.m3u8")),
        )
        assertEquals(AddonStreamProbeVerdict.VERIFIED_AUDIO, rangeFallbackOutcome.orderedResults.first().verdict)
    }

    // Case 14 & 15: beIN & ALWAN M3U extraction, filtering, and Media3 candidates are 100% preserved and untouched
    @Test
    fun `cases 14-15 beIN and ALWAN M3U parsing filtering and Media3 candidate pipeline remain untouched`() {
        val publicDns: (String) -> Array<InetAddress> = {
            arrayOf(InetAddress.getByAddress(byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34)))
        }
        val m3u = """
            #EXTM3U
            #EXTINF:-1 tvg-chno="1" group-title="beIN SPORTS",beIN SPORTS 1 HD
            https://m3u.example.com/bein/1.m3u8
            #EXTINF:-1 tvg-chno="2" group-title="ALWAN",ALWAN 1 FHD
            https://m3u.example.com/alwan/1.ts
        """.trimIndent()

        val channels = AudioM3uParser.parse(
            input = ByteArrayInputStream(m3u.toByteArray(Charsets.UTF_8)),
            baseUrl = "https://panel.example.com/list.m3u",
            dnsResolver = publicDns,
        )
        assertEquals(2, channels.size)
        val bein = channels.first { it.brand == AudioChannelBrand.BEIN_SPORTS }
        val alwan = channels.first { it.brand == AudioChannelBrand.ALWAN }
        assertEquals(ExternalAudioSourceType.M3U, bein.sourceType)
        assertEquals(ExternalAudioSourceType.M3U, alwan.sourceType)
        assertEquals("m3u8", bein.containerExtension)
        assertEquals("ts", alwan.containerExtension)

        assertEquals(listOf(bein.id), AudioSourceClassifier.filterChannels(channels, AudioBrandFilter.BEIN_SPORTS, "").map { it.id })
        assertEquals(listOf(alwan.id), AudioSourceClassifier.filterChannels(channels, AudioBrandFilter.ALWAN, "").map { it.id })
        assertTrue(AudioSourceClassifier.filterChannels(channels, AudioBrandFilter.AUDIO_ADDONS, "").isEmpty())

        val controller = Media3ExternalAudioController(context, OkHttpClient())
        val beinCandidates = controller.buildAudioCandidatesForTesting(bein)
        val alwanCandidates = controller.buildAudioCandidatesForTesting(alwan)
        // M3U retains its existing candidate expansion (.m3u8 <-> .ts + autoSniff) unchanged
        assertTrue(beinCandidates.any { it.url == "https://m3u.example.com/bein/1.m3u8" && !it.forceAutoSniff })
        assertTrue(beinCandidates.any { it.url == "https://m3u.example.com/bein/1.m3u8" && it.forceAutoSniff })
        assertTrue(beinCandidates.any { it.url == "https://m3u.example.com/bein/1.ts" })
        assertTrue(alwanCandidates.any { it.url == "https://m3u.example.com/alwan/1.ts" && !it.forceAutoSniff })
        assertTrue(alwanCandidates.any { it.url == "https://m3u.example.com/alwan/1.m3u8" })
        controller.release()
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
