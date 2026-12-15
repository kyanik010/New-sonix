package com.liquidtv.app

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.liquidtv.app.data.datastore.UserPreferencesDataStore
import com.liquidtv.app.data.epg.XmltvParser
import com.liquidtv.app.data.local.LiquidTVDatabase
import com.liquidtv.app.data.remote.XtreamApiService
import com.liquidtv.app.data.repository.ChannelRepositoryImpl
import com.liquidtv.app.data.repository.SubscriptionRepositoryImpl
import com.liquidtv.app.data.security.CredentialCrypto
import com.liquidtv.app.domain.model.Category
import com.liquidtv.app.domain.model.Channel
import com.liquidtv.app.domain.model.ChannelEpgSummary
import com.liquidtv.app.domain.model.Country
import com.liquidtv.app.domain.model.EpisodeItem
import com.liquidtv.app.domain.model.Language
import com.liquidtv.app.domain.model.MediaType
import com.liquidtv.app.domain.model.PlaylistInfo
import com.liquidtv.app.domain.model.SeriesItem
import com.liquidtv.app.domain.model.SortOrder
import com.liquidtv.app.domain.model.SubscriptionOrigin
import com.liquidtv.app.domain.repository.ChannelRepository
import com.liquidtv.app.ui.screens.livetv.LiveTVScreen
import com.liquidtv.app.ui.screens.livetv.LiveTVViewModel
import com.liquidtv.app.ui.theme.LiquidTVTheme
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ProviderOrderingTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var context: Context
    private lateinit var server: MockWebServer
    private lateinit var okHttp: OkHttpClient
    private lateinit var prefs: UserPreferencesDataStore
    private val vmStore = ViewModelStore()
    private var vmSeq = 0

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
        override fun encrypt(plaintext: String): String = plaintext
        override fun decrypt(ciphertext: String): String = ciphertext
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        server = MockWebServer()
        server.start()
        okHttp = OkHttpClient()
        prefs = UserPreferencesDataStore(context)
    }

    @After
    fun tearDown() {
        vmStore.clear()
        server.shutdown()
    }

    @Test
    fun `Xtream sync, Room persistence, and reopen preserve exact provider category and item order`() = runTest {
        var version = 1
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.contains("action=get_live_categories") -> MockResponse().setBody(
                        if (version == 1) {
                            """
                            [
                              {"category_id":"c_z","category_name":"Zeta News"},
                              {"category_id":"c_a","category_name":"Alpha Sports"},
                              {"category_id":"c_m","category_name":"Middle Kids"}
                            ]
                            """.trimIndent()
                        } else {
                            """
                            [
                              {"category_id":"c_m","category_name":"Middle Kids"},
                              {"category_id":"c_z","category_name":"Zeta News"},
                              {"category_id":"c_a","category_name":"Alpha Sports"}
                            ]
                            """.trimIndent()
                        },
                    )
                    path.contains("action=get_live_streams") -> MockResponse().setBody(
                        if (version == 1) {
                            // Deliberately non-alphabetical AND non-numeric `num` order
                            """
                            [
                              {"num":900,"name":"Zulu One","stream_id":101,"category_id":"c_z"},
                              {"num":1,"name":"Bravo Three","stream_id":102,"category_id":"c_a"},
                              {"num":50,"name":"Alpha Two","stream_id":103,"category_id":"c_a"},
                              {"num":200,"name":"Echo Kid","stream_id":104,"category_id":"c_m"},
                              {"num":5,"name":"Delta Four","stream_id":105,"category_id":"c_a"}
                            ]
                            """.trimIndent()
                        } else {
                            """
                            [
                              {"num":5,"name":"Delta Four","stream_id":105,"category_id":"c_a"},
                              {"num":200,"name":"Echo Kid","stream_id":104,"category_id":"c_m"},
                              {"num":900,"name":"Zulu One","stream_id":101,"category_id":"c_z"},
                              {"num":50,"name":"Alpha Two","stream_id":103,"category_id":"c_a"},
                              {"num":1,"name":"Bravo Three","stream_id":102,"category_id":"c_a"}
                            ]
                            """.trimIndent()
                        },
                    )
                    path.contains("action=get_vod_categories") -> MockResponse().setBody(
                        """
                        [
                          {"category_id":"m_z","category_name":"Zeta Movies"},
                          {"category_id":"m_a","category_name":"Alpha Movies"}
                        ]
                        """.trimIndent(),
                    )
                    path.contains("action=get_vod_streams") -> MockResponse().setBody(
                        """
                        [
                          {"name":"Zebra Film","stream_id":201,"category_id":"m_z","container_extension":"mp4"},
                          {"name":"Charlie Film","stream_id":202,"category_id":"m_a","container_extension":"mp4"},
                          {"name":"Alpha Film","stream_id":203,"category_id":"m_a","container_extension":"mp4"}
                        ]
                        """.trimIndent(),
                    )
                    path.contains("action=get_series_categories") -> MockResponse().setBody(
                        """
                        [
                          {"category_id":"s_z","category_name":"Zeta Series"},
                          {"category_id":"s_a","category_name":"Alpha Series"}
                        ]
                        """.trimIndent(),
                    )
                    path.contains("action=get_series") -> MockResponse().setBody(
                        """
                        [
                          {"series_id":301,"name":"Omega Show","category_id":"s_z"},
                          {"series_id":302,"name":"Bravo Show","category_id":"s_a"},
                          {"series_id":303,"name":"Alpha Show","category_id":"s_a"}
                        ]
                        """.trimIndent(),
                    )
                    path.contains("player_api.php") && !path.contains("action=") -> MockResponse().setBody(
                        """{"user_info":{"username":"demo","status":"Active","auth":1},"server_info":{"url":"localhost","port":"${server.port}","server_protocol":"http"}}""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val dbFile = File(context.cacheDir, "provider_order_test_${System.currentTimeMillis()}.db")
        fun openDb(): LiquidTVDatabase =
            Room.databaseBuilder(context, LiquidTVDatabase::class.java, dbFile.absolutePath)
                .addMigrations(
                    LiquidTVDatabase.MIGRATION_1_2,
                    LiquidTVDatabase.MIGRATION_2_3,
                    LiquidTVDatabase.MIGRATION_3_4,
                    LiquidTVDatabase.MIGRATION_4_5,
                )
                .allowMainThreadQueries()
                .build()

        var db = openDb()
        fun createRepos(database: LiquidTVDatabase): Pair<SubscriptionRepositoryImpl, ChannelRepositoryImpl> {
            val subRepo = SubscriptionRepositoryImpl(
                context = context,
                database = database,
                subscriptionDao = database.subscriptionDao(),
                channelDao = database.channelDao(),
                seriesDao = database.seriesDao(),
                categoryDao = database.categoryDao(),
                epgDao = database.epgDao(),
                xtreamApi = XtreamApiService(okHttp),
                okHttpClient = okHttp,
                xmltvParser = XmltvParser(),
                crypto = passThroughCrypto,
                prefs = prefs,
                sonixControlRepository = FakeSonixControlRepository(),
            )
            val channelRepo = ChannelRepositoryImpl(
                subscriptionDao = database.subscriptionDao(),
                channelDao = database.channelDao(),
                seriesDao = database.seriesDao(),
                categoryDao = database.categoryDao(),
                watchHistoryDao = database.watchHistoryDao(),
                epgDao = database.epgDao(),
                subscriptionRepository = subRepo,
                xtreamApi = XtreamApiService(okHttp),
                prefs = prefs,
            )
            return subRepo to channelRepo
        }

        val (subRepo1, channelRepo1) = createRepos(db)
        val baseUrl = "http://${server.hostName}:${server.port}"
        val sub = subRepo1.addOrUpdateXtreamSubscription(
            existingId = null,
            displayName = "OrderProvider",
            serverUrl = baseUrl,
            username = "demo",
            password = "secret",
            origin = SubscriptionOrigin.NORMAL_URL,
            activate = true,
        ).getOrThrow()

        // 1. Live TV categories: exact API order (Zeta News has 1 channel, Alpha Sports has 3, Middle Kids has 1 -> NOT sorted by count or alphabet)
        assertEquals(
            listOf("Zeta News", "Alpha Sports", "Middle Kids"),
            channelRepo1.getAllCategories(MediaType.LIVE).first().map { it.name },
        )
        // 2. Live channels overall & within category: exact API arrival order (ignores `num` and `name`)
        assertEquals(
            listOf("Zulu One", "Bravo Three", "Alpha Two", "Echo Kid", "Delta Four"),
            channelRepo1.getAllChannels().first().map { it.name },
        )
        assertEquals(
            listOf("Bravo Three", "Alpha Two", "Delta Four"),
            channelRepo1.getChannelsByCategory("Alpha Sports", MediaType.LIVE).first().map { it.name },
        )

        // 3. Movie categories & movies: exact API order (Zeta Movies has 1, Alpha Movies has 2)
        assertEquals(
            listOf("Zeta Movies", "Alpha Movies"),
            channelRepo1.getAllCategories(MediaType.MOVIE).first().map { it.name },
        )
        assertEquals(
            listOf("Zebra Film", "Charlie Film", "Alpha Film"),
            channelRepo1.getMovies().first().map { it.name },
        )

        // 4. Series categories & series: exact API order
        assertEquals(
            listOf("Zeta Series", "Alpha Series"),
            channelRepo1.getAllCategories(MediaType.SERIES_EPISODE).first().map { it.name },
        )
        assertEquals(
            listOf("Omega Show", "Bravo Show", "Alpha Show"),
            channelRepo1.getSeries().first().map { it.name },
        )

        // Mark a favorite before re-sync and reopen
        val bravoChannel = channelRepo1.getAllChannels().first().first { it.name == "Bravo Three" }
        channelRepo1.toggleFavorite(bravoChannel.id)

        // 5. Simulate app restart by closing and reopening DB
        subRepo1.shutdownForTesting()
        db.close()
        db = openDb()
        val (subRepo2, channelRepo2) = createRepos(db)
        try {
            assertEquals(
                listOf("Zeta News", "Alpha Sports", "Middle Kids"),
                channelRepo2.getAllCategories(MediaType.LIVE).first().map { it.name },
            )
            assertEquals(
                listOf("Zulu One", "Bravo Three", "Alpha Two", "Echo Kid", "Delta Four"),
                channelRepo2.getAllChannels().first().map { it.name },
            )

            // 6. Re-sync with reordered provider payload; verify new provider order AND preserved favorite
            version = 2
            assertTrue(subRepo2.syncSubscription(sub.id).isSuccess)
            assertEquals(
                listOf("Middle Kids", "Zeta News", "Alpha Sports"),
                channelRepo2.getAllCategories(MediaType.LIVE).first().map { it.name },
            )
            val resyncedChannels = channelRepo2.getAllChannels().first()
            assertEquals(
                listOf("Delta Four", "Echo Kid", "Zulu One", "Alpha Two", "Bravo Three"),
                resyncedChannels.map { it.name },
            )
            assertTrue(resyncedChannels.first { it.name == "Bravo Three" }.isFavorite)
        } finally {
            subRepo2.shutdownForTesting()
            db.close()
            dbFile.delete()
        }
    }

    @Test
    fun `MIGRATION_3_4 preserves existing v3 subscriptions, categories, channels, series, and history`() = runTest {
        val dbFile = File(context.cacheDir, "migration_v3_v4_test_${System.currentTimeMillis()}.db")
        val v3Helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbFile.absolutePath)
                .callback(
                    object : SupportSQLiteOpenHelper.Callback(3) {
                        override fun onCreate(db: SupportSQLiteDatabase) {
                            db.execSQL(
                                """
                                CREATE TABLE IF NOT EXISTS `subscriptions` (
                                    `id` TEXT NOT NULL, `name` TEXT NOT NULL, `type` TEXT NOT NULL,
                                    `origin` TEXT NOT NULL, `serverUrl` TEXT NOT NULL, `panelServerId` TEXT,
                                    `panelServerName` TEXT, `username` TEXT, `encryptedPassword` TEXT,
                                    `xmltvUrl` TEXT, `isActive` INTEGER NOT NULL, `connectionStatus` TEXT NOT NULL,
                                    `lastError` TEXT, `accountStatus` TEXT, `expDateEpochSec` INTEGER,
                                    `maxConnections` INTEGER, `activeConnections` INTEGER, `isTrial` INTEGER,
                                    `lastSyncedAt` INTEGER, `createdAt` INTEGER NOT NULL,
                                    PRIMARY KEY(`id`)
                                )
                                """.trimIndent(),
                            )
                            db.execSQL(
                                """
                                CREATE TABLE IF NOT EXISTS `channels` (
                                    `id` TEXT NOT NULL, `subscriptionId` TEXT NOT NULL, `externalId` TEXT, `mediaType` TEXT NOT NULL,
                                    `name` TEXT NOT NULL, `streamUrl` TEXT NOT NULL, `logoUrl` TEXT, `groupTitle` TEXT,
                                    `categoryId` TEXT, `tvgId` TEXT, `tvgName` TEXT, `country` TEXT, `language` TEXT,
                                    `channelNumber` INTEGER, `httpHeadersJson` TEXT, `containerExtension` TEXT,
                                    `plot` TEXT, `rating` TEXT, `releaseYear` TEXT, `durationSec` INTEGER,
                                    `resumePositionMs` INTEGER NOT NULL, `isFavorite` INTEGER NOT NULL,
                                    `lastWatchedAt` INTEGER, `addedAt` INTEGER NOT NULL,
                                    PRIMARY KEY(`id`),
                                    FOREIGN KEY(`subscriptionId`) REFERENCES `subscriptions`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                                )
                                """.trimIndent(),
                            )
                            db.execSQL(
                                """
                                CREATE TABLE IF NOT EXISTS `series` (
                                    `id` TEXT NOT NULL, `subscriptionId` TEXT NOT NULL, `externalSeriesId` TEXT NOT NULL,
                                    `name` TEXT NOT NULL, `coverUrl` TEXT, `categoryId` TEXT, `categoryName` TEXT,
                                    `plot` TEXT, `cast` TEXT, `director` TEXT, `genre` TEXT, `releaseDate` TEXT,
                                    `rating` TEXT, `lastModified` INTEGER, `isFavorite` INTEGER NOT NULL,
                                    `lastWatchedAt` INTEGER, `addedAt` INTEGER NOT NULL,
                                    PRIMARY KEY(`id`),
                                    FOREIGN KEY(`subscriptionId`) REFERENCES `subscriptions`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                                )
                                """.trimIndent(),
                            )
                            db.execSQL(
                                """
                                CREATE TABLE IF NOT EXISTS `episodes` (
                                    `id` TEXT NOT NULL, `subscriptionId` TEXT NOT NULL, `seriesId` TEXT NOT NULL,
                                    `externalEpisodeId` TEXT NOT NULL, `seasonNumber` INTEGER NOT NULL, `episodeNumber` INTEGER NOT NULL,
                                    `title` TEXT NOT NULL, `streamUrl` TEXT NOT NULL, `containerExtension` TEXT,
                                    `plot` TEXT, `durationSec` INTEGER, `coverUrl` TEXT, `lastWatchedAt` INTEGER,
                                    `resumePositionMs` INTEGER NOT NULL,
                                    PRIMARY KEY(`id`),
                                    FOREIGN KEY(`subscriptionId`) REFERENCES `subscriptions`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE,
                                    FOREIGN KEY(`seriesId`) REFERENCES `series`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                                )
                                """.trimIndent(),
                            )
                            db.execSQL(
                                """
                                CREATE TABLE IF NOT EXISTS `categories` (
                                    `id` TEXT NOT NULL, `subscriptionId` TEXT NOT NULL, `externalCategoryId` TEXT,
                                    `contentType` TEXT NOT NULL, `name` TEXT NOT NULL, `sortOrder` INTEGER NOT NULL,
                                    `isLocked` INTEGER NOT NULL,
                                    PRIMARY KEY(`id`),
                                    FOREIGN KEY(`subscriptionId`) REFERENCES `subscriptions`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                                )
                                """.trimIndent(),
                            )
                            db.execSQL(
                                """
                                CREATE TABLE IF NOT EXISTS `watch_history` (
                                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                                    `subscriptionId` TEXT NOT NULL DEFAULT '',
                                    `channelId` TEXT NOT NULL,
                                    `channelName` TEXT NOT NULL,
                                    `mediaType` TEXT NOT NULL DEFAULT 'LIVE',
                                    `positionMs` INTEGER NOT NULL DEFAULT 0,
                                    `durationMs` INTEGER NOT NULL DEFAULT 0,
                                    `watchedAt` INTEGER NOT NULL
                                )
                                """.trimIndent(),
                            )
                            db.execSQL(
                                """
                                CREATE TABLE IF NOT EXISTS `epg_programs` (
                                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                                    `subscriptionId` TEXT NOT NULL, `channelTvgId` TEXT NOT NULL,
                                    `title` TEXT NOT NULL, `description` TEXT,
                                    `startTimeMs` INTEGER NOT NULL, `endTimeMs` INTEGER NOT NULL, `category` TEXT,
                                    FOREIGN KEY(`subscriptionId`) REFERENCES `subscriptions`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                                )
                                """.trimIndent(),
                            )
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_channels_subscriptionId` ON `channels` (`subscriptionId`)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_channels_subscriptionId_mediaType` ON `channels` (`subscriptionId`, `mediaType`)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_channels_subscriptionId_groupTitle` ON `channels` (`subscriptionId`, `groupTitle`)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_channels_subscriptionId_isFavorite` ON `channels` (`subscriptionId`, `isFavorite`)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_channels_subscriptionId_tvgId` ON `channels` (`subscriptionId`, `tvgId`)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_channels_subscriptionId_name` ON `channels` (`subscriptionId`, `name`)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_series_subscriptionId` ON `series` (`subscriptionId`)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_series_subscriptionId_categoryName` ON `series` (`subscriptionId`, `categoryName`)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_series_subscriptionId_isFavorite` ON `series` (`subscriptionId`, `isFavorite`)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_series_subscriptionId_name` ON `series` (`subscriptionId`, `name`)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_episodes_subscriptionId` ON `episodes` (`subscriptionId`)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_episodes_seriesId_seasonNumber_episodeNumber` ON `episodes` (`seriesId`, `seasonNumber`, `episodeNumber`)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_categories_subscriptionId_contentType` ON `categories` (`subscriptionId`, `contentType`)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_watch_history_subscriptionId_watchedAt` ON `watch_history` (`subscriptionId`, `watchedAt`)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_watch_history_channelId` ON `watch_history` (`channelId`)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_epg_programs_subscriptionId_channelTvgId_startTimeMs_endTimeMs` ON `epg_programs` (`subscriptionId`, `channelTvgId`, `startTimeMs`, `endTimeMs`)")

                            db.execSQL(
                                "INSERT INTO subscriptions (id, name, type, origin, serverUrl, username, encryptedPassword, isActive, connectionStatus, createdAt) VALUES ('sub-1', 'My IPTV', 'XTREAM', 'NORMAL_URL', 'http://xt.host', 'user1', 'enc-pass', 1, 'CONNECTED', 1000)",
                            )
                            db.execSQL(
                                "INSERT INTO categories (id, subscriptionId, externalCategoryId, contentType, name, sortOrder, isLocked) VALUES ('cat-1', 'sub-1', '10', 'LIVE', 'Sports', 0, 0)",
                            )
                            db.execSQL(
                                "INSERT INTO channels (id, subscriptionId, externalId, mediaType, name, streamUrl, groupTitle, categoryId, channelNumber, resumePositionMs, isFavorite, addedAt) VALUES ('ch-1', 'sub-1', '100', 'LIVE', 'Existing Ch', 'http://xt.host/live/100.ts', 'Sports', '10', 1, 5500, 1, 1000)",
                            )
                            db.execSQL(
                                "INSERT INTO series (id, subscriptionId, externalSeriesId, name, categoryId, categoryName, isFavorite, addedAt) VALUES ('sr-1', 'sub-1', '200', 'Existing Series', '20', 'Drama', 1, 1000)",
                            )
                        }
                        override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                    },
                )
                .build(),
        )
        v3Helper.writableDatabase.close()
        v3Helper.close()

        val migratedDb = Room.databaseBuilder(context, LiquidTVDatabase::class.java, dbFile.absolutePath)
            .addMigrations(
                LiquidTVDatabase.MIGRATION_1_2,
                LiquidTVDatabase.MIGRATION_2_3,
                LiquidTVDatabase.MIGRATION_3_4,
                LiquidTVDatabase.MIGRATION_4_5,
            )
            .allowMainThreadQueries()
            .build()

        val channels = migratedDb.channelDao().getLiveChannels("sub-1").first()
        assertEquals(1, channels.size)
        assertEquals("Existing Ch", channels[0].name)
        assertTrue(channels[0].isFavorite)
        assertEquals(5500L, channels[0].resumePositionMs)
        assertEquals(0, channels[0].sourceOrder)

        val series = migratedDb.seriesDao().getSeries("sub-1").first()
        assertEquals(1, series.size)
        assertEquals("Existing Series", series[0].name)
        assertEquals(0, series[0].sourceOrder)

        assertEquals(1, migratedDb.categoryDao().getCategories("sub-1", "LIVE").first().size)

        migratedDb.close()
        dbFile.delete()
    }

    @Test
    fun `LiveTVViewModel and LiveTVScreen default to provider order, support manual sort, and restore provider order`() {
        val channels = listOf(
            Channel(
                id = "ch-1",
                name = "Zulu Channel",
                streamUrl = "http://localhost/live/1.ts",
                groupTitle = "News",
                mediaType = MediaType.LIVE,
                channelNumber = 50,
                sourceOrder = 0,
            ),
            Channel(
                id = "ch-2",
                name = "Alpha Channel",
                streamUrl = "http://localhost/live/2.ts",
                groupTitle = "Sports",
                mediaType = MediaType.LIVE,
                channelNumber = 1,
                sourceOrder = 1,
            ),
            Channel(
                id = "ch-3",
                name = "Middle Channel",
                streamUrl = "http://localhost/live/3.ts",
                groupTitle = "Kids",
                mediaType = MediaType.LIVE,
                channelNumber = 10,
                sourceOrder = 2,
            ),
        )
        val fakeRepo = OrderingFakeChannelRepository(channels)
        val liveVm = trackVm(LiveTVViewModel(fakeRepo, prefs, SavedStateHandle()))

        composeRule.setContent {
            LiquidTVTheme {
                Box(Modifier.width(960.dp).height(540.dp)) {
                    LiveTVScreen(onChannelClick = {}, viewModel = liveVm)
                }
            }
        }
        composeRule.waitForIdle()

        // Default sort must be PROVIDER_ORDER and display channels in exact sourceOrder (NOT alphabetical or channelNumber)
        assertEquals(SortOrder.PROVIDER_ORDER, liveVm.uiState.value.filter.sortOrder)
        assertEquals(
            listOf("Zulu Channel", "Alpha Channel", "Middle Channel"),
            liveVm.uiState.value.channels.map { it.name },
        )

        // Provider order chip and manual sort chips are all visible
        composeRule.onNodeWithTag("live_sort_provider_order").assertIsDisplayed()
        composeRule.onNodeWithTag("live_sort_name_asc").assertIsDisplayed()
        composeRule.onNodeWithTag("live_sort_name_desc").assertIsDisplayed()
        composeRule.onNodeWithTag("live_sort_favorites_first").assertIsDisplayed()
        composeRule.onNodeWithTag("live_sort_category").assertIsDisplayed()

        // Switch to ascending alphabetical sort
        composeRule.onNodeWithTag("live_sort_name_asc").performClick()
        composeRule.waitForIdle()
        assertEquals(SortOrder.NAME_ASC, liveVm.uiState.value.filter.sortOrder)
        assertEquals(
            listOf("Alpha Channel", "Middle Channel", "Zulu Channel"),
            liveVm.uiState.value.channels.map { it.name },
        )

        // Switch back to provider order and verify saved provider order is restored
        composeRule.onNodeWithTag("live_sort_provider_order").performClick()
        composeRule.waitForIdle()
        assertEquals(SortOrder.PROVIDER_ORDER, liveVm.uiState.value.filter.sortOrder)
        assertEquals(
            listOf("Zulu Channel", "Alpha Channel", "Middle Channel"),
            liveVm.uiState.value.channels.map { it.name },
        )
        composeRule.onAllNodesWithText("Zulu Channel").onFirst().assertIsDisplayed()
    }
}

private class OrderingFakeChannelRepository(
    channels: List<Channel>,
) : ChannelRepository {
    private val liveFlow = MutableStateFlow(channels)
    override fun getAllChannels(): Flow<List<Channel>> = liveFlow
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
    override fun getAllCategories(mediaType: MediaType): Flow<List<Category>> = flowOf(
        listOf(
            Category(id = "c1", contentType = MediaType.LIVE, name = "News", channelCount = 1),
            Category(id = "c2", contentType = MediaType.LIVE, name = "Sports", channelCount = 1),
            Category(id = "c3", contentType = MediaType.LIVE, name = "Kids", channelCount = 1),
        )
    )
    override fun getAllLanguages(): Flow<List<Language>> = flowOf(emptyList())
    override fun getAllCountries(): Flow<List<Country>> = flowOf(emptyList())
    override fun getLockedCategoryNames(): Flow<Set<String>> = flowOf(emptySet())
    override suspend fun setCategoryLocked(categoryName: String, locked: Boolean) = Unit
    override suspend fun getChannelById(id: String): Channel? = liveFlow.value.firstOrNull { it.id == id }
    override suspend fun getEpisodeById(episodeId: String): EpisodeItem? = null
    override suspend fun toggleFavorite(channelId: String) = Unit
    override suspend fun toggleSeriesFavorite(seriesId: String) = Unit
    override suspend fun recordWatch(channelId: String, positionMs: Long, durationMs: Long) = Unit
    override suspend fun recordEpisodeWatch(episodeId: String, positionMs: Long, durationMs: Long) = Unit
    override suspend fun updateResumePosition(itemId: String, mediaType: MediaType, positionMs: Long) = Unit
    override fun observeChannelEpg(channel: Channel): Flow<ChannelEpgSummary> = flowOf(ChannelEpgSummary())
    override suspend fun fetchShortEpgIfNeeded(channel: Channel): ChannelEpgSummary = ChannelEpgSummary()
    override suspend fun refreshPlaylists(): Result<Unit> = Result.success(Unit)
    override suspend fun clearWatchHistory() = Unit
    override fun getPlaylistInfo(): Flow<PlaylistInfo> = flowOf(PlaylistInfo())
}
