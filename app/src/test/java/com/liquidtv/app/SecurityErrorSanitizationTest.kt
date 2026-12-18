package com.liquidtv.app

import android.content.Context
import android.provider.Settings
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.liquidtv.app.data.datastore.UserPreferencesDataStore
import com.liquidtv.app.data.epg.XmltvParser
import com.liquidtv.app.data.local.LiquidTVDatabase
import com.liquidtv.app.data.remote.AddonHttpStatusException
import com.liquidtv.app.data.remote.XtreamApiService
import com.liquidtv.app.data.remote.XtreamAuthException
import com.liquidtv.app.data.remote.XtreamAuthFailureReason
import com.liquidtv.app.data.remote.XtreamHttpException
import com.liquidtv.app.data.remote.XtreamNetworkException
import com.liquidtv.app.data.remote.XtreamNetworkFailureKind
import com.liquidtv.app.data.repository.ChannelRepositoryImpl
import com.liquidtv.app.data.repository.SubscriptionRepositoryImpl
import com.liquidtv.app.data.security.CredentialCrypto
import com.liquidtv.app.data.security.SafeErrorCategory
import com.liquidtv.app.data.security.SafeErrorHandler
import com.liquidtv.app.data.sonix.HttpSonixControlApi
import com.liquidtv.app.data.sonix.SonixAccessStatus
import com.liquidtv.app.data.sonix.SonixAssignedServer
import com.liquidtv.app.data.sonix.SonixDeviceIdentityStore
import com.liquidtv.app.data.sonix.SonixDeviceStatus
import com.liquidtv.app.data.sonix.SonixResolvedServer
import com.liquidtv.app.data.sonix.SonixControlRepositoryImpl
import com.liquidtv.app.data.sonix.SonixSyncState
import com.liquidtv.app.domain.model.SubscriptionOrigin
import com.liquidtv.app.ui.screens.home.HomeViewModel
import com.liquidtv.app.ui.screens.login.LoginViewModel
import com.liquidtv.app.ui.screens.settings.SettingsViewModel
import com.liquidtv.app.ui.screens.subscriptions.SubscriptionsViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@OptIn(ExperimentalCoroutinesApi::class)
class SecurityErrorSanitizationTest {

    private lateinit var context: Context
    private lateinit var server: MockWebServer
    private lateinit var database: LiquidTVDatabase
    private lateinit var prefs: UserPreferencesDataStore
    private lateinit var fakeSonixRepo: FakeSonixControlRepository
    private val testDispatcher = UnconfinedTestDispatcher()
    private val vmStore = ViewModelStore()
    private var vmSeq = 0

    private val passThroughCrypto = object : CredentialCrypto {
        override fun encrypt(plaintext: String): String = "enc:$plaintext"
        override fun decrypt(ciphertext: String): String = ciphertext.removePrefix("enc:")
    }

    private val createdRepos = mutableListOf<SubscriptionRepositoryImpl>()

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
        )["sec_vm_${vmSeq++}", vm::class.java]
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        context = ApplicationProvider.getApplicationContext()
        Settings.Secure.putString(
            context.contentResolver,
            Settings.Secure.ANDROID_ID,
            "robolectric-sec-device-id",
        )
        server = MockWebServer()
        server.start()
        database = Room.inMemoryDatabaseBuilder(context, LiquidTVDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        prefs = UserPreferencesDataStore(context)
        fakeSonixRepo = FakeSonixControlRepository(
            SonixSyncState(
                isRegistered = true,
                deviceId = "dev-sec",
                deviceUid = "uid-sec",
                deviceCode = "SNXSEC1",
                deviceStatus = SonixDeviceStatus.ACTIVE,
                accessStatus = SonixAccessStatus.ACTIVE,
                accessAllowed = true,
                hasLoadedCatalog = true,
                availableServers = listOf(
                    SonixAssignedServer(id = "srv-secret-1", name = "VIP Node", region = "ME"),
                ),
            ),
        )
    }

    @After
    fun tearDown() {
        vmStore.clear()
        createdRepos.forEach { it.shutdownForTesting() }
        testDispatcher.scheduler.advanceUntilIdle()
        database.close()
        server.shutdown()
        Dispatchers.resetMain()
    }

    private fun createClientWithFailure(interceptor: Interceptor? = null): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
        if (interceptor != null) {
            builder.addInterceptor(interceptor)
        }
        return builder.build()
    }

    private fun createRepos(okHttpClient: OkHttpClient): Pair<SubscriptionRepositoryImpl, ChannelRepositoryImpl> {
        val xtreamApi = XtreamApiService(okHttpClient)
        val subRepo = SubscriptionRepositoryImpl(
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
        createdRepos += subRepo
        val chRepo = ChannelRepositoryImpl(
            subscriptionDao = database.subscriptionDao(),
            channelDao = database.channelDao(),
            seriesDao = database.seriesDao(),
            categoryDao = database.categoryDao(),
            watchHistoryDao = database.watchHistoryDao(),
            epgDao = database.epgDao(),
            subscriptionRepository = subRepo,
            xtreamApi = xtreamApi,
            prefs = prefs,
        )
        return subRepo to chRepo
    }

    private fun assertNoInfrastructureLeaked(
        message: String?,
        vararg forbiddenTokens: String,
    ) {
        assertNotNull("Expected non-null error message", message)
        val text = message!!
        assertTrue("Expected safe Arabic error message, got: $text", SafeErrorHandler.isSafeUserMessage(text))
        val baselineForbidden = listOf(
            "seadtvyq1.live",
            "127.0.0.1",
            "10.0.0.5",
            "198.51.100.44",
            ":80",
            ":25461",
            ":8880",
            "Failed to connect",
            "Unable to resolve",
            "okhttp",
            "ConnectException",
            "UnknownHostException",
            "SocketTimeoutException",
            "player_api.php",
            "http://",
            "https://",
        )
        (baselineForbidden + forbiddenTokens.toList()).forEach { token ->
            assertFalse(
                "Sensitive token '$token' leaked in user-facing message: $text",
                text.contains(token, ignoreCase = true),
            )
        }
    }

    @Test
    fun `SafeErrorHandler maps connection DNS timeout TLS HTTP and unknown errors to safe Arabic messages`() {
        val connectErr = ConnectException("Failed to connect to seadtvyq1.live/127.0.0.1:80")
        assertEquals(SafeErrorHandler.MSG_CONNECTION_FAILED, SafeErrorHandler.toSafeMessage(connectErr))

        val dnsErr = UnknownHostException("Unable to resolve host \"internal-node.live\": No address associated with hostname")
        assertEquals(SafeErrorHandler.MSG_CONNECTION_FAILED, SafeErrorHandler.toSafeMessage(dnsErr))

        val timeoutErr = SocketTimeoutException("failed to connect to edge.example.tv/10.0.0.5 (port 25461) after 15000ms")
        assertEquals(SafeErrorHandler.MSG_TIMEOUT, SafeErrorHandler.toSafeMessage(timeoutErr))

        val tlsErr = SSLException("Hostname secret.iptv.net not verified")
        assertEquals(SafeErrorHandler.MSG_CONNECTION_FAILED, SafeErrorHandler.toSafeMessage(tlsErr))

        assertEquals(SafeErrorHandler.MSG_SERVER_UNAVAILABLE, SafeErrorHandler.toSafeMessage(XtreamHttpException(500)))
        assertEquals(SafeErrorHandler.MSG_SERVER_UNAVAILABLE, SafeErrorHandler.toSafeMessage(XtreamHttpException(503)))
        assertEquals(
            SafeErrorHandler.MSG_SERVER_UNAVAILABLE,
            SafeErrorHandler.toSafeMessage(AddonHttpStatusException(502, "Bad Gateway")),
        )
        assertEquals(SafeErrorHandler.MSG_INVALID_CREDENTIALS, SafeErrorHandler.toSafeMessage(XtreamHttpException(401)))

        assertEquals(
            SafeErrorHandler.MSG_INVALID_CREDENTIALS,
            SafeErrorHandler.toSafeMessage(
                XtreamAuthException(XtreamAuthFailureReason.INVALID_CREDENTIALS, "Invalid credentials"),
            ),
        )
        assertEquals(
            SafeErrorHandler.MSG_SUBSCRIPTION_EXPIRED,
            SafeErrorHandler.toSafeMessage(
                XtreamAuthException(XtreamAuthFailureReason.EXPIRED, "Account expired"),
            ),
        )
        assertEquals(
            SafeErrorHandler.MSG_ACCOUNT_SUSPENDED,
            SafeErrorHandler.toSafeMessage(
                XtreamAuthException(XtreamAuthFailureReason.SUSPENDED, "Account suspended"),
            ),
        )

        val unknownErr = RuntimeException("okhttp3.RealCall failed at http://198.51.100.44:8880/player_api.php?username=a&password=b")
        assertEquals(SafeErrorHandler.MSG_UNKNOWN, SafeErrorHandler.toSafeMessage(unknownErr))
    }

    @Test
    fun `SafeErrorHandler defense-in-depth blocks raw infra strings and preserves valid Arabic messages`() {
        assertFalse(SafeErrorHandler.isSafeUserMessage("Failed to connect to seadtvyq1.live/127.0.0.1:80"))
        assertFalse(SafeErrorHandler.isSafeUserMessage("تعذر الاتصال بـ seadtvyq1.live/127.0.0.1:80"))
        assertFalse(SafeErrorHandler.isSafeUserMessage("فشل عند http://198.51.100.44:8880/player_api.php"))
        assertFalse(SafeErrorHandler.isSafeUserMessage("server_not_assigned: srv-1"))
        assertFalse(SafeErrorHandler.isSafeUserMessage("تعذر الاتصال بـ internal-node.live (port 25461)"))

        assertTrue(SafeErrorHandler.isSafeUserMessage("فشل الاتصال بالسيرفر (500)"))
        assertTrue(SafeErrorHandler.isSafeUserMessage("تعذّر الاتصال بالخادم (HTTP 500)"))
        assertTrue(SafeErrorHandler.isSafeUserMessage("بيانات تسجيل الدخول غير صحيحة"))
        assertTrue(SafeErrorHandler.isSafeUserMessage("يجب أن يبدأ رابط الترجمة بـ http:// أو https://"))

        assertEquals(
            SafeErrorHandler.MSG_CONNECTION_FAILED,
            SafeErrorHandler.sanitizeUserMessage(
                "تعذر الاتصال بـ seadtvyq1.live/127.0.0.1:80",
                SafeErrorHandler.MSG_CONNECTION_FAILED,
            ),
        )
    }

    @Test
    fun `SafeErrorHandler formatDiagnostic emits structured codes without secrets or hosts`() {
        val err = ConnectException("Failed to connect to seadtvyq1.live/127.0.0.1:80")
        val diag = SafeErrorHandler.formatDiagnostic("xtream_login", err)
        assertTrue(diag.contains("op=xtream_login"))
        assertTrue(diag.contains("code=ERR_NET_CONNECT"))
        assertTrue(diag.contains("category=${SafeErrorCategory.NET_CONNECT.name}"))
        assertTrue(diag.contains("cause=ConnectException"))
        assertFalse(diag.contains("seadtvyq1.live"))
        assertFalse(diag.contains("127.0.0.1"))
        assertFalse(diag.contains(":80"))
        assertFalse(diag.contains("Failed to connect"))
    }

    @Test
    fun `PANEL_SERVER login hides host IP and port across connect DNS timeout and HTTP 5xx failures`() = runBlocking {
        val hiddenServerUrl = "http://seadtvyq1.live:25461"
        fakeSonixRepo.resolveHandler = {
            Result.success(
                SonixResolvedServer(
                    id = "srv-secret-1",
                    name = "VIP Node",
                    region = "ME",
                    serverUrl = hiddenServerUrl,
                ),
            )
        }

        val cases: List<Pair<Interceptor, String>> = listOf(
            Interceptor { throw ConnectException("Failed to connect to seadtvyq1.live/127.0.0.1:80") } to
                SafeErrorHandler.MSG_CONNECTION_FAILED,
            Interceptor { throw UnknownHostException("Unable to resolve host \"seadtvyq1.live\": No address associated with hostname") } to
                SafeErrorHandler.MSG_CONNECTION_FAILED,
            Interceptor { throw SocketTimeoutException("failed to connect to seadtvyq1.live/127.0.0.1 (port 25461) after 15000ms") } to
                SafeErrorHandler.MSG_TIMEOUT,
        )

        cases.forEach { (interceptor, expectedMessage) ->
            val (subRepo, _) = createRepos(createClientWithFailure(interceptor))
            val vm = trackVm(LoginViewModel(subRepo, fakeSonixRepo))
            vm.selectServerMode(SubscriptionOrigin.PANEL_SERVER)
            vm.selectPanelServer("srv-secret-1", "VIP Node")
            vm.setDisplayName("VIP Panel Test")
            vm.setUsername("demo")
            vm.setPassword("super-secret-pass")
            vm.connect()

            val state = withTimeout(5_000) {
                vm.uiState.first { !it.isConnecting && it.errorMessage != null }
            }
            assertEquals(expectedMessage, state.errorMessage)
            assertNoInfrastructureLeaked(state.errorMessage, "super-secret-pass", hiddenServerUrl)
        }

        // HTTP 502 from panel server URL
        server.enqueue(MockResponse().setResponseCode(502).setBody("Bad Gateway from 10.0.0.5"))
        fakeSonixRepo.resolveHandler = {
            Result.success(
                SonixResolvedServer(
                    id = "srv-secret-1",
                    name = "VIP Node",
                    region = "ME",
                    serverUrl = "http://${server.hostName}:${server.port}",
                ),
            )
        }
        val (httpSubRepo, _) = createRepos(createClientWithFailure())
        val httpVm = trackVm(LoginViewModel(httpSubRepo, fakeSonixRepo))
        httpVm.selectServerMode(SubscriptionOrigin.PANEL_SERVER)
        httpVm.selectPanelServer("srv-secret-1", "VIP Node")
        httpVm.setDisplayName("VIP Panel HTTP Test")
        httpVm.setUsername("demo")
        httpVm.setPassword("secret")
        httpVm.connect()

        val httpState = withTimeout(5_000) {
            httpVm.uiState.first { !it.isConnecting && it.errorMessage != null }
        }
        assertEquals(SafeErrorHandler.MSG_SERVER_UNAVAILABLE, httpState.errorMessage)
        assertNoInfrastructureLeaked(httpState.errorMessage, server.hostName, server.port.toString())
    }

    @Test
    fun `NORMAL_URL login sanitizes connection errors HTTP 500 and auth failures`() = runBlocking {
        // 1) Connection error with raw OkHttp host/IP/port message
        val connectClient = createClientWithFailure(
            Interceptor { throw ConnectException("Failed to connect to secret-normal.tv/198.51.100.44:8880") },
        )
        val (connectRepo, _) = createRepos(connectClient)
        val connectVm = trackVm(LoginViewModel(connectRepo, fakeSonixRepo))
        connectVm.selectServerMode(SubscriptionOrigin.NORMAL_URL)
        connectVm.setDisplayName("Normal Connect Test")
        connectVm.setServerUrl("http://secret-normal.tv:8880")
        connectVm.setUsername("demo")
        connectVm.setPassword("pass123")
        connectVm.connect()

        val connectState = withTimeout(5_000) {
            connectVm.uiState.first { !it.isConnecting && it.errorMessage != null }
        }
        assertEquals(SafeErrorHandler.MSG_CONNECTION_FAILED, connectState.errorMessage)
        assertNoInfrastructureLeaked(connectState.errorMessage, "secret-normal.tv", "pass123")

        // 2) HTTP 500 and Auth rejection from MockWebServer
        server.enqueue(MockResponse().setResponseCode(500).setBody("Internal failure"))
        val (httpRepo, _) = createRepos(createClientWithFailure())
        val httpVm = trackVm(LoginViewModel(httpRepo, fakeSonixRepo))
        httpVm.selectServerMode(SubscriptionOrigin.NORMAL_URL)
        httpVm.setDisplayName("Normal HTTP Test")
        httpVm.setServerUrl("http://${server.hostName}:${server.port}")
        httpVm.setUsername("demo")
        httpVm.setPassword("pass123")
        httpVm.connect()

        val httpState = withTimeout(5_000) {
            httpVm.uiState.first { !it.isConnecting && it.errorMessage != null }
        }
        assertEquals(SafeErrorHandler.MSG_SERVER_UNAVAILABLE, httpState.errorMessage)
        assertNoInfrastructureLeaked(httpState.errorMessage, server.hostName, server.port.toString())

        server.enqueue(
            MockResponse().setBody("""{"user_info":{"username":"bad","status":"Active","auth":0}}"""),
        )
        httpVm.setUsername("bad")
        httpVm.setPassword("wrong-secret")
        httpVm.connect()

        val authState = withTimeout(5_000) {
            httpVm.uiState.first { !it.isConnecting && it.errorMessage == SafeErrorHandler.MSG_INVALID_CREDENTIALS }
        }
        assertEquals(SafeErrorHandler.MSG_INVALID_CREDENTIALS, authState.errorMessage)
        assertNoInfrastructureLeaked(authState.errorMessage, "wrong-secret", server.hostName)
    }

    @Test
    fun `panel API connection failure does not expose Supabase or panel host details`() = runBlocking {
        val failingPanelClient = createClientWithFailure(
            Interceptor { throw ConnectException("Failed to connect to panel-private.supabase.co/127.0.0.1:443") },
        )
        val panelApi = HttpSonixControlApi(
            okHttpClient = failingPanelClient,
            baseUrl = "https://panel-private.supabase.co",
            anonKey = "anon-test-key",
        )
        val sonixRepo = SonixControlRepositoryImpl(
            context = context,
            api = panelApi,
            identityStore = SonixDeviceIdentityStore(context, passThroughCrypto),
        )

        val catalogRes = sonixRepo.refreshAvailableServers(forceSync = true)
        assertTrue(catalogRes.isFailure)
        val catalogErr = catalogRes.exceptionOrNull()?.message
        assertEquals(SafeErrorHandler.MSG_SERVER_UNAVAILABLE, catalogErr)
        assertNoInfrastructureLeaked(catalogErr, "panel-private.supabase.co", ":443")

        val resolveRes = sonixRepo.resolveAssignedServer("srv-secret-1")
        assertTrue(resolveRes.isFailure)
        assertNoInfrastructureLeaked(resolveRes.exceptionOrNull()?.message, "panel-private.supabase.co", ":443")
    }

    @Test
    fun `sync and refresh failures on PANEL_SERVER and NORMAL_URL never leak infra to Subscriptions Home or Settings`() = runBlocking {
        // Seed an active PANEL_SERVER subscription that previously succeeded, then inject a raw ConnectException on sync
        server.enqueue(
            MockResponse().setBody(
                """{"user_info":{"username":"demo","status":"Active","auth":1,"exp_date":"1893456000","max_connections":"2"},"server_info":{"url":"seadtvyq1.live","port":"${server.port}","server_protocol":"http"}}""",
            ),
        )
        // Return 200 empty arrays for categories/streams so initial save + sync succeeds cleanly
        repeat(6) { server.enqueue(MockResponse().setBody("[]")) }
        server.enqueue(MockResponse().setResponseCode(404)) // epg

        fakeSonixRepo.resolveHandler = {
            Result.success(
                SonixResolvedServer(
                    id = "srv-secret-1",
                    name = "VIP Node",
                    region = "ME",
                    serverUrl = "http://${server.hostName}:${server.port}",
                ),
            )
        }

        val (seedRepo, _) = createRepos(createClientWithFailure())
        val seedRes = seedRepo.addOrUpdateXtreamSubscription(
            existingId = null,
            displayName = "اشتراك اللوحة",
            serverUrl = "http://${server.hostName}:${server.port}",
            username = "demo",
            password = "secret",
            origin = SubscriptionOrigin.PANEL_SERVER,
            panelServerId = "srv-secret-1",
            panelServerName = "VIP Node",
            activate = true,
        )
        assertTrue("Expected initial subscription seed to succeed", seedRes.isSuccess)
        val subId = seedRes.getOrThrow().id

        // Now recreate repos with an interceptor simulating raw OkHttp infrastructure leakage during sync/refresh
        val leakClient = createClientWithFailure(
            Interceptor { throw ConnectException("Failed to connect to seadtvyq1.live/127.0.0.1:80") },
        )
        val (failingSubRepo, failingChannelRepo) = createRepos(leakClient)

        val syncRes = failingSubRepo.syncSubscription(subId)
        assertTrue(syncRes.isFailure)
        val syncErr = syncRes.exceptionOrNull()?.message
        assertEquals(SafeErrorHandler.MSG_CONNECTION_FAILED, syncErr)
        assertNoInfrastructureLeaked(syncErr)

        val persistedEntity = database.subscriptionDao().getAllSubscriptionsOnce().first { it.id == subId }
        assertNoInfrastructureLeaked(persistedEntity.lastError)

        val subsVm = trackVm(SubscriptionsViewModel(failingSubRepo, fakeSonixRepo))
        val homeVm = trackVm(HomeViewModel(failingChannelRepo, failingSubRepo, prefs))
        val settingsVm = trackVm(SettingsViewModel(context, prefs, failingChannelRepo, failingSubRepo, fakeSonixRepo))

        val homeCollect = launch { homeVm.uiState.collect { } }
        val subsCollect = launch { subsVm.uiState.collect { } }
        val settingsCollect = launch { settingsVm.uiState.collect { } }

        subsVm.sync(subId)
        homeVm.refreshPlaylists()
        settingsVm.refreshPlaylists()

        val subsState = withTimeout(5_000) {
            subsVm.uiState.first { it.busySubscriptionId == null && it.error != null }
        }
        assertEquals(SafeErrorHandler.MSG_CONNECTION_FAILED, subsState.error)
        assertNoInfrastructureLeaked(subsState.error)

        val homeState = withTimeout(5_000) {
            homeVm.uiState.first { !it.isLoading && it.error != null }
        }
        assertEquals(SafeErrorHandler.MSG_CONNECTION_FAILED, homeState.error)
        assertNoInfrastructureLeaked(homeState.error)

        val settingsState = withTimeout(5_000) {
            settingsVm.uiState.first { !it.isRefreshing && it.error != null }
        }
        assertEquals(SafeErrorHandler.MSG_CONNECTION_FAILED, settingsState.error)
        assertNoInfrastructureLeaked(settingsState.error)

        homeCollect.cancel()
        subsCollect.cancel()
        settingsCollect.cancel()
    }

    @Test
    fun `XtreamNetworkException wraps IOException without exposing raw cause or host details`() {
        val raw = IOException("Failed to connect to seadtvyq1.live/127.0.0.1:80")
        val wrapped = XtreamNetworkException(
            kind = XtreamNetworkFailureKind.CONNECT,
            rootCauseType = raw::class.java.simpleName,
            message = SafeErrorHandler.MSG_CONNECTION_FAILED,
        )
        assertEquals(SafeErrorHandler.MSG_CONNECTION_FAILED, wrapped.message)
        assertEquals(null, wrapped.cause)
        assertNoInfrastructureLeaked(wrapped.message)
        assertEquals(SafeErrorHandler.MSG_CONNECTION_FAILED, SafeErrorHandler.toSafeMessage(wrapped))
    }
}
