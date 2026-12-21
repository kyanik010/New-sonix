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
        val nonVideoDefaults = DefaultAddonsRegistry.defaultAddons.filterNot { it.isDedicatedVideoAddon() }
        val repo = AddonContentRepository(
            InMemoryAddonPreferencesRepository(nonVideoDefaults + storedAddon, enforceDefaults = false),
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
        val nonVideoDefaults = DefaultAddonsRegistry.defaultAddons.filterNot { it.isDedicatedVideoAddon() }
        val repo = AddonContentRepository(
            InMemoryAddonPreferencesRepository(nonVideoDefaults + searchAddon, enforceDefaults = false),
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

        val nonVideoDefaults = DefaultAddonsRegistry.defaultAddons.filterNot { it.isDedicatedVideoAddon() }
        val repo = AddonContentRepository(
            InMemoryAddonPreferencesRepository(
                nonVideoDefaults + listOf(catAddon, failingStreamAddon, healthyStreamAddon),
                enforceDefaults = false,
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

        val repo = AddonContentRepository(
            InMemoryAddonPreferencesRepository(
                listOf(cinemeta) + listOf(seriesCatAddon, epStreamAddon),
                enforceDefaults = false,
            ),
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
                            {"name":"LIVE","url":"https://live.example/news.m3u8"}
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

        val nonVideoDefaults = DefaultAddonsRegistry.defaultAddons.filterNot { it.isDedicatedVideoAddon() }
        val repo = AddonContentRepository(
            InMemoryAddonPreferencesRepository(nonVideoDefaults + listOf(liveCat, liveStream), enforceDefaults = false),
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

        val nonVideoDefaults = DefaultAddonsRegistry.defaultAddons.filterNot { it.isDedicatedVideoAddon() }
        val repo = AddonContentRepository(
            InMemoryAddonPreferencesRepository(nonVideoDefaults + listOf(brokenMovies, okTv), enforceDefaults = false),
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
    fun `disabled addon is excluded from catalog and stream resolution and defaults stay isolated`() = runTest {
        val defaults = DefaultAddonsRegistry.defaultAddons
        assertEquals(5, defaults.size)
        val nonVideoDefaults = defaults.filterNot { it.isDedicatedVideoAddon() }
        assertTrue(AddonContentRepository.selectEnabledCatalogAddons(nonVideoDefaults).isEmpty())
        assertTrue(AddonContentRepository.selectEnabledStreamAddons(nonVideoDefaults).isEmpty())
        assertTrue(AddonContentRepository.selectEnabledContentAddons(nonVideoDefaults).isEmpty())
        assertEquals(
            listOf(DefaultAddonsRegistry.SONIX_VIDEO_ADDON_ID),
            AddonContentRepository.selectEnabledContentAddons(defaults).map { it.id },
        )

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
            InMemoryAddonPreferencesRepository(defaults + disabledStream),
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
}
