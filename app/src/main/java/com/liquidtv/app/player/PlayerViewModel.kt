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
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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
class PlayerViewModel @Inject constructor(
    private val channelRepository: ChannelRepository,
    private val userPreferencesRepository: UserPreferencesRepository,
    private val addonPreferencesRepository: AddonPreferencesRepository,
    private val stremioAddonClient: StremioAddonClient,
    private val subscriptionRepository: SubscriptionRepository,
    private val externalAudioCatalogRepository: ExternalAudioCatalogRepository,
    private val addonAudioCatalogRepository: AddonAudioCatalogRepository,
    private val externalAudioController: ExternalAudioController,
    @ApplicationContext private val context: Context,
) : ViewModel() {

    constructor(
        channelRepository: ChannelRepository,
        userPreferencesRepository: UserPreferencesRepository,
        addonPreferencesRepository: AddonPreferencesRepository,
        stremioAddonClient: StremioAddonClient,
        subscriptionRepository: SubscriptionRepository,
        externalAudioCatalogRepository: ExternalAudioCatalogRepository,
        externalAudioController: ExternalAudioController,
        context: Context,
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
    private var addonAudioSelectionGeneration: Long = 0L
    private var lastObservedAddonManifestUrl: String? = null
    private var activeSeriesId: String? = null
    private var activeItemKey: String? = null
    private var lastSubmittedUrl: String? = null
    private var pendingStartRequest: (() -> Unit)? = null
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
    private var videoFallbackTriggeredForCandidateIndex: Int = -1

    private data class PlaybackCandidate(
        val url: String,
        val explicitExtension: String?,
        val forceAutoSniff: Boolean = false,
        val headers: Map<String, String> = emptyMap(),
    )

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            val player = activePlayer ?: return
            val hasError = playbackState == Player.STATE_IDLE && player.playerError != null
            if (playbackState == Player.STATE_READY) {
                retryJob?.cancel()
                val videoSummary = PlayerMediaHelper.inspectVideoTracks(player.currentTracks)
                if (videoSummary.hasSelectedVideoTrack) {
                    lastAudioCapableCandidateIndex = null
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
                    )
                }
                refreshActiveSubtitleCue()
                maybeFallbackForMissingVideoTrack(player, videoSummary)
            } else {
                _state.update {
                    it.copy(
                        isBuffering = playbackState == Player.STATE_BUFFERING,
                        isPlaying = player.isPlaying,
                        isError = hasError,
                    )
                }
            }

            if (playbackState == Player.STATE_ENDED) {
                handlePlaybackEnded()
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            _state.update { it.copy(isPlaying = isPlaying) }
            if (!isPlaying) {
                persistResumePosition()
            }
            refreshActiveSubtitleCue()
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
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
            refreshActiveSubtitleCue(newPosition.positionMs)
            if (_state.value.externalAudio.isAttached &&
                _state.value.mediaType != MediaType.LIVE &&
                reason == Player.DISCONTINUITY_REASON_SEEK
            ) {
                externalAudioController.syncWithVideoPosition(
                    videoPositionMs = newPosition.positionMs.coerceAtLeast(0L),
                    isVideoLive = false,
                    forceSeek = true,
                )
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
            val videoSummary = PlayerMediaHelper.inspectVideoTracks(tracks)
            if (videoSummary.hasSelectedVideoTrack) {
                lastAudioCapableCandidateIndex = null
            }
            _state.update {
                it.copy(
                    audioTracks = PlayerMediaHelper.extractTracks(tracks, C.TRACK_TYPE_AUDIO),
                    subtitleTracks = PlayerMediaHelper.extractTracks(tracks, C.TRACK_TYPE_TEXT),
                    hasVideoTracksInStream = videoSummary.hasVideoTrackGroups,
                    hasSelectedVideoTrack = videoSummary.hasSelectedVideoTrack,
                )
            }
            val player = activePlayer ?: return
            if (player.playbackState == Player.STATE_READY) {
                maybeFallbackForMissingVideoTrack(player, videoSummary)
            }
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            _state.update {
                it.copy(
                    videoWidth = videoSize.width,
                    videoHeight = videoSize.height,
                )
            }
        }

        override fun onRenderedFirstFrame() {
            _state.update { it.copy(hasRenderedFirstFrame = true) }
        }

        override fun onPlayerError(error: PlaybackException) {
            handlePlaybackError(error)
        }
    }

    init {
        connectMediaController()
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
                    pendingStartRequest = null
                    req.invoke()
                }
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        isBuffering = false,
                        isError = true,
                        errorMessage = "تعذّر بدء خدمة التشغيل (${e.localizedMessage ?: "خطأ"}).",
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
        req.invoke()
    }

    @VisibleForTesting
    internal fun attachPlayerForTesting(player: Player, waitForSurfaceAttach: Boolean = false) {
        controllerConnectJob?.cancel()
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
            addonPreferencesRepository.installedAddons.collect { addons ->
                val addon = addonAudioCatalogRepository.findCandidateAddon(addons)
                if (addon == null) {
                    lastObservedAddonManifestUrl = null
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
                    addonAudioCatalogJob?.cancel()
                    val activeAddonPlaying = _state.value.externalAudio.activeChannel?.sourceType == ExternalAudioSourceType.ADDON
                    if (activeAddonPlaying) {
                        detachExternalAudio()
                    }
                    _state.update { current ->
                        current.copy(
                            externalAudio = current.externalAudio.copy(
                                addonChannels = emptyList(),
                                isLoadingAddonCatalog = false,
                                addonAudioInstalled = true,
                                addonAudioEnabled = false,
                                activeAddonName = addon.name,
                                addonAudioError = "إضافة ${addon.name} معطّلة حالياً. فعّلها من شاشة الإضافات لاستخدام قنوات الصوت.",
                            ),
                        )
                    }
                    return@collect
                }

                val urlChanged = !addon.url.equals(lastObservedAddonManifestUrl, ignoreCase = true)
                val wasDisabledOrEmpty = !_state.value.externalAudio.addonAudioEnabled ||
                    _state.value.externalAudio.addonChannels.isEmpty()
                if (urlChanged) {
                    lastObservedAddonManifestUrl = addon.url
                    addonAudioCatalogRepository.clearCache()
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
                if (urlChanged || (wasDisabledOrEmpty && _state.value.externalAudio.isSheetVisible)) {
                    syncAddonAudioCatalog(forceRefresh = urlChanged)
                }
            }
        }
    }

    fun syncAddonAudioCatalog(forceRefresh: Boolean = true) {
        if (addonAudioCatalogJob?.isActive == true && !forceRefresh) {
            return
        }
        addonAudioCatalogJob?.cancel()
        addonAudioCatalogJob = viewModelScope.launch {
            _state.update { current ->
                current.copy(
                    externalAudio = current.externalAudio.copy(
                        isLoadingAddonCatalog = true,
                        addonAudioError = null,
                    ),
                )
            }
            val outcome = addonAudioCatalogRepository.loadCatalog(forceRefresh = forceRefresh)
            _state.update { current ->
                current.copy(
                    externalAudio = current.externalAudio.copy(
                        isLoadingAddonCatalog = false,
                        addonAudioInstalled = outcome.addonInstalled,
                        addonAudioEnabled = outcome.addonEnabled,
                        activeAddonName = outcome.addonName ?: current.externalAudio.activeAddonName,
                        addonChannels = if (outcome.addonEnabled) {
                            outcome.channels.ifEmpty {
                                if (outcome.errorMessage == null) emptyList() else current.externalAudio.addonChannels
                            }
                        } else {
                            emptyList()
                        },
                        addonAudioError = outcome.errorMessage,
                    ),
                )
            }
        }
    }

    fun loadItem(itemId: String, mediaType: MediaType = MediaType.LIVE) {
        val key = "${mediaType.name}:$itemId"
        if (activeItemKey == key && !_state.value.isError && lastSubmittedUrl != null) {
            return
        }
        loadItemJob?.cancel()
        retryJob?.cancel()
        epgJob?.cancel()
        activeItemKey = key
        activeSeriesId = null
        resetExternalSubtitlesForNewItem()
        detachExternalAudio()
        externalAudioController.startSession()

        loadItemJob = viewModelScope.launch {
            when (mediaType) {
                MediaType.SERIES_EPISODE -> {
                    val episode = channelRepository.getEpisodeById(itemId)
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
                    startPlayback(syntheticChannel, resumeMs = episode.resumePositionMs)
                    channelRepository.recordEpisodeWatch(episode.id, episode.resumePositionMs, (episode.durationSec ?: 0) * 1000L)
                }
                MediaType.LIVE, MediaType.MOVIE -> {
                    // Clear stale EPG and track lists immediately before async lookup so old channel metadata never leaks.
                    _state.update {
                        it.copy(
                            epgSummary = ChannelEpgSummary(),
                            audioTracks = emptyList(),
                            subtitleTracks = emptyList(),
                            isBuffering = true,
                            isError = false,
                            errorMessage = null,
                        )
                    }
                    val channel = channelRepository.getChannelById(itemId)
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
                    startPlayback(channel, resumeMs = startPos)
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
    ) {
        if (resetCandidatePlan || activeCandidateChannelId != channel.id || activeCandidates.isEmpty()) {
            activeCandidateChannelId = channel.id
            activeInitialResumeMs = if (channel.mediaType != MediaType.LIVE) resumeMs.coerceAtLeast(0L) else 0L
            activeCandidates = buildInitialCandidates(channel)
            activeCandidateIndex = 0
            candidatesResolvedFromRepo = false
            uaFallbackInjected = false
            lastAudioCapableCandidateIndex = null
            videoFallbackTriggeredForCandidateIndex = -1
        }
        startCandidateAt(channel, activeCandidateIndex, resumeMs)
    }

    private fun startCandidateAt(
        channel: Channel,
        candidateIndex: Int,
        resumeMs: Long,
    ) {
        val candidate = activeCandidates.getOrNull(candidateIndex)
            ?: PlaybackCandidate(
                url = channel.streamUrl,
                explicitExtension = channel.containerExtension,
                forceAutoSniff = false,
                headers = channel.httpHeaders,
            )
        lastSubmittedUrl = candidate.url
        _state.update {
            it.copy(
                audioTracks = emptyList(),
                subtitleTracks = emptyList(),
                hasRenderedFirstFrame = false,
                hasSelectedVideoTrack = false,
                hasVideoTracksInStream = false,
                videoWidth = 0,
                videoHeight = 0,
            )
        }
        val action = {
            val controller = activePlayer
            if (controller != null) {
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
            pendingStartRequest = action
            if (current != null) {
                surfaceWaitJob?.cancel()
                surfaceWaitJob = viewModelScope.launch {
                    val signal = surfaceAttachedDeferred ?: CompletableDeferred<Unit>().also {
                        surfaceAttachedDeferred = it
                    }
                    withTimeoutOrNull(SURFACE_ATTACH_WAIT_MS) {
                        signal.await()
                    }
                    pendingStartRequest?.let { req ->
                        pendingStartRequest = null
                        req.invoke()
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
        if (videoFallbackTriggeredForCandidateIndex == activeCandidateIndex) return
        val activeChannel = _state.value.channel ?: return

        videoFallbackTriggeredForCandidateIndex = activeCandidateIndex
        if (lastAudioCapableCandidateIndex == null) {
            lastAudioCapableCandidateIndex = activeCandidateIndex
        }

        val playerPos = player.currentPosition.coerceAtLeast(0L)
        val resumeAt = if (activeChannel.mediaType != MediaType.LIVE) {
            if (playerPos > 5_000L) playerPos else activeInitialResumeMs
        } else 0L

        retryJob?.cancel()
        retryJob = viewModelScope.launch {
            resolveAndAppendFallbackCandidates(activeChannel, httpStatusCode = null)
            if (isActive &&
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
                startCandidateAt(activeChannel, activeCandidateIndex, resumeAt)
            }
        }
    }

    private fun buildInitialCandidates(channel: Channel): MutableList<PlaybackCandidate> {
        val list = mutableListOf<PlaybackCandidate>()
        val seen = HashSet<String>()

        fun addCandidate(url: String, ext: String?, autoSniff: Boolean, headers: Map<String, String>) {
            val clean = url.trim()
            if (clean.isEmpty()) return
            val ua = headers.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value.orEmpty()
            val key = "$clean|${if (autoSniff) "AUTO" else ext.orEmpty()}|$ua"
            if (seen.add(key) && list.size < MAX_PLAYBACK_CANDIDATES) {
                list += PlaybackCandidate(clean, ext, autoSniff, headers)
            }
        }

        // Primary candidate always runs first with exact stored URL & declared extension
        addCandidate(channel.streamUrl, channel.containerExtension, autoSniff = false, headers = channel.httpHeaders)

        // Secondary quick candidate: let Media3 sniff container without explicit extension hint
        if (PlayerMediaHelper.detectMimeType(channel.streamUrl, channel.containerExtension) != null) {
            addCandidate(channel.streamUrl, null, autoSniff = true, headers = channel.httpHeaders)
        }

        return list
    }

    private suspend fun resolveAndAppendFallbackCandidates(
        channel: Channel,
        httpStatusCode: Int?,
    ) {
        fun addUnique(candidate: PlaybackCandidate) {
            if (activeCandidates.size >= MAX_PLAYBACK_CANDIDATES) return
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

        if (!candidatesResolvedFromRepo) {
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
                        xtreamCandidates.forEach { xc ->
                            addUnique(
                                PlaybackCandidate(
                                    url = xc.url,
                                    explicitExtension = xc.explicitExtension,
                                    forceAutoSniff = xc.forceAutoSniff,
                                    headers = channel.httpHeaders,
                                ),
                            )
                        }
                    }
                }
            } else if (channel.mediaType == MediaType.LIVE) {
                // Lightweight URL suffix swap even when subscription credentials are absent
                val cleanUrl = channel.streamUrl.trim()
                val lower = cleanUrl.lowercase()
                when {
                    lower.endsWith(".ts") -> {
                        val base = cleanUrl.dropLast(3)
                        addUnique(PlaybackCandidate("$base.m3u8", "m3u8", false, channel.httpHeaders))
                        addUnique(PlaybackCandidate(base, null, true, channel.httpHeaders))
                    }
                    lower.endsWith(".m3u8") -> {
                        val base = cleanUrl.dropLast(5)
                        addUnique(PlaybackCandidate("$base.ts", "ts", false, channel.httpHeaders))
                        addUnique(PlaybackCandidate(base, null, true, channel.httpHeaders))
                    }
                }
            }
        }

        val hasCustomUa = channel.httpHeaders.keys.any { it.equals("User-Agent", ignoreCase = true) }
        val shouldTryUa = httpStatusCode != null && httpStatusCode in setOf(400, 403, 405, 406, 503)
        if (shouldTryUa && !hasCustomUa && !uaFallbackInjected) {
            uaFallbackInjected = true
            val fallbackHeaders = channel.httpHeaders + ("User-Agent" to FALLBACK_IPTV_USER_AGENT)
            addUnique(
                PlaybackCandidate(
                    url = channel.streamUrl,
                    explicitExtension = null,
                    forceAutoSniff = true,
                    headers = fallbackHeaders,
                ),
            )
            val canonicalAlternate = activeCandidates.firstOrNull {
                it.url != channel.streamUrl &&
                    !it.headers.keys.any { k -> k.equals("User-Agent", ignoreCase = true) }
            }
            if (canonicalAlternate != null) {
                addUnique(
                    canonicalAlternate.copy(
                        headers = canonicalAlternate.headers + ("User-Agent" to FALLBACK_IPTV_USER_AGENT),
                    ),
                )
            }
        }
    }

    private fun handlePlaybackError(error: PlaybackException) {
        val currentState = _state.value
        val activeChannel = currentState.channel ?: return

        if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
            activePlayer?.let {
                it.seekToDefaultPosition()
                it.prepare()
            }
            return
        }

        val httpStatusCode = PlayerMediaHelper.extractHttpStatusCode(error)
        Log.w(
            TAG,
            "Playback failed: item=${activeChannel.id} type=${activeChannel.mediaType} " +
                "candidate=${activeCandidateIndex + 1}/${activeCandidates.size.coerceAtLeast(1)} " +
                "url=${LogSanitizer.sanitizeUrl(lastSubmittedUrl)} cause=${PlayerMediaHelper.describeRootCause(error)}",
        )

        val playerPos = activePlayer?.currentPosition?.coerceAtLeast(0L) ?: 0L
        val resumeAt = if (activeChannel.mediaType != MediaType.LIVE) {
            if (playerPos > 5_000L) playerPos else activeInitialResumeMs
        } else 0L

        val maxRetries = currentPrefs.maxRetries.coerceIn(0, 5)
        val permanent = PlayerMediaHelper.isPermanentError(error)
        val tryAlternate = PlayerMediaHelper.shouldTryAlternateCandidate(error)

        retryJob?.cancel()
        retryJob = viewModelScope.launch {
            if (tryAlternate) {
                resolveAndAppendFallbackCandidates(activeChannel, httpStatusCode)
                if (isActive && _state.value.channel?.id == activeChannel.id &&
                    activeCandidateIndex + 1 < activeCandidates.size
                ) {
                    activeCandidateIndex++
                    _state.update {
                        it.copy(
                            isRetrying = true,
                            isBuffering = true,
                            isError = false,
                            errorMessage = "جارٍ تجربة صيغة بث بديلة...",
                        )
                    }
                    startCandidateAt(activeChannel, activeCandidateIndex, resumeAt)
                    return@launch
                }
            }

            val fallbackAudioIdx = lastAudioCapableCandidateIndex
            if (fallbackAudioIdx != null &&
                fallbackAudioIdx != activeCandidateIndex &&
                fallbackAudioIdx in activeCandidates.indices &&
                isActive &&
                _state.value.channel?.id == activeChannel.id
            ) {
                lastAudioCapableCandidateIndex = null
                activeCandidateIndex = fallbackAudioIdx
                videoFallbackTriggeredForCandidateIndex = fallbackAudioIdx
                _state.update {
                    it.copy(
                        isRetrying = false,
                        isBuffering = true,
                        isError = false,
                        errorMessage = null,
                    )
                }
                startCandidateAt(activeChannel, activeCandidateIndex, resumeAt)
                return@launch
            }

            val nextAttempt = currentState.retryAttempt + 1
            if (!permanent && nextAttempt <= maxRetries) {
                _state.update {
                    it.copy(
                        isRetrying = true,
                        isBuffering = true,
                        isError = false,
                        retryAttempt = nextAttempt,
                        maxRetries = maxRetries,
                        errorMessage = "إعادة الاتصال ($nextAttempt/$maxRetries)...",
                    )
                }
                delay(PlayerMediaHelper.backoffDelayMs(nextAttempt))
                if (isActive && _state.value.channel?.id == activeChannel.id) {
                    activeCandidateIndex = 0
                    startCandidateAt(activeChannel, activeCandidateIndex, resumeAt)
                }
            } else {
                _state.update {
                    it.copy(
                        isRetrying = false,
                        isBuffering = false,
                        isError = true,
                        errorMessage = PlayerMediaHelper.formatPlaybackError(error),
                    )
                }
            }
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
        val clamped = positionMs.coerceAtLeast(0L)
        activePlayer?.seekTo(clamped)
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
        retryJob?.cancel()
        _state.update {
            it.copy(
                isError = false,
                isRetrying = false,
                retryAttempt = 0,
                isBuffering = true,
                errorMessage = null,
            )
        }
        val playerPos = activePlayer?.currentPosition?.coerceAtLeast(0L) ?: 0L
        val resumeAt = if (channel.mediaType != MediaType.LIVE) {
            if (playerPos > 5_000L) playerPos else activeInitialResumeMs
        } else 0L
        startPlayback(channel, resumeMs = resumeAt, resetCandidatePlan = true)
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
                _state.update {
                    it.copy(
                        isSearchingSubtitles = false,
                        subtitleSearchError = err.message ?: "تعذر البحث عن الترجمة حالياً.",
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
                _state.update {
                    it.copy(
                        isApplyingSubtitle = false,
                        applyingSubtitleUrl = null,
                        subtitleSearchError = err.message ?: "تعذر تحميل ملف الترجمة",
                        externalSubtitleError = err.message ?: "تعذر تحميل ملف الترجمة",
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
                _state.update {
                    it.copy(
                        isApplyingSubtitle = false,
                        applyingSubtitleUrl = null,
                        externalSubtitleError = err.message ?: "تعذر تحميل الترجمة الخارجية",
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
                _state.update {
                    it.copy(
                        isApplyingSubtitle = false,
                        externalSubtitleError = err.message ?: "تعذر قراءة ملف الترجمة المحلي",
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

        if (_state.value.externalAudio.addonAudioEnabled &&
            _state.value.externalAudio.addonChannels.isEmpty() &&
            !_state.value.externalAudio.isLoadingAddonCatalog
        ) {
            syncAddonAudioCatalog(forceRefresh = false)
        }

        // Local catalog is decoupled from panel network sync:
        // if channels already exist locally, display them immediately without triggering network I/O.
        if (_state.value.externalAudio.channels.isNotEmpty()) {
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
            } else if (_state.value.externalAudio.channels.isEmpty() && !_state.value.externalAudio.addonAudioEnabled) {
                // First-time open with no saved local cache yet: perform initial sync automatically.
                syncExternalAudioCatalog(forceRefresh = false)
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
        if (_state.value.externalAudio.selectedBrandFilter == AudioBrandFilter.AUDIO_ADDONS) {
            syncAddonAudioCatalog(forceRefresh = forceRefresh)
            return
        }
        if (_state.value.externalAudio.addonAudioEnabled) {
            syncAddonAudioCatalog(forceRefresh = forceRefresh)
        }
        // Prevent duplicate concurrent syncs on rapid double-taps.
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
                        val reason = result.error
                            ?: result.warning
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
                                catalogWarning = result.warning,
                                catalogError = if (mergedChannels.isEmpty()) reason else null,
                            ),
                        )
                    }
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (e: Exception) {
                _state.update { current ->
                    val hasChannels = current.externalAudio.channels.isNotEmpty()
                    val reason = e.message ?: "تعذّر تحميل قائمة الصوت الخارجي"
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
            !_state.value.externalAudio.isLoadingAddonCatalog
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
                    val errMsg = streamResult.exceptionOrNull()?.message
                        ?: "تعذّر جلب رابط الصوت من الإضافة"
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
        loadItemJob?.cancel()
        retryJob?.cancel()
        surfaceWaitJob?.cancel()
        surfaceWaitJob = null
        pendingStartRequest = null
        lastAudioCapableCandidateIndex = null
        videoFallbackTriggeredForCandidateIndex = -1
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
        private const val SURFACE_ATTACH_WAIT_MS = 250L
        private const val FALLBACK_IPTV_USER_AGENT = "VLC/3.0.20 LibVLC/3.0.20"
        const val GUIDE_GROUP_FAVORITES = "__favorites__"
    }
}
