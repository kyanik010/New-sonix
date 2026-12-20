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
    val requestStartMs: Long? = null,
    val connectStartMs: Long? = null,
    val connectDurationMs: Long? = null,
    val responseHeadersMs: Long? = null,
    val manifestLoadedMs: Long? = null,
    val firstSegmentMs: Long? = null,
    val stateReadyMs: Long? = null,
    val firstFrameMs: Long? = null,
    val timeToStateReadyMs: Long? = null,
    val timeToFirstFrameMs: Long? = null,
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
    val retryCount: Int = 0,
    val videoState: VideoPlaybackState = VideoPlaybackState.IDLE,
    val finalOutcomeReason: String? = null,
    val sanitizedTargetHost: String = "",
    val addonName: String? = null,
    val selectedSourceName: String? = null,
    val isNoFreezeSelected: Boolean? = null,
    val linkType: String? = null,
    val requiredHeaderNames: List<String> = emptyList(),
    val sentHeaderNames: List<String> = emptyList(),
    val finalOrigin: String? = null,
    val contentType: String? = null,
    val rangeSupported: Boolean? = null,
    val redirectCount: Int = 0,
    val reachedMediaData: Boolean = false,
    val reachedFirstFrame: Boolean = false,
) {
    fun toSanitizedSummary(): String = buildString {
        append("session=").append(sessionId)
        append(", channel=").append(channelId)
        append(", type=").append(mediaType)
        if (!addonName.isNullOrBlank()) append(", addon=").append(addonName)
        if (!selectedSourceName.isNullOrBlank()) append(", sourceName=").append(selectedSourceName)
        if (isNoFreezeSelected != null) append(", isNoFreeze=").append(isNoFreezeSelected)
        if (!linkType.isNullOrBlank()) append(", linkType=").append(linkType)
        append(", host=").append(LogSanitizer.sanitizeUrl(sanitizedTargetHost))
        if (!finalOrigin.isNullOrBlank()) append(", finalOrigin=").append(finalOrigin)
        if (redirectCount > 0) append(", redirects=").append(redirectCount)
        if (requiredHeaderNames.isNotEmpty()) append(", reqHeaders=[").append(requiredHeaderNames.joinToString(",")).append(']')
        if (sentHeaderNames.isNotEmpty()) append(", sentHeaders=[").append(sentHeaderNames.joinToString(",")).append(']')
        if (!contentType.isNullOrBlank()) append(", contentType=").append(contentType)
        if (rangeSupported != null) append(", rangeSupported=").append(rangeSupported)
        append(", reachedMediaData=").append(reachedMediaData)
        append(", reachedFirstFrame=").append(reachedFirstFrame)
        append(", cand=").append(candidateIndex + 1).append('/').append(candidateTotal.coerceAtLeast(1))
        append('(').append(candidateKind.name).append(':').append(candidateAddedReason).append(')')
        append(", mime=").append(selectedMimeType ?: "auto-sniff")
        append(", source=").append(mediaSourceType ?: "unknown")
        append(", videoState=").append(videoState.name)
        append(", retries=").append(retryCount)
        if (httpStatusCode != null) append(", http=").append(httpStatusCode)
        if (retryAfterMs != null) append(", retryAfterMs=").append(retryAfterMs)
        if (!media3ErrorCode.isNullOrBlank()) append(", media3=").append(media3ErrorCode)
        if (failureCategory != null) append(", failure=").append(failureCategory.name)
        if (connectDurationMs != null) append(", connectMs=").append(connectDurationMs)
        if (responseHeadersMs != null && requestStartMs != null) {
            append(", ttfbMs=").append((responseHeadersMs - requestStartMs).coerceAtLeast(0L))
        }
        if (manifestLoadedMs != null && requestStartMs != null) {
            append(", manifestMs=").append((manifestLoadedMs - requestStartMs).coerceAtLeast(0L))
        }
        if (firstSegmentMs != null && requestStartMs != null) {
            append(", firstSegMs=").append((firstSegmentMs - requestStartMs).coerceAtLeast(0L))
        }
        if (timeToStateReadyMs != null) append(", readyMs=").append(timeToStateReadyMs)
        if (timeToFirstFrameMs != null) append(", firstFrameMs=").append(timeToFirstFrameMs)
        if (attemptDurationMs != null) append(", attemptMs=").append(attemptDurationMs)
        if (!transitionReason.isNullOrBlank()) append(", transition=").append(transitionReason)
        if (!finalOutcomeReason.isNullOrBlank()) {
            append(", outcome=").append(LogSanitizer.sanitizeMessage(finalOutcomeReason))
        }
    }
}

data class TransportTimingSnapshot(
    val sanitizedUrl: String,
    val requestStartMs: Long? = null,
    val connectStartMs: Long? = null,
    val connectDurationMs: Long? = null,
    val responseHeadersMs: Long? = null,
    val manifestLoadedMs: Long? = null,
    val firstSegmentMs: Long? = null,
    val httpStatusCode: Int? = null,
    val finalOrigin: String? = null,
    val contentType: String? = null,
    val rangeSupported: Boolean? = null,
    val sentHeaderNames: List<String> = emptyList(),
    val redirectCount: Int = 0,
)

/**
 * Thread-safe zero-secret bridge connecting service OkHttp/ExoPlayer load timings to active ViewModel sessions.
 */
object PlaybackTelemetryBus {
    private val activeRequestKey = AtomicLong(0L)
    private val timingsByKey = ConcurrentHashMap<Long, TransportTimingSnapshot>()
    @Volatile
    private var latestSnapshot: TransportTimingSnapshot? = null
    private val listeners = ConcurrentHashMap.newKeySet<(TransportTimingSnapshot) -> Unit>()

    fun beginMediaLoad(rawUrl: String): Long {
        val id = activeRequestKey.incrementAndGet()
        if (timingsByKey.size > 32) {
            timingsByKey.clear()
        }
        val initial = TransportTimingSnapshot(
            sanitizedUrl = LogSanitizer.sanitizeUrl(rawUrl),
        )
        timingsByKey[id] = initial
        latestSnapshot = initial
        notifyListeners(initial)
        return id
    }

    fun recordConnectStart(nowMs: Long, rawUrl: String) {
        updateForUrl(rawUrl) { current ->
            current.copy(
                requestStartMs = current.requestStartMs ?: nowMs,
                connectStartMs = current.connectStartMs ?: nowMs,
            )
        }
    }

    fun recordConnectEnd(nowMs: Long, rawUrl: String) {
        updateForUrl(rawUrl) { current ->
            val duration = current.connectStartMs?.let { (nowMs - it).coerceAtLeast(0L) }
            current.copy(connectDurationMs = current.connectDurationMs ?: duration)
        }
    }

    fun recordResponseHeaders(nowMs: Long, rawUrl: String, httpCode: Int?) {
        updateForUrl(rawUrl) { current ->
            current.copy(
                requestStartMs = current.requestStartMs ?: nowMs,
                responseHeadersMs = current.responseHeadersMs ?: nowMs,
                httpStatusCode = httpCode ?: current.httpStatusCode,
            )
        }
    }

    fun recordTransportDiagnostics(diag: VideoHttpHeaderPolicy.VideoTransportDiagnostics) {
        updateForUrl(diag.finalUrl) { current ->
            current.copy(
                httpStatusCode = diag.httpCode,
                finalOrigin = diag.finalOrigin,
                contentType = diag.contentType ?: current.contentType,
                rangeSupported = diag.rangeSupported ?: current.rangeSupported,
                sentHeaderNames = if (diag.sentHeaderNames.isNotEmpty()) diag.sentHeaderNames else current.sentHeaderNames,
                redirectCount = maxOf(current.redirectCount, diag.redirectCount),
            )
        }
    }

    @OptIn(UnstableApi::class)
    fun recordLoadCompleted(dataType: Int, nowMs: Long, rawUrl: String) {
        updateForUrl(rawUrl) { current ->
            when (dataType) {
                C.DATA_TYPE_MANIFEST -> current.copy(manifestLoadedMs = current.manifestLoadedMs ?: nowMs)
                C.DATA_TYPE_MEDIA -> current.copy(firstSegmentMs = current.firstSegmentMs ?: nowMs)
                else -> current
            }
        }
    }

    fun peekLatest(): TransportTimingSnapshot? = latestSnapshot

    fun registerListener(listener: (TransportTimingSnapshot) -> Unit): () -> Unit {
        listeners += listener
        return { listeners -= listener }
    }

    fun resetForTesting() {
        timingsByKey.clear()
        latestSnapshot = null
    }

    private fun updateForUrl(
        rawUrl: String,
        transform: (TransportTimingSnapshot) -> TransportTimingSnapshot,
    ) {
        val currentKey = activeRequestKey.get()
        val existing = timingsByKey[currentKey] ?: TransportTimingSnapshot(
            sanitizedUrl = LogSanitizer.sanitizeUrl(rawUrl),
        )
        val updated = transform(existing)
        timingsByKey[currentKey] = updated
        latestSnapshot = updated
        notifyListeners(updated)
    }

    private fun notifyListeners(snapshot: TransportTimingSnapshot) {
        for (listener in listeners) {
            runCatching { listener(snapshot) }
        }
    }
}
