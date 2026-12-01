package com.liquidtv.app

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.test.core.app.ApplicationProvider
import com.liquidtv.app.data.audio.ExternalAudioCatalogRepository
import com.liquidtv.app.data.datastore.UserPreferencesDataStore
import com.liquidtv.app.data.remote.StremioAddonClient
import com.liquidtv.app.domain.model.Channel
import com.liquidtv.app.domain.model.EpisodeItem
import com.liquidtv.app.domain.model.ExternalAudioCatalogResult
import com.liquidtv.app.domain.model.ExternalAudioChannel
import com.liquidtv.app.domain.model.MediaType
import com.liquidtv.app.domain.model.PlaylistInfo
import com.liquidtv.app.domain.model.SeriesItem
import com.liquidtv.app.domain.model.Subscription
import com.liquidtv.app.domain.model.SubscriptionOrigin
import com.liquidtv.app.domain.repository.ChannelRepository
import com.liquidtv.app.domain.repository.SubscriptionRepository
import com.liquidtv.app.player.ExternalAudioController
import com.liquidtv.app.player.ExternalAudioEngineState
import com.liquidtv.app.player.LiquidTVPlaybackService
import com.liquidtv.app.player.PlayerMediaHelper
import com.liquidtv.app.player.PlayerViewModel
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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VideoRenderingAndTrackSelectionTest {

    private lateinit var context: Context
    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        context = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun buildTracks(
        hasVideo: Boolean = true,
        videoSelected: Boolean = true,
        videoSupported: Boolean = true,
        hasAudio: Boolean = true,
        audioSelected: Boolean = true,
    ): Tracks {
        val groups = mutableListOf<Tracks.Group>()
        if (hasVideo) {
            val videoFormat = Format.Builder()
                .setId("v1")
                .setSampleMimeType(MimeTypes.VIDEO_H264)
                .setWidth(1920)
                .setHeight(1080)
                .build()
            val support = if (videoSupported) C.FORMAT_HANDLED else C.FORMAT_EXCEEDS_CAPABILITIES
            groups += Tracks.Group(
                TrackGroup("video", videoFormat),
                false,
                intArrayOf(support),
                booleanArrayOf(videoSelected),
            )
        }
        if (hasAudio) {
            val audioFormat = Format.Builder()
                .setId("a1")
                .setSampleMimeType(MimeTypes.AUDIO_AAC)
                .setChannelCount(2)
                .build()
            groups += Tracks.Group(
                TrackGroup("audio", audioFormat),
                false,
                intArrayOf(C.FORMAT_HANDLED),
                booleanArrayOf(audioSelected),
            )
        }
        return Tracks(groups)
    }

    private class FakePlayerHarness {
        var listener: Player.Listener? = null
        var playbackState: Int = Player.STATE_IDLE
        var isPlayingValue: Boolean = false
        var playWhenReadyValue: Boolean = false
        var currentTracksValue: Tracks = Tracks.EMPTY
        var currentPositionValue: Long = 0L
        var durationValue: Long = 0L
        var volumeValue: Float = 1.0f
        val submittedItems = mutableListOf<MediaItem>()
        val commands = mutableListOf<String>()

        val proxy: Player = Proxy.newProxyInstance(
            Player::class.java.classLoader,
            arrayOf(Player::class.java),
        ) { _, method, args ->
            if (method.name in setOf("stop", "clearMediaItems", "setMediaItem", "prepare")) {
                commands += method.name
            }
            when (method.name) {
                "addListener" -> {
                    listener = args?.get(0) as Player.Listener
                    Unit
                }
                "removeListener" -> {
                    if (listener === args?.get(0)) listener = null
                    Unit
                }
                "stop" -> {
                    playbackState = Player.STATE_IDLE
                    isPlayingValue = false
                    currentTracksValue = Tracks.EMPTY
                    Unit
                }
                "prepare" -> {
                    playbackState = Player.STATE_BUFFERING
                    Unit
                }
                "setMediaItem" -> {
                    submittedItems += args?.get(0) as MediaItem
                    currentTracksValue = Tracks.EMPTY
                    Unit
                }
                "setPlayWhenReady" -> {
                    playWhenReadyValue = args?.get(0) as Boolean
                    Unit
                }
                "getPlayWhenReady" -> playWhenReadyValue
                "getPlaybackState" -> playbackState
                "isPlaying" -> isPlayingValue
                "getCurrentTracks" -> currentTracksValue
                "getCurrentPosition" -> currentPositionValue
                "getDuration" -> durationValue
                "getVolume" -> volumeValue
                "setVolume" -> {
                    volumeValue = args?.get(0) as Float
                    Unit
                }
                else -> when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    Float::class.javaPrimitiveType -> 1.0f
                    else -> null
                }
            }
        } as Player

        fun emitReadyWithTracks(tracks: Tracks, width: Int = 1920, height: Int = 1080, emitFirstFrame: Boolean = true) {
            currentTracksValue = tracks
            playbackState = Player.STATE_READY
            isPlayingValue = true
            listener?.onTracksChanged(tracks)
            listener?.onPlaybackStateChanged(Player.STATE_READY)
            if (width > 0 && height > 0) {
                listener?.onVideoSizeChanged(VideoSize(width, height))
            }
            if (emitFirstFrame) {
                listener?.onRenderedFirstFrame()
            }
        }
    }

    private fun createViewModel(
        channelRepo: ChannelRepository,
        subRepo: SubscriptionRepository? = null,
    ): Pair<ViewModelStore, PlayerViewModel> {
        val resolvedSubRepo = subRepo ?: object : SubscriptionRepository {
            val sub = Subscription(id = "sub-1", name = "Main", serverUrl = "http://panel.example.com", username = "u1")
            override val allSubscriptions: Flow<List<Subscription>> = flowOf(listOf(sub))
            override val activeSubscription: Flow<Subscription?> = flowOf(sub)
            override val syncInfo: Flow<PlaylistInfo> = flowOf(PlaylistInfo())
            override suspend fun getActiveSubscriptionOnce() = sub
            override suspend fun getSubscriptionById(id: String) = sub
            override suspend fun hasAnySubscription() = true
            override suspend fun addOrUpdateXtreamSubscription(
                existingId: String?, displayName: String, serverUrl: String, username: String, password: String,
                origin: SubscriptionOrigin, panelServerId: String?, panelServerName: String?, activate: Boolean,
            ): Result<Subscription> = Result.failure(UnsupportedOperationException())
            override suspend fun activateSubscription(subscriptionId: String) = Result.success(Unit)
            override suspend fun syncSubscription(subscriptionId: String) = Result.success(Unit)
            override suspend fun syncActiveSubscription() = Result.success(Unit)
            override suspend fun syncActiveEpg() = Result.success(Unit)
            override suspend fun deleteSubscription(subscriptionId: String) = Result.success(Unit)
            override suspend fun getDecryptedXtreamPassword(subscriptionId: String) = "p1"
        }
        val fakeCatalog = object : ExternalAudioCatalogRepository {
            override suspend fun loadCached() = ExternalAudioCatalogResult(channels = emptyList())
            override suspend fun syncFromPanel(forceRefresh: Boolean) = ExternalAudioCatalogResult(channels = emptyList())
        }
        val fakeAudioCtrl = object : ExternalAudioController {
            override val engineState = MutableStateFlow(ExternalAudioEngineState()).asStateFlow()
            override fun startSession() {}
            override fun attach(
                channel: ExternalAudioChannel,
                initialVideoPositionMs: Long,
                isVideoLive: Boolean,
                initialOffsetMs: Long,
                volumePercent: Int,
                loudnessBoostEnabled: Boolean,
                startPaused: Boolean,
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
        val vmStore = ViewModelStore()
        val vm = ViewModelProvider(
            vmStore,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return PlayerViewModel(
                        channelRepository = channelRepo,
                        userPreferencesRepository = UserPreferencesDataStore(context),
                        addonPreferencesRepository = InMemoryAddonPreferencesRepository(),
                        stremioAddonClient = StremioAddonClient(OkHttpClient(), context),
                        subscriptionRepository = resolvedSubRepo,
                        externalAudioCatalogRepository = fakeCatalog,
                        externalAudioController = fakeAudioCtrl,
                        context = context,
                    ) as T
                }
            },
        )[PlayerViewModel::class.java]
        return vmStore to vm
    }

    @Test
    fun `inspectVideoTracks distinguishes selected video, unselected video, and audio-only streams`() {
        val emptySummary = PlayerMediaHelper.inspectVideoTracks(Tracks.EMPTY)
        assertFalse(emptySummary.hasVideoTrackGroups)
        assertFalse(emptySummary.hasSupportedVideoTrack)
        assertFalse(emptySummary.hasSelectedVideoTrack)

        val audioOnly = PlayerMediaHelper.inspectVideoTracks(buildTracks(hasVideo = false, hasAudio = true))
        assertFalse(audioOnly.hasVideoTrackGroups)
        assertFalse(audioOnly.hasSelectedVideoTrack)

        val unselectedVideo = PlayerMediaHelper.inspectVideoTracks(
            buildTracks(hasVideo = true, videoSelected = false, videoSupported = false, hasAudio = true),
        )
        assertTrue(unselectedVideo.hasVideoTrackGroups)
        assertFalse(unselectedVideo.hasSupportedVideoTrack)
        assertFalse(unselectedVideo.hasSelectedVideoTrack)

        val selectedVideo = PlayerMediaHelper.inspectVideoTracks(
            buildTracks(hasVideo = true, videoSelected = true, videoSupported = true, hasAudio = true),
        )
        assertTrue(selectedVideo.hasVideoTrackGroups)
        assertTrue(selectedVideo.hasSupportedVideoTrack)
        assertTrue(selectedVideo.hasSelectedVideoTrack)
    }

    @Test
    fun `STATE_READY alone does NOT mark first frame rendered until onRenderedFirstFrame fires across Live VOD and Series`() = runBlocking {
        val live = Channel("ch-live", "sub-1", "10", MediaType.LIVE, "Live HD", "http://panel.example.com/live/u1/p1/10.ts", containerExtension = "ts")
        val movie = Channel("ch-vod", "sub-1", "20", MediaType.MOVIE, "Movie 4K", "http://panel.example.com/movie/u1/p1/20.mkv", containerExtension = "mkv", resumePositionMs = 15_000L)
        val ep = EpisodeItem("ep-1", "sub-1", "s-1", "30", 1, 2, "Episode 2", "http://panel.example.com/series/u1/p1/30.mp4", containerExtension = "mp4")

        val repo = object : AddonTestChannelRepository() {
            override fun getAllChannels(): Flow<List<Channel>> = flowOf(listOf(live, movie))
            override suspend fun getChannelById(id: String): Channel? = listOf(live, movie).firstOrNull { it.id == id }
            override suspend fun getEpisodeById(episodeId: String): EpisodeItem? = if (episodeId == ep.id) ep else null
            override fun getSeriesById(seriesId: String): Flow<SeriesItem?> = flowOf(null)
            override fun getEpisodesForSeries(seriesId: String): Flow<List<EpisodeItem>> = flowOf(listOf(ep))
        }

        val harness = FakePlayerHarness()
        val (vmStore, vm) = createViewModel(repo)
        try {
            vm.attachPlayerForTesting(harness.proxy)

            // 1. Live TV
            vm.loadItem("ch-live", MediaType.LIVE)
            delay(50)
            harness.emitReadyWithTracks(buildTracks(), width = 1920, height = 1080, emitFirstFrame = false)
            assertFalse("STATE_READY alone must not assert video frame rendered", vm.state.value.hasRenderedFirstFrame)
            assertTrue(vm.state.value.hasSelectedVideoTrack)
            harness.listener?.onRenderedFirstFrame()
            assertTrue(vm.state.value.hasRenderedFirstFrame)
            assertEquals(1920, vm.state.value.videoWidth)
            assertEquals(1080, vm.state.value.videoHeight)

            // 2. VOD Movie (resets first-frame state cleanly, then renders)
            vm.loadItem("ch-vod", MediaType.MOVIE)
            delay(50)
            assertFalse(vm.state.value.hasRenderedFirstFrame)
            harness.emitReadyWithTracks(buildTracks(), width = 3840, height = 2160, emitFirstFrame = true)
            assertTrue(vm.state.value.hasRenderedFirstFrame)
            assertEquals(3840, vm.state.value.videoWidth)
            assertEquals(2160, vm.state.value.videoHeight)

            // 3. Series Episode
            vm.loadItem("ep-1", MediaType.SERIES_EPISODE)
            delay(50)
            assertFalse(vm.state.value.hasRenderedFirstFrame)
            harness.emitReadyWithTracks(buildTracks(), width = 1280, height = 720, emitFirstFrame = true)
            assertTrue(vm.state.value.hasRenderedFirstFrame)
            assertEquals(1280, vm.state.value.videoWidth)
        } finally {
            vmStore.clear()
        }
    }

    @Test
    fun `when candidate hits STATE_READY with unselected video track, ViewModel tries alternate container candidate and preserves audio if all fail`() = runBlocking {
        val ch = Channel(
            id = "ch-black",
            subscriptionId = "sub-1",
            externalId = "445",
            mediaType = MediaType.LIVE,
            name = "Broken Primary Video",
            streamUrl = "http://panel.example.com/live/u1/p1/445.ts",
            containerExtension = "ts",
        )
        val repo = object : AddonTestChannelRepository() {
            override fun getAllChannels(): Flow<List<Channel>> = flowOf(listOf(ch))
            override suspend fun getChannelById(id: String): Channel? = if (id == ch.id) ch else null
        }

        // Case A: Candidate 1 succeeds with video track selected
        val harnessA = FakePlayerHarness()
        val (vmStoreA, vmA) = createViewModel(repo)
        try {
            vmA.attachPlayerForTesting(harnessA.proxy)
            vmA.loadItem(ch.id, MediaType.LIVE)
            delay(50)
            assertEquals(1, harnessA.submittedItems.size)
            assertEquals(MimeTypes.VIDEO_MP2T, harnessA.submittedItems[0].localConfiguration?.mimeType)

            // Candidate 0 has video track group but NOT selected (audio plays -> black screen)
            harnessA.emitReadyWithTracks(
                buildTracks(hasVideo = true, videoSelected = false, videoSupported = false, hasAudio = true),
                width = 0,
                height = 0,
                emitFirstFrame = false,
            )
            delay(50)

            // Automatically tries Candidate 1 (forceAutoSniff -> null mimeType)
            assertEquals(2, harnessA.submittedItems.size)
            assertEquals(null, harnessA.submittedItems[1].localConfiguration?.mimeType)

            harnessA.emitReadyWithTracks(buildTracks(hasVideo = true, videoSelected = true), emitFirstFrame = true)
            assertTrue(vmA.state.value.hasSelectedVideoTrack)
            assertTrue(vmA.state.value.hasRenderedFirstFrame)
        } finally {
            vmStoreA.clear()
        }

        // Case B: Alternate candidates fail -> ViewModel restores audio-capable candidate 0 without error screen
        val harnessB = FakePlayerHarness()
        val (vmStoreB, vmB) = createViewModel(repo)
        try {
            vmB.attachPlayerForTesting(harnessB.proxy)
            vmB.loadItem(ch.id, MediaType.LIVE)
            delay(50)
            harnessB.emitReadyWithTracks(
                buildTracks(hasVideo = true, videoSelected = false, videoSupported = false, hasAudio = true),
                width = 0,
                height = 0,
                emitFirstFrame = false,
            )
            delay(50)
            // Keep failing only the alternate candidates until ViewModel restores the working Candidate 0 (.ts)
            for (step in 0 until 8) {
                val current = harnessB.submittedItems.lastOrNull() ?: break
                val restoredPrimary = harnessB.submittedItems.size > 2 &&
                    current.localConfiguration?.uri.toString().endsWith("/445.ts") &&
                    current.localConfiguration?.mimeType == MimeTypes.VIDEO_MP2T
                if (restoredPrimary || vmB.state.value.isError) break
                val lastCount = harnessB.submittedItems.size
                harnessB.listener?.onPlayerError(
                    PlaybackException(
                        "Unsupported alternate",
                        null,
                        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
                    ),
                )
                delay(30)
                if (harnessB.submittedItems.size == lastCount) break
            }
            // Restored back to working Candidate 0 (.ts with audio) cleanly with no error overlay
            val lastSubmitted = harnessB.submittedItems.last()
            assertEquals("http://panel.example.com/live/u1/p1/445.ts", lastSubmitted.localConfiguration?.uri.toString())
            assertEquals(MimeTypes.VIDEO_MP2T, lastSubmitted.localConfiguration?.mimeType)
            assertFalse(vmB.state.value.isError)
        } finally {
            vmStoreB.clear()
        }
    }

    @Test
    fun `startPlayback defers prepare until video surface attaches and supports detach-rebind and stopAndExit cleanup`() = runBlocking {
        val ch = Channel("ch-1", "sub-1", "1", MediaType.LIVE, "Channel 1", "http://panel.example.com/live/u1/p1/1.m3u8", "m3u8")
        val repo = object : AddonTestChannelRepository() {
            override fun getAllChannels(): Flow<List<Channel>> = flowOf(listOf(ch))
            override suspend fun getChannelById(id: String): Channel? = if (id == ch.id) ch else null
        }

        val harness = FakePlayerHarness()
        val (vmStore, vm) = createViewModel(repo)
        try {
            vm.attachPlayerForTesting(harness.proxy, waitForSurfaceAttach = true)
            vm.loadItem(ch.id, MediaType.LIVE)

            // Before surface attaches -> prepare MUST NOT have been invoked yet (prevents PlaceholderSurface race)
            assertTrue("prepare must wait for video surface attachment", harness.commands.isEmpty())

            // Surface binds -> queued playback starts immediately
            vm.onVideoSurfaceAttached(harness.proxy)
            assertEquals(listOf("stop", "clearMediaItems", "setMediaItem", "prepare"), harness.commands)

            // Render first frame then simulate detach/rebind (e.g. AmbientScreen round-trip)
            harness.emitReadyWithTracks(buildTracks(), emitFirstFrame = true)
            assertTrue(vm.state.value.hasRenderedFirstFrame)
            vm.onVideoSurfaceDetached()
            vm.onVideoSurfaceAttached(harness.proxy)
            // Rebinding surface alone should NOT destroy active playback
            assertEquals(1, harness.submittedItems.size)

            // stopAndExit stops, clears media items, and resets video rendering flags
            vm.stopAndExit()
            assertTrue(harness.commands.takeLast(2) == listOf("stop", "clearMediaItems"))
            assertFalse(vm.state.value.hasRenderedFirstFrame)
            assertFalse(vm.state.value.hasSelectedVideoTrack)
            assertEquals(0, vm.state.value.videoWidth)
            assertEquals(0, vm.state.value.videoHeight)
        } finally {
            vmStore.clear()
        }
    }

    @Test
    fun `service builders configure decoder fallback, adaptive video TrackSelector, Auto mode, and HLS TS flags`() {
        val renderersFactory = LiquidTVPlaybackService.buildRenderersFactory(context)
        val enableFallbackField = DefaultRenderersFactory::class.java.getDeclaredField("enableDecoderFallback").apply {
            isAccessible = true
        }
        val extensionModeField = DefaultRenderersFactory::class.java.getDeclaredField("extensionRendererMode").apply {
            isAccessible = true
        }
        assertTrue(enableFallbackField.getBoolean(renderersFactory))
        assertEquals(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON, extensionModeField.getInt(renderersFactory))

        val trackSelector = LiquidTVPlaybackService.buildTrackSelector(context)
        val params = trackSelector.parameters
        assertTrue(params.allowVideoMixedMimeTypeAdaptiveness)
        assertTrue(params.allowVideoNonSeamlessAdaptiveness)
        assertTrue(params.allowInvalidateSelectionsOnRendererCapabilitiesChange)
        // Auto quality leaves max video dimensions unconstrained
        assertEquals(Int.MAX_VALUE, params.maxVideoWidth)
        assertEquals(Int.MAX_VALUE, params.maxVideoHeight)

        val mediaSourceFactory = LiquidTVPlaybackService.buildPlaybackMediaSourceFactory(
            context = context,
            dataSourceFactory = DefaultDataSource.Factory(context),
        )
        val hlsSource = mediaSourceFactory.createMediaSource(
            MediaItem.Builder()
                .setUri(Uri.parse("http://stream.local/live/100.m3u8"))
                .setMimeType(MimeTypes.APPLICATION_M3U8)
                .build(),
        )
        assertTrue("HLS URL must route through HlsMediaSource with TS flags", hlsSource is HlsMediaSource)

        val tsSource = mediaSourceFactory.createMediaSource(
            MediaItem.Builder()
                .setUri(Uri.parse("http://stream.local/live/100.ts"))
                .setMimeType(MimeTypes.VIDEO_MP2T)
                .build(),
        )
        assertTrue("TS URL must route through ProgressiveMediaSource", tsSource is ProgressiveMediaSource)

        val autoSniffVodSource = mediaSourceFactory.createMediaSource(
            MediaItem.Builder()
                .setUri(Uri.parse("http://stream.local/movie/100"))
                .build(),
        )
        assertTrue("Extensionless VOD must route through ProgressiveMediaSource for container sniffing", autoSniffVodSource is ProgressiveMediaSource)
    }
}
