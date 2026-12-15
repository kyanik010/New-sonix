package com.liquidtv.app.player

import android.content.Context
import android.media.audiofx.LoudnessEnhancer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.annotation.VisibleForTesting
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.UnrecognizedInputFormatException
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.mp3.Mp3Extractor
import androidx.media3.extractor.ts.AdtsExtractor
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import com.liquidtv.app.data.audio.AddonAudioSourcePolicy
import com.liquidtv.app.data.audio.AudioHttpHeaderPolicy
import com.liquidtv.app.data.audio.AudioNetworkSecurityValidator
import com.liquidtv.app.di.NetworkModule
import com.liquidtv.app.domain.model.ExternalAudioChannel
import com.liquidtv.app.domain.model.ExternalAudioSourceType
import com.liquidtv.app.domain.model.ExternalAudioStatus
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

data class ExternalAudioEngineState(
    val channelId: String? = null,
    val status: ExternalAudioStatus = ExternalAudioStatus.IDLE,
    val isPcmVerified: Boolean = false,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    val retryAttempt: Int = 0,
    val maxRetries: Int = ExternalAudioSyncPolicy.MAX_RETRY_ATTEMPTS,
    val activeSourceLabel: String? = null,
    val failureCategory: AudioFailureCategory? = null,
    val firstPcmLatencyMs: Long? = null,
)

interface ExternalAudioController {
    val engineState: StateFlow<ExternalAudioEngineState>

    fun startSession()
    fun setAddonStreamRefresher(
        refresher: (suspend (ExternalAudioChannel) -> Result<ExternalAudioChannel>)?,
    ) {}

    fun recordChannelSelectionTimestamp(realtimeMs: Long) {}

    fun updatePendingAddonCandidates(refinedChannel: ExternalAudioChannel) {}

    fun attach(
        channel: ExternalAudioChannel,
        initialVideoPositionMs: Long,
        isVideoLive: Boolean,
        initialOffsetMs: Long,
        volumePercent: Int,
        loudnessBoostEnabled: Boolean,
        startPaused: Boolean,
    )

    fun pause()
    fun resume()
    fun setVolumePercent(percent: Int)
    fun setLoudnessBoostEnabled(enabled: Boolean)

    fun applySyncOffset(
        offsetMs: Long,
        videoPositionMs: Long,
        isVideoLive: Boolean,
    )

    fun syncWithVideoPosition(
        videoPositionMs: Long,
        isVideoLive: Boolean,
        videoLiveOffsetMs: Long = C.TIME_UNSET,
        forceSeek: Boolean = false,
    )

    fun detach()
    fun release()
}

@OptIn(UnstableApi::class)
@Singleton
class Media3ExternalAudioController internal constructor(
    @ApplicationContext private val context: Context,
    private val okHttpClient: OkHttpClient,
    private val allowLoopbackForTesting: Boolean,
) : ExternalAudioController {

    @Inject
    constructor(
        @ApplicationContext context: Context,
        okHttpClient: OkHttpClient,
    ) : this(
        context = context,
        okHttpClient = okHttpClient,
        allowLoopbackForTesting = false,
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _engineState = MutableStateFlow(ExternalAudioEngineState())
    override val engineState: StateFlow<ExternalAudioEngineState> = _engineState.asStateFlow()

    private var player: ExoPlayer? = null
    private var audioHttpClient: OkHttpClient? = null
    private var httpDataSourceFactory: OkHttpDataSource.Factory? = null
    private var mediaSourceFactory: DefaultMediaSourceFactory? = null
    private var playerListener: Player.Listener? = null
    private var analyticsListener: AnalyticsListener? = null
    private var loudnessEnhancer: LoudnessEnhancer? = null
    private val scopedCookieJar = AudioHttpHeaderPolicy.ScopedAudioCookieJar()

    private var generation: Long = 0L
    private var startAttemptGen: Long = 0L
    private var holdGeneration: Long = 0L
    private var activeChannel: ExternalAudioChannel? = null
    private var isVideoLive: Boolean = true
    private var lastKnownVideoPosMs: Long = 0L
    private var desiredOffsetMs: Long = 0L
    private var appliedLiveOffsetMs: Long = 0L
    private var volumeFloat: Float = 1.0f
    private var boostEnabled: Boolean = true
    private var pausedByPrimary: Boolean = false
    private var pcmVerified: Boolean = false
    private var vodInitialSeekApplied: Boolean = false
    private var retryAttempt: Int = 0
    private var lastVodSeekRealtimeMs: Long = 0L
    private var sourceAttemptStartedRealtimeMs: Long = 0L
    private var pcmActiveStartedRealtimeMs: Long = 0L
    @Volatile private var attachRequestedRealtimeMs: Long = 0L
    @Volatile private var channelSelectionRealtimeMs: Long = 0L
    private var prepareStartedRealtimeMs: Long = 0L
    private var readyLoggedForAttempt: Boolean = false
    private var sourceAttemptNumber: Int = 0
    private var firstPcmLoggedForAttempt: Boolean = false
    private var liveEndedRefreshCount: Int = 0
    private var liveEndedWindowStartMs: Long = 0L
    @Volatile private var activeNetworkProbe: NetworkProbe? = null
    @Volatile private var addonStreamRefresher: (suspend (ExternalAudioChannel) -> Result<ExternalAudioChannel>)? = null

    private var audioCandidates: MutableList<AudioStreamCandidate> = mutableListOf()
    private var candidateIndex: Int = 0
    private var uaFallbackAdded: Boolean = false
    private var addonRenewalCount: Int = 0
    private val permanentlyFailedCandidateKeys = HashSet<String>()

    @Volatile
    private var activeAudioHeaders: Map<String, String> = emptyMap()

    @Volatile
    private var activeCandidateOriginUrl: String = ""

    private var retryRunnable: Runnable? = null
    private var watchdogRunnable: Runnable? = null
    private var stabilityResetRunnable: Runnable? = null
    private var holdResumeRunnable: Runnable? = null
    private var validationJob: Job? = null
    private var addonRenewalJob: Job? = null

    @VisibleForTesting
    internal data class AudioStreamCandidate(
        val url: String,
        val explicitExtension: String?,
        val forceAutoSniff: Boolean = false,
        val userAgentOverride: String? = null,
        val customHeaders: Map<String, String> = emptyMap(),
        val sourceLabel: String = "",
    )

    override fun startSession() {
        runOnMain {
            try {
                ensurePlayer()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to initialize external audio session", e)
            }
        }
    }

    override fun setAddonStreamRefresher(
        refresher: (suspend (ExternalAudioChannel) -> Result<ExternalAudioChannel>)?,
    ) {
        addonStreamRefresher = refresher
    }

    override fun recordChannelSelectionTimestamp(realtimeMs: Long) {
        channelSelectionRealtimeMs = realtimeMs
    }

    override fun updatePendingAddonCandidates(refinedChannel: ExternalAudioChannel) {
        runOnMain {
            val current = activeChannel ?: return@runOnMain
            if (current.id != refinedChannel.id || pcmVerified) return@runOnMain
            if (audioCandidates.isEmpty()) return@runOnMain
            val safeRefined = if (refinedChannel.sourceType == ExternalAudioSourceType.ADDON) {
                AddonAudioSourcePolicy.filterAllowedChannel(refinedChannel) ?: return@runOnMain
            } else {
                refinedChannel
            }
            val rebuilt = buildAudioCandidates(safeRefined)
            if (rebuilt.isEmpty()) return@runOnMain
            val preservedPrefix = audioCandidates.take((candidateIndex + 1).coerceAtMost(audioCandidates.size))
            val excludedKeys = HashSet<String>(permanentlyFailedCandidateKeys)
            preservedPrefix.forEach { cand ->
                excludedKeys += candidateKey(
                    url = cand.url,
                    headers = cand.customHeaders,
                    uaOverride = cand.userAgentOverride,
                    forceAutoSniff = cand.forceAutoSniff,
                )
            }
            val refinedTail = rebuilt.filter { cand ->
                candidateKey(
                    url = cand.url,
                    headers = cand.customHeaders,
                    uaOverride = cand.userAgentOverride,
                    forceAutoSniff = cand.forceAutoSniff,
                ) !in excludedKeys
            }
            audioCandidates = (preservedPrefix + refinedTail).take(MAX_AUDIO_CANDIDATES).toMutableList()
            activeChannel = safeRefined
            logDiagnostic(
                "pending_candidates_refined channelId=${safeRefined.id}, activeIdx=$candidateIndex, " +
                    "total=${audioCandidates.size}",
            )
        }
    }

    override fun attach(
        channel: ExternalAudioChannel,
        initialVideoPositionMs: Long,
        isVideoLive: Boolean,
        initialOffsetMs: Long,
        volumePercent: Int,
        loudnessBoostEnabled: Boolean,
        startPaused: Boolean,
    ) {
        val attachRequestedAtMs = SystemClock.elapsedRealtime()
        runOnMain {
            attachRequestedRealtimeMs = attachRequestedAtMs
            if (channelSelectionRealtimeMs <= 0L) {
                channelSelectionRealtimeMs = attachRequestedAtMs
            }
            logDiagnostic("attach_received channelId=${channel.id}, startPaused=$startPaused")
            generation++
            holdGeneration++
            val activeGen = generation
            cancelAllRunnables()
            stopCurrentSourceInternal()

            val effectiveChannel = if (channel.sourceType == ExternalAudioSourceType.ADDON) {
                AddonAudioSourcePolicy.filterAllowedChannel(channel)
            } else {
                channel
            }
            if (effectiveChannel == null) {
                this.activeChannel = channel
                this.audioCandidates = mutableListOf()
                this.candidateIndex = 0
                failPermanently(activeGen, AddonAudioSourcePolicy.NO_ALLOWED_SOURCES_ERROR_AR)
                return@runOnMain
            }

            this.activeChannel = effectiveChannel
            this.isVideoLive = isVideoLive
            this.lastKnownVideoPosMs = initialVideoPositionMs.coerceAtLeast(0L)
            this.desiredOffsetMs = ExternalAudioSyncPolicy.clampOffsetMs(initialOffsetMs)
            this.appliedLiveOffsetMs = 0L
            this.volumeFloat = (volumePercent.coerceIn(0, 100) / 100f)
            this.boostEnabled = loudnessBoostEnabled
            this.pausedByPrimary = startPaused
            this.pcmVerified = false
            this.vodInitialSeekApplied = false
            this.retryAttempt = 0
            this.lastVodSeekRealtimeMs = 0L
            this.sourceAttemptNumber = 0
            this.pcmActiveStartedRealtimeMs = 0L
            this.liveEndedRefreshCount = 0
            this.liveEndedWindowStartMs = 0L
            this.audioCandidates = buildAudioCandidates(effectiveChannel)
            this.candidateIndex = 0
            this.uaFallbackAdded = false
            this.addonRenewalCount = 0
            this.permanentlyFailedCandidateKeys.clear()
            this.activeAudioHeaders = emptyMap()
            this.activeCandidateOriginUrl = ""
            this.scopedCookieJar.clear()

            if (effectiveChannel.sourceType == ExternalAudioSourceType.ADDON && this.audioCandidates.isEmpty()) {
                failPermanently(activeGen, AddonAudioSourcePolicy.NO_ALLOWED_SOURCES_ERROR_AR)
                return@runOnMain
            }

            _engineState.value = ExternalAudioEngineState(
                channelId = effectiveChannel.id,
                status = ExternalAudioStatus.CONNECTING,
                isPcmVerified = false,
                statusMessage = "جارٍ الاتصال بـ ${effectiveChannel.name}...",
                errorMessage = null,
                retryAttempt = 0,
                maxRetries = ExternalAudioSyncPolicy.MAX_RETRY_ATTEMPTS,
                activeSourceLabel = audioCandidates.firstOrNull()?.sourceLabel?.takeIf { it.isNotBlank() },
                failureCategory = null,
                firstPcmLatencyMs = null,
            )

            startPlayer(activeGen, channel)
        }
    }

    override fun pause() {
        runOnMain {
            pausedByPrimary = true
            holdGeneration++
            holdResumeRunnable?.let(mainHandler::removeCallbacks)
            holdResumeRunnable = null
            player?.pause()
        }
    }

    override fun resume() {
        runOnMain {
            pausedByPrimary = false
            if (activeChannel != null) {
                player?.play()
            }
        }
    }

    override fun setVolumePercent(percent: Int) {
        runOnMain {
            volumeFloat = percent.coerceIn(0, 100) / 100f
            player?.volume = volumeFloat
        }
    }

    override fun setLoudnessBoostEnabled(enabled: Boolean) {
        runOnMain {
            boostEnabled = enabled
            player?.let(::applyLoudnessEnhancer)
        }
    }

    override fun applySyncOffset(
        offsetMs: Long,
        videoPositionMs: Long,
        isVideoLive: Boolean,
    ) {
        runOnMain {
            this.isVideoLive = isVideoLive
            this.lastKnownVideoPosMs = videoPositionMs.coerceAtLeast(0L)
            this.desiredOffsetMs = ExternalAudioSyncPolicy.clampOffsetMs(offsetMs)

            val activePlayer = player ?: return@runOnMain
            if (activePlayer.playbackState != Player.STATE_READY) return@runOnMain

            if (!isVideoLive && canSeekAsVod(activePlayer)) {
                val target = ExternalAudioSyncPolicy.targetVodPositionMs(
                    videoPositionMs = lastKnownVideoPosMs,
                    offsetMs = desiredOffsetMs,
                    audioDurationMs = activePlayer.duration.coerceAtLeast(0L),
                )
                seekPlayerVod(activePlayer, target)
            } else {
                applyLiveAdjustment(activePlayer)
            }
        }
    }

    override fun syncWithVideoPosition(
        videoPositionMs: Long,
        isVideoLive: Boolean,
        videoLiveOffsetMs: Long,
        forceSeek: Boolean,
    ) {
        runOnMain {
            this.isVideoLive = isVideoLive
            this.lastKnownVideoPosMs = videoPositionMs.coerceAtLeast(0L)
            val activePlayer = player ?: return@runOnMain
            if (activePlayer.playbackState != Player.STATE_READY) return@runOnMain

            if (!isVideoLive && canSeekAsVod(activePlayer)) {
                val duration = activePlayer.duration.coerceAtLeast(0L)
                val target = ExternalAudioSyncPolicy.targetVodPositionMs(
                    videoPositionMs = lastKnownVideoPosMs,
                    offsetMs = desiredOffsetMs,
                    audioDurationMs = duration,
                )
                val elapsed = SystemClock.elapsedRealtime() - lastVodSeekRealtimeMs
                if (forceSeek || ExternalAudioSyncPolicy.shouldResyncVod(
                        videoPositionMs = lastKnownVideoPosMs,
                        audioPositionMs = activePlayer.currentPosition.coerceAtLeast(0L),
                        offsetMs = desiredOffsetMs,
                        audioDurationMs = duration,
                        lastSeekElapsedMs = elapsed,
                    )
                ) {
                    seekPlayerVod(activePlayer, target)
                }
            } else if (isVideoLive) {
                val audioLiveOffset = activePlayer.currentLiveOffset
                val speed = ExternalAudioSyncPolicy.livePlaybackSpeed(
                    videoLiveOffsetMs = videoLiveOffsetMs,
                    audioLiveOffsetMs = audioLiveOffset,
                    desiredOffsetMs = desiredOffsetMs,
                )
                if (activePlayer.playbackParameters.speed != speed) {
                    activePlayer.playbackParameters = PlaybackParameters(speed)
                }
            }
        }
    }

    private fun canSeekAsVod(activePlayer: ExoPlayer): Boolean {
        if (activePlayer.isCurrentMediaItemLive || !activePlayer.isCurrentMediaItemSeekable) {
            return false
        }
        val dur = activePlayer.duration
        return dur > 0L && dur != C.TIME_UNSET
    }

    override fun detach() {
        runOnMain {
            generation++
            holdGeneration++
            activeChannel = null
            pausedByPrimary = false
            pcmVerified = false
            vodInitialSeekApplied = false
            retryAttempt = 0
            channelSelectionRealtimeMs = 0L
            cancelAllRunnables()
            cancelIoJobs()
            stopCurrentSourceInternal()
            _engineState.value = ExternalAudioEngineState()
        }
    }

    override fun release() {
        runOnMain {
            generation++
            holdGeneration++
            activeChannel = null
            pausedByPrimary = false
            pcmVerified = false
            vodInitialSeekApplied = false
            retryAttempt = 0
            channelSelectionRealtimeMs = 0L
            cancelAllRunnables()
            cancelIoJobs()
            releasePlayerInternal()
            _engineState.value = ExternalAudioEngineState()
        }
    }

    private fun cancelIoJobs() {
        validationJob?.cancel()
        validationJob = null
        addonRenewalJob?.cancel()
        addonRenewalJob = null
    }

    private fun startPlayer(activeGen: Long, channel: ExternalAudioChannel) {
        if (!isCurrentGeneration(activeGen)) return
        val attemptGen = ++startAttemptGen
        val url = (currentCandidate()?.url ?: channel.streamUrl).trim()
        validationJob?.cancel()
        validationJob = ioScope.launch {
            val validationStartedAtMs = SystemClock.elapsedRealtime()
            logDiagnostic(
                "validation_started channelId=${channel.id}, " +
                    "sinceAttachMs=${(validationStartedAtMs - attachRequestedRealtimeMs).coerceAtLeast(0L)}",
            )
            val validationError = if (allowLoopbackForTesting) {
                null
            } else {
                try {
                    AudioNetworkSecurityValidator.assertSafeUrl(url)
                    null
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    e
                }
            }
            if (!isActive || !isCurrentGeneration(activeGen)) return@launch
            val validationFinishedAtMs = SystemClock.elapsedRealtime()
            logDiagnostic(
                "validation_finished channelId=${channel.id}, " +
                    "validationMs=${(validationFinishedAtMs - validationStartedAtMs).coerceAtLeast(0L)}, " +
                    "sinceAttachMs=${(validationFinishedAtMs - attachRequestedRealtimeMs).coerceAtLeast(0L)}, " +
                    "result=${if (validationError == null) "ok" else validationError.javaClass.simpleName}",
            )
            runOnMain {
                if (!isCurrentGeneration(activeGen) || startAttemptGen != attemptGen) return@runOnMain
                logDiagnostic(
                    "validation_callback channelId=${channel.id}, " +
                        "sinceAttachMs=${(SystemClock.elapsedRealtime() - attachRequestedRealtimeMs).coerceAtLeast(0L)}",
                )
                if (validationError != null) {
                    scheduleRetry(
                        activeGen = activeGen,
                        message = validationError.message ?: "رابط مصدر الصوت غير صالح",
                        isPermanent = true,
                        tryAlternateCandidate = true,
                        failureCategory = AudioFailureCategory.NETWORK_ERROR,
                    )
                } else {
                    startValidatedPlayer(activeGen, channel)
                }
            }
        }
    }

    private fun ensurePlayer(): ExoPlayer {
        player?.let { return it }

        val audioClient = okHttpClient.newBuilder()
            .cookieJar(scopedCookieJar)
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(
                AudioHttpHeaderPolicy.SafeRedirectInterceptor(
                    allowLoopbackForTesting = allowLoopbackForTesting,
                    contextProvider = { req ->
                        val origin = activeCandidateOriginUrl.ifBlank { req.url.toString() }
                        AudioHttpHeaderPolicy.RequestHeaderContext(
                            originUrl = origin,
                            baseHeaders = activeAudioHeaders,
                        )
                    },
                    scopedCookieJar = scopedCookieJar,
                ),
            )
            .eventListenerFactory { _ ->
                AudioOkHttpEventListener { activeNetworkProbe }
            }
            .build()
        audioHttpClient = audioClient

        val dataSourceFactory = OkHttpDataSource.Factory(audioClient)
        httpDataSourceFactory = dataSourceFactory

        val resolvingDataSourceFactory = ResolvingDataSource.Factory(dataSourceFactory) { dataSpec ->
            val filtered = AudioHttpHeaderPolicy.filterHeadersForTargetUrl(
                headers = activeAudioHeaders,
                originUrl = activeCandidateOriginUrl,
                targetUrl = dataSpec.uri.toString(),
            )
            val headers = if (filtered.keys.any { it.equals("User-Agent", ignoreCase = true) }) {
                filtered
            } else {
                filtered + ("User-Agent" to NetworkModule.DEFAULT_MEDIA_USER_AGENT)
            }
            if (headers.isEmpty()) dataSpec else dataSpec.withAdditionalHeaders(headers)
        }

        // Diagnostic wrapper records first HTTP open and first bytes without changing requests.
        val diagnosticDataSourceFactory = DiagnosticDataSourceFactory(
            upstreamFactory = resolvingDataSourceFactory,
            probeProvider = { activeNetworkProbe },
        )

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 10_000,
                /* maxBufferMs = */ 35_000,
                /* bufferForPlaybackMs = */ 2_500,
                /* bufferForPlaybackAfterRebufferMs = */ 2_500,
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

        val trackSelector = DefaultTrackSelector(context).apply {
            parameters = buildUponParameters()
                .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .build()
        }

        val renderersFactory = DefaultRenderersFactory(context)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            .setEnableDecoderFallback(true)

        val extractorsFactory = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)
            .setConstantBitrateSeekingAlwaysEnabled(true)
            .setAdtsExtractorFlags(AdtsExtractor.FLAG_ENABLE_CONSTANT_BITRATE_SEEKING)
            .setMp3ExtractorFlags(Mp3Extractor.FLAG_ENABLE_CONSTANT_BITRATE_SEEKING)
            .setTsExtractorFlags(
                DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or
                    DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS,
            )

        val sourceFactory = DefaultMediaSourceFactory(diagnosticDataSourceFactory, extractorsFactory)
            .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(1))
        mediaSourceFactory = sourceFactory

        // Secondary audio must not request audio focus or interrupt the primary video player.
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
            .build()

        val createdPlayer = ExoPlayer.Builder(context, renderersFactory)
            .setTrackSelector(trackSelector)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(sourceFactory)
            .setAudioAttributes(audioAttributes, /* handleAudioFocus = */ false)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()

        player = createdPlayer
        createdPlayer.volume = volumeFloat
        return createdPlayer
    }

    private fun installPlayerListeners(
        audioPlayer: ExoPlayer,
        activeGen: Long,
        channel: ExternalAudioChannel,
    ) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (!isCurrentPlayer(activeGen, audioPlayer) || activeChannel?.id != channel.id) return

                when (state) {
                    Player.STATE_BUFFERING -> {
                        scheduleWatchdog(activeGen)
                        val msg = if (pcmVerified) {
                            "جارٍ التخزين المؤقت للصوت..."
                        } else {
                            "جارٍ تحميل الصوت الخارجي..."
                        }
                        _engineState.value = _engineState.value.copy(
                            status = ExternalAudioStatus.BUFFERING,
                            statusMessage = msg,
                        )
                    }
                    Player.STATE_READY -> {
                        if (!readyLoggedForAttempt) {
                            readyLoggedForAttempt = true
                            val readyAtMs = SystemClock.elapsedRealtime()
                            logDiagnostic(
                                "state_ready channelId=${channel.id}, attempt=$sourceAttemptNumber, " +
                                    "candidate=${candidateIndex + 1}/${audioCandidates.size.coerceAtLeast(1)}, " +
                                    "sinceAttachMs=${(readyAtMs - attachRequestedRealtimeMs).coerceAtLeast(0L)}, " +
                                    "prepareToReadyMs=${if (prepareStartedRealtimeMs > 0L) (readyAtMs - prepareStartedRealtimeMs).coerceAtLeast(0L) else -1L}",
                            )
                        }
                        val hasSelectedAudio = audioPlayer.currentTracks.groups.any {
                            it.type == C.TRACK_TYPE_AUDIO && it.isSelected
                        }
                        if (!hasSelectedAudio) {
                            scheduleRetry(
                                activeGen = activeGen,
                                message = PlayerMediaHelper.formatExternalAudioUserError(AudioFailureCategory.NO_AUDIO_TRACK),
                                isPermanent = true,
                                tryAlternateCandidate = true,
                                failureCategory = AudioFailureCategory.NO_AUDIO_TRACK,
                            )
                            return
                        }
                        cancelRetry()
                        cancelWatchdog()
                        applyLoudnessEnhancer(audioPlayer)
                        if (pcmVerified && audioPlayer.playWhenReady) {
                            _engineState.value = _engineState.value.copy(
                                status = ExternalAudioStatus.ACTIVE,
                                isPcmVerified = true,
                                statusMessage = "نشط: ${channel.name}",
                                errorMessage = null,
                                retryAttempt = retryAttempt,
                                activeSourceLabel = currentCandidate()?.sourceLabel?.takeIf { it.isNotBlank() },
                                failureCategory = null,
                            )
                        }

                        if (!isVideoLive && !vodInitialSeekApplied && canSeekAsVod(audioPlayer)) {
                            vodInitialSeekApplied = true
                            val target = ExternalAudioSyncPolicy.targetVodPositionMs(
                                videoPositionMs = lastKnownVideoPosMs,
                                offsetMs = desiredOffsetMs,
                                audioDurationMs = audioPlayer.duration.coerceAtLeast(0L),
                            )
                            if (target > 500L) {
                                seekPlayerVod(audioPlayer, target)
                            }
                        } else if ((isVideoLive || audioPlayer.isCurrentMediaItemLive) && desiredOffsetMs != appliedLiveOffsetMs) {
                            applyLiveAdjustment(audioPlayer)
                        }
                    }
                    Player.STATE_ENDED -> {
                        cancelStabilityReset()
                        val now = SystemClock.elapsedRealtime()
                        val playDurationMs = if (pcmActiveStartedRealtimeMs > 0L) {
                            (now - pcmActiveStartedRealtimeMs).coerceAtLeast(0L)
                        } else {
                            0L
                        }
                        val isLiveStream = audioPlayer.isCurrentMediaItemLive ||
                            !audioPlayer.isCurrentMediaItemSeekable ||
                            isVideoLive
                        if (liveEndedWindowStartMs == 0L ||
                            (now - liveEndedWindowStartMs) > ExternalAudioSyncPolicy.RAPID_LIVE_ENDED_WINDOW_MS
                        ) {
                            liveEndedWindowStartMs = now
                            liveEndedRefreshCount = 0
                        }
                        if (isLiveStream &&
                            ExternalAudioSyncPolicy.shouldRefreshLiveEndedInPlace(
                                recentRefreshCount = liveEndedRefreshCount,
                                windowElapsedMs = now - liveEndedWindowStartMs,
                            )
                        ) {
                            liveEndedRefreshCount++
                            sourceAttemptStartedRealtimeMs = now
                            pcmActiveStartedRealtimeMs = 0L
                            firstPcmLoggedForAttempt = false
                            Log.i(
                                TAG,
                                "External audio live STATE_ENDED in-place refresh #$liveEndedRefreshCount: " +
                                    "channelId=${channel.id}, playDurationMs=$playDurationMs, attempt=$sourceAttemptNumber",
                            )
                            audioPlayer.seekToDefaultPosition()
                            audioPlayer.prepare()
                            audioPlayer.playWhenReady = !pausedByPrimary
                            scheduleWatchdog(activeGen)
                            return
                        }
                        Log.w(
                            TAG,
                            "External audio STATE_ENDED escalating to retry: channelId=${channel.id}, " +
                                "playDurationMs=$playDurationMs, liveRefreshes=$liveEndedRefreshCount, isLive=$isLiveStream",
                        )
                        scheduleRetry(
                            activeGen = activeGen,
                            message = "انقطع بث الصوت الخارجي؛ جارٍ إعادة الاتصال...",
                            isPermanent = false,
                            tryAlternateCandidate = true,
                        )
                    }
                    Player.STATE_IDLE -> Unit
                }
            }

            override fun onTracksChanged(tracks: Tracks) {
                if (!isCurrentPlayer(activeGen, audioPlayer) || activeChannel?.id != channel.id) return
                if (audioPlayer.playbackState == Player.STATE_READY) {
                    val hasSelectedAudio = tracks.groups.any {
                        it.type == C.TRACK_TYPE_AUDIO && it.isSelected
                    }
                    if (!hasSelectedAudio) {
                        scheduleRetry(
                            activeGen = activeGen,
                            message = PlayerMediaHelper.formatExternalAudioUserError(AudioFailureCategory.NO_AUDIO_TRACK),
                            isPermanent = true,
                            tryAlternateCandidate = true,
                            failureCategory = AudioFailureCategory.NO_AUDIO_TRACK,
                        )
                    }
                }
            }

            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                if (!isCurrentPlayer(activeGen, audioPlayer) || activeChannel?.id != channel.id) return
                applyLoudnessEnhancer(audioPlayer)
            }

            override fun onPlayerError(error: PlaybackException) {
                if (!isCurrentPlayer(activeGen, audioPlayer) || activeChannel?.id != channel.id) return
                cancelStabilityReset()
                cancelWatchdog()

                if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                    Log.i(
                        TAG,
                        "External audio BEHIND_LIVE_WINDOW in-place recovery: channelId=${channel.id}, attempt=$sourceAttemptNumber",
                    )
                    sourceAttemptStartedRealtimeMs = SystemClock.elapsedRealtime()
                    pcmActiveStartedRealtimeMs = 0L
                    firstPcmLoggedForAttempt = false
                    audioPlayer.seekToDefaultPosition()
                    audioPlayer.prepare()
                    audioPlayer.playWhenReady = !pausedByPrimary
                    scheduleWatchdog(activeGen)
                    return
                }

                val candidate = currentCandidate()
                val activeUrl = candidate?.url ?: channel.streamUrl
                val sourceLabel = candidate?.sourceLabel.orEmpty().ifBlank { channel.activeSourceLabel }
                val httpErr = PlayerMediaHelper.findCause<HttpDataSource.InvalidResponseCodeException>(error)
                val httpCode = httpErr?.responseCode
                val category = PlayerMediaHelper.classifyAudioFailure(error)
                val timingSummary = activeNetworkProbe?.timingSummary().orEmpty()
                val sanitizedDiag = PlayerMediaHelper.formatSanitizedAudioDiagnostic(
                    channelId = channel.id,
                    sourceLabel = sourceLabel,
                    streamUrl = activeUrl,
                    category = category,
                    httpCode = httpCode,
                    media3ErrorCodeName = error.errorCodeName,
                    attempt = sourceAttemptNumber,
                    candidateIndex = candidateIndex,
                    candidateTotal = audioCandidates.size,
                    timingSummary = timingSummary,
                )
                Log.w(TAG, "External audio error: $sanitizedDiag, cause=${PlayerMediaHelper.describeRootCause(error)}")

                val isAddonSource = channel.sourceType == ExternalAudioSourceType.ADDON
                val isParseError = error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
                    error.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED ||
                    error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ||
                    error.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED ||
                    PlayerMediaHelper.findCause<UnrecognizedInputFormatException>(error) != null

                if (isAddonSource && candidate != null && isParseError) {
                    val detectedMime = detectAudioStreamMimeType(activeUrl, candidate.explicitExtension)
                    if (!candidate.forceAutoSniff && detectedMime != null) {
                        val sniffCandidate = candidate.copy(
                            explicitExtension = null,
                            forceAutoSniff = true,
                        )
                        val sniffKey = candidateKey(
                            url = sniffCandidate.url,
                            headers = sniffCandidate.customHeaders,
                            uaOverride = sniffCandidate.userAgentOverride,
                            forceAutoSniff = true,
                        )
                        if (sniffKey !in permanentlyFailedCandidateKeys &&
                            audioCandidates.none { it.url == sniffCandidate.url && it.forceAutoSniff } &&
                            audioCandidates.size < MAX_AUDIO_CANDIDATES
                        ) {
                            audioCandidates.add(candidateIndex + 1, sniffCandidate)
                        }
                    } else if (detectedMime == null && candidate.explicitExtension.isNullOrBlank()) {
                        // Extensionless URL that served an #EXTM3U HLS manifest -> retry explicitly as m3u8.
                        val hlsCandidate = candidate.copy(
                            explicitExtension = "m3u8",
                            forceAutoSniff = false,
                        )
                        val hlsKey = candidateKey(
                            url = hlsCandidate.url,
                            headers = hlsCandidate.customHeaders,
                            uaOverride = hlsCandidate.userAgentOverride,
                            forceAutoSniff = false,
                        )
                        if (hlsKey !in permanentlyFailedCandidateKeys &&
                            audioCandidates.none { it.url == hlsCandidate.url && it.explicitExtension.equals("m3u8", ignoreCase = true) } &&
                            audioCandidates.size < MAX_AUDIO_CANDIDATES
                        ) {
                            audioCandidates.add(candidateIndex + 1, hlsCandidate)
                        }
                    }
                }

                val hasUserAgent = candidate?.let {
                    !it.userAgentOverride.isNullOrBlank() ||
                        it.customHeaders.keys.any { k -> k.equals("User-Agent", ignoreCase = true) }
                } ?: false

                val uaTriggerCodes = if (isAddonSource) {
                    setOf(400, 401, 403, 405, 406, 503)
                } else {
                    setOf(400, 403, 405, 406, 503)
                }
                if (httpCode != null && httpCode in uaTriggerCodes && !uaFallbackAdded && !hasUserAgent) {
                    val fallbackUa = if (isAddonSource) {
                        VAVOO_FALLBACK_USER_AGENT
                    } else {
                        FALLBACK_AUDIO_USER_AGENT
                    }
                    val uaHeaders = candidate?.customHeaders ?: channel.httpHeaders
                    val uaForceSniff = !isAddonSource
                    val uaKey = candidateKey(
                        url = activeUrl,
                        headers = uaHeaders,
                        uaOverride = fallbackUa,
                        forceAutoSniff = uaForceSniff,
                    )
                    if (uaKey !in permanentlyFailedCandidateKeys &&
                        audioCandidates.none {
                            candidateKey(it.url, it.customHeaders, it.userAgentOverride, it.forceAutoSniff) == uaKey
                        } &&
                        audioCandidates.size < MAX_AUDIO_CANDIDATES
                    ) {
                        uaFallbackAdded = true
                        audioCandidates += AudioStreamCandidate(
                            url = activeUrl,
                            explicitExtension = candidate?.explicitExtension,
                            forceAutoSniff = uaForceSniff,
                            userAgentOverride = fallbackUa,
                            customHeaders = uaHeaders,
                            sourceLabel = sourceLabel,
                        )
                    }
                }

                val permanent = PlayerMediaHelper.isPermanentError(error)
                val tryAlternate = if (isAddonSource) {
                    error.errorCode != PlaybackException.ERROR_CODE_DRM_CONTENT_ERROR &&
                        error.errorCode != PlaybackException.ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED
                } else {
                    PlayerMediaHelper.shouldTryAlternateCandidate(error)
                }
                val message = PlayerMediaHelper.formatExternalAudioUserError(category, httpCode)
                scheduleRetry(
                    activeGen = activeGen,
                    message = message,
                    isPermanent = permanent,
                    tryAlternateCandidate = tryAlternate,
                    failureCategory = category,
                )
            }
        }
        playerListener = listener
        audioPlayer.addListener(listener)

        val analytics = object : AnalyticsListener {
            override fun onAudioPositionAdvancing(
                eventTime: AnalyticsListener.EventTime,
                playoutStartSystemTimeMs: Long,
            ) {
                if (!isCurrentPlayer(activeGen, audioPlayer) || activeChannel?.id != channel.id) return
                cancelWatchdog()
                val now = SystemClock.elapsedRealtime()
                val selectionBaseMs = channelSelectionRealtimeMs.takeIf { it > 0L } ?: attachRequestedRealtimeMs
                val sinceSelectionMs = if (selectionBaseMs > 0L) (now - selectionBaseMs).coerceAtLeast(0L) else 0L
                if (!firstPcmLoggedForAttempt) {
                    firstPcmLoggedForAttempt = true
                    pcmActiveStartedRealtimeMs = now
                    val firstPcmElapsedMs = (now - sourceAttemptStartedRealtimeMs).coerceAtLeast(0L)
                    val netTiming = activeNetworkProbe?.timingSummary().orEmpty()
                    logDiagnostic(
                        "first_pcm channelId=${channel.id}, source=${currentCandidate()?.sourceLabel.orEmpty()}, " +
                            "attempt=$sourceAttemptNumber, " +
                            "candidate=${candidateIndex + 1}/${audioCandidates.size.coerceAtLeast(1)}, " +
                            "attemptElapsedMs=$firstPcmElapsedMs, " +
                            "sinceSelectionMs=$sinceSelectionMs, " +
                            "sinceAttachMs=${(now - attachRequestedRealtimeMs).coerceAtLeast(0L)}, " +
                            "prepareToPcmMs=${if (prepareStartedRealtimeMs > 0L) (now - prepareStartedRealtimeMs).coerceAtLeast(0L) else -1L}" +
                            if (netTiming.isNotBlank()) ", $netTiming" else "",
                    )
                }
                val alreadyVerified = pcmVerified
                pcmVerified = true
                if (!alreadyVerified || _engineState.value.status != ExternalAudioStatus.ACTIVE) {
                    _engineState.value = _engineState.value.copy(
                        status = ExternalAudioStatus.ACTIVE,
                        isPcmVerified = true,
                        statusMessage = "نشط: ${channel.name}",
                        errorMessage = null,
                        retryAttempt = retryAttempt,
                        activeSourceLabel = currentCandidate()?.sourceLabel?.takeIf { it.isNotBlank() },
                        failureCategory = null,
                        firstPcmLatencyMs = _engineState.value.firstPcmLatencyMs ?: sinceSelectionMs,
                    )
                }
                if (retryAttempt > 0 && stabilityResetRunnable == null) {
                    scheduleStabilityReset(activeGen, audioPlayer, channel)
                }
            }
        }
        analyticsListener = analytics
        audioPlayer.addAnalyticsListener(analytics)
    }

    private fun startValidatedPlayer(activeGen: Long, channel: ExternalAudioChannel) {
        if (!isCurrentGeneration(activeGen)) return
        try {
            val audioPlayer = ensurePlayer()
            installPlayerListeners(audioPlayer, activeGen, channel)
            val candidate = if (channel.sourceType == ExternalAudioSourceType.ADDON) {
                currentCandidate()?.takeIf {
                    AddonAudioSourcePolicy.isAllowedCandidateUrlAndLabel(it.url, it.sourceLabel)
                } ?: run {
                    failPermanently(activeGen, AddonAudioSourcePolicy.NO_ALLOWED_SOURCES_ERROR_AR)
                    return
                }
            } else {
                currentCandidate()
                    ?: AudioStreamCandidate(
                        url = channel.streamUrl,
                        explicitExtension = channel.containerExtension,
                        customHeaders = channel.httpHeaders,
                        sourceLabel = channel.activeSourceLabel,
                    )
            }
            scopedCookieJar.clear()
            activeCandidateOriginUrl = candidate.url
            activeAudioHeaders = AudioHttpHeaderPolicy.normalizeHeaders(
                buildMap {
                    putAll(candidate.customHeaders)
                    if (!candidate.userAgentOverride.isNullOrBlank()) {
                        put("User-Agent", candidate.userAgentOverride)
                    }
                },
            )
            _engineState.value = _engineState.value.copy(
                activeSourceLabel = candidate.sourceLabel.takeIf { it.isNotBlank() },
            )
            sourceAttemptNumber++
            sourceAttemptStartedRealtimeMs = SystemClock.elapsedRealtime()
            pcmActiveStartedRealtimeMs = 0L
            prepareStartedRealtimeMs = 0L
            readyLoggedForAttempt = false
            firstPcmLoggedForAttempt = false
            audioPlayer.volume = volumeFloat
            val setMediaItemStartedAtMs = SystemClock.elapsedRealtime()
            audioPlayer.setMediaItem(buildAudioMediaItem(channel, candidate))
            val prepareAtMs = SystemClock.elapsedRealtime()
            prepareStartedRealtimeMs = prepareAtMs
            activeNetworkProbe = NetworkProbe(
                channelId = channel.id,
                attempt = sourceAttemptNumber,
                candidate = candidateIndex + 1,
                prepareAtMs = prepareAtMs,
                log = ::logDiagnostic,
            )
            logDiagnostic(
                "prepare_started channelId=${channel.id}, source=${candidate.sourceLabel}, attempt=$sourceAttemptNumber, " +
                    "setMediaItemMs=${(prepareAtMs - setMediaItemStartedAtMs).coerceAtLeast(0L)}, " +
                    "sinceAttachMs=${(prepareAtMs - attachRequestedRealtimeMs).coerceAtLeast(0L)}",
            )
            audioPlayer.prepare()
            val prepareReturnedAtMs = SystemClock.elapsedRealtime()
            logDiagnostic(
                "prepare_returned channelId=${channel.id}, attempt=$sourceAttemptNumber, " +
                    "prepareCallMs=${(prepareReturnedAtMs - prepareAtMs).coerceAtLeast(0L)}, " +
                    "sinceAttachMs=${(prepareReturnedAtMs - attachRequestedRealtimeMs).coerceAtLeast(0L)}",
            )
            audioPlayer.playWhenReady = !pausedByPrimary
            scheduleWatchdog(activeGen)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to prepare Media3 external audio source", e)
            scheduleRetry(
                activeGen = activeGen,
                message = e.message ?: "تعذّر بدء مشغل الصوت الخارجي",
                isPermanent = false,
                tryAlternateCandidate = true,
            )
        }
    }

    @VisibleForTesting
    internal fun buildAudioCandidatesForTesting(channel: ExternalAudioChannel): List<AudioStreamCandidate> =
        buildAudioCandidates(channel)

    private fun buildAudioCandidates(channel: ExternalAudioChannel): MutableList<AudioStreamCandidate> {
        val list = mutableListOf<AudioStreamCandidate>()
        val seen = HashSet<String>()

        fun addCandidate(
            url: String,
            ext: String?,
            autoSniff: Boolean,
            ua: String? = null,
            headers: Map<String, String> = emptyMap(),
            sourceLabel: String = "",
        ) {
            val clean = url.trim()
            if (clean.isEmpty()) return
            val modeTag = if (channel.sourceType == ExternalAudioSourceType.ADDON) "" else "|${if (autoSniff) "AUTO" else ext.orEmpty()}"
            val key = "${candidateKey(clean, headers, ua)}$modeTag"
            if (seen.add(key) && list.size < MAX_AUDIO_CANDIDATES) {
                list += AudioStreamCandidate(clean, ext, autoSniff, ua, headers, sourceLabel)
            }
        }

        val cleanUrl = channel.streamUrl.trim()
        val extHint = channel.containerExtension.takeIf { it.isNotBlank() }

        if (channel.sourceType == ExternalAudioSourceType.ADDON) {
            if (AddonAudioSourcePolicy.isAllowedCandidateUrlAndLabel(cleanUrl, channel.activeSourceLabel)) {
                addCandidate(
                    url = cleanUrl,
                    ext = extHint,
                    autoSniff = false,
                    headers = channel.httpHeaders,
                    sourceLabel = channel.activeSourceLabel,
                )
            }
            for (fallback in channel.fallbackCandidates) {
                if (!AddonAudioSourcePolicy.isAllowedCandidate(fallback)) continue
                val fExt = fallback.containerExtension.takeIf { it.isNotBlank() }
                addCandidate(
                    url = fallback.url,
                    ext = fExt,
                    autoSniff = false,
                    headers = fallback.httpHeaders,
                    sourceLabel = fallback.sourceLabel,
                )
            }
            return list
        }

        addCandidate(cleanUrl, extHint, autoSniff = false, headers = channel.httpHeaders)

        if (detectAudioStreamMimeType(cleanUrl, extHint) != null) {
            addCandidate(cleanUrl, null, autoSniff = true, headers = channel.httpHeaders)
        }

        for (fallback in channel.fallbackCandidates) {
            val fExt = fallback.containerExtension.takeIf { it.isNotBlank() }
            addCandidate(fallback.url, fExt, autoSniff = false, headers = fallback.httpHeaders, sourceLabel = fallback.sourceLabel)
            if (detectAudioStreamMimeType(fallback.url, fExt) != null) {
                addCandidate(fallback.url, null, autoSniff = true, headers = fallback.httpHeaders, sourceLabel = fallback.sourceLabel)
            }
        }

        val queryIdx = cleanUrl.indexOf('?')
        val fragIdx = cleanUrl.indexOf('#')
        val suffixStart = when {
            queryIdx >= 0 && fragIdx >= 0 -> minOf(queryIdx, fragIdx)
            queryIdx >= 0 -> queryIdx
            fragIdx >= 0 -> fragIdx
            else -> cleanUrl.length
        }
        val basePart = cleanUrl.substring(0, suffixStart)
        val suffix = cleanUrl.substring(suffixStart)
        val schemeEnd = basePart.indexOf("://")
        val pathStart = if (schemeEnd >= 0) basePart.indexOf('/', schemeEnd + 3) else basePart.indexOf('/')
        val pathOnly = if (pathStart >= 0) basePart.substring(pathStart) else ""

        when {
            pathOnly.endsWith(".m3u8", ignoreCase = true) -> {
                val base = basePart.dropLast(5)
                addCandidate("$base.ts$suffix", "ts", autoSniff = false, headers = channel.httpHeaders)
                addCandidate("$base$suffix", null, autoSniff = true, headers = channel.httpHeaders)
            }
            pathOnly.endsWith(".ts", ignoreCase = true) -> {
                val base = basePart.dropLast(3)
                addCandidate("$base.m3u8$suffix", "m3u8", autoSniff = false, headers = channel.httpHeaders)
                addCandidate("$base$suffix", null, autoSniff = true, headers = channel.httpHeaders)
            }
        }
        return list
    }

    private fun candidateKey(
        url: String,
        headers: Map<String, String>,
        uaOverride: String? = null,
        forceAutoSniff: Boolean = false,
    ): String {
        val merged = buildMap {
            AudioHttpHeaderPolicy.normalizeHeaders(headers).forEach { (k, v) ->
                put(k.lowercase(Locale.ROOT), v)
            }
            if (!uaOverride.isNullOrBlank()) put("user-agent", uaOverride.trim())
        }
        val hdrStr = merged.entries.sortedBy { it.key }.joinToString("&") { "${it.key}=${it.value}" }
        val modeSuffix = if (forceAutoSniff) "|AUTO" else ""
        return "${url.trim()}|$hdrStr$modeSuffix"
    }

    private fun currentCandidate(): AudioStreamCandidate? =
        audioCandidates.getOrNull(candidateIndex)

    private fun buildAudioMediaItem(
        channel: ExternalAudioChannel,
        candidate: AudioStreamCandidate,
    ): MediaItem {
        val uri = Uri.parse(candidate.url)
        val mimeType = if (candidate.forceAutoSniff) {
            null
        } else {
            detectAudioStreamMimeType(candidate.url, candidate.explicitExtension)
        }
        return MediaItem.Builder()
            .setMediaId("ext-audio:${channel.id}")
            .setUri(uri)
            .apply { if (mimeType != null) setMimeType(mimeType) }
            .build()
    }

    @VisibleForTesting
    internal fun detectAudioStreamMimeType(url: String, extensionHint: String?): String? =
        PlayerMediaHelper.detectMimeType(url, extensionHint)

    private fun seekPlayerVod(activePlayer: ExoPlayer, targetMs: Long) {
        val clampedTarget = targetMs.coerceAtLeast(0L)
        lastVodSeekRealtimeMs = SystemClock.elapsedRealtime()
        activePlayer.seekTo(clampedTarget)
    }

    private fun applyLiveAdjustment(activePlayer: ExoPlayer) {
        val windowStart = 0L
        val duration = activePlayer.duration.takeIf { it > 0L && it != C.TIME_UNSET } ?: 0L
        val adjustment = ExternalAudioSyncPolicy.computeLiveDeltaAdjustment(
            desiredOffsetMs = desiredOffsetMs,
            alreadyAppliedOffsetMs = appliedLiveOffsetMs,
            currentAudioPositionMs = activePlayer.currentPosition.coerceAtLeast(0L),
            isCurrentItemSeekable = activePlayer.isCurrentMediaItemSeekable && duration > 0L,
            seekableWindowStartMs = windowStart,
            seekableWindowEndMs = duration,
        )
        appliedLiveOffsetMs = adjustment.newAppliedOffsetMs

        adjustment.seekTargetMs?.let { target ->
            activePlayer.seekTo(target)
            return
        }

        if (adjustment.holdDelayMs > 0L && !pausedByPrimary) {
            val activeHoldGen = ++holdGeneration
            val activeGen = generation
            holdResumeRunnable?.let(mainHandler::removeCallbacks)
            activePlayer.pause()
            val runnable = Runnable {
                holdResumeRunnable = null
                if (isCurrentPlayer(activeGen, activePlayer) &&
                    holdGeneration == activeHoldGen &&
                    !pausedByPrimary
                ) {
                    activePlayer.play()
                }
            }
            holdResumeRunnable = runnable
            mainHandler.postDelayed(runnable, adjustment.holdDelayMs)
        }
    }

    private fun applyLoudnessEnhancer(activePlayer: ExoPlayer) {
        releaseLoudnessEnhancer()
        if (!boostEnabled) return
        val sessionId = activePlayer.audioSessionId
        if (sessionId == C.AUDIO_SESSION_ID_UNSET || sessionId == 0) return
        try {
            loudnessEnhancer = LoudnessEnhancer(sessionId).apply {
                setTargetGain(500) // +5 dB safe clarity boost
                enabled = true
            }
        } catch (e: Throwable) {
            Log.w(TAG, "LoudnessEnhancer unavailable on device: ${e.message}")
            loudnessEnhancer = null
        }
    }

    private fun scheduleWatchdog(activeGen: Long) {
        cancelWatchdog()
        val timeoutMs = if (pcmVerified) {
            ExternalAudioSyncPolicy.REBUFFER_WATCHDOG_MS
        } else {
            ExternalAudioSyncPolicy.STARTUP_WATCHDOG_MS
        }
        val runnable = Runnable {
            watchdogRunnable = null
            if (!isCurrentGeneration(activeGen)) return@Runnable
            val p = player ?: return@Runnable
            if (p.playbackState != Player.STATE_READY || !pcmVerified) {
                scheduleRetry(
                    activeGen = activeGen,
                    message = "انتهت مهلة التخزين المؤقت للصوت الخارجي؛ جارٍ إعادة المحاولة...",
                    isPermanent = false,
                    tryAlternateCandidate = true,
                    failureCategory = AudioFailureCategory.TIMEOUT,
                )
            }
        }
        watchdogRunnable = runnable
        mainHandler.postDelayed(runnable, timeoutMs)
    }

    private fun scheduleStabilityReset(
        activeGen: Long,
        audioPlayer: ExoPlayer,
        channel: ExternalAudioChannel,
    ) {
        cancelStabilityReset()
        val runnable = Runnable {
            stabilityResetRunnable = null
            if (!isCurrentPlayer(activeGen, audioPlayer) || activeChannel?.id != channel.id) {
                return@Runnable
            }
            if (pcmVerified && audioPlayer.playbackState == Player.STATE_READY) {
                val continuousMs = (SystemClock.elapsedRealtime() - pcmActiveStartedRealtimeMs).coerceAtLeast(0L)
                if (ExternalAudioSyncPolicy.shouldResetRetryAfterStability(continuousMs) && retryAttempt > 0) {
                    Log.i(
                        TAG,
                        "External audio stability reached (${continuousMs}ms): resetting retryAttempt from $retryAttempt to 0",
                    )
                    retryAttempt = 0
                    _engineState.value = _engineState.value.copy(retryAttempt = 0)
                }
            }
        }
        stabilityResetRunnable = runnable
        mainHandler.postDelayed(runnable, ExternalAudioSyncPolicy.STABILITY_RESET_MS)
    }

    private fun scheduleRetry(
        activeGen: Long,
        message: String,
        isPermanent: Boolean,
        tryAlternateCandidate: Boolean = false,
        failureCategory: AudioFailureCategory? = null,
    ) {
        if (!isCurrentGeneration(activeGen)) return
        val channel = activeChannel ?: return
        cancelWatchdog()
        cancelRetry()
        cancelStabilityReset()
        stopCurrentSourceInternal()
        pcmVerified = false

        if (isPermanent) {
            currentCandidate()?.let { failed ->
                permanentlyFailedCandidateKeys += candidateKey(
                    url = failed.url,
                    headers = failed.customHeaders,
                    uaOverride = failed.userAgentOverride,
                    forceAutoSniff = failed.forceAutoSniff,
                )
            }
        }

        if (tryAlternateCandidate) {
            val nextIdx = ((candidateIndex + 1) until audioCandidates.size).firstOrNull { idx ->
                val cand = audioCandidates[idx]
                candidateKey(
                    url = cand.url,
                    headers = cand.customHeaders,
                    uaOverride = cand.userAgentOverride,
                    forceAutoSniff = cand.forceAutoSniff,
                ) !in permanentlyFailedCandidateKeys
            }
            if (nextIdx != null) {
                candidateIndex = nextIdx
                val nextCand = audioCandidates[nextIdx]
                _engineState.value = ExternalAudioEngineState(
                    channelId = channel.id,
                    status = ExternalAudioStatus.RECOVERING,
                    isPcmVerified = false,
                    statusMessage = "تجربة مسار صوت بديل...",
                    errorMessage = message,
                    retryAttempt = retryAttempt,
                    maxRetries = ExternalAudioSyncPolicy.MAX_RETRY_ATTEMPTS,
                    activeSourceLabel = nextCand.sourceLabel.takeIf { it.isNotBlank() },
                    failureCategory = failureCategory,
                )
                val runnable = Runnable {
                    retryRunnable = null
                    if (isCurrentGeneration(activeGen)) {
                        startPlayer(activeGen, channel)
                    }
                }
                retryRunnable = runnable
                mainHandler.postDelayed(runnable, 100L)
                return
            }
        }

        val refresher = addonStreamRefresher
        if (channel.sourceType == ExternalAudioSourceType.ADDON &&
            refresher != null &&
            addonRenewalCount < ExternalAudioSyncPolicy.MAX_ADDON_STREAM_RENEWALS
        ) {
            _engineState.value = ExternalAudioEngineState(
                channelId = channel.id,
                status = ExternalAudioStatus.RECOVERING,
                isPcmVerified = false,
                statusMessage = "جارٍ تجديد رابط الصوت من الإضافة...",
                errorMessage = message,
                retryAttempt = retryAttempt,
                maxRetries = ExternalAudioSyncPolicy.MAX_RETRY_ATTEMPTS,
                activeSourceLabel = currentCandidate()?.sourceLabel?.takeIf { it.isNotBlank() },
                failureCategory = failureCategory,
            )
            addonRenewalJob?.cancel()
            addonRenewalJob = ioScope.launch {
                val renewResult = try {
                    refresher.invoke(channel)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Result.failure(t)
                }
                if (!isActive || !isCurrentGeneration(activeGen)) return@launch
                runOnMain {
                    if (!isCurrentGeneration(activeGen)) return@runOnMain
                    val rawRenewed = renewResult.getOrNull()
                    val renewed = rawRenewed?.let { AddonAudioSourcePolicy.filterAllowedChannel(it) }
                    if (renewed != null) {
                        val rebuilt = buildAudioCandidates(renewed)
                        val freshIdx = rebuilt.indexOfFirst { cand ->
                            candidateKey(
                                url = cand.url,
                                headers = cand.customHeaders,
                                uaOverride = cand.userAgentOverride,
                                forceAutoSniff = cand.forceAutoSniff,
                            ) !in permanentlyFailedCandidateKeys
                        }
                        if (freshIdx >= 0) {
                            addonRenewalCount++
                            activeChannel = renewed
                            audioCandidates = rebuilt
                            candidateIndex = freshIdx
                            uaFallbackAdded = false
                            val picked = rebuilt[freshIdx]
                            logDiagnostic(
                                "addon_stream_renewed channelId=${renewed.id}, renewal=$addonRenewalCount, " +
                                    "newSource=${picked.sourceLabel}, candidates=${rebuilt.size}",
                            )
                            _engineState.value = _engineState.value.copy(
                                status = ExternalAudioStatus.RECOVERING,
                                statusMessage = "جارٍ الاتصال بالمسار المحدّث...",
                                activeSourceLabel = picked.sourceLabel.takeIf { it.isNotBlank() },
                            )
                            startPlayer(activeGen, renewed)
                            return@runOnMain
                        }
                    }
                    val finalErr = renewResult.exceptionOrNull()?.message
                        ?: if (rawRenewed != null && renewed == null) AddonAudioSourcePolicy.NO_ALLOWED_SOURCES_ERROR_AR else message
                    failPermanently(activeGen, finalErr, failureCategory)
                }
            }
            return
        }

        val firstRetryableIdx = audioCandidates.indexOfFirst { cand ->
            candidateKey(
                url = cand.url,
                headers = cand.customHeaders,
                uaOverride = cand.userAgentOverride,
                forceAutoSniff = cand.forceAutoSniff,
            ) !in permanentlyFailedCandidateKeys
        }
        val nextAttempt = retryAttempt + 1
        if (firstRetryableIdx < 0 || nextAttempt > ExternalAudioSyncPolicy.MAX_RETRY_ATTEMPTS) {
            failPermanently(activeGen, message, failureCategory)
            return
        }

        retryAttempt = nextAttempt
        candidateIndex = firstRetryableIdx
        val delayMs = ExternalAudioSyncPolicy.backoffDelayMs(nextAttempt)
        Log.i(
            TAG,
            "Scheduling external audio retry: channelId=${channel.id}, attempt=$nextAttempt/${ExternalAudioSyncPolicy.MAX_RETRY_ATTEMPTS}, delayMs=$delayMs",
        )
        _engineState.value = ExternalAudioEngineState(
            channelId = channel.id,
            status = ExternalAudioStatus.RECOVERING,
            isPcmVerified = false,
            statusMessage = "إعادة الاتصال بالصوت ($nextAttempt/${ExternalAudioSyncPolicy.MAX_RETRY_ATTEMPTS})...",
            errorMessage = message,
            retryAttempt = nextAttempt,
            maxRetries = ExternalAudioSyncPolicy.MAX_RETRY_ATTEMPTS,
            activeSourceLabel = currentCandidate()?.sourceLabel?.takeIf { it.isNotBlank() },
            failureCategory = failureCategory,
        )

        val runnable = Runnable {
            retryRunnable = null
            if (isCurrentGeneration(activeGen)) {
                startPlayer(activeGen, channel)
            }
        }
        retryRunnable = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun failPermanently(
        activeGen: Long,
        message: String,
        failureCategory: AudioFailureCategory? = null,
    ) {
        if (!isCurrentGeneration(activeGen)) return
        val channel = activeChannel
        generation++
        cancelAllRunnables()
        stopCurrentSourceInternal()
        pcmVerified = false
        _engineState.value = ExternalAudioEngineState(
            channelId = channel?.id,
            status = ExternalAudioStatus.ERROR,
            isPcmVerified = false,
            statusMessage = null,
            errorMessage = message,
            retryAttempt = retryAttempt,
            maxRetries = ExternalAudioSyncPolicy.MAX_RETRY_ATTEMPTS,
            activeSourceLabel = currentCandidate()?.sourceLabel?.takeIf { it.isNotBlank() },
            failureCategory = failureCategory,
        )
    }

    @VisibleForTesting
    internal fun getRetryAttemptForTesting(): Int = retryAttempt

    @VisibleForTesting
    internal fun simulateErrorForTesting(
        message: String,
        isPermanent: Boolean,
        tryAlternateCandidate: Boolean = true,
        failureCategory: AudioFailureCategory = AudioFailureCategory.HTTP_401_403,
    ) {
        val currentGen = generation
        scheduleRetry(
            activeGen = currentGen,
            message = message,
            isPermanent = isPermanent,
            tryAlternateCandidate = tryAlternateCandidate,
            failureCategory = failureCategory,
        )
    }

    private fun isCurrentGeneration(targetGen: Long): Boolean =
        generation == targetGen && activeChannel != null

    private fun isCurrentPlayer(targetGen: Long, candidate: ExoPlayer): Boolean =
        isCurrentGeneration(targetGen) && player === candidate

    private fun cancelRetry() {
        retryRunnable?.let(mainHandler::removeCallbacks)
        retryRunnable = null
    }

    private fun cancelWatchdog() {
        watchdogRunnable?.let(mainHandler::removeCallbacks)
        watchdogRunnable = null
    }

    private fun cancelStabilityReset() {
        stabilityResetRunnable?.let(mainHandler::removeCallbacks)
        stabilityResetRunnable = null
    }

    private fun cancelAllRunnables() {
        cancelRetry()
        cancelWatchdog()
        cancelStabilityReset()
        holdResumeRunnable?.let(mainHandler::removeCallbacks)
        holdResumeRunnable = null
    }

    private fun releaseLoudnessEnhancer() {
        try {
            loudnessEnhancer?.release()
        } catch (_: Throwable) {
        } finally {
            loudnessEnhancer = null
        }
    }

    private fun stopCurrentSourceInternal() {
        startAttemptGen++
        cancelIoJobs()
        activeNetworkProbe = null
        activeAudioHeaders = emptyMap()
        activeCandidateOriginUrl = ""
        scopedCookieJar.clear()
        val activePlayer = player ?: return
        playerListener?.let(activePlayer::removeListener)
        analyticsListener?.let(activePlayer::removeAnalyticsListener)
        playerListener = null
        analyticsListener = null
        releaseLoudnessEnhancer()
        try {
            activePlayer.playWhenReady = false
            activePlayer.stop()
            activePlayer.clearMediaItems()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to stop current external audio source", e)
        }
    }

    private fun releasePlayerInternal() {
        stopCurrentSourceInternal()
        val old = player
        player = null
        if (old != null) {
            try {
                old.release()
            } catch (e: Exception) {
                Log.w(TAG, "Failed to release external audio player", e)
            }
        }
        mediaSourceFactory = null
        httpDataSourceFactory = null
        audioHttpClient = null
        activeAudioHeaders = emptyMap()
        activeCandidateOriginUrl = ""
        scopedCookieJar.clear()
    }

    private class NetworkProbe(
        private val channelId: String,
        private val attempt: Int,
        private val candidate: Int,
        private val prepareAtMs: Long,
        private val log: (String) -> Unit,
    ) {
        private val firstOpenClaimed = AtomicBoolean(false)
        private val firstBytesLogged = AtomicBoolean(false)
        private val dnsMs = AtomicLong(-1L)
        private val connectMs = AtomicLong(-1L)
        private val ttfbMs = AtomicLong(-1L)
        private val firstBytesMs = AtomicLong(-1L)

        fun claimFirstOpen(): Boolean = firstOpenClaimed.compareAndSet(false, true)

        fun recordDns(durationMs: Long) {
            dnsMs.compareAndSet(-1L, durationMs)
        }

        fun recordConnect(durationMs: Long) {
            connectMs.compareAndSet(-1L, durationMs)
        }

        fun recordTtfb(durationMs: Long) {
            ttfbMs.compareAndSet(-1L, durationMs)
        }

        fun timingSummary(): String = buildString {
            val d = dnsMs.get()
            val c = connectMs.get()
            val t = ttfbMs.get()
            val fb = firstBytesMs.get()
            if (d >= 0L) append("dnsMs=").append(d).append(' ')
            if (c >= 0L) append("connectMs=").append(c).append(' ')
            if (t >= 0L) append("ttfbMs=").append(t).append(' ')
            if (fb >= 0L) append("firstBytesMs=").append(fb)
        }.trim()

        fun openStarted() {
            log(
                "http_open_started channelId=$channelId, attempt=$attempt, candidate=$candidate, " +
                    "prepareToOpenMs=${elapsedSincePrepare()}",
            )
        }

        fun openCompleted(openDurationMs: Long, contentLength: Long) {
            log(
                "http_open_completed channelId=$channelId, attempt=$attempt, candidate=$candidate, " +
                    "openDurationMs=$openDurationMs, prepareToOpenMs=${elapsedSincePrepare()}, " +
                    "contentLength=$contentLength",
            )
        }

        fun openFailed(openDurationMs: Long, error: Throwable) {
            log(
                "http_open_failed channelId=$channelId, attempt=$attempt, candidate=$candidate, " +
                    "openDurationMs=$openDurationMs, prepareToOpenMs=${elapsedSincePrepare()}, " +
                    "error=${error.javaClass.simpleName}",
            )
        }

        fun firstBytes(byteCount: Int) {
            if (firstBytesLogged.compareAndSet(false, true)) {
                val fb = elapsedSincePrepare()
                firstBytesMs.compareAndSet(-1L, fb)
                log(
                    "http_first_bytes channelId=$channelId, attempt=$attempt, candidate=$candidate, " +
                        "prepareToFirstBytesMs=$fb, byteCount=$byteCount",
                )
            }
        }

        private fun elapsedSincePrepare(): Long =
            (SystemClock.elapsedRealtime() - prepareAtMs).coerceAtLeast(0L)
    }

    private class AudioOkHttpEventListener(
        private val probeProvider: () -> NetworkProbe?,
    ) : EventListener() {
        private var dnsStartMs: Long = 0L
        private var connectStartMs: Long = 0L
        private var callStartMs: Long = 0L

        override fun callStart(call: Call) {
            callStartMs = SystemClock.elapsedRealtime()
        }

        override fun dnsStart(call: Call, domainName: String) {
            dnsStartMs = SystemClock.elapsedRealtime()
        }

        override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) {
            if (dnsStartMs > 0L) {
                probeProvider()?.recordDns((SystemClock.elapsedRealtime() - dnsStartMs).coerceAtLeast(0L))
            }
        }

        override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
            connectStartMs = SystemClock.elapsedRealtime()
        }

        override fun connectEnd(
            call: Call,
            inetSocketAddress: InetSocketAddress,
            proxy: Proxy,
            protocol: okhttp3.Protocol?,
        ) {
            if (connectStartMs > 0L) {
                probeProvider()?.recordConnect((SystemClock.elapsedRealtime() - connectStartMs).coerceAtLeast(0L))
            }
        }

        override fun responseHeadersStart(call: Call) {
            if (callStartMs > 0L) {
                probeProvider()?.recordTtfb((SystemClock.elapsedRealtime() - callStartMs).coerceAtLeast(0L))
            }
        }

        override fun callFailed(call: Call, ioe: IOException) {
            // Handled by Player.Listener.onPlayerError with full classification
        }
    }

    private class DiagnosticDataSourceFactory(
        private val upstreamFactory: DataSource.Factory,
        private val probeProvider: () -> NetworkProbe?,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            DiagnosticDataSource(upstreamFactory.createDataSource(), probeProvider)
    }

    private class DiagnosticDataSource(
        private val upstream: DataSource,
        private val probeProvider: () -> NetworkProbe?,
    ) : DataSource {
        private var trackedProbe: NetworkProbe? = null

        override fun addTransferListener(transferListener: TransferListener) {
            upstream.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            val candidateProbe = probeProvider()
            trackedProbe = candidateProbe?.takeIf { it.claimFirstOpen() }
            val startedAtMs = SystemClock.elapsedRealtime()
            trackedProbe?.openStarted()
            return try {
                val length = upstream.open(dataSpec)
                trackedProbe?.openCompleted(
                    openDurationMs = (SystemClock.elapsedRealtime() - startedAtMs).coerceAtLeast(0L),
                    contentLength = length,
                )
                length
            } catch (error: Throwable) {
                trackedProbe?.openFailed(
                    openDurationMs = (SystemClock.elapsedRealtime() - startedAtMs).coerceAtLeast(0L),
                    error = error,
                )
                throw error
            }
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val bytesRead = upstream.read(buffer, offset, length)
            if (bytesRead > 0) trackedProbe?.firstBytes(bytesRead)
            return bytesRead
        }

        override fun getUri(): Uri? = upstream.uri

        override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

        override fun close() {
            upstream.close()
        }
    }

    private fun logDiagnostic(message: String) {
        if (com.liquidtv.app.BuildConfig.DEBUG) {
            Log.i(TAG, "DIAG $message")
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    companion object {
        private const val TAG = "ExternalAudioCtrl"
        private const val MAX_AUDIO_CANDIDATES = 12
        private const val FALLBACK_AUDIO_USER_AGENT = "VLC/3.0.20 LibVLC/3.0.20"
        private const val VAVOO_FALLBACK_USER_AGENT = "VAVOO/2.6"
    }
}
