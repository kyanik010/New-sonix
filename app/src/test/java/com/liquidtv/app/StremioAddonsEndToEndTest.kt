package com.liquidtv.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.liquidtv.app.data.addons.AddonContentRepository
import com.liquidtv.app.data.remote.AddonEndpoints
import com.liquidtv.app.data.remote.AddonHttpStatusException
import com.liquidtv.app.data.remote.AddonSchemaException
import com.liquidtv.app.data.remote.StremioAddonClient
import com.liquidtv.app.domain.model.AddonRole
import com.liquidtv.app.domain.model.AddonSource
import com.liquidtv.app.domain.model.Channel
import com.liquidtv.app.domain.model.DefaultAddonsRegistry
import com.liquidtv.app.domain.model.MediaType
import com.liquidtv.app.domain.model.StremioAddon
import com.liquidtv.app.domain.model.StremioCatalogDescriptor
import com.liquidtv.app.domain.model.StremioResourceDescriptor
import com.liquidtv.app.domain.model.SyncSection
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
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
import org.junit.Assert.assertNotEquals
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
class StremioAddonsEndToEndTest {

    private lateinit var context: Context
    private val server = MockWebServer()
    private val utilityDefaultsOnly = DefaultAddonsRegistry.defaultAddons
        .filterNot { it.id == DefaultAddonsRegistry.SONIX_ADDONS_ID }
    // InMemoryAddonPreferencesRepository calls DefaultAddonsRegistry.ensureDefaults(),
    // so keep SONIX ADDONS explicitly disabled to prevent MockWebServer tests from hitting the live server.
    private val isolatedDefaults = DefaultAddonsRegistry.defaultAddons.map {
        if (it.id == DefaultAddonsRegistry.SONIX_ADDONS_ID) it.copy(enabled = false) else it
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        server.start()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    private fun newClient(): StremioAddonClient {
        val baseUrl = server.url("/").toString().trimEnd('/')
        return StremioAddonClient(OkHttpClient(), context).apply {
            endpoints = AddonEndpoints(
                officialCatalogUrl = "$baseUrl/official.json",
                communityCatalogPrimaryUrl = "$baseUrl/community.json",
                communityCatalogFallbackUrl = "$baseUrl/community.json",
                cinemetaBaseUrl = "$baseUrl/cinemeta",
            )
        }
    }

    // ------------------------------------------------------------------
    // A. Manifest & Classification Tests
    // ------------------------------------------------------------------

    @Test
    fun `manifestUrlNormalization preserves query parameters and strips fragment`() {
        assertEquals(
            "https://example.com/addon/manifest.json?token=abc&region=me",
            StremioAddonClient.normalizeManifestUrl("https://example.com/addon/manifest.json?token=abc&region=me#top"),
        )
        assertEquals(
            "https://example.com/addon/manifest.json?token=abc",
            StremioAddonClient.normalizeManifestUrl("https://example.com/addon?token=abc"),
        )
        assertEquals(
            "https://example.com/addon/manifest.json",
            StremioAddonClient.normalizeManifestUrl("https://example.com/addon/"),
        )
    }

    @Test
    fun `independent catalogOnly streamOnly metaOnly and metaPlusStream addons classify accurately`() {
        val catalogOnly = StremioAddon(
            id = "com.test.catonly",
            name = "Catalog Only",
            url = "https://cat.example/manifest.json",
            types = listOf("movie", "series"),
            resources = listOf("catalog"),
            source = AddonSource.CUSTOM,
            catalogs = listOf(StremioCatalogDescriptor("movie", "top", "Top Movies")),
        )
        val streamOnly = StremioAddon(
            id = "com.test.streamonly",
            name = "Stream Only",
            url = "https://stream.example/manifest.json",
            types = listOf("movie"),
            resources = listOf("stream"),
            source = AddonSource.CUSTOM,
            idPrefixes = listOf("tt"),
        )
        val metaOnly = StremioAddon(
            id = "com.test.metaonly",
            name = "Meta Only",
            url = "https://meta.example/manifest.json",
            types = listOf("series"),
            resources = listOf("meta"),
            source = AddonSource.CUSTOM,
        )
        val metaAndStream = StremioAddon(
            id = "com.test.metastream",
            name = "Meta And Stream",
            url = "https://ms.example/manifest.json",
            types = listOf("movie", "series"),
            resources = listOf("meta", "stream"),
            source = AddonSource.CUSTOM,
        )

        assertTrue(catalogOnly.canProvideCatalogContent())
        assertFalse(catalogOnly.canProvideStreams())
        assertTrue(catalogOnly.isPlayableContentAddon())
        assertTrue(AddonRole.MOVIES in catalogOnly.roles())
        assertTrue(AddonRole.SERIES in catalogOnly.roles())

        assertFalse(streamOnly.canProvideCatalogContent())
        assertTrue(streamOnly.canProvideStreams())
        assertTrue(streamOnly.isPlayableContentAddon())
        assertTrue(AddonRole.MOVIES in streamOnly.roles())
        assertTrue(streamOnly.supportsStreamForType("movie", "tt0133093"))
        assertFalse(streamOnly.supportsStreamForType("movie", "custom:99"))

        assertFalse(metaOnly.canProvideCatalogContent())
        assertFalse(metaOnly.canProvideStreams())
        assertFalse(metaOnly.isPlayableContentAddon())
        assertTrue(metaOnly.canProvideMetadata())
        assertTrue(AddonRole.METADATA in metaOnly.roles())

        assertTrue(metaAndStream.canProvideMetadata())
        assertTrue(metaAndStream.canProvideStreams())
        assertTrue(AddonRole.METADATA in metaAndStream.roles())
        assertTrue(AddonRole.MOVIES in metaAndStream.roles())
    }

    @Test
    fun `manifest parser preserves object-form resource types idPrefixes extra options and derives missing types`() = runTest {
        val baseUrl = server.url("/").toString().trimEnd('/')
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/obj/manifest.json" -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "id": "com.test.objectres",
                          "name": "Object Resources Addon",
                          "version": "1.2.3",
                          "resources": [
                            "catalog",
                            { "name": "stream", "types": ["movie"], "idPrefixes": ["tt"] },
                            { "name": "meta", "types": ["series"], "idPrefixes": ["custom:"] }
                          ],
                          "catalogs": [
                            {
                              "type": "channel",
                              "id": "live_ar",
                              "name": "Arabic Channels",
                              "extra": [
                                { "name": "genre", "isRequired": true, "options": ["News", "Sports"] },
                                { "name": "skip" }
                              ]
                            }
                          ]
                        }
                        """.trimIndent(),
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val client = newClient()
        val addon = client.fetchAndNormalizeManifest("$baseUrl/obj/manifest.json", AddonSource.CUSTOM)

        assertTrue(addon.types.contains("channel"))
        assertTrue(addon.types.contains("movie"))
        assertTrue(addon.types.contains("series"))
        assertEquals(3, addon.resourceDescriptors.size)
        assertTrue(addon.supportsStreamForType("movie", "tt1234567"))
        assertFalse(addon.supportsStreamForType("movie", "custom:123"))
        assertFalse(addon.supportsStreamForType("channel", "ch1"))
        assertTrue(addon.supportsMetaForType("series", "custom:42"))
        assertFalse(addon.supportsMetaForType("series", "tt1234567"))

        val desc = addon.catalogs.first()
        assertEquals(listOf("News", "Sports"), desc.extraOptions["genre"])
        assertTrue(desc.supportsSkip())
        assertEquals(listOf("genre"), desc.extraRequired)
    }

    @Test
    fun `content signature updates when resources catalogs types or idPrefixes change without version bump`() {
        val v1 = StremioAddon(
            id = "com.test.sig",
            name = "Sig Addon",
            version = "1.0.0",
            url = "https://sig.example/manifest.json",
            types = listOf("movie"),
            resources = listOf("catalog"),
            catalogs = emptyList(),
        )
        val v2 = v1.copy(
            catalogs = listOf(StremioCatalogDescriptor("movie", "popular", "Popular")),
            resources = listOf("catalog", "stream"),
            idPrefixes = listOf("tt"),
        )
        assertNotEquals(
            AddonContentRepository.computeContentSignature(listOf(v1)),
            AddonContentRepository.computeContentSignature(listOf(v2)),
        )
    }

    // ------------------------------------------------------------------
    // B. Catalog Schema, Errors, Extras, Search, Hydration & Pagination
    // ------------------------------------------------------------------

    @Test
    fun `fetchAddonCatalog distinguishes valid empty metas from missing metas error object HTML and HTTP errors`() = runTest {
        val baseUrl = server.url("/").toString().trimEnd('/')
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/catalog/movie/empty.json" -> MockResponse().setResponseCode(200).setBody("""{"metas": []}""")
                    "/catalog/movie/missing.json" -> MockResponse().setResponseCode(200).setBody("""{"items": []}""")
                    "/catalog/movie/err.json" -> MockResponse().setResponseCode(200).setBody("""{"error": "invalid api key"}""")
                    "/catalog/movie/html.json" -> MockResponse().setResponseCode(200).setBody("""<html><body>Bad Gateway</body></html>""")
                    "/catalog/movie/http403.json" -> MockResponse().setResponseCode(403).setBody("forbidden")
                    "/catalog/movie/http404.json" -> MockResponse().setResponseCode(404).setBody("not found")
                    "/catalog/movie/http429.json" -> MockResponse().setResponseCode(429).setBody("rate limit")
                    "/catalog/movie/http500.json" -> MockResponse().setResponseCode(500).setBody("server error")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val client = newClient()
        val addon = StremioAddon(
            id = "com.test.cat",
            name = "Cat Test",
            url = "$baseUrl/manifest.json",
            types = listOf("movie"),
            resources = listOf("catalog"),
        )

        // Valid empty array succeeds with emptyList
        assertTrue(client.fetchAddonCatalog(addon, "empty", "movie").isEmpty())

        // Invalid schemas throw AddonSchemaException
        for (catId in listOf("missing", "err", "html")) {
            val thrown = runCatching { client.fetchAddonCatalog(addon, catId, "movie") }.exceptionOrNull()
            assertTrue("Expected AddonSchemaException for $catId, got $thrown", thrown is AddonSchemaException)
        }

        // HTTP errors throw AddonHttpStatusException with exact status code
        for ((catId, code) in listOf("http403" to 403, "http404" to 404, "http429" to 429, "http500" to 500)) {
            val thrown = runCatching { client.fetchAddonCatalog(addon, catId, "movie") }.exceptionOrNull()
            assertTrue("Expected AddonHttpStatusException for $catId, got $thrown", thrown is AddonHttpStatusException)
            assertEquals(code, (thrown as AddonHttpStatusException).statusCode)
        }
    }

    @Test
    fun `repository hydrates missing catalog descriptors handles required extra options and paginates with skip`() = runTest {
        val baseUrl = server.url("/").toString().trimEnd('/')
        val page1Metas = (1..20).joinToString(",") { i ->
            """{"id":"tt00000${i.toString().padStart(2, '0')}","type":"movie","name":"Movie $i","genres":["Action"]}"""
        }
        val page2Metas = (21..25).joinToString(",") { i ->
            """{"id":"tt00000$i","type":"movie","name":"Movie $i","genres":["Action"]}"""
        }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/paged/manifest.json" -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "id": "com.test.paged",
                          "name": "Paged Movies",
                          "version": "1.0.0",
                          "types": ["movie"],
                          "resources": ["catalog"],
                          "catalogs": [
                            {
                              "type": "movie",
                              "id": "by_genre",
                              "name": "Movies By Genre",
                              "extra": [
                                { "name": "genre", "isRequired": true, "options": ["Action", "Drama"] },
                                { "name": "skip" }
                              ]
                            }
                          ]
                        }
                        """.trimIndent(),
                    )
                    "/paged/catalog/movie/by_genre/genre=Action.json" ->
                        MockResponse().setResponseCode(200).setBody("""{"metas":[$page1Metas]}""")
                    "/paged/catalog/movie/by_genre/genre=Action&skip=20.json" ->
                        MockResponse().setResponseCode(200).setBody("""{"metas":[$page2Metas]}""")
                    "/paged/catalog/movie/by_genre/genre=Action&skip=25.json" ->
                        MockResponse().setResponseCode(200).setBody("""{"metas":[]}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        // Simulate market-installed addon whose stored entry has empty catalogs[]
        val storedAddon = StremioAddon(
            id = "com.test.paged",
            name = "Paged Movies",
            version = "1.0.0",
            url = "$baseUrl/paged/manifest.json",
            types = listOf("movie"),
            resources = listOf("catalog"),
            enabled = true,
            source = AddonSource.COMMUNITY,
            catalogs = emptyList(),
        )
        val repo = AddonContentRepository(
            InMemoryAddonPreferencesRepository(isolatedDefaults + storedAddon),
            newClient(),
        )
        val syncResult = repo.refreshAll(force = true)
        assertTrue(syncResult.isSuccess)
        val movies = repo.movies.first()
        assertEquals(25, movies.size)
        assertEquals("movie", movies.first().addonItemType)
        assertNull(repo.contentStatus.value.sectionErrors[SyncSection.MOVIE])
    }

    @Test
    fun `searchOnly catalog addon produces no sync error and returns remote items through searchChannels and getChannelById`() = runTest {
        val baseUrl = server.url("/").toString().trimEnd('/')
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/searchonly/catalog/movie/search_movies/search=matrix") ->
                        MockResponse().setResponseCode(200).setBody(
                            """
                            {
                              "metas": [
                                {"id":"tt0133093","type":"movie","name":"The Matrix","genres":["Sci-Fi"]}
                              ]
                            }
                            """.trimIndent(),
                        )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val searchAddon = StremioAddon(
            id = "com.test.searchonly",
            name = "Search Only Movies",
            url = "$baseUrl/searchonly/manifest.json",
            types = listOf("movie"),
            resources = listOf("catalog"),
            enabled = true,
            source = AddonSource.CUSTOM,
            hasSearchCatalog = true,
            searchCatalogIdsByType = mapOf("movie" to listOf("search_movies")),
            catalogs = listOf(
                StremioCatalogDescriptor(
                    type = "movie",
                    id = "search_movies",
                    name = "Search Movies",
                    extraNames = listOf("search"),
                    searchRequired = true,
                    extraRequired = listOf("search"),
                ),
            ),
        )
        val repo = AddonContentRepository(
            InMemoryAddonPreferencesRepository(isolatedDefaults + searchAddon),
            newClient(),
        )
        assertTrue(repo.refreshAll(force = true).isSuccess)
        assertTrue(repo.contentStatus.value.addonErrors.isEmpty())
        assertEquals(1, repo.contentStatus.value.searchOnlyAddonsCount)

        val searchResults = repo.searchChannels("matrix").first { it.isNotEmpty() }
        assertEquals(1, searchResults.size)
        val found = searchResults.first()
        assertEquals("The Matrix", found.name)
        assertEquals("tt0133093", found.imdbId)

        // Discovered search item must also resolve via getChannelById for playback
        assertNotNull(repo.getChannelById(found.id))
    }

    // ------------------------------------------------------------------
    // C, D, E, F. Cross-Addon Collaboration, Failure Isolation, Provenance & Headers
    // ------------------------------------------------------------------

    @Test
    fun `catalogOnly movie collaborates with streamOnly addon isolates failing addon and preserves proxyHeaders`() = runTest {
        val baseUrl = server.url("/").toString().trimEnd('/')
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/cat/catalog/movie/popular.json" -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "metas": [
                            {"id":"custom:m1","imdb_id":"tt0133093","type":"movie","name":"The Matrix","genres":["Action"]}
                          ]
                        }
                        """.trimIndent(),
                    )
                    "/failing/stream/movie/tt0133093.json" -> MockResponse().setResponseCode(500).setBody("boom")
                    "/healthy/stream/movie/tt0133093.json" -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "streams": [
                            {
                              "name": "1080p",
                              "title": "HLS Direct",
                              "url": "https://cdn.example/matrix/master.m3u8",
                              "behaviorHints": {
                                "notWebReady": true,
                                "proxyHeaders": {
                                  "request": {
                                    "Referer": "https://ref.example/",
                                    "User-Agent": "SonixPlayer/1.0"
                                  }
                                }
                              }
                            },
                            {
                              "name": "Unsupported Magnet",
                              "url": "magnet:?xt=urn:btih:1234"
                            }
                          ]
                        }
                        """.trimIndent(),
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val catAddon = StremioAddon(
            id = "com.test.catmovies",
            name = "Catalog Movies",
            url = "$baseUrl/cat/manifest.json",
            types = listOf("movie"),
            resources = listOf("catalog"),
            enabled = true,
            source = AddonSource.CUSTOM,
            catalogs = listOf(StremioCatalogDescriptor("movie", "popular", "Popular")),
        )
        val failingStreamAddon = StremioAddon(
            id = "com.test.failingstream",
            name = "Failing Stream",
            url = "$baseUrl/failing/manifest.json",
            types = listOf("movie"),
            resources = listOf("stream"),
            enabled = true,
            source = AddonSource.CUSTOM,
            idPrefixes = listOf("tt"),
        )
        val healthyStreamAddon = StremioAddon(
            id = "com.test.healthystream",
            name = "Healthy Stream",
            url = "$baseUrl/healthy/manifest.json",
            types = listOf("movie"),
            resources = listOf("stream"),
            enabled = true,
            source = AddonSource.CUSTOM,
            idPrefixes = listOf("tt"),
        )

        val repo = AddonContentRepository(
            InMemoryAddonPreferencesRepository(
                isolatedDefaults + listOf(catAddon, failingStreamAddon, healthyStreamAddon),
            ),
            newClient(),
        )
        assertTrue(repo.refreshAll(force = true).isSuccess)
        val movie = repo.movies.first().single()
        assertEquals("custom:m1", movie.addonItemId)
        assertEquals("tt0133093", movie.imdbId)

        val streamsResult = repo.resolvePlayableStreams(movie)
        assertTrue("Expected Healthy Stream to succeed despite Failing Stream HTTP 500", streamsResult.isSuccess)
        val streams = streamsResult.getOrThrow()
        assertEquals(1, streams.size)
        val s = streams.single()
        assertEquals("https://cdn.example/matrix/master.m3u8", s.url)
        assertEquals("com.test.healthystream", s.sourceAddonId)
        assertEquals("Healthy Stream", s.sourceAddonName)
        assertTrue(s.notWebReady)
        assertEquals("https://ref.example/", s.headers["Referer"])
        assertEquals("SonixPlayer/1.0", s.headers["User-Agent"])
    }

    @Test
    fun `series catalog collaborates with cinemeta fallback episodes and streamOnly addon using imdb season episode id`() = runTest {
        val baseUrl = server.url("/").toString().trimEnd('/')
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/seriescat/catalog/series/shows.json" -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "metas": [
                            {"id":"custom_show_1","imdb_id":"tt0944947","type":"series","name":"Example Show","genres":["Drama"]}
                          ]
                        }
                        """.trimIndent(),
                    )
                    "/cinemeta/meta/series/tt0944947.json" -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "meta": {
                            "id": "tt0944947",
                            "type": "series",
                            "name": "Example Show",
                            "videos": [
                              {"id":"tt0944947:1:1","season":1,"episode":1,"title":"Pilot"}
                            ]
                          }
                        }
                        """.trimIndent(),
                    )
                    "/epstream/stream/series/tt0944947%3A1%3A1.json",
                    "/epstream/stream/series/tt0944947:1:1.json" -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "streams": [
                            {"name":"HD","url":"https://cdn.example/show/s01e01.mp4"}
                          ]
                        }
                        """.trimIndent(),
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val cinemeta = DefaultAddonsRegistry.defaultAddons
            .first { it.id == DefaultAddonsRegistry.CINEMETA_ID }
            .copy(url = "$baseUrl/cinemeta/manifest.json")
        val seriesCatAddon = StremioAddon(
            id = "com.test.seriescat",
            name = "Series Catalog",
            url = "$baseUrl/seriescat/manifest.json",
            types = listOf("series"),
            resources = listOf("catalog"),
            enabled = true,
            source = AddonSource.CUSTOM,
            catalogs = listOf(StremioCatalogDescriptor("series", "shows", "Shows")),
        )
        val epStreamAddon = StremioAddon(
            id = "com.test.epstream",
            name = "Episode Streams",
            url = "$baseUrl/epstream/manifest.json",
            types = listOf("series"),
            resources = listOf("stream"),
            enabled = true,
            source = AddonSource.CUSTOM,
            idPrefixes = listOf("tt"),
        )

        val disabledSonix = DefaultAddonsRegistry.defaultAddons
            .first { it.id == DefaultAddonsRegistry.SONIX_ADDONS_ID }
            .copy(enabled = false)
        val repo = AddonContentRepository(
            InMemoryAddonPreferencesRepository(listOf(cinemeta, disabledSonix) + listOf(seriesCatAddon, epStreamAddon)),
            newClient(),
        )
        assertTrue(repo.refreshAll(force = true).isSuccess)
        val show = repo.series.first().single()
        assertTrue(repo.loadSeriesDetails(show.id).isSuccess)

        val episode = repo.getEpisodesForSeries(show.id).first().single()
        assertEquals(DefaultAddonsRegistry.CINEMETA_ID, episode.metaSourceAddonId)
        assertEquals("com.test.seriescat", episode.addonId)
        assertEquals("series", episode.addonItemType)
        assertEquals("tt0944947", episode.imdbId)

        val epChannel = Channel(
            id = episode.id,
            subscriptionId = AddonContentRepository.ADDON_SOURCE_SUBSCRIPTION_ID,
            externalId = episode.externalEpisodeId,
            mediaType = MediaType.SERIES_EPISODE,
            name = episode.title,
            streamUrl = episode.streamUrl,
            addonId = episode.addonId,
            addonItemId = episode.externalEpisodeId,
            addonItemType = episode.addonItemType,
            imdbId = episode.imdbId,
            seasonNumber = episode.seasonNumber,
            episodeNumber = episode.episodeNumber,
        )
        val streams = repo.resolvePlayableStreams(epChannel).getOrThrow()
        assertEquals("https://cdn.example/show/s01e01.mp4", streams.single().url)
        assertEquals("com.test.epstream", streams.single().sourceAddonId)
    }

    @Test
    fun `live channel preserves original channel type and resolves from streamOnly tv addon`() = runTest {
        val baseUrl = server.url("/").toString().trimEnd('/')
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/livecat/catalog/channel/news.json" -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "metas": [
                            {"id":"ch_news_1","type":"channel","name":"World News HD","genres":["News"]}
                          ]
                        }
                        """.trimIndent(),
                    )
                    "/livestream/stream/channel/ch_news_1.json",
                    "/livestream/stream/tv/ch_news_1.json" -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "streams": [
                            {"name":"LIVE (NoFreeze)","url":"https://live.example/news.m3u8"}
                          ]
                        }
                        """.trimIndent(),
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val liveCat = StremioAddon(
            id = "com.test.livecat",
            name = "Live Catalog",
            url = "$baseUrl/livecat/manifest.json",
            types = listOf("channel"),
            resources = listOf("catalog"),
            enabled = true,
            source = AddonSource.CUSTOM,
            catalogs = listOf(StremioCatalogDescriptor("channel", "news", "News")),
        )
        val liveStream = StremioAddon(
            id = "com.test.livestream",
            name = "Live Streams",
            url = "$baseUrl/livestream/manifest.json",
            types = listOf("tv"),
            resources = listOf("stream"),
            enabled = true,
            source = AddonSource.CUSTOM,
            resourceDescriptors = listOf(
                StremioResourceDescriptor(name = "stream", types = listOf("tv")),
            ),
        )

        val repo = AddonContentRepository(
            InMemoryAddonPreferencesRepository(isolatedDefaults + listOf(liveCat, liveStream)),
            newClient(),
        )
        assertTrue(repo.refreshAll(force = true).isSuccess)
        val ch = repo.liveChannels.first().single()
        assertEquals("channel", ch.addonItemType)

        val streams = repo.resolvePlayableStreams(ch).getOrThrow()
        assertEquals("https://live.example/news.m3u8", streams.single().url)
        assertEquals("com.test.livestream", streams.single().sourceAddonId)
    }

    @Test
    fun `failing movie addon does not leak error onto live tv or series sections`() = runTest {
        val baseUrl = server.url("/").toString().trimEnd('/')
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/brokenmovies/catalog/movie/all.json" -> MockResponse().setResponseCode(500).setBody("down")
                    "/oktv/catalog/tv/live.json" -> MockResponse().setResponseCode(200).setBody("""{"metas":[]}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val brokenMovies = StremioAddon(
            id = "com.test.brokenmovies",
            name = "Broken Movies",
            url = "$baseUrl/brokenmovies/manifest.json",
            types = listOf("movie"),
            resources = listOf("catalog"),
            enabled = true,
            source = AddonSource.CUSTOM,
            catalogs = listOf(StremioCatalogDescriptor("movie", "all", "All Movies")),
        )
        val okTv = StremioAddon(
            id = "com.test.oktv",
            name = "OK TV",
            url = "$baseUrl/oktv/manifest.json",
            types = listOf("tv"),
            resources = listOf("catalog"),
            enabled = true,
            source = AddonSource.CUSTOM,
            catalogs = listOf(StremioCatalogDescriptor("tv", "live", "Live")),
        )

        val repo = AddonContentRepository(
            InMemoryAddonPreferencesRepository(isolatedDefaults + listOf(brokenMovies, okTv)),
            newClient(),
        )
        repo.refreshAll(force = true)
        val info = repo.playlistInfo.first()
        assertNotNull(info.errorForSection(SyncSection.MOVIE))
        assertNull(info.errorForSection(SyncSection.LIVE))
        assertNull(info.errorForSection(SyncSection.SERIES))
    }

    // ------------------------------------------------------------------
    // G. Regressions & Default Protection
    // ------------------------------------------------------------------

    @Test
    fun `disabled addon is excluded from catalog and stream resolution and utility defaults stay isolated`() = runTest {
        val defaults = DefaultAddonsRegistry.defaultAddons
        assertEquals(4, defaults.size)
        assertTrue(AddonContentRepository.selectEnabledCatalogAddons(utilityDefaultsOnly).isEmpty())
        assertTrue(AddonContentRepository.selectEnabledStreamAddons(utilityDefaultsOnly).isEmpty())
        assertTrue(AddonContentRepository.selectEnabledContentAddons(utilityDefaultsOnly).isEmpty())

        val defaultsWithDisabledSonix = defaults.map {
            if (it.id == DefaultAddonsRegistry.SONIX_ADDONS_ID) it.copy(enabled = false) else it
        }
        assertTrue(AddonContentRepository.selectEnabledCatalogAddons(defaultsWithDisabledSonix).isEmpty())
        assertTrue(AddonContentRepository.selectEnabledStreamAddons(defaultsWithDisabledSonix).isEmpty())
        assertTrue(AddonContentRepository.selectEnabledContentAddons(defaultsWithDisabledSonix).isEmpty())

        val disabledStream = StremioAddon(
            id = "com.test.disabled",
            name = "Disabled Stream",
            url = "https://disabled.example/manifest.json",
            types = listOf("movie"),
            resources = listOf("stream"),
            enabled = false,
            source = AddonSource.CUSTOM,
        )
        val repo = AddonContentRepository(
            InMemoryAddonPreferencesRepository(defaultsWithDisabledSonix + disabledStream),
            newClient(),
        )
        val movie = Channel(
            id = "addon:com.test.disabled:movie:tt1234567",
            mediaType = MediaType.MOVIE,
            name = "Test",
            streamUrl = "addon-stream://com.test.disabled/movie/tt1234567",
            addonId = "com.test.disabled",
            addonItemId = "tt1234567",
            imdbId = "tt1234567",
        )
        val res = repo.resolvePlayableStreams(movie)
        assertTrue(res.isFailure)
    }

    // ------------------------------------------------------------------
    // H. All Video Channels Discovery, Uncapped Skip Pagination, Merge & Audio Isolation
    // ------------------------------------------------------------------

    @Test
    fun `live tv pagination fetches more than 3 variable-size pages including non-beIN tv and channel entries`() = runTest {
        val baseUrl = server.url("/").toString().trimEnd('/')
        val pageSizes = listOf(12, 10, 7, 15, 4) // 5 pages, total = 48 unique channels (> 3 pages & < 20 per page)
        val categories = listOf("News", "Documentary", "Kids", "Entertainment", "Cinema")
        val allPagesBySkip = linkedMapOf<Int, String>()
        var cursor = 0
        for ((pageIdx, size) in pageSizes.withIndex()) {
            val metasJson = (1..size).joinToString(",") { offset ->
                val globalIdx = cursor + offset
                val cat = categories[pageIdx % categories.size]
                """{"id":"ch_$globalIdx","type":"tv","name":"$cat Channel $globalIdx","genres":["$cat"]}"""
            }
            allPagesBySkip[cursor] = """{"metas":[$metasJson]}"""
            cursor += size
        }
        val requestedPaths = CopyOnWriteArrayList<String>()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                requestedPaths += path
                return when (path) {
                    "/alltv/catalog/tv/live_all.json" ->
                        MockResponse().setResponseCode(200).setBody(allPagesBySkip[0]!!)
                    "/alltv/catalog/tv/live_all/skip=12.json" ->
                        MockResponse().setResponseCode(200).setBody(allPagesBySkip[12]!!)
                    "/alltv/catalog/tv/live_all/skip=22.json" ->
                        MockResponse().setResponseCode(200).setBody(allPagesBySkip[22]!!)
                    "/alltv/catalog/tv/live_all/skip=29.json" ->
                        MockResponse().setResponseCode(200).setBody(allPagesBySkip[29]!!)
                    "/alltv/catalog/tv/live_all/skip=44.json" ->
                        MockResponse().setResponseCode(200).setBody(allPagesBySkip[44]!!)
                    "/alltv/catalog/tv/live_all/skip=48.json" ->
                        MockResponse().setResponseCode(200).setBody("""{"metas":[]}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val allTvAddon = StremioAddon(
            id = "com.test.alltv",
            name = "All TV Channels",
            url = "$baseUrl/alltv/manifest.json",
            types = listOf("tv"),
            resources = listOf("catalog"),
            enabled = true,
            source = AddonSource.CUSTOM,
            catalogs = listOf(
                StremioCatalogDescriptor(
                    type = "tv",
                    id = "live_all",
                    name = "All Live",
                    extraNames = listOf("skip"),
                ),
            ),
        )
        val repo = AddonContentRepository(
            InMemoryAddonPreferencesRepository(isolatedDefaults + allTvAddon),
            newClient(),
        )
        val result = repo.refreshAll(force = true)
        assertTrue(result.isSuccess)
        val channels = repo.liveChannels.first()
        assertEquals(48, channels.size)
        assertTrue(channels.none { it.name.contains("beIN", ignoreCase = true) })
        assertTrue(channels.any { it.groupTitle == "News" })
        assertTrue(channels.any { it.groupTitle == "Documentary" })
        assertTrue(channels.any { it.groupTitle == "Kids" })
        assertTrue(channels.any { it.groupTitle == "Cinema" })
        assertEquals(listOf(0, 1, 2, 47), listOf(channels[0].sourceOrder, channels[1].sourceOrder, channels[2].sourceOrder, channels[47].sourceOrder))
        assertTrue(requestedPaths.contains("/alltv/catalog/tv/live_all/skip=48.json"))
        assertTrue(repo.contentStatus.value.addonErrors.isEmpty())
    }

    @Test
    fun `pagination stops safely when server ignores skip and repeats page 0 without duplicating items`() = runTest {
        val baseUrl = server.url("/").toString().trimEnd('/')
        val calls = AtomicInteger(0)
        val requestedPaths = CopyOnWriteArrayList<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                calls.incrementAndGet()
                requestedPaths += request.path.orEmpty()
                return MockResponse().setResponseCode(200).setBody(
                    """
                    {
                      "metas": [
                        {"id":"rep_1","type":"channel","name":"News One"},
                        {"id":"rep_2","type":"channel","name":"Kids One"}
                      ]
                    }
                    """.trimIndent(),
                )
            }
        }
        val repeatingAddon = StremioAddon(
            id = "com.test.repeat",
            name = "Repeating Addon",
            url = "$baseUrl/repeat/manifest.json",
            types = listOf("channel"),
            resources = listOf("catalog"),
            enabled = true,
            source = AddonSource.CUSTOM,
            catalogs = listOf(
                StremioCatalogDescriptor(type = "channel", id = "all", name = "All", extraNames = listOf("skip")),
            ),
        )
        val repo = AddonContentRepository(
            InMemoryAddonPreferencesRepository(isolatedDefaults + repeatingAddon),
            newClient(),
        )
        // Await the single initial auto-sync triggered by AddonContentRepository.init
        repo.contentStatus.first { !it.isSyncing && it.lastSyncedAtMs != null }
        val channels = repo.liveChannels.first()
        assertEquals(2, channels.size)
        assertEquals(2, calls.get()) // page 0 + single repeated skip=2 page -> stopped immediately
        assertEquals(
            listOf(
                "/repeat/catalog/channel/all.json",
                "/repeat/catalog/channel/all/skip=2.json",
            ),
            requestedPaths.toList(),
        )
    }

    @Test
    fun `pagination preserves collected channels when later skip page fails with HTTP 500`() = runTest {
        val baseUrl = server.url("/").toString().trimEnd('/')
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/partial/catalog/tv/live.json" -> MockResponse().setResponseCode(200).setBody(
                        """{"metas":[{"id":"p1","type":"tv","name":"News A"},{"id":"p2","type":"tv","name":"News B"}]}""",
                    )
                    "/partial/catalog/tv/live/skip=2.json" -> MockResponse().setResponseCode(200).setBody(
                        """{"metas":[{"id":"p3","type":"tv","name":"Doc C"},{"id":"p4","type":"tv","name":"Kids D"}]}""",
                    )
                    "/partial/catalog/tv/live/skip=4.json" -> MockResponse().setResponseCode(500).setBody("server error")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val partialAddon = StremioAddon(
            id = "com.test.partial",
            name = "Partial TV",
            url = "$baseUrl/partial/manifest.json",
            types = listOf("tv"),
            resources = listOf("catalog"),
            enabled = true,
            source = AddonSource.CUSTOM,
            catalogs = listOf(
                StremioCatalogDescriptor(type = "tv", id = "live", name = "Live", extraNames = listOf("skip")),
            ),
        )
        val repo = AddonContentRepository(
            InMemoryAddonPreferencesRepository(isolatedDefaults + partialAddon),
            newClient(),
        )
        val result = repo.refreshAll(force = true)
        assertTrue(result.isSuccess)
        val channels = repo.liveChannels.first()
        assertEquals(listOf("p1", "p2", "p3", "p4"), channels.map { it.addonItemId })
        assertNotNull(repo.contentStatus.value.addonErrors["com.test.partial"])
        assertNull(repo.contentStatus.value.sectionErrors[SyncSection.LIVE])
    }

    @Test
    fun `multi-catalog merge deduplicates same canonical id while enriching missing fields and preserves same-name different-id channels`() = runTest {
        val baseUrl = server.url("/").toString().trimEnd('/')
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/multi/catalog/tv/cat_one.json" -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "metas": [
                            {"id":"shared_1","type":"tv","name":"News HD"},
                            {"id":"distinct_2","type":"tv","name":"News HD","logo":"https://cdn.example/news2.png"}
                          ]
                        }
                        """.trimIndent(),
                    )
                    "/multi/catalog/tv/cat_two.json" -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "metas": [
                            {
                              "id":"shared_1",
                              "type":"tv",
                              "name":"News HD",
                              "logo":"https://cdn.example/news1.png",
                              "description":"24/7 World News",
                              "imdb_id":"tt9999999"
                            },
                            {"id":"doc_3","type":"tv","name":"Nature Earth","genres":["Documentary"]}
                          ]
                        }
                        """.trimIndent(),
                    )
                    "/multi2/catalog/channel/kids.json" -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "metas": [
                            {"id":"kids_1","type":"channel","name":"Cartoon Fun","genres":["Kids"]}
                          ]
                        }
                        """.trimIndent(),
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val multiAddon1 = StremioAddon(
            id = "com.test.multi1",
            name = "Multi TV 1",
            url = "$baseUrl/multi/manifest.json",
            types = listOf("tv"),
            resources = listOf("catalog"),
            enabled = true,
            source = AddonSource.CUSTOM,
            catalogs = listOf(
                StremioCatalogDescriptor(type = "tv", id = "cat_one", name = "First"),
                StremioCatalogDescriptor(type = "tv", id = "cat_two", name = "Second"),
            ),
        )
        val multiAddon2 = StremioAddon(
            id = "com.test.multi2",
            name = "Multi Channel 2",
            url = "$baseUrl/multi2/manifest.json",
            types = listOf("channel"),
            resources = listOf("catalog"),
            enabled = true,
            source = AddonSource.CUSTOM,
            catalogs = listOf(
                StremioCatalogDescriptor(type = "channel", id = "kids", name = "Kids"),
            ),
        )
        val repo = AddonContentRepository(
            InMemoryAddonPreferencesRepository(isolatedDefaults + listOf(multiAddon1, multiAddon2)),
            newClient(),
        )
        assertTrue(repo.refreshAll(force = true).isSuccess)
        val channels = repo.liveChannels.first()
        assertEquals(4, channels.size)

        val shared = channels.first { it.addonItemId == "shared_1" }
        assertEquals("https://cdn.example/news1.png", shared.logoUrl)
        assertEquals("24/7 World News", shared.plot)
        assertEquals("tt9999999", shared.imdbId)
        assertEquals("com.test.multi1", shared.addonId)
        assertEquals("tv", shared.addonItemType)

        val sameNameDistinctId = channels.first { it.addonItemId == "distinct_2" }
        assertEquals("News HD", sameNameDistinctId.name)
        assertEquals("https://cdn.example/news2.png", sameNameDistinctId.logoUrl)

        val kids = channels.first { it.addonItemId == "kids_1" }
        assertEquals("com.test.multi2", kids.addonId)
        assertEquals("channel", kids.addonItemType)
    }

    @Test
    fun `sonix video catalogOnly discovers non-beIN channels resolves via streamOnly without clean filter and keeps fetchAddonStreams isolated`() = runTest {
        val baseUrl = server.url("/").toString().trimEnd('/')
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/sonixvideo/catalog/tv/all.json" -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "metas": [
                            {"id":"sv_doc_1","type":"tv","name":"Science TV HD","genres":["Documentary"]}
                          ]
                        }
                        """.trimIndent(),
                    )
                    "/vstream/stream/tv/sv_doc_1.json" -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "streams": [
                            {"name":"Standard (NoFreeze)","title":"Direct NoFreeze Feed","url":"https://video.example/science/nofreeze.m3u8"},
                            {"name":"V2","title":"Backup (V2)","url":"https://video.example/v2/science.m3u8"}
                          ]
                        }
                        """.trimIndent(),
                    )
                    "/failstream/stream/tv/missing_ch.json" -> MockResponse().setResponseCode(500).setBody("down")
                    "/audioaddon/stream/tv/au_1.json" -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "streams": [
                            {"name":"Clean","title":"Clean Audio","url":"https://audio.example/clean/index.m3u8"},
                            {"name":"V2","title":"Blocked (V2)","url":"https://audio.example/v2/blocked.m3u8"},
                            {"name":"Direct","title":"Direct Audio","url":"https://audio.example/direct/index.m3u8"}
                          ]
                        }
                        """.trimIndent(),
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val sonixVideoCatOnly = StremioAddon(
            id = DefaultAddonsRegistry.SONIX_VIDEO_ADDON_ID,
            name = "SONIX VIDEO",
            url = "$baseUrl/sonixvideo/manifest.json",
            types = listOf("tv"),
            resources = listOf("catalog"),
            enabled = true,
            source = AddonSource.CUSTOM,
            catalogs = listOf(StremioCatalogDescriptor(type = "tv", id = "all", name = "All Channels")),
        )
        val streamOnly = StremioAddon(
            id = "com.test.vstream",
            name = "Video Stream Provider",
            url = "$baseUrl/vstream/manifest.json",
            types = listOf("tv"),
            resources = listOf("stream"),
            enabled = true,
            source = AddonSource.CUSTOM,
        )
        val client = newClient()
        val repo = AddonContentRepository(
            InMemoryAddonPreferencesRepository(isolatedDefaults + listOf(sonixVideoCatOnly, streamOnly)),
            client,
        )
        assertTrue(repo.refreshAll(force = true).isSuccess)
        val ch = repo.liveChannels.first().single()
        assertEquals(DefaultAddonsRegistry.SONIX_VIDEO_ADDON_ID, ch.addonId)
        assertEquals("Science TV HD", ch.name)

        // Video stream resolution MUST strictly select NoFreeze only and exclude V2/Backup
        val videoStreams = repo.resolvePlayableStreams(ch).getOrThrow()
        assertEquals(1, videoStreams.size)
        assertEquals("https://video.example/science/nofreeze.m3u8", videoStreams.single().url)
        assertFalse(videoStreams.any { it.url == "https://video.example/v2/science.m3u8" })

        // Missing/failing stream MUST return failure (no fake stream URL)
        val failRepo = AddonContentRepository(
            InMemoryAddonPreferencesRepository(
                isolatedDefaults + StremioAddon(
                    id = "com.test.failstream",
                    name = "Fail Stream",
                    url = "$baseUrl/failstream/manifest.json",
                    types = listOf("tv"),
                    resources = listOf("stream"),
                    enabled = true,
                    source = AddonSource.CUSTOM,
                ),
            ),
            client,
        )
        val missingChannel = ch.copy(addonItemId = "missing_ch", externalId = "missing_ch")
        assertTrue(failRepo.resolvePlayableStreams(missingChannel).isFailure)

        // Audio Addons fetchAddonStreams() MUST remain strictly filtered by AddonAudioSourcePolicy
        val audioAddon = DefaultAddonsRegistry.defaultAddons
            .first { it.id == DefaultAddonsRegistry.SONIX_ADDONS_ID }
            .copy(url = "$baseUrl/audioaddon/manifest.json")
        val audioStreams = client.fetchAddonStreams(audioAddon, "tv", "au_1")
        assertEquals(1, audioStreams.size)
        assertEquals("https://audio.example/clean/index.m3u8", audioStreams.single().url)
    }

    @Test
    fun `real SONIX ADDONS manifest discovers live tv channels skips searchOnly catalogs keeps audio isolation and honors disable state`() = runTest {
        val baseUrl = server.url("/").toString().trimEnd('/')
        val requestedPaths = CopyOnWriteArrayList<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                requestedPaths += path
                return when {
                    path == "/sonix/manifest.json" -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "id": "org.stremio.vavoo.clean",
                          "version": "5.1.0",
                          "name": "SONIX ADDONS",
                          "description": "Live TV + EPG + Clean Audio",
                          "resources": ["catalog", "meta", "stream"],
                          "types": ["tv"],
                          "idPrefixes": ["vavoo", "vavoo_"],
                          "catalogs": [
                            {
                              "type": "tv",
                              "id": "sonix_premium_promo",
                              "name": "SONIX Premium",
                              "extra": []
                            },
                            {
                              "type": "tv",
                              "id": "vavoo_tv_ar",
                              "name": "Arabic TV",
                              "extra": [
                                {"name": "search", "isRequired": false},
                                {"name": "skip", "isRequired": false},
                                {"name": "date", "isRequired": false},
                                {"name": "genre", "isRequired": false}
                              ]
                            },
                            {
                              "type": "tv",
                              "id": "vavoo_search_ar",
                              "name": "Search Arabic TV",
                              "extra": [
                                {"name": "search", "isRequired": true}
                              ]
                            }
                          ],
                          "behaviorHints": {
                            "configurable": false,
                            "configurationRequired": false,
                            "epgProvider": true
                          }
                        }
                        """.trimIndent(),
                    )
                    path == "/sonix/catalog/tv/sonix_premium_promo.json" -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "metas": [
                            {"id":"vavoo_sonix_premium","type":"tv","name":"SONIX Premium Info"}
                          ]
                        }
                        """.trimIndent(),
                    )
                    path == "/sonix/catalog/tv/vavoo_tv_ar.json" -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "metas": [
                            {"id":"vavoo_SKY NEWS ARABIC HD|group:ar","type":"tv","name":"SKY NEWS ARABIC HD","genres":["News"]},
                            {"id":"vavoo_AL JAZEERA HD|group:ar","type":"tv","name":"AL JAZEERA HD","genres":["News"]}
                          ]
                        }
                        """.trimIndent(),
                    )
                    path == "/sonix/catalog/tv/vavoo_tv_ar/skip=2.json" -> MockResponse().setResponseCode(200).setBody(
                        """{"metas": []}""",
                    )
                    path.startsWith("/sonix/stream/tv/") -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "streams": [
                            {"name":"SONIX Audio","title":"SONIX | NoFreeze Audio","url":"https://live.example/nofreeze/index.m3u8"},
                            {"name":"SONIX Standard","title":"SONIX | Backup (V2)","url":"https://live.example/v2/backup.m3u8"}
                          ]
                        }
                        """.trimIndent(),
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val client = newClient()
        val parsed = client.fetchAndNormalizeManifest("$baseUrl/sonix/manifest.json", AddonSource.DEFAULT)
        assertEquals(DefaultAddonsRegistry.SONIX_ADDONS_ID, parsed.id)
        assertTrue(parsed.isDedicatedExternalAudioAddon())
        assertTrue(AddonRole.EXTERNAL_AUDIO in parsed.roles())
        assertTrue(AddonRole.CHANNELS in parsed.roles())
        assertTrue(AddonRole.METADATA in parsed.roles())
        assertTrue(parsed.isPlayableContentAddon())
        assertTrue(parsed.supportsLiveTvContent())

        val repo = AddonContentRepository(
            InMemoryAddonPreferencesRepository(utilityDefaultsOnly + parsed),
            client,
        )
        assertTrue(repo.refreshAll(force = true).isSuccess)

        val channels = repo.liveChannels.first()
        assertEquals(3, channels.size)
        assertTrue(channels.any { it.name == "SKY NEWS ARABIC HD" })
        assertTrue(channels.any { it.name == "AL JAZEERA HD" })
        assertTrue(requestedPaths.none { it.contains("vavoo_search_ar") })

        val status = repo.contentStatus.value
        assertEquals(4, status.installedAddonsCount)
        assertEquals(1, status.enabledContentAddonsCount)
        assertEquals(0, status.disabledContentAddonsCount)
        assertTrue(status.hasEnabledLiveAddon)
        assertTrue(status.catalogFetchSucceeded)
        assertTrue(status.addonErrors.isEmpty())

        // Video resolution MUST reject audio-only + excluded Backup (V2) streams with explicit NoFreeze diagnostic error
        val skyNews = channels.first { it.name == "SKY NEWS ARABIC HD" }
        val videoResult = repo.resolvePlayableStreams(skyNews)
        assertTrue(videoResult.isFailure)
        assertTrue(videoResult.exceptionOrNull()?.message.orEmpty().contains("NoFreeze"))

        // Audio Addons fetchAddonStreams() MUST keep strict Clean/NoFreeze filtering
        val audioStreams = client.fetchAddonStreams(parsed, "tv", "vavoo_SKY NEWS ARABIC HD|group:ar")
        assertEquals(1, audioStreams.size)
        assertEquals("https://live.example/nofreeze/index.m3u8", audioStreams.single().url)

        // When disabled, SONIX ADDONS is excluded and disabledContentAddonsCount == 1
        val disabledRepo = AddonContentRepository(
            InMemoryAddonPreferencesRepository(utilityDefaultsOnly + parsed.copy(enabled = false)),
            client,
        )
        disabledRepo.refreshAll(force = true)
        assertTrue(disabledRepo.liveChannels.first().isEmpty())
        val disabledStatus = disabledRepo.contentStatus.value
        assertEquals(4, disabledStatus.installedAddonsCount)
        assertEquals(0, disabledStatus.enabledContentAddonsCount)
        assertEquals(1, disabledStatus.disabledContentAddonsCount)
        assertFalse(disabledStatus.hasEnabledLiveAddon)
    }
}
