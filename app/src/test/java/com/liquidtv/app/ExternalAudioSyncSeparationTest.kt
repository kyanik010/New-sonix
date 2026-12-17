package com.liquidtv.app

import android.content.Context
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.liquidtv.app.data.audio.AddonAudioCatalogOutcome
import com.liquidtv.app.data.audio.AddonAudioCatalogRepository
import com.liquidtv.app.data.audio.AudioCatalogSyncException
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
import com.liquidtv.app.domain.model.ExternalAudioSourceType
import com.liquidtv.app.domain.model.ExternalAudioSyncStage
import com.liquidtv.app.domain.model.PlaylistInfo
import com.liquidtv.app.domain.model.SonixAudioSourceConfig
import com.liquidtv.app.domain.model.StremioAddon
import com.liquidtv.app.domain.model.Subscription
import com.liquidtv.app.domain.model.SubscriptionOrigin
import com.liquidtv.app.domain.repository.SubscriptionRepository
import com.liquidtv.app.player.ExternalAudioController
import com.liquidtv.app.player.ExternalAudioEngineState
import com.liquidtv.app.player.PlayerViewModel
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
import kotlinx.coroutines.test.setMain
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExternalAudioSyncSeparationTest {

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
        File(context.filesDir, "liquidtv_external_audio_catalog_v1.enc").delete()
        File(context.filesDir, "liquidtv_addon_audio_catalog_v1.enc").delete()
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
        Dispatchers.resetMain()
    }

    private fun sampleAddonChannel(idSuffix: String = "1") = ExternalAudioChannel(
        id = "addon:org.stremio.vavoo.clean:c$idSuffix",
        name = "Addon BEIN SPORTS $idSuffix 4K",
        number = idSuffix,
        streamUrl = "",
        brand = AudioChannelBrand.BEIN_SPORTS,
        categoryName = "Audio Addons • Arabia",
        sourceType = ExternalAudioSourceType.ADDON,
        addonId = "org.stremio.vavoo.clean",
        addonItemId = "vavoo_$idSuffix",
    )

    private fun sampleM3uChannel(idSuffix: String = "1", brand: AudioChannelBrand = AudioChannelBrand.BEIN_SPORTS) =
        ExternalAudioChannel(
            id = "http://m3u.example/$idSuffix.m3u8",
            name = if (brand == AudioChannelBrand.ALWAN) "ALWAN $idSuffix HD" else "beIN SPORTS $idSuffix HD",
            number = idSuffix,
            streamUrl = "http://m3u.example/$idSuffix.m3u8",
            brand = brand,
            categoryName = if (brand == AudioChannelBrand.ALWAN) "ALWAN" else "beIN SPORTS",
            sourceType = ExternalAudioSourceType.M3U,
        )

    private fun installedAddon(): StremioAddon = StremioAddon(
        id = "org.stremio.vavoo.clean",
        name = "SONIX ADDONS",
        version = "5.1.0",
        url = "https://addons.example/cfg/manifest.json",
        enabled = true,
    )

    @Test
    fun `01 syncAddonAudioCatalog calls AddonAudioCatalogRepository only and makes zero M3U or Sonix calls`() = runBlocking {
        val m3uSyncCalls = AtomicInteger(0)
        val addonSyncCalls = AtomicInteger(0)
        val sonixFetchAudioCalls = AtomicInteger(0)

        val sonixRepo = FakeSonixControlRepository().apply {
            audioSourcesHandler = {
                sonixFetchAudioCalls.incrementAndGet()
                Result.success(SonixAudioSourceConfig(configured = true, m3uUrl = "https://m3u.example/list.m3u"))
            }
        }
        val m3uRepo = object : ExternalAudioCatalogRepository {
            override fun peekCached(): ExternalAudioCatalogResult? = null
            override suspend fun loadCached() = ExternalAudioCatalogResult(emptyList())
            override suspend fun syncFromPanel(forceRefresh: Boolean) = syncFromPanelWithProgress(forceRefresh) {}
            override suspend fun syncFromPanelWithProgress(
                forceRefresh: Boolean,
                onProgress: (ExternalAudioSyncStage) -> Unit,
            ): ExternalAudioCatalogResult {
                m3uSyncCalls.incrementAndGet()
                sonixRepo.fetchAudioSources()
                return ExternalAudioCatalogResult(channels = listOf(sampleM3uChannel("1")))
            }
        }
        val addonRepo = FakeAddonRepo(
            preloaded = AddonAudioCatalogOutcome(
                addonInstalled = true,
                addonEnabled = true,
                addonName = "SONIX ADDONS",
                channels = listOf(sampleAddonChannel("1")),
                fromCache = true,
                lastSyncedAtMs = 1_764_000_000_000L,
            ),
            onLoad = {
                addonSyncCalls.incrementAndGet()
                AddonAudioCatalogOutcome(
                    addonInstalled = true,
                    addonEnabled = true,
                    addonName = "SONIX ADDONS",
                    channels = listOf(sampleAddonChannel("1"), sampleAddonChannel("2")),
                    lastSyncedAtMs = 1_764_100_000_000L,
                )
            },
        )

        val vmStore = ViewModelStore()
        val vm = buildViewModel(vmStore, m3uRepo, addonRepo, listOf(installedAddon()))
        try {
            addonSyncCalls.set(0)
            m3uSyncCalls.set(0)
            sonixFetchAudioCalls.set(0)

            vm.syncAddonAudioCatalog(forceRefresh = true)
            delay(30)

            assertEquals(1, addonSyncCalls.get())
            assertEquals(0, m3uSyncCalls.get())
            assertEquals(0, sonixFetchAudioCalls.get())
        } finally {
            vmStore.clear()
        }
    }

    @Test
    fun `02 syncExternalAudioCatalog calls ExternalAudioCatalogRepository only and makes zero Audio Addons calls`() = runBlocking {
        val m3uSyncCalls = AtomicInteger(0)
        val addonSyncCalls = AtomicInteger(0)
        val sonixFetchAudioCalls = AtomicInteger(0)

        val sonixRepo = FakeSonixControlRepository().apply {
            audioSourcesHandler = {
                sonixFetchAudioCalls.incrementAndGet()
                Result.success(SonixAudioSourceConfig(configured = true, m3uUrl = "https://m3u.example/list.m3u"))
            }
        }
        val m3uRepo = object : ExternalAudioCatalogRepository {
            override suspend fun loadCached() = ExternalAudioCatalogResult(emptyList())
            override suspend fun syncFromPanel(forceRefresh: Boolean) = syncFromPanelWithProgress(forceRefresh) {}
            override suspend fun syncFromPanelWithProgress(
                forceRefresh: Boolean,
                onProgress: (ExternalAudioSyncStage) -> Unit,
            ): ExternalAudioCatalogResult {
                m3uSyncCalls.incrementAndGet()
                sonixRepo.fetchAudioSources()
                return ExternalAudioCatalogResult(
                    channels = listOf(sampleM3uChannel("1")),
                    lastSyncedAtMs = 1_764_200_000_000L,
                )
            }
        }
        val addonRepo = FakeAddonRepo(
            preloaded = AddonAudioCatalogOutcome(
                addonInstalled = true,
                addonEnabled = true,
                addonName = "SONIX ADDONS",
                channels = listOf(sampleAddonChannel("1")),
                fromCache = true,
                lastSyncedAtMs = 1_764_000_000_000L,
            ),
            onLoad = {
                addonSyncCalls.incrementAndGet()
                AddonAudioCatalogOutcome(
                    addonInstalled = true,
                    addonEnabled = true,
                    addonName = "SONIX ADDONS",
                    channels = listOf(sampleAddonChannel("1")),
                    lastSyncedAtMs = 1_764_000_000_000L,
                )
            },
        )

        val vmStore = ViewModelStore()
        val vm = buildViewModel(vmStore, m3uRepo, addonRepo, listOf(installedAddon()))
        try {
            addonSyncCalls.set(0)
            m3uSyncCalls.set(0)
            sonixFetchAudioCalls.set(0)

            vm.syncExternalAudioCatalog(forceRefresh = true)
            delay(30)

            assertEquals(1, m3uSyncCalls.get())
            assertEquals(1, sonixFetchAudioCalls.get())
            assertEquals(0, addonSyncCalls.get())
        } finally {
            vmStore.clear()
        }
    }

    @Test
    fun `03 syncAddonAudioCatalog updates addonChannels only and leaves M3U channels untouched`() = runBlocking {
        val initialM3u = listOf(sampleM3uChannel("10", AudioChannelBrand.BEIN_SPORTS), sampleM3uChannel("11", AudioChannelBrand.ALWAN))
        val newAddonList = listOf(sampleAddonChannel("1"), sampleAddonChannel("2"), sampleAddonChannel("3"))

        val m3uRepo = object : ExternalAudioCatalogRepository {
            override fun peekCached() = ExternalAudioCatalogResult(
                channels = initialM3u,
                fromCache = true,
                lastSyncedAtMs = 1_764_050_000_000L,
            )
            override suspend fun loadCached() = peekCached()
            override suspend fun syncFromPanel(forceRefresh: Boolean) = peekCached()
        }
        val addonRepo = FakeAddonRepo(
            preloaded = AddonAudioCatalogOutcome(
                addonInstalled = true,
                addonEnabled = true,
                addonName = "SONIX ADDONS",
                channels = listOf(sampleAddonChannel("1")),
                fromCache = true,
                lastSyncedAtMs = 1_764_010_000_000L,
            ),
            onLoad = {
                AddonAudioCatalogOutcome(
                    addonInstalled = true,
                    addonEnabled = true,
                    addonName = "SONIX ADDONS",
                    channels = newAddonList,
                    lastSyncedAtMs = 1_764_300_000_000L,
                )
            },
        )

        val vmStore = ViewModelStore()
        val vm = buildViewModel(vmStore, m3uRepo, addonRepo, listOf(installedAddon()))
        try {
            vm.syncAddonAudioCatalog(forceRefresh = true)
            delay(30)

            val ext = vm.state.value.externalAudio
            assertEquals(newAddonList.map { it.id }, ext.addonChannels.map { it.id })
            assertEquals(initialM3u.map { it.id }, ext.channels.map { it.id })
            assertEquals(ExternalAudioSyncStage.SUCCEEDED, ext.addonSyncStage)
            assertEquals(ExternalAudioSyncStage.IDLE, ext.syncStage)
            assertEquals(1_764_050_000_000L, ext.lastSyncedAtMs)
            assertEquals(1_764_300_000_000L, ext.addonLastSyncedAtMs)
        } finally {
            vmStore.clear()
        }
    }

    @Test
    fun `04 syncExternalAudioCatalog updates M3U channels only and leaves addonChannels untouched when addons enabled`() = runBlocking {
        val initialAddon = listOf(sampleAddonChannel("1"), sampleAddonChannel("2"))
        val refreshedM3u = listOf(
            sampleM3uChannel("20", AudioChannelBrand.BEIN_SPORTS),
            sampleM3uChannel("21", AudioChannelBrand.ALWAN),
        )

        val m3uRepo = object : ExternalAudioCatalogRepository {
            override suspend fun loadCached() = ExternalAudioCatalogResult(emptyList())
            override suspend fun syncFromPanel(forceRefresh: Boolean) = syncFromPanelWithProgress(forceRefresh) {}
            override suspend fun syncFromPanelWithProgress(
                forceRefresh: Boolean,
                onProgress: (ExternalAudioSyncStage) -> Unit,
            ): ExternalAudioCatalogResult {
                onProgress(ExternalAudioSyncStage.DOWNLOADING_PLAYLIST)
                onProgress(ExternalAudioSyncStage.PARSING_CHANNELS)
                return ExternalAudioCatalogResult(
                    channels = refreshedM3u,
                    lastSyncedAtMs = 1_764_400_000_000L,
                )
            }
        }
        val forbidAddonSyncDuringM3u = AtomicBoolean(false)
        val addonRepo = FakeAddonRepo(
            preloaded = AddonAudioCatalogOutcome(
                addonInstalled = true,
                addonEnabled = true,
                addonName = "SONIX ADDONS",
                channels = initialAddon,
                fromCache = true,
                lastSyncedAtMs = 1_764_020_000_000L,
            ),
            onLoad = {
                if (forbidAddonSyncDuringM3u.get()) {
                    error("Addon sync should not run during M3U sync")
                }
                AddonAudioCatalogOutcome(
                    addonInstalled = true,
                    addonEnabled = true,
                    addonName = "SONIX ADDONS",
                    channels = initialAddon,
                    lastSyncedAtMs = 1_764_020_000_000L,
                )
            },
        )

        val vmStore = ViewModelStore()
        val vm = buildViewModel(vmStore, m3uRepo, addonRepo, listOf(installedAddon()))
        try {
            forbidAddonSyncDuringM3u.set(true)
            vm.syncExternalAudioCatalog(forceRefresh = true)
            delay(30)

            val ext = vm.state.value.externalAudio
            assertEquals(refreshedM3u.map { it.id }, ext.channels.map { it.id })
            assertEquals(initialAddon.map { it.id }, ext.addonChannels.map { it.id })
            assertEquals(ExternalAudioSyncStage.SUCCEEDED, ext.syncStage)
        } finally {
            vmStore.clear()
        }
    }

    @Test
    fun `05 M3U HTTP 512 failure sets M3U failed state only and never marks Audio Addons failed`() = runBlocking {
        val m3uUrl = "http://cdn-512.example.test:${server.port}/playlist.m3u"
        server.enqueue(MockResponse().setResponseCode(512).setBody("Server Origin Error 512"))

        val fakeSonixRepo = FakeSonixControlRepository().apply {
            audioSourcesHandler = {
                Result.success(SonixAudioSourceConfig(configured = true, m3uUrl = m3uUrl, updatedAt = "v1"))
            }
        }
        val realM3uRepo = DefaultExternalAudioCatalogRepository(
            context = context,
            okHttpClient = OkHttpClient(),
            credentialCrypto = plainCrypto,
            sonixControlRepository = fakeSonixRepo,
            dnsResolver = { arrayOf(InetAddress.getByAddress(byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34))) },
            connectionFactory = { target ->
                URL("http", "127.0.0.1", server.port, target.file).openConnection() as HttpURLConnection
            },
            m3uConnectTimeoutMs = 1_000,
            m3uReadTimeoutMs = 1_000,
            clockMs = { 1_764_500_000_000L },
        )
        val addonRepo = FakeAddonRepo(
            preloaded = AddonAudioCatalogOutcome(
                addonInstalled = true,
                addonEnabled = true,
                addonName = "SONIX ADDONS",
                channels = listOf(sampleAddonChannel("1")),
                fromCache = true,
                lastSyncedAtMs = 1_764_000_000_000L,
            ),
            onLoad = {
                AddonAudioCatalogOutcome(
                    addonInstalled = true,
                    addonEnabled = true,
                    addonName = "SONIX ADDONS",
                    channels = listOf(sampleAddonChannel("1"), sampleAddonChannel("2")),
                    lastSyncedAtMs = 1_764_555_000_000L,
                )
            },
        )

        val vmStore = ViewModelStore()
        val vm = buildViewModel(vmStore, realM3uRepo, addonRepo, listOf(installedAddon()))
        try {
            vm.syncAddonAudioCatalog(forceRefresh = true)
            delay(30)
            vm.syncExternalAudioCatalog(forceRefresh = true)
            delay(30)

            val ext = vm.state.value.externalAudio
            assertEquals(ExternalAudioSyncStage.FAILED, ext.syncStage)
            assertTrue(ext.syncStageMessage.orEmpty().contains("512"))
            assertTrue(ext.catalogError.orEmpty().contains("512"))
            // Audio Addons remains completely succeeded and untouched
            assertEquals(ExternalAudioSyncStage.SUCCEEDED, ext.addonSyncStage)
            assertNull(ext.addonAudioError)
            assertEquals(2, ext.addonChannels.size)
        } finally {
            vmStore.clear()
        }
    }

    @Test
    fun `06 missing M3U URL fails M3U sync only and never fails Audio Addons`() = runBlocking {
        val fakeSonixRepo = FakeSonixControlRepository().apply {
            audioSourcesHandler = {
                Result.success(SonixAudioSourceConfig(configured = false, m3uUrl = null))
            }
        }
        val realM3uRepo = DefaultExternalAudioCatalogRepository(
            context = context,
            okHttpClient = OkHttpClient(),
            credentialCrypto = plainCrypto,
            sonixControlRepository = fakeSonixRepo,
        )
        val addonRepo = FakeAddonRepo(
            onLoad = {
                AddonAudioCatalogOutcome(
                    addonInstalled = true,
                    addonEnabled = true,
                    addonName = "SONIX ADDONS",
                    channels = listOf(sampleAddonChannel("1")),
                    lastSyncedAtMs = 1_764_600_000_000L,
                )
            },
        )

        val vmStore = ViewModelStore()
        val vm = buildViewModel(vmStore, realM3uRepo, addonRepo, listOf(installedAddon()))
        try {
            vm.syncExternalAudioCatalog(forceRefresh = true)
            delay(30)

            val ext = vm.state.value.externalAudio
            assertEquals(ExternalAudioSyncStage.FAILED, ext.syncStage)
            assertFalse(ext.catalogError.isNullOrBlank())
            assertEquals(ExternalAudioSyncStage.SUCCEEDED, ext.addonSyncStage)
            assertNull(ext.addonAudioError)
            assertEquals(1, ext.addonChannels.size)
        } finally {
            vmStore.clear()
        }
    }

    @Test
    fun `07 Audio Addons failure sets addon error state only and leaves M3U state clean`() = runBlocking {
        val m3uChannels = listOf(sampleM3uChannel("1"), sampleM3uChannel("2"))
        val m3uRepo = object : ExternalAudioCatalogRepository {
            override suspend fun loadCached() = ExternalAudioCatalogResult(emptyList())
            override suspend fun syncFromPanel(forceRefresh: Boolean) = ExternalAudioCatalogResult(
                channels = m3uChannels,
                lastSyncedAtMs = 1_764_700_000_000L,
            )
            override suspend fun syncFromPanelWithProgress(
                forceRefresh: Boolean,
                onProgress: (ExternalAudioSyncStage) -> Unit,
            ): ExternalAudioCatalogResult {
                onProgress(ExternalAudioSyncStage.DOWNLOADING_PLAYLIST)
                return syncFromPanel(forceRefresh)
            }
        }
        val addonRepo = FakeAddonRepo(
            onLoad = {
                AddonAudioCatalogOutcome(
                    addonInstalled = true,
                    addonEnabled = true,
                    addonName = "SONIX ADDONS",
                    channels = emptyList(),
                    errorMessage = "فشل الاتصال بإضافة Audio Addons (HTTP 503)",
                )
            },
        )

        val vmStore = ViewModelStore()
        val vm = buildViewModel(vmStore, m3uRepo, addonRepo, listOf(installedAddon()))
        try {
            vm.syncExternalAudioCatalog(forceRefresh = true)
            delay(30)
            vm.syncAddonAudioCatalog(forceRefresh = true)
            delay(30)

            val ext = vm.state.value.externalAudio
            assertEquals(ExternalAudioSyncStage.FAILED, ext.addonSyncStage)
            assertTrue(ext.addonAudioError.orEmpty().contains("503"))
            assertTrue(ext.addonSyncStageMessage.orEmpty().contains("503"))

            // M3U stays succeeded and clean
            assertEquals(ExternalAudioSyncStage.SUCCEEDED, ext.syncStage)
            assertNull(ext.catalogError)
            assertEquals(2, ext.channels.size)
            assertEquals(1_764_700_000_000L, ext.lastSyncedAtMs)
        } finally {
            vmStore.clear()
        }
    }

    @Test
    fun `08 syncing one catalog preserves cached list and timestamps of the other catalog without clearing`() = runBlocking {
        val m3uList = listOf(sampleM3uChannel("100", AudioChannelBrand.BEIN_SPORTS))
        val addonList = listOf(sampleAddonChannel("200"))

        val m3uRepo = object : ExternalAudioCatalogRepository {
            override fun peekCached() = ExternalAudioCatalogResult(
                channels = m3uList,
                fromCache = true,
                lastSyncedAtMs = 1_764_111_000_000L,
            )
            override suspend fun loadCached() = peekCached()
            override suspend fun syncFromPanel(forceRefresh: Boolean) = ExternalAudioCatalogResult(
                channels = m3uList + sampleM3uChannel("101", AudioChannelBrand.ALWAN),
                lastSyncedAtMs = 1_764_222_000_000L,
            )
        }
        val addonRepo = FakeAddonRepo(
            preloaded = AddonAudioCatalogOutcome(
                addonInstalled = true,
                addonEnabled = true,
                addonName = "SONIX ADDONS",
                channels = addonList,
                fromCache = true,
                lastSyncedAtMs = 1_764_333_000_000L,
            ),
            onLoad = {
                AddonAudioCatalogOutcome(
                    addonInstalled = true,
                    addonEnabled = true,
                    addonName = "SONIX ADDONS",
                    channels = addonList + sampleAddonChannel("201"),
                    lastSyncedAtMs = 1_764_444_000_000L,
                )
            },
        )

        val vmStore = ViewModelStore()
        val vm = buildViewModel(vmStore, m3uRepo, addonRepo, listOf(installedAddon()))
        try {
            // Sync M3U -> Addons cache must not be wiped or cleared
            val baselineSyncedAt = vm.state.value.externalAudio.addonLastSyncedAtMs
            vm.syncExternalAudioCatalog(forceRefresh = true)
            delay(30)
            assertEquals(0, addonRepo.clearCacheCount.get())
            assertTrue(vm.state.value.externalAudio.addonChannels.isNotEmpty())
            assertEquals(baselineSyncedAt, vm.state.value.externalAudio.addonLastSyncedAtMs)

            // Sync Addons -> M3U list & timestamp remain intact
            vm.syncAddonAudioCatalog(forceRefresh = true)
            delay(30)
            assertEquals(2, vm.state.value.externalAudio.channels.size)
            assertEquals(1_764_222_000_000L, vm.state.value.externalAudio.lastSyncedAtMs)
            assertEquals(2, vm.state.value.externalAudio.addonChannels.size)
            assertEquals(1_764_444_000_000L, vm.state.value.externalAudio.addonLastSyncedAtMs)
        } finally {
            vmStore.clear()
        }
    }

    @Test
    fun `09 rapid duplicate calls per operation are ignored while opposite operation runs concurrently`() = runBlocking {
        val addonGate = CompletableDeferred<AddonAudioCatalogOutcome>()
        val m3uGate = CompletableDeferred<ExternalAudioCatalogResult>()
        val gateEnabled = AtomicBoolean(false)
        val addonCalls = AtomicInteger(0)
        val m3uCalls = AtomicInteger(0)

        val m3uRepo = object : ExternalAudioCatalogRepository {
            override suspend fun loadCached() = ExternalAudioCatalogResult(emptyList())
            override suspend fun syncFromPanel(forceRefresh: Boolean) = syncFromPanelWithProgress(forceRefresh) {}
            override suspend fun syncFromPanelWithProgress(
                forceRefresh: Boolean,
                onProgress: (ExternalAudioSyncStage) -> Unit,
            ): ExternalAudioCatalogResult {
                m3uCalls.incrementAndGet()
                return m3uGate.await()
            }
        }
        val addonRepo = FakeAddonRepo(
            preloaded = AddonAudioCatalogOutcome(
                addonInstalled = true,
                addonEnabled = true,
                addonName = "SONIX ADDONS",
                channels = listOf(sampleAddonChannel("1")),
                fromCache = true,
                lastSyncedAtMs = 1_764_000_000_000L,
            ),
            onLoad = {
                if (!gateEnabled.get()) {
                    AddonAudioCatalogOutcome(
                        addonInstalled = true,
                        addonEnabled = true,
                        addonName = "SONIX ADDONS",
                        channels = listOf(sampleAddonChannel("1")),
                        lastSyncedAtMs = 1_764_000_000_000L,
                    )
                } else {
                    addonCalls.incrementAndGet()
                    addonGate.await()
                }
            },
        )

        val vmStore = ViewModelStore()
        val vm = buildViewModel(vmStore, m3uRepo, addonRepo, listOf(installedAddon()))
        try {
            addonCalls.set(0)
            m3uCalls.set(0)
            gateEnabled.set(true)

            // Trigger Audio Addons sync twice rapidly -> only 1 runs
            vm.syncAddonAudioCatalog(forceRefresh = true)
            vm.syncAddonAudioCatalog(forceRefresh = true)
            assertEquals(1, addonCalls.get())
            assertTrue(vm.state.value.externalAudio.isLoadingAddonCatalog)
            assertFalse(vm.state.value.externalAudio.isLoadingCatalog)

            // While Audio Addons is still running, M3U can start independently (and blocks its own rapid duplicate tap)
            vm.syncExternalAudioCatalog(forceRefresh = true)
            vm.syncExternalAudioCatalog(forceRefresh = true)
            assertEquals(1, m3uCalls.get())
            assertTrue(vm.state.value.externalAudio.isLoadingAddonCatalog)
            assertTrue(vm.state.value.externalAudio.isLoadingCatalog)

            // Complete M3U first -> Audio Addons remains loading
            m3uGate.complete(ExternalAudioCatalogResult(channels = listOf(sampleM3uChannel("9")), lastSyncedAtMs = 1_764_800_000_000L))
            delay(30)
            assertFalse(vm.state.value.externalAudio.isLoadingCatalog)
            assertTrue(vm.state.value.externalAudio.isLoadingAddonCatalog)
            assertEquals(ExternalAudioSyncStage.SUCCEEDED, vm.state.value.externalAudio.syncStage)

            // Complete Audio Addons
            addonGate.complete(
                AddonAudioCatalogOutcome(
                    addonInstalled = true,
                    addonEnabled = true,
                    addonName = "SONIX ADDONS",
                    channels = listOf(sampleAddonChannel("9")),
                    lastSyncedAtMs = 1_764_900_000_000L,
                ),
            )
            delay(30)
            assertFalse(vm.state.value.externalAudio.isLoadingAddonCatalog)
            assertEquals(ExternalAudioSyncStage.SUCCEEDED, vm.state.value.externalAudio.addonSyncStage)
        } finally {
            addonGate.cancel()
            m3uGate.cancel()
            vmStore.clear()
        }
    }

    @Test
    fun `10 openExternalAudioSheet on Audio Addons tab with addon enabled and tab switching never triggers M3U sync`() = runBlocking {
        val m3uCalls = AtomicInteger(0)
        val addonCalls = AtomicInteger(0)

        val m3uRepo = object : ExternalAudioCatalogRepository {
            override suspend fun loadCached() = ExternalAudioCatalogResult(emptyList())
            override suspend fun syncFromPanel(forceRefresh: Boolean) = syncFromPanelWithProgress(forceRefresh) {}
            override suspend fun syncFromPanelWithProgress(
                forceRefresh: Boolean,
                onProgress: (ExternalAudioSyncStage) -> Unit,
            ): ExternalAudioCatalogResult {
                m3uCalls.incrementAndGet()
                return ExternalAudioCatalogResult(channels = listOf(sampleM3uChannel("1")))
            }
        }
        val addonRepo = FakeAddonRepo(
            preloaded = AddonAudioCatalogOutcome(
                addonInstalled = true,
                addonEnabled = true,
                addonName = "SONIX ADDONS",
                channels = listOf(sampleAddonChannel("1")),
                fromCache = true,
                lastSyncedAtMs = 1_764_000_000_000L,
            ),
            onLoad = {
                addonCalls.incrementAndGet()
                AddonAudioCatalogOutcome(
                    addonInstalled = true,
                    addonEnabled = true,
                    addonName = "SONIX ADDONS",
                    channels = listOf(sampleAddonChannel("1")),
                    lastSyncedAtMs = 1_764_000_000_000L,
                )
            },
        )

        val vmStore = ViewModelStore()
        val vm = buildViewModel(vmStore, m3uRepo, addonRepo, listOf(installedAddon()))
        try {
            addonCalls.set(0)
            m3uCalls.set(0)

            vm.openExternalAudioSheet()
            delay(30)
            assertEquals(0, m3uCalls.get())

            // Switching tabs never launches coupled syncs
            vm.setExternalAudioBrandFilter(AudioBrandFilter.BEIN_SPORTS)
            vm.setExternalAudioBrandFilter(AudioBrandFilter.ALWAN)
            vm.setExternalAudioBrandFilter(AudioBrandFilter.AUDIO_ADDONS)
            delay(30)
            assertEquals(0, m3uCalls.get())
            assertEquals(0, addonCalls.get())
        } finally {
            vmStore.clear()
        }
    }

    private class FakeAddonRepo(
        private val preloaded: AddonAudioCatalogOutcome? = null,
        private val onLoad: suspend (Boolean) -> AddonAudioCatalogOutcome,
    ) : AddonAudioCatalogRepository {
        val clearCacheCount = AtomicInteger(0)

        override fun findCandidateAddon(addons: List<StremioAddon>): StremioAddon? =
            addons.firstOrNull { it.id == "org.stremio.vavoo.clean" || it.name.contains("SONIX", ignoreCase = true) }

        override fun peekCached(manifestUrl: String): AddonAudioCatalogOutcome? = preloaded

        override suspend fun preloadCached(): AddonAudioCatalogOutcome? = preloaded

        override suspend fun loadCatalog(forceRefresh: Boolean): AddonAudioCatalogOutcome = onLoad(forceRefresh)

        override suspend fun resolveStreamForChannel(
            channel: ExternalAudioChannel,
            forceRefresh: Boolean,
        ): Result<ExternalAudioChannel> = Result.success(channel)

        override fun clearCache() {
            clearCacheCount.incrementAndGet()
        }
    }

    private fun buildViewModel(
        vmStore: ViewModelStore,
        m3uRepo: ExternalAudioCatalogRepository,
        addonRepo: AddonAudioCatalogRepository,
        initialAddons: List<StremioAddon>,
    ): PlayerViewModel {
        val channelRepo = object : AddonTestChannelRepository() {
            override fun getAllChannels(): Flow<List<Channel>> = flowOf(emptyList())
        }
        val prefsRepo = UserPreferencesDataStore(context)
        val addonPrefsRepo = InMemoryAddonPreferencesRepository(initialAddons = initialAddons)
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
                override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
                    return PlayerViewModel(
                        channelRepository = channelRepo,
                        userPreferencesRepository = prefsRepo,
                        addonPreferencesRepository = addonPrefsRepo,
                        stremioAddonClient = addonClient,
                        subscriptionRepository = subRepo,
                        externalAudioCatalogRepository = m3uRepo,
                        addonAudioCatalogRepository = addonRepo,
                        externalAudioController = fakeAudioCtrl,
                        context = context,
                    ) as T
                }
            },
        )[PlayerViewModel::class.java]
    }
}
