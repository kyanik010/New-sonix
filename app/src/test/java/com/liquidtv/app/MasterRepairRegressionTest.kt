package com.liquidtv.app

import android.content.Context
import android.os.Process
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.media3.common.Player
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.work.Data
import androidx.work.ForegroundUpdater
import androidx.work.ListenableWorker
import androidx.work.ProgressUpdater
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.impl.utils.taskexecutor.SerialExecutor
import androidx.work.impl.utils.taskexecutor.TaskExecutor
import com.google.common.util.concurrent.Futures
import com.liquidtv.app.data.audio.AddonAudioCatalogOutcome
import com.liquidtv.app.data.audio.AddonAudioCatalogRepository
import com.liquidtv.app.data.audio.AddonStreamProbeVerdict
import com.liquidtv.app.data.audio.ExternalAudioCatalogRepository
import com.liquidtv.app.data.audio.OkHttpAddonStreamProbe
import com.liquidtv.app.data.datastore.UserPreferencesDataStore
import com.liquidtv.app.data.epg.XmltvParser
import com.liquidtv.app.data.local.LiquidTVDatabase
import com.liquidtv.app.data.local.entity.EpgProgramEntity
import com.liquidtv.app.data.local.entity.SubscriptionEntity
import com.liquidtv.app.data.remote.StremioAddonClient
import com.liquidtv.app.data.remote.StremioStreamItem
import com.liquidtv.app.data.remote.XtreamApiService
import com.liquidtv.app.data.repository.ChannelRepositoryImpl
import com.liquidtv.app.data.repository.SubscriptionRepositoryImpl
import com.liquidtv.app.data.security.CredentialCrypto
import com.liquidtv.app.data.worker.PlaylistSyncWorker
import com.liquidtv.app.domain.model.AudioChannelBrand
import com.liquidtv.app.domain.model.Channel
import com.liquidtv.app.domain.model.ChannelEpgSummary
import com.liquidtv.app.domain.model.EpgProgram
import com.liquidtv.app.domain.model.EpisodeItem
import com.liquidtv.app.domain.model.ExternalAudioCatalogResult
import com.liquidtv.app.domain.model.ExternalAudioChannel
import com.liquidtv.app.domain.model.ExternalAudioSourceType
import com.liquidtv.app.domain.model.ExternalAudioStatus
import com.liquidtv.app.domain.model.MediaType
import com.liquidtv.app.domain.model.PlaylistInfo
import com.liquidtv.app.domain.model.StremioAddon
import com.liquidtv.app.domain.model.Subscription
import com.liquidtv.app.domain.model.SubscriptionOrigin
import com.liquidtv.app.domain.model.UserPreferences
import com.liquidtv.app.domain.repository.ChannelRepository
import com.liquidtv.app.domain.repository.SubscriptionRepository
import com.liquidtv.app.domain.repository.UserPreferencesRepository
import com.liquidtv.app.player.ExternalAudioController
import com.liquidtv.app.player.ExternalAudioEngineState
import com.liquidtv.app.player.LiquidTVPlaybackService
import com.liquidtv.app.player.Media3ExternalAudioController
import com.liquidtv.app.player.PlayerViewModel
import com.liquidtv.app.ui.screens.livetv.LiveTVViewModel
import com.liquidtv.app.ui.screens.livetv.ViewMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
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
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MasterRepairRegressionTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() {
        runCatching { Dispatchers.resetMain() }
    }

    @Test
    fun `observeChannelEpg transitions P1 to P2 to P3 across boundaries and handles overlaps empty and XMLTV updates`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(context, LiquidTVDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val okHttp = OkHttpClient()
        val fakeCrypto = object : CredentialCrypto {
            override fun encrypt(plaintext: String): String = plaintext
            override fun decrypt(ciphertext: String): String = ciphertext
        }
        val prefs = UserPreferencesDataStore(context)
        val subRepo = SubscriptionRepositoryImpl(
            context = context,
            database = db,
            subscriptionDao = db.subscriptionDao(),
            channelDao = db.channelDao(),
            seriesDao = db.seriesDao(),
            categoryDao = db.categoryDao(),
            epgDao = db.epgDao(),
            xtreamApi = XtreamApiService(okHttp),
            okHttpClient = okHttp,
            xmltvParser = XmltvParser(),
            crypto = fakeCrypto,
            prefs = prefs,
            sonixControlRepository = FakeSonixControlRepository(),
        )
        var virtualNowMs = 1_000L
        val channelRepo = ChannelRepositoryImpl(
            subscriptionDao = db.subscriptionDao(),
            channelDao = db.channelDao(),
            seriesDao = db.seriesDao(),
            categoryDao = db.categoryDao(),
            watchHistoryDao = db.watchHistoryDao(),
            epgDao = db.epgDao(),
            subscriptionRepository = subRepo,
            xtreamApi = XtreamApiService(okHttp),
            prefs = prefs,
        ).apply {
            clockMs = { virtualNowMs }
        }

        try {
            db.subscriptionDao().upsertSubscription(
                SubscriptionEntity(
                    id = "sub-1",
                    name = "Test",
                    type = "XTREAM",
                    serverUrl = "http://localhost",
                    isActive = true,
                ),
            )
            val channel = Channel(
                id = "ch-1",
                subscriptionId = "sub-1",
                name = "News HD",
                streamUrl = "http://localhost/1.ts",
                tvgId = "news.hd",
            )

            // 1. Empty EPG emits empty summary
            val emptyEmissions = mutableListOf<ChannelEpgSummary>()
            val emptyJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                channelRepo.observeChannelEpg(channel).collect { emptyEmissions += it }
            }
            val emptyDeadline = System.currentTimeMillis() + 3_000L
            while (emptyEmissions.isEmpty() && System.currentTimeMillis() < emptyDeadline) {
                Thread.sleep(10)
                runCurrent()
            }
            assertEquals(1, emptyEmissions.size)
            assertNull(emptyEmissions.first().current)
            assertNull(emptyEmissions.first().next)

            // 2. Insert P1 (0..2000), overlapping P2 (1500..4000), and P3 (4000..6000)
            db.epgDao().replaceEpgForSubscriptionAtomically(
                "sub-1",
                listOf(
                    EpgProgramEntity(
                        subscriptionId = "sub-1",
                        channelTvgId = "news.hd",
                        title = "P1",
                        startTimeMs = 0L,
                        endTimeMs = 2_000L,
                    ),
                    EpgProgramEntity(
                        subscriptionId = "sub-1",
                        channelTvgId = "news.hd",
                        title = "P2",
                        startTimeMs = 1_500L,
                        endTimeMs = 4_000L,
                    ),
                    EpgProgramEntity(
                        subscriptionId = "sub-1",
                        channelTvgId = "news.hd",
                        title = "P3",
                        startTimeMs = 4_000L,
                        endTimeMs = 6_000L,
                    ),
                ),
            )
            emptyJob.cancel()

            virtualNowMs = 1_000L
            val collected = mutableListOf<ChannelEpgSummary>()
            val testDispatcher = StandardTestDispatcher(testScheduler)
            val observeJob = backgroundScope.launch(testDispatcher) {
                channelRepo.observeChannelEpg(channel).collect { collected += it }
            }
            runCurrent()
            val waitDeadline = System.currentTimeMillis() + 3_000L
            while (collected.isEmpty() && System.currentTimeMillis() < waitDeadline) {
                Thread.sleep(10)
                runCurrent()
            }
            assertTrue("Expected initial EPG emission", collected.isNotEmpty())
            assertEquals("P1", collected.last().current?.title)
            assertEquals("P2", collected.last().next?.title)

            // Advance past P1 end (now=2100ms): P1 expired, P2 active, P3 next!
            virtualNowMs = 2_100L
            advanceTimeBy(1_200L)
            runCurrent()
            val afterFirstDeadline = System.currentTimeMillis() + 3_000L
            while (collected.last().current?.title != "P2" && System.currentTimeMillis() < afterFirstDeadline) {
                Thread.sleep(10)
                runCurrent()
            }
            assertEquals("P2", collected.last().current?.title)
            assertEquals("P3", collected.last().next?.title)

            // Advance past P2 end (now=4100ms): P3 active, next null!
            virtualNowMs = 4_100L
            advanceTimeBy(2_100L)
            runCurrent()
            val afterSecondDeadline = System.currentTimeMillis() + 3_000L
            while (collected.last().current?.title != "P3" && System.currentTimeMillis() < afterSecondDeadline) {
                Thread.sleep(10)
                runCurrent()
            }
            assertEquals("P3", collected.last().current?.title)
            assertNull(collected.last().next)

            // XMLTV replacement updates active EPG immediately
            db.epgDao().replaceEpgForSubscriptionAtomically(
                "sub-1",
                listOf(
                    EpgProgramEntity(
                        subscriptionId = "sub-1",
                        channelTvgId = "news.hd",
                        title = "P4-Updated",
                        startTimeMs = 4_000L,
                        endTimeMs = 8_000L,
                    ),
                ),
            )
            val xmlDeadline = System.currentTimeMillis() + 3_000L
            while (collected.last().current?.title != "P4-Updated" && System.currentTimeMillis() < xmlDeadline) {
                Thread.sleep(10)
                runCurrent()
            }
            assertEquals("P4-Updated", collected.last().current?.title)
            observeJob.cancel()
        } finally {
            subRepo.shutdownForTesting()
            db.close()
        }
    }

    @Test
    fun `LiveTVViewModel keeps single observeChannelEpg subscription when viewMode toggles`() = runTest {
        val mainDispatcher = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(mainDispatcher)

        val epgCalls = AtomicInteger(0)
        val channels = listOf(
            Channel(
                id = "ch-1",
                subscriptionId = "sub-1",
                name = "One",
                streamUrl = "http://localhost/1.ts",
                groupTitle = "General",
                tvgId = "one.tv",
            ),
        )
        val fakeRepo = object : AddonTestChannelRepository() {
            override fun getAllChannels() = flowOf(channels)
            override suspend fun getChannelById(id: String) = channels.firstOrNull { it.id == id }
            override fun observeChannelEpg(channel: Channel): Flow<ChannelEpgSummary> {
                epgCalls.incrementAndGet()
                return flowOf(
                    ChannelEpgSummary(
                        current = EpgProgram(
                            id = 1L,
                            subscriptionId = channel.subscriptionId,
                            channelTvgId = channel.tvgId.orEmpty(),
                            title = "Show 1",
                            description = null,
                            startTimeMs = 0L,
                            endTimeMs = 10_000L,
                            category = null,
                        ),
                    ),
                )
            }
        }
        val fakePrefs = object : UserPreferencesRepository {
            override val userPreferences = flowOf(UserPreferences())
            override val searchHistory = flowOf(emptyList<String>())
            override fun getGlassIntensity() = flowOf(0.8f)
            override fun getBlurIntensity() = flowOf(0.6f)
            override fun getAnimationIntensity() = flowOf(1f)
            override fun getAppTheme() = flowOf("obsidian")
            override fun getAmbientTheme() = flowOf("midnight_glass")
            override fun getAmbientEnabled() = flowOf(true)
            override fun getAmbientIdleDuration() = flowOf(300_000L)
            override fun getAmbientClockVisible() = flowOf(true)
            override fun getAutoPlayNext() = flowOf(true)
            override fun getStreamTimeout() = flowOf(15)
            override fun getRetryAttempts() = flowOf(3)
            override fun getLastSearchQuery() = flowOf("")
            override suspend fun setGlassIntensity(value: Float) {}
            override suspend fun setBlurIntensity(value: Float) {}
            override suspend fun setAnimationIntensity(value: Float) {}
            override suspend fun setAppTheme(themeId: String) {}
            override suspend fun setAmbientTheme(theme: String) {}
            override suspend fun setAmbientEnabled(enabled: Boolean) {}
            override suspend fun setAmbientIdleDuration(ms: Long) {}
            override suspend fun setAmbientClockVisible(visible: Boolean) {}
            override suspend fun setAutoPlayNext(enabled: Boolean) {}
            override suspend fun setStreamTimeout(seconds: Int) {}
            override suspend fun setRetryAttempts(count: Int) {}
            override suspend fun setDefaultQuality(quality: String) {}
            override suspend fun setAutoPlay(enabled: Boolean) {}
            override suspend fun setSubtitlesEnabled(enabled: Boolean) {}
            override suspend fun setPreferredSubtitleLanguage(language: String) {}
            override suspend fun setTheme(theme: String) {}
            override suspend fun setClockVisible(visible: Boolean) {}
            override suspend fun setScreenSaverTimeout(minutes: Int) {}
            override suspend fun setAutoRefreshEnabled(enabled: Boolean) {}
            override suspend fun setAutoRefreshInterval(hours: Int) {}
            override suspend fun setConnectionTimeout(seconds: Int) {}
            override suspend fun setMaxRetries(retries: Int) {}
            override suspend fun setParentalControlEnabled(enabled: Boolean) {}
            override suspend fun setParentalPin(pin: String) {}
            override suspend fun verifyParentalPin(pin: String) = true
            override suspend fun clearParentalPin() {}
            override suspend fun setGithubRepo(repo: String) {}
            override suspend fun setAutoCheckUpdates(enabled: Boolean) {}
            override suspend fun addSearchHistory(query: String) {}
            override suspend fun removeSearchHistory(query: String) {}
            override suspend fun clearSearchHistory() {}
        }

        val vm = LiveTVViewModel(fakeRepo, fakePrefs, SavedStateHandle())
        val collectJob = backgroundScope.launch(mainDispatcher) {
            vm.uiState.collect {}
        }
        assertEquals(1, epgCalls.get())
        vm.setViewMode(ViewMode.GRID)
        vm.setViewMode(ViewMode.LIST)
        assertEquals("Toggling viewMode must not tear down EPG observation", 1, epgCalls.get())
        collectJob.cancel()
    }

    @Test
    fun `AddonStreamProbe evaluates all variants after MANIFEST_OK_UNCONFIRMED to find VERIFIED_AUDIO`() = runTest {
        val server = MockWebServer()
        val audioTs = buildMinimalAudioTsBytes()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/master.m3u8" -> MockResponse()
                        .addHeader("Content-Type", "application/vnd.apple.mpegurl")
                        .setBody(
                            """
                            #EXTM3U
                            #EXT-X-STREAM-INF:BANDWIDTH=800000,CODECS="mp4a.40.2"
                            /variant_unconfirmed.m3u8
                            #EXT-X-STREAM-INF:BANDWIDTH=1200000,CODECS="mp4a.40.2"
                            /variant_verified.m3u8
                            """.trimIndent(),
                        )
                    "/variant_unconfirmed.m3u8" -> MockResponse()
                        .addHeader("Content-Type", "application/vnd.apple.mpegurl")
                        .setBody(
                            """
                            #EXTM3U
                            #EXT-X-KEY:METHOD=AES-128,URI="/key.bin"
                            #EXTINF:6.0,
                            /enc_seg.ts
                            """.trimIndent(),
                        )
                    "/key.bin" -> MockResponse().setBody(Buffer().write(ByteArray(16) { 1 }))
                    "/enc_seg.ts" -> MockResponse().setBody(Buffer().write(ByteArray(32) { 0x42 }))
                    "/variant_verified.m3u8" -> MockResponse()
                        .addHeader("Content-Type", "application/vnd.apple.mpegurl")
                        .setBody(
                            """
                            #EXTM3U
                            #EXTINF:6.0,
                            /audio_seg.ts
                            """.trimIndent(),
                        )
                    "/audio_seg.ts" -> MockResponse().setBody(Buffer().write(audioTs))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val probe = OkHttpAddonStreamProbe(
                okHttpClient = OkHttpClient(),
                allowLoopbackForTesting = true,
                probeBudgetMs = 8_000L,
            )
            val outcome = probe.evaluateAndOrder(
                listOf(
                    StremioStreamItem(
                        name = "Clean",
                        title = "beIN Audio 1",
                        url = server.url("/master.m3u8").toString(),
                    ),
                ),
            )
            assertEquals(1, outcome.orderedResults.size)
            assertEquals(
                "Variant 1 was MANIFEST_OK_UNCONFIRMED; Variant 2 VERIFIED_AUDIO must be reached",
                AddonStreamProbeVerdict.VERIFIED_AUDIO,
                outcome.orderedResults.first().verdict,
            )
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `PlaylistSyncWorker returns retry on transient EPG failure, failure on permanent or exhausted retries, and success when no XMLTV URL`() = runTest {
        val exec = Executors.newSingleThreadExecutor()
        try {
            val serialExec = object : SerialExecutor {
                override fun execute(command: Runnable) {
                    command.run()
                }
                override fun hasPendingTasks(): Boolean = false
            }
            val taskExecutor = object : TaskExecutor {
                override fun getMainThreadExecutor(): Executor = exec
                override fun getSerialTaskExecutor(): SerialExecutor = serialExec
            }
            val progressUpdater = ProgressUpdater { _, _, _ -> Futures.immediateFuture(null) }
            val foregroundUpdater = ForegroundUpdater { _, _, _ -> Futures.immediateFuture(null) }

            fun buildWorker(subRepo: SubscriptionRepository, attempt: Int = 0): PlaylistSyncWorker {
                val factory = object : WorkerFactory() {
                    override fun createWorker(
                        appContext: Context,
                        workerClassName: String,
                        workerParameters: WorkerParameters,
                    ): ListenableWorker = PlaylistSyncWorker(appContext, workerParameters, subRepo)
                }
                val params = WorkerParameters(
                    UUID.randomUUID(),
                    Data.EMPTY,
                    emptyList(),
                    WorkerParameters.RuntimeExtras(),
                    attempt,
                    0,
                    exec,
                    Dispatchers.IO,
                    taskExecutor,
                    factory,
                    progressUpdater,
                    foregroundUpdater,
                )
                return PlaylistSyncWorker(context, params, subRepo)
            }

            val transientEpgRepo = FakeWorkerSubRepo(epgResult = Result.failure(IOException("timeout")))
            assertEquals(ListenableWorker.Result.retry(), buildWorker(transientEpgRepo, attempt = 0).doWork())
            assertEquals(ListenableWorker.Result.failure(), buildWorker(transientEpgRepo, attempt = 3).doWork())

            val permanentEpgRepo = FakeWorkerSubRepo(epgResult = Result.failure(IllegalArgumentException("bad xml")))
            assertEquals(ListenableWorker.Result.failure(), buildWorker(permanentEpgRepo, attempt = 0).doWork())

            val noXmltvEpgRepo = FakeWorkerSubRepo(epgResult = Result.success(Unit))
            assertEquals(ListenableWorker.Result.success(), buildWorker(noXmltvEpgRepo, attempt = 0).doWork())
        } finally {
            exec.shutdownNow()
        }
    }

    @Test
    fun `PlayerViewModel snapshots resume position on stopAndExit, item switch, and onCleared without stale-tick overwrite`() = runBlocking {
        val mainDispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(mainDispatcher)

        val savedPositions = mutableListOf<Triple<String, MediaType, Long>>()
        var delayFirstWriteGate: CompletableDeferred<Unit>? = null
        var firstWriteEntered: CompletableDeferred<Unit>? = null
        val movie1 = Channel(
            id = "mov-1",
            subscriptionId = "sub-1",
            mediaType = MediaType.MOVIE,
            name = "Movie 1",
            streamUrl = "http://localhost/m1.mp4",
        )
        val episode1 = EpisodeItem(
            id = "ep-1",
            subscriptionId = "sub-1",
            seriesId = "ser-1",
            externalEpisodeId = "10",
            seasonNumber = 1,
            episodeNumber = 1,
            title = "Episode 1",
            streamUrl = "http://localhost/e1.mp4",
        )

        val repo = object : AddonTestChannelRepository() {
            override fun getAllChannels() = flowOf(listOf(movie1))
            override fun getMovies() = flowOf(listOf(movie1))
            override fun getEpisodesForSeries(seriesId: String) = flowOf(listOf(episode1))
            override suspend fun getChannelById(id: String) = if (id == "mov-1") movie1 else null
            override suspend fun getEpisodeById(episodeId: String) = if (episodeId == "ep-1") episode1 else null
            override suspend fun updateResumePosition(itemId: String, mediaType: MediaType, positionMs: Long) {
                val gate = delayFirstWriteGate
                if (itemId == "mov-1" && positionMs == 11_000L && gate != null) {
                    firstWriteEntered?.complete(Unit)
                    gate.await()
                }
                synchronized(savedPositions) {
                    savedPositions += Triple(itemId, mediaType, positionMs)
                }
            }
        }

        val store = ViewModelStore()
        val vm = buildPlayerViewModel(store, repo)
        var mockPosMs = 11_000L
        val fakePlayerHolder = createFakePositionPlayer { mockPosMs }
        vm.attachPlayerForTesting(fakePlayerHolder.player)

        // Load mov-1 and trigger an older pause/tick save at 11_000ms blocked inside updateResumePosition
        vm.loadItem("mov-1", MediaType.MOVIE)
        delayFirstWriteGate = CompletableDeferred()
        firstWriteEntered = CompletableDeferred()
        assertTrue(fakePlayerHolder.listeners.isNotEmpty())
        fakePlayerHolder.listeners.forEach { it.onIsPlayingChanged(false) }
        withTimeout(2_000L) { firstWriteEntered.await() }

        // While first write (seq1) holds per-item mutex, advance pos to 22_000ms and switch item -> seq2 queues and completes AFTER seq1!
        mockPosMs = 22_000L
        vm.loadItem("ep-1", MediaType.SERIES_EPISODE)
        delayFirstWriteGate.complete(Unit)

        mockPosMs = 45_000L
        vm.stopAndExit()
        vm.flushResumeWritesForTesting()
        val movSaves = synchronized(savedPositions) {
            savedPositions.filter { it.first == "mov-1" }.map { it.third }
        }
        assertEquals(listOf(11_000L, 22_000L), movSaves)
        assertTrue(savedPositions.contains(Triple("ep-1", MediaType.SERIES_EPISODE, 45_000L)))

        // Now verify out-of-order late arrival cannot overwrite a newer save:
        delayFirstWriteGate = null
        firstWriteEntered = null
        val store2 = ViewModelStore()
        val vm2 = buildPlayerViewModel(store2, repo)
        vm2.attachPlayerForTesting(createFakePositionPlayer { 77_777L }.player)
        vm2.loadItem("mov-1", MediaType.MOVIE)
        store2.clear()
        vm2.flushResumeWritesForTesting()
        assertEquals(77_777L, synchronized(savedPositions) { savedPositions.last { it.first == "mov-1" }.third })
    }

    @Test
    fun `Media3ExternalAudioController cancels validation and addon renewal jobs on detach and remains reusable`() = runBlocking {
        val controller = Media3ExternalAudioController(
            context = context,
            okHttpClient = OkHttpClient(),
            allowLoopbackForTesting = true,
        )
        val renewalCompleted = CompletableDeferred<Unit>()
        val addonCh = ExternalAudioChannel(
            id = "addon-ch-1",
            name = "beIN Audio 1",
            number = "1",
            streamUrl = "http://127.0.0.1:9/bad.m3u8",
            brand = AudioChannelBrand.BEIN_SPORTS,
            categoryName = "beIN SPORTS",
            sourceType = ExternalAudioSourceType.ADDON,
        )
        controller.setAddonStreamRefresher {
            delay(5_000L)
            renewalCompleted.complete(Unit)
            Result.success(addonCh)
        }
        controller.attach(
            channel = addonCh,
            initialVideoPositionMs = 0L,
            isVideoLive = true,
            initialOffsetMs = 0L,
            volumePercent = 100,
            loudnessBoostEnabled = false,
            startPaused = false,
        )
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
        controller.detach()
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
        assertEquals(ExternalAudioStatus.IDLE, controller.engineState.value.status)

        // Ensure singleton controller stays reusable after release()
        controller.release()
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
        controller.attach(
            channel = addonCh.copy(id = "addon-ch-2"),
            initialVideoPositionMs = 0L,
            isVideoLive = true,
            initialOffsetMs = 0L,
            volumePercent = 100,
            loudnessBoostEnabled = false,
            startPaused = false,
        )
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
        assertFalse(controller.engineState.value.status == ExternalAudioStatus.IDLE && controller.engineState.value.channelId == "addon-ch-2")
        assertFalse(renewalCompleted.isCompleted)
        controller.release()
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
    }

    @Test
    fun `UserPreferencesDataStore handles searchHistory queries containing pipe delimiter cleanly`() = runTest {
        val store = UserPreferencesDataStore(context)
        store.clearSearchHistory()
        store.addSearchHistory("beIN | Sports HD")
        store.addSearchHistory("ALWAN | 1")
        val list = store.searchHistory.first()
        assertEquals(listOf("ALWAN | 1", "beIN | Sports HD"), list)
        store.removeSearchHistory("ALWAN | 1")
        assertEquals(listOf("beIN | Sports HD"), store.searchHistory.first())
    }

    @Test
    fun `MIGRATION_4_5 cleans orphaned watch_history rows and enforces subscription cascade FK`() = runTest {
        val dbFile = File(context.cacheDir, "migration_v4_v5_test_${System.currentTimeMillis()}.db")
        val v4Helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbFile.absolutePath)
                .callback(
                    object : SupportSQLiteOpenHelper.Callback(4) {
                        override fun onCreate(db: SupportSQLiteDatabase) {
                            db.execSQL("CREATE TABLE IF NOT EXISTS `subscriptions` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `type` TEXT NOT NULL, `origin` TEXT NOT NULL, `serverUrl` TEXT NOT NULL, `panelServerId` TEXT, `panelServerName` TEXT, `username` TEXT, `encryptedPassword` TEXT, `xmltvUrl` TEXT, `isActive` INTEGER NOT NULL, `connectionStatus` TEXT NOT NULL, `lastError` TEXT, `accountStatus` TEXT, `expDateEpochSec` INTEGER, `maxConnections` INTEGER, `activeConnections` INTEGER, `isTrial` INTEGER, `lastSyncedAt` INTEGER, `createdAt` INTEGER NOT NULL, PRIMARY KEY(`id`))")
                            db.execSQL("CREATE TABLE IF NOT EXISTS `channels` (`id` TEXT NOT NULL, `subscriptionId` TEXT NOT NULL, `externalId` TEXT, `mediaType` TEXT NOT NULL, `name` TEXT NOT NULL, `streamUrl` TEXT NOT NULL, `logoUrl` TEXT, `groupTitle` TEXT, `categoryId` TEXT, `tvgId` TEXT, `tvgName` TEXT, `country` TEXT, `language` TEXT, `channelNumber` INTEGER, `httpHeadersJson` TEXT, `containerExtension` TEXT, `plot` TEXT, `rating` TEXT, `releaseYear` TEXT, `durationSec` INTEGER, `resumePositionMs` INTEGER NOT NULL, `isFavorite` INTEGER NOT NULL, `lastWatchedAt` INTEGER, `addedAt` INTEGER NOT NULL, `sourceOrder` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`id`), FOREIGN KEY(`subscriptionId`) REFERENCES `subscriptions`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_channels_subscriptionId` ON `channels` (`subscriptionId`)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_channels_subscriptionId_mediaType` ON `channels` (`subscriptionId`, `mediaType`)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_channels_subscriptionId_groupTitle` ON `channels` (`subscriptionId`, `groupTitle`)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_channels_subscriptionId_isFavorite` ON `channels` (`subscriptionId`, `isFavorite`)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_channels_subscriptionId_tvgId` ON `channels` (`subscriptionId`, `tvgId`)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_channels_subscriptionId_name` ON `channels` (`subscriptionId`, `name`)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_channels_subscriptionId_mediaType_sourceOrder` ON `channels` (`subscriptionId`, `mediaType`, `sourceOrder`)")
                            db.execSQL("CREATE TABLE IF NOT EXISTS `series` (`id` TEXT NOT NULL, `subscriptionId` TEXT NOT NULL, `externalSeriesId` TEXT NOT NULL, `name` TEXT NOT NULL, `coverUrl` TEXT, `categoryId` TEXT, `categoryName` TEXT, `plot` TEXT, `cast` TEXT, `director` TEXT, `genre` TEXT, `releaseDate` TEXT, `rating` TEXT, `lastModified` INTEGER, `isFavorite` INTEGER NOT NULL, `lastWatchedAt` INTEGER, `addedAt` INTEGER NOT NULL, `sourceOrder` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`id`), FOREIGN KEY(`subscriptionId`) REFERENCES `subscriptions`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_series_subscriptionId` ON `series` (`subscriptionId`)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_series_subscriptionId_categoryName` ON `series` (`subscriptionId`, `categoryName`)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_series_subscriptionId_isFavorite` ON `series` (`subscriptionId`, `isFavorite`)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_series_subscriptionId_name` ON `series` (`subscriptionId`, `name`)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_series_subscriptionId_sourceOrder` ON `series` (`subscriptionId`, `sourceOrder`)")
                            db.execSQL("CREATE TABLE IF NOT EXISTS `episodes` (`id` TEXT NOT NULL, `subscriptionId` TEXT NOT NULL, `seriesId` TEXT NOT NULL, `externalEpisodeId` TEXT NOT NULL, `seasonNumber` INTEGER NOT NULL, `episodeNumber` INTEGER NOT NULL, `title` TEXT NOT NULL, `streamUrl` TEXT NOT NULL, `containerExtension` TEXT, `plot` TEXT, `durationSec` INTEGER, `coverUrl` TEXT, `lastWatchedAt` INTEGER, `resumePositionMs` INTEGER NOT NULL, PRIMARY KEY(`id`), FOREIGN KEY(`subscriptionId`) REFERENCES `subscriptions`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE, FOREIGN KEY(`seriesId`) REFERENCES `series`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_episodes_subscriptionId` ON `episodes` (`subscriptionId`)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_episodes_seriesId_seasonNumber_episodeNumber` ON `episodes` (`seriesId`, `seasonNumber`, `episodeNumber`)")
                            db.execSQL("CREATE TABLE IF NOT EXISTS `categories` (`id` TEXT NOT NULL, `subscriptionId` TEXT NOT NULL, `externalCategoryId` TEXT, `contentType` TEXT NOT NULL, `name` TEXT NOT NULL, `sortOrder` INTEGER NOT NULL, `isLocked` INTEGER NOT NULL, PRIMARY KEY(`id`), FOREIGN KEY(`subscriptionId`) REFERENCES `subscriptions`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_categories_subscriptionId_contentType` ON `categories` (`subscriptionId`, `contentType`)")
                            db.execSQL("CREATE TABLE IF NOT EXISTS `watch_history` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `subscriptionId` TEXT NOT NULL DEFAULT '', `channelId` TEXT NOT NULL, `channelName` TEXT NOT NULL, `mediaType` TEXT NOT NULL DEFAULT 'LIVE', `watchedAt` INTEGER NOT NULL, `positionMs` INTEGER NOT NULL DEFAULT 0, `durationMs` INTEGER NOT NULL DEFAULT 0)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_watch_history_subscriptionId_watchedAt` ON `watch_history` (`subscriptionId`, `watchedAt`)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_watch_history_channelId` ON `watch_history` (`channelId`)")
                            db.execSQL("CREATE TABLE IF NOT EXISTS `epg_programs` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `subscriptionId` TEXT NOT NULL, `channelTvgId` TEXT NOT NULL, `title` TEXT NOT NULL, `description` TEXT, `startTimeMs` INTEGER NOT NULL, `endTimeMs` INTEGER NOT NULL, `category` TEXT, FOREIGN KEY(`subscriptionId`) REFERENCES `subscriptions`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_epg_programs_subscriptionId_channelTvgId_startTimeMs_endTimeMs` ON `epg_programs` (`subscriptionId`, `channelTvgId`, `startTimeMs`, `endTimeMs`)")

                            db.execSQL("INSERT INTO subscriptions (id, name, type, origin, serverUrl, isActive, connectionStatus, createdAt) VALUES ('sub-live', 'Valid Sub', 'XTREAM', 'NORMAL_URL', 'http://xt', 1, 'CONNECTED', 100)")
                            db.execSQL("INSERT INTO watch_history (subscriptionId, channelId, channelName, watchedAt) VALUES ('sub-live', 'c1', 'Valid Channel', 500)")
                            db.execSQL("INSERT INTO watch_history (subscriptionId, channelId, channelName, watchedAt) VALUES ('sub-ghost', 'c2', 'Orphan Channel', 600)")
                        }
                        override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                    },
                )
                .build(),
        )
        v4Helper.writableDatabase.close()
        v4Helper.close()

        val migrated = Room.databaseBuilder(context, LiquidTVDatabase::class.java, dbFile.absolutePath)
            .addMigrations(
                LiquidTVDatabase.MIGRATION_1_2,
                LiquidTVDatabase.MIGRATION_2_3,
                LiquidTVDatabase.MIGRATION_3_4,
                LiquidTVDatabase.MIGRATION_4_5,
            )
            .allowMainThreadQueries()
            .build()

        assertEquals(1, migrated.watchHistoryDao().getHistory("sub-live").first().size)
        assertTrue(migrated.watchHistoryDao().getHistory("sub-ghost").first().isEmpty())

        migrated.subscriptionDao().deleteSubscriptionById("sub-live")
        assertTrue(migrated.watchHistoryDao().getHistory("sub-live").first().isEmpty())

        migrated.close()
        dbFile.delete()
    }

    @Test
    fun `LiquidTVPlaybackService caller policy accepts same UID or package and rejects untrusted external packages`() {
        val myUid = Process.myUid()
        assertTrue(LiquidTVPlaybackService.isTrustedCaller(context.packageName, myUid, context.packageName, myUid))
        assertTrue(LiquidTVPlaybackService.isTrustedCaller(context.packageName, myUid, "other.pkg", myUid))
        assertFalse(LiquidTVPlaybackService.isTrustedCaller(context.packageName, myUid, "com.evil.app", myUid + 100))
    }

    @Test
    fun `StremioAddonClient cancels blocked HTTP call immediately on coroutine cancellation`() = runBlocking {
        val server = MockWebServer()
        val releaseDispatcher = java.util.concurrent.CountDownLatch(1)
        val requestStarted = CompletableDeferred<Unit>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requestStarted.complete(Unit)
                releaseDispatcher.await(5, TimeUnit.SECONDS)
                return MockResponse().setBody("""{"id":"a","name":"A"}""")
            }
        }
        server.start()
        try {
            val client = StremioAddonClient(OkHttpClient(), context)
            val job = launch(Dispatchers.IO) {
                client.fetchAndNormalizeManifest(server.url("/manifest.json").toString())
            }
            withTimeout(2_000L) { requestStarted.await() }
            val t0 = System.currentTimeMillis()
            job.cancel()
            withTimeout(1_500L) { job.join() }
            val elapsed = System.currentTimeMillis() - t0
            assertTrue("Cancelled call should abort quickly (< 1500ms), took ${elapsed}ms", elapsed < 1_500L)
            assertTrue("Cancelled job must enter cancelled state cleanly", job.isCancelled)
        } finally {
            releaseDispatcher.countDown()
            server.shutdown()
        }
    }

    private fun buildMinimalAudioTsBytes(): ByteArray {
        val bytes = ByteArray(188 * 2)
        bytes[0] = 0x47
        bytes[1] = 0x40
        bytes[2] = 0x00
        bytes[3] = 0x10
        bytes[4] = 0x00
        bytes[5] = 0x00
        bytes[6] = 0xB0.toByte()
        bytes[7] = 0x0D
        bytes[13] = 0x00
        bytes[14] = 0x01
        bytes[15] = 0xE1.toByte()
        bytes[16] = 0x00
        val p1 = 188
        bytes[p1] = 0x47
        bytes[p1 + 1] = 0x41
        bytes[p1 + 2] = 0x00
        bytes[p1 + 3] = 0x10
        bytes[p1 + 4] = 0x00
        bytes[p1 + 5] = 0x02
        bytes[p1 + 6] = 0xB0.toByte()
        bytes[p1 + 7] = 0x12
        bytes[p1 + 15] = 0xF0.toByte()
        bytes[p1 + 16] = 0x00
        bytes[p1 + 17] = 0x0F
        bytes[p1 + 18] = 0xE1.toByte()
        bytes[p1 + 19] = 0x01
        bytes[p1 + 20] = 0xF0.toByte()
        bytes[p1 + 21] = 0x00
        return bytes
    }

    private fun buildPlayerViewModel(store: ViewModelStore, repo: ChannelRepository): PlayerViewModel {
        val fakeSubRepo = FakeWorkerSubRepo(Result.success(Unit))
        val fakeCatalog = object : ExternalAudioCatalogRepository {
            override suspend fun loadCached() = ExternalAudioCatalogResult()
            override suspend fun syncFromPanel(forceRefresh: Boolean) = ExternalAudioCatalogResult()
        }
        val fakeAudioCtrl = object : ExternalAudioController {
            override val engineState = MutableStateFlow(ExternalAudioEngineState()).asStateFlow()
            override fun startSession() {}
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
            override fun release() {}
        }
        val fakeAddonAudioRepo = object : AddonAudioCatalogRepository {
            override fun findCandidateAddon(addons: List<StremioAddon>): StremioAddon? = null
            override fun peekCached(manifestUrl: String): AddonAudioCatalogOutcome? = null
            override suspend fun loadCatalog(forceRefresh: Boolean) = AddonAudioCatalogOutcome(
                addonInstalled = false,
                addonEnabled = false,
            )
            override suspend fun resolveStreamForChannel(
                channel: ExternalAudioChannel,
                forceRefresh: Boolean,
            ) = Result.failure<ExternalAudioChannel>(UnsupportedOperationException())
            override fun clearCache() {}
        }
        return ViewModelProvider(
            store,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return PlayerViewModel(
                        channelRepository = repo,
                        userPreferencesRepository = UserPreferencesDataStore(context),
                        addonPreferencesRepository = InMemoryAddonPreferencesRepository(),
                        stremioAddonClient = StremioAddonClient(OkHttpClient(), context),
                        subscriptionRepository = fakeSubRepo,
                        externalAudioCatalogRepository = fakeCatalog,
                        addonAudioCatalogRepository = fakeAddonAudioRepo,
                        externalAudioController = fakeAudioCtrl,
                        context = context,
                    ) as T
                }
            },
        )[PlayerViewModel::class.java]
    }

    private class FakePlayerHolder(
        val player: Player,
        val listeners: MutableList<Player.Listener>,
    )

    private fun createFakePositionPlayer(positionProvider: () -> Long): FakePlayerHolder {
        val listeners = mutableListOf<Player.Listener>()
        val player = Proxy.newProxyInstance(
            Player::class.java.classLoader,
            arrayOf(Player::class.java),
        ) { _, method, args ->
            when (method.name) {
                "addListener" -> {
                    (args?.firstOrNull() as? Player.Listener)?.let { listeners += it }
                    Unit
                }
                "removeListener" -> {
                    (args?.firstOrNull() as? Player.Listener)?.let { listeners -= it }
                    Unit
                }
                "getCurrentPosition" -> positionProvider()
                "getDuration" -> 600_000L
                "getCurrentLiveOffset" -> 0L
                "getPlaybackState" -> Player.STATE_READY
                "isPlaying" -> false
                "getPlayWhenReady" -> false
                "getVolume" -> 1f
                "getCurrentTracks" -> androidx.media3.common.Tracks.EMPTY
                "getTrackSelectionParameters" -> androidx.media3.common.TrackSelectionParameters.Builder().build()
                "getCurrentMediaItemIndex" -> 0
                "getMediaItemCount" -> 1
                "getDeviceVolume" -> 0
                "isDeviceMuted" -> false
                "getPlaybackParameters" -> androidx.media3.common.PlaybackParameters.DEFAULT
                "getVideoSize" -> androidx.media3.common.VideoSize.UNKNOWN
                "isCommandAvailable" -> false
                else -> when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    java.lang.Float.TYPE -> 0f
                    java.lang.Double.TYPE -> 0.0
                    Void.TYPE -> Unit
                    else -> null
                }
            }
        } as Player
        return FakePlayerHolder(player, listeners)
    }

    private class FakeWorkerSubRepo(
        private val epgResult: Result<Unit>,
        private val playlistResult: Result<Unit> = Result.success(Unit),
    ) : SubscriptionRepository {
        val sub = Subscription(id = "sub-1", name = "Main", serverUrl = "http://localhost", username = "u")
        override val allSubscriptions: Flow<List<Subscription>> = flowOf(listOf(sub))
        override val activeSubscription: Flow<Subscription?> = flowOf(sub)
        override val syncInfo: Flow<PlaylistInfo> = flowOf(PlaylistInfo())
        override suspend fun getActiveSubscriptionOnce() = sub
        override suspend fun getSubscriptionById(id: String) = sub
        override suspend fun hasAnySubscription() = true
        override suspend fun addOrUpdateXtreamSubscription(
            existingId: String?, displayName: String, serverUrl: String, username: String, password: String,
            origin: SubscriptionOrigin, panelServerId: String?, panelServerName: String?, activate: Boolean,
        ): Result<Subscription> = Result.success(sub)
        override suspend fun activateSubscription(subscriptionId: String) = Result.success(Unit)
        override suspend fun syncSubscription(subscriptionId: String) = playlistResult
        override suspend fun syncActiveSubscription() = playlistResult
        override suspend fun syncActiveEpg() = epgResult
        override suspend fun deleteSubscription(subscriptionId: String) = Result.success(Unit)
        override suspend fun getDecryptedXtreamPassword(subscriptionId: String) = "p"
    }
}
