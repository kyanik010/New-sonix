package com.liquidtv.app.player

import android.app.ActivityManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.annotation.OptIn
import androidx.annotation.VisibleForTesting
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.mp3.Mp3Extractor
import androidx.media3.extractor.ts.AdtsExtractor
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.liquidtv.app.MainActivity
import com.liquidtv.app.di.NetworkModule
import com.liquidtv.app.domain.repository.UserPreferencesRepository
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/**
 * Single ExoPlayer + MediaSession owner for LIQUID TV.
 * Handles dynamic connection timeouts, per-stream HTTP headers preserved across redirects/HLS segments,
 * cookie persistence, TS/ADTS extractor tolerances, decoder fallback, and TV-tuned buffering.
 */
@AndroidEntryPoint
class LiquidTVPlaybackService : MediaSessionService() {

    @Inject
    lateinit var okHttpClient: OkHttpClient

    @Inject
    lateinit var userPreferencesRepository: UserPreferencesRepository

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var mediaSession: MediaSession? = null
    private var player: ExoPlayer? = null

    @Volatile
    private var dynamicTimeoutMs: Int = 15_000

    private val streamHeadersByUri = ConcurrentHashMap<String, Map<String, String>>()
    private val streamHeadersByHost = ConcurrentHashMap<String, Map<String, String>>()
    private val redirectedHostHeaders = ConcurrentHashMap<String, Map<String, String>>()
    @Volatile
    private var activeStreamHeaders: Map<String, String> = emptyMap()

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        initializePlayerAndSession()
        observePreferences()
    }

    @OptIn(UnstableApi::class)
    private fun initializePlayerAndSession() {
        val playerClient = okHttpClient.newBuilder()
            .followRedirects(true)
            .followSslRedirects(true)
            .addInterceptor { chain ->
                val timeout = dynamicTimeoutMs.coerceIn(5_000, 60_000)
                val req = chain.request()
                val response = chain
                    .withConnectTimeout(timeout, TimeUnit.MILLISECONDS)
                    .withReadTimeout((timeout + 10_000).coerceAtLeast(25_000), TimeUnit.MILLISECONDS)
                    .proceed(req)
                val finalHost = response.request.url.host.lowercase()
                val originHost = req.url.host.lowercase()
                if (finalHost != originHost) {
                    val inherited = streamHeadersByHost[originHost] ?: activeStreamHeaders
                    val safeInherited = inherited.filterKeys { key ->
                        !key.equals("Host", ignoreCase = true) &&
                            !key.equals("Authorization", ignoreCase = true) &&
                            !key.equals("Cookie", ignoreCase = true)
                    }
                    if (safeInherited.isNotEmpty()) {
                        redirectedHostHeaders[finalHost] = safeInherited
                    }
                }
                response
            }
            .build()

        val okHttpDataSourceFactory = OkHttpDataSource.Factory(playerClient)
            .setUserAgent(NetworkModule.DEFAULT_MEDIA_USER_AGENT)

        val resolvingDataSourceFactory = ResolvingDataSource.Factory(okHttpDataSourceFactory) { dataSpec ->
            val uriString = dataSpec.uri.toString()
            val host = dataSpec.uri.host?.lowercase()
            val headers = streamHeadersByUri[uriString]
                ?: host?.let { streamHeadersByHost[it] ?: redirectedHostHeaders[it] }
                ?: activeStreamHeaders
            if (headers.isEmpty()) {
                dataSpec
            } else {
                val merged = LinkedHashMap<String, String>(headers.size)
                val existingKeysLower = dataSpec.httpRequestHeaders.keys.map { it.lowercase() }.toSet()
                for ((k, v) in headers) {
                    val lower = k.lowercase()
                    if (lower != "host" && (lower == "user-agent" || lower !in existingKeysLower)) {
                        merged[k] = v
                    }
                }
                if (merged.isEmpty()) dataSpec else dataSpec.withAdditionalHeaders(merged)
            }
        }

        val mediaSourceFactory = buildPlaybackMediaSourceFactory(this, resolvingDataSourceFactory)

        val isLowRam = (getSystemService(ACTIVITY_SERVICE) as? ActivityManager)?.isLowRamDevice == true
        val loadControlBuilder = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                if (isLowRam) 6_000 else 12_000,
                if (isLowRam) 20_000 else 35_000,
                if (isLowRam) 1_500 else 2_000,
                if (isLowRam) 3_000 else 4_000,
            )
        if (isLowRam) {
            loadControlBuilder
                .setTargetBufferBytes(16 * 1024 * 1024)
                .setPrioritizeTimeOverSizeThresholds(false)
        } else {
            loadControlBuilder.setPrioritizeTimeOverSizeThresholds(true)
        }
        val loadControl = loadControlBuilder.build()

        val renderersFactory = buildRenderersFactory(this)
        val trackSelector = buildTrackSelector(this)

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()

        val exoPlayer = ExoPlayer.Builder(this, renderersFactory)
            .setTrackSelector(trackSelector)
            .setMediaSourceFactory(mediaSourceFactory)
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttributes, /* handleAudioFocus= */ true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
            .apply {
                playWhenReady = true
                repeatMode = Player.REPEAT_MODE_OFF
            }
        player = exoPlayer

        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val callback = object : MediaSession.Callback {
            override fun onAddMediaItems(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo,
                mediaItems: MutableList<MediaItem>,
            ): ListenableFuture<MutableList<MediaItem>> {
                cacheHeaders(mediaItems)
                return Futures.immediateFuture(mediaItems)
            }

            override fun onSetMediaItems(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo,
                mediaItems: MutableList<MediaItem>,
                startIndex: Int,
                startPositionMs: Long,
            ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
                cacheHeaders(mediaItems)
                return super.onSetMediaItems(mediaSession, controller, mediaItems, startIndex, startPositionMs)
            }
        }

        mediaSession = MediaSession.Builder(this, exoPlayer)
            .setSessionActivity(pendingIntent)
            .setCallback(callback)
            .build()
    }

    private fun cacheHeaders(mediaItems: List<MediaItem>) {
        var latestHeaders: Map<String, String> = emptyMap()
        mediaItems.forEach { item ->
            val headers = PlayerMediaHelper.extractHeaders(item)
            val uri = item.localConfiguration?.uri ?: item.requestMetadata.mediaUri
            if (uri != null) {
                if (headers.isNotEmpty()) {
                    streamHeadersByUri[uri.toString()] = headers
                    uri.host?.lowercase()?.let { host ->
                        streamHeadersByHost[host] = headers
                    }
                    latestHeaders = headers
                } else {
                    streamHeadersByUri.remove(uri.toString())
                    uri.host?.lowercase()?.let { host ->
                        streamHeadersByHost.remove(host)
                    }
                }
            }
        }
        activeStreamHeaders = latestHeaders
        redirectedHostHeaders.clear()
    }

    private data class PlaybackPreferencesSnapshot(
        val connectionTimeout: Int,
        val defaultQuality: String,
        val subtitlesEnabled: Boolean,
        val preferredSubtitleLanguage: String,
    )

    private fun observePreferences() {
        serviceScope.launch {
            userPreferencesRepository.userPreferences
                .map { prefs ->
                    PlaybackPreferencesSnapshot(
                        connectionTimeout = prefs.connectionTimeout,
                        defaultQuality = prefs.defaultQuality,
                        subtitlesEnabled = prefs.subtitlesEnabled,
                        preferredSubtitleLanguage = prefs.preferredSubtitleLanguage,
                    )
                }
                .distinctUntilChanged()
                .collect { snapshot ->
                    applyPreferences(snapshot)
                }
        }
    }

    private fun applyPreferences(prefs: PlaybackPreferencesSnapshot) {
        dynamicTimeoutMs = (prefs.connectionTimeout.coerceIn(5, 60) * 1_000)
        val currentPlayer = player ?: return

        val builder = currentPlayer.trackSelectionParameters.buildUpon()
        when (prefs.defaultQuality.lowercase()) {
            "1080p", "fhd" -> builder.setMaxVideoSize(1920, 1080)
            "720p", "hd" -> builder.setMaxVideoSize(1280, 720)
            "480p", "sd" -> builder.setMaxVideoSize(854, 480)
            "data saver", "360p" -> builder.setMaxVideoSize(640, 360)
            else -> builder.clearVideoSizeConstraints()
        }

        builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !prefs.subtitlesEnabled)
        if (prefs.subtitlesEnabled && prefs.preferredSubtitleLanguage.isNotBlank()) {
            builder.setPreferredTextLanguage(prefs.preferredSubtitleLanguage)
        } else {
            builder.setPreferredTextLanguages()
        }

        val updated = builder.build()
        if (currentPlayer.trackSelectionParameters != updated) {
            currentPlayer.trackSelectionParameters = updated
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? =
        mediaSession

    override fun onTaskRemoved(rootIntent: Intent?) {
        val activePlayer = player
        if (activePlayer == null || !activePlayer.playWhenReady || activePlayer.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        serviceScope.cancel()
        mediaSession?.let { session ->
            session.player.release()
            session.release()
            mediaSession = null
        }
        player = null
        streamHeadersByUri.clear()
        streamHeadersByHost.clear()
        redirectedHostHeaders.clear()
        super.onDestroy()
    }

    companion object {
        private const val TS_EXTRACTOR_FLAGS =
            DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or
                DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS

        @OptIn(UnstableApi::class)
        @VisibleForTesting
        internal fun buildRenderersFactory(context: Context): DefaultRenderersFactory =
            DefaultRenderersFactory(context)
                .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
                .setEnableDecoderFallback(true)

        @OptIn(UnstableApi::class)
        @VisibleForTesting
        internal fun buildTrackSelector(context: Context): DefaultTrackSelector =
            DefaultTrackSelector(context).apply {
                parameters = buildUponParameters()
                    .setAllowVideoMixedMimeTypeAdaptiveness(true)
                    .setAllowVideoNonSeamlessAdaptiveness(true)
                    .setAllowInvalidateSelectionsOnRendererCapabilitiesChange(true)
                    .build()
            }

        @OptIn(UnstableApi::class)
        @VisibleForTesting
        internal fun buildPlaybackMediaSourceFactory(
            context: Context,
            dataSourceFactory: DataSource.Factory,
        ): MediaSource.Factory {
            val extractorsFactory = DefaultExtractorsFactory()
                .setConstantBitrateSeekingEnabled(true)
                .setTsExtractorFlags(TS_EXTRACTOR_FLAGS)
                .setAdtsExtractorFlags(AdtsExtractor.FLAG_ENABLE_CONSTANT_BITRATE_SEEKING)
                .setMp3ExtractorFlags(Mp3Extractor.FLAG_ENABLE_CONSTANT_BITRATE_SEEKING)

            val loadErrorPolicy = DefaultLoadErrorHandlingPolicy(4)
            val defaultFactory = DefaultMediaSourceFactory(context, extractorsFactory)
                .setDataSourceFactory(dataSourceFactory)
                .setLoadErrorHandlingPolicy(loadErrorPolicy)

            val hlsExtractorFactory = DefaultHlsExtractorFactory(
                TS_EXTRACTOR_FLAGS,
                /* exposeCea608WhenMissingDeclarations = */ true,
            )
            val hlsFactory = HlsMediaSource.Factory(dataSourceFactory)
                .setExtractorFactory(hlsExtractorFactory)
                .setLoadErrorHandlingPolicy(loadErrorPolicy)

            return object : MediaSource.Factory {
                override fun setDrmSessionManagerProvider(
                    drmSessionManagerProvider: DrmSessionManagerProvider,
                ): MediaSource.Factory {
                    defaultFactory.setDrmSessionManagerProvider(drmSessionManagerProvider)
                    hlsFactory.setDrmSessionManagerProvider(drmSessionManagerProvider)
                    return this
                }

                override fun setLoadErrorHandlingPolicy(
                    loadErrorHandlingPolicy: LoadErrorHandlingPolicy,
                ): MediaSource.Factory {
                    defaultFactory.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
                    hlsFactory.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
                    return this
                }

                override fun getSupportedTypes(): IntArray = defaultFactory.supportedTypes

                override fun createMediaSource(mediaItem: MediaItem): MediaSource {
                    val localConfig = mediaItem.localConfiguration
                    val isHls = localConfig != null &&
                        Util.inferContentTypeForUriAndMimeType(
                            localConfig.uri,
                            localConfig.mimeType,
                        ) == C.CONTENT_TYPE_HLS
                    return if (isHls) {
                        hlsFactory.createMediaSource(mediaItem)
                    } else {
                        defaultFactory.createMediaSource(mediaItem)
                    }
                }
            }
        }
    }
}
