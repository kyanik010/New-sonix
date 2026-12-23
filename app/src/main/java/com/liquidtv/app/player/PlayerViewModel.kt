package com.liquidtv.app.player

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.liquidtv.app.data.remote.LoadedExternalSubtitle
import com.liquidtv.app.data.audio.AddonAudioCatalogRepository
import com.liquidtv.app.data.audio.AudioSourceClassifier
import com.liquidtv.app.data.audio.DefaultAddonAudioCatalogRepository
import com.liquidtv.app.data.audio.ExternalAudioCatalogRepository
import com.liquidtv.app.data.remote.StremioAddonClient
import com.liquidtv.app.data.remote.XtreamUrlBuilder
import com.liquidtv.app.data.security.LogSanitizer
import com.liquidtv.app.data.security.SafeErrorHandler
import com.liquidtv.app.domain.model.AudioBrandFilter
import com.liquidtv.app.domain.model.Channel
import com.liquidtv.app.domain.model.ChannelEpgSummary
import com.liquidtv.app.domain.model.ExternalAudioChannel
import com.liquidtv.app.domain.model.ExternalAudioSourceType
import com.liquidtv.app.domain.model.ExternalAudioStatus
import com.liquidtv.app.domain.model.ExternalAudioSyncStage
import com.liquidtv.app.domain.model.ExternalAudioUiState
import com.liquidtv.app.domain.model.MediaType
import com.liquidtv.app.domain.model.OnlineSubtitleResult
import com.liquidtv.app.domain.model.SubtitleMediaMetadata
import com.liquidtv.app.domain.model.SubtitleStyleSettings
import com.liquidtv.app.domain.model.TrackInfo
import com.liquidtv.app.domain.model.UserPreferences
import com.liquidtv.app.domain.repository.AddonPreferencesRepository
import com.liquidtv.app.domain.repository.ChannelRepository
import com.liquidtv.app.domain.repository.SubscriptionRepository
import com.liquidtv.app.domain.repository.UserPreferencesRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.URI
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject

data class PlayerUiState(
    val channel: Channel? = null,
    val mediaType: MediaType = MediaType.LIVE,
    val epgSummary: ChannelEpgSummary = ChannelEpgSummary(),
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = true,
    val isError: Boolean = false,
    val isRetrying: Boolean = false,
    val retryAttempt: Int = 0,
    val maxRetries: Int = 3,
    val errorMessage: String? = null,
    val showControls: Boolean = true,
    val showTrackSheet: Boolean = false,
    val currentPositionMs: Long = 0L,
    val durationMs: Long = 0L,
    val audioTracks: List<TrackInfo> = emptyList(),
    val subtitleTracks: List<TrackInfo> = emptyList(),
    val hasSelectedVideoTrack: Boolean = false,
    val hasVideoTracksInStream: Boolean = false,
    val hasRenderedFirstFrame: Boolean = false,
    val videoPlaybackState: VideoPlaybackState = VideoPlaybackState.IDLE,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val allChannels: List<Channel> = emptyList(),
    val currentChannelIndex: Int = -1,
    val channelDisplayNumber: Int? = null,
    val showChannelGuide: Boolean = false,
    val guideSelectedGroup: String? = null,
    val guideFocusedChannelId: String? = null,
    val guideScrollIndex: Int = 0,
    val guideScrollOffset: Int = 0,
    val guideFocusedEpg: ChannelEpgSummary = ChannelEpgSummary(),
    val nextEpisodeId: String? = null,
    val previousEpisodeId: String? = null,
    val externalSubtitleError: String? = null,
    // Stremio Addons & Zero-Reload Subtitles state
    val subtitleMetadata: SubtitleMediaMetadata? = null,
    val subtitleSearchLanguage: String = "ar",
    val subtitleSearchResults: List<OnlineSubtitleResult> = emptyList(),
    val resolvedImdbId: String? = null,
    val isSearchingSubtitles: Boolean = false,
    val subtitleSearchStatus: String? = null,
    val subtitleSearchError: String? = null,
    val isApplyingSubtitle: Boolean = false,
    val applyingSubtitleUrl: String? = null,
    val activeExternalSubtitleLabel: String? = null,
    val externalSubtitlesEnabled: Boolean = false,
    val hasExternalSubtitleLoaded: Boolean = false,
    val activeExternalCueText: String? = null,
    val subtitleStyle: SubtitleStyleSettings = SubtitleStyleSettings(),
    // External Audio (الصوت الخارجي) state
    val externalAudio: ExternalAudioUiState = ExternalAudioUiState(),
)

@HiltViewModel
class PlayerViewModel private constructor(
    private val channelRepository: ChannelRepository,
    private val userPreferencesRepository: UserPreferencesRepository,
    private val addonPreferencesRepository: AddonPreferencesRepository,
    private val stremioAddonClient: StremioAddonClient,
    private val subscriptionRepository: SubscriptionRepository,
    private val externalAudioCatalogRepository: ExternalAudioCatalogRepository,
    private val addonAudioCatalogRepository: AddonAudioCatalogRepository,
    private val externalAudioController: ExternalAudioController,
    private val context: Context,
    private val autoConnectMediaController: Boolean,
) : ViewModel() {

    @Inject
    constructor(
        channelRepository: ChannelRepository,
        userPreferencesRepository: UserPreferencesRepository,
        addonPreferencesRepository: AddonPreferencesRepository,
        stremioAddonClient: StremioAddonClient,
        subscriptionRepository: SubscriptionRepository,
        externalAudioCatalogRepository: ExternalAudioCatalogRepository,
        addonAudioCatalogRepository: AddonAudioCatalogRepository,
        externalAudioController: ExternalAudioController,
        @ApplicationContext context: Context,
    ) : this(
        channelRepository = channelRepository,
        userPreferencesRepository = userPreferencesRepository,
        addonPreferencesRepository = addonPreferencesRepository,
        stremioAddonClient = stremioAddonClient,
        subscriptionRepository = subscriptionRepository,
        externalAudioCatalogRepository = externalAudioCatalogRepository,
        addonAudioCatalogRepository = addonAudioCatalogRepository,
        externalAudioController = externalAudioController,
        context = context,
        autoConnectMediaController = true,
    )

    constructor(
        channelRepository: ChannelRepository,
        userPreferencesRepository: UserPreferencesRepository,
        addonPreferencesRepository: AddonPreferencesRepository,
        stremioAddonClient: StremioAddonClient,
        subscriptionRepository: SubscriptionRepository,
        externalAudioCatalogRepository: ExternalAudioCatalogRepository,
        externalAudioController: ExternalAudioController,
        context: Context,
        autoConnectMediaController: Boolean = true,
    ) : this(
        channelRepository = channelRepository,
        userPreferencesRepository = userPreferencesRepository,
        addonPreferencesRepository = addonPreferencesRepository,
        stremioAddonClient = stremioAddonClient,
        subscriptionRepository = subscriptionRepository,
        externalAudioCatalogRepository = externalAudioCatalogRepository,
        addonAudioCatalogRepository = DefaultAddonAudioCatalogRepository(
            addonPreferencesRepository = addonPreferencesRepository,
            stremioAddonClient = stremioAddonClient,
        ),
        externalAudioController = externalAudioController,
        context = context,
        autoConnectMediaController = autoConnectMediaController,
    )

    private val _state = MutableStateFlow(PlayerUiState())
    val state: StateFlow<PlayerUiState> = _state.asStateFlow()

    private val _boundPlayer = MutableStateFlow<Player?>(null)
    val boundPlayer: StateFlow<Player?> = _boundPlayer.asStateFlow()

    private val externalSubtitleEngine = ExternalSubtitleEngine()

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var controllerConnectJob: Job? = null
    private var activePlayer: Player? = null
    private var currentPrefs: UserPreferences = UserPreferences()
    private var retryJob: Job? = null
    private var progressJob: Job? = null
    private var subtitleSyncJob: Job? = null
    private var loadItemJob: Job? = null
    private var epgJob: Job? = null
    private var guideEpgJob: Job? = null
    private var externalAudioCatalogJob: Job? = null
    private var addonAudioCatalogJob: Job? = null
    private var addonAudioSelectJob: Job? = null
    @Volatile
    private var externalAudioCatalogGeneration: Long = 0L
    @Volatile
    private var addonAudioCatalogGeneration: Long = 0L
    @Volatile
    private var addonAudioSelectionGeneration: Long = 0L
    private var lastObservedAddonManifestUrl: String? = null
    private var lastObservedAddonChannelOrder: List<String> = emptyList()
    private var activeSeriesId: String? = null
    private var activeItemKey: String? = null
    private var lastSubmittedUrl: String? = null
    private val _currentPlaybackMetrics = MutableStateFlow<PlaybackSessionMetrics?>(null)
    val currentPlaybackMetrics: StateFlow<PlaybackSessionMetrics?> = _currentPlaybackMetrics.asStateFlow()

    private val _diagnosticsHistory = MutableStateFlow<List<PlaybackSessionMetrics>>(emptyList())
    val diagnosticsHistory: StateFlow<List<PlaybackSessionMetrics>> = _diagnosticsHistory.asStateFlow()

    private var telemetryUnregister: (() -> Unit)? = null

    private val sessionIdGenerator = AtomicLong(0L)
    private val attemptTokenGenerator = AtomicLong(0L)
    @Volatile
    private var activeSessionId: Long = 0L
    @Volatile
    private var activeAttemptToken: Long = 0L
    @Volatile
    private var lastFailedAttemptToken: Long = 0L
    @Volatile
    private var transitionInFlight: Boolean = false
    private var pendingStartRequest: PendingStartRequest? = null
    private var surfaceWaitJob: Job? = null
    private var surfaceAttachedDeferred: CompletableDeferred<Unit>? = null
    @Volatile
    private var attachedSurfacePlayer: Player? = null
    private var activeCandidateChannelId: String? = null
    private var activeCandidates: MutableList<PlaybackCandidate> = mutableListOf()
    private var activeCandidateIndex: Int = 0
    private var activeInitialResumeMs: Long = 0L
    private var candidatesResolvedFromRepo: Boolean = false
    private var uaFallbackInjected: Boolean = false
    private var lastAudioCapableCandidateIndex: Int? = null
    private var videoFallbackTriggeredForKey: String? = null
    private val failedCandidateIndices: MutableSet<Int> = mutableSetOf()
    private val candidateRetryEligibility: MutableMap<Int, Boolean> = mutableMapOf()
    private var sessionStartedElapsedMs: Long = 0L
    private var attemptStartedElapsedMs: Long = 0L

    private data class PendingStartRequest(
        val sessionId: Long,
        val attemptToken: Long,
        val action: () -> Unit,
    )

    private data class PlaybackCandidate(
        val url: String,
        val explicitExtension: String?,
        val forceAutoSniff: Boolean = false,
        val headers: Map<String, String> = emptyMap(),
        val kind: CandidateKind = CandidateKind.PRIMARY_STORED,
        val addedReason: String = "stored_primary",
    )

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            val player = activePlayer ?: return
            if (!isListenerEventForActiveSession(player)) return

            val hasError = playbackState == Player.STATE_IDLE && player.playerError != null
            if (playbackState == Player.STATE_READY) {
                retryJob?.cancel()
                transitionInFlight = false
                val videoSummary = PlayerMediaHelper.inspectVideoTracks(player.currentTracks)
                if (videoSummary.hasSelectedVideoTrack) {
                    lastAudioCapableCandidateIndex = null
                }
                val nowMs = elapsedNowMs()
                val readyElapsed = (nowMs - attemptStartedElapsedMs).coerceAtLeast(0L)
                val videoState = PlayerMediaHelper.resolveVideoPlaybackState(
                    playbackState = playbackState,
                    videoSummary = videoSummary,
                    hasRenderedFirstFrame = _state.value.hasRenderedFirstFrame,
                )
                updateCurrentMetrics { m ->
                    m.copy(
                        stateReadyMs = m.stateReadyMs ?: nowMs,
                        timeToStateReadyMs = m.timeToStateReadyMs ?: readyElapsed,
                        attemptDurationMs = readyElapsed,
                        videoState = videoState,
                        finalOutcomeReason = if (_state.value.hasRenderedFirstFrame) {
                            "first_frame_rendered"
                        } else if (!videoSummary.hasVideoTrackGroups) {
                            "audio_only_ready"
                        } else {
                            "state_ready_awaiting_frame"
                        },
                    )
                }
                _state.update {
                    it.copy(
                        isBuffering = false,
                        isRetrying = false,
                        isError = false,
                        retryAttempt = 0,
                        errorMessage = null,
                        durationMs = player.duration.coerceAtLeast(0L),
                        currentPositionMs = player.currentPosition.coerceAtLeast(0L),
                        hasVideoTracksInStream = videoSummary.hasVideoTrackGroups,
                        hasSelectedVideoTrack = videoSummary.hasSelectedVideoTrack,
                        videoPlaybackState = videoState,
                    )
                }
                refreshActiveSubtitleCue()
                maybeFallbackForMissingVideoTrack(player, videoSummary)
            } else {
                val videoSummary = PlayerMediaHelper.inspectVideoTracks(player.currentTracks)
                val videoState = PlayerMediaHelper.resolveVideoPlaybackState(
                    playbackState = playbackState,
                    videoSummary = videoSummary,
                    hasRenderedFirstFrame = _state.value.hasRenderedFirstFrame,
                    hasError = hasError,
                    failureCategory = _currentPlaybackMetrics.value?.failureCategory,
                )
                _state.update {
                    it.copy(
                        isBuffering = playbackState == Player.STATE_BUFFERING,
                        isPlaying = player.isPlaying,
                        isError = hasError,
                        videoPlaybackState = videoState,
                    )
                }
            }

            if (playbackState == Player.STATE_ENDED) {
                handlePlaybackEnded()
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            val player = activePlayer ?: return
            if (!isListenerEventForActiveSession(player)) return
            _state.update { it.copy(isPlaying = isPlaying) }
            if (!isPlaying) {
                persistResumePosition()
            }
            refreshActiveSubtitleCue()
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            val player = activePlayer ?: return
            if (!isListenerEventForActiveSession(player)) return
            if (_state.value.externalAudio.isAttached) {
                if (playWhenReady) {
                    externalAudioController.resume()
                } else {
                    externalAudioController.pause()
                }
            }
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            val player = activePlayer ?: return
            if (!isListenerEventForActiveSession(player)) return
            val clampedPos = newPosition.positionMs.coerceAtLeast(0L)
            val dur = player.duration.coerceAtLeast(0L)
            if (reason == Player.DISCONTINUITY_REASON_SEEK ||
                reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT
            ) {
                _state.update {
                    it.copy(
                        currentPositionMs = clampedPos,
                        durationMs = if (dur > 0L) dur else it.durationMs,
                    )
                }
            }
            refreshActiveSubtitleCue(clampedPos)
            if (_state.value.externalAudio.isAttached &&
                _state.value.mediaType != MediaType.LIVE &&
                reason == Player.DISCONTINUITY_REASON_SEEK
            ) {
                externalAudioController.syncWithVideoPosition(
                    videoPositionMs = clampedPos,
                    isVideoLive = false,
                    forceSeek = true,
                )
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
            val player = activePlayer ?: return
            if (!isListenerEventForActiveSession(player)) return
            val videoSummary = PlayerMediaHelper.inspectVideoTracks(tracks)
            if (videoSummary.hasSelectedVideoTrack) {
                lastAudioCapableCandidateIndex = null
            }
            val videoState = PlayerMediaHelper.resolveVideoPlaybackState(
                playbackState = player.playbackState,
                videoSummary = videoSummary,
                hasRenderedFirstFrame = _state.value.hasRenderedFirstFrame,
            )
            updateCurrentMetrics { it.copy(videoState = videoState) }
            _state.update {
                it.copy(
                    audioTracks = PlayerMediaHelper.extractTracks(tracks, C.TRACK_TYPE_AUDIO),
                    subtitleTracks = PlayerMediaHelper.extractTracks(tracks, C.TRACK_TYPE_TEXT),
                    hasVideoTracksInStream = videoSummary.hasVideoTrackGroups,
                    hasSelectedVideoTrack = videoSummary.hasSelectedVideoTrack,
                    videoPlaybackState = videoState,
                )
            }
            if (player.playbackState == Player.STATE_READY) {
                maybeFallbackForMissingVideoTrack(player, videoSummary)
            }
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            val player = activePlayer ?: return
            if (!isListenerEventForActiveSession(player)) return
            _state.update {
                it.copy(
                    videoWidth = videoSize.width,
                    videoHeight = videoSize.height,
                )
            }
        }

        override fun onRenderedFirstFrame() {
            val player = activePlayer ?: return
            if (!isListenerEventForActiveSession(player)) return
            val nowMs = elapsedNowMs()
            val frameElapsed = (nowMs - attemptStartedElapsedMs).coerceAtLeast(0L)
            updateCurrentMetrics { m ->
                m.copy(
                    firstFrameMs = m.firstFrameMs ?: nowMs,
                    timeToFirstFrameMs = m.timeToFirstFrameMs ?: frameElapsed,
                    attemptDurationMs = frameElapsed,
                    videoState = VideoPlaybackState.RENDERING_FIRST_FRAME,
                    finalOutcomeReason = "first_frame_rendered",
                )
            }
            _currentPlaybackMetrics.value?.let { metrics ->
                recordDiagnosticSnapshot(metrics)
                runCatching { Log.i(TAG, "Playback ready: ${metrics.toSanitizedSummary()}") }
            }
            _state.update {
                it.copy(
                    hasRenderedFirstFrame = true,
                    isBuffering = false,
                    isError = false,
                    errorMessage = null,
                    videoPlaybackState = VideoPlaybackState.RENDERING_FIRST_FRAME,
                )
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val player = activePlayer ?: return
            if (!isListenerEventForActiveSession(player)) return
            handlePlaybackError(error)
        }
    }

    init {
        telemetryUnregister = PlaybackTelemetryBus.registerListener { transport ->
            if (activeSessionId == 0L) return@registerListener
            updateCurrentMetrics { current ->
                current.copy(
                    requestStartMs = current.requestStartMs ?: transport.requestStartMs,
                    connectStartMs = current.connectStartMs ?: transport.connectStartMs,
                    connectDurationMs = current.connectDurationMs ?: transport.connectDurationMs,
                    responseHeadersMs = current.responseHeadersMs ?: transport.responseHeadersMs,
                    manifestLoadedMs = current.manifestLoadedMs ?: transport.manifestLoadedMs,
                    firstSegmentMs = current.firstSegmentMs ?: transport.firstSegmentMs,
                    httpStatusCode = transport.httpStatusCode ?: current.httpStatusCode,
                )
            }
        }
        if (autoConnectMediaController) {
            connectMediaController()
        }
        observeChannelsAndPreferences()
        externalAudioController.setAddonStreamRefresher { ch ->
            addonAudioCatalogRepository.resolveStreamForChannel(ch, forceRefresh = true)
        }
        viewModelScope.launch {
            addonAudioCatalogRepository.refinedStreamEvents.collect { refined ->
                externalAudioController.updatePendingAddonCandidates(refined)
            }
        }
        observeExternalAudioEngine()
        observeInstalledAudioAddon()
        preloadExternalAudioCatalog()
    }

    private fun connectMediaController() {
        controllerConnectJob = viewModelScope.launch {
            try {
                val sessionToken = SessionToken(
                    context,
                    ComponentName(context, LiquidTVPlaybackService::class.java),
                )
                val future = MediaController.Builder(context, sessionToken).buildAsync()
                controllerFuture = future
                val controller = future.await()
                if (!isActive || activePlayer != null) {
                    MediaController.releaseFuture(future)
                    if (controllerFuture === future) {
                        controllerFuture = null
                    }
                    return@launch
                }
                val signal = CompletableDeferred<Unit>()
                surfaceAttachedDeferred = signal
                attachedSurfacePlayer = null
                activePlayer = controller
                controller.addListener(playerListener)
                _boundPlayer.value = controller
                startProgressLoop()
                syncSubtitleLoopState()
                if (pendingStartRequest != null && attachedSurfacePlayer !== controller) {
                    withTimeoutOrNull(SURFACE_ATTACH_WAIT_MS) {
                        signal.await()
                    }
                }
                pendingStartRequest?.let { req ->
                    if (req.sessionId == activeSessionId && req.attemptToken == activeAttemptToken) {
                        pendingStartRequest = null
                        req.action.invoke()
                    }
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (e: Exception) {
                SafeErrorHandler.logDiagnostic(TAG, "connect_playback_service", e)
                _state.update {
                    it.copy(
                        isBuffering = false,
                        isError = true,
                        errorMessage = SafeErrorHandler.toSafeMessage(e, "تعذّر بدء خدمة التشغيل."),
                    )
                }
            }
        }
    }

    fun onVideoSurfaceAttached(player: Player) {
        if (player === activePlayer) {
            attachedSurfacePlayer = player
            surfaceAttachedDeferred?.complete(Unit)
            flushPendingStartRequestIfReady()
        }
    }

    fun onVideoSurfaceDetached() {
        attachedSurfacePlayer = null
    }

    private fun flushPendingStartRequestIfReady() {
        val player = activePlayer ?: return
        if (attachedSurfacePlayer !== player) return
        val req = pendingStartRequest ?: return
        pendingStartRequest = null
        surfaceWaitJob?.cancel()
        surfaceWaitJob = null
        if (req.sessionId == activeSessionId && req.attemptToken == activeAttemptToken) {
            req.action.invoke()
        }
    }

    @VisibleForTesting
    internal fun attachPlayerForTesting(player: Player, waitForSurfaceAttach: Boolean = false) {
        controllerConnectJob?.cancel()
        controllerConnectJob = null
        surfaceWaitJob?.cancel()
        surfaceWaitJob = null
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        activePlayer?.removeListener(playerListener)
        activePlayer = player
        player.addListener(playerListener)
        _boundPlayer.value = player
        if (!waitForSurfaceAttach) {
            attachedSurfacePlayer = player
            surfaceAttachedDeferred?.complete(Unit)
            flushPendingStartRequestIfReady()
        } else {
            attachedSurfacePlayer = null
            surfaceAttachedDeferred = CompletableDeferred()
        }
        syncSubtitleLoopState()
        refreshActiveSubtitleCue()
    }

    private fun observeExternalAudioEngine() {
        viewModelScope.launch {
            externalAudioController.engineState.collect { engine ->
                val currentExt = _state.value.externalAudio
                val matchedChannel = engine.channelId?.let { id ->
                    currentExt.activeChannel?.takeIf { it.id == id }
                        ?: currentExt.channels.firstOrNull { it.id == id }
                        ?: currentExt.addonChannels.firstOrNull { it.id == id }
                }
                val isAttached = matchedChannel != null && engine.status != ExternalAudioStatus.IDLE
                _state.update {
                    it.copy(
                        externalAudio = it.externalAudio.copy(
                            activeChannel = if (engine.status == ExternalAudioStatus.IDLE) null else matchedChannel ?: it.externalAudio.activeChannel,
                            status = engine.status,
                            isPcmVerified = engine.isPcmVerified,
                            statusMessage = engine.statusMessage,
                            errorMessage = engine.errorMessage,
                            retryAttempt = engine.retryAttempt,
                            maxRetries = engine.maxRetries,
                            connectionLimitWarning = if (engine.status == ExternalAudioStatus.IDLE) null else it.externalAudio.connectionLimitWarning,
                            activeSourceLabel = if (engine.status == ExternalAudioStatus.IDLE) null else engine.activeSourceLabel ?: it.externalAudio.activeSourceLabel,
                        ),
                    )
                }
                syncPrimaryPlayerAudioDucking(
                    isExternalAttached = isAttached,
                    status = engine.status,
                    isPcmVerified = engine.isPcmVerified,
                )
            }
        }
    }

    private fun syncPrimaryPlayerAudioDucking(
        isExternalAttached: Boolean,
        status: ExternalAudioStatus,
        isPcmVerified: Boolean,
    ) {
        val controller = activePlayer ?: return
        val shouldMutePrimary = isExternalAttached && when (status) {
            ExternalAudioStatus.ACTIVE -> isPcmVerified
            ExternalAudioStatus.BUFFERING -> isPcmVerified
            ExternalAudioStatus.IDLE,
            ExternalAudioStatus.LOADING_CATALOG,
            ExternalAudioStatus.CONNECTING,
            ExternalAudioStatus.RECOVERING,
            ExternalAudioStatus.ERROR -> false
        }
        val targetVolume = if (shouldMutePrimary) 0f else 1f
        if (controller.volume != targetVolume) {
            controller.volume = targetVolume
        }
    }

    private fun observeChannelsAndPreferences() {
        viewModelScope.launch {
            channelRepository.getAllChannels().distinctUntilChanged().collect { channels ->
                val currentChannel = _state.value.channel
                val currentId = currentChannel?.id
                val index = channels.indexOfFirst { it.id == currentId }
                val resolvedIndex = if (index >= 0) index else _state.value.currentChannelIndex
                _state.update {
                    it.copy(
                        allChannels = channels,
                        currentChannelIndex = resolvedIndex,
                        channelDisplayNumber = if (currentChannel?.mediaType == MediaType.LIVE) {
                            resolveChannelDisplayNumber(currentChannel, resolvedIndex)
                        } else {
                            null
                        },
                    )
                }
            }
        }
        viewModelScope.launch {
            userPreferencesRepository.userPreferences.collect { prefs ->
                currentPrefs = prefs
                _state.update { it.copy(maxRetries = prefs.maxRetries) }
            }
        }
        viewModelScope.launch {
            addonPreferencesRepository.subtitleStyle.collect { style ->
                _state.update { it.copy(subtitleStyle = style) }
                refreshActiveSubtitleCue()
            }
        }
        viewModelScope.launch {
            addonPreferencesRepository.preferredSubtitleSearchLanguage.collect { lang ->
                _state.update { it.copy(subtitleSearchLanguage = lang) }
            }
        }
    }

    private fun observeInstalledAudioAddon() {
        viewModelScope.launch {
            combine(
                addonPreferencesRepository.installedAddons.distinctUntilChanged(),
                addonPreferencesRepository.sonixAddonControlState.distinctUntilChanged(),
            ) { addons, controlState ->
                addons to controlState.normalized()
            }.collect { (addons, controlState) ->
                if (controlState.isCentrallyManaged && controlState.isCleared) {
                    lastObservedAddonManifestUrl = null
                    lastObservedAddonChannelOrder = controlState.channelOrder
                    addonAudioCatalogJob?.cancel()
                    addonAudioCatalogRepository.clearCache()
                    if (_state.value.externalAudio.activeChannel?.sourceType == ExternalAudioSourceType.ADDON) {
                        detachExternalAudio()
                    }
                    _state.update { current ->
                        current.copy(
                            externalAudio = current.externalAudio.copy(
                                addonChannels = emptyList(),
                                isLoadingAddonCatalog = false,
                                addonSyncStage = ExternalAudioSyncStage.IDLE,
                                addonSyncStageMessage = null,
                                addonLastSyncedAtMs = null,
                                addonAudioInstalled = false,
                                addonAudioEnabled = false,
                                activeAddonName = null,
                                addonAudioError = DefaultAddonAudioCatalogRepository.CLEARED_ADDON_MESSAGE_AR,
                            ),
                        )
                    }
                    return@collect
                }

                val addon = addonAudioCatalogRepository.findCandidateAddon(addons)
                if (addon == null) {
                    lastObservedAddonManifestUrl = null
                    lastObservedAddonChannelOrder = emptyList()
                    addonAudioCatalogJob?.cancel()
                    addonAudioCatalogRepository.clearCache()
                    val activeAddonPlaying = _state.value.externalAudio.activeChannel?.sourceType == ExternalAudioSourceType.ADDON
                    if (activeAddonPlaying) {
                        detachExternalAudio()
                    }
                    _state.update { current ->
                        current.copy(
                            externalAudio = current.externalAudio.copy(
                                addonChannels = emptyList(),
                                isLoadingAddonCatalog = false,
                                addonSyncStage = ExternalAudioSyncStage.IDLE,
                                addonSyncStageMessage = null,
                                addonLastSyncedAtMs = null,
                                addonAudioInstalled = false,
                                addonAudioEnabled = false,
                                activeAddonName = null,
                                addonAudioError = null,
                            ),
                        )
                    }
                    return@collect
                }

                if (!addon.enabled) {
                    lastObservedAddonManifestUrl = addon.url
                    lastObservedAddonChannelOrder = controlState.channelOrder
                    addonAudioCatalogJob?.cancel()
                    addonAudioCatalogRepository.clearCache()
                    val activeAddonPlaying = _state.value.externalAudio.activeChannel?.sourceType == ExternalAudioSourceType.ADDON
                    if (activeAddonPlaying) {
                        detachExternalAudio()
                    }
                    _state.update { current ->
                        current.copy(
                            externalAudio = current.externalAudio.copy(
                                addonChannels = emptyList(),
                                isLoadingAddonCatalog = false,
                                addonSyncStage = ExternalAudioSyncStage.IDLE,
                                addonSyncStageMessage = null,
                                addonLastSyncedAtMs = null,
                                addonAudioInstalled = true,
                                addonAudioEnabled = false,
                                activeAddonName = addon.name,
                                addonAudioError = "إضافة ${addon.name} معطّلة حالياً.",
                            ),
                        )
                    }
                    return@collect
                }

                val previousUrl = lastObservedAddonManifestUrl
                val urlChanged = !addon.url.equals(previousUrl, ignoreCase = true)
                val orderChanged = controlState.channelOrder != lastObservedAddonChannelOrder
                val wasDisabledOrEmpty = !_state.value.externalAudio.addonAudioEnabled ||
                    _state.value.externalAudio.addonChannels.isEmpty()
                if (urlChanged && previousUrl != null &&
                    _state.value.externalAudio.activeChannel?.sourceType == ExternalAudioSourceType.ADDON
                ) {
                    detachExternalAudio()
                }
                if (urlChanged || orderChanged) {
                    lastObservedAddonManifestUrl = addon.url
                    lastObservedAddonChannelOrder = controlState.channelOrder
                    if (previousUrl != null) {
                        addonAudioCatalogRepository.clearCache()
                    }
                }
                _state.update { current ->
                    current.copy(
                        externalAudio = current.externalAudio.copy(
                            addonAudioInstalled = true,
                            addonAudioEnabled = true,
                            activeAddonName = addon.name,
                            addonAudioError = null,
                        ),
                    )
                }
                val configChanged = previousUrl != null && (urlChanged || orderChanged)
                if (configChanged || (wasDisabledOrEmpty && (previousUrl == null || _state.value.externalAudio.isSheetVisible))) {
                    syncAddonAudioCatalogInternal(
                        forceRefresh = configChanged,
                        replaceInFlight = configChanged,
                    )
                }
            }
        }
    }

    fun syncAddonAudioCatalog(forceRefresh: Boolean = true) {
        syncAddonAudioCatalogInternal(
            forceRefresh = forceRefresh,
            replaceInFlight = false,
        )
    }

    private fun syncAddonAudioCatalogInternal(
        forceRefresh: Boolean,
        replaceInFlight: Boolean,
    ) {
        // Prevent duplicate concurrent Audio Addons syncs on rapid double-taps,
        // without interfering with M3U sync (externalAudioCatalogJob).
        if (addonAudioCatalogJob?.isActive == true) {
            if (!replaceInFlight) {
                return
            }
            addonAudioCatalogJob?.cancel()
        }
        val generation = ++addonAudioCatalogGeneration
        addonAudioCatalogJob = viewModelScope.launch {
            try {
                _state.update { current ->
                    current.copy(
                        externalAudio = current.externalAudio.copy(
                            isLoadingAddonCatalog = true,
                            addonSyncStage = ExternalAudioSyncStage.DOWNLOADING_PLAYLIST,
                            addonSyncStageMessage = "جارٍ مزامنة Audio Addons...",
                            addonAudioError = null,
                        ),
                    )
                }
                val outcome = addonAudioCatalogRepository.loadCatalog(forceRefresh = forceRefresh)
                val succeeded = outcome.addonInstalled &&
                    outcome.addonEnabled &&
                    outcome.errorMessage == null &&
                    outcome.channels.isNotEmpty()
                val resolvedSyncedAtMs = if (succeeded) {
                    outcome.lastSyncedAtMs
                        ?: _state.value.externalAudio.addonLastSyncedAtMs
                        ?: System.currentTimeMillis()
                } else {
                    _state.value.externalAudio.addonLastSyncedAtMs ?: outcome.lastSyncedAtMs
                }
                val failureReason = if (!succeeded) {
                    outcome.errorMessage
                        ?: if (!outcome.addonInstalled) {
                            "إضافة Audio Addons غير مثبتة حالياً."
                        } else if (!outcome.addonEnabled) {
                            "إضافة Audio Addons معطّلة حالياً."
                        } else {
                            "تعذّر تحميل قنوات Audio Addons."
                        }
                } else {
                    null
                }
                _state.update { current ->
                    val nextChannels = if (outcome.addonEnabled) {
                        outcome.channels.ifEmpty {
                            if (outcome.errorMessage == null) emptyList() else current.externalAudio.addonChannels
                        }
                    } else {
                        emptyList()
                    }
                    current.copy(
                        externalAudio = current.externalAudio.copy(
                            addonAudioInstalled = outcome.addonInstalled,
                            addonAudioEnabled = outcome.addonEnabled,
                            activeAddonName = outcome.addonName ?: current.externalAudio.activeAddonName,
                            addonChannels = nextChannels,
                            addonLastSyncedAtMs = resolvedSyncedAtMs,
                            addonSyncStage = if (succeeded) {
                                ExternalAudioSyncStage.SUCCEEDED
                            } else {
                                ExternalAudioSyncStage.FAILED
                            },
                            addonSyncStageMessage = if (succeeded) {
                                "تمت مزامنة Audio Addons بنجاح"
                            } else if (failureReason.orEmpty().startsWith("فشلت")) {
                                failureReason
                            } else {
                                "فشلت مزامنة Audio Addons: ${failureReason.orEmpty()}"
                            },
                            addonAudioError = failureReason,
                        ),
                    )
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (e: Exception) {
                SafeErrorHandler.logDiagnostic(TAG, "sync_addon_audio_catalog", e)
                val reason = SafeErrorHandler.toSafeMessage(e, "تعذّر مزامنة Audio Addons")
                _state.update { current ->
                    current.copy(
                        externalAudio = current.externalAudio.copy(
                            addonSyncStage = ExternalAudioSyncStage.FAILED,
                            addonSyncStageMessage = "فشلت مزامنة Audio Addons: $reason",
                            addonAudioError = reason,
                        ),
                    )
                }
            } finally {
                if (addonAudioCatalogGeneration == generation) {
                    _state.update { current ->
                        current.copy(
                            externalAudio = current.externalAudio.copy(isLoadingAddonCatalog = false),
                        )
                    }
                }
            }
        }
    }

    fun loadItem(itemId: String, mediaType: MediaType = MediaType.LIVE) {
        val key = "${mediaType.name}:$itemId"
        if (activeItemKey == key && !_state.value.isError && lastSubmittedUrl != null) {
            return
        }
        val sessionId = sessionIdGenerator.incrementAndGet()
        activeSessionId = sessionId
        activeAttemptToken = 0L
        lastFailedAttemptToken = 0L
        transitionInFlight = false
        pendingStartRequest = null
        sessionStartedElapsedMs = elapsedNowMs()

        loadItemJob?.cancel()
        retryJob?.cancel()
        surfaceWaitJob?.cancel()
        surfaceWaitJob = null
        epgJob?.cancel()
        activeItemKey = key
        activeSeriesId = null
        resetExternalSubtitlesForNewItem()
        detachExternalAudio()
        externalAudioController.startSession()

        loadItemJob = viewModelScope.launch {
            if (sessionId != activeSessionId) return@launch
            when (mediaType) {
                MediaType.SERIES_EPISODE -> {
                    val episode = channelRepository.getEpisodeById(itemId)
                    if (sessionId != activeSessionId) return@launch
                    if (episode == null) {
                        _state.update {
                            it.copy(
                                isBuffering = false,
                                isError = true,
                                errorMessage = "تعذّر العثور على الحلقة.",
                            )
                        }
                        return@launch
                    }
                    activeSeriesId = episode.seriesId
                    val series = channelRepository.getSeriesById(episode.seriesId).firstOrNull()
                    val siblings = channelRepository.getEpisodesForSeries(episode.seriesId).firstOrNull().orEmpty()
                    val epIdx = siblings.indexOfFirst { it.id == episode.id }
                    val prevEp = if (epIdx > 0) siblings[epIdx - 1].id else null
                    val nextEp = if (epIdx in 0 until siblings.lastIndex) siblings[epIdx + 1].id else null

                    val seriesDisplayName = series?.name?.takeIf { it.isNotBlank() }
                    val syntheticChannel = Channel(
                        id = episode.id,
                        subscriptionId = episode.subscriptionId,
                        externalId = episode.externalEpisodeId,
                        mediaType = MediaType.SERIES_EPISODE,
                        name = "${seriesDisplayName ?: episode.title} • S${episode.seasonNumber}E${episode.episodeNumber}",
                        streamUrl = episode.streamUrl,
                        logoUrl = episode.coverUrl,
                        groupTitle = "المسلسلات",
                        containerExtension = episode.containerExtension,
                        plot = episode.plot,
                        durationSec = episode.durationSec,
                        resumePositionMs = episode.resumePositionMs,
                    )
                    val subtitleMeta = SubtitleMediaMetadata(
                        title = episode.title,
                        mediaType = MediaType.SERIES_EPISODE,
                        seriesName = seriesDisplayName ?: episode.title,
                        seasonNumber = episode.seasonNumber,
                        episodeNumber = episode.episodeNumber,
                    )
                    _state.update {
                        it.copy(
                            channel = syntheticChannel,
                            mediaType = MediaType.SERIES_EPISODE,
                            subtitleMetadata = subtitleMeta,
                            epgSummary = ChannelEpgSummary(),
                            channelDisplayNumber = null,
                            audioTracks = emptyList(),
                            subtitleTracks = emptyList(),
                            isError = false,
                            isRetrying = false,
                            retryAttempt = 0,
                            isBuffering = true,
                            errorMessage = null,
                            showControls = true,
                            nextEpisodeId = nextEp,
                            previousEpisodeId = prevEp,
                        )
                    }
                    startPlayback(syntheticChannel, resumeMs = episode.resumePositionMs, sessionId = sessionId)
                    channelRepository.recordEpisodeWatch(episode.id, episode.resumePositionMs, (episode.durationSec ?: 0) * 1000L)
                }
                MediaType.LIVE, MediaType.MOVIE -> {
                    // Clear stale EPG and track lists immediately before async lookup so old channel metadata never leaks.
                    _state.update {
                        it.copy(
                            epgSummary = ChannelEpgSummary(),
                            audioTracks = emptyList(),
                            subtitleTracks = emptyList(),
                            hasRenderedFirstFrame = false,
                            hasSelectedVideoTrack = false,
                            hasVideoTracksInStream = false,
                            videoPlaybackState = VideoPlaybackState.BUFFERING,
                            isBuffering = true,
                            isError = false,
                            errorMessage = null,
                        )
                    }
                    val channel = channelRepository.getChannelById(itemId)
                    if (sessionId != activeSessionId) return@launch
                    if (channel == null) {
                        _state.update {
                            it.copy(
                                isBuffering = false,
                                isError = true,
                                errorMessage = "تعذّر العثور على البث.",
                            )
                        }
                        return@launch
                    }
                    val allChannels = _state.value.allChannels
                    val index = allChannels.indexOfFirst { it.id == itemId }
                    val displayNumber = if (channel.mediaType == MediaType.LIVE) {
                        resolveChannelDisplayNumber(channel, index)
                    } else {
                        null
                    }
                    val subtitleMeta = SubtitleMediaMetadata(
                        title = channel.name,
                        mediaType = channel.mediaType,
                    )
                    _state.update {
                        it.copy(
                            channel = channel,
                            mediaType = channel.mediaType,
                            subtitleMetadata = subtitleMeta,
                            epgSummary = ChannelEpgSummary(),
                            currentChannelIndex = index,
                            channelDisplayNumber = displayNumber,
                            audioTracks = emptyList(),
                            subtitleTracks = emptyList(),
                            isError = false,
                            isRetrying = false,
                            retryAttempt = 0,
                            isBuffering = true,
                            errorMessage = null,
                            showControls = true,
                            nextEpisodeId = null,
                            previousEpisodeId = null,
                        )
                    }
                    val startPos = if (channel.mediaType == MediaType.MOVIE) channel.resumePositionMs else 0L
                    startPlayback(channel, resumeMs = startPos, sessionId = sessionId)
                    channelRepository.recordWatch(channel.id, startPos, (channel.durationSec ?: 0) * 1000L)
                    if (channel.mediaType == MediaType.LIVE) {
                        observeEpgForChannel(channel)
                    } else {
                        _state.update { it.copy(epgSummary = ChannelEpgSummary()) }
                    }
                }
            }
        }
    }

    private fun resetExternalSubtitlesForNewItem() {
        externalSubtitleEngine.clear()
        syncSubtitleLoopState()
        _state.update {
            it.copy(
                subtitleSearchResults = emptyList(),
                resolvedImdbId = null,
                subtitleSearchStatus = null,
                subtitleSearchError = null,
                activeExternalSubtitleLabel = null,
                externalSubtitlesEnabled = false,
                hasExternalSubtitleLoaded = false,
                activeExternalCueText = null,
                externalSubtitleError = null,
            )
        }
    }

    private fun observeEpgForChannel(channel: Channel) {
        epgJob?.cancel()
        epgJob = viewModelScope.launch {
            var quickFinished = false
            var quickWasEmpty = true
            launch {
                val quickSummary = runCatching { channelRepository.fetchShortEpgIfNeeded(channel) }
                    .getOrDefault(ChannelEpgSummary())
                quickFinished = true
                if (_state.value.channel?.id == channel.id &&
                    (quickSummary.current != null || quickSummary.next != null)
                ) {
                    quickWasEmpty = false
                    _state.update { it.copy(epgSummary = quickSummary) }
                }
            }
            channelRepository.observeChannelEpg(channel).collect { summary ->
                if (_state.value.channel?.id != channel.id) return@collect
                if (summary.current != null || summary.next != null || (quickFinished && quickWasEmpty)) {
                    _state.update { it.copy(epgSummary = summary) }
                }
            }
        }
    }

    private fun startPlayback(
        channel: Channel,
        resumeMs: Long = 0L,
        resetCandidatePlan: Boolean = true,
        sessionId: Long = activeSessionId,
    ) {
        if (sessionId != activeSessionId) return
        if (resetCandidatePlan || activeCandidateChannelId != channel.id || activeCandidates.isEmpty()) {
            activeCandidateChannelId = channel.id
            activeInitialResumeMs = if (channel.mediaType != MediaType.LIVE) resumeMs.coerceAtLeast(0L) else 0L
            activeCandidates = buildInitialCandidates(channel)
            activeCandidateIndex = 0
            candidatesResolvedFromRepo = false
            uaFallbackInjected = false
            lastAudioCapableCandidateIndex = null
            videoFallbackTriggeredForKey = null
            failedCandidateIndices.clear()
            candidateRetryEligibility.clear()
        }
        startCandidateAt(
            channel = channel,
            candidateIndex = activeCandidateIndex,
            resumeMs = resumeMs,
            sessionId = sessionId,
            transitionReason = if (resetCandidatePlan) "initial_start" else "resume_plan",
        )
    }

    private fun startCandidateAt(
        channel: Channel,
        candidateIndex: Int,
        resumeMs: Long,
        sessionId: Long = activeSessionId,
        transitionReason: String = "candidate_switch",
    ) {
        if (sessionId != activeSessionId) return
        val candidate = activeCandidates.getOrNull(candidateIndex)
            ?: PlaybackCandidate(
                url = channel.streamUrl,
                explicitExtension = channel.containerExtension,
                forceAutoSniff = false,
                headers = channel.httpHeaders,
                kind = CandidateKind.PRIMARY_STORED,
                addedReason = "stored_primary",
            )

        val attemptToken = attemptTokenGenerator.incrementAndGet()
        activeAttemptToken = attemptToken
        lastFailedAttemptToken = 0L
        transitionInFlight = false
        lastSubmittedUrl = candidate.url

        val resolvedMime = if (candidate.forceAutoSniff) {
            null
        } else {
            PlayerMediaHelper.detectMimeType(candidate.url, candidate.explicitExtension)
        }
        val contentType = PlayerMediaHelper.resolveContentType(
            uri = runCatching { Uri.parse(candidate.url) }.getOrNull(),
            explicitMimeType = resolvedMime,
        )
        val sourceTypeLabel = PlayerMediaHelper.mediaSourceTypeLabel(contentType)
        val nowMs = elapsedNowMs()
        attemptStartedElapsedMs = nowMs

        _currentPlaybackMetrics.value = PlaybackSessionMetrics(
            sessionId = sessionId,
            channelId = channel.id,
            mediaType = channel.mediaType.name,
            sessionStartedElapsedMs = sessionStartedElapsedMs,
            attemptStartedElapsedMs = nowMs,
            candidateIndex = candidateIndex,
            candidateTotal = activeCandidates.size.coerceAtLeast(1),
            candidateKind = candidate.kind,
            candidateAddedReason = candidate.addedReason,
            selectedMimeType = resolvedMime,
            mediaSourceType = sourceTypeLabel,
            transitionReason = transitionReason,
            retryCount = _state.value.retryAttempt,
            videoState = VideoPlaybackState.BUFFERING,
            sanitizedTargetHost = PlayerMediaHelper.redactTargetHost(candidate.url),
        )

        _state.update {
            it.copy(
                audioTracks = emptyList(),
                subtitleTracks = emptyList(),
                hasRenderedFirstFrame = false,
                hasSelectedVideoTrack = false,
                hasVideoTracksInStream = false,
                videoPlaybackState = VideoPlaybackState.BUFFERING,
                videoWidth = 0,
                videoHeight = 0,
            )
        }

        val action = {
            val controller = activePlayer
            if (controller != null && sessionId == activeSessionId && attemptToken == activeAttemptToken) {
                applyDefaultTrackSelectionForChannel(controller)
                val mediaItem = PlayerMediaHelper.buildMediaItem(
                    mediaId = channel.id,
                    title = channel.name,
                    streamUrl = candidate.url,
                    logoUrl = channel.logoUrl,
                    explicitExtension = candidate.explicitExtension,
                    headers = candidate.headers,
                    forceAutoSniff = candidate.forceAutoSniff,
                )
                controller.stop()
                controller.clearMediaItems()
                if (resumeMs > 5_000L && channel.mediaType != MediaType.LIVE) {
                    controller.setMediaItem(mediaItem, resumeMs)
                } else {
                    controller.setMediaItem(mediaItem)
                }
                controller.prepare()
                controller.playWhenReady = true
            }
        }

        val current = activePlayer
        if (current != null && attachedSurfacePlayer === current) {
            pendingStartRequest = null
            action()
        } else {
            pendingStartRequest = PendingStartRequest(sessionId, attemptToken, action)
            if (current != null) {
                surfaceWaitJob?.cancel()
                surfaceWaitJob = viewModelScope.launch {
                    val signal = surfaceAttachedDeferred ?: CompletableDeferred<Unit>().also {
                        surfaceAttachedDeferred = it
                    }
                    withTimeoutOrNull(SURFACE_ATTACH_WAIT_MS) {
                        signal.await()
                    }
                    val req = pendingStartRequest ?: return@launch
                    pendingStartRequest = null
                    if (isActive && req.sessionId == activeSessionId && req.attemptToken == activeAttemptToken) {
                        req.action.invoke()
                    }
                }
            }
        }
    }

    private fun maybeFallbackForMissingVideoTrack(
        player: Player,
        videoSummary: VideoTrackSummary,
    ) {
        if (!videoSummary.hasVideoTrackGroups || videoSummary.hasSelectedVideoTrack) return
        val sessionId = activeSessionId
        val fallbackKey = "$sessionId:$activeCandidateIndex"
        if (videoFallbackTriggeredForKey == fallbackKey) return
        if (transitionInFlight) return
        val activeChannel = _state.value.channel ?: return

        videoFallbackTriggeredForKey = fallbackKey
        if (lastAudioCapableCandidateIndex == null) {
            lastAudioCapableCandidateIndex = activeCandidateIndex
        }

        val playerPos = player.currentPosition.coerceAtLeast(0L)
        val resumeAt = if (activeChannel.mediaType != MediaType.LIVE) {
            if (playerPos > 5_000L) playerPos else activeInitialResumeMs
        } else 0L

        transitionInFlight = true
        retryJob?.cancel()
        retryJob = viewModelScope.launch {
            try {
                resolveAndAppendFallbackCandidates(
                    channel = activeChannel,
                    classification = PlaybackFailureClassification(
                        category = PlaybackFailureCategory.VIDEO_TRACK_MISSING_OR_UNSELECTED,
                        isPermanent = false,
                        canRetrySameUrl = false,
                        shouldTryAlternateCandidate = true,
                    ),
                )
                if (isActive &&
                    sessionId == activeSessionId &&
                    _state.value.channel?.id == activeChannel.id &&
                    activeCandidateIndex + 1 < activeCandidates.size
                ) {
                    activeCandidateIndex++
                    _state.update {
                        it.copy(
                            isRetrying = true,
                            isBuffering = true,
                            isError = false,
                            errorMessage = "جارٍ تجربة مسار فيديو بديل...",
                        )
                    }
                    startCandidateAt(
                        channel = activeChannel,
                        candidateIndex = activeCandidateIndex,
                        resumeMs = resumeAt,
                        sessionId = sessionId,
                        transitionReason = "missing_or_unselected_video_track",
                    )
                } else {
                    transitionInFlight = false
                }
            } catch (t: Throwable) {
                transitionInFlight = false
                throw t
            }
        }
    }

    private fun buildInitialCandidates(channel: Channel): MutableList<PlaybackCandidate> {
        val clean = channel.streamUrl.trim()
        if (clean.isEmpty()) return mutableListOf()
        return mutableListOf(
            PlaybackCandidate(
                url = clean,
                explicitExtension = channel.containerExtension,
                forceAutoSniff = false,
                headers = channel.httpHeaders,
                kind = CandidateKind.PRIMARY_STORED,
                addedReason = "stored_primary",
            ),
        )
    }

    private suspend fun resolveAndAppendFallbackCandidates(
        channel: Channel,
        classification: PlaybackFailureClassification?,
    ) {
        val currentFailedUrl = activeCandidates.getOrNull(activeCandidateIndex)?.url ?: channel.streamUrl
        val failedHost = extractHostLower(currentFailedUrl)
        val allowSameHost = classification?.sameHostAlternatesViable != false

        fun addUnique(candidate: PlaybackCandidate) {
            if (activeCandidates.size >= MAX_PLAYBACK_CANDIDATES) return
            if (!allowSameHost && failedHost != null && extractHostLower(candidate.url) == failedHost) {
                return
            }
            val ua = candidate.headers.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value.orEmpty()
            val exists = activeCandidates.any { existing ->
                existing.url == candidate.url &&
                    existing.forceAutoSniff == candidate.forceAutoSniff &&
                    (existing.forceAutoSniff || existing.explicitExtension == candidate.explicitExtension) &&
                    existing.headers.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value.orEmpty() == ua
            }
            if (!exists) {
                activeCandidates += candidate
            }
        }

        // First quick container-sniff fallback on current failed candidate ONLY when failure is container/MIME/video-track related
        val failedCand = activeCandidates.getOrNull(activeCandidateIndex)
        val isFormatOrTrackIssue = classification == null ||
            classification.category in setOf(
                PlaybackFailureCategory.HTTP_4XX_FORMAT_OR_HEADERS,
                PlaybackFailureCategory.INVALID_MANIFEST_OR_CONTAINER,
                PlaybackFailureCategory.VIDEO_TRACK_MISSING_OR_UNSELECTED,
                PlaybackFailureCategory.HTTP_5XX_SERVER,
            )
        if (isFormatOrTrackIssue &&
            allowSameHost &&
            failedCand != null &&
            !failedCand.forceAutoSniff &&
            PlayerMediaHelper.detectMimeType(failedCand.url, failedCand.explicitExtension) != null
        ) {
            addUnique(
                failedCand.copy(
                    explicitExtension = null,
                    forceAutoSniff = true,
                    kind = CandidateKind.AUTO_SNIFF_SAME_URL,
                    addedReason = "auto_sniff_after_${classification?.category?.name ?: "video_fallback"}",
                ),
            )
        }

        if (!candidatesResolvedFromRepo && classification?.shouldTryAlternateCandidate != false) {
            candidatesResolvedFromRepo = true
            val extId = channel.externalId?.trim()?.takeIf { it.isNotEmpty() }
            if (channel.subscriptionId.isNotBlank() && extId != null) {
                runCatching {
                    val sub = subscriptionRepository.getSubscriptionById(channel.subscriptionId)
                    val password = subscriptionRepository.getDecryptedXtreamPassword(channel.subscriptionId)
                    val username = sub?.username?.takeIf { it.isNotBlank() }
                    if (sub != null && username != null && !password.isNullOrBlank()) {
                        val xtreamCandidates = when (channel.mediaType) {
                            MediaType.LIVE -> XtreamUrlBuilder.buildLiveStreamCandidates(
                                serverUrl = sub.serverUrl,
                                username = username,
                                password = password,
                                streamId = extId,
                                allowedFormats = listOf("m3u8", "ts"),
                                storedPrimaryUrl = channel.streamUrl,
                            )
                            MediaType.MOVIE -> XtreamUrlBuilder.buildVodOrSeriesCandidates(
                                isSeries = false,
                                serverUrl = sub.serverUrl,
                                username = username,
                                password = password,
                                externalId = extId,
                                containerExtension = channel.containerExtension,
                                storedPrimaryUrl = channel.streamUrl,
                            )
                            MediaType.SERIES_EPISODE -> XtreamUrlBuilder.buildVodOrSeriesCandidates(
                                isSeries = true,
                                serverUrl = sub.serverUrl,
                                username = username,
                                password = password,
                                externalId = extId,
                                containerExtension = channel.containerExtension,
                                storedPrimaryUrl = channel.streamUrl,
                            )
                        }
                        // Add distinct non-redundant alternate URLs first, avoiding duplicate auto-sniff bloat
                        xtreamCandidates
                            .filter { !it.forceAutoSniff || it.explicitExtension == null }
                            .forEach { xc ->
                                val kind = when {
                                    xc.url == channel.streamUrl && xc.forceAutoSniff -> CandidateKind.AUTO_SNIFF_SAME_URL
                                    xc.explicitExtension == null && xc.forceAutoSniff -> CandidateKind.XTREAM_EXTENSIONLESS
                                    else -> CandidateKind.XTREAM_ALTERNATE_EXTENSION
                                }
                                val reason = when (kind) {
                                    CandidateKind.AUTO_SNIFF_SAME_URL -> "xtream_primary_auto_sniff"
                                    CandidateKind.XTREAM_EXTENSIONLESS -> "xtream_extensionless_fallback"
                                    else -> "xtream_ext_${xc.explicitExtension ?: "auto"}"
                                }
                                addUnique(
                                    PlaybackCandidate(
                                        url = xc.url,
                                        explicitExtension = xc.explicitExtension,
                                        forceAutoSniff = xc.forceAutoSniff,
                                        headers = channel.httpHeaders,
                                        kind = kind,
                                        addedReason = reason,
                                    ),
                                )
                            }
                    }
                }
            } else if (channel.mediaType == MediaType.LIVE) {
                val cleanUrl = channel.streamUrl.trim()
                val cleanPathNoQuery = cleanUrl.substringBefore('?').substringBefore('#')
                val suffixTail = cleanUrl.substring(cleanPathNoQuery.length)
                val lowerPath = cleanPathNoQuery.lowercase()
                when {
                    lowerPath.endsWith(".ts") -> {
                        val base = cleanPathNoQuery.dropLast(3)
                        addUnique(
                            PlaybackCandidate(
                                url = "$base.m3u8$suffixTail",
                                explicitExtension = "m3u8",
                                forceAutoSniff = false,
                                headers = channel.httpHeaders,
                                kind = CandidateKind.SUFFIX_SWAP,
                                addedReason = "live_ts_to_m3u8",
                            ),
                        )
                        addUnique(
                            PlaybackCandidate(
                                url = "$base$suffixTail",
                                explicitExtension = null,
                                forceAutoSniff = true,
                                headers = channel.httpHeaders,
                                kind = CandidateKind.XTREAM_EXTENSIONLESS,
                                addedReason = "live_ts_to_extensionless",
                            ),
                        )
                    }
                    lowerPath.endsWith(".m3u8") -> {
                        val base = cleanPathNoQuery.dropLast(5)
                        addUnique(
                            PlaybackCandidate(
                                url = "$base.ts$suffixTail",
                                explicitExtension = "ts",
                                forceAutoSniff = false,
                                headers = channel.httpHeaders,
                                kind = CandidateKind.SUFFIX_SWAP,
                                addedReason = "live_m3u8_to_ts",
                            ),
                        )
                        addUnique(
                            PlaybackCandidate(
                                url = "$base$suffixTail",
                                explicitExtension = null,
                                forceAutoSniff = true,
                                headers = channel.httpHeaders,
                                kind = CandidateKind.XTREAM_EXTENSIONLESS,
                                addedReason = "live_m3u8_to_extensionless",
                            ),
                        )
                    }
                }
            }
        }

        val hasCustomUa = channel.httpHeaders.keys.any { it.equals("User-Agent", ignoreCase = true) }
        if (classification?.allowUserAgentFallback == true && !hasCustomUa && !uaFallbackInjected) {
            uaFallbackInjected = true
            val fallbackHeaders = channel.httpHeaders + ("User-Agent" to FALLBACK_IPTV_USER_AGENT)
            addUnique(
                PlaybackCandidate(
                    url = channel.streamUrl,
                    explicitExtension = channel.containerExtension,
                    forceAutoSniff = false,
                    headers = fallbackHeaders,
                    kind = CandidateKind.USER_AGENT_FALLBACK,
                    addedReason = "ua_fallback_http_${classification.httpStatusCode ?: 403}",
                ),
            )
        }
    }

    private fun handlePlaybackError(error: PlaybackException) {
        val currentState = _state.value
        val activeChannel = currentState.channel ?: return
        val sessionId = activeSessionId
        val attemptToken = activeAttemptToken

        if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
            updateCurrentMetrics {
                it.copy(
                    failureCategory = PlaybackFailureCategory.BEHIND_LIVE_WINDOW,
                    media3ErrorCode = error.errorCodeName,
                    transitionReason = "resync_live_window",
                )
            }
            activePlayer?.let {
                it.seekToDefaultPosition()
                it.prepare()
            }
            return
        }

        if (attemptToken == 0L || transitionInFlight || lastFailedAttemptToken == attemptToken) {
            return
        }
        lastFailedAttemptToken = attemptToken
        transitionInFlight = true

        val classification = PlayerMediaHelper.classifyPlaybackFailure(error)
        val nowMs = elapsedNowMs()
        val attemptElapsed = (nowMs - attemptStartedElapsedMs).coerceAtLeast(0L)
        val failedVideoState = PlayerMediaHelper.resolveVideoPlaybackState(
            playbackState = Player.STATE_IDLE,
            videoSummary = VideoTrackSummary(),
            hasRenderedFirstFrame = false,
            hasError = true,
            failureCategory = classification.category,
        )

        failedCandidateIndices += activeCandidateIndex
        candidateRetryEligibility[activeCandidateIndex] = classification.canRetrySameUrl

        updateCurrentMetrics { current ->
            val updated = current.copy(
                httpStatusCode = classification.httpStatusCode ?: current.httpStatusCode,
                retryAfterMs = classification.retryAfterMs,
                media3ErrorCode = classification.media3ErrorName,
                failureCategory = classification.category,
                attemptDurationMs = attemptElapsed,
                videoState = failedVideoState,
                finalOutcomeReason = "error_${classification.category.name}",
            )
            recordDiagnosticSnapshot(updated)
            updated
        }

        Log.w(
            TAG,
            "Playback failed: item=${activeChannel.id} session=$sessionId " +
                "candidate=${activeCandidateIndex + 1}/${activeCandidates.size.coerceAtLeast(1)} " +
                "category=${classification.category.name} http=${classification.httpStatusCode} " +
                "url=${LogSanitizer.sanitizeUrl(lastSubmittedUrl)} cause=${PlayerMediaHelper.describeRootCause(error)}",
        )

        val playerPos = activePlayer?.currentPosition?.coerceAtLeast(0L) ?: 0L
        val resumeAt = if (activeChannel.mediaType != MediaType.LIVE) {
            if (playerPos > 5_000L) playerPos else activeInitialResumeMs
        } else 0L

        val maxRetries = currentPrefs.maxRetries.coerceIn(0, 5)
        val hasCustomUa = activeChannel.httpHeaders.keys.any { it.equals("User-Agent", ignoreCase = true) }
        val canTryUaFallback = classification.allowUserAgentFallback && !hasCustomUa && !uaFallbackInjected
        val tryAlternate = classification.shouldTryAlternateCandidate || canTryUaFallback

        retryJob?.cancel()
        retryJob = viewModelScope.launch {
            try {
                if (tryAlternate) {
                    resolveAndAppendFallbackCandidates(activeChannel, classification)
                    val nextUntriedIdx = findNextUntriedCandidateIndex(
                        afterIndex = activeCandidateIndex,
                        failedHost = extractHostLower(activeCandidates.getOrNull(activeCandidateIndex)?.url),
                        allowSameHost = classification.sameHostAlternatesViable,
                    )
                    if (isActive &&
                        sessionId == activeSessionId &&
                        _state.value.channel?.id == activeChannel.id &&
                        nextUntriedIdx != null
                    ) {
                        activeCandidateIndex = nextUntriedIdx
                        _state.update {
                            it.copy(
                                isRetrying = true,
                                isBuffering = true,
                                isError = false,
                                errorMessage = "جارٍ تجربة صيغة بث بديلة...",
                                videoPlaybackState = VideoPlaybackState.BUFFERING,
                            )
                        }
                        startCandidateAt(
                            channel = activeChannel,
                            candidateIndex = activeCandidateIndex,
                            resumeMs = resumeAt,
                            sessionId = sessionId,
                            transitionReason = "alternate_after_${classification.category.name}",
                        )
                        return@launch
                    }
                }

                val fallbackAudioIdx = lastAudioCapableCandidateIndex
                val allowAudioFallbackRestore = classification.category !in setOf(
                    PlaybackFailureCategory.DECODER_UNSUPPORTED,
                    PlaybackFailureCategory.DECODER_INIT_OR_RENDER_FAILED,
                    PlaybackFailureCategory.DRM_ERROR,
                    PlaybackFailureCategory.HTTP_401_UNAUTHORIZED,
                    PlaybackFailureCategory.HTTP_403_FORBIDDEN,
                    PlaybackFailureCategory.HTTP_410_GONE,
                    PlaybackFailureCategory.HTTP_451_UNAVAILABLE_LEGAL,
                )
                if (allowAudioFallbackRestore &&
                    fallbackAudioIdx != null &&
                    fallbackAudioIdx != activeCandidateIndex &&
                    fallbackAudioIdx in activeCandidates.indices &&
                    isActive &&
                    sessionId == activeSessionId &&
                    _state.value.channel?.id == activeChannel.id
                ) {
                    lastAudioCapableCandidateIndex = null
                    activeCandidateIndex = fallbackAudioIdx
                    videoFallbackTriggeredForKey = "$sessionId:$fallbackAudioIdx"
                    _state.update {
                        it.copy(
                            isRetrying = false,
                            isBuffering = true,
                            isError = false,
                            errorMessage = null,
                        )
                    }
                    startCandidateAt(
                        channel = activeChannel,
                        candidateIndex = activeCandidateIndex,
                        resumeMs = resumeAt,
                        sessionId = sessionId,
                        transitionReason = "restore_audio_capable_primary",
                    )
                    return@launch
                }

                val nextAttempt = currentState.retryAttempt + 1
                val retryTargetIdx = selectRetryableCandidateIndex(activeCandidateIndex)
                if (classification.canRetrySameUrl && retryTargetIdx != null && nextAttempt <= maxRetries) {
                    val waitMs = PlayerMediaHelper.effectiveRetryDelayMs(nextAttempt, classification)
                    _state.update {
                        it.copy(
                            isRetrying = true,
                            isBuffering = true,
                            isError = false,
                            retryAttempt = nextAttempt,
                            maxRetries = maxRetries,
                            errorMessage = "إعادة الاتصال ($nextAttempt/$maxRetries)...",
                            videoPlaybackState = VideoPlaybackState.BUFFERING,
                        )
                    }
                    delay(waitMs)
                    if (isActive && sessionId == activeSessionId && _state.value.channel?.id == activeChannel.id) {
                        activeCandidateIndex = retryTargetIdx
                        startCandidateAt(
                            channel = activeChannel,
                            candidateIndex = activeCandidateIndex,
                            resumeMs = resumeAt,
                            sessionId = sessionId,
                            transitionReason = "retry_attempt_$nextAttempt",
                        )
                    } else {
                        transitionInFlight = false
                    }
                } else {
                    transitionInFlight = false
                    if (sessionId == activeSessionId) {
                        updateCurrentMetrics {
                            it.copy(
                                videoState = failedVideoState,
                                finalOutcomeReason = "terminal_${classification.category.name}",
                            )
                        }
                        _state.update {
                            it.copy(
                                isRetrying = false,
                                isBuffering = false,
                                isError = true,
                                errorMessage = PlayerMediaHelper.formatPlaybackError(error),
                                videoPlaybackState = failedVideoState,
                            )
                        }
                    }
                }
            } catch (t: Throwable) {
                transitionInFlight = false
                throw t
            }
        }
    }

    private fun findNextUntriedCandidateIndex(
        afterIndex: Int,
        failedHost: String?,
        allowSameHost: Boolean,
    ): Int? {
        for (i in (afterIndex + 1) until activeCandidates.size) {
            if (i in failedCandidateIndices) continue
            if (!allowSameHost && failedHost != null && extractHostLower(activeCandidates[i].url) == failedHost) {
                continue
            }
            return i
        }
        return null
    }

    private fun selectRetryableCandidateIndex(currentIndex: Int): Int? {
        if (candidateRetryEligibility[currentIndex] == true) return currentIndex
        return activeCandidates.indices.firstOrNull { idx -> candidateRetryEligibility[idx] == true }
    }

    private fun isListenerEventForActiveSession(player: Player): Boolean {
        if (activeSessionId == 0L || activeAttemptToken == 0L) return false
        val expectedId = _state.value.channel?.id
        val itemMediaId = runCatching { player.currentMediaItem?.mediaId }.getOrNull()
        if (expectedId != null && !itemMediaId.isNullOrBlank() && itemMediaId != expectedId) {
            return false
        }
        return true
    }

    private fun extractHostLower(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return runCatching { URI(url.trim()).host?.lowercase() }.getOrNull()
    }

    private fun elapsedNowMs(): Long =
        runCatching { SystemClock.elapsedRealtime() }.getOrElse { System.currentTimeMillis() }

    private inline fun updateCurrentMetrics(
        transform: (PlaybackSessionMetrics) -> PlaybackSessionMetrics,
    ) {
        val current = _currentPlaybackMetrics.value ?: return
        _currentPlaybackMetrics.value = transform(current)
    }

    private fun recordDiagnosticSnapshot(snapshot: PlaybackSessionMetrics) {
        _diagnosticsHistory.update { existing ->
            (existing + snapshot).takeLast(MAX_DIAGNOSTIC_HISTORY)
        }
    }

    private fun handlePlaybackEnded() {
        val currentState = _state.value
        if (!currentPrefs.autoPlay) return
        when (currentState.mediaType) {
            MediaType.SERIES_EPISODE -> {
                currentState.nextEpisodeId?.let { nextId ->
                    loadItem(nextId, MediaType.SERIES_EPISODE)
                }
            }
            MediaType.LIVE -> nextChannel()
            MediaType.MOVIE -> Unit
        }
    }

    fun play() { activePlayer?.play() }
    fun pause() { activePlayer?.pause() }

    fun seekBy(deltaMs: Long) {
        val controller = activePlayer ?: return
        val duration = controller.duration.coerceAtLeast(0L)
        if (duration > 0L) {
            val target = (controller.currentPosition + deltaMs).coerceIn(0L, duration)
            controller.seekTo(target)
            _state.update { it.copy(currentPositionMs = target, durationMs = duration) }
            refreshActiveSubtitleCue(target)
            if (_state.value.externalAudio.isAttached && _state.value.mediaType != MediaType.LIVE) {
                externalAudioController.syncWithVideoPosition(
                    videoPositionMs = target,
                    isVideoLive = false,
                    forceSeek = true,
                )
            }
        }
    }

    fun seekTo(positionMs: Long) {
        val controller = activePlayer ?: return
        val duration = controller.duration.coerceAtLeast(0L)
        if (duration <= 0L) return
        val clamped = positionMs.coerceIn(0L, duration)
        controller.seekTo(clamped)
        _state.update { it.copy(currentPositionMs = clamped, durationMs = duration) }
        refreshActiveSubtitleCue(clamped)
        if (_state.value.externalAudio.isAttached && _state.value.mediaType != MediaType.LIVE) {
            externalAudioController.syncWithVideoPosition(
                videoPositionMs = clamped,
                isVideoLive = false,
                forceSeek = true,
            )
        }
    }

    fun nextChannel() {
        val nextEp = _state.value.nextEpisodeId
        if (_state.value.mediaType == MediaType.SERIES_EPISODE && nextEp != null) {
            loadItem(nextEp, MediaType.SERIES_EPISODE)
            return
        }
        val channels = _state.value.allChannels
        if (channels.isEmpty()) return
        val index = _state.value.currentChannelIndex
        val next = (index + 1) % channels.size
        loadItem(channels[next].id, MediaType.LIVE)
    }

    fun previousChannel() {
        val prevEp = _state.value.previousEpisodeId
        if (_state.value.mediaType == MediaType.SERIES_EPISODE && prevEp != null) {
            loadItem(prevEp, MediaType.SERIES_EPISODE)
            return
        }
        val channels = _state.value.allChannels
        if (channels.isEmpty()) return
        val index = _state.value.currentChannelIndex
        val prev = if (index <= 0) channels.size - 1 else index - 1
        loadItem(channels[prev].id, MediaType.LIVE)
    }

    fun toggleFavorite() {
        val item = _state.value.channel ?: return
        if (item.mediaType == MediaType.SERIES_EPISODE) return
        viewModelScope.launch {
            channelRepository.toggleFavorite(item.id)
            val updated = channelRepository.getChannelById(item.id)
            _state.update { it.copy(channel = updated ?: it.channel) }
        }
    }

    fun retry() {
        val channel = _state.value.channel ?: return
        val sessionId = sessionIdGenerator.incrementAndGet()
        activeSessionId = sessionId
        activeAttemptToken = 0L
        lastFailedAttemptToken = 0L
        transitionInFlight = false
        pendingStartRequest = null
        sessionStartedElapsedMs = elapsedNowMs()
        retryJob?.cancel()
        _state.update {
            it.copy(
                isError = false,
                isRetrying = false,
                retryAttempt = 0,
                isBuffering = true,
                videoPlaybackState = VideoPlaybackState.BUFFERING,
                errorMessage = null,
            )
        }
        val playerPos = activePlayer?.currentPosition?.coerceAtLeast(0L) ?: 0L
        val resumeAt = if (channel.mediaType != MediaType.LIVE) {
            if (playerPos > 5_000L) playerPos else activeInitialResumeMs
        } else 0L
        startPlayback(channel, resumeMs = resumeAt, resetCandidatePlan = true, sessionId = sessionId)
    }

    fun selectAudioTrack(track: TrackInfo) {
        val controller = activePlayer ?: return
        val groups = controller.currentTracks.groups
        if (track.groupIndex !in groups.indices) return
        val trackGroup = groups[track.groupIndex].mediaTrackGroup
        val updated = controller.trackSelectionParameters
            .buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
            .setOverrideForType(TrackSelectionOverride(trackGroup, track.trackIndex))
            .build()
        controller.trackSelectionParameters = updated
    }

    fun selectSubtitleTrack(track: TrackInfo?) {
        val controller = activePlayer ?: return
        if (track == null) {
            externalSubtitleEngine.disableAllSubtitles(controller)
            _state.update {
                it.copy(
                    externalSubtitlesEnabled = false,
                    activeExternalCueText = null,
                )
            }
        } else {
            externalSubtitleEngine.activateEmbeddedSubtitleTrack(
                player = controller,
                groupIndex = track.groupIndex,
                trackIndex = track.trackIndex,
            )
            _state.update {
                it.copy(
                    externalSubtitlesEnabled = false,
                    activeExternalCueText = null,
                )
            }
        }
        syncSubtitleLoopState()
    }

    fun setSubtitleSearchLanguage(languageCode: String) {
        viewModelScope.launch {
            addonPreferencesRepository.setPreferredSubtitleSearchLanguage(languageCode)
        }
    }

    fun searchOnlineSubtitles() {
        val meta = _state.value.subtitleMetadata
        if (meta == null || !meta.isSearchEligible) {
            _state.update {
                it.copy(
                    subtitleSearchError = "البحث عن الترجمة متاح للأفلام والحلقات فقط.",
                    isSearchingSubtitles = false,
                )
            }
            return
        }

        viewModelScope.launch {
            _state.update {
                it.copy(
                    isSearchingSubtitles = true,
                    subtitleSearchError = null,
                    subtitleSearchStatus = "جارٍ البحث عن المعرّف والترجمات عبر الإضافات المثبتة...",
                )
            }
            runCatching {
                val addons = addonPreferencesRepository.getInstalledAddonsOnce()
                val lang = _state.value.subtitleSearchLanguage
                stremioAddonClient.searchSubtitles(meta, lang, addons)
            }.onSuccess { outcome ->
                _state.update {
                    it.copy(
                        isSearchingSubtitles = false,
                        resolvedImdbId = outcome.identity.imdbId,
                        subtitleSearchResults = outcome.results,
                        subtitleSearchError = null,
                        subtitleSearchStatus = if (outcome.results.isNotEmpty()) {
                            "تم العثور على ${outcome.results.size} ترجمة (${outcome.identity.resourceId})"
                        } else {
                            "لم يتم العثور على ترجمة مطابقة (${outcome.identity.resourceId})"
                        },
                    )
                }
            }.onFailure { err ->
                SafeErrorHandler.logDiagnostic(TAG, "search_subtitles", err)
                _state.update {
                    it.copy(
                        isSearchingSubtitles = false,
                        subtitleSearchError = SafeErrorHandler.toSafeMessage(err, "تعذر البحث عن الترجمة حالياً."),
                        subtitleSearchStatus = null,
                    )
                }
            }
        }
    }

    fun applyOnlineSubtitle(result: OnlineSubtitleResult) {
        viewModelScope.launch {
            _state.update {
                it.copy(
                    isApplyingSubtitle = true,
                    applyingSubtitleUrl = result.url,
                    externalSubtitleError = null,
                    subtitleSearchError = null,
                )
            }
            runCatching {
                stremioAddonClient.downloadAndParseSubtitle(
                    subtitleUrl = result.url,
                    labelHint = result.label,
                    preferredLang = result.language,
                )
            }.onSuccess { loaded ->
                activateLoadedSubtitleZeroReload(loaded)
                _state.update {
                    it.copy(
                        isApplyingSubtitle = false,
                        applyingSubtitleUrl = null,
                        subtitleSearchStatus = "تم تفعيل الترجمة بدون إعادة تحميل: ${loaded.label}",
                    )
                }
            }.onFailure { err ->
                SafeErrorHandler.logDiagnostic(TAG, "apply_online_subtitle", err)
                val safeErr = SafeErrorHandler.toSafeMessage(err, "تعذر تحميل ملف الترجمة")
                _state.update {
                    it.copy(
                        isApplyingSubtitle = false,
                        applyingSubtitleUrl = null,
                        subtitleSearchError = safeErr,
                        externalSubtitleError = safeErr,
                    )
                }
            }
        }
    }

    /**
     * Zero-reload activation for direct external subtitle URLs (.srt, .vtt, .ass, .ssa, .ttml, .zip).
     * Never calls stop(), clearMediaItems(), setMediaItem(), or prepare().
     */
    fun loadExternalSubtitle(url: String, language: String = "und") {
        val trimmed = url.trim()
        if (!trimmed.startsWith("http://", true) && !trimmed.startsWith("https://", true)) {
            _state.update { it.copy(externalSubtitleError = "يجب أن يبدأ رابط الترجمة بـ http:// أو https://") }
            return
        }
        viewModelScope.launch {
            _state.update {
                it.copy(
                    isApplyingSubtitle = true,
                    applyingSubtitleUrl = trimmed,
                    externalSubtitleError = null,
                )
            }
            runCatching {
                stremioAddonClient.downloadAndParseSubtitle(
                    subtitleUrl = trimmed,
                    labelHint = trimmed.substringAfterLast('/').substringBefore('?').ifBlank { "ترجمة خارجية" },
                    preferredLang = language.ifBlank { "und" },
                )
            }.onSuccess { loaded ->
                activateLoadedSubtitleZeroReload(loaded)
                _state.update {
                    it.copy(
                        isApplyingSubtitle = false,
                        applyingSubtitleUrl = null,
                    )
                }
            }.onFailure { err ->
                SafeErrorHandler.logDiagnostic(TAG, "load_external_subtitle", err)
                _state.update {
                    it.copy(
                        isApplyingSubtitle = false,
                        applyingSubtitleUrl = null,
                        externalSubtitleError = SafeErrorHandler.toSafeMessage(err, "تعذر تحميل الترجمة الخارجية"),
                    )
                }
            }
        }
    }

    /**
     * Zero-reload activation for user-selected local subtitle URIs via Storage Access Framework.
     */
    fun applyLocalSubtitleUri(uri: Uri) {
        viewModelScope.launch {
            _state.update {
                it.copy(
                    isApplyingSubtitle = true,
                    externalSubtitleError = null,
                    subtitleSearchError = null,
                )
            }
            runCatching {
                stremioAddonClient.readAndParseLocalUri(uri)
            }.onSuccess { loaded ->
                activateLoadedSubtitleZeroReload(loaded)
                _state.update {
                    it.copy(
                        isApplyingSubtitle = false,
                        subtitleSearchStatus = "تم تفعيل الترجمة المحلية: ${loaded.label}",
                    )
                }
            }.onFailure { err ->
                SafeErrorHandler.logDiagnostic(TAG, "apply_local_subtitle_uri", err)
                _state.update {
                    it.copy(
                        isApplyingSubtitle = false,
                        externalSubtitleError = SafeErrorHandler.toSafeMessage(err, "تعذر قراءة ملف الترجمة المحلي"),
                    )
                }
            }
        }
    }

    @VisibleForTesting
    internal fun isSubtitleSyncLoopActiveForTesting(): Boolean = subtitleSyncJob?.isActive == true

    @VisibleForTesting
    internal fun activateLoadedSubtitleZeroReload(loaded: LoadedExternalSubtitle) {
        externalSubtitleEngine.setLoadedSubtitles(
            cues = loaded.cues,
            label = loaded.label,
            localFilePath = loaded.localFilePath,
            player = activePlayer,
        )
        val cue = externalSubtitleEngine.currentCueText(
            positionMs = activePlayer?.currentPosition?.coerceAtLeast(0L) ?: _state.value.currentPositionMs,
            delayMs = _state.value.subtitleStyle.delayMs,
        )
        _state.update {
            it.copy(
                activeExternalSubtitleLabel = loaded.label,
                externalSubtitlesEnabled = true,
                hasExternalSubtitleLoaded = true,
                activeExternalCueText = cue,
                externalSubtitleError = null,
            )
        }
        syncSubtitleLoopState()
    }

    fun toggleExternalSubtitles() {
        if (!externalSubtitleEngine.hasLoadedTrack()) {
            _state.update { it.copy(externalSubtitleError = "لا يوجد ملف ترجمة خارجي محمّل حالياً.") }
            return
        }
        val next = !externalSubtitleEngine.isEnabled
        externalSubtitleEngine.setEnabled(next, activePlayer)
        val cue = if (next) {
            externalSubtitleEngine.currentCueText(
                positionMs = activePlayer?.currentPosition?.coerceAtLeast(0L) ?: _state.value.currentPositionMs,
                delayMs = _state.value.subtitleStyle.delayMs,
            )
        } else {
            null
        }
        _state.update {
            it.copy(
                externalSubtitlesEnabled = next,
                activeExternalCueText = cue,
            )
        }
        syncSubtitleLoopState()
    }

    fun updateSubtitleStyle(transform: (SubtitleStyleSettings) -> SubtitleStyleSettings) {
        viewModelScope.launch {
            addonPreferencesRepository.updateSubtitleStyle(transform)
        }
    }

    fun adjustSubtitleDelay(deltaMs: Int) {
        updateSubtitleStyle { current ->
            current.copy(delayMs = (current.delayMs + deltaMs).coerceIn(SubtitleStyleSettings.MIN_DELAY_MS, SubtitleStyleSettings.MAX_DELAY_MS))
        }
    }

    fun setSubtitleDelay(delayMs: Int) {
        updateSubtitleStyle { current ->
            current.copy(delayMs = delayMs.coerceIn(SubtitleStyleSettings.MIN_DELAY_MS, SubtitleStyleSettings.MAX_DELAY_MS))
        }
    }

    private fun refreshActiveSubtitleCue(explicitPosMs: Long? = null) {
        if (!externalSubtitleEngine.isEnabled || !externalSubtitleEngine.hasLoadedTrack()) {
            if (_state.value.activeExternalCueText != null) {
                _state.update { it.copy(activeExternalCueText = null) }
            }
            return
        }
        val pos = (explicitPosMs ?: activePlayer?.currentPosition ?: _state.value.currentPositionMs).coerceAtLeast(0L)
        val nextCue = externalSubtitleEngine.currentCueText(pos, _state.value.subtitleStyle.delayMs)
        if (_state.value.activeExternalCueText != nextCue) {
            _state.update { it.copy(activeExternalCueText = nextCue) }
        }
    }

    // -------------------------------------------------------------------------
    // External Audio (الصوت الخارجي) Controls
    // -------------------------------------------------------------------------

    private fun preloadExternalAudioCatalog() {
        externalAudioCatalogRepository.peekCached()?.let { preloaded ->
            if (preloaded.channels.isNotEmpty()) {
                _state.update { current ->
                    current.copy(
                        externalAudio = current.externalAudio.copy(
                            channels = preloaded.channels,
                            lastUpdatedAt = preloaded.updatedAt ?: current.externalAudio.lastUpdatedAt,
                            lastSyncedAtMs = preloaded.lastSyncedAtMs ?: current.externalAudio.lastSyncedAtMs,
                            catalogWarning = preloaded.warning,
                            catalogError = null,
                        ),
                    )
                }
            }
        }
        viewModelScope.launch {
            val cached = externalAudioCatalogRepository.preload()
            if (cached.channels.isNotEmpty()) {
                _state.update { current ->
                    val seeded = if (current.externalAudio.channels.isEmpty()) cached.channels else current.externalAudio.channels
                    current.copy(
                        externalAudio = current.externalAudio.copy(
                            channels = seeded,
                            lastUpdatedAt = cached.updatedAt ?: current.externalAudio.lastUpdatedAt,
                            lastSyncedAtMs = cached.lastSyncedAtMs ?: current.externalAudio.lastSyncedAtMs,
                            catalogWarning = current.externalAudio.catalogWarning ?: cached.warning,
                            catalogError = null,
                        ),
                    )
                }
            }
        }
        viewModelScope.launch {
            val cachedAddon = addonAudioCatalogRepository.preloadCached()
            if (cachedAddon != null && cachedAddon.addonEnabled && cachedAddon.channels.isNotEmpty()) {
                _state.update { current ->
                    val seeded = if (current.externalAudio.addonChannels.isEmpty()) {
                        cachedAddon.channels
                    } else {
                        current.externalAudio.addonChannels
                    }
                    current.copy(
                        externalAudio = current.externalAudio.copy(
                            addonAudioInstalled = cachedAddon.addonInstalled,
                            addonAudioEnabled = cachedAddon.addonEnabled,
                            activeAddonName = cachedAddon.addonName ?: current.externalAudio.activeAddonName,
                            addonChannels = seeded,
                            addonLastSyncedAtMs = current.externalAudio.addonLastSyncedAtMs ?: cachedAddon.lastSyncedAtMs,
                        ),
                    )
                }
            }
        }
    }

    fun openExternalAudioSheet() {
        val ramCached = externalAudioCatalogRepository.peekCached()
        _state.update { current ->
            val seededChannels = if (current.externalAudio.channels.isNotEmpty()) {
                current.externalAudio.channels
            } else {
                ramCached?.channels.orEmpty()
            }
            current.copy(
                showTrackSheet = false,
                externalAudio = current.externalAudio.copy(
                    isSheetVisible = true,
                    channels = seededChannels,
                    lastUpdatedAt = ramCached?.updatedAt ?: current.externalAudio.lastUpdatedAt,
                    lastSyncedAtMs = current.externalAudio.lastSyncedAtMs ?: ramCached?.lastSyncedAtMs,
                    catalogError = null,
                ),
            )
        }

        val currentExt = _state.value.externalAudio
        val activeTab = currentExt.selectedBrandFilter

        if (activeTab == AudioBrandFilter.AUDIO_ADDONS) {
            if (currentExt.addonAudioEnabled &&
                currentExt.addonChannels.isEmpty() &&
                !currentExt.isLoadingAddonCatalog &&
                currentExt.addonSyncStage == ExternalAudioSyncStage.IDLE
            ) {
                syncAddonAudioCatalog(forceRefresh = false)
            }
            // Passively load saved M3U cache from disk; only auto-sync M3U on first-ever empty open when addons produced no channels.
            if (currentExt.channels.isEmpty()) {
                viewModelScope.launch {
                    val diskCached = externalAudioCatalogRepository.preload()
                    if (diskCached.channels.isNotEmpty()) {
                        _state.update { current ->
                            val seeded = if (current.externalAudio.channels.isEmpty()) {
                                diskCached.channels
                            } else {
                                current.externalAudio.channels
                            }
                            current.copy(
                                externalAudio = current.externalAudio.copy(
                                    channels = seeded,
                                    lastUpdatedAt = diskCached.updatedAt ?: current.externalAudio.lastUpdatedAt,
                                    lastSyncedAtMs = current.externalAudio.lastSyncedAtMs ?: diskCached.lastSyncedAtMs,
                                    catalogWarning = current.externalAudio.catalogWarning ?: diskCached.warning,
                                    catalogError = null,
                                ),
                            )
                        }
                    } else if (_state.value.externalAudio.addonChannels.isEmpty() &&
                        _state.value.externalAudio.channels.isEmpty()
                    ) {
                        syncExternalAudioCatalog(forceRefresh = false)
                    }
                }
            }
            return
        }

        // Local catalog is decoupled from panel network sync:
        // if channels already exist locally, display them immediately without triggering network I/O.
        if (currentExt.channels.isNotEmpty()) {
            return
        }

        viewModelScope.launch {
            val diskCached = externalAudioCatalogRepository.preload()
            if (diskCached.channels.isNotEmpty()) {
                _state.update { current ->
                    val seeded = if (current.externalAudio.channels.isEmpty()) {
                        diskCached.channels
                    } else {
                        current.externalAudio.channels
                    }
                    current.copy(
                        externalAudio = current.externalAudio.copy(
                            channels = seeded,
                            lastUpdatedAt = diskCached.updatedAt ?: current.externalAudio.lastUpdatedAt,
                            lastSyncedAtMs = current.externalAudio.lastSyncedAtMs ?: diskCached.lastSyncedAtMs,
                            catalogWarning = diskCached.warning,
                            catalogError = null,
                        ),
                    )
                }
            } else if (_state.value.externalAudio.channels.isEmpty()) {
                syncExternalAudioCatalog(forceRefresh = false)
            }
        }
    }

    fun closeExternalAudioSheet() {
        _state.update {
            it.copy(externalAudio = it.externalAudio.copy(isSheetVisible = false))
        }
    }

    fun syncExternalAudioCatalog(forceRefresh: Boolean = true) {
        // Strict separation: syncExternalAudioCatalog() syncs M3U ONLY and never triggers Audio Addons.
        // Prevent duplicate concurrent M3U syncs on rapid double-taps.
        if (externalAudioCatalogJob?.isActive == true) {
            return
        }
        val generation = ++externalAudioCatalogGeneration
        externalAudioCatalogJob = viewModelScope.launch {
            var lastEmittedStage: ExternalAudioSyncStage? = null
            try {
                _state.update { current ->
                    current.copy(
                        externalAudio = current.externalAudio.copy(
                            isLoadingCatalog = true,
                            syncStage = ExternalAudioSyncStage.CONNECTING_PANEL,
                            syncStageMessage = ExternalAudioSyncStage.CONNECTING_PANEL.defaultMessageAr,
                            catalogError = null,
                            catalogWarning = null,
                        ),
                    )
                }

                val result = externalAudioCatalogRepository.syncFromPanelWithProgress(
                    forceRefresh = forceRefresh,
                ) { stage ->
                    lastEmittedStage = stage
                    if (externalAudioCatalogGeneration == generation &&
                        stage != ExternalAudioSyncStage.SUCCEEDED &&
                        stage != ExternalAudioSyncStage.FAILED
                    ) {
                        _state.update { current ->
                            current.copy(
                                externalAudio = current.externalAudio.copy(
                                    syncStage = stage,
                                    syncStageMessage = stage.defaultMessageAr,
                                ),
                            )
                        }
                    }
                }

                _state.update { current ->
                    val failed = lastEmittedStage == ExternalAudioSyncStage.FAILED ||
                        result.error != null ||
                        result.channels.isEmpty()
                    val mergedChannels = if (result.channels.isNotEmpty()) {
                        result.channels
                    } else {
                        current.externalAudio.channels
                    }
                    if (!failed) {
                        current.copy(
                            externalAudio = current.externalAudio.copy(
                                channels = mergedChannels,
                                lastUpdatedAt = result.updatedAt ?: current.externalAudio.lastUpdatedAt,
                                lastSyncedAtMs = result.lastSyncedAtMs ?: current.externalAudio.lastSyncedAtMs,
                                syncStage = ExternalAudioSyncStage.SUCCEEDED,
                                syncStageMessage = ExternalAudioSyncStage.SUCCEEDED.defaultMessageAr,
                                catalogWarning = result.warning,
                                catalogError = null,
                            ),
                        )
                    } else {
                        val reason = result.error?.let { SafeErrorHandler.sanitizeUserMessage(it) }
                            ?: result.warning?.let { SafeErrorHandler.sanitizeUserMessage(it) }
                            ?: ExternalAudioSyncStage.FAILED.defaultMessageAr
                        val failStageMsg = if (reason.startsWith(ExternalAudioSyncStage.FAILED.defaultMessageAr)) {
                            reason
                        } else {
                            "${ExternalAudioSyncStage.FAILED.defaultMessageAr}: $reason"
                        }
                        current.copy(
                            externalAudio = current.externalAudio.copy(
                                channels = mergedChannels,
                                lastUpdatedAt = result.updatedAt ?: current.externalAudio.lastUpdatedAt,
                                lastSyncedAtMs = current.externalAudio.lastSyncedAtMs ?: result.lastSyncedAtMs,
                                syncStage = ExternalAudioSyncStage.FAILED,
                                syncStageMessage = failStageMsg,
                                catalogWarning = result.warning?.let { SafeErrorHandler.sanitizeUserMessage(it) },
                                catalogError = if (mergedChannels.isEmpty()) reason else null,
                            ),
                        )
                    }
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (e: Exception) {
                SafeErrorHandler.logDiagnostic(TAG, "sync_external_audio_catalog", e)
                _state.update { current ->
                    val hasChannels = current.externalAudio.channels.isNotEmpty()
                    val reason = SafeErrorHandler.toSafeMessage(e, "تعذّر تحميل قائمة الصوت الخارجي")
                    current.copy(
                        externalAudio = current.externalAudio.copy(
                            syncStage = ExternalAudioSyncStage.FAILED,
                            syncStageMessage = "${ExternalAudioSyncStage.FAILED.defaultMessageAr}: $reason",
                            catalogWarning = if (hasChannels) {
                                "${ExternalAudioSyncStage.FAILED.defaultMessageAr}: $reason — تم الاحتفاظ بالنسخة المحلية"
                            } else {
                                null
                            },
                            catalogError = if (hasChannels) null else reason,
                        ),
                    )
                }
            } finally {
                if (externalAudioCatalogGeneration == generation) {
                    _state.update { current ->
                        current.copy(
                            externalAudio = current.externalAudio.copy(isLoadingCatalog = false),
                        )
                    }
                }
            }
        }
    }

    fun setExternalAudioSearchQuery(query: String) {
        _state.update {
            it.copy(externalAudio = it.externalAudio.copy(searchQuery = query))
        }
    }

    fun setExternalAudioBrandFilter(filter: AudioBrandFilter) {
        _state.update {
            it.copy(externalAudio = it.externalAudio.copy(selectedBrandFilter = filter))
        }
        if (filter == AudioBrandFilter.AUDIO_ADDONS &&
            _state.value.externalAudio.addonAudioEnabled &&
            _state.value.externalAudio.addonChannels.isEmpty() &&
            !_state.value.externalAudio.isLoadingAddonCatalog &&
            _state.value.externalAudio.addonSyncStage == ExternalAudioSyncStage.IDLE
        ) {
            syncAddonAudioCatalog(forceRefresh = false)
        }
    }

    fun selectExternalAudioChannel(channel: ExternalAudioChannel) {
        val selectionStartedAtMs = SystemClock.elapsedRealtime()
        val selectionGen = ++addonAudioSelectionGeneration
        addonAudioSelectJob?.cancel()
        externalAudioController.recordChannelSelectionTimestamp(selectionStartedAtMs)
        addonAudioSelectJob = viewModelScope.launch {
            val warning = checkConcurrentConnectionWarning(channel)
            val extState = _state.value.externalAudio
            val videoPos = activePlayer?.currentPosition?.coerceAtLeast(0L) ?: _state.value.currentPositionMs
            val isLive = _state.value.mediaType == MediaType.LIVE
            val isPrimaryPaused = !(activePlayer?.playWhenReady ?: true)

            _state.update {
                it.copy(
                    externalAudio = it.externalAudio.copy(
                        activeChannel = channel,
                        status = ExternalAudioStatus.CONNECTING,
                        statusMessage = if (channel.sourceType == ExternalAudioSourceType.ADDON) {
                            "جارٍ جلب رابط البث لـ ${channel.name}..."
                        } else {
                            "جارٍ الاتصال بـ ${channel.name}..."
                        },
                        errorMessage = null,
                        isPcmVerified = false,
                        connectionLimitWarning = warning,
                    ),
                )
            }

            val resolvedChannel = if (channel.sourceType == ExternalAudioSourceType.ADDON) {
                val streamResult = addonAudioCatalogRepository.resolveStreamForChannel(channel)
                if (addonAudioSelectionGeneration != selectionGen) return@launch
                if (streamResult.isFailure) {
                    val rawErr = streamResult.exceptionOrNull()
                    SafeErrorHandler.logDiagnostic(TAG, "resolve_addon_audio_stream", rawErr)
                    val errMsg = SafeErrorHandler.toSafeMessage(rawErr, "تعذّر جلب رابط الصوت من الإضافة")
                    _state.update {
                        it.copy(
                            externalAudio = it.externalAudio.copy(
                                status = ExternalAudioStatus.ERROR,
                                statusMessage = null,
                                errorMessage = errMsg,
                                isPcmVerified = false,
                            ),
                        )
                    }
                    return@launch
                }
                val resolved = streamResult.getOrThrow()
                _state.update {
                    it.copy(
                        externalAudio = it.externalAudio.copy(
                            activeChannel = resolved,
                            statusMessage = "جارٍ الاتصال بـ ${resolved.name}...",
                        ),
                    )
                }
                resolved
            } else {
                channel
            }

            if (addonAudioSelectionGeneration != selectionGen) return@launch
            externalAudioController.attach(
                channel = resolvedChannel,
                initialVideoPositionMs = videoPos,
                isVideoLive = isLive,
                initialOffsetMs = extState.syncOffsetMs,
                volumePercent = extState.volumePercent,
                loudnessBoostEnabled = extState.loudnessBoostEnabled,
                startPaused = isPrimaryPaused,
            )
        }
    }

    fun detachExternalAudio() {
        addonAudioSelectionGeneration++
        addonAudioSelectJob?.cancel()
        externalAudioController.detach()
        activePlayer?.let { controller ->
            if (controller.volume != 1f) {
                controller.volume = 1f
            }
        }
        _state.update {
            it.copy(
                externalAudio = it.externalAudio.copy(
                    activeChannel = null,
                    status = ExternalAudioStatus.IDLE,
                    statusMessage = null,
                    errorMessage = null,
                    retryAttempt = 0,
                    isPcmVerified = false,
                    connectionLimitWarning = null,
                    activeSourceLabel = null,
                ),
            )
        }
    }

    fun setExternalAudioVolume(percent: Int) {
        val clamped = percent.coerceIn(0, 100)
        _state.update {
            it.copy(externalAudio = it.externalAudio.copy(volumePercent = clamped))
        }
        externalAudioController.setVolumePercent(clamped)
    }

    fun toggleExternalAudioLoudnessBoost() {
        val next = !_state.value.externalAudio.loudnessBoostEnabled
        _state.update {
            it.copy(externalAudio = it.externalAudio.copy(loudnessBoostEnabled = next))
        }
        externalAudioController.setLoudnessBoostEnabled(next)
    }

    fun adjustExternalAudioOffset(deltaMs: Long) {
        val current = _state.value.externalAudio.syncOffsetMs
        val next = ExternalAudioSyncPolicy.clampOffsetMs(current + deltaMs)
        _state.update {
            it.copy(externalAudio = it.externalAudio.copy(syncOffsetMs = next))
        }
        val videoPos = activePlayer?.currentPosition?.coerceAtLeast(0L) ?: _state.value.currentPositionMs
        externalAudioController.applySyncOffset(
            offsetMs = next,
            videoPositionMs = videoPos,
            isVideoLive = _state.value.mediaType == MediaType.LIVE,
        )
    }

    fun resetExternalAudioOffset() {
        _state.update {
            it.copy(externalAudio = it.externalAudio.copy(syncOffsetMs = 0L))
        }
        val videoPos = activePlayer?.currentPosition?.coerceAtLeast(0L) ?: _state.value.currentPositionMs
        externalAudioController.applySyncOffset(
            offsetMs = 0L,
            videoPositionMs = videoPos,
            isVideoLive = _state.value.mediaType == MediaType.LIVE,
        )
    }

    /**
     * External-audio channels are imported from the separately configured panel M3U.
     * Hostname equality cannot prove that the audio and video streams share an IPTV
     * account: providers commonly use shared domains/CDNs for independent accounts.
     * Do not warn or block playback based on hostname or the primary subscription's
     * max-connections setting. Let the external provider's actual response determine
     * whether its own account limit has been reached.
     */
    @Suppress("UNUSED_PARAMETER")
    private suspend fun checkConcurrentConnectionWarning(audioChannel: ExternalAudioChannel): String? = null

    fun openTrackSheet() = _state.update {
        it.copy(
            showTrackSheet = true,
            showChannelGuide = false,
            externalSubtitleError = null,
            externalAudio = it.externalAudio.copy(isSheetVisible = false),
        )
    }
    fun closeTrackSheet() = _state.update { it.copy(showTrackSheet = false, externalSubtitleError = null) }

    fun showControls() = _state.update { it.copy(showControls = true) }
    fun hideControls() = _state.update { it.copy(showControls = false) }

    fun openChannelGuide() {
        val current = _state.value
        if (current.mediaType != MediaType.LIVE || current.allChannels.isEmpty()) return
        val initialFocusId = current.guideFocusedChannelId
            ?.takeIf { id -> current.allChannels.any { it.id == id } }
            ?: current.channel?.id
            ?: current.allChannels.firstOrNull()?.id
        val focusIndex = if (initialFocusId != null && current.guideSelectedGroup == null && current.guideScrollIndex == 0) {
            current.allChannels.indexOfFirst { it.id == initialFocusId }.coerceAtLeast(0)
        } else {
            current.guideScrollIndex
        }
        _state.update {
            it.copy(
                showChannelGuide = true,
                showControls = false,
                showTrackSheet = false,
                externalAudio = it.externalAudio.copy(isSheetVisible = false),
                guideFocusedChannelId = initialFocusId,
                guideScrollIndex = focusIndex,
            )
        }
        initialFocusId?.let { id ->
            current.allChannels.firstOrNull { it.id == id }?.let(::loadGuideFocusedEpg)
        }
    }

    fun closeChannelGuide(scrollIndex: Int? = null, scrollOffset: Int? = null) {
        guideEpgJob?.cancel()
        _state.update {
            it.copy(
                showChannelGuide = false,
                guideScrollIndex = scrollIndex ?: it.guideScrollIndex,
                guideScrollOffset = scrollOffset ?: it.guideScrollOffset,
            )
        }
    }

    fun selectGuideGroup(group: String?) {
        val channels = _state.value.allChannels
        val matching = filterGuideChannels(channels, group)
        val currentFocused = _state.value.guideFocusedChannelId
        val nextFocus = currentFocused?.takeIf { id -> matching.any { it.id == id } }
            ?: matching.firstOrNull()?.id
        _state.update {
            it.copy(
                guideSelectedGroup = group,
                guideScrollIndex = 0,
                guideScrollOffset = 0,
                guideFocusedChannelId = nextFocus,
            )
        }
        nextFocus?.let { id -> matching.firstOrNull { it.id == id }?.let(::loadGuideFocusedEpg) }
    }

    fun setGuideFocusedChannel(channel: Channel) {
        if (_state.value.guideFocusedChannelId == channel.id) return
        _state.update { it.copy(guideFocusedChannelId = channel.id) }
        loadGuideFocusedEpg(channel)
    }

    fun selectChannelFromGuide(
        channel: Channel,
        scrollIndex: Int? = null,
        scrollOffset: Int? = null,
    ) {
        guideEpgJob?.cancel()
        _state.update {
            it.copy(
                showChannelGuide = false,
                showControls = true,
                guideFocusedChannelId = channel.id,
                guideScrollIndex = scrollIndex ?: it.guideScrollIndex,
                guideScrollOffset = scrollOffset ?: it.guideScrollOffset,
            )
        }
        loadItem(channel.id, MediaType.LIVE)
    }

    private fun loadGuideFocusedEpg(channel: Channel) {
        guideEpgJob?.cancel()
        guideEpgJob = viewModelScope.launch {
            _state.update { it.copy(guideFocusedEpg = ChannelEpgSummary()) }
            delay(100L)
            val quick = runCatching { channelRepository.fetchShortEpgIfNeeded(channel) }
                .getOrDefault(ChannelEpgSummary())
            if (_state.value.guideFocusedChannelId == channel.id && (quick.current != null || quick.next != null)) {
                _state.update { it.copy(guideFocusedEpg = quick) }
            }
            channelRepository.observeChannelEpg(channel).collect { summary ->
                if (_state.value.guideFocusedChannelId == channel.id && (summary.current != null || summary.next != null)) {
                    _state.update { it.copy(guideFocusedEpg = summary) }
                }
            }
        }
    }

    private fun applyDefaultTrackSelectionForChannel(controller: Player) {
        val currentParams = controller.trackSelectionParameters as androidx.media3.common.TrackSelectionParameters?
            ?: return
        val resetParams = PlayerMediaHelper.buildChannelResetTrackParameters(currentParams, currentPrefs)
        if (currentParams != resetParams) {
            controller.trackSelectionParameters = resetParams
        }
    }

    private fun resolveChannelDisplayNumber(channel: Channel?, index: Int): Int? =
        channel?.channelNumber?.takeIf { it > 0 } ?: if (index >= 0) (index + 1) else null

    private fun filterGuideChannels(channels: List<Channel>, group: String?): List<Channel> =
        when (group) {
            null -> channels
            GUIDE_GROUP_FAVORITES -> channels.filter { it.isFavorite }
            else -> channels.filter { it.groupTitle == group }
        }

    fun stopAndExit() {
        activeSessionId = sessionIdGenerator.incrementAndGet()
        activeAttemptToken = 0L
        lastFailedAttemptToken = 0L
        transitionInFlight = false
        loadItemJob?.cancel()
        retryJob?.cancel()
        surfaceWaitJob?.cancel()
        surfaceWaitJob = null
        pendingStartRequest = null
        lastAudioCapableCandidateIndex = null
        videoFallbackTriggeredForKey = null
        failedCandidateIndices.clear()
        candidateRetryEligibility.clear()
        activeItemKey = null
        lastSubmittedUrl = null
        progressJob?.cancel()
        subtitleSyncJob?.cancel()
        epgJob?.cancel()
        externalAudioCatalogJob?.cancel()
        addonAudioCatalogJob?.cancel()
        addonAudioSelectJob?.cancel()
        detachExternalAudio()
        externalAudioController.release()
        persistResumePosition()
        activePlayer?.let { controller ->
            controller.volume = 1f
            controller.stop()
            controller.clearMediaItems()
        }
        _state.update {
            it.copy(
                hasRenderedFirstFrame = false,
                hasSelectedVideoTrack = false,
                hasVideoTracksInStream = false,
                videoPlaybackState = VideoPlaybackState.IDLE,
                videoWidth = 0,
                videoHeight = 0,
            )
        }
    }

    private fun startProgressLoop() {
        progressJob?.cancel()
        progressJob = viewModelScope.launch {
            var tick = 0
            while (isActive) {
                val controller = activePlayer
                if (controller != null) {
                    val pos = controller.currentPosition.coerceAtLeast(0L)
                    val dur = controller.duration.coerceAtLeast(0L)
                    _state.update { it.copy(currentPositionMs = pos, durationMs = dur) }
                    if (_state.value.externalAudio.isAttached && controller.isPlaying) {
                        externalAudioController.syncWithVideoPosition(
                            videoPositionMs = pos,
                            isVideoLive = _state.value.mediaType == MediaType.LIVE,
                            videoLiveOffsetMs = controller.currentLiveOffset,
                            forceSeek = false,
                        )
                    }
                    if (tick % 5 == 0 && controller.isPlaying) {
                        persistResumePosition()
                    }
                }
                tick++
                delay(1_000L)
            }
        }
    }

    private fun syncSubtitleLoopState() {
        val shouldPoll = activePlayer != null &&
            externalSubtitleEngine.isEnabled &&
            externalSubtitleEngine.hasLoadedTrack()
        if (!shouldPoll) {
            subtitleSyncJob?.cancel()
            subtitleSyncJob = null
            return
        }
        if (subtitleSyncJob?.isActive == true) return
        subtitleSyncJob = viewModelScope.launch {
            while (isActive) {
                val controller = activePlayer
                if (controller == null || !externalSubtitleEngine.isEnabled || !externalSubtitleEngine.hasLoadedTrack()) {
                    break
                }
                refreshActiveSubtitleCue(controller.currentPosition)
                delay(if (controller.isPlaying) 100L else 250L)
            }
            subtitleSyncJob = null
        }
    }

    private fun persistResumePosition() {
        val currentChannel = _state.value.channel ?: return
        if (currentChannel.mediaType == MediaType.LIVE) return
        val pos = activePlayer?.currentPosition?.coerceAtLeast(0L) ?: return
        if (pos > 0L) {
            viewModelScope.launch {
                channelRepository.updateResumePosition(currentChannel.id, currentChannel.mediaType, pos)
            }
        }
    }

    override fun onCleared() {
        telemetryUnregister?.invoke()
        telemetryUnregister = null
        activeSessionId = sessionIdGenerator.incrementAndGet()
        activeAttemptToken = 0L
        transitionInFlight = false
        controllerConnectJob?.cancel()
        controllerConnectJob = null
        loadItemJob?.cancel()
        retryJob?.cancel()
        surfaceWaitJob?.cancel()
        surfaceWaitJob = null
        pendingStartRequest = null
        attachedSurfacePlayer = null
        progressJob?.cancel()
        subtitleSyncJob?.cancel()
        epgJob?.cancel()
        guideEpgJob?.cancel()
        externalAudioController.release()
        activePlayer?.volume = 1f
        activePlayer?.removeListener(playerListener)
        activePlayer = null
        _boundPlayer.value = null
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        super.onCleared()
    }

    companion object {
        private const val TAG = "PlayerViewModel"
        private const val MAX_PLAYBACK_CANDIDATES = 6
        private const val MAX_DIAGNOSTIC_HISTORY = 32
        private const val SURFACE_ATTACH_WAIT_MS = 250L
        private const val FALLBACK_IPTV_USER_AGENT = "VLC/3.0.20 LibVLC/3.0.20"
        const val GUIDE_GROUP_FAVORITES = "__favorites__"
    }
}
