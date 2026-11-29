package com.liquidtv.app

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.liquidtv.app.data.datastore.UserPreferencesDataStore
import com.liquidtv.app.data.epg.XmltvParser
import com.liquidtv.app.data.local.LiquidTVDatabase
import com.liquidtv.app.data.remote.XtreamApiService
import com.liquidtv.app.data.remote.XtreamParseException
import com.liquidtv.app.data.repository.ChannelRepositoryImpl
import com.liquidtv.app.data.repository.SubscriptionRepositoryImpl
import com.liquidtv.app.data.security.CredentialCrypto
import com.liquidtv.app.data.sonix.SonixAccessStatus
import com.liquidtv.app.data.sonix.SonixAssignedServer
import com.liquidtv.app.data.sonix.SonixDeviceStatus
import com.liquidtv.app.data.sonix.SonixResolvedServer
import com.liquidtv.app.data.sonix.SonixSyncState
import com.liquidtv.app.domain.model.Category
import com.liquidtv.app.domain.model.Channel
import com.liquidtv.app.domain.model.ChannelEpgSummary
import com.liquidtv.app.domain.model.Country
import com.liquidtv.app.domain.model.EpisodeItem
import com.liquidtv.app.domain.model.Language
import com.liquidtv.app.domain.model.MediaType
import com.liquidtv.app.domain.model.PlaylistInfo
import com.liquidtv.app.domain.model.SeriesItem
import com.liquidtv.app.domain.model.Subscription
import com.liquidtv.app.domain.model.SubscriptionOrigin
import com.liquidtv.app.domain.model.SubscriptionStatus
import com.liquidtv.app.domain.model.SubscriptionType
import com.liquidtv.app.domain.model.SyncSection
import com.liquidtv.app.domain.model.SyncStage
import com.liquidtv.app.domain.repository.ChannelRepository
import com.liquidtv.app.domain.repository.SubscriptionRepository
import com.liquidtv.app.ui.AppStartupGate
import com.liquidtv.app.ui.LiquidTVApp
import com.liquidtv.app.ui.StartupViewModel
import com.liquidtv.app.ui.screens.home.HomeScreen
import com.liquidtv.app.ui.screens.home.HomeViewModel
import com.liquidtv.app.ui.screens.livetv.LiveTVViewModel
import com.liquidtv.app.ui.screens.login.LoginViewModel
import com.liquidtv.app.ui.screens.movies.MoviesViewModel
import com.liquidtv.app.ui.screens.series.SeriesViewModel
import com.liquidtv.app.ui.theme.LiquidTVTheme
import com.liquidtv.app.updater.AppUpdateManager
import com.liquidtv.app.updater.AppUpdateViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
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
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w1280dp-h720dp-xhdpi")
class FirstLoginSyncReliabilityTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var context: Context
    private lateinit var server: MockWebServer
    private lateinit var database: LiquidTVDatabase
    private lateinit var okHttpClient: OkHttpClient
    private lateinit var xtreamApi: XtreamApiService
    private lateinit var prefs: UserPreferencesDataStore
    private lateinit var fakeSonixRepo: FakeSonixControlRepository
    private lateinit var subscriptionRepository: SubscriptionRepositoryImpl
    private lateinit var channelRepository: ChannelRepositoryImpl

    private val testDispatcher = UnconfinedTestDispatcher()
    private val vmStore = ViewModelStore()
    private var vmSeq = 0
    private var composeUsed = false

    private fun <T : ViewModel> trackVm(vm: T): T {
        val owner = object : ViewModelStoreOwner {
            override val viewModelStore: ViewModelStore = vmStore
        }
        return ViewModelProvider(
            owner,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <V : ViewModel> create(modelClass: Class<V>): V = vm as V
            },
        )["vm_${vmSeq++}", vm::class.java]
    }

    private val passThroughCrypto = object : CredentialCrypto {
        override fun encrypt(plaintext: String): String = "enc:$plaintext"
        override fun decrypt(ciphertext: String): String = ciphertext.removePrefix("enc:")
    }

    @Before
    fun setUp() {
        composeUsed = false
        context = ApplicationProvider.getApplicationContext()
        server = MockWebServer()
        server.start()

        database = Room.inMemoryDatabaseBuilder(context, LiquidTVDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        okHttpClient = OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .writeTimeout(2, TimeUnit.SECONDS)
            .build()

        xtreamApi = XtreamApiService(okHttpClient)
        prefs = UserPreferencesDataStore(context)
        fakeSonixRepo = FakeSonixControlRepository()

        subscriptionRepository = SubscriptionRepositoryImpl(
            context = context,
            database = database,
            subscriptionDao = database.subscriptionDao(),
            channelDao = database.channelDao(),
            seriesDao = database.seriesDao(),
            categoryDao = database.categoryDao(),
            epgDao = database.epgDao(),
            xtreamApi = xtreamApi,
            okHttpClient = okHttpClient,
            xmltvParser = XmltvParser(),
            crypto = passThroughCrypto,
            prefs = prefs,
            sonixControlRepository = fakeSonixRepo,
        )

        channelRepository = ChannelRepositoryImpl(
            subscriptionDao = database.subscriptionDao(),
            channelDao = database.channelDao(),
            seriesDao = database.seriesDao(),
            categoryDao = database.categoryDao(),
            watchHistoryDao = database.watchHistoryDao(),
            epgDao = database.epgDao(),
            subscriptionRepository = subscriptionRepository,
            xtreamApi = xtreamApi,
            prefs = prefs,
        )
    }

    @After
    fun tearDown() {
        if (composeUsed) {
            runCatching {
                composeRule.setContent { }
                composeRule.waitForIdle()
                composeRule.runOnUiThread { composeRule.activity.viewModelStore.clear() }
            }
        }
        vmStore.clear()
        runCatching { subscriptionRepository.shutdownForTesting() }
        runCatching { org.robolectric.shadows.ShadowLooper.idleMainLooper() }
        runCatching { database.close() }
        runCatching { server.shutdown() }
    }

    private fun withUnconfinedMain(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        Dispatchers.setMain(testDispatcher)
        try {
            block()
        } finally {
            vmStore.clear()
            testDispatcher.scheduler.advanceUntilIdle()
            Dispatchers.resetMain()
        }
    }

    private fun standardDispatcher(
        onRequest: ((String) -> Unit)? = null,
        portProvider: () -> Int = { server.port },
        liveStatusCode: () -> Int = { 200 },
        movieStatusCode: () -> Int = { 200 },
        seriesStatusCode: () -> Int = { 200 },
        delayLiveMs: Long = 0L,
        liveGate: CountDownLatch? = null,
        liveStreamsBody: () -> String = {
            """[{"num":1,"name":"BeIN Sports 1","stream_id":101,"stream_icon":"http://cdn/live1.png","epg_channel_id":"bein1","category_id":"10"}]"""
        },
        vodStreamsBody: () -> String = {
            """[{"num":1,"name":"The Dune","stream_id":202,"stream_icon":"http://cdn/movie1.jpg","category_id":"20","container_extension":"mp4","rating":"8.4"}]"""
        },
        seriesBody: () -> String = {
            """[{"series_id":303,"name":"Al Hayba","cover":"http://cdn/series1.jpg","category_id":"30","plot":"Drama"}]"""
        },
    ): Dispatcher = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.path.orEmpty()
            onRequest?.invoke(path)
            return when {
                path.contains("action=get_live_categories") -> {
                    val code = liveStatusCode()
                    if (code != 200) MockResponse().setResponseCode(code)
                    else MockResponse().setBody("""[{"category_id":"10","category_name":"Sports"}]""")
                }
                path.contains("action=get_live_streams") -> {
                    liveGate?.await(5, TimeUnit.SECONDS)
                    val code = liveStatusCode()
                    if (code != 200) MockResponse().setResponseCode(code)
                    else MockResponse().setBody(liveStreamsBody()).apply {
                        if (delayLiveMs > 0) setBodyDelay(delayLiveMs, TimeUnit.MILLISECONDS)
                    }
                }
                path.contains("action=get_vod_categories") -> {
                    val code = movieStatusCode()
                    if (code != 200) MockResponse().setResponseCode(code)
                    else MockResponse().setBody("""[{"category_id":"20","category_name":"Action"}]""")
                }
                path.contains("action=get_vod_streams") -> {
                    val code = movieStatusCode()
                    if (code != 200) MockResponse().setResponseCode(code)
                    else MockResponse().setBody(vodStreamsBody())
                }
                path.contains("action=get_series_categories") -> {
                    val code = seriesStatusCode()
                    if (code != 200) MockResponse().setResponseCode(code)
                    else MockResponse().setBody("""[{"category_id":"30","category_name":"Drama"}]""")
                }
                path.contains("action=get_series") -> {
                    val code = seriesStatusCode()
                    if (code != 200) MockResponse().setResponseCode(code)
                    else MockResponse().setBody(seriesBody())
                }
                path.contains("player_api.php") && !path.contains("action=") -> {
                    MockResponse().setBody(
                        """{"user_info":{"username":"demo","status":"Active","auth":1,"exp_date":"1893456000","max_connections":"2","active_cons":"0","allowed_output_formats":["m3u8","ts"]},"server_info":{"url":"localhost","port":"${portProvider()}","server_protocol":"http"}}""",
                    )
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
    }

    // 1. First login loads LIVE, MOVIE, SERIES on first attempt
    @Test
    fun `test 01 first login loads LIVE, MOVIE, and SERIES on the first attempt`() = withUnconfinedMain {
        server.dispatcher = standardDispatcher()
        val vm = trackVm(LoginViewModel(subscriptionRepository, fakeSonixRepo))
        vm.selectServerMode(SubscriptionOrigin.NORMAL_URL)
        vm.setDisplayName("First Login Sub")
        vm.setServerUrl("http://${server.hostName}:${server.port}")
        vm.setUsername("demo")
        vm.setPassword("pass123")
        vm.connect()

        val state = withTimeout(5_000) {
            vm.uiState.first { !it.isConnecting && (it.isSuccess || it.errorMessage != null) }
        }
        assertTrue("Expected first login to succeed: ${state.errorMessage}", state.isSuccess)

        val activeSub = subscriptionRepository.getActiveSubscriptionOnce()
        assertNotNull(activeSub)
        val live = database.channelDao().getLiveChannels(activeSub!!.id).first()
        val movies = database.channelDao().getMovies(activeSub.id).first()
        val series = database.seriesDao().getSeries(activeSub.id).first()

        assertEquals(1, live.size)
        assertEquals("BeIN Sports 1", live[0].name)
        assertEquals(1, movies.size)
        assertEquals("The Dune", movies[0].name)
        assertEquals(1, series.size)
        assertEquals("Al Hayba", series[0].name)

        val info = subscriptionRepository.syncInfo.first()
        assertEquals(SyncStage.COMPLETED, info.stage)
        assertTrue(info.failedSections.isEmpty())
        assertNull(info.error)
    }

    // 2. Cancelling LoginViewModel scope does not cancel independent sync task in SubscriptionRepositoryImpl
    @Test
    fun `test 02 cancelling LoginViewModel scope does not cancel independent repository sync task`() = withUnconfinedMain {
        val gate = CountDownLatch(1)
        val liveRequested = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (path.contains("action=get_live_streams")) {
                    liveRequested.countDown()
                    gate.await(5, TimeUnit.SECONDS)
                }
                return standardDispatcher().dispatch(request)
            }
        }

        val vmStore = ViewModelStore()
        val vm = LoginViewModel(subscriptionRepository, fakeSonixRepo)
        val storeHolder = object : androidx.lifecycle.ViewModelStoreOwner {
            override val viewModelStore: ViewModelStore = vmStore
        }
        // Register vm into a real ViewModelStore so clear() cancels viewModelScope
        val provider = androidx.lifecycle.ViewModelProvider(
            storeHolder,
            object : androidx.lifecycle.ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T = vm as T
            },
        )
        provider[LoginViewModel::class.java]

        vm.selectServerMode(SubscriptionOrigin.NORMAL_URL)
        vm.setDisplayName("Independent Scope")
        vm.setServerUrl("http://${server.hostName}:${server.port}")
        vm.setUsername("demo")
        vm.setPassword("secret")
        vm.connect()

        assertTrue("LIVE request should start", liveRequested.await(5, TimeUnit.SECONDS))

        // Simulate LoginScreen disposal / ViewModelStore clearing mid-sync
        vmStore.clear()
        // Release server response
        gate.countDown()

        val activeSub = withTimeout(5_000) {
            subscriptionRepository.activeSubscription.first { it != null }
        }!!
        withTimeout(5_000) {
            subscriptionRepository.syncInfo.first { !it.isLoading && it.stage == SyncStage.COMPLETED }
        }

        assertEquals(1, database.channelDao().getLiveChannels(activeSub.id).first().size)
        assertEquals(1, database.channelDao().getMovies(activeSub.id).first().size)
        assertEquals(1, database.seriesDao().getSeries(activeSub.id).first().size)
    }

    // 3. Coalescing concurrent sync requests for the same subscription
    @Test
    fun `test 03 concurrent syncSubscription requests for the same subscription are coalesced`() = withUnconfinedMain {
        val gate = CountDownLatch(1)
        val liveCalls = AtomicInteger(0)
        val liveHit = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (path.contains("action=get_live_streams")) {
                    liveCalls.incrementAndGet()
                    liveHit.countDown()
                    gate.await(5, TimeUnit.SECONDS)
                }
                return standardDispatcher().dispatch(request)
            }
        }

        val url = "http://${server.hostName}:${server.port}"
        // First create subscription cleanly (release gate immediately for initial create)
        gate.countDown()
        val sub = subscriptionRepository.addOrUpdateXtreamSubscription(
            displayName = "Coalesce Sub",
            serverUrl = url,
            username = "demo",
            password = "secret",
            activate = true,
        ).getOrThrow()

        liveCalls.set(0)
        val secondGate = CountDownLatch(1)
        val secondLiveHit = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (path.contains("action=get_live_streams")) {
                    liveCalls.incrementAndGet()
                    secondLiveHit.countDown()
                    secondGate.await(5, TimeUnit.SECONDS)
                }
                return standardDispatcher().dispatch(request)
            }
        }

        val job1 = async(Dispatchers.IO) { subscriptionRepository.syncSubscription(sub.id) }
        assertTrue(secondLiveHit.await(5, TimeUnit.SECONDS))
        val job2 = async(Dispatchers.IO) { subscriptionRepository.syncSubscription(sub.id) }
        delay(100)
        secondGate.countDown()

        val results = awaitAll(job1, job2)
        assertTrue(results.all { it.isSuccess })
        assertEquals("Expected concurrent syncs to coalesce into 1 LIVE fetch", 1, liveCalls.get())
    }

    // 4. HTTP 500 in LIVE surfaces as partial error (failedSections = {LIVE}, stage != COMPLETED) and preserves existing data
    @Test
    fun `test 04 HTTP 500 in LIVE surfaces failedSections LIVE, stage not COMPLETED, and preserves existing channels`() = withUnconfinedMain {
        val failLive = AtomicBoolean(false)
        server.dispatcher = standardDispatcher(
            liveStatusCode = { if (failLive.get()) 500 else 200 },
        )
        val url = "http://${server.hostName}:${server.port}"
        val sub = subscriptionRepository.addOrUpdateXtreamSubscription(
            displayName = "Partial Error Sub",
            serverUrl = url,
            username = "demo",
            password = "secret",
            activate = true,
        ).getOrThrow()
        assertEquals(1, database.channelDao().getLiveChannels(sub.id).first().size)

        failLive.set(true)
        val res = subscriptionRepository.syncSubscription(sub.id)
        assertTrue("Partial sync with MOVIE+SERIES ok should return success", res.isSuccess)

        val info = subscriptionRepository.syncInfo.first()
        assertEquals(setOf(SyncSection.LIVE), info.failedSections)
        assertNotEquals(SyncStage.COMPLETED, info.stage)
        assertEquals(SyncStage.FAILED, info.stage)
        assertNotNull(info.error)

        // Existing LIVE channel preserved
        val preservedLive = database.channelDao().getLiveChannels(sub.id).first()
        assertEquals(1, preservedLive.size)
        assertEquals("BeIN Sports 1", preservedLive[0].name)

        // Section error isolation across LiveTVViewModel / MoviesViewModel / SeriesViewModel
        val liveVm = trackVm(LiveTVViewModel(channelRepository, prefs, SavedStateHandle()))
        val moviesVm = trackVm(MoviesViewModel(channelRepository, prefs))
        val seriesVm = trackVm(SeriesViewModel(channelRepository, prefs))

        val liveState = withTimeout(5_000) { liveVm.uiState.first { !it.isLoading } }
        val moviesState = withTimeout(5_000) { moviesVm.uiState.first { !it.isLoading } }
        val seriesState = withTimeout(5_000) { seriesVm.uiState.first { !it.isLoading } }

        assertNotNull("LiveTVViewModel must surface LIVE section error", liveState.error)
        assertNull("MoviesViewModel must NOT leak LIVE error", moviesState.error)
        assertNull("SeriesViewModel must NOT leak LIVE error", seriesState.error)
    }

    // 5. MOVIE and SERIES succeed while LIVE fails, then retry syncs ONLY LIVE
    @Test
    fun `test 05 MOVIE and SERIES succeed while LIVE fails, then retry syncs ONLY LIVE`() = withUnconfinedMain {
        val failLive = AtomicBoolean(true)
        val retryActions = Collections.synchronizedList(mutableListOf<String>())
        val recordActions = AtomicBoolean(false)

        server.dispatcher = standardDispatcher(
            onRequest = { path ->
                if (recordActions.get() && path.contains("action=")) {
                    retryActions.add(path)
                }
            },
            liveStatusCode = { if (failLive.get()) 500 else 200 },
        )

        val url = "http://${server.hostName}:${server.port}"
        val sub = subscriptionRepository.addOrUpdateXtreamSubscription(
            displayName = "Targeted Retry Sub",
            serverUrl = url,
            username = "demo",
            password = "secret",
            activate = true,
        ).getOrThrow()

        assertEquals(0, database.channelDao().getLiveChannels(sub.id).first().size)
        assertEquals(1, database.channelDao().getMovies(sub.id).first().size)
        assertEquals(1, database.seriesDao().getSeries(sub.id).first().size)
        val midInfo = subscriptionRepository.syncInfo.first()
        assertEquals(setOf(SyncSection.LIVE), midInfo.failedSections)

        // Now fix LIVE and retry
        failLive.set(false)
        retryActions.clear()
        recordActions.set(true)

        val retryRes = subscriptionRepository.syncSubscription(sub.id)
        assertTrue(retryRes.isSuccess)

        assertTrue("Retry must call get_live_streams", retryActions.any { it.contains("action=get_live_streams") })
        assertFalse("Retry must NOT re-fetch get_vod_streams", retryActions.any { it.contains("action=get_vod_streams") })
        assertFalse("Retry must NOT re-fetch get_series", retryActions.any { it.contains("action=get_series") })

        assertEquals(1, database.channelDao().getLiveChannels(sub.id).first().size)
        val doneInfo = subscriptionRepository.syncInfo.first()
        assertTrue(doneInfo.failedSections.isEmpty())
        assertEquals(SyncStage.COMPLETED, doneInfo.stage)
        assertNull(doneInfo.error)
    }

    // 6. CancellationException propagates through XtreamApiService and LoginViewModel
    @Test
    fun `test 06 CancellationException propagates cleanly through XtreamApiService and LoginViewModel`() = withUnconfinedMain {
        val hit = CountDownLatch(1)
        val gate = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path.orEmpty().contains("player_api.php")) {
                    hit.countDown()
                    gate.await(5, TimeUnit.SECONDS)
                }
                return MockResponse().setBody("""{"user_info":{"auth":1}}""")
            }
        }

        val apiThrown = CompletableDeferred<Throwable>()
        val apiJob = launch(Dispatchers.IO) {
            try {
                xtreamApi.authenticate("http://${server.hostName}:${server.port}", "demo", "secret", 5)
            } catch (t: Throwable) {
                apiThrown.complete(t)
                throw t
            }
        }
        assertTrue(hit.await(5, TimeUnit.SECONDS))
        apiJob.cancel()
        val caught = withTimeout(5_000) { apiThrown.await() }
        assertTrue("XtreamApiService must propagate CancellationException, got $caught", caught is CancellationException)
        gate.countDown()

        // Also verify LoginViewModel propagates CancellationException & resets isConnecting
        val gate2 = CountDownLatch(1)
        val hit2 = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path.orEmpty().contains("action=get_live_streams")) {
                    hit2.countDown()
                    gate2.await(5, TimeUnit.SECONDS)
                }
                return standardDispatcher().dispatch(request)
            }
        }
        val vmStore = ViewModelStore()
        val vm = LoginViewModel(subscriptionRepository, fakeSonixRepo)
        val owner = object : androidx.lifecycle.ViewModelStoreOwner {
            override val viewModelStore: ViewModelStore = vmStore
        }
        androidx.lifecycle.ViewModelProvider(
            owner,
            object : androidx.lifecycle.ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T = vm as T
            },
        )[LoginViewModel::class.java]

        vm.selectServerMode(SubscriptionOrigin.NORMAL_URL)
        vm.setDisplayName("Cancel VM Test")
        vm.setServerUrl("http://${server.hostName}:${server.port}")
        vm.setUsername("demo")
        vm.setPassword("secret")
        vm.connect()

        assertTrue(hit2.await(5, TimeUnit.SECONDS))
        vmStore.clear()
        val cancelledState = vm.uiState.value
        assertFalse("isConnecting must reset to false on cancellation", cancelledState.isConnecting)
        assertNull("CancellationException must NOT become user errorMessage", cancelledState.errorMessage)
        gate2.countDown()
    }

    // 7. Invalid JSON throws XtreamParseException
    @Test
    fun `test 07 invalid JSON response throws XtreamParseException`() = runTest {
        server.enqueue(MockResponse().setBody("{not valid json"))
        var error: Throwable? = null
        try {
            xtreamApi.fetchLiveStreams("http://${server.hostName}:${server.port}", "demo", "secret", 5)
        } catch (t: Throwable) {
            error = t
        }
        assertTrue("Expected XtreamParseException but got $error", error is XtreamParseException)
    }

    // 8. Valid [] is treated as valid empty response
    @Test
    fun `test 08 valid empty JSON array is treated as valid empty response`() = runTest {
        server.enqueue(MockResponse().setBody("[]"))
        val streams = xtreamApi.fetchLiveStreams("http://${server.hostName}:${server.port}", "demo", "secret", 5)
        assertTrue(streams.isEmpty())
    }

    // 9. Total failure does not save an empty active subscription in Room
    @Test
    fun `test 09 total failure on first login does not save an empty active subscription in Room`() = withUnconfinedMain {
        server.dispatcher = standardDispatcher(
            liveStatusCode = { 500 },
            movieStatusCode = { 500 },
            seriesStatusCode = { 500 },
        )
        val result = subscriptionRepository.addOrUpdateXtreamSubscription(
            displayName = "All Fail Sub",
            serverUrl = "http://${server.hostName}:${server.port}",
            username = "demo",
            password = "secret",
            activate = true,
        )
        assertTrue("Total failure must return Result.failure", result.isFailure)
        assertFalse("No subscription should be stored on first login total failure", subscriptionRepository.hasAnySubscription())
        assertNull("Active subscription must remain null", subscriptionRepository.getActiveSubscriptionOnce())
    }

    // 10. HTTP with custom port and player_api.php path normalization works
    @Test
    fun `test 10 HTTP with custom port and player_api php path normalization works`() = withUnconfinedMain {
        server.dispatcher = standardDispatcher()
        val rawInputUrl = "http://${server.hostName}:${server.port}/player_api.php?username=old&password=old"
        val normalized = xtreamApi.normalizeServerUrl(rawInputUrl)
        assertEquals("http://${server.hostName}:${server.port}", normalized)

        val res = subscriptionRepository.addOrUpdateXtreamSubscription(
            displayName = "Normalized Sub",
            serverUrl = rawInputUrl,
            username = "demo",
            password = "secret",
            activate = true,
        )
        assertTrue("Normalized custom-port HTTP login must succeed: ${res.exceptionOrNull()}", res.isSuccess)
        val sub = res.getOrThrow()
        assertEquals("http://${server.hostName}:${server.port}", sub.serverUrl)
        assertEquals(1, database.channelDao().getLiveChannels(sub.id).first().size)
    }

    // 11. PANEL_SERVER login succeeds end-to-end
    @Test
    fun `test 11 PANEL_SERVER login succeeds end-to-end through LoginViewModel`() = withUnconfinedMain {
        server.dispatcher = standardDispatcher()
        val url = "http://${server.hostName}:${server.port}"
        fakeSonixRepo.mutableState.value = SonixSyncState(
            isRegistered = true,
            deviceId = "dev-1",
            deviceUid = "ltv_1",
            deviceCode = "PNL112233",
            deviceStatus = SonixDeviceStatus.ACTIVE,
            accessStatus = SonixAccessStatus.ACTIVE,
            accessAllowed = true,
            availableServers = listOf(SonixAssignedServer(id = "srv-panel-1", name = "SONIX VIP", region = "ME", priority = 1)),
            hasLoadedCatalog = true,
        )
        fakeSonixRepo.resolveHandler = { id ->
            assertEquals("srv-panel-1", id)
            Result.success(SonixResolvedServer(id = "srv-panel-1", name = "SONIX VIP", region = "ME", serverUrl = url))
        }

        val vm = trackVm(LoginViewModel(subscriptionRepository, fakeSonixRepo))
        vm.selectServerMode(SubscriptionOrigin.PANEL_SERVER)
        vm.selectPanelServer("srv-panel-1", "SONIX VIP")
        vm.setDisplayName("لوحة التحكم")
        vm.setUsername("demo")
        vm.setPassword("secret")
        vm.connect()

        val state = withTimeout(5_000) {
            vm.uiState.first { !it.isConnecting && (it.isSuccess || it.errorMessage != null) }
        }
        assertTrue("Expected PANEL_SERVER login success: ${state.errorMessage}", state.isSuccess)
        val saved = subscriptionRepository.getActiveSubscriptionOnce()!!
        assertEquals(SubscriptionOrigin.PANEL_SERVER, saved.origin)
        assertEquals("srv-panel-1", saved.panelServerId)
        assertEquals(1, database.channelDao().getLiveChannels(saved.id).first().size)
        assertEquals(1, database.channelDao().getMovies(saved.id).first().size)
        assertEquals(1, database.seriesDao().getSeries(saved.id).first().size)
    }

    // 12. Network timeout followed by successful retry works
    @Test
    fun `test 12 network timeout followed by successful retry succeeds`() = withUnconfinedMain {
        val shouldTimeout = AtomicBoolean(true)
        server.dispatcher = standardDispatcher()

        val timeoutClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                if (shouldTimeout.get()) {
                    throw SocketTimeoutException("Read timed out")
                }
                chain.proceed(chain.request())
            }
            .build()
        val localXtreamApi = XtreamApiService(timeoutClient)
        val localSubRepo = SubscriptionRepositoryImpl(
            context = context,
            database = database,
            subscriptionDao = database.subscriptionDao(),
            channelDao = database.channelDao(),
            seriesDao = database.seriesDao(),
            categoryDao = database.categoryDao(),
            epgDao = database.epgDao(),
            xtreamApi = localXtreamApi,
            okHttpClient = timeoutClient,
            xmltvParser = XmltvParser(),
            crypto = passThroughCrypto,
            prefs = prefs,
            sonixControlRepository = fakeSonixRepo,
        )

        val vm = trackVm(LoginViewModel(localSubRepo, fakeSonixRepo))
        try {
            vm.selectServerMode(SubscriptionOrigin.NORMAL_URL)
            vm.setDisplayName("Timeout Retry")
            vm.setServerUrl("http://${server.hostName}:${server.port}")
            vm.setUsername("demo")
            vm.setPassword("secret")
            vm.connect()

            val failedState = withTimeout(5_000) {
                vm.uiState.first { !it.isConnecting && it.errorMessage != null }
            }
            assertFalse(failedState.isSuccess)
            assertFalse(localSubRepo.hasAnySubscription())

            shouldTimeout.set(false)
            vm.connect()
            val okState = withTimeout(5_000) {
                vm.uiState.first { !it.isConnecting && it.isSuccess }
            }
            assertTrue(okState.isSuccess)
            val sub = localSubRepo.getActiveSubscriptionOnce()!!
            assertEquals(1, database.channelDao().getLiveChannels(sub.id).first().size)
        } finally {
            localSubRepo.shutdownForTesting()
        }
    }

    // 13. HTML response is NOT treated as empty list (throws XtreamParseException)
    @Test
    fun `test 13 HTML error page is rejected with XtreamParseException instead of emptyList`() = runTest {
        server.enqueue(MockResponse().setBody("<html><body><h1>502 Bad Gateway</h1></body></html>"))
        var error: Throwable? = null
        try {
            xtreamApi.fetchLiveStreams("http://${server.hostName}:${server.port}", "demo", "secret", 5)
        } catch (t: Throwable) {
            error = t
        }
        assertTrue("Expected XtreamParseException for HTML body, got $error", error is XtreamParseException)
    }

    // 14. Favorites and resume positions are preserved across sync
    @Test
    fun `test 14 favorites and resume positions are preserved across sync`() = withUnconfinedMain {
        server.dispatcher = standardDispatcher()
        val sub = subscriptionRepository.addOrUpdateXtreamSubscription(
            displayName = "Preserve State",
            serverUrl = "http://${server.hostName}:${server.port}",
            username = "demo",
            password = "secret",
            activate = true,
        ).getOrThrow()

        val live = database.channelDao().getLiveChannels(sub.id).first().first()
        val movie = database.channelDao().getMovies(sub.id).first().first()
        val series = database.seriesDao().getSeries(sub.id).first().first()
        database.channelDao().toggleFavorite(live.id)
        database.channelDao().updateResumePosition(movie.id, 420_000L)
        database.seriesDao().toggleFavorite(series.id)

        assertTrue(subscriptionRepository.syncSubscription(sub.id).isSuccess)

        val liveAfter = database.channelDao().getLiveChannels(sub.id).first().first()
        val movieAfter = database.channelDao().getMovies(sub.id).first().first()
        val seriesAfter = database.seriesDao().getSeries(sub.id).first().first()

        assertTrue(liveAfter.isFavorite)
        assertEquals(420_000L, movieAfter.resumePositionMs)
        assertTrue(seriesAfter.isFavorite)
    }

    // 15. HomeUiState cleanly separates loading, true empty, and sync error
    @Test
    fun `test 15 HomeUiState cleanly separates loading, true empty, and sync error and clears error on subscription switch`() = withUnconfinedMain {
        val activeSubFlow = MutableStateFlow<Subscription?>(
            Subscription(
                id = "sub-1",
                name = "Sub 1",
                serverUrl = "http://one.test",
                isActive = true,
                connectionStatus = SubscriptionStatus.CONNECTED,
            ),
        )
        val playlistFlow = MutableStateFlow(PlaylistInfo(subscriptionId = "sub-1", isLoading = true, statusMessage = "جارٍ التحميل..."))
        val fakeChannels = TestControlChannelRepository(playlistFlow)
        val fakeSubRepo = TestControlSubscriptionRepository(activeSubFlow, playlistFlow)

        val homeVm = trackVm(HomeViewModel(fakeChannels, fakeSubRepo, prefs))

        // 1) Loading state
        val loadingState = withTimeout(5_000) { homeVm.state.first { it.isLoading } }
        assertTrue(loadingState.isLoading)
        assertFalse(loadingState.isTrueEmpty)
        assertFalse(loadingState.isSyncError)
        assertNull(loadingState.error)

        // 2) Sync error state
        playlistFlow.value = PlaylistInfo(
            subscriptionId = "sub-1",
            isLoading = false,
            stage = SyncStage.FAILED,
            error = "فشل الاتصال بالسيرفر (500)",
        )
        val errorState = withTimeout(5_000) { homeVm.state.first { !it.isLoading && it.isSyncError } }
        assertFalse(errorState.isLoading)
        assertFalse(errorState.isTrueEmpty)
        assertTrue(errorState.isSyncError)
        assertEquals("فشل الاتصال بالسيرفر (500)", errorState.error)

        // 3) Switching subscription / completed sync clears old error -> true empty when no channels exist
        activeSubFlow.value = Subscription(
            id = "sub-2",
            name = "Sub 2",
            serverUrl = "http://two.test",
            isActive = true,
            connectionStatus = SubscriptionStatus.CONNECTED,
        )
        playlistFlow.value = PlaylistInfo(
            subscriptionId = "sub-2",
            isLoading = false,
            stage = SyncStage.COMPLETED,
            error = null,
        )
        val emptyState = withTimeout(5_000) { homeVm.state.first { it.activeSubscription?.id == "sub-2" && !it.isLoading } }
        assertFalse(emptyState.isLoading)
        assertTrue(emptyState.isTrueEmpty)
        assertFalse(emptyState.isSyncError)
        assertNull(emptyState.error)
    }

    // 16. ComposeTestRule test for LiquidTVApp + NavHost proving NeedsLogin -> Ready transition during sync does not destroy LoginViewModel or cancel task
    @Test
    fun `test 16 LiquidTVApp locks startDestination so NeedsLogin to Ready transition during sync keeps LoginViewModel alive`() {
        val gate = CountDownLatch(1)
        val liveStarted = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (path.contains("action=get_live_streams")) {
                    liveStarted.countDown()
                    gate.await(5, TimeUnit.SECONDS)
                }
                return standardDispatcher().dispatch(request)
            }
        }

        val syntheticActiveSub = MutableStateFlow<Subscription?>(null)
        val syntheticAllSubs = MutableStateFlow<List<Subscription>>(emptyList())

        val delegatingRepo = object : SubscriptionRepository by subscriptionRepository {
            override val allSubscriptions: Flow<List<Subscription>> = combine(
                subscriptionRepository.allSubscriptions,
                syntheticAllSubs,
            ) { real, synthetic -> if (real.isNotEmpty()) real else synthetic }

            override val activeSubscription: Flow<Subscription?> = combine(
                subscriptionRepository.activeSubscription,
                syntheticActiveSub,
            ) { real, synthetic -> real ?: synthetic }
        }

        val startupVm = trackVm(StartupViewModel(delegatingRepo, prefs, fakeSonixRepo))
        val updateVm = trackVm(AppUpdateViewModel(AppUpdateManager(context, okHttpClient, prefs), prefs))
        val loginFactoryCount = AtomicInteger(0)
        var capturedLoginVm: LoginViewModel? = null
        val homeVm = trackVm(HomeViewModel(channelRepository, subscriptionRepository, prefs))

        composeUsed = true
        composeRule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                LiquidTVTheme {
                    Box(Modifier.width(1280.dp).height(720.dp)) {
                        LiquidTVApp(
                            startupViewModel = startupVm,
                            updateViewModel = updateVm,
                            splashDurationMs = 50L,
                            loginViewModelProvider = {
                                viewModel {
                                    loginFactoryCount.incrementAndGet()
                                    LoginViewModel(subscriptionRepository, fakeSonixRepo).also { vm ->
                                        capturedLoginVm = vm
                                    }
                                }
                            },
                            homeViewModelProvider = { homeVm },
                        )
                    }
                }
            }
        }

        startupVm.markSplashFinished()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodes(hasTestTag("login_brand_title")).fetchSemanticsNodes().isNotEmpty()
        }
        val vm = requireNotNull(capturedLoginVm)

        // Start connect() while LoginScreen is mounted in NavHost
        vm.selectServerMode(SubscriptionOrigin.NORMAL_URL)
        vm.setDisplayName("NavHost Lock Test")
        vm.setServerUrl("http://${server.hostName}:${server.port}")
        vm.setUsername("demo")
        vm.setPassword("secret")
        vm.connect()

        assertTrue("LIVE request should be in flight", liveStarted.await(5, TimeUnit.SECONDS))

        // Force StartupViewModel gate transition NeedsLogin -> Ready MID-SYNC!
        val fakeReadySub = Subscription(
            id = "mid-sync-ready",
            name = "Mid Sync",
            serverUrl = "http://${server.hostName}:${server.port}",
            isActive = true,
            connectionStatus = SubscriptionStatus.CONNECTED,
        )
        syntheticAllSubs.value = listOf(fakeReadySub)
        syntheticActiveSub.value = fakeReadySub
        composeRule.waitUntil(timeoutMillis = 5_000) {
            startupVm.rootState.value.gate is AppStartupGate.Ready
        }
        composeRule.waitForIdle()

        // Verify NavHost did NOT rebuild or destroy LoginViewModel or navigate away mid-sync
        assertEquals("LoginViewModel must NOT be recreated on NeedsLogin -> Ready", 1, loginFactoryCount.get())
        assertTrue("LoginScreen must still be visible while sync is in progress", vm.uiState.value.isConnecting)
        composeRule.onNodeWithTag("login_brand_title").assertIsDisplayed()

        // Release server response and verify LoginScreen finishes and navigates cleanly to HomeScreen
        gate.countDown()
        try {
            composeRule.waitUntil(timeoutMillis = 5_000) {
                org.robolectric.shadows.ShadowLooper.idleMainLooper()
                vm.uiState.value.isSuccess || vm.uiState.value.errorMessage != null
            }
        } catch (t: Throwable) {
            throw AssertionError(
                "Timed out waiting for connect completion. uiState=${vm.uiState.value}, syncInfo=${runBlocking { subscriptionRepository.syncInfo.first() }}",
                t,
            )
        }
        assertTrue(
            "Expected login success after gate release, got error=${vm.uiState.value.errorMessage}, syncInfo=${runBlocking { subscriptionRepository.syncInfo.first() }}",
            vm.uiState.value.isSuccess,
        )
        composeRule.waitUntil(timeoutMillis = 5_000) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            composeRule.onAllNodes(hasTestTag("home_header_logo_block")).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(1, runBlocking { database.channelDao().getLiveChannels(subscriptionRepository.getActiveSubscriptionOnce()!!.id).first().size })
    }

    // 17. Real test cancelling LoginViewModel.connect() during active Xtream sync
    @Test
    fun `test 17 cancelling LoginViewModel connect during active Xtream sync propagates CancellationException while repository completes sync`() = withUnconfinedMain {
        val vodStarted = CountDownLatch(1)
        val vodGate = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (path.contains("action=get_vod_streams")) {
                    vodStarted.countDown()
                    vodGate.await(5, TimeUnit.SECONDS)
                }
                return standardDispatcher().dispatch(request)
            }
        }

        val vmStore = ViewModelStore()
        val vm = LoginViewModel(subscriptionRepository, fakeSonixRepo)
        val owner = object : androidx.lifecycle.ViewModelStoreOwner {
            override val viewModelStore: ViewModelStore = vmStore
        }
        androidx.lifecycle.ViewModelProvider(
            owner,
            object : androidx.lifecycle.ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T = vm as T
            },
        )[LoginViewModel::class.java]

        vm.selectServerMode(SubscriptionOrigin.NORMAL_URL)
        vm.setDisplayName("Active Sync Cancel")
        vm.setServerUrl("http://${server.hostName}:${server.port}")
        vm.setUsername("demo")
        vm.setPassword("secret")
        vm.connect()

        // Duplicate connect() call while active must be ignored
        vm.connect()

        // Wait until LIVE finished and MOVIE stream call is actively in flight
        assertTrue("VOD stream call should start", vodStarted.await(5, TimeUnit.SECONDS))
        assertTrue(vm.uiState.value.isConnecting)

        // Cancel LoginViewModel.connect() mid-sync by clearing ViewModelStore
        vmStore.clear()
        assertFalse("isConnecting must become false after connect() cancellation", vm.uiState.value.isConnecting)
        assertNull("Cancelled connect() must not set errorMessage", vm.uiState.value.errorMessage)
        assertFalse(vm.uiState.value.isSuccess)

        // Release server and confirm independent repository sync still completes all 3 sections
        vodGate.countDown()
        val sub = withTimeout(5_000) { subscriptionRepository.activeSubscription.first { it != null } }!!
        withTimeout(5_000) { subscriptionRepository.syncInfo.first { !it.isLoading && it.stage == SyncStage.COMPLETED } }

        assertEquals(1, database.channelDao().getLiveChannels(sub.id).first().size)
        assertEquals(1, database.channelDao().getMovies(sub.id).first().size)
        assertEquals(1, database.seriesDao().getSeries(sub.id).first().size)
    }

    // 18. ComposeTestRule test for HomeScreen proving sync error message + Retry button are shown on failure, and true-empty message is NOT shown instead
    @Test
    fun `test 18 HomeScreen shows sync error message and Retry button on failure without showing true empty message`() {
        val activeSubFlow = MutableStateFlow<Subscription?>(
            Subscription(
                id = "sub-err",
                name = "Failing Sub",
                serverUrl = "http://err.test",
                isActive = true,
                connectionStatus = SubscriptionStatus.ERROR,
                lastError = "تعذّر الاتصال بالخادم (HTTP 500)",
            ),
        )
        val playlistFlow = MutableStateFlow(
            PlaylistInfo(
                subscriptionId = "sub-err",
                name = "Failing Sub",
                isLoading = false,
                stage = SyncStage.FAILED,
                error = "تعذّر الاتصال بالخادم (HTTP 500)",
                failedSections = setOf(SyncSection.LIVE, SyncSection.MOVIE, SyncSection.SERIES),
            ),
        )
        val fakeChannels = TestControlChannelRepository(playlistFlow)
        val fakeSubRepo = TestControlSubscriptionRepository(activeSubFlow, playlistFlow)
        val homeVm = trackVm(HomeViewModel(fakeChannels, fakeSubRepo, prefs))

        composeUsed = true
        composeRule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                LiquidTVTheme {
                    Box(Modifier.width(1280.dp).height(720.dp)) {
                        HomeScreen(
                            viewModel = homeVm,
                            onChannelClick = { _, _ -> },
                            onCategoryClick = {},
                            onSeriesClick = {},
                            onSearchClick = {},
                            onSubscriptionsClick = {},
                        )
                    }
                }
            }
        }

        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodes(hasTestTag("home_sync_error_card")).fetchSemanticsNodes().isNotEmpty()
        }

        composeRule.onNodeWithTag("home_sync_error_card").assertIsDisplayed()
        composeRule.onNodeWithText("تعذّر الاتصال بالخادم (HTTP 500)").assertIsDisplayed()
        composeRule.onNodeWithText("إعادة المحاولة").assertIsDisplayed()
        composeRule.onAllNodesWithText("لا توجد قنوات محمّلة لهذا الاشتراك").fetchSemanticsNodes().also { nodes ->
            assertTrue("True empty message must NOT be shown on sync error", nodes.isEmpty())
        }
    }

    // 19. PANEL_SERVER test verifying updated server URL is resolved dynamically from control panel when retrying a failed section (LIVE)
    @Test
    fun `test 19 PANEL_SERVER retry dynamically resolves updated server URL from control panel when retrying failed LIVE section`() = withUnconfinedMain {
        val secondServer = MockWebServer()
        secondServer.start()
        try {
            val failFirstServerLive = AtomicBoolean(true)
            val resolvedFirstServerUrl = "http://${server.hostName}:${server.port}"
            val resolvedSecondServerUrl = "http://${secondServer.hostName}:${secondServer.port}"

            server.dispatcher = standardDispatcher(
                liveStatusCode = { if (failFirstServerLive.get()) 500 else 200 },
            )
            val secondServerActions = Collections.synchronizedList(mutableListOf<String>())
            secondServer.dispatcher = standardDispatcher(
                onRequest = { path ->
                    if (path.contains("action=")) secondServerActions.add(path)
                },
                portProvider = { secondServer.port },
                liveStreamsBody = {
                    """[{"num":1,"name":"Updated Panel Live","stream_id":999,"category_id":"10"}]"""
                },
            )

            val useSecondUrl = AtomicBoolean(false)
            fakeSonixRepo.mutableState.value = SonixSyncState(
                isRegistered = true,
                deviceId = "dev-1",
                deviceUid = "ltv_1",
                deviceCode = "PNL555",
                deviceStatus = SonixDeviceStatus.ACTIVE,
                accessStatus = SonixAccessStatus.ACTIVE,
                accessAllowed = true,
                availableServers = listOf(SonixAssignedServer(id = "srv-dyn", name = "Dynamic Panel", region = "ME", priority = 1)),
                hasLoadedCatalog = true,
            )
            fakeSonixRepo.resolveHandler = { id ->
                assertEquals("srv-dyn", id)
                val targetUrl = if (useSecondUrl.get()) resolvedSecondServerUrl else resolvedFirstServerUrl
                Result.success(SonixResolvedServer(id = "srv-dyn", name = "Dynamic Panel v2", region = "ME", serverUrl = targetUrl))
            }

            // Initial PANEL_SERVER login: MOVIE + SERIES succeed on server 1, LIVE fails with 500
            val vm = trackVm(LoginViewModel(subscriptionRepository, fakeSonixRepo))
            vm.selectServerMode(SubscriptionOrigin.PANEL_SERVER)
            vm.selectPanelServer("srv-dyn", "Dynamic Panel")
            vm.setDisplayName("Dynamic Panel Sub")
            vm.setUsername("demo")
            vm.setPassword("secret")
            vm.connect()

            val initialState = withTimeout(5_000) {
                vm.uiState.first { !it.isConnecting && (it.isSuccess || it.errorMessage != null) }
            }
            assertTrue(initialState.isSuccess)
            val sub = subscriptionRepository.getActiveSubscriptionOnce()!!
            assertEquals(resolvedFirstServerUrl, sub.serverUrl)
            assertEquals(0, database.channelDao().getLiveChannels(sub.id).first().size)
            assertEquals(1, database.channelDao().getMovies(sub.id).first().size)
            assertEquals(setOf(SyncSection.LIVE), subscriptionRepository.syncInfo.first().failedSections)

            // Control panel updates the server URL -> retry failed LIVE section
            useSecondUrl.set(true)
            val retryResult = subscriptionRepository.syncSubscription(sub.id)
            assertTrue("Retry using updated panel URL should succeed", retryResult.isSuccess)

            assertTrue("Updated panel server must receive get_live_streams", secondServerActions.any { it.contains("action=get_live_streams") })
            assertFalse("Updated panel server retry must NOT re-fetch VOD", secondServerActions.any { it.contains("action=get_vod_streams") })
            assertFalse("Updated panel server retry must NOT re-fetch SERIES", secondServerActions.any { it.contains("action=get_series") })

            val updatedSub = subscriptionRepository.getSubscriptionById(sub.id)!!
            assertEquals(resolvedSecondServerUrl, updatedSub.serverUrl)
            val updatedLive = database.channelDao().getLiveChannels(sub.id).first()
            assertEquals(1, updatedLive.size)
            assertEquals("Updated Panel Live", updatedLive[0].name)
        } finally {
            runCatching { secondServer.shutdown() }
        }
    }

    private class TestControlChannelRepository(
        private val playlistInfoFlow: MutableStateFlow<PlaylistInfo>,
        var refreshResult: Result<Unit> = Result.success(Unit),
    ) : ChannelRepository {
        override fun getAllChannels(): Flow<List<Channel>> = flowOf(emptyList())
        override fun getMovies(): Flow<List<Channel>> = flowOf(emptyList())
        override fun getSeries(): Flow<List<SeriesItem>> = flowOf(emptyList())
        override fun getSeriesById(seriesId: String): Flow<SeriesItem?> = flowOf(null)
        override fun getEpisodesForSeries(seriesId: String): Flow<List<EpisodeItem>> = flowOf(emptyList())
        override suspend fun loadSeriesDetails(seriesId: String): Result<Unit> = Result.success(Unit)
        override fun getFavoriteChannels(): Flow<List<Channel>> = flowOf(emptyList())
        override fun getRecentlyWatched(): Flow<List<Channel>> = flowOf(emptyList())
        override fun getChannelsByCategory(category: String, mediaType: MediaType): Flow<List<Channel>> = flowOf(emptyList())
        override fun getChannelsByLanguage(language: String): Flow<List<Channel>> = flowOf(emptyList())
        override fun getChannelsByCountry(country: String): Flow<List<Channel>> = flowOf(emptyList())
        override fun searchChannels(query: String): Flow<List<Channel>> = flowOf(emptyList())
        override fun searchSeries(query: String): Flow<List<SeriesItem>> = flowOf(emptyList())
        override fun getAllCategories(mediaType: MediaType): Flow<List<Category>> = flowOf(emptyList())
        override fun getAllLanguages(): Flow<List<Language>> = flowOf(emptyList())
        override fun getAllCountries(): Flow<List<Country>> = flowOf(emptyList())
        override fun getLockedCategoryNames(): Flow<Set<String>> = flowOf(emptySet())
        override suspend fun setCategoryLocked(categoryName: String, locked: Boolean) = Unit
        override suspend fun getChannelById(id: String): Channel? = null
        override suspend fun getEpisodeById(episodeId: String): EpisodeItem? = null
        override suspend fun toggleFavorite(channelId: String) = Unit
        override suspend fun toggleSeriesFavorite(seriesId: String) = Unit
        override suspend fun recordWatch(channelId: String, positionMs: Long, durationMs: Long) = Unit
        override suspend fun recordEpisodeWatch(episodeId: String, positionMs: Long, durationMs: Long) = Unit
        override suspend fun updateResumePosition(itemId: String, mediaType: MediaType, positionMs: Long) = Unit
        override fun observeChannelEpg(channel: Channel): Flow<ChannelEpgSummary> = flowOf(ChannelEpgSummary())
        override suspend fun fetchShortEpgIfNeeded(channel: Channel): ChannelEpgSummary = ChannelEpgSummary()
        override suspend fun refreshPlaylists(): Result<Unit> = refreshResult
        override suspend fun clearWatchHistory() = Unit
        override fun getPlaylistInfo(): Flow<PlaylistInfo> = playlistInfoFlow
    }

    private class TestControlSubscriptionRepository(
        override val activeSubscription: Flow<Subscription?>,
        override val syncInfo: Flow<PlaylistInfo>,
    ) : SubscriptionRepository {
        override val allSubscriptions: Flow<List<Subscription>> = flowOf(emptyList())
        override suspend fun getActiveSubscriptionOnce(): Subscription? = null
        override suspend fun getSubscriptionById(id: String): Subscription? = null
        override suspend fun hasAnySubscription(): Boolean = false
        override suspend fun addOrUpdateXtreamSubscription(
            existingId: String?,
            displayName: String,
            serverUrl: String,
            username: String,
            password: String,
            origin: SubscriptionOrigin,
            panelServerId: String?,
            panelServerName: String?,
            activate: Boolean,
        ): Result<Subscription> = Result.failure(UnsupportedOperationException())
        override suspend fun activateSubscription(subscriptionId: String): Result<Unit> = Result.success(Unit)
        override suspend fun syncSubscription(subscriptionId: String): Result<Unit> = Result.success(Unit)
        override suspend fun syncActiveSubscription(): Result<Unit> = Result.success(Unit)
        override suspend fun syncActiveEpg(): Result<Unit> = Result.success(Unit)
        override suspend fun deleteSubscription(subscriptionId: String): Result<Unit> = Result.success(Unit)
        override suspend fun getDecryptedXtreamPassword(subscriptionId: String): String? = null
    }
}
