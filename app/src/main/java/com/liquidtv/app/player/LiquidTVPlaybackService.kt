package com.liquidtv.app.player

import android.app.ActivityManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Process
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.annotation.VisibleForTesting
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.ParserException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.UnrecognizedInputFormatException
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
import com.liquidtv.app.data.audio.AudioHttpHeaderPolicy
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
import androidx.media3.common.Timeline
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.logging.HttpLoggingInterceptor
import java.io.FileNotFoundException
import java.io.IOException
import java.net.ConnectException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ProtocolException
import java.net.Proxy
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.net.ssl.SSLException

/**
 * Single ExoPlayer + MediaSession owner for LIQUID TV.
 * Handles dynamic connection/read timeouts, scoped per-channel HTTP headers preserved safely
 * across trusted redirects/HLS segments without cross-channel leakage, fast-fail IPTV Media3
 * load error handling, TS/ADTS extractor tolerances, decoder fallback, and TV-tuned buffering.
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

    private val scopedCookieJar = AudioHttpHeaderPolicy.ScopedAudioCookieJar()
    private val headerRegistry = PlaybackHeaderRegistry(scopedCookieJar)

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        initializePlayerAndSession()
        observePreferences()
    }

    @OptIn(UnstableApi::class)
    private fun initializePlayerAndSession() {
        val playerClient = buildPlaybackOkHttpClient(
            baseClient = okHttpClient,
            headerRegistry = headerRegistry,
            scopedCookieJar = scopedCookieJar,
            timeoutProviderMs = { dynamicTimeoutMs },
            allowLoopbackForTesting = false,
        )

        val okHttpDataSourceFactory = OkHttpDataSource.Factory(playerClient)
            .setUserAgent(NetworkModule.DEFAULT_MEDIA_USER_AGENT)

        val resolvingDataSourceFactory = ResolvingDataSource.Factory(okHttpDataSourceFactory) { dataSpec ->
            val headers = headerRegistry.resolveHeadersForRequest(
                uri = dataSpec.uri,
                existingRequestHeaders = dataSpec.httpRequestHeaders,
            )
            if (headers.isEmpty()) dataSpec else dataSpec.withAdditionalHeaders(headers)
        }

        val mediaSourceFactory = buildPlaybackMediaSourceFactory(this, resolvingDataSourceFactory)

        val isLowRam = (getSystemService(ACTIVITY_SERVICE) as? ActivityManager)?.isLowRamDevice == true
        val loadControl = buildLoadControl(isLowRam)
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
                addAnalyticsListener(
                    object : AnalyticsListener {
                        private val tempWindow = Timeline.Window()

                        private fun resolveRequestId(eventTime: AnalyticsListener.EventTime): Long =
                            runCatching {
                                if (eventTime.windowIndex in 0 until eventTime.timeline.windowCount) {
                                    eventTime.timeline.getWindow(eventTime.windowIndex, tempWindow)
                                    PlayerMediaHelper.extractRequestId(tempWindow.mediaItem)
                                } else {
                                    0L
                                }
                            }.getOrDefault(0L)

                        override fun onLoadCompleted(
                            eventTime: AnalyticsListener.EventTime,
                            loadEventInfo: LoadEventInfo,
                            mediaLoadData: MediaLoadData,
                        ) {
                            PlaybackTelemetryBus.recordLoadCompleted(
                                dataType = mediaLoadData.dataType,
                                nowMs = SystemClock.elapsedRealtime(),
                                rawUrl = loadEventInfo.uri.toString(),
                                loadDurationMs = loadEventInfo.loadDurationMs,
                                requestId = resolveRequestId(eventTime),
                            )
                        }

                        override fun onVideoDecoderInitialized(
                            eventTime: AnalyticsListener.EventTime,
                            decoderName: String,
                            initializedTimestampMs: Long,
                            initializationDurationMs: Long,
                        ) {
                            PlaybackTelemetryBus.recordDecoderInitialized(
                                initializationDurationMs = initializationDurationMs,
                                requestId = resolveRequestId(eventTime),
                            )
                        }

                        override fun onAudioDecoderInitialized(
                            eventTime: AnalyticsListener.EventTime,
                            decoderName: String,
                            initializedTimestampMs: Long,
                            initializationDurationMs: Long,
                        ) {
                            PlaybackTelemetryBus.recordDecoderInitialized(
                                initializationDurationMs = initializationDurationMs,
                                requestId = resolveRequestId(eventTime),
                            )
                        }
                    },
                )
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
                if (!isTrustedMediaMutationCaller(controller.packageName, controller.uid)) {
                    return Futures.immediateFailedFuture(
                        SecurityException("Untrusted caller cannot add media items"),
                    )
                }
                headerRegistry.registerMediaItems(mediaItems, clearPrevious = false)
                return Futures.immediateFuture(mediaItems)
            }

            override fun onSetMediaItems(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo,
                mediaItems: MutableList<MediaItem>,
                startIndex: Int,
                startPositionMs: Long,
            ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
                if (!isTrustedMediaMutationCaller(controller.packageName, controller.uid)) {
                    return Futures.immediateFailedFuture(
                        SecurityException("Untrusted caller cannot replace media items"),
                    )
                }
                headerRegistry.registerMediaItems(mediaItems, clearPrevious = true)
                return super.onSetMediaItems(mediaSession, controller, mediaItems, startIndex, startPositionMs)
            }
        }

        mediaSession = MediaSession.Builder(this, exoPlayer)
            .setSessionActivity(pendingIntent)
            .setCallback(callback)
            .build()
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

    internal fun isTrustedMediaMutationCaller(
        callerPackageName: String,
        callerUid: Int,
    ): Boolean = isTrustedCaller(
        appPackageName = packageName,
        myUid = Process.myUid(),
        callerPackageName = callerPackageName,
        callerUid = callerUid,
    )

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
        headerRegistry.clear()
        super.onDestroy()
    }

    /**
     * Scopes HTTP headers & cookies strictly to the active playback session so switching channels
     * or loading external subtitles/CDNs never leaks Authorization/Cookie or stale headers.
     */
    internal class PlaybackHeaderRegistry(
        private val scopedCookieJar: AudioHttpHeaderPolicy.ScopedAudioCookieJar? = null,
    ) {
        private val streamHeadersByUri = ConcurrentHashMap<String, Map<String, String>>()
        private val streamHeadersByOriginHost = ConcurrentHashMap<String, Pair<String, Map<String, String>>>()
        private val redirectedHostHeaders = ConcurrentHashMap<String, Map<String, String>>()

        fun clear() {
            streamHeadersByUri.clear()
            streamHeadersByOriginHost.clear()
            redirectedHostHeaders.clear()
            scopedCookieJar?.clear()
        }

        fun registerMediaItems(
            mediaItems: List<MediaItem>,
            clearPrevious: Boolean,
        ) {
            if (clearPrevious) {
                clear()
            }
            for (item in mediaItems) {
                val rawHeaders = PlayerMediaHelper.extractHeaders(item)
                val normalized = AudioHttpHeaderPolicy.normalizeHeaders(rawHeaders)
                val uri = item.localConfiguration?.uri ?: item.requestMetadata.mediaUri ?: continue
                val uriString = uri.toString()
                val host = uri.host?.lowercase(Locale.ROOT)
                if (normalized.isNotEmpty()) {
                    streamHeadersByUri[uriString] = normalized
                    if (host != null) {
                        streamHeadersByOriginHost[host] = uriString to normalized
                    }
                } else {
                    streamHeadersByUri.remove(uriString)
                    if (host != null) {
                        streamHeadersByOriginHost.remove(host)
                    }
                }
            }
        }

        fun buildRequestHeaderContext(requestUrl: String): AudioHttpHeaderPolicy.RequestHeaderContext? {
            val uri = runCatching { Uri.parse(requestUrl) }.getOrNull() ?: return null
            val host = uri.host?.lowercase(Locale.ROOT)
            val exactHeaders = streamHeadersByUri[requestUrl]
            if (exactHeaders != null) {
                return AudioHttpHeaderPolicy.RequestHeaderContext(
                    originUrl = requestUrl,
                    baseHeaders = exactHeaders,
                )
            }
            if (host != null) {
                val originEntry = streamHeadersByOriginHost[host]
                if (originEntry != null) {
                    val (originUrl, headers) = originEntry
                    val filtered = AudioHttpHeaderPolicy.filterHeadersForTargetUrl(
                        headers = headers,
                        originUrl = originUrl,
                        targetUrl = requestUrl,
                    )
                    return AudioHttpHeaderPolicy.RequestHeaderContext(
                        originUrl = originUrl,
                        baseHeaders = filtered,
                    )
                }
                val trustedOriginMatch = streamHeadersByOriginHost.values.firstOrNull { (originUrl, _) ->
                    AudioHttpHeaderPolicy.isSameTrustedOrigin(originUrl, requestUrl)
                }
                if (trustedOriginMatch != null) {
                    return AudioHttpHeaderPolicy.RequestHeaderContext(
                        originUrl = trustedOriginMatch.first,
                        baseHeaders = trustedOriginMatch.second,
                    )
                }
                val redirected = redirectedHostHeaders[host]
                if (redirected != null) {
                    return AudioHttpHeaderPolicy.RequestHeaderContext(
                        originUrl = requestUrl,
                        baseHeaders = redirected,
                    )
                }
            }
            return null
        }

        fun recordRedirectTarget(originUrl: String, targetUrl: String) {
            val targetHost = runCatching { Uri.parse(targetUrl).host?.lowercase(Locale.ROOT) }.getOrNull()
                ?: return
            val originHost = runCatching { Uri.parse(originUrl).host?.lowercase(Locale.ROOT) }.getOrNull()
            val baseHeaders = streamHeadersByUri[originUrl]
                ?: originHost?.let { streamHeadersByOriginHost[it]?.second }
                ?: return
            val filtered = AudioHttpHeaderPolicy.filterHeadersForTargetUrl(
                headers = baseHeaders,
                originUrl = originUrl,
                targetUrl = targetUrl,
            )
            if (filtered.isNotEmpty()) {
                redirectedHostHeaders[targetHost] = filtered
            } else {
                redirectedHostHeaders.remove(targetHost)
            }
        }

        fun resolveHeadersForRequest(
            uri: Uri,
            existingRequestHeaders: Map<String, String>,
        ): Map<String, String> {
            val context = buildRequestHeaderContext(uri.toString()) ?: return emptyMap()
            val candidateHeaders = context.baseHeaders
            if (candidateHeaders.isEmpty()) return emptyMap()

            val merged = LinkedHashMap<String, String>(candidateHeaders.size)
            val existingKeysLower = existingRequestHeaders.keys.map { it.lowercase(Locale.ROOT) }.toSet()
            for ((k, v) in candidateHeaders) {
                val lower = k.lowercase(Locale.ROOT)
                if (lower != "host" && (lower == "user-agent" || lower !in existingKeysLower)) {
                    merged[k] = v
                }
            }
            return merged
        }
    }

    /**
     * Tuned LoadErrorHandlingPolicy that separates quick in-player transient recovery from
     * permanent HTTP/container/auth rejections, and respects HTTP 429 Retry-After headers.
     */
    @OptIn(UnstableApi::class)
    internal class IptvLoadErrorHandlingPolicy(
        private val minLoadableRetryCount: Int = DEFAULT_MIN_LOADABLE_RETRY_COUNT,
    ) : DefaultLoadErrorHandlingPolicy(minLoadableRetryCount) {

        override fun getMinimumLoadableRetryCount(dataType: Int): Int =
            if (dataType == C.DATA_TYPE_MANIFEST) 1 else minLoadableRetryCount

        override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
            val exception = loadErrorInfo.exception
            val errorCount = loadErrorInfo.errorCount
            val dataType = loadErrorInfo.mediaLoadData.dataType

            val httpErr = PlayerMediaHelper.findCause<HttpDataSource.InvalidResponseCodeException>(exception)
            if (httpErr != null) {
                return when (httpErr.responseCode) {
                    // Fail fast on auth, forbidden, missing, format/header rejection so PlayerViewModel acts immediately
                    400, 401, 403, 404, 405, 406, 410, 415, 451 -> C.TIME_UNSET
                    429 -> if (errorCount <= 1) {
                        PlayerMediaHelper.parseRetryAfterMs(httpErr.headerFields) ?: 5_000L
                    } else {
                        C.TIME_UNSET
                    }
                    in 500..599 -> {
                        if (dataType == C.DATA_TYPE_MANIFEST) {
                            if (errorCount <= 1) 300L else C.TIME_UNSET
                        } else if (errorCount <= minLoadableRetryCount) {
                            (1_000L * errorCount).coerceAtMost(2_500L)
                        } else {
                            C.TIME_UNSET
                        }
                    }
                    in 400..499 -> C.TIME_UNSET
                    else -> if (errorCount <= minLoadableRetryCount) 1_000L else C.TIME_UNSET
                }
            }

            if (exception is ParserException ||
                exception is FileNotFoundException ||
                exception is UnrecognizedInputFormatException ||
                PlayerMediaHelper.findCause<UnrecognizedInputFormatException>(exception) != null
            ) {
                return C.TIME_UNSET
            }

            if (exception.javaClass.simpleName == "CleartextNotPermittedException" ||
                exception.cause?.javaClass?.simpleName == "CleartextNotPermittedException"
            ) {
                return C.TIME_UNSET
            }

            // Fail fast on unrecoverable socket/DNS/TLS errors instead of stalling multiple Media3 retry rounds
            if (PlayerMediaHelper.findCause<UnknownHostException>(exception) != null ||
                PlayerMediaHelper.findCause<ConnectException>(exception) != null ||
                PlayerMediaHelper.findCause<SSLException>(exception) != null ||
                PlayerMediaHelper.findCause<ProtocolException>(exception) != null
            ) {
                return C.TIME_UNSET
            }

            if (dataType == C.DATA_TYPE_MANIFEST) {
                return if (errorCount <= 1) 300L else C.TIME_UNSET
            }

            return if (errorCount <= minLoadableRetryCount) {
                (1_000L * errorCount).coerceAtMost(2_500L)
            } else {
                C.TIME_UNSET
            }
        }

        companion object {
            const val DEFAULT_MIN_LOADABLE_RETRY_COUNT = 2
        }
    }

    internal class PlaybackDns(
        private val nowMs: () -> Long = { elapsedNowMs() },
        private val lookupDelegate: (String) -> List<InetAddress> = { hostname -> Dns.SYSTEM.lookup(hostname) },
    ) : Dns {
        private data class CacheEntry(
            val addresses: List<InetAddress>,
            val expiresAtMs: Long,
        )

        private val cache = ConcurrentHashMap<String, CacheEntry>()

        override fun lookup(hostname: String): List<InetAddress> {
            val cleanHost = hostname.trim().lowercase(Locale.ROOT)
            if (cleanHost.isEmpty()) return lookupDelegate(hostname)
            val now = nowMs()
            cache[cleanHost]?.takeIf { it.expiresAtMs > now }?.let { return it.addresses }

            val raw = lookupDelegate(hostname)
            val ordered = prioritizeIpv4First(raw)
            if (ordered.isNotEmpty()) {
                if (cache.size > MAX_CACHE_ENTRIES) {
                    cache.clear()
                }
                cache[cleanHost] = CacheEntry(
                    addresses = ordered,
                    expiresAtMs = now + DNS_CACHE_TTL_MS,
                )
            }
            return ordered
        }

        fun evict(hostname: String) {
            cache.remove(hostname.trim().lowercase(Locale.ROOT))
        }

        fun clear() {
            cache.clear()
        }

        companion object {
            private const val DNS_CACHE_TTL_MS = 60_000L
            private const val MAX_CACHE_ENTRIES = 64

            internal fun prioritizeIpv4First(addresses: List<InetAddress>): List<InetAddress> {
                if (addresses.size <= 1) return addresses
                val v4 = ArrayList<InetAddress>(addresses.size)
                val others = ArrayList<InetAddress>(addresses.size)
                for (addr in addresses) {
                    if (addr is Inet4Address) v4 += addr else others += addr
                }
                if (v4.isEmpty() || others.isEmpty()) return addresses
                return ArrayList<InetAddress>(addresses.size).apply {
                    addAll(v4)
                    addAll(others)
                }
            }
        }
    }

    companion object {
        private val sharedPlaybackDispatcher: Dispatcher by lazy {
            Dispatcher().apply {
                maxRequests = 32
                maxRequestsPerHost = 12
            }
        }

        private val sharedPlaybackConnectionPool: ConnectionPool by lazy {
            ConnectionPool(8, 5, TimeUnit.MINUTES)
        }

        private val sharedPlaybackDns: PlaybackDns by lazy { PlaybackDns() }

        @VisibleForTesting
        internal fun buildPlaybackOkHttpClient(
            baseClient: OkHttpClient,
            headerRegistry: PlaybackHeaderRegistry,
            scopedCookieJar: AudioHttpHeaderPolicy.ScopedAudioCookieJar,
            timeoutProviderMs: () -> Int = { 15_000 },
            allowLoopbackForTesting: Boolean = false,
            dns: Dns = sharedPlaybackDns,
        ): OkHttpClient {
            val safeRedirectInterceptor = AudioHttpHeaderPolicy.SafeRedirectInterceptor(
                allowLoopbackForTesting = allowLoopbackForTesting || isLocalPlaybackAllowed(),
                contextProvider = { req -> headerRegistry.buildRequestHeaderContext(req.url.toString()) },
                scopedCookieJar = scopedCookieJar,
            )

            val builder = baseClient.newBuilder()
            builder.interceptors().removeAll { it is HttpLoggingInterceptor }

            return builder
                .dispatcher(sharedPlaybackDispatcher)
                .connectionPool(sharedPlaybackConnectionPool)
                .dns(dns)
                .cookieJar(scopedCookieJar)
                .followRedirects(false)
                .followSslRedirects(false)
                .addInterceptor { chain ->
                    val baseTimeout = timeoutProviderMs().coerceIn(5_000, 60_000)
                    val connectTimeoutMs = (baseTimeout / 3).coerceIn(3_500, 6_000)
                    val readTimeoutMs = (baseTimeout * 2 / 3).coerceIn(8_000, 20_000)
                    val req = chain.request()
                    val originUrl = req.url.toString()
                    val response = chain
                        .withConnectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
                        .withReadTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
                        .proceed(req)
                    val finalUrl = response.request.url.toString()
                    if (!finalUrl.equals(originUrl, ignoreCase = true)) {
                        headerRegistry.recordRedirectTarget(originUrl, finalUrl)
                    }
                    response
                }
                .addInterceptor(safeRedirectInterceptor)
                .eventListenerFactory { call ->
                    val callUrl = call.request().url.toString()
                    val callRequestId = PlaybackTelemetryBus.resolveRequestKeyForUrl(callUrl)
                    object : EventListener() {
                        override fun dnsStart(call: Call, domainName: String) {
                            PlaybackTelemetryBus.recordDnsStart(
                                nowMs = elapsedNowMs(),
                                rawUrl = call.request().url.toString(),
                                requestId = callRequestId,
                            )
                        }

                        override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) {
                            PlaybackTelemetryBus.recordDnsEnd(
                                nowMs = elapsedNowMs(),
                                rawUrl = call.request().url.toString(),
                                requestId = callRequestId,
                            )
                        }

                        override fun connectStart(
                            call: Call,
                            inetSocketAddress: InetSocketAddress,
                            proxy: Proxy,
                        ) {
                            PlaybackTelemetryBus.recordConnectStart(
                                nowMs = elapsedNowMs(),
                                rawUrl = call.request().url.toString(),
                                requestId = callRequestId,
                            )
                        }

                        override fun connectEnd(
                            call: Call,
                            inetSocketAddress: InetSocketAddress,
                            proxy: Proxy,
                            protocol: okhttp3.Protocol?,
                        ) {
                            PlaybackTelemetryBus.recordConnectEnd(
                                nowMs = elapsedNowMs(),
                                rawUrl = call.request().url.toString(),
                                requestId = callRequestId,
                            )
                        }

                        override fun connectFailed(
                            call: Call,
                            inetSocketAddress: InetSocketAddress,
                            proxy: Proxy,
                            protocol: okhttp3.Protocol?,
                            ioe: IOException,
                        ) {
                            if (dns is PlaybackDns) {
                                dns.evict(call.request().url.host)
                            }
                        }

                        override fun responseHeadersEnd(call: Call, response: Response) {
                            PlaybackTelemetryBus.recordResponseHeaders(
                                nowMs = elapsedNowMs(),
                                rawUrl = response.request.url.toString(),
                                httpCode = response.code,
                                requestId = callRequestId,
                            )
                        }
                    }
                }
                .build()
        }

        private fun isLocalPlaybackAllowed(): Boolean = true

        private fun elapsedNowMs(): Long = runCatching { SystemClock.elapsedRealtime() }.getOrElse { System.currentTimeMillis() }

        @OptIn(UnstableApi::class)
        @VisibleForTesting
        internal fun buildLoadControl(isLowRam: Boolean): DefaultLoadControl {
            val builder = DefaultLoadControl.Builder()
                .setBufferDurationsMs(
                    if (isLowRam) 6_000 else 10_000,
                    if (isLowRam) 20_000 else 35_000,
                    if (isLowRam) 450 else 500,
                    if (isLowRam) 1_500 else 2_000,
                )
            if (isLowRam) {
                builder
                    .setTargetBufferBytes(16 * 1024 * 1024)
                    .setPrioritizeTimeOverSizeThresholds(false)
            } else {
                builder.setPrioritizeTimeOverSizeThresholds(true)
            }
            return builder.build()
        }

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
            val tsExtractorFlags =
                DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or
                    DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS

            val extractorsFactory = DefaultExtractorsFactory()
                .setConstantBitrateSeekingEnabled(true)
                .setTsExtractorFlags(tsExtractorFlags)
                .setAdtsExtractorFlags(AdtsExtractor.FLAG_ENABLE_CONSTANT_BITRATE_SEEKING)
                .setMp3ExtractorFlags(Mp3Extractor.FLAG_ENABLE_CONSTANT_BITRATE_SEEKING)

            val loadErrorPolicy = IptvLoadErrorHandlingPolicy()
            val defaultFactory = DefaultMediaSourceFactory(context, extractorsFactory)
                .setDataSourceFactory(dataSourceFactory)
                .setLoadErrorHandlingPolicy(loadErrorPolicy)

            val hlsExtractorFactory = DefaultHlsExtractorFactory(
                tsExtractorFlags,
                /* exposeCea608WhenMissingDeclarations = */ true,
            )
            val hlsFactory = HlsMediaSource.Factory(dataSourceFactory)
                .setExtractorFactory(hlsExtractorFactory)
                .setAllowChunklessPreparation(true)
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

                override fun getSupportedTypes(): IntArray =
                    (defaultFactory.supportedTypes.toList() + hlsFactory.supportedTypes.toList())
                        .distinct()
                        .toIntArray()

                override fun createMediaSource(mediaItem: MediaItem): MediaSource {
                    val localConfig = mediaItem.localConfiguration
                    val contentType = PlayerMediaHelper.resolveContentType(
                        uri = localConfig?.uri,
                        explicitMimeType = localConfig?.mimeType,
                    )
                    if (localConfig?.uri != null) {
                        val requestId = PlayerMediaHelper.extractRequestId(mediaItem)
                        PlaybackTelemetryBus.beginMediaLoad(localConfig.uri.toString(), requestId)
                    }
                    return if (contentType == C.CONTENT_TYPE_HLS) {
                        hlsFactory.createMediaSource(mediaItem)
                    } else {
                        defaultFactory.createMediaSource(mediaItem)
                    }
                }
            }
        }

        internal fun isTrustedCaller(
            appPackageName: String,
            myUid: Int,
            callerPackageName: String,
            callerUid: Int,
        ): Boolean = callerUid == myUid || callerPackageName == appPackageName
    }
}
