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
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.mp3.Mp3Extractor
import androidx.media3.extractor.ts.AdtsExtractor
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import com.liquidtv.app.data.audio.AudioNetworkSecurityValidator
import com.liquidtv.app.data.security.LogSanitizer
import com.liquidtv.app.di.NetworkModule
import com.liquidtv.app.domain.model.ExternalAudioChannel
import com.liquidtv.app.domain.model.ExternalAudioSourceType
import com.liquidtv.app.domain.model.ExternalAudioStatus
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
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
)

interface ExternalAudioController {
    val engineState: StateFlow<ExternalAudioEngineState>

    fun startSession()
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
class Media3ExternalAudioController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val okHttpClient: OkHttpClient,
) : ExternalAudioController {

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

    private var generation: Long = 0L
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
    private var prepareStartedRealtimeMs: Long = 0L
    private var readyLoggedForAttempt: Boolean = false
    private var sourceAttemptNumber: Int = 0
    private var firstPcmLoggedForAttempt: Boolean = false
    private var liveEndedRefreshCount: Int = 0
    private var liveEndedWindowStartMs: Long = 0L
    @Volatile private var activeNetworkProbe: NetworkProbe? = null

    private var audioCandidates: MutableList<AudioStreamCandidate> = mutableListOf()
    private var candidateIndex: Int = 0
    private var uaFallbackAdded: Boolean = false

    @Volatile
    private var activeAudioHeaders: Map<String, String> = emptyMap()

    private var retryRunnable: Runnable? = null
    private var watchdogRunnable: Runnable? = null
    private var stabilityResetRunnable: Runnable? = null
    private var holdResumeRunnable: Runnable? = null

    @VisibleForTesting
    internal data class AudioStreamCandidate(
        val url: String,
        val explicitExtension: String?,
        val forceAutoSniff: Boolean = false,
        val userAgentOverride: String? = null,
        val customHeaders: Map<String, String> = emptyMap(),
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
            logDiagnostic("attach_received channelId=${channel.id}, startPaused=$startPaused")
            generation++
            holdGeneration++
            val activeGen = generation
            cancelAllRunnables()
            stopCurrentSourceInternal()

            this.activeChannel = channel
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
            this.audioCandidates = buildAudioCandidates(channel)
            this.candidateIndex = 0
            this.uaFallbackAdded = false
            this.activeAudioHeaders = emptyMap()

            _engineState.value = ExternalAudioEngineState(
                channelId = channel.id,
                status = ExternalAudioStatus.CONNECTING,
                isPcmVerified = false,
                statusMessage = "جارٍ الاتصال بـ ${channel.name}...",
                errorMessage = null,
                retryAttempt = 0,
                maxRetries = ExternalAudioSyncPolicy.MAX_RETRY_ATTEMPTS,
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
            cancelAllRunnables()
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
            cancelAllRunnables()
            releasePlayerInternal()
            _engineState.value = ExternalAudioEngineState()
        }
    }

    private fun startPlayer(activeGen: Long, channel: ExternalAudioChannel) {
        if (!isCurrentGeneration(activeGen)) return
        val url = channel.streamUrl.trim()
        ioScope.launch {
            val validationStartedAtMs = SystemClock.elapsedRealtime()
            logDiagnostic(
                "validation_started channelId=${channel.id}, " +
                    "sinceAttachMs=${(validationStartedAtMs - attachRequestedRealtimeMs).coerceAtLeast(0L)}",
            )
            val validationError = try {
                AudioNetworkSecurityValidator.assertSafeUrl(url)
                null
            } catch (e: Exception) {
                e
            }
            val validationFinishedAtMs = SystemClock.elapsedRealtime()
            logDiagnostic(
                "validation_finished channelId=${channel.id}, " +
                    "validationMs=${(validationFinishedAtMs - validationStartedAtMs).coerceAtLeast(0L)}, " +
                    "sinceAttachMs=${(validationFinishedAtMs - attachRequestedRealtimeMs).coerceAtLeast(0L)}, " +
                    "result=${if (validationError == null) "ok" else validationError.javaClass.simpleName}",
            )
            runOnMain {
                if (!isCurrentGeneration(activeGen)) return@runOnMain
                logDiagnostic(
                    "validation_callback channelId=${channel.id}, " +
                        "sinceAttachMs=${(SystemClock.elapsedRealtime() - attachRequestedRealtimeMs).coerceAtLeast(0L)}",
                )
                if (validationError != null) {
                    failPermanently(activeGen, validationError.message ?: "رابط مصدر الصوت غير صالح")
                } else {
                    startValidatedPlayer(activeGen, channel)
                }
            }
        }
    }

    private fun ensurePlayer(): ExoPlayer {
        player?.let { return it }

        val audioClient = okHttpClient.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
        audioHttpClient = audioClient

        val dataSourceFactory = OkHttpDataSource.Factory(audioClient)
            .setUserAgent(NetworkModule.DEFAULT_MEDIA_USER_AGENT)
        httpDataSourceFactory = dataSourceFactory

        val resolvingDataSourceFactory = ResolvingDataSource.Factory(dataSourceFactory) { dataSpec ->
            val headers = activeAudioHeaders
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
            .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(4))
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
                                activeGen,
                                "مصدر الصوت المختار لا يحتوي على مسار صوتي قابل للتشغيل",
                                isPermanent = true,
                                tryAlternateCandidate = true,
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
                            activeGen,
                            "انقطع بث الصوت الخارجي؛ جارٍ إعادة الاتصال...",
                            isPermanent = false,
                            tryAlternateCandidate = true,
                        )
                    }
                    Player.STATE_IDLE -> Unit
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

                val activeUrl = currentCandidate()?.url ?: channel.streamUrl
                val httpErr = PlayerMediaHelper.findCause<HttpDataSource.InvalidResponseCodeException>(error)
                val playDurationMs = if (pcmActiveStartedRealtimeMs > 0L) {
                    (SystemClock.elapsedRealtime() - pcmActiveStartedRealtimeMs).coerceAtLeast(0L)
                } else {
                    0L
                }
                Log.w(
                    TAG,
                    "External audio error: channelId=${channel.id}, attempt=$sourceAttemptNumber, " +
                        "candidate=${candidateIndex + 1}/${audioCandidates.size.coerceAtLeast(1)}, " +
                        "playDurationMs=$playDurationMs, state=${audioPlayer.playbackState}, " +
                        "url=${LogSanitizer.sanitizeUrl(activeUrl)}, cause=${PlayerMediaHelper.describeRootCause(error)}",
                )

                val httpCode = httpErr?.responseCode
                if (httpCode != null && httpCode in setOf(400, 403, 405, 406, 503) && !uaFallbackAdded) {
                    uaFallbackAdded = true
                    audioCandidates += AudioStreamCandidate(
                        url = channel.streamUrl,
                        explicitExtension = null,
                        forceAutoSniff = true,
                        userAgentOverride = FALLBACK_AUDIO_USER_AGENT,
                        customHeaders = channel.httpHeaders,
                    )
                }

                val permanent = PlayerMediaHelper.isPermanentError(error)
                val tryAlternate = PlayerMediaHelper.shouldTryAlternateCandidate(error)
                val message = PlayerMediaHelper.formatPlaybackError(error)
                scheduleRetry(
                    activeGen = activeGen,
                    message = message,
                    isPermanent = permanent,
                    tryAlternateCandidate = tryAlternate,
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
                if (!firstPcmLoggedForAttempt) {
                    firstPcmLoggedForAttempt = true
                    pcmActiveStartedRealtimeMs = now
                    val firstPcmElapsedMs = (now - sourceAttemptStartedRealtimeMs).coerceAtLeast(0L)
                    logDiagnostic(
                        "first_pcm channelId=${channel.id}, attempt=$sourceAttemptNumber, " +
                            "candidate=${candidateIndex + 1}/${audioCandidates.size.coerceAtLeast(1)}, " +
                            "attemptElapsedMs=$firstPcmElapsedMs, " +
                            "sinceAttachMs=${(now - attachRequestedRealtimeMs).coerceAtLeast(0L)}, " +
                            "prepareToPcmMs=${if (prepareStartedRealtimeMs > 0L) (now - prepareStartedRealtimeMs).coerceAtLeast(0L) else -1L}",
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
            val candidate = currentCandidate()
                ?: AudioStreamCandidate(
                    url = channel.streamUrl,
                    explicitExtension = channel.containerExtension,
                    customHeaders = channel.httpHeaders,
                )
            activeAudioHeaders = buildMap {
                putAll(candidate.customHeaders)
                if (candidate.userAgentOverride != null) {
                    put("User-Agent", candidate.userAgentOverride)
                }
            }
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
                "prepare_started channelId=${channel.id}, attempt=$sourceAttemptNumber, " +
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
            scheduleRetry(activeGen, e.message ?: "تعذّر بدء مشغل الصوت الخارجي", isPermanent = false, tryAlternateCandidate = true)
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
        ) {
            val clean = url.trim()
            if (clean.isEmpty()) return
            val key = "$clean|${if (autoSniff) "AUTO" else ext.orEmpty()}|${ua.orEmpty()}|${headers.hashCode()}"
            if (seen.add(key) && list.size < MAX_AUDIO_CANDIDATES) {
                list += AudioStreamCandidate(clean, ext, autoSniff, ua, headers)
            }
        }

        val cleanUrl = channel.streamUrl.trim()
        val extHint = channel.containerExtension.takeIf { it.isNotBlank() }
        addCandidate(cleanUrl, extHint, autoSniff = false, headers = channel.httpHeaders)

        if (detectAudioStreamMimeType(cleanUrl, extHint) != null) {
            addCandidate(cleanUrl, null, autoSniff = true, headers = channel.httpHeaders)
        }

        for (fallback in channel.fallbackCandidates) {
            val fExt = fallback.containerExtension.takeIf { it.isNotBlank() }
            addCandidate(fallback.url, fExt, autoSniff = false, headers = fallback.httpHeaders)
            if (detectAudioStreamMimeType(fallback.url, fExt) != null) {
                addCandidate(fallback.url, null, autoSniff = true, headers = fallback.httpHeaders)
            }
        }

        if (channel.sourceType == ExternalAudioSourceType.ADDON) {
            return list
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
        val runnable = Runnable {
            watchdogRunnable = null
            if (!isCurrentGeneration(activeGen)) return@Runnable
            val p = player ?: return@Runnable
            if (p.playbackState != Player.STATE_READY || !pcmVerified) {
                scheduleRetry(
                    activeGen,
                    "انتهت مهلة التخزين المؤقت للصوت الخارجي؛ جارٍ إعادة المحاولة...",
                    isPermanent = false,
                    tryAlternateCandidate = true,
                )
            }
        }
        watchdogRunnable = runnable
        mainHandler.postDelayed(runnable, ExternalAudioSyncPolicy.BUFFERING_WATCHDOG_MS)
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
    ) {
        if (!isCurrentGeneration(activeGen)) return
        val channel = activeChannel ?: return
        cancelWatchdog()
        cancelRetry()
        cancelStabilityReset()
        stopCurrentSourceInternal()
        pcmVerified = false

        if (tryAlternateCandidate && candidateIndex + 1 < audioCandidates.size) {
            candidateIndex++
            _engineState.value = ExternalAudioEngineState(
                channelId = channel.id,
                status = ExternalAudioStatus.RECOVERING,
                isPcmVerified = false,
                statusMessage = "تجربة مسار صوت بديل...",
                errorMessage = message,
                retryAttempt = retryAttempt,
                maxRetries = ExternalAudioSyncPolicy.MAX_RETRY_ATTEMPTS,
            )
            val runnable = Runnable {
                retryRunnable = null
                if (isCurrentGeneration(activeGen)) {
                    startPlayer(activeGen, channel)
                }
            }
            retryRunnable = runnable
            mainHandler.postDelayed(runnable, 150L)
            return
        }

        val nextAttempt = retryAttempt + 1
        if (isPermanent || nextAttempt > ExternalAudioSyncPolicy.MAX_RETRY_ATTEMPTS) {
            failPermanently(activeGen, message)
            return
        }

        retryAttempt = nextAttempt
        candidateIndex = 0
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

    private fun failPermanently(activeGen: Long, message: String) {
        if (!isCurrentGeneration(activeGen)) return
        val channel = activeChannel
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
        )
    }

    @VisibleForTesting
    internal fun getRetryAttemptForTesting(): Int = retryAttempt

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

        fun claimFirstOpen(): Boolean = firstOpenClaimed.compareAndSet(false, true)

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
                log(
                    "http_first_bytes channelId=$channelId, attempt=$attempt, candidate=$candidate, " +
                        "prepareToFirstBytesMs=${elapsedSincePrepare()}, byteCount=$byteCount",
                )
            }
        }

        private fun elapsedSincePrepare(): Long =
            (SystemClock.elapsedRealtime() - prepareAtMs).coerceAtLeast(0L)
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
        private const val MAX_AUDIO_CANDIDATES = 6
        private const val FALLBACK_AUDIO_USER_AGENT = "VLC/3.0.20 LibVLC/3.0.20"
    }
}
