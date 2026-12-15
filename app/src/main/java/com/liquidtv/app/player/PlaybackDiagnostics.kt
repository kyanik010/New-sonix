package com.liquidtv.app.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import com.liquidtv.app.data.security.LogSanitizer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

enum class PlaybackFailureCategory {
    HTTP_401_UNAUTHORIZED,
    HTTP_403_FORBIDDEN,
    HTTP_404_NOT_FOUND,
    HTTP_410_GONE,
    HTTP_429_RATE_LIMITED,
    HTTP_451_UNAVAILABLE_LEGAL,
    HTTP_4XX_FORMAT_OR_HEADERS,
    HTTP_5XX_SERVER,
    TIMEOUT,
    DNS_FAILURE,
    SSL_HANDSHAKE,
    CONNECTION_FAILED,
    INVALID_MANIFEST_OR_CONTAINER,
    DECODER_UNSUPPORTED,
    DECODER_INIT_OR_RENDER_FAILED,
    DRM_ERROR,
    BEHIND_LIVE_WINDOW,
    VIDEO_TRACK_MISSING_OR_UNSELECTED,
    UNKNOWN,
}

data class PlaybackFailureClassification(
    val category: PlaybackFailureCategory,
    val httpStatusCode: Int? = null,
    val retryAfterMs: Long? = null,
    val media3ErrorCode: Int = 0,
    val media3ErrorName: String = "",
    val isPermanent: Boolean = false,
    val canRetrySameUrl: Boolean = false,
    val shouldTryAlternateCandidate: Boolean = false,
    val allowUserAgentFallback: Boolean = false,
    val sameHostAlternatesViable: Boolean = true,
)

enum class VideoPlaybackState {
    IDLE,
    BUFFERING,
    NO_VALID_MANIFEST,
    NO_VIDEO_TRACKS,
    UNSUPPORTED_VIDEO_TRACK,
    UNSELECTED_VIDEO_TRACK,
    SELECTED_AWAITING_FIRST_FRAME,
    RENDERING_FIRST_FRAME,
    DECODER_ERROR,
    NETWORK_ERROR,
}

enum class CandidateKind {
    PRIMARY_STORED,
    AUTO_SNIFF_SAME_URL,
    XTREAM_ALTERNATE_EXTENSION,
    XTREAM_EXTENSIONLESS,
    DIRECT_SOURCE,
    USER_AGENT_FALLBACK,
    SUFFIX_SWAP,
    AUDIO_CAPABLE_RESTORE,
}

data class PlaybackSessionMetrics(
    val sessionId: Long,
    val channelId: String,
    val mediaType: String,
    val sessionStartedElapsedMs: Long,
    val requestId: Long = 0L,
    val playbackRequestTimeMs: Long? = sessionStartedElapsedMs,
    val urlResolutionDurationMs: Long? = null,
    val mediaItemCreationDurationMs: Long? = null,
    val playerPrepareDurationMs: Long? = null,
    val requestStartMs: Long? = null,
    val dnsStartMs: Long? = null,
    val dnsDurationMs: Long? = null,
    val connectStartMs: Long? = null,
    val connectDurationMs: Long? = null,
    val responseHeadersMs: Long? = null,
    val firstResponseDurationMs: Long? = null,
    val manifestLoadedMs: Long? = null,
    val manifestLoadDurationMs: Long? = null,
    val firstSegmentMs: Long? = null,
    val firstSegmentDurationMs: Long? = null,
    val decoderInitDurationMs: Long? = null,
    val stateReadyMs: Long? = null,
    val firstFrameMs: Long? = null,
    val timeToStateReadyMs: Long? = null,
    val timeToFirstFrameMs: Long? = null,
    val totalStartupTimeMs: Long? = null,
    val candidateIndex: Int = 0,
    val candidateTotal: Int = 1,
    val candidateKind: CandidateKind = CandidateKind.PRIMARY_STORED,
    val candidateAddedReason: String = "stored_primary",
    val selectedMimeType: String? = null,
    val mediaSourceType: String? = null,
    val httpStatusCode: Int? = null,
    val retryAfterMs: Long? = null,
    val media3ErrorCode: String? = null,
    val failureCategory: PlaybackFailureCategory? = null,
    val transitionReason: String? = null,
    val attemptStartedElapsedMs: Long? = null,
    val attemptDurationMs: Long? = null,
    val fallbackAttemptCount: Int = 0,
    val retryCount: Int = 0,
    val videoState: VideoPlaybackState = VideoPlaybackState.IDLE,
    val finalOutcomeReason: String? = null,
    val finalFailureReason: String? = null,
    val sanitizedTargetHost: String = "",
) {
    val retryAttemptCount: Int
        get() = retryCount

    fun toSanitizedSummary(): String = buildString {
        append("session=").append(sessionId)
        if (requestId > 0L) append(", req=").append(requestId)
        append(", channel=").append(channelId)
        append(", type=").append(mediaType)
        append(", host=").append(LogSanitizer.sanitizeUrl(sanitizedTargetHost))
        append(", cand=").append(candidateIndex + 1).append('/').append(candidateTotal.coerceAtLeast(1))
        append('(').append(candidateKind.name).append(':').append(candidateAddedReason).append(')')
        append(", mime=").append(selectedMimeType ?: "auto-sniff")
        append(", source=").append(mediaSourceType ?: "unknown")
        append(", videoState=").append(videoState.name)
        append(", fallbacks=").append(fallbackAttemptCount)
        append(", retries=").append(retryCount)
        if (httpStatusCode != null) append(", http=").append(httpStatusCode)
        if (retryAfterMs != null) append(", retryAfterMs=").append(retryAfterMs)
        if (!media3ErrorCode.isNullOrBlank()) append(", media3=").append(media3ErrorCode)
        if (failureCategory != null) append(", failure=").append(failureCategory.name)
        if (urlResolutionDurationMs != null) append(", urlResMs=").append(urlResolutionDurationMs)
        if (mediaItemCreationDurationMs != null) append(", mediaItemMs=").append(mediaItemCreationDurationMs)
        if (playerPrepareDurationMs != null) append(", prepareMs=").append(playerPrepareDurationMs)
        if (dnsDurationMs != null) append(", dnsMs=").append(dnsDurationMs)
        if (connectDurationMs != null) append(", connectMs=").append(connectDurationMs)
        val effectiveTtfb = firstResponseDurationMs
            ?: if (responseHeadersMs != null && requestStartMs != null) {
                (responseHeadersMs - requestStartMs).coerceAtLeast(0L)
            } else null
        if (effectiveTtfb != null) append(", ttfbMs=").append(effectiveTtfb)
        val effectiveManifestMs = manifestLoadDurationMs
            ?: if (manifestLoadedMs != null && requestStartMs != null) {
                (manifestLoadedMs - requestStartMs).coerceAtLeast(0L)
            } else null
        if (effectiveManifestMs != null) append(", manifestMs=").append(effectiveManifestMs)
        val effectiveSegmentMs = firstSegmentDurationMs
            ?: if (firstSegmentMs != null && requestStartMs != null) {
                (firstSegmentMs - requestStartMs).coerceAtLeast(0L)
            } else null
        if (effectiveSegmentMs != null) append(", firstSegMs=").append(effectiveSegmentMs)
        if (decoderInitDurationMs != null) append(", decoderInitMs=").append(decoderInitDurationMs)
        if (timeToStateReadyMs != null) append(", readyMs=").append(timeToStateReadyMs)
        if (timeToFirstFrameMs != null) append(", firstFrameMs=").append(timeToFirstFrameMs)
        if (totalStartupTimeMs != null) append(", totalStartupMs=").append(totalStartupTimeMs)
        if (attemptDurationMs != null) append(", attemptMs=").append(attemptDurationMs)
        if (!transitionReason.isNullOrBlank()) append(", transition=").append(transitionReason)
        if (!finalOutcomeReason.isNullOrBlank()) {
            append(", outcome=").append(LogSanitizer.sanitizeMessage(finalOutcomeReason))
        }
        if (!finalFailureReason.isNullOrBlank()) {
            append(", failureReason=").append(LogSanitizer.sanitizeMessage(finalFailureReason))
        }
    }
}

data class TransportTimingSnapshot(
    val sanitizedUrl: String,
    val requestId: Long = 0L,
    val requestStartMs: Long? = null,
    val dnsStartMs: Long? = null,
    val dnsDurationMs: Long? = null,
    val connectStartMs: Long? = null,
    val connectDurationMs: Long? = null,
    val responseHeadersMs: Long? = null,
    val firstResponseDurationMs: Long? = null,
    val manifestLoadedMs: Long? = null,
    val manifestLoadDurationMs: Long? = null,
    val firstSegmentMs: Long? = null,
    val firstSegmentDurationMs: Long? = null,
    val decoderInitDurationMs: Long? = null,
    val httpStatusCode: Int? = null,
)

/**
 * Thread-safe zero-secret bridge connecting service OkHttp/ExoPlayer load timings to active ViewModel sessions.
 */
object PlaybackTelemetryBus {
    private val activeRequestKey = AtomicLong(0L)
    private val syntheticKeyGen = AtomicLong(1_000_000L)
    private val timingsByKey = ConcurrentHashMap<Long, TransportTimingSnapshot>()
    private val requestKeyBySanitizedHostPath = ConcurrentHashMap<String, Long>()
    @Volatile
    private var latestSnapshot: TransportTimingSnapshot? = null
    private val listeners = ConcurrentHashMap.newKeySet<(TransportTimingSnapshot) -> Unit>()

    fun beginMediaLoad(rawUrl: String): Long = beginMediaLoad(rawUrl, 0L)

    fun beginMediaLoad(rawUrl: String, requestId: Long): Long {
        val id = if (requestId > 0L) requestId else syntheticKeyGen.incrementAndGet()
        activeRequestKey.set(id)
        if (timingsByKey.size > 48) {
            timingsByKey.clear()
        }
        if (requestKeyBySanitizedHostPath.size > 48) {
            requestKeyBySanitizedHostPath.clear()
        }
        val sanitized = LogSanitizer.sanitizeUrl(rawUrl)
        val urlKey = sanitizedHostPath(rawUrl)
        if (urlKey.isNotEmpty()) {
            requestKeyBySanitizedHostPath[urlKey] = id
        }
        val initial = TransportTimingSnapshot(
            sanitizedUrl = sanitized,
            requestId = id,
        )
        timingsByKey[id] = initial
        latestSnapshot = initial
        notifyListeners(initial)
        return id
    }

    fun resolveRequestKeyForUrl(rawUrl: String): Long {
        val urlKey = sanitizedHostPath(rawUrl)
        if (urlKey.isNotEmpty()) {
            requestKeyBySanitizedHostPath[urlKey]?.let { return it }
        }
        val hostOnly = urlKey.substringBefore('/')
        if (hostOnly.isNotEmpty()) {
            val hostMatch = requestKeyBySanitizedHostPath.entries
                .firstOrNull { it.key.substringBefore('/') == hostOnly }
                ?.value
            if (hostMatch != null) return hostMatch
        }
        return activeRequestKey.get()
    }

    fun recordDnsStart(nowMs: Long, rawUrl: String, requestId: Long = 0L) {
        updateForRequest(requestId, rawUrl) { current ->
            current.copy(
                requestStartMs = current.requestStartMs ?: nowMs,
                dnsStartMs = current.dnsStartMs ?: nowMs,
            )
        }
    }

    fun recordDnsEnd(nowMs: Long, rawUrl: String, requestId: Long = 0L) {
        updateForRequest(requestId, rawUrl) { current ->
            val duration = current.dnsStartMs?.let { (nowMs - it).coerceAtLeast(0L) }
            current.copy(dnsDurationMs = current.dnsDurationMs ?: duration)
        }
    }

    fun recordConnectStart(nowMs: Long, rawUrl: String, requestId: Long = 0L) {
        updateForRequest(requestId, rawUrl) { current ->
            current.copy(
                requestStartMs = current.requestStartMs ?: nowMs,
                connectStartMs = current.connectStartMs ?: nowMs,
            )
        }
    }

    fun recordConnectEnd(nowMs: Long, rawUrl: String, requestId: Long = 0L) {
        updateForRequest(requestId, rawUrl) { current ->
            val duration = current.connectStartMs?.let { (nowMs - it).coerceAtLeast(0L) }
            current.copy(connectDurationMs = current.connectDurationMs ?: duration)
        }
    }

    fun recordResponseHeaders(nowMs: Long, rawUrl: String, httpCode: Int?, requestId: Long = 0L) {
        updateForRequest(requestId, rawUrl) { current ->
            val reqStart = current.requestStartMs ?: nowMs
            val ttfb = (nowMs - reqStart).coerceAtLeast(0L)
            current.copy(
                requestStartMs = reqStart,
                responseHeadersMs = current.responseHeadersMs ?: nowMs,
                firstResponseDurationMs = current.firstResponseDurationMs ?: ttfb,
                httpStatusCode = httpCode ?: current.httpStatusCode,
            )
        }
    }

    @OptIn(UnstableApi::class)
    fun recordLoadCompleted(
        dataType: Int,
        nowMs: Long,
        rawUrl: String,
        loadDurationMs: Long = -1L,
        requestId: Long = 0L,
    ) {
        updateForRequest(requestId, rawUrl) { current ->
            when (dataType) {
                C.DATA_TYPE_MANIFEST -> {
                    val computedDuration = loadDurationMs.takeIf { it >= 0L }
                        ?: current.requestStartMs?.let { (nowMs - it).coerceAtLeast(0L) }
                    current.copy(
                        manifestLoadedMs = current.manifestLoadedMs ?: nowMs,
                        manifestLoadDurationMs = current.manifestLoadDurationMs ?: computedDuration,
                    )
                }
                C.DATA_TYPE_MEDIA -> {
                    val computedDuration = loadDurationMs.takeIf { it >= 0L }
                        ?: current.requestStartMs?.let { (nowMs - it).coerceAtLeast(0L) }
                    current.copy(
                        firstSegmentMs = current.firstSegmentMs ?: nowMs,
                        firstSegmentDurationMs = current.firstSegmentDurationMs ?: computedDuration,
                    )
                }
                else -> current
            }
        }
    }

    fun recordDecoderInitialized(
        initializationDurationMs: Long,
        rawUrl: String = "",
        requestId: Long = 0L,
    ) {
        if (initializationDurationMs < 0L) return
        updateForRequest(requestId, rawUrl) { current ->
            current.copy(
                decoderInitDurationMs = current.decoderInitDurationMs ?: initializationDurationMs,
            )
        }
    }

    fun peekLatest(): TransportTimingSnapshot? = latestSnapshot

    fun peekForRequest(requestId: Long): TransportTimingSnapshot? = timingsByKey[requestId]

    fun registerListener(listener: (TransportTimingSnapshot) -> Unit): () -> Unit {
        listeners += listener
        return { listeners -= listener }
    }

    fun resetForTesting() {
        activeRequestKey.set(0L)
        timingsByKey.clear()
        requestKeyBySanitizedHostPath.clear()
        latestSnapshot = null
    }

    private fun sanitizedHostPath(rawUrl: String): String {
        if (rawUrl.isBlank()) return ""
        return runCatching {
            val uri = java.net.URI(rawUrl.trim())
            val host = uri.host?.lowercase()?.takeIf { it.isNotEmpty() } ?: return@runCatching ""
            val port = if (uri.port > 0) ":${uri.port}" else ""
            val path = uri.path.orEmpty()
            "$host$port$path"
        }.getOrDefault("")
    }

    private fun updateForRequest(
        requestId: Long,
        rawUrl: String,
        transform: (TransportTimingSnapshot) -> TransportTimingSnapshot,
    ) {
        val targetKey = when {
            requestId > 0L -> requestId
            rawUrl.isNotBlank() -> resolveRequestKeyForUrl(rawUrl)
            else -> activeRequestKey.get()
        }
        val currentActive = activeRequestKey.get()
        val updated = timingsByKey.compute(targetKey) { _, existing ->
            val base = existing ?: TransportTimingSnapshot(
                sanitizedUrl = if (rawUrl.isNotBlank()) LogSanitizer.sanitizeUrl(rawUrl) else "",
                requestId = targetKey,
            )
            transform(base)
        } ?: return

        if (targetKey == currentActive || currentActive == 0L) {
            latestSnapshot = updated
        }
        notifyListeners(updated)
    }

    private fun notifyListeners(snapshot: TransportTimingSnapshot) {
        for (listener in listeners) {
            runCatching { listener(snapshot) }
        }
    }
}
