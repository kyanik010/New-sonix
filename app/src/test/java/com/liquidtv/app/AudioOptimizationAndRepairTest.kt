package com.liquidtv.app

import android.content.Context
import android.provider.Settings
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.media3.common.MimeTypes
import androidx.test.core.app.ApplicationProvider
import com.liquidtv.app.data.audio.AudioM3uParser
import com.liquidtv.app.data.audio.AudioSourceClassifier
import com.liquidtv.app.data.audio.CatalogCacheFileOps
import com.liquidtv.app.data.audio.DefaultExternalAudioCatalogRepository
import com.liquidtv.app.data.audio.ExternalAudioCatalogRepository
import com.liquidtv.app.data.datastore.UserPreferencesDataStore
import com.liquidtv.app.data.remote.StremioAddonClient
import com.liquidtv.app.data.security.CredentialCrypto
import com.liquidtv.app.domain.model.AudioBrandFilter
import com.liquidtv.app.domain.model.AudioChannelBrand
import com.liquidtv.app.domain.model.Channel
import com.liquidtv.app.domain.model.ExternalAudioCatalogResult
import com.liquidtv.app.domain.model.ExternalAudioChannel
import com.liquidtv.app.domain.model.ExternalAudioSyncStage
import com.liquidtv.app.domain.model.PlaylistInfo
import com.liquidtv.app.domain.model.SonixAudioSourceConfig
import com.liquidtv.app.domain.model.Subscription
import com.liquidtv.app.domain.model.SubscriptionOrigin
import com.liquidtv.app.domain.repository.SubscriptionRepository
import com.liquidtv.app.player.ExternalAudioController
import com.liquidtv.app.player.ExternalAudioEngineState
import com.liquidtv.app.player.Media3ExternalAudioController
import com.liquidtv.app.player.PlayerViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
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
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AudioOptimizationAndRepairTest {

    private lateinit var context: Context
    private lateinit var server: MockWebServer
    private val testDispatcher = UnconfinedTestDispatcher()

    private val plainCrypto = object : CredentialCrypto {
        override fun encrypt(plaintext: String): String = "enc:$plaintext"
        override fun decrypt(ciphertext: String): String = ciphertext.removePrefix("enc:")
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        context = ApplicationProvider.getApplicationContext()
        Settings.Secure.putString(
            context.contentResolver,
            Settings.Secure.ANDROID_ID,
            "robolectric-sonix-optimization-test-id",
        )
        cacheFile().delete()
        File(context.filesDir, "liquidtv_external_audio_catalog_v1.enc.tmp").delete()
        File(context.filesDir, "liquidtv_external_audio_catalog_v1.enc.bak").delete()
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
        Dispatchers.resetMain()
    }

    private fun cacheFile(): File = File(context.filesDir, "liquidtv_external_audio_catalog_v1.enc")

    private fun publicDns(): (String) -> Array<InetAddress> = {
        arrayOf(InetAddress.getByAddress(byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34)))
    }

    // -------------------------------------------------------------------------
    // 1. AudioSourceClassifier compatibility & edge cases
    // -------------------------------------------------------------------------

    @Test
    fun `AudioSourceClassifier preserves Arabic and English classification, VOD exclusions, quality ranks, sorting, and filtering`() {
        assertEquals(AudioChannelBrand.BEIN_SPORTS, AudioSourceClassifier.classify("beIN SPORTS [MAX] 1 (FHD)", "رياضة • Live"))
        assertEquals(AudioChannelBrand.BEIN_SPORTS, AudioSourceClassifier.classify("بِي أَنْ سْبُورْت 1", null))
        assertEquals(AudioChannelBrand.BEIN_SPORTS, AudioSourceClassifier.classify("بي ان سبورت 2", "قنوات الرياضية"))
        assertEquals(AudioChannelBrand.ALWAN, AudioSourceClassifier.classify("AL-WAN 3 4K", "Sports"))
        assertEquals(AudioChannelBrand.ALWAN, AudioSourceClassifier.classify("ألوان 1", "قنوات ألوان"))

        assertEquals(AudioChannelBrand.OTHER, AudioSourceClassifier.classify("beIN SPORTS Movies 1", "Live"))
        assertEquals(AudioChannelBrand.OTHER, AudioSourceClassifier.classify("مسلسل ألوان الحلقة 5", "مسلسلات"))
        assertEquals(AudioChannelBrand.OTHER, AudioSourceClassifier.classify("beIN Sports Season 1 Episode 2", "Series"))
        assertEquals(AudioChannelBrand.OTHER, AudioSourceClassifier.classify("beIN MOVIES 1", null))
        assertEquals(AudioChannelBrand.OTHER, AudioSourceClassifier.classify("SSC NEWS 1", null))
        assertEquals(AudioChannelBrand.BEIN_SPORTS, AudioSourceClassifier.classify("beIN SPORTS NEWS 1", "Sports"))

        assertEquals(0, AudioSourceClassifier.qualityRank("beIN SPORTS 1 SD"))
        assertEquals(1, AudioSourceClassifier.qualityRank("beIN SPORTS 1 360p"))
        assertEquals(2, AudioSourceClassifier.qualityRank("beIN SPORTS 1 480p"))
        assertEquals(3, AudioSourceClassifier.qualityRank("beIN SPORTS 1 576p"))
        assertEquals(4, AudioSourceClassifier.qualityRank("beIN SPORTS 1 720p"))
        assertEquals(5, AudioSourceClassifier.qualityRank("beIN SPORTS 1 FHD"))
        assertEquals(6, AudioSourceClassifier.qualityRank("beIN SPORTS 1 QHD"))
        assertEquals(7, AudioSourceClassifier.qualityRank("beIN SPORTS 1 4K UHD"))
        assertEquals(8, AudioSourceClassifier.qualityRank("beIN SPORTS 1 8K"))
        assertEquals(99, AudioSourceClassifier.qualityRank("beIN SPORTS 1"))
        // Picks highest rank when multiple quality tokens appear
        assertEquals(7, AudioSourceClassifier.qualityRank("beIN SPORTS 1 HD 4K"))

        val cUnknown = ExternalAudioChannel("u", "beIN SPORTS 1", "10", "http://ex/u", AudioChannelBrand.BEIN_SPORTS, "beIN", qualityRank = 99, qualityLabel = "")
        val cAlwan = ExternalAudioChannel("a", "ALWAN 1 SD", "1", "http://ex/a", AudioChannelBrand.ALWAN, "ALWAN", qualityRank = 0, qualityLabel = "SD")
        val cSd2 = ExternalAudioChannel("s2", "beIN SPORTS 2 SD", "2", "http://ex/s2", AudioChannelBrand.BEIN_SPORTS, "beIN", qualityRank = 0, qualityLabel = "SD")
        val cSd1B = ExternalAudioChannel("s1b", "beIN SPORTS 1 SD B", "1", "http://ex/s1b", AudioChannelBrand.BEIN_SPORTS, "beIN", qualityRank = 0, qualityLabel = "SD")
        val cSd1A = ExternalAudioChannel("s1a", "beIN SPORTS 1 SD A", "1", "http://ex/s1a", AudioChannelBrand.BEIN_SPORTS, "beIN", qualityRank = 0, qualityLabel = "SD")

        val sorted = AudioSourceClassifier.sortChannels(listOf(cUnknown, cAlwan, cSd2, cSd1B, cSd1A))
        assertEquals(listOf("s1a", "s1b", "s2", "u", "a"), sorted.map { it.id })

        val arabicAliasMatch = AudioSourceClassifier.filterChannels(sorted, AudioBrandFilter.BEIN_SPORTS, "بين سبورت")
        assertEquals(listOf("s1a", "s1b", "s2", "u"), arabicAliasMatch.map { it.id })
        val exactMatch = AudioSourceClassifier.filterChannels(sorted, AudioBrandFilter.BEIN_SPORTS, "beIN SPORTS 2")
        assertEquals(listOf("s2"), exactMatch.map { it.id })
    }

    // -------------------------------------------------------------------------
    // 2. AudioM3uParser host DNS caching (allowed + blocked) & URL variants
    // -------------------------------------------------------------------------

    @Test
    fun `AudioM3uParser caches both allowed and blocked host DNS lookups and handles http https query tokens`() {
        val dnsCallsByHost = ConcurrentHashMap<String, AtomicInteger>()
        val countingDns: (String) -> Array<InetAddress> = { host ->
            dnsCallsByHost.computeIfAbsent(host) { AtomicInteger(0) }.incrementAndGet()
            when (host.lowercase()) {
                "ssrf.blocked.test" -> arrayOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
                else -> arrayOf(InetAddress.getByAddress(byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34)))
            }
        }

        val m3u = """
            #EXTM3U
            #EXTINF:-1 tvg-chno="1" group-title="beIN",beIN SPORTS 1 HD
            https://cdn.allowed.test/live/b1.m3u8?token=abc
            #EXTINF:-1 tvg-chno="2" group-title="beIN",beIN SPORTS 2 FHD
            http://cdn.allowed.test/live/b2.ts?token=def
            #EXTINF:-1 tvg-chno="3" group-title="beIN",beIN SPORTS 1 Duplicate
            https://cdn.allowed.test/live/b1.m3u8?token=abc
            #EXTINF:-1 tvg-chno="4" group-title="beIN",beIN SPORTS Blocked 1
            http://ssrf.blocked.test/live/1.m3u8
            #EXTINF:-1 tvg-chno="5" group-title="ALWAN",ALWAN Blocked 2
            http://ssrf.blocked.test/live/2.ts
            #EXTINF:-1 tvg-chno="6" group-title="ALWAN",ALWAN 1 HD
            https://alwan.allowed.test/stream/1.m3u8?auth=xyz#frag
            #EXTINF:-1 tvg-chno="7" group-title="General",BBC World
            https://cdn.allowed.test/live/bbc.m3u8
            #EXTINF:-1,beIN SPORTS Bad Scheme
            ftp://cdn.allowed.test/live/bad.ts
        """.trimIndent()

        val channels = AudioM3uParser.parse(
            input = ByteArrayInputStream(m3u.toByteArray(Charsets.UTF_8)),
            baseUrl = "https://panel.example.com/list.m3u",
            dnsResolver = countingDns,
        )

        assertEquals(3, channels.size)
        assertEquals(1, dnsCallsByHost["cdn.allowed.test"]?.get())
        assertEquals(1, dnsCallsByHost["ssrf.blocked.test"]?.get())
        assertEquals(1, dnsCallsByHost["alwan.allowed.test"]?.get())
        assertTrue(channels.any { it.streamUrl == "https://cdn.allowed.test/live/b1.m3u8?token=abc" && it.containerExtension == "m3u8" })
        assertTrue(channels.any { it.streamUrl == "http://cdn.allowed.test/live/b2.ts?token=def" && it.containerExtension == "ts" })
        assertTrue(channels.any { it.streamUrl == "https://alwan.allowed.test/stream/1.m3u8?auth=xyz#frag" && it.containerExtension == "m3u8" })
    }

    // -------------------------------------------------------------------------
    // 3. DefaultExternalAudioCatalogRepository: single DNS lookup & safe cache replace
    // -------------------------------------------------------------------------

    @Test
    fun `DefaultExternalAudioCatalogRepository performs a single DNS lookup per URL when host fails DNS`() = runTest {
        val dnsLookupCount = AtomicInteger(0)
        val fakeSonixRepo = FakeSonixControlRepository().apply {
            audioSourcesHandler = {
                Result.success(
                    SonixAudioSourceConfig(
                        configured = true,
                        m3uUrl = "http://missing-host.example.test:${server.port}/playlist.m3u",
                        updatedAt = "v1",
                    ),
                )
            }
        }
        val repo = DefaultExternalAudioCatalogRepository(
            context = context,
            okHttpClient = OkHttpClient(),
            credentialCrypto = plainCrypto,
            sonixControlRepository = fakeSonixRepo,
            dnsResolver = { host ->
                dnsLookupCount.incrementAndGet()
                throw UnknownHostException("NXDOMAIN: $host")
            },
            connectionFactory = { url -> url.openConnection() as HttpURLConnection },
            m3uConnectTimeoutMs = 500,
            m3uReadTimeoutMs = 500,
            clockMs = { 1764080000000L },
        )

        val result = repo.syncFromPanel(forceRefresh = true)
        assertTrue(result.channels.isEmpty())
        assertTrue(result.error.orEmpty().contains("DNS"))
        assertEquals(1, dnsLookupCount.get())
    }

    @Test
    fun `DefaultExternalAudioCatalogRepository preserves old cache if write or fallback replace fails and cleans temp files`() = runTest {
        val seedEnvelope = """{"version":2,"updatedAt":"old","lastSyncedEpochMs":1764060000000,"sourceHash":"oldHash","channels":[{"id":"old-1","name":"beIN SPORTS 1 SD","number":"1","streamUrl":"http://cdn.example.com/old.m3u8","brand":"BEIN_SPORTS","categoryName":"beIN","containerExtension":"m3u8","qualityRank":0,"qualityLabel":"SD"}]}"""
        val seedEncrypted = plainCrypto.encrypt(seedEnvelope)
        cacheFile().writeText(seedEncrypted, Charsets.UTF_8)

        val host = "cdn-atomic.example.test"
        val url = "http://$host:${server.port}/list.m3u"
        val freshM3u = """
            #EXTM3U
            #EXTINF:-1 tvg-chno="2" group-title="ALWAN",ALWAN 1 HD
            http://cdn.example.com/new.m3u8
        """.trimIndent()

        var version = 1
        val fakeSonixRepo = FakeSonixControlRepository().apply {
            audioSourcesHandler = {
                Result.success(SonixAudioSourceConfig(configured = true, m3uUrl = url, updatedAt = "v$version"))
            }
        }

        val failWrite = AtomicBoolean(true)
        val failOsRename = AtomicBoolean(false)
        val failTargetFileRename = AtomicBoolean(false)

        val testFileOps = object : CatalogCacheFileOps {
            override fun writeBytesSync(file: File, bytes: ByteArray) {
                if (failWrite.get()) throw IOException("simulated disk full")
                FileOutputStream(file).use { it.write(bytes) }
            }

            override fun osRename(from: File, to: File) {
                if (failOsRename.get()) throw IOException("simulated EXDEV")
                android.system.Os.rename(from.absolutePath, to.absolutePath)
            }

            override fun fileRename(from: File, to: File): Boolean {
                if (failTargetFileRename.get() && from.name.endsWith(".tmp")) {
                    return false
                }
                return from.renameTo(to)
            }
        }

        fun makeRepo() = DefaultExternalAudioCatalogRepository(
            context = context,
            okHttpClient = OkHttpClient(),
            credentialCrypto = plainCrypto,
            sonixControlRepository = fakeSonixRepo,
            dnsResolver = publicDns(),
            connectionFactory = { target ->
                val rewritten = if (target.host.equals(host, ignoreCase = true)) {
                    URL("http", "127.0.0.1", server.port, target.file)
                } else {
                    target
                }
                rewritten.openConnection() as HttpURLConnection
            },
            m3uConnectTimeoutMs = 1_000,
            m3uReadTimeoutMs = 1_000,
            clockMs = { 1764090000000L },
            cacheFileOps = testFileOps,
        )

        // 1) Temp file write failure -> old cache untouched, no .tmp leftover
        server.enqueue(MockResponse().setResponseCode(200).setBody(freshM3u))
        val resWriteFail = makeRepo().syncFromPanel(forceRefresh = true)
        assertEquals(listOf("old-1"), resWriteFail.channels.map { it.id })
        assertTrue(resWriteFail.fromCache)
        assertNotNull(resWriteFail.warning)
        assertEquals(seedEncrypted, cacheFile().readText(Charsets.UTF_8))
        assertFalse(File(context.filesDir, "liquidtv_external_audio_catalog_v1.enc.tmp").exists())

        // 2) osRename fails AND fallback rename(tmp -> target) fails -> .bak restored, old cache intact
        failWrite.set(false)
        failOsRename.set(true)
        failTargetFileRename.set(true)
        version = 2
        server.enqueue(MockResponse().setResponseCode(200).setBody(freshM3u))
        val resReplaceFail = makeRepo().syncFromPanel(forceRefresh = true)
        assertEquals(listOf("old-1"), resReplaceFail.channels.map { it.id })
        assertTrue(resReplaceFail.fromCache)
        assertNotNull(resReplaceFail.warning)
        assertEquals(seedEncrypted, cacheFile().readText(Charsets.UTF_8))
        assertFalse(File(context.filesDir, "liquidtv_external_audio_catalog_v1.enc.tmp").exists())
        assertFalse(File(context.filesDir, "liquidtv_external_audio_catalog_v1.enc.bak").exists())

        // 3) osRename fails, fallback backup-and-replace succeeds -> new cache saved, .bak/.tmp cleaned
        failTargetFileRename.set(false)
        version = 3
        server.enqueue(MockResponse().setResponseCode(200).setBody(freshM3u))
        val resReplaceOk = makeRepo().syncFromPanel(forceRefresh = true)
        assertFalse(resReplaceOk.fromCache)
        assertEquals(1, resReplaceOk.channels.size)
        assertEquals("http://cdn.example.com/new.m3u8", resReplaceOk.channels.first().streamUrl)
        assertFalse(File(context.filesDir, "liquidtv_external_audio_catalog_v1.enc.tmp").exists())
        assertFalse(File(context.filesDir, "liquidtv_external_audio_catalog_v1.enc.bak").exists())
    }

    // -------------------------------------------------------------------------
    // 4. Media3ExternalAudioController candidate URL building & MIME detection
    // -------------------------------------------------------------------------

    @Test
    fun `Media3ExternalAudioController preserves query params and fragments when swapping m3u8 and ts extensions`() {
        val controller = Media3ExternalAudioController(context, OkHttpClient())

        val hlsWithToken = ExternalAudioChannel(
            id = "c1",
            name = "beIN SPORTS 1 HD",
            number = "1",
            streamUrl = "https://example.com/stream.m3u8?token=123",
            brand = AudioChannelBrand.BEIN_SPORTS,
            categoryName = "beIN",
            containerExtension = "m3u8",
        )
        val hlsCandidates = controller.buildAudioCandidatesForTesting(hlsWithToken)
        assertEquals("https://example.com/stream.m3u8?token=123", hlsCandidates[0].url)
        assertFalse(hlsCandidates[0].forceAutoSniff)
        assertTrue(hlsCandidates.any { it.url == "https://example.com/stream.m3u8?token=123" && it.forceAutoSniff })
        assertTrue(hlsCandidates.any { it.url == "https://example.com/stream.ts?token=123" && it.explicitExtension == "ts" })
        assertTrue(hlsCandidates.any { it.url == "https://example.com/stream?token=123" && it.forceAutoSniff })

        val tsWithFragment = ExternalAudioChannel(
            id = "c2",
            name = "beIN SPORTS 2 HD",
            number = "2",
            streamUrl = "http://example.com/channel.ts?auth=456#live",
            brand = AudioChannelBrand.BEIN_SPORTS,
            categoryName = "beIN",
            containerExtension = "ts",
        )
        val tsCandidates = controller.buildAudioCandidatesForTesting(tsWithFragment)
        assertEquals("http://example.com/channel.ts?auth=456#live", tsCandidates[0].url)
        assertTrue(tsCandidates.any { it.url == "http://example.com/channel.m3u8?auth=456#live" && it.explicitExtension == "m3u8" })
        assertTrue(tsCandidates.any { it.url == "http://example.com/channel?auth=456#live" && it.forceAutoSniff })

        val tokenWithDotM3u8 = ExternalAudioChannel(
            id = "c3",
            name = "ALWAN 1 HD",
            number = "3",
            streamUrl = "http://example.com/live/123?token=abc.m3u8",
            brand = AudioChannelBrand.ALWAN,
            categoryName = "ALWAN",
            containerExtension = "",
        )
        val tokenCandidates = controller.buildAudioCandidatesForTesting(tokenWithDotM3u8)
        assertEquals(2, tokenCandidates.size)
        assertFalse(tokenCandidates.any { it.url.contains(".ts") })

        val extensionless = ExternalAudioChannel(
            id = "c4",
            name = "ALWAN 2 HD",
            number = "4",
            streamUrl = "http://example.com/live/123?token=abc",
            brand = AudioChannelBrand.ALWAN,
            categoryName = "ALWAN",
            containerExtension = "",
        )
        val extlessCandidates = controller.buildAudioCandidatesForTesting(extensionless)
        assertEquals(1, extlessCandidates.size)
        assertEquals("http://example.com/live/123?token=abc", extlessCandidates[0].url)

        assertEquals(MimeTypes.APPLICATION_M3U8, controller.detectAudioStreamMimeType("https://example.com/stream.m3u8?token=123", "m3u8"))
        assertEquals(MimeTypes.VIDEO_MP2T, controller.detectAudioStreamMimeType("http://example.com/channel.ts?auth=456", "ts"))
        assertEquals(MimeTypes.APPLICATION_M3U8, controller.detectAudioStreamMimeType("https://example.com/live/123.m3u8", null))
        assertEquals(MimeTypes.VIDEO_MP2T, controller.detectAudioStreamMimeType("http://example.com/live/123.ts", null))
        assertNull(controller.detectAudioStreamMimeType("http://example.com/live/123?token=abc", null))
    }

    // -------------------------------------------------------------------------
    // 5. PlayerViewModel catalog sync lifecycle: sheet close vs stopAndExit
    // -------------------------------------------------------------------------

    @Test
    fun `closeExternalAudioSheet keeps catalog sync alive while stopAndExit cancels active sync cleanly`() = runBlocking {
        val gate1 = CompletableDeferred<ExternalAudioCatalogResult>()
        val gate2 = CompletableDeferred<ExternalAudioCatalogResult>()
        val callCount = AtomicInteger(0)
        val cancelledInRepo = AtomicInteger(0)

        val newChannel = ExternalAudioChannel(
            id = "ext-new",
            name = "beIN SPORTS 1 FHD",
            number = "1",
            streamUrl = "http://audio.example.org/new.m3u8",
            brand = AudioChannelBrand.BEIN_SPORTS,
            categoryName = "beIN",
            qualityRank = 5,
            qualityLabel = "FHD",
        )

        val repo = object : ExternalAudioCatalogRepository {
            override fun peekCached(): ExternalAudioCatalogResult? = null
            override suspend fun loadCached() = ExternalAudioCatalogResult(channels = emptyList())
            override suspend fun syncFromPanel(forceRefresh: Boolean) = syncFromPanelWithProgress(forceRefresh) {}
            override suspend fun syncFromPanelWithProgress(
                forceRefresh: Boolean,
                onProgress: (ExternalAudioSyncStage) -> Unit,
            ): ExternalAudioCatalogResult {
                val n = callCount.incrementAndGet()
                return try {
                    if (n == 1) gate1.await() else gate2.await()
                } catch (ce: CancellationException) {
                    cancelledInRepo.incrementAndGet()
                    throw ce
                }
            }
        }

        val vmStore = ViewModelStore()
        val viewModel = buildViewModel(vmStore, repo)
        try {
            // 1) Start sync, close sheet -> sync must CONTINUE and deliver channels
            viewModel.openExternalAudioSheet()
            delay(20)
            assertTrue(viewModel.state.value.externalAudio.isLoadingCatalog)
            viewModel.closeExternalAudioSheet()
            assertFalse(viewModel.state.value.externalAudio.isSheetVisible)
            assertTrue(viewModel.state.value.externalAudio.isLoadingCatalog)

            gate1.complete(ExternalAudioCatalogResult(channels = listOf(newChannel), lastSyncedAtMs = 1764091111000L))
            delay(30)
            assertFalse(viewModel.state.value.externalAudio.isLoadingCatalog)
            assertEquals(listOf("ext-new"), viewModel.state.value.externalAudio.channels.map { it.id })

            // 2) Start another sync, call stopAndExit() -> active sync MUST be cancelled cleanly
            viewModel.syncExternalAudioCatalog()
            delay(20)
            assertTrue(viewModel.state.value.externalAudio.isLoadingCatalog)

            viewModel.stopAndExit()
            delay(30)
            assertEquals(1, cancelledInRepo.get())
            assertFalse(viewModel.state.value.externalAudio.isLoadingCatalog)
        } finally {
            gate1.cancel()
            gate2.cancel()
            vmStore.clear()
        }
    }

    private fun buildViewModel(
        vmStore: ViewModelStore,
        catalogRepo: ExternalAudioCatalogRepository,
    ): PlayerViewModel {
        val channelRepo = object : AddonTestChannelRepository() {
            override fun getAllChannels(): Flow<List<Channel>> = flowOf(emptyList())
        }
        val prefsRepo = UserPreferencesDataStore(context)
        val addonPrefsRepo = InMemoryAddonPreferencesRepository()
        val addonClient = StremioAddonClient(OkHttpClient(), context)
        val subRepo = object : SubscriptionRepository {
            override val allSubscriptions: Flow<List<Subscription>> = flowOf(emptyList())
            override val activeSubscription: Flow<Subscription?> = flowOf(null)
            override val syncInfo: Flow<PlaylistInfo> = flowOf(PlaylistInfo())
            override suspend fun getActiveSubscriptionOnce(): Subscription? = null
            override suspend fun getSubscriptionById(id: String): Subscription? = null
            override suspend fun hasAnySubscription(): Boolean = false
            override suspend fun addOrUpdateXtreamSubscription(
                existingId: String?, displayName: String, serverUrl: String, username: String, password: String,
                origin: SubscriptionOrigin, panelServerId: String?, panelServerName: String?, activate: Boolean,
            ): Result<Subscription> = Result.failure(UnsupportedOperationException())
            override suspend fun activateSubscription(subscriptionId: String): Result<Unit> = Result.success(Unit)
            override suspend fun syncSubscription(subscriptionId: String): Result<Unit> = Result.success(Unit)
            override suspend fun syncActiveSubscription(): Result<Unit> = Result.success(Unit)
            override suspend fun syncActiveEpg(): Result<Unit> = Result.success(Unit)
            override suspend fun deleteSubscription(subscriptionId: String): Result<Unit> = Result.success(Unit)
            override suspend fun getDecryptedXtreamPassword(subscriptionId: String): String? = null
        }
        val fakeAudioCtrl = object : ExternalAudioController {
            override val engineState = MutableStateFlow(ExternalAudioEngineState()).asStateFlow()
            override fun startSession() {}
            override fun release() {}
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
        }
        return ViewModelProvider(
            vmStore,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return PlayerViewModel(
                        channelRepository = channelRepo,
                        userPreferencesRepository = prefsRepo,
                        addonPreferencesRepository = addonPrefsRepo,
                        stremioAddonClient = addonClient,
                        subscriptionRepository = subRepo,
                        externalAudioCatalogRepository = catalogRepo,
                        externalAudioController = fakeAudioCtrl,
                        context = context,
                    ) as T
                }
            },
        )[PlayerViewModel::class.java]
    }
}
