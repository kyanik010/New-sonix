package com.liquidtv.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.liquidtv.app.data.addons.AddonContentRepository
import com.liquidtv.app.data.addons.SonixVideoStreamSelector
import com.liquidtv.app.data.addons.VideoStreamTier
import com.liquidtv.app.data.audio.AddonAudioSourcePolicy
import com.liquidtv.app.data.audio.DefaultAddonAudioCatalogRepository
import com.liquidtv.app.data.datastore.AddonPreferencesDataStore
import com.liquidtv.app.data.remote.StremioAddonClient
import com.liquidtv.app.data.remote.StremioStreamItem
import com.liquidtv.app.domain.model.AddonRole
import com.liquidtv.app.domain.model.AddonSource
import com.liquidtv.app.domain.model.DefaultAddonsRegistry
import com.liquidtv.app.domain.model.StremioAddon
import com.liquidtv.app.player.PlayerMediaHelper
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SonixVideoAddonIntegrationTest {

    private lateinit var context: Context
    private val server = MockWebServer()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        server.start()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    // ------------------------------------------------------------------
    // 1. Default Auto-Install, Migration, Persistence, No Duplicates
    // ------------------------------------------------------------------

    @Test
    fun `SONIX VIDEO is auto-installed enabled by default and never duplicated on restart`() = runTest {
        val store = AddonPreferencesDataStore(context)
        val firstRun = store.getInstalledAddonsOnce()
        val videoMatches = firstRun.filter { it.id == DefaultAddonsRegistry.SONIX_VIDEO_ADDON_ID }
        assertEquals(1, videoMatches.size)

        val videoAddon = videoMatches.single()
        assertEquals("SONIX VIDEO", videoAddon.name)
        assertEquals(DefaultAddonsRegistry.SONIX_VIDEO_MANIFEST_URL, videoAddon.url)
        assertEquals(DefaultAddonsRegistry.SONIX_VIDEO_VERIFIED_VERSION, videoAddon.version)
        assertEquals(listOf("tv"), videoAddon.types)
        assertEquals(listOf("catalog", "meta", "stream"), videoAddon.resources)
        assertEquals(listOf("snxvid_"), videoAddon.idPrefixes)
        assertTrue(videoAddon.enabled)
        assertEquals(AddonSource.DEFAULT, videoAddon.source)
        assertFalse(videoAddon.configurationRequired)

        // Calling ensureDefaults repeatedly or upserting again must not duplicate it
        val secondRun = DefaultAddonsRegistry.ensureDefaults(firstRun)
        assertEquals(1, secondRun.count { it.id == DefaultAddonsRegistry.SONIX_VIDEO_ADDON_ID })

        // Attempting to remove protected default addon must be ignored
        store.removeAddon(DefaultAddonsRegistry.SONIX_VIDEO_ADDON_ID)
        assertTrue(store.getInstalledAddonsOnce().any { it.id == DefaultAddonsRegistry.SONIX_VIDEO_ADDON_ID })
    }

    @Test
    fun `ensureDefaults upgrades disabled custom SONIX VIDEO in place without affecting other addons`() {
        val customOther = StremioAddon(
            id = "com.user.custom",
            name = "User Custom Addon",
            version = "2.0.0",
            url = "https://custom.example/manifest.json",
            types = listOf("movie"),
            resources = listOf("catalog", "stream"),
            enabled = false,
            source = AddonSource.CUSTOM,
        )
        val disabledLegacyVideo = StremioAddon(
            id = DefaultAddonsRegistry.SONIX_VIDEO_ADDON_ID,
            name = "SONIX VIDEO",
            version = "5.0.0",
            description = "Existing user video entry",
            url = DefaultAddonsRegistry.SONIX_VIDEO_MANIFEST_URL,
            types = listOf("tv"),
            resources = listOf("catalog", "meta", "stream"),
            enabled = false,
            source = AddonSource.CUSTOM,
        )
        val disabledAudio = DefaultAddonsRegistry.defaultAddons
            .first { it.id == DefaultAddonsRegistry.SONIX_ADDONS_ID }
            .copy(enabled = false)

        val migrated = DefaultAddonsRegistry.ensureDefaults(
            listOf(customOther, disabledLegacyVideo, disabledAudio),
        )

        assertEquals(6, migrated.size)
        assertEquals(1, migrated.count { it.id == DefaultAddonsRegistry.SONIX_VIDEO_ADDON_ID })

        val videoAfter = migrated.first { it.id == DefaultAddonsRegistry.SONIX_VIDEO_ADDON_ID }
        assertTrue(videoAfter.enabled)
        assertEquals(AddonSource.DEFAULT, videoAfter.source)
        assertEquals(listOf("snxvid_"), videoAfter.idPrefixes)

        // Unrelated custom addon and audio addon keep their exact user state
        val customAfter = migrated.first { it.id == "com.user.custom" }
        assertFalse(customAfter.enabled)
        assertEquals("https://custom.example/manifest.json", customAfter.url)

        val audioAfter = migrated.first { it.id == DefaultAddonsRegistry.SONIX_ADDONS_ID }
        assertFalse(audioAfter.enabled)
    }

    // ------------------------------------------------------------------
    // 2. Source Priority Ranking & Exclusion Cases (Cases 1-8)
    // ------------------------------------------------------------------

    @Test
    fun `case 1 NoFreeze ranks ahead of Vavoo Clean and other sources regardless of JSON order`() {
        val logs = mutableListOf<String>()
        val streams = listOf(
            StremioStreamItem(name = "Other", title = "Backup Direct", url = "https://other.example/live.m3u8"),
            StremioStreamItem(name = "Vavoo", title = "[🏠] 4K TR: EUROSPORT 1 HD (Clean)", url = "http://1.2.3.4:8008/sunshine/abc/hls/index.m3u8"),
            StremioStreamItem(
                name = "NoFreeze",
                title = "[⚡] 4K TR: EUROSPORT 1 HD (No-Freeze)",
                url = "https://28f6c7afa502-sonix-video-docker.baby-beamup.club/live/manifest.m3u8?url=https%3A%2F%2Fvavoo.to%2Fvavoo-iptv%2Fplay%2F2078862937000000000000",
                headers = mapOf("User-Agent" to "Chrome/116", "Referer" to "https://vavoo.to/"),
            ),
        )

        val report = SonixVideoStreamSelector.selectAndLog("4K TR: EUROSPORT 1 HD", streams) { logs += it }
        assertEquals(VideoStreamTier.NO_FREEZE, report.selected?.tier)
        assertEquals("NoFreeze", report.selected?.stream?.name)
        assertEquals(
            listOf(VideoStreamTier.NO_FREEZE, VideoStreamTier.VAVOO_CLEAN, VideoStreamTier.OTHER_VALID),
            report.ranked.map { it.tier },
        )
        assertTrue(logs.any { it.contains("channel='4K TR: EUROSPORT 1 HD'") && it.contains("received=3") })
        assertTrue(logs.any { it.contains("RANK #1 tier=NoFreeze") })
    }

    @Test
    fun `case 2 multiple valid NoFreeze sources are ranked by metadata and preserved for fallback`() {
        val streams = listOf(
            StremioStreamItem(
                name = "NoFreeze",
                title = "SD Backup (No-Freeze)",
                url = "http://nf1.example/stream",
            ),
            StremioStreamItem(
                name = "NoFreeze",
                title = "[⚡] FHD Live (No-Freeze)",
                url = "https://nf2.example/live/manifest.m3u8",
                headers = mapOf("User-Agent" to "Chrome/116", "Referer" to "https://vavoo.to/"),
            ),
            StremioStreamItem(
                name = "No-Freeze",
                title = "Invalid Blank URL",
                url = "",
            ),
        )

        val report = SonixVideoStreamSelector.rankStreams("Test Sport", streams)
        assertEquals(2, report.ranked.size)
        assertEquals(1, report.excluded.size)
        assertEquals("https://nf2.example/live/manifest.m3u8", report.ranked[0].stream.url)
        assertEquals("http://nf1.example/stream", report.ranked[1].stream.url)
    }

    @Test
    fun `case 3 when NoFreeze is absent Vavoo Clean is selected first`() {
        val streams = listOf(
            StremioStreamItem(name = "Other", title = "Mirror 1", url = "https://mirror.example/1.m3u8"),
            StremioStreamItem(name = "Vavoo", title = "[🏠] EUROSPORT 1 (Clean)", url = "http://31.43.191.202:8008/clean/hls/index.m3u8"),
            StremioStreamItem(name = "Vavoo", title = "EUROSPORT 1 (V2)", url = "http://31.43.191.202:8008/v2/hls/index.m3u8"),
        )

        val report = SonixVideoStreamSelector.rankStreams("EUROSPORT 1", streams)
        assertEquals(VideoStreamTier.VAVOO_CLEAN, report.selected?.tier)
        assertEquals("http://31.43.191.202:8008/clean/hls/index.m3u8", report.selected?.stream?.url)
    }

    @Test
    fun `case 4 excludes unwanted EUROSPORT 1 HD V2 and Play3 patterns without blocking other Vavoo or 4K sources`() {
        val logs = mutableListOf<String>()
        val streams = listOf(
            StremioStreamItem(name = "Vavoo", title = "4K TR: EUROSPORT 1 HD (V2) []", url = "http://31.43.191.202:8008/bad1/hls/index.m3u8"),
            StremioStreamItem(name = "Vavoo", title = "4K TR: EUROSPORT 1 HD (Play3) [▷]", url = "https://vavoo.to/live2/play3/2078862937.m3u8"),
            StremioStreamItem(name = "Vavoo", title = "[🔓] 4K TR: EUROSPORT 1 HD (V2)", url = "http://31.43.191.202:8008/bad2/hls/index.m3u8"),
            StremioStreamItem(name = "Vavoo", title = "[▶️] 4K TR: EUROSPORT 1 HD (Play3)", url = "https://vavoo.to/live2/play3/2078862938.m3u8"),
            StremioStreamItem(name = "Vavoo", title = "[🏠] 4K TR: EUROSPORT 1 HD (Clean)", url = "http://31.43.191.202:8008/clean/hls/index.m3u8"),
            StremioStreamItem(name = "Vavoo", title = "4K TR: SKY SPORTS 1 HD (V2)", url = "http://31.43.191.202:8008/other4k/hls/index.m3u8"),
        )

        val report = SonixVideoStreamSelector.selectAndLog("4K TR: EUROSPORT 1 HD", streams) { logs += it }
        assertEquals(4, report.excluded.size)
        assertEquals(2, report.ranked.size)
        assertEquals("http://31.43.191.202:8008/clean/hls/index.m3u8", report.ranked[0].stream.url)
        assertEquals(VideoStreamTier.VAVOO_CLEAN, report.ranked[0].tier)
        // Other 4K Vavoo channel is NOT excluded — just ranked below Vavoo Clean
        assertEquals("http://31.43.191.202:8008/other4k/hls/index.m3u8", report.ranked[1].stream.url)
        assertEquals(VideoStreamTier.OTHER_VALID, report.ranked[1].tier)
        assertTrue(logs.count { it.contains("EXCLUDED") } == 4)
    }

    @Test
    fun `cases 5 and 6 ordered list guarantees failover NoFreeze to Vavoo Clean to next valid source`() {
        val streams = listOf(
            StremioStreamItem(name = "Mirror", title = "Direct Fallback", url = "https://backup.example/live.m3u8"),
            StremioStreamItem(name = "Vavoo", title = "[🏠] EUROSPORT 1 (Clean)", url = "http://31.43.191.202:8008/clean/hls/index.m3u8"),
            StremioStreamItem(name = "NoFreeze", title = "[⚡] EUROSPORT 1 (No-Freeze)", url = "https://nf.example/live/manifest.m3u8"),
        )

        val ordered = SonixVideoStreamSelector.rankStreams("EUROSPORT 1", streams).ranked.map { it.stream.url }
        assertEquals(
            listOf(
                "https://nf.example/live/manifest.m3u8",
                "http://31.43.191.202:8008/clean/hls/index.m3u8",
                "https://backup.example/live.m3u8",
            ),
            ordered,
        )
    }

    @Test
    fun `case 7 when all sources are invalid or excluded repository returns clear failure`() = runTest {
        val baseUrl = server.url("/").toString().trimEnd('/')
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when {
                    request.path == "/catalog/tv/snxvid_tv_tr.json" -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "metas": [
                            {"id":"snxvid_4K%20TR%3A%20EUROSPORT%201%20HD|group:tr","type":"tv","name":"4K TR: EUROSPORT 1 HD","genres":["Sport"]}
                          ]
                        }
                        """.trimIndent(),
                    )
                    request.path?.startsWith("/stream/tv/") == true -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "streams": [
                            {"name":"Vavoo","title":"4K TR: EUROSPORT 1 HD (V2) []","url":"http://31.43.191.202:8008/bad/hls/index.m3u8"},
                            {"name":"Vavoo","title":"4K TR: EUROSPORT 1 HD (Play3) [▷]","url":"https://vavoo.to/live2/play3/2078862937.m3u8"},
                            {"name":"NoFreeze","title":"Broken","url":"magnet:?xt=urn:btih:123"}
                          ]
                        }
                        """.trimIndent(),
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val videoAddon = DefaultAddonsRegistry.defaultAddons
            .first { it.id == DefaultAddonsRegistry.SONIX_VIDEO_ADDON_ID }
            .copy(
                url = "$baseUrl/manifest.json",
                catalogs = listOf(com.liquidtv.app.domain.model.StremioCatalogDescriptor("tv", "snxvid_tv_tr", "SONIX • Turkey")),
            )
        val repo = AddonContentRepository(
            InMemoryAddonPreferencesRepository(listOf(videoAddon)),
            StremioAddonClient(OkHttpClient(), context),
        )
        assertTrue(repo.refreshAll(force = true).isSuccess)
        val channel = repo.liveChannels.first().single()
        val result = repo.resolvePlayableStreams(channel)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("لا توجد مصادر فيديو صالحة"))
    }

    // ------------------------------------------------------------------
    // 3. End-to-End Stream Parsing, Ranking, Header Preservation, MediaItem
    // ------------------------------------------------------------------

    @Test
    fun `SONIX VIDEO live payload resolves NoFreeze first, excludes unwanted Vavoo, and preserves headers in MediaItem`() = runTest {
        val baseUrl = server.url("/").toString().trimEnd('/')
        var streamRequestPath: String? = null
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path == "/catalog/tv/snxvid_tv_tr.json" -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "metas": [
                            {"id":"snxvid_4K%20TR%3A%20EUROSPORT%201%20HD|group:tr","type":"tv","name":"4K TR: EUROSPORT 1 HD","genres":["Sport"]}
                          ]
                        }
                        """.trimIndent(),
                    )
                    path.startsWith("/stream/tv/") -> {
                        streamRequestPath = path
                        MockResponse().setResponseCode(200).setBody(
                            """
                            {
                              "streams": [
                                {
                                  "name": "Vavoo",
                                  "title": "[🔓] 4K TR: EUROSPORT 1 HD (V2)",
                                  "url": "http://31.43.191.202:8008/v2/hls/index.m3u8",
                                  "behaviorHints": {"isLive": true, "notWebReady": true, "proxyHeaders": {"request": {"User-Agent": "okhttp/4.11.0"}}}
                                },
                                {
                                  "name": "Vavoo",
                                  "title": "[▶️] 4K TR: EUROSPORT 1 HD (Play3)",
                                  "url": "https://vavoo.to/live2/play3/2078862937.m3u8",
                                  "behaviorHints": {"isLive": true, "notWebReady": true, "proxyHeaders": {"request": {"User-Agent": "VAVOO/2.6"}}}
                                },
                                {
                                  "name": "Vavoo",
                                  "title": "[🏠] 4K TR: EUROSPORT 1 HD (Clean)",
                                  "url": "http://31.43.191.202:8008/clean/hls/index.m3u8",
                                  "behaviorHints": {"isLive": true, "notWebReady": true, "proxyHeaders": {"request": {"User-Agent": "Chrome/116", "Referer": "https://vavoo.to/", "Origin": "https://vavoo.to"}}}
                                },
                                {
                                  "name": "NoFreeze",
                                  "title": "[⚡] 4K TR: EUROSPORT 1 HD (No-Freeze)",
                                  "url": "$baseUrl/live/manifest.m3u8?url=https%3A%2F%2Fvavoo.to%2Fvavoo-iptv%2Fplay%2F2078862937000000000000",
                                  "behaviorHints": {"isLive": true, "notWebReady": true, "proxyHeaders": {"request": {"User-Agent": "Mozilla/5.0 Chrome/116", "Referer": "https://vavoo.to/"}}}
                                }
                              ]
                            }
                            """.trimIndent(),
                        )
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val videoAddon = DefaultAddonsRegistry.defaultAddons
            .first { it.id == DefaultAddonsRegistry.SONIX_VIDEO_ADDON_ID }
            .copy(
                url = "$baseUrl/manifest.json",
                catalogs = listOf(com.liquidtv.app.domain.model.StremioCatalogDescriptor("tv", "snxvid_tv_tr", "SONIX • Turkey")),
            )
        val audioAddon = DefaultAddonsRegistry.defaultAddons
            .first { it.id == DefaultAddonsRegistry.SONIX_ADDONS_ID }
        val repo = AddonContentRepository(
            InMemoryAddonPreferencesRepository(listOf(audioAddon, videoAddon)),
            StremioAddonClient(OkHttpClient(), context),
        )

        assertTrue(repo.refreshAll(force = true).isSuccess)
        val channels = repo.liveChannels.first()
        assertEquals(1, channels.size)
        val channel = channels.single()
        assertEquals(DefaultAddonsRegistry.SONIX_VIDEO_ADDON_ID, channel.addonId)

        val resolved = repo.resolvePlayableStreams(channel).getOrThrow()
        assertNotNull(streamRequestPath)
        assertTrue(streamRequestPath!!.startsWith("/stream/tv/snxvid_"))
        assertEquals(2, resolved.size)
        assertEquals("NoFreeze", resolved[0].name)
        assertEquals("Mozilla/5.0 Chrome/116", resolved[0].headers["User-Agent"])
        assertEquals("https://vavoo.to/", resolved[0].headers["Referer"])
        assertEquals("Vavoo", resolved[1].name)
        assertTrue(resolved[1].title.contains("Clean"))
        assertEquals("https://vavoo.to", resolved[1].headers["Origin"])

        // Ensure Media3 MediaItem preserves headers and detects HLS MIME type for manifest.m3u8?url=...
        val mediaItem = PlayerMediaHelper.buildMediaItem(
            mediaId = channel.id,
            title = channel.name,
            streamUrl = resolved[0].url,
            explicitExtension = SonixVideoStreamSelector.inferExplicitExtension(resolved[0].url),
            headers = resolved[0].headers,
        )
        val extractedHeaders = PlayerMediaHelper.extractHeaders(mediaItem)
        assertEquals("Mozilla/5.0 Chrome/116", extractedHeaders["User-Agent"])
        assertEquals("https://vavoo.to/", extractedHeaders["Referer"])
        assertEquals("application/x-mpegURL", mediaItem.localConfiguration?.mimeType)
    }

    // ------------------------------------------------------------------
    // 4. Strict Audio / Video Isolation
    // ------------------------------------------------------------------

    @Test
    fun `SONIX VIDEO never appears as external audio and SONIX AUDIO never appears as video content`() {
        val defaults = DefaultAddonsRegistry.defaultAddons
        val videoAddon = defaults.first { it.id == DefaultAddonsRegistry.SONIX_VIDEO_ADDON_ID }
        val audioAddon = defaults.first { it.id == DefaultAddonsRegistry.SONIX_ADDONS_ID }

        assertTrue(videoAddon.isDedicatedVideoAddon())
        assertFalse(videoAddon.isDedicatedExternalAudioAddon())
        assertTrue(videoAddon.isPlayableContentAddon())
        assertTrue(AddonRole.CHANNELS in videoAddon.roles())
        assertFalse(AddonRole.EXTERNAL_AUDIO in videoAddon.roles())
        assertFalse(AddonAudioSourcePolicy.isAudioAddon(videoAddon))

        assertTrue(audioAddon.isDedicatedExternalAudioAddon())
        assertFalse(audioAddon.isDedicatedVideoAddon())
        assertFalse(audioAddon.isPlayableContentAddon())
        assertTrue(AddonRole.EXTERNAL_AUDIO in audioAddon.roles())
        assertTrue(AddonAudioSourcePolicy.isAudioAddon(audioAddon))

        val audioRepo = DefaultAddonAudioCatalogRepository(
            InMemoryAddonPreferencesRepository(defaults),
            StremioAddonClient(OkHttpClient(), context),
        )
        assertEquals(DefaultAddonsRegistry.SONIX_ADDONS_ID, audioRepo.findCandidateAddon(defaults)?.id)
        assertNull(audioRepo.findCandidateAddon(listOf(videoAddon)))

        val contentAddons = AddonContentRepository.selectEnabledContentAddons(defaults)
        assertEquals(listOf(DefaultAddonsRegistry.SONIX_VIDEO_ADDON_ID), contentAddons.map { it.id })
    }
}
