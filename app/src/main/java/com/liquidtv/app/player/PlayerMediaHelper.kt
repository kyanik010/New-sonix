package com.liquidtv.app.player

import android.net.Uri
import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.source.UnrecognizedInputFormatException
import com.liquidtv.app.domain.model.TrackInfo
import com.liquidtv.app.domain.model.UserPreferences
import java.io.EOFException
import java.net.ConnectException
import java.net.ProtocolException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.SSLException

enum class AudioFailureCategory {
    HTTP_401_403,
    HTTP_404_410,
    HTTP_429,
    HTTP_5XX,
    TIMEOUT,
    INVALID_MANIFEST,
    NO_AUDIO_TRACK,
    HEADERS_ERROR,
    DECODER_ERROR,
    NETWORK_ERROR,
    UNKNOWN,
}

data class VideoTrackSummary(
    val hasVideoTrackGroups: Boolean = false,
    val hasSupportedVideoTrack: Boolean = false,
    val hasSelectedVideoTrack: Boolean = false,
)

@OptIn(UnstableApi::class)
object PlayerMediaHelper {

    const val EXTRA_HEADERS_BUNDLE = "liquidtv.extra.headers"
    private const val MIN_RETRY_AFTER_MS = 1_000L
    private const val MAX_RETRY_AFTER_MS = 30_000L
    private const val DEFAULT_429_RETRY_AFTER_MS = 5_000L

    /**
     * Detects MIME type strictly from explicit extension metadata or the normalized URI path.
     * Query strings and URL fragments are intentionally ignored so tokens like `?ref=foo.m3u8`
     * never misroute MPEG-TS/MP4/extensionless streams to the wrong MediaSource.
     */
    fun detectMimeType(
        url: String,
        explicitExtension: String? = null,
        explicitMimeType: String? = null,
    ): String? {
        val normalizedExplicitMime = VideoHttpHeaderPolicy.normalizeMimeType(explicitMimeType)
        if (normalizedExplicitMime != null) {
            return normalizedExplicitMime
        }
        val ext = explicitExtension?.trim()?.lowercase(Locale.ROOT)?.removePrefix(".")
        val path = extractCleanPathLower(url)

        return when {
            ext == "m3u8" || ext == "m3u" || path.endsWith(".m3u8") || path.endsWith(".m3u") -> MimeTypes.APPLICATION_M3U8
            ext == "mpd" || path.endsWith(".mpd") -> MimeTypes.APPLICATION_MPD
            ext == "ism" || ext == "isml" || path.endsWith(".ism") || path.endsWith(".isml") ->
                MimeTypes.APPLICATION_SS
            ext == "ts" || ext == "mpegts" || ext == "m2ts" || ext == "mts" ||
                path.endsWith(".ts") || path.endsWith(".mpegts") || path.endsWith(".m2ts") || path.endsWith(".mts") ->
                MimeTypes.VIDEO_MP2T
            ext == "mp4" || ext == "m4v" || ext == "mov" ||
                path.endsWith(".mp4") || path.endsWith(".m4v") || path.endsWith(".mov") ->
                MimeTypes.VIDEO_MP4
            ext == "mkv" || path.endsWith(".mkv") -> MimeTypes.VIDEO_MATROSKA
            ext == "webm" || path.endsWith(".webm") -> MimeTypes.VIDEO_WEBM
            ext == "aac" || path.endsWith(".aac") -> MimeTypes.AUDIO_AAC
            ext == "mp3" || path.endsWith(".mp3") -> MimeTypes.AUDIO_MPEG
            else -> null
        }
    }

    private fun extractCleanPathLower(url: String): String {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return ""
        return try {
            val androidPath = Uri.parse(trimmed).path
            if (!androidPath.isNullOrEmpty()) {
                androidPath.lowercase(Locale.ROOT)
            } else {
                URI(trimmed).path?.lowercase(Locale.ROOT) ?: ""
            }
        } catch (_: Exception) {
            trimmed.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        }
    }

    /**
     * Resolves canonical Media3 content type (`C.CONTENT_TYPE_*`) from explicit MIME or URI path only.
     * Explicit MIME type always takes precedence over URL path guesses.
     */
    fun resolveContentType(uri: Uri?, explicitMimeType: String?): Int {
        val trimmedMime = VideoHttpHeaderPolicy.normalizeMimeType(explicitMimeType)
            ?: explicitMimeType?.trim()?.takeIf { it.isNotEmpty() }
        val effectiveMime = trimmedMime ?: uri?.toString()?.let { detectMimeType(it, null) }
        return when {
            effectiveMime.equals(MimeTypes.APPLICATION_M3U8, ignoreCase = true) -> C.CONTENT_TYPE_HLS
            effectiveMime.equals(MimeTypes.APPLICATION_MPD, ignoreCase = true) -> C.CONTENT_TYPE_DASH
            effectiveMime.equals(MimeTypes.APPLICATION_SS, ignoreCase = true) -> C.CONTENT_TYPE_SS
            else -> C.CONTENT_TYPE_OTHER
        }
    }

    fun mediaSourceTypeLabel(contentType: Int): String = when (contentType) {
        C.CONTENT_TYPE_HLS -> "HlsMediaSource"
        C.CONTENT_TYPE_DASH -> "DashMediaSource"
        C.CONTENT_TYPE_SS -> "SsMediaSource"
        else -> "ProgressiveMediaSource"
    }

    fun detectSubtitleMimeType(url: String): String {
        val clean = extractCleanPathLower(url)
        return when {
            clean.endsWith(".vtt") -> MimeTypes.TEXT_VTT
            clean.endsWith(".ass") || clean.endsWith(".ssa") -> MimeTypes.TEXT_SSA
            else -> MimeTypes.APPLICATION_SUBRIP
        }
    }

    fun buildMediaItem(
        mediaId: String,
        title: String,
        streamUrl: String,
        logoUrl: String? = null,
        explicitExtension: String? = null,
        headers: Map<String, String> = emptyMap(),
        externalSubtitleUrl: String? = null,
        externalSubtitleLang: String = "und",
        forceAutoSniff: Boolean = false,
        explicitMimeType: String? = null,
        isLive: Boolean = false,
    ): MediaItem {
        val mimeType = if (forceAutoSniff) null else detectMimeType(streamUrl, explicitExtension, explicitMimeType)
        val headersBundle = Bundle().apply {
            headers.forEach { (k, v) -> putString(k, v) }
        }
        val extras = Bundle().apply {
            if (headers.isNotEmpty()) {
                putBundle(EXTRA_HEADERS_BUNDLE, headersBundle)
            }
        }

        val metadata = MediaMetadata.Builder()
            .setTitle(title)
            .apply {
                logoUrl?.takeIf { it.isNotBlank() }?.let {
                    runCatching { Uri.parse(it) }.getOrNull()?.let(::setArtworkUri)
                }
            }
            .build()

        val requestMetadata = MediaItem.RequestMetadata.Builder()
            .setMediaUri(Uri.parse(streamUrl))
            .setExtras(extras)
            .build()

        val builder = MediaItem.Builder()
            .setMediaId(mediaId)
            .setUri(streamUrl)
            .setMediaMetadata(metadata)
            .setRequestMetadata(requestMetadata)

        mimeType?.let { builder.setMimeType(it) }
        if (isLive && mimeType in setOf(MimeTypes.APPLICATION_M3U8, MimeTypes.APPLICATION_MPD, MimeTypes.APPLICATION_SS)) {
            builder.setLiveConfiguration(MediaItem.LiveConfiguration.Builder().build())
        }

        if (!externalSubtitleUrl.isNullOrBlank()) {
            val subtitleConfig = MediaItem.SubtitleConfiguration.Builder(Uri.parse(externalSubtitleUrl))
                .setMimeType(detectSubtitleMimeType(externalSubtitleUrl))
                .setLanguage(externalSubtitleLang)
                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                .setLabel("ترجمة خارجية")
                .build()
            builder.setSubtitleConfigurations(listOf(subtitleConfig))
        }

        return builder.build()
    }

    fun extractHeaders(item: MediaItem): Map<String, String> {
        val extras = item.requestMetadata.extras ?: return emptyMap()
        val bundle = extras.getBundle(EXTRA_HEADERS_BUNDLE) ?: return emptyMap()
        val map = linkedMapOf<String, String>()
        for (key in bundle.keySet()) {
            val value = bundle.getString(key)
            if (!value.isNullOrBlank()) {
                map[key] = value
            }
        }
        return map
    }

    fun inspectVideoTracks(tracks: Tracks): VideoTrackSummary {
        var hasGroups = false
        var hasSupported = false
        var hasSelected = false
        for (group in tracks.groups) {
            if (group.type != C.TRACK_TYPE_VIDEO) continue
            hasGroups = true
            for (i in 0 until group.length) {
                if (group.isTrackSupported(i)) {
                    hasSupported = true
                }
                if (group.isTrackSelected(i)) {
                    hasSelected = true
                }
            }
        }
        return VideoTrackSummary(
            hasVideoTrackGroups = hasGroups,
            hasSupportedVideoTrack = hasSupported,
            hasSelectedVideoTrack = hasSelected,
        )
    }

    fun resolveVideoPlaybackState(
        playbackState: Int,
        videoSummary: VideoTrackSummary,
        hasRenderedFirstFrame: Boolean,
        hasError: Boolean = false,
        failureCategory: PlaybackFailureCategory? = null,
    ): VideoPlaybackState {
        if (hasError) {
            return when (failureCategory) {
                PlaybackFailureCategory.INVALID_MANIFEST_OR_CONTAINER -> VideoPlaybackState.NO_VALID_MANIFEST
                PlaybackFailureCategory.DECODER_UNSUPPORTED,
                PlaybackFailureCategory.DECODER_INIT_OR_RENDER_FAILED -> VideoPlaybackState.DECODER_ERROR
                else -> VideoPlaybackState.NETWORK_ERROR
            }
        }
        if (hasRenderedFirstFrame) return VideoPlaybackState.RENDERING_FIRST_FRAME
        if (playbackState == androidx.media3.common.Player.STATE_BUFFERING ||
            playbackState == androidx.media3.common.Player.STATE_IDLE
        ) {
            return VideoPlaybackState.BUFFERING
        }
        return when {
            !videoSummary.hasVideoTrackGroups -> VideoPlaybackState.NO_VIDEO_TRACKS
            !videoSummary.hasSupportedVideoTrack -> VideoPlaybackState.UNSUPPORTED_VIDEO_TRACK
            !videoSummary.hasSelectedVideoTrack -> VideoPlaybackState.UNSELECTED_VIDEO_TRACK
            else -> VideoPlaybackState.SELECTED_AWAITING_FIRST_FRAME
        }
    }

    fun formatReadableLanguage(languageCode: String?): String? {
        val normalized = languageCode?.trim()?.lowercase(Locale.ROOT)
            ?.takeIf { it.isNotEmpty() && it != "und" }
            ?: return null
        val base = normalized.substringBefore('-').substringBefore('_')
        return when (base) {
            "ar", "ara", "arb" -> "العربية"
            "en", "eng" -> "English"
            "fr", "fre", "fra" -> "Français"
            "es", "spa" -> "Español"
            "de", "ger", "deu" -> "Deutsch"
            "it", "ita" -> "Italiano"
            "tr", "tur" -> "Türkçe"
            "pt", "por" -> "Português"
            "ru", "rus" -> "Русский"
            "ku", "kur" -> "الكردية"
            "fa", "per", "fas" -> "الفارسية"
            else -> runCatching {
                Locale.forLanguageTag(normalized)
                    .getDisplayLanguage(Locale.forLanguageTag("ar"))
                    .takeIf { it.isNotBlank() && !it.equals(normalized, ignoreCase = true) }
            }.getOrNull() ?: normalized.uppercase(Locale.ROOT)
        }
    }

    fun buildChannelResetTrackParameters(
        current: TrackSelectionParameters,
        prefs: UserPreferences,
    ): TrackSelectionParameters {
        val builder = current.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, false)
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
            // Let Media3 honor the stream's DEFAULT audio flag / policy rather than forcing an arbitrary track.
            .setPreferredAudioLanguages()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !prefs.subtitlesEnabled)

        if (prefs.subtitlesEnabled && prefs.preferredSubtitleLanguage.isNotBlank()) {
            builder.setPreferredTextLanguage(prefs.preferredSubtitleLanguage.trim())
        } else {
            builder.setPreferredTextLanguages()
        }
        return builder.build()
    }

    fun extractTracks(tracks: Tracks, trackType: Int): List<TrackInfo> {
        val result = mutableListOf<TrackInfo>()
        tracks.groups.forEachIndexed { groupIndex, group ->
            if (group.type != trackType) return@forEachIndexed
            for (i in 0 until group.length) {
                if (!group.isTrackSupported(i)) continue
                val format = group.getTrackFormat(i)
                val lang = format.language?.takeIf { it.isNotBlank() && it != "und" }
                val readableLang = formatReadableLanguage(lang)
                val rawLabel = format.label?.trim()?.takeIf { it.isNotBlank() }
                val baseLabel = when {
                    rawLabel != null && readableLang != null &&
                        !rawLabel.contains(readableLang, ignoreCase = true) &&
                        !rawLabel.equals(lang, ignoreCase = true) ->
                        "$rawLabel ($readableLang)"
                    rawLabel != null -> rawLabel
                    readableLang != null -> readableLang
                    else -> if (trackType == C.TRACK_TYPE_AUDIO) "صوت ${result.size + 1}" else "ترجمة ${result.size + 1}"
                }
                val channelInfo = if (trackType == C.TRACK_TYPE_AUDIO && format.channelCount > 0) {
                    " (${format.channelCount} قناة)"
                } else ""
                val isDefault = (format.selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0
                val isForced = (format.selectionFlags and C.SELECTION_FLAG_FORCED) != 0
                result.add(
                    TrackInfo(
                        groupIndex = groupIndex,
                        trackIndex = i,
                        label = "$baseLabel$channelInfo",
                        language = lang,
                        isSelected = group.isTrackSelected(i),
                        bitrate = format.bitrate,
                        height = format.height,
                        isDefault = isDefault,
                        isForced = isForced,
                    )
                )
            }
        }
        return result
    }

    inline fun <reified T : Throwable> findCause(error: Throwable?): T? {
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth < 16) {
            if (current is T) return current
            val next = current.cause
            if (next === current) break
            current = next
            depth++
        }
        return null
    }

    fun extractHttpStatusCode(error: PlaybackException): Int? =
        findCause<HttpDataSource.InvalidResponseCodeException>(error)?.responseCode

    fun parseRetryAfterMs(
        headerFields: Map<String, List<String>>?,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): Long? {
        if (headerFields.isNullOrEmpty()) return null
        val raw = headerFields.entries
            .firstOrNull { it.key.equals("Retry-After", ignoreCase = true) }
            ?.value
            ?.firstOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return null

        val seconds = raw.toLongOrNull()
        if (seconds != null) {
            return (seconds * 1_000L).coerceIn(MIN_RETRY_AFTER_MS, MAX_RETRY_AFTER_MS)
        }

        val patterns = arrayOf(
            "EEE, dd MMM yyyy HH:mm:ss z",
            "EEEE, dd-MMM-yy HH:mm:ss z",
            "EEE MMM d HH:mm:ss yyyy",
        )
        for (pattern in patterns) {
            val parsedDate = runCatching {
                SimpleDateFormat(pattern, Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("GMT")
                }.parse(raw)
            }.getOrNull()
            if (parsedDate != null) {
                val delta = parsedDate.time - nowEpochMs
                return delta.coerceIn(MIN_RETRY_AFTER_MS, MAX_RETRY_AFTER_MS)
            }
        }
        return null
    }

    fun classifyPlaybackFailure(
        error: PlaybackException,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): PlaybackFailureClassification {
        if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
            return PlaybackFailureClassification(
                category = PlaybackFailureCategory.BEHIND_LIVE_WINDOW,
                media3ErrorCode = error.errorCode,
                media3ErrorName = error.errorCodeName,
                isPermanent = false,
                canRetrySameUrl = true,
                shouldTryAlternateCandidate = false,
            )
        }

        val httpErr = findCause<HttpDataSource.InvalidResponseCodeException>(error)
        if (httpErr != null) {
            val code = httpErr.responseCode
            val retryAfter = if (code == 429) parseRetryAfterMs(httpErr.headerFields, nowEpochMs) else null
            return when (code) {
                401 -> PlaybackFailureClassification(
                    category = PlaybackFailureCategory.HTTP_401_UNAUTHORIZED,
                    httpStatusCode = code,
                    media3ErrorCode = error.errorCode,
                    media3ErrorName = error.errorCodeName,
                    isPermanent = true,
                    canRetrySameUrl = false,
                    shouldTryAlternateCandidate = false,
                )
                403 -> PlaybackFailureClassification(
                    category = PlaybackFailureCategory.HTTP_403_FORBIDDEN,
                    httpStatusCode = code,
                    media3ErrorCode = error.errorCode,
                    media3ErrorName = error.errorCodeName,
                    isPermanent = true,
                    canRetrySameUrl = false,
                    shouldTryAlternateCandidate = false,
                    allowUserAgentFallback = true,
                )
                404 -> PlaybackFailureClassification(
                    category = PlaybackFailureCategory.HTTP_404_NOT_FOUND,
                    httpStatusCode = code,
                    media3ErrorCode = error.errorCode,
                    media3ErrorName = error.errorCodeName,
                    isPermanent = true,
                    canRetrySameUrl = false,
                    shouldTryAlternateCandidate = false,
                )
                410 -> PlaybackFailureClassification(
                    category = PlaybackFailureCategory.HTTP_410_GONE,
                    httpStatusCode = code,
                    media3ErrorCode = error.errorCode,
                    media3ErrorName = error.errorCodeName,
                    isPermanent = true,
                    canRetrySameUrl = false,
                    shouldTryAlternateCandidate = false,
                )
                451 -> PlaybackFailureClassification(
                    category = PlaybackFailureCategory.HTTP_451_UNAVAILABLE_LEGAL,
                    httpStatusCode = code,
                    media3ErrorCode = error.errorCode,
                    media3ErrorName = error.errorCodeName,
                    isPermanent = true,
                    canRetrySameUrl = false,
                    shouldTryAlternateCandidate = false,
                )
                429 -> PlaybackFailureClassification(
                    category = PlaybackFailureCategory.HTTP_429_RATE_LIMITED,
                    httpStatusCode = code,
                    retryAfterMs = retryAfter ?: DEFAULT_429_RETRY_AFTER_MS,
                    media3ErrorCode = error.errorCode,
                    media3ErrorName = error.errorCodeName,
                    isPermanent = false,
                    canRetrySameUrl = true,
                    shouldTryAlternateCandidate = false,
                )
                400, 405, 406, 415, 416, 422 -> PlaybackFailureClassification(
                    category = PlaybackFailureCategory.HTTP_4XX_FORMAT_OR_HEADERS,
                    httpStatusCode = code,
                    media3ErrorCode = error.errorCode,
                    media3ErrorName = error.errorCodeName,
                    isPermanent = true,
                    canRetrySameUrl = false,
                    shouldTryAlternateCandidate = true,
                    allowUserAgentFallback = code in setOf(400, 405, 406),
                )
                in 500..599 -> PlaybackFailureClassification(
                    category = PlaybackFailureCategory.HTTP_5XX_SERVER,
                    httpStatusCode = code,
                    media3ErrorCode = error.errorCode,
                    media3ErrorName = error.errorCodeName,
                    isPermanent = false,
                    canRetrySameUrl = true,
                    shouldTryAlternateCandidate = true,
                    allowUserAgentFallback = (code == 503),
                )
                else -> PlaybackFailureClassification(
                    category = PlaybackFailureCategory.HTTP_4XX_FORMAT_OR_HEADERS,
                    httpStatusCode = code,
                    media3ErrorCode = error.errorCode,
                    media3ErrorName = error.errorCodeName,
                    isPermanent = code in 400..499,
                    canRetrySameUrl = code !in 400..499,
                    shouldTryAlternateCandidate = false,
                )
            }
        }

        if (error.errorCode == PlaybackException.ERROR_CODE_DRM_CONTENT_ERROR ||
            error.errorCode == PlaybackException.ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_DRM_SCHEME_UNSUPPORTED ||
            error.errorCode == PlaybackException.ERROR_CODE_DRM_PROVISIONING_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_DRM_DISALLOWED_OPERATION
        ) {
            return PlaybackFailureClassification(
                category = PlaybackFailureCategory.DRM_ERROR,
                media3ErrorCode = error.errorCode,
                media3ErrorName = error.errorCodeName,
                isPermanent = true,
                canRetrySameUrl = false,
                shouldTryAlternateCandidate = false,
            )
        }

        if (error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED ||
            error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES
        ) {
            return PlaybackFailureClassification(
                category = PlaybackFailureCategory.DECODER_UNSUPPORTED,
                media3ErrorCode = error.errorCode,
                media3ErrorName = error.errorCodeName,
                isPermanent = true,
                canRetrySameUrl = false,
                shouldTryAlternateCandidate = false,
            )
        }

        if (error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED
        ) {
            return PlaybackFailureClassification(
                category = PlaybackFailureCategory.DECODER_INIT_OR_RENDER_FAILED,
                media3ErrorCode = error.errorCode,
                media3ErrorName = error.errorCodeName,
                isPermanent = true,
                canRetrySameUrl = false,
                shouldTryAlternateCandidate = false,
            )
        }

        if (findCause<UnrecognizedInputFormatException>(error) != null ||
            error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
            error.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED ||
            error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ||
            error.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED
        ) {
            return PlaybackFailureClassification(
                category = PlaybackFailureCategory.INVALID_MANIFEST_OR_CONTAINER,
                media3ErrorCode = error.errorCode,
                media3ErrorName = error.errorCodeName,
                isPermanent = true,
                canRetrySameUrl = false,
                shouldTryAlternateCandidate = true,
            )
        }

        if (findCause<UnknownHostException>(error) != null) {
            return PlaybackFailureClassification(
                category = PlaybackFailureCategory.DNS_FAILURE,
                media3ErrorCode = error.errorCode,
                media3ErrorName = error.errorCodeName,
                isPermanent = false,
                canRetrySameUrl = true,
                shouldTryAlternateCandidate = true,
                sameHostAlternatesViable = false,
            )
        }

        if (findCause<SocketTimeoutException>(error) != null ||
            error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
            error.errorCode == PlaybackException.ERROR_CODE_TIMEOUT
        ) {
            return PlaybackFailureClassification(
                category = PlaybackFailureCategory.TIMEOUT,
                media3ErrorCode = error.errorCode,
                media3ErrorName = error.errorCodeName,
                isPermanent = false,
                canRetrySameUrl = true,
                shouldTryAlternateCandidate = true,
            )
        }

        if (findCause<SSLException>(error) != null) {
            return PlaybackFailureClassification(
                category = PlaybackFailureCategory.SSL_HANDSHAKE,
                media3ErrorCode = error.errorCode,
                media3ErrorName = error.errorCodeName,
                isPermanent = false,
                canRetrySameUrl = true,
                shouldTryAlternateCandidate = true,
                sameHostAlternatesViable = false,
            )
        }

        if (findCause<ConnectException>(error) != null ||
            findCause<EOFException>(error) != null ||
            findCause<ProtocolException>(error) != null ||
            error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
        ) {
            return PlaybackFailureClassification(
                category = PlaybackFailureCategory.CONNECTION_FAILED,
                media3ErrorCode = error.errorCode,
                media3ErrorName = error.errorCodeName,
                isPermanent = false,
                canRetrySameUrl = true,
                shouldTryAlternateCandidate = true,
            )
        }

        return PlaybackFailureClassification(
            category = PlaybackFailureCategory.UNKNOWN,
            media3ErrorCode = error.errorCode,
            media3ErrorName = error.errorCodeName,
            isPermanent = false,
            canRetrySameUrl = true,
            shouldTryAlternateCandidate = false,
        )
    }

    fun shouldTryAlternateCandidate(error: PlaybackException): Boolean =
        classifyPlaybackFailure(error).shouldTryAlternateCandidate

    fun isPermanentError(error: PlaybackException): Boolean =
        classifyPlaybackFailure(error).isPermanent

    fun describeRootCause(error: PlaybackException): String {
        val httpCode = extractHttpStatusCode(error)
        var leaf: Throwable = error
        var depth = 0
        while (leaf.cause != null && leaf.cause !== leaf && depth < 16) {
            leaf = leaf.cause!!
            depth++
        }
        return buildString {
            append(error.errorCodeName)
            if (httpCode != null) {
                append("(http=")
                append(httpCode)
                append(')')
            }
            append(" -> ")
            append(leaf::class.java.simpleName)
        }
    }

    fun formatPlaybackError(error: PlaybackException): String {
        val classification = classifyPlaybackFailure(error)
        return when (classification.category) {
            PlaybackFailureCategory.HTTP_401_UNAUTHORIZED,
            PlaybackFailureCategory.HTTP_403_FORBIDDEN,
            PlaybackFailureCategory.HTTP_451_UNAVAILABLE_LEGAL ->
                "تم رفض الوصول للبث. تحقق من اشتراكك أو عدد الأجهزة المتصلة."
            PlaybackFailureCategory.HTTP_404_NOT_FOUND,
            PlaybackFailureCategory.HTTP_410_GONE ->
                "البث غير متوفر على الخادم حالياً."
            PlaybackFailureCategory.HTTP_429_RATE_LIMITED ->
                "تم تجاوز حد الاتصالات المسموح به على خادم البث."
            PlaybackFailureCategory.HTTP_4XX_FORMAT_OR_HEADERS -> {
                if (classification.httpStatusCode in setOf(406, 415)) {
                    "تعذّر تشغيل صيغة البث أو ترويسة الطلب على الخادم."
                } else {
                    "تعذّر تشغيل البث من الخادم حالياً، يرجى المحاولة لاحقاً."
                }
            }
            PlaybackFailureCategory.DNS_FAILURE ->
                "تعذّر حل عنوان خادم البث (DNS). تحقق من اتصال الإنترنت أو رابط الاشتراك."
            PlaybackFailureCategory.TIMEOUT ->
                "انتهت مهلة الاتصال أثناء تحميل البث."
            PlaybackFailureCategory.SSL_HANDSHAKE ->
                "تعذّر إنشاء اتصال آمن (SSL/TLS) مع خادم البث."
            PlaybackFailureCategory.CONNECTION_FAILED ->
                "تعذّر الوصول إلى خادم البث. تحقق من اتصال الإنترنت أو رابط الاشتراك."
            PlaybackFailureCategory.BEHIND_LIVE_WINDOW ->
                "تأخر البث المباشر؛ جارٍ إعادة المزامنة."
            PlaybackFailureCategory.INVALID_MANIFEST_OR_CONTAINER ->
                "صيغة البث غير مدعومة أو استجابة غير صالحة."
            PlaybackFailureCategory.DECODER_UNSUPPORTED,
            PlaybackFailureCategory.DECODER_INIT_OR_RENDER_FAILED ->
                "ترميز الصوت أو الفيديو غير مدعوم على هذا الجهاز."
            PlaybackFailureCategory.DRM_ERROR ->
                "البث محمي بنظام حماية رقمية غير مدعوم."
            PlaybackFailureCategory.HTTP_5XX_SERVER,
            PlaybackFailureCategory.VIDEO_TRACK_MISSING_OR_UNSELECTED,
            PlaybackFailureCategory.UNKNOWN ->
                "البث غير متاح مؤقتاً، يرجى المحاولة لاحقاً."
        }
    }

    fun classifyAudioFailure(
        error: PlaybackException,
        isNoAudioTrack: Boolean = false,
    ): AudioFailureCategory {
        if (isNoAudioTrack) return AudioFailureCategory.NO_AUDIO_TRACK
        val httpCode = extractHttpStatusCode(error)
        if (httpCode != null) {
            return when (httpCode) {
                401, 403 -> AudioFailureCategory.HTTP_401_403
                404, 410 -> AudioFailureCategory.HTTP_404_410
                429 -> AudioFailureCategory.HTTP_429
                400, 405, 406, 415 -> AudioFailureCategory.HEADERS_ERROR
                in 500..599 -> AudioFailureCategory.HTTP_5XX
                else -> AudioFailureCategory.UNKNOWN
            }
        }
        if (findCause<SocketTimeoutException>(error) != null ||
            error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
        ) {
            return AudioFailureCategory.TIMEOUT
        }
        if (findCause<UnrecognizedInputFormatException>(error) != null ||
            error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
            error.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED ||
            error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ||
            error.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED
        ) {
            return AudioFailureCategory.INVALID_MANIFEST
        }
        if (error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED ||
            error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED
        ) {
            return AudioFailureCategory.DECODER_ERROR
        }
        if (findCause<UnknownHostException>(error) != null ||
            findCause<ConnectException>(error) != null ||
            findCause<SSLException>(error) != null ||
            error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
        ) {
            return AudioFailureCategory.NETWORK_ERROR
        }
        return AudioFailureCategory.UNKNOWN
    }

    fun formatExternalAudioUserError(
        category: AudioFailureCategory,
        httpCode: Int? = null,
    ): String = when (category) {
        AudioFailureCategory.HTTP_401_403 ->
            "تم رفض الوصول لمصدر الصوت (HTTP ${httpCode ?: 403})؛ قد تكون الجلسة منتهية أو الترويسة مرفوضة."
        AudioFailureCategory.HTTP_404_410 ->
            "مصدر الصوت غير متوفر على الخادم حالياً (HTTP ${httpCode ?: 404})."
        AudioFailureCategory.HTTP_429 ->
            "تم تجاوز حد الطلبات على خادم الصوت (HTTP 429)، يرجى المحاولة لاحقاً."
        AudioFailureCategory.HTTP_5XX ->
            "خادم بث الصوت غير متاح مؤقتاً (HTTP ${httpCode ?: 502})، يرجى المحاولة لاحقاً."
        AudioFailureCategory.TIMEOUT ->
            "انتهت مهلة الاتصال بمصدر الصوت الخارجي."
        AudioFailureCategory.INVALID_MANIFEST ->
            "أعاد الخادم قائمة أو صيغة بث غير صالحة للصوت."
        AudioFailureCategory.NO_AUDIO_TRACK ->
            "مصدر البث المختار لا يحتوي على مسار صوتي قابل للتشغيل."
        AudioFailureCategory.HEADERS_ERROR ->
            "رفض الخادم ترويسات أو صيغة طلب البث (HTTP ${httpCode ?: 406})."
        AudioFailureCategory.DECODER_ERROR ->
            "ترميز الصوت الخارجي غير مدعوم على هذا الجهاز."
        AudioFailureCategory.NETWORK_ERROR ->
            "تعذّر الوصول إلى خادم الصوت الخارجي؛ تحقق من اتصال الإنترنت."
        AudioFailureCategory.UNKNOWN ->
            "تعذّر تشغيل الصوت الخارجي حالياً، يرجى المحاولة لاحقاً."
    }

    fun redactTargetHost(url: String?): String {
        if (url.isNullOrBlank()) return ""
        return runCatching {
            val uri = URI(url.trim())
            val scheme = uri.scheme ?: "http"
            val host = uri.host ?: return ""
            if (uri.port > 0) "$scheme://$host:${uri.port}" else "$scheme://$host"
        }.getOrElse {
            url.substringBefore("?").substringBefore("#").take(64)
        }
    }

    fun formatSanitizedAudioDiagnostic(
        channelId: String,
        sourceLabel: String,
        streamUrl: String?,
        category: AudioFailureCategory,
        httpCode: Int?,
        media3ErrorCodeName: String?,
        attempt: Int,
        candidateIndex: Int,
        candidateTotal: Int,
        timingSummary: String = "",
    ): String = buildString {
        append("channelId=").append(channelId)
        append(", source=").append(sourceLabel.ifBlank { "unknown" })
        append(", host=").append(redactTargetHost(streamUrl))
        append(", category=").append(category.name)
        if (httpCode != null) append(", http=").append(httpCode)
        if (!media3ErrorCodeName.isNullOrBlank()) append(", media3=").append(media3ErrorCodeName)
        append(", attempt=").append(attempt)
        append(", candidate=").append(candidateIndex + 1).append('/').append(candidateTotal.coerceAtLeast(1))
        if (timingSummary.isNotBlank()) append(", ").append(timingSummary)
    }

    fun effectiveRetryDelayMs(
        attempt: Int,
        classification: PlaybackFailureClassification?,
    ): Long {
        val retryAfter = classification?.retryAfterMs
        if (retryAfter != null && retryAfter > 0L) {
            return retryAfter.coerceIn(MIN_RETRY_AFTER_MS, MAX_RETRY_AFTER_MS)
        }
        return backoffDelayMs(attempt)
    }

    fun backoffDelayMs(attempt: Int): Long {
        val safeAttempt = attempt.coerceIn(1, 6)
        return (1_500L * (1L shl (safeAttempt - 1))).coerceAtMost(10_000L)
    }
}
