package com.liquidtv.app

import android.content.Context
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.liquidtv.app.data.audio.AudioSourceClassifier
import com.liquidtv.app.data.audio.DefaultAddonAudioCatalogRepository
import com.liquidtv.app.data.audio.ExternalAudioCatalogRepository
import com.liquidtv.app.data.audio.NoOpAddonStreamProbe
import com.liquidtv.app.data.datastore.AddonPreferencesDataStore
import com.liquidtv.app.data.datastore.UserPreferencesDataStore
import com.liquidtv.app.data.remote.AddonEndpoints
import com.liquidtv.app.data.remote.StremioAddonClient
import com.liquidtv.app.data.security.CredentialCrypto
import com.liquidtv.app.data.sonix.HttpSonixControlApi
import com.liquidtv.app.data.sonix.SonixControlRepositoryImpl
import com.liquidtv.app.data.sonix.SonixDeviceIdentityStore
import com.liquidtv.app.domain.model.AudioBrandFilter
import com.liquidtv.app.domain.model.AudioChannelBrand
import com.liquidtv.app.domain.model.DefaultAddonsRegistry
import com.liquidtv.app.domain.model.ExternalAudioCatalogResult
import com.liquidtv.app.domain.model.ExternalAudioChannel
import com.liquidtv.app.domain.model.ExternalAudioSourceType
import com.liquidtv.app.domain.model.ExternalAudioStatus
import com.liquidtv.app.domain.model.SonixAddonControlState
import com.liquidtv.app.domain.model.StremioAddon
import com.liquidtv.app.player.ExternalAudioController
import com.liquidtv.app.player.ExternalAudioEngineState
import com.liquidtv.app.player.PlayerViewModel
import com.liquidtv.app.ui.screens.addons.AddonsViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w1280dp-h720dp-xhdpi")
class SonixAddonsCentralControlTest {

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
            "robolectric-sonix-addons-central-id",
        )
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
        Dispatchers.resetMain()
    }

    private fun buildSyncPayload(
        revision: Long,
        manifestUrl: String?,
        isEnabled: Boolean,
        isCleared: Boolean,
        channelOrder: List<String> = emptyList(),
        m3uUrl: String = "https://legacy-m3u.example/playlist.m3u",
    ): String {
        val urlJson = if (manifestUrl == null) "null" else "\"$manifestUrl\""
        val orderJson = channelOrder.joinToString(",") { "\"$it\"" }
        return """
            {
              "ok": true,
              "status": "active",
              "device_id": "dev-addon-1",
              "device_uid": "uid-addon-1",
              "device_code": "SNX100200",
              "device_status": "active",
              "access_status": "active",
              "access_allowed": true,
              "device_token": "stx_tok_addons_test",
              "servers": [],
              "messages": [],
              "settings": {"trial_duration_days":30,"maintenance_mode":false},
              "audio_source": {"configured":true,"m3u_url":"$m3uUrl","updated_at":"2026-12-15T00:00:00Z"},
              "sonix_addons": {
                "manifest_url": $urlJson,
                "is_enabled": $isEnabled,
                "is_cleared": $isCleared,
                "channel_order": [$orderJson],
                "revision": $revision,
                "updated_at": "2026-12-15T00:00:00Z"
              }
            }
        """.trimIndent()
    }

    @Test
    fun `Central sync controls URL changes, monotonic revision rejection, disable, clear without default fallback, and re-enable across restarts`() = runBlocking {
        val baseUrl = server.url("/").toString().trimEnd('/')
        val v1ManifestUrl = "$baseUrl/addon-v1/manifest.json"
        val v2ManifestUrl = "$baseUrl/addon-v2/manifest.json"

        var syncResponseBody = buildSyncPayload(
            revision = 2L,
            manifestUrl = v1ManifestUrl,
            isEnabled = true,
            isCleared = false,
            channelOrder = listOf("ALWAN 1 HD", "beIN SPORTS 1 HD"),
        )
        val v1CatalogHits = AtomicInteger(0)
        val v2CatalogHits = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when (path) {
                    "/functions/v1/sonix-device-api" -> MockResponse().setResponseCode(200).setBody(syncResponseBody)
                    "/addon-v1/manifest.json" -> MockResponse().setResponseCode(200).setBody(
                        """{"id":"org.stremio.vavoo.clean","name":"SONIX ADDONS","version":"5.1.0","resources":["catalog","meta","stream"],"types":["tv"],"catalogs":[{"type":"tv","id":"vavoo_tv_ar","name":"Arabia"}]}""",
                    )
                    "/addon-v1/catalog/tv/vavoo_tv_ar.json" -> {
                        v1CatalogHits.incrementAndGet()
                        MockResponse().setResponseCode(200).setBody(
                            """{"metas":[{"id":"vav_bein1","type":"tv","name":"beIN SPORTS 1 HD","genres":["Sport"]},{"id":"vav_alwan1","type":"tv","name":"ALWAN 1 HD","genres":["Sport"]}]}""",
                        )
                    }
                    "/addon-v1/stream/tv/vav_bein1.json" -> MockResponse().setResponseCode(200).setBody(
                        """{"streams":[{"name":"Vavoo","title":"[🏠] (Clean)","url":"$baseUrl/addon-one/sunshine/hls/index.m3u8"}]}""",
                    )
                    "/addon-v2/manifest.json" -> MockResponse().setResponseCode(200).setBody(
                        """{"id":"org.stremio.vavoo.clean","name":"SONIX ADDONS","version":"5.1.0","resources":["catalog","meta","stream"],"types":["tv"],"catalogs":[{"type":"tv","id":"vavoo_tv_ar","name":"Arabia"}]}""",
                    )
                    "/addon-v2/catalog/tv/vavoo_tv_ar.json" -> {
                        v2CatalogHits.incrementAndGet()
                        MockResponse().setResponseCode(200).setBody(
                            """{"metas":[{"id":"vav2_bein2","type":"tv","name":"beIN SPORTS 2 HD","genres":["Sport"]},{"id":"vav2_alwan2","type":"tv","name":"ALWAN 2 HD","genres":["Sport"]},{"id":"vav2_bein1","type":"tv","name":"beIN SPORTS 1 HD","genres":["Sport"]}]}""",
                        )
                    }
                    "/addon-v2/stream/tv/vav2_bein1.json" -> MockResponse().setResponseCode(200).setBody(
                        """{"streams":[{"name":"Vavoo","title":"[🏠] (Clean)","url":"$baseUrl/addon-two/sunshine/hls/index.m3u8"}]}""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val dataStore = AddonPreferencesDataStore(context)
        val identityStore = SonixDeviceIdentityStore(context, plainCrypto)
        val api = HttpSonixControlApi(OkHttpClient(), "$baseUrl/", "sb_test_key")
        val controlRepo = SonixControlRepositoryImpl(context, api, identityStore, dataStore)
        val client = StremioAddonClient(OkHttpClient(), context)
        val audioRepo = DefaultAddonAudioCatalogRepository(dataStore, client, NoOpAddonStreamProbe)

        // 1. Initial sync sets v1 URL & order
        assertTrue(controlRepo.syncNow(force = true).isSuccess)
        val afterV1 = dataStore.getInstalledAddonsOnce()
        val sonixV1 = afterV1.first { it.id == DefaultAddonsRegistry.SONIX_ADDONS_ID }
        assertEquals(v1ManifestUrl, sonixV1.url)
        assertTrue(sonixV1.enabled)
        // Cinemeta & OpenSubtitles defaults stay intact
        assertEquals(4, afterV1.size)
        assertTrue(afterV1.any { it.id == DefaultAddonsRegistry.CINEMETA_ID && it.enabled })

        val catalogV1 = audioRepo.loadCatalog(forceRefresh = true)
        assertTrue(catalogV1.addonInstalled)
        assertTrue(catalogV1.addonEnabled)
        assertEquals(listOf("ALWAN 1 HD", "beIN SPORTS 1 HD"), catalogV1.channels.map { it.name })
        assertEquals(listOf(AudioChannelBrand.ALWAN, AudioChannelBrand.BEIN_SPORTS), catalogV1.channels.map { it.brand })
        assertEquals(1, v1CatalogHits.get())

        // Legacy M3U source stays preserved alongside SONIX ADDONS sync
        assertEquals("https://legacy-m3u.example/playlist.m3u", controlRepo.state.value.audioSource.m3uUrl)

        // 2. Stale/older revision (revision = 1 < current 2) MUST be ignored
        syncResponseBody = buildSyncPayload(
            revision = 1L,
            manifestUrl = "https://stale.example/manifest.json",
            isEnabled = false,
            isCleared = true,
        )
        assertTrue(controlRepo.syncNow(force = true).isSuccess)
        assertEquals(2L, dataStore.getSonixAddonControlStateOnce().revision)
        assertEquals(v1ManifestUrl, dataStore.getInstalledAddonsOnce().first { it.id == DefaultAddonsRegistry.SONIX_ADDONS_ID }.url)

        // 3. Central URL change (revision = 3) replaces old URL without reinstall and resolves stream from new URL
        syncResponseBody = buildSyncPayload(
            revision = 3L,
            manifestUrl = v2ManifestUrl,
            isEnabled = true,
            isCleared = false,
            channelOrder = listOf("ALWAN 2 HD", "beIN SPORTS 1 HD"),
        )
        assertTrue(controlRepo.syncNow(force = true).isSuccess)
        val sonixV2 = dataStore.getInstalledAddonsOnce().first { it.id == DefaultAddonsRegistry.SONIX_ADDONS_ID }
        assertEquals(v2ManifestUrl, sonixV2.url)
        assertTrue(sonixV2.catalogs.isEmpty()) // cleared on URL change so fresh manifest descriptors load

        val catalogV2 = audioRepo.loadCatalog(forceRefresh = false) // cache must invalidate on URL change automatically
        assertEquals(1, v2CatalogHits.get())
        assertEquals(
            listOf("ALWAN 2 HD", "beIN SPORTS 1 HD", "beIN SPORTS 2 HD"),
            catalogV2.channels.map { it.name },
        )
        val resolvedV2 = audioRepo.resolveStreamForChannel(
            catalogV2.channels.first { it.addonItemId == "vav2_bein1" },
        ).getOrThrow()
        assertEquals("$baseUrl/addon-two/sunshine/hls/index.m3u8", resolvedV2.streamUrl)

        // 4. Disable centrally (revision = 4) -> stops using addon & cannot be re-enabled locally
        syncResponseBody = buildSyncPayload(
            revision = 4L,
            manifestUrl = v2ManifestUrl,
            isEnabled = false,
            isCleared = false,
        )
        assertTrue(controlRepo.syncNow(force = true).isSuccess)
        assertFalse(dataStore.getInstalledAddonsOnce().first { it.id == DefaultAddonsRegistry.SONIX_ADDONS_ID }.enabled)
        // Local override attempt must be blocked
        dataStore.setAddonEnabled(DefaultAddonsRegistry.SONIX_ADDONS_ID, true)
        assertFalse(dataStore.getInstalledAddonsOnce().first { it.id == DefaultAddonsRegistry.SONIX_ADDONS_ID }.enabled)
        val disabledCatalog = audioRepo.loadCatalog(forceRefresh = false)
        assertFalse(disabledCatalog.addonEnabled)
        assertTrue(disabledCatalog.channels.isEmpty())

        // 5. Clear & disable centrally (revision = 5) -> NO fallback to default baby-beamup URL!
        syncResponseBody = buildSyncPayload(
            revision = 5L,
            manifestUrl = null,
            isEnabled = false,
            isCleared = true,
        )
        assertTrue(controlRepo.syncNow(force = true).isSuccess)
        val clearedState = dataStore.getSonixAddonControlStateOnce()
        assertTrue(clearedState.isCleared)
        assertFalse(clearedState.isEnabled)
        assertEquals("", clearedState.manifestUrl)

        val addonsAfterClear = dataStore.getInstalledAddonsOnce()
        val clearedEntry = addonsAfterClear.first { it.id == DefaultAddonsRegistry.SONIX_ADDONS_ID }
        assertEquals("", clearedEntry.url)
        assertFalse(clearedEntry.enabled)
        assertNull(audioRepo.findCandidateAddon(addonsAfterClear))

        // Even with another TV addon present, SONIX ADDONS cleared state removes active audio addon source cleanly
        val addonsWithAnotherTv = addonsAfterClear + StremioAddon(
            id = "org.other.tv",
            name = "Other TV",
            url = "$baseUrl/other/manifest.json",
            types = listOf("tv"),
            resources = listOf("catalog", "stream"),
        )
        assertNull(audioRepo.findCandidateAddon(addonsWithAnotherTv))

        // Simulating app restart / DataStore reload keeps cleared state & NEVER restores default URL
        val reloadedDataStore = AddonPreferencesDataStore(context)
        val reloadedEntry = reloadedDataStore.getInstalledAddonsOnce().first { it.id == DefaultAddonsRegistry.SONIX_ADDONS_ID }
        assertEquals("", reloadedEntry.url)
        assertFalse(reloadedEntry.enabled)

        val clearedCatalogOutcome = audioRepo.loadCatalog(forceRefresh = false)
        assertFalse(clearedCatalogOutcome.addonInstalled)
        assertFalse(clearedCatalogOutcome.addonEnabled)
        assertTrue(clearedCatalogOutcome.channels.isEmpty())
        assertEquals(DefaultAddonAudioCatalogRepository.CLEARED_ADDON_MESSAGE_AR, clearedCatalogOutcome.errorMessage)

        // 6. Putting a new URL & re-enabling (revision = 6) restores active usage
        syncResponseBody = buildSyncPayload(
            revision = 6L,
            manifestUrl = v1ManifestUrl,
            isEnabled = true,
            isCleared = false,
            channelOrder = listOf("beIN SPORTS 1 HD", "ALWAN 1 HD"),
        )
        assertTrue(controlRepo.syncNow(force = true).isSuccess)
        val restoredAddon = dataStore.getInstalledAddonsOnce().first { it.id == DefaultAddonsRegistry.SONIX_ADDONS_ID }
        assertEquals(v1ManifestUrl, restoredAddon.url)
        assertTrue(restoredAddon.enabled)

        val restoredCatalog = audioRepo.loadCatalog(forceRefresh = true)
        assertTrue(restoredCatalog.addonInstalled)
        assertTrue(restoredCatalog.addonEnabled)
        assertEquals(listOf("beIN SPORTS 1 HD", "ALWAN 1 HD"), restoredCatalog.channels.map { it.name })
    }

    @Test
    fun `AudioSourceClassifier extracts ALWAN and beIN SPORTS while excluding VOD and preserves M3U ordering`() {
        assertTrue(AudioSourceClassifier.isAddonBeinSportsChannel("beIN SPORTS 1 HD", listOf("Sport")))
        assertTrue(AudioSourceClassifier.isAddonAlwanChannel("ALWAN 1 HD", listOf("Sport")))
        assertTrue(AudioSourceClassifier.isAddonAlwanChannel("ألوان 2", emptyList()))
        assertFalse(AudioSourceClassifier.isAddonAlwanChannel("مسلسل ألوان الحلقة 1", listOf("Series")))
        assertFalse(AudioSourceClassifier.isAddonAlwanChannel("Alwan Movies", listOf("Movies")))
        assertFalse(AudioSourceClassifier.isAddonBeinSportsChannel("beIN MOVIES 1", listOf("Movies")))
        assertNull(AudioSourceClassifier.classifyAddonAudioBrand("MBC 1 HD", listOf("Entertainment")))

        val m3uBein = ExternalAudioChannel(
            id = "m3u:bein1",
            name = "beIN SPORTS 1 (M3U)",
            number = "10",
            streamUrl = "http://m3u.example/bein1.ts",
            brand = AudioChannelBrand.BEIN_SPORTS,
            categoryName = "beIN M3U",
            sourceType = ExternalAudioSourceType.M3U,
        )
        val m3uAlwan = ExternalAudioChannel(
            id = "m3u:alwan1",
            name = "ALWAN 1 (M3U)",
            number = "11",
            streamUrl = "http://m3u.example/alwan1.ts",
            brand = AudioChannelBrand.ALWAN,
            categoryName = "ALWAN M3U",
            sourceType = ExternalAudioSourceType.M3U,
        )
        val addonBein1 = ExternalAudioChannel(
            id = "addon:org.stremio.vavoo.clean:id_b1",
            name = "beIN SPORTS 1 HD",
            number = "1",
            streamUrl = "",
            brand = AudioChannelBrand.BEIN_SPORTS,
            categoryName = "Audio Addons • Arabia",
            sourceType = ExternalAudioSourceType.ADDON,
            addonId = DefaultAddonsRegistry.SONIX_ADDONS_ID,
            addonItemId = "id_b1",
        )
        val addonBein2 = ExternalAudioChannel(
            id = "addon:org.stremio.vavoo.clean:id_b2",
            name = "beIN SPORTS 2 HD",
            number = "2",
            streamUrl = "",
            brand = AudioChannelBrand.BEIN_SPORTS,
            categoryName = "Audio Addons • Arabia",
            sourceType = ExternalAudioSourceType.ADDON,
            addonId = DefaultAddonsRegistry.SONIX_ADDONS_ID,
            addonItemId = "id_b2",
        )
        val addonAlwan1 = ExternalAudioChannel(
            id = "addon:org.stremio.vavoo.clean:id_a1",
            name = "ALWAN 1 HD",
            number = "3",
            streamUrl = "",
            brand = AudioChannelBrand.ALWAN,
            categoryName = "Audio Addons • Arabia",
            sourceType = ExternalAudioSourceType.ADDON,
            addonId = DefaultAddonsRegistry.SONIX_ADDONS_ID,
            addonItemId = "id_a1",
        )

        val ordered = AudioSourceClassifier.applyAddonChannelOrder(
            channels = listOf(m3uBein, addonBein1, addonBein2, addonAlwan1, m3uAlwan),
            orderedEntries = listOf("ALWAN 1 HD", "beIN SPORTS 2 HD"),
        )
        val m3uOut = ordered.filter { it.sourceType == ExternalAudioSourceType.M3U }
        val addonOut = ordered.filter { it.sourceType == ExternalAudioSourceType.ADDON }

        // Legacy M3U channels stay completely untouched in both identity & numbers
        assertEquals(listOf("m3u:bein1", "m3u:alwan1"), m3uOut.map { it.id })
        assertEquals(listOf("10", "11"), m3uOut.map { it.number })

        // Audio Addons channels follow central order, then remaining sorted addons
        assertEquals(listOf("ALWAN 1 HD", "beIN SPORTS 2 HD", "beIN SPORTS 1 HD"), addonOut.map { it.name })
        assertEquals(listOf("1", "2", "3"), addonOut.map { it.number })

        // Brand tabs isolate M3U vs Audio Addons cleanly
        assertEquals(listOf("m3u:bein1"), AudioSourceClassifier.filterChannels(ordered, AudioBrandFilter.BEIN_SPORTS, "").map { it.id })
        assertEquals(listOf("m3u:alwan1"), AudioSourceClassifier.filterChannels(ordered, AudioBrandFilter.ALWAN, "").map { it.id })
        assertEquals(listOf("ALWAN 1 HD", "beIN SPORTS 2 HD", "beIN SPORTS 1 HD"), AudioSourceClassifier.filterChannels(ordered, AudioBrandFilter.AUDIO_ADDONS, "").map { it.name })
    }

    @Test
    fun `AddonsViewModel locks local toggle and manual URL override when SONIX ADDONS is centrally managed`() = runBlocking {
        val baseUrl = server.url("/").toString().trimEnd('/')
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/official.json" -> MockResponse().setResponseCode(200).setBody("[]")
                "/community.json" -> MockResponse().setResponseCode(200).setBody("[]")
                "/override/manifest.json" -> MockResponse().setResponseCode(200).setBody(
                    """{"id":"org.stremio.vavoo.clean","name":"SONIX ADDONS","version":"5.1.0","resources":["catalog","stream"],"types":["tv"]}""",
                )
                else -> MockResponse().setResponseCode(404)
            }
        }

        val repo = InMemoryAddonPreferencesRepository(
            initialControlState = SonixAddonControlState(
                manifestUrl = "$baseUrl/central/manifest.json",
                isEnabled = true,
                isCleared = false,
                revision = 10L,
            ),
        )
        val client = StremioAddonClient(OkHttpClient(), context).apply {
            endpoints = AddonEndpoints(
                officialCatalogUrl = "$baseUrl/official.json",
                communityCatalogPrimaryUrl = "$baseUrl/community.json",
                communityCatalogFallbackUrl = "$baseUrl/community.json",
                cinemetaBaseUrl = baseUrl,
            )
        }
        val vm = AddonsViewModel(repo, client)
        val sonix = repo.getInstalledAddonsOnce().first { it.id == DefaultAddonsRegistry.SONIX_ADDONS_ID }

        assertTrue(vm.uiState.value.isCentrallyManaged(sonix))
        vm.toggleAddonEnabled(sonix)
        assertTrue(repo.getInstalledAddonsOnce().first { it.id == DefaultAddonsRegistry.SONIX_ADDONS_ID }.enabled)
        assertTrue(vm.uiState.value.statusMessage.orEmpty().contains("مركزياً"))

        vm.onManifestUrlChanged("$baseUrl/override/manifest.json")
        vm.installManualManifestUrl()
        val deadline = System.currentTimeMillis() + 2_000L
        while (vm.uiState.value.errorMessage == null && System.currentTimeMillis() < deadline) {
            delay(20L)
        }
        assertEquals(
            "$baseUrl/central/manifest.json",
            repo.getInstalledAddonsOnce().first { it.id == DefaultAddonsRegistry.SONIX_ADDONS_ID }.url,
        )
        assertTrue(vm.uiState.value.errorMessage.orEmpty().contains("مركزياً"))
    }

    @Test
    fun `PlayerViewModel detaches active addon playback when centrally cleared or disabled and reorders channels immediately on control update`() = runBlocking {
        val baseUrl = server.url("/").toString().trimEnd('/')
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/central/manifest.json" -> MockResponse().setResponseCode(200).setBody(
                    """{"id":"org.stremio.vavoo.clean","name":"SONIX ADDONS","version":"5.1.0","resources":["catalog","meta","stream"],"types":["tv"],"catalogs":[{"type":"tv","id":"vavoo_tv_ar","name":"Arabia"}]}""",
                )
                "/central/catalog/tv/vavoo_tv_ar.json" -> MockResponse().setResponseCode(200).setBody(
                    """{"metas":[{"id":"id_b1","type":"tv","name":"beIN SPORTS 1 HD","genres":["Sport"]},{"id":"id_a1","type":"tv","name":"ALWAN 1 HD","genres":["Sport"]}]}""",
                )
                "/central/stream/tv/id_b1.json" -> MockResponse().setResponseCode(200).setBody(
                    """{"streams":[{"name":"Vavoo","title":"[🏠] (Clean)","url":"$baseUrl/sunshine/hls/index.m3u8"}]}""",
                )
                else -> MockResponse().setResponseCode(404)
            }
        }

        val addonRepo = InMemoryAddonPreferencesRepository(
            initialControlState = SonixAddonControlState(
                manifestUrl = "$baseUrl/central/manifest.json",
                isEnabled = true,
                isCleared = false,
                channelOrder = listOf("beIN SPORTS 1 HD", "ALWAN 1 HD"),
                revision = 1L,
            ),
        )
        val detachCount = AtomicInteger(0)
        val engineState = MutableStateFlow(ExternalAudioEngineState())
        val fakeAudioCtrl = object : ExternalAudioController {
            override val engineState = engineState.asStateFlow()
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
                engineState.value = ExternalAudioEngineState(
                    channelId = channel.id,
                    status = ExternalAudioStatus.ACTIVE,
                    isPcmVerified = true,
                )
            }
            override fun pause() {}
            override fun resume() {}
            override fun setVolumePercent(percent: Int) {}
            override fun setLoudnessBoostEnabled(enabled: Boolean) {}
            override fun applySyncOffset(offsetMs: Long, videoPositionMs: Long, isVideoLive: Boolean) {}
            override fun syncWithVideoPosition(videoPositionMs: Long, isVideoLive: Boolean, videoLiveOffsetMs: Long, forceSeek: Boolean) {}
            override fun detach() {
                detachCount.incrementAndGet()
                engineState.value = ExternalAudioEngineState(status = ExternalAudioStatus.IDLE)
            }
            override fun release() {}
        }

        val vm = PlayerViewModel(
            channelRepository = AddonTestChannelRepository(),
            userPreferencesRepository = UserPreferencesDataStore(context),
            addonPreferencesRepository = addonRepo,
            stremioAddonClient = StremioAddonClient(OkHttpClient(), context),
            subscriptionRepository = AddonTestSubscriptionRepository(),
            externalAudioCatalogRepository = object : ExternalAudioCatalogRepository {
                override suspend fun loadCached() = ExternalAudioCatalogResult()
                override suspend fun syncFromPanel(forceRefresh: Boolean) = ExternalAudioCatalogResult()
            },
            addonAudioCatalogRepository = DefaultAddonAudioCatalogRepository(
                addonRepo,
                StremioAddonClient(OkHttpClient(), context),
                NoOpAddonStreamProbe,
            ),
            externalAudioController = fakeAudioCtrl,
            context = context,
        )

        val deadline1 = System.currentTimeMillis() + 3_000L
        while (vm.state.value.externalAudio.addonChannels.size < 2 && System.currentTimeMillis() < deadline1) {
            delay(20L)
        }
        assertEquals(listOf("beIN SPORTS 1 HD", "ALWAN 1 HD"), vm.state.value.externalAudio.addonChannels.map { it.name })

        // Select an addon channel so it becomes active
        vm.selectExternalAudioChannel(vm.state.value.externalAudio.addonChannels.first())
        val deadline2 = System.currentTimeMillis() + 3_000L
        while (!vm.state.value.externalAudio.isAttached && System.currentTimeMillis() < deadline2) {
            delay(20L)
        }
        assertTrue(vm.state.value.externalAudio.isAttached)

        // Central channel_order change reorders live channels
        addonRepo.applySonixAddonControl(
            SonixAddonControlState(
                manifestUrl = "$baseUrl/central/manifest.json",
                isEnabled = true,
                isCleared = false,
                channelOrder = listOf("ALWAN 1 HD", "beIN SPORTS 1 HD"),
                revision = 2L,
            ),
        )
        val deadline3 = System.currentTimeMillis() + 3_000L
        while (vm.state.value.externalAudio.addonChannels.firstOrNull()?.name != "ALWAN 1 HD" &&
            System.currentTimeMillis() < deadline3
        ) {
            delay(20L)
        }
        assertEquals(listOf("ALWAN 1 HD", "beIN SPORTS 1 HD"), vm.state.value.externalAudio.addonChannels.map { it.name })

        // Central clear stops active addon audio playback & clears list
        addonRepo.applySonixAddonControl(
            SonixAddonControlState(
                manifestUrl = "",
                isEnabled = false,
                isCleared = true,
                channelOrder = emptyList(),
                revision = 3L,
            ),
        )
        val deadline4 = System.currentTimeMillis() + 3_000L
        while (vm.state.value.externalAudio.addonChannels.isNotEmpty() && System.currentTimeMillis() < deadline4) {
            delay(20L)
        }
        assertTrue(detachCount.get() >= 1)
        assertFalse(vm.state.value.externalAudio.addonAudioInstalled)
        assertFalse(vm.state.value.externalAudio.addonAudioEnabled)
        assertTrue(vm.state.value.externalAudio.addonChannels.isEmpty())
        assertEquals(DefaultAddonAudioCatalogRepository.CLEARED_ADDON_MESSAGE_AR, vm.state.value.externalAudio.addonAudioError)
        vm.stopAndExit()
    }
}
