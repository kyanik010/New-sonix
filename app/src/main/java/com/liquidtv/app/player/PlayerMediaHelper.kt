package com.liquidtv.app.player

import android.net.Uri
import android.os.Bundle
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Tracks
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.source.UnrecognizedInputFormatException
import com.liquidtv.app.domain.model.TrackInfo
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

data class VideoTrackSummary(
    val hasVideoTrackGroups: Boolean = false,
    val hasSupportedVideoTrack: Boolean = false,
    val hasSelectedVideoTrack: Boolean = false,
)

@OptIn(UnstableApi::class)
object PlayerMediaHelper {

    const val EXTRA_HEADERS_BUNDLE = "liquidtv.extra.headers"

    fun detectMimeType(url: String, explicitExtension: String? = null): String? {
        val ext = explicitExtension?.trim()?.lowercase()?.removePrefix(".")
        val path = try {
            Uri.parse(url).path?.lowercase().orEmpty()
        } catch (_: Exception) {
            url.lowercase().substringBefore('?')
        }

        return when {
            ext == "m3u8" || path.endsWith(".m3u8") || url.contains(".m3u8", ignoreCase = true) ->
                MimeTypes.APPLICATION_M3U8
            ext == "mpd" || path.endsWith(".mpd") || url.contains(".mpd", ignoreCase = true) ->
                MimeTypes.APPLICATION_MPD
            ext == "ism" || path.endsWith(".ism") || path.endsWith(".isml") ->
                MimeTypes.APPLICATION_SS
            ext == "ts" || ext == "mpegts" || path.endsWith(".ts") ->
                MimeTypes.VIDEO_MP2T
            ext == "mp4" || ext == "m4v" || ext == "mov" ||
                path.endsWith(".mp4") || path.endsWith(".m4v") || path.endsWith(".mov") ->
                MimeTypes.VIDEO_MP4
            ext == "mkv" || path.endsWith(".mkv") ->
                MimeTypes.VIDEO_MATROSKA
            ext == "webm" || path.endsWith(".webm") ->
                MimeTypes.VIDEO_WEBM
            ext == "aac" || path.endsWith(".aac") ->
                MimeTypes.AUDIO_AAC
            ext == "mp3" || path.endsWith(".mp3") ->
                MimeTypes.AUDIO_MPEG
            else -> null
        }
    }

    fun detectSubtitleMimeType(url: String): String {
        val clean = url.lowercase().substringBefore('?')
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
    ): MediaItem {
        val mimeType = if (forceAutoSniff) null else detectMimeType(streamUrl, explicitExtension)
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

    fun extractTracks(tracks: Tracks, trackType: Int): List<TrackInfo> {
        val result = mutableListOf<TrackInfo>()
        tracks.groups.forEachIndexed { groupIndex, group ->
            if (group.type != trackType) return@forEachIndexed
            for (i in 0 until group.length) {
                if (!group.isTrackSupported(i)) continue
                val format = group.getTrackFormat(i)
                val lang = format.language?.takeIf { it.isNotBlank() && it != "und" }
                val baseLabel = format.label?.takeIf { it.isNotBlank() }
                    ?: lang?.uppercase()
                    ?: if (trackType == C.TRACK_TYPE_AUDIO) "صوت ${result.size + 1}" else "ترجمة ${result.size + 1}"
                val channelInfo = if (trackType == C.TRACK_TYPE_AUDIO && format.channelCount > 0) {
                    " (${format.channelCount} قناة)"
                } else ""
                result.add(
                    TrackInfo(
                        groupIndex = groupIndex,
                        trackIndex = i,
                        label = "$baseLabel$channelInfo",
                        language = lang,
                        isSelected = group.isTrackSelected(i),
                        bitrate = format.bitrate,
                        height = format.height,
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

    fun shouldTryAlternateCandidate(error: PlaybackException): Boolean {
        if (error.errorCode == PlaybackException.ERROR_CODE_DRM_CONTENT_ERROR ||
            error.errorCode == PlaybackException.ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED
        ) {
            return false
        }

        // Network timeouts and connection failures are not format failures.
        // Keep alternate-candidate attempts for HTTP responses where another
        // endpoint/format or a compatible request header may actually help.
        val httpCode = extractHttpStatusCode(error)
        if (httpCode != null) {
            return httpCode in setOf(400, 403, 404, 405, 406, 410, 415)
        }

        return findCause<UnrecognizedInputFormatException>(error) != null ||
            error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
            error.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED ||
            error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED
    }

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

    fun isPermanentError(error: PlaybackException): Boolean {
        val httpCode = extractHttpStatusCode(error)
        if (httpCode != null && httpCode in listOf(401, 403, 404, 410, 451)) {
            return true
        }
        if (findCause<UnrecognizedInputFormatException>(error) != null) {
            return true
        }
        return when (error.errorCode) {
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            PlaybackException.ERROR_CODE_DRM_CONTENT_ERROR,
            PlaybackException.ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED -> true
            else -> false
        }
    }

    fun formatPlaybackError(error: PlaybackException): String {
        val httpErr = findCause<HttpDataSource.InvalidResponseCodeException>(error)
        return when {
            httpErr != null -> {
                when (httpErr.responseCode) {
                    401, 403 -> "تم رفض الوصول للبث. تحقق من اشتراكك أو عدد الأجهزة المتصلة."
                    404, 410 -> "البث غير متوفر على الخادم حالياً."
                    429 -> "تم تجاوز حد الاتصالات المسموح به على خادم البث."
                    406, 415 -> "تعذّر تشغيل صيغة البث أو ترويسة الطلب على الخادم."
                    else -> "تعذّر تشغيل البث من الخادم حالياً، يرجى المحاولة لاحقاً."
                }
            }
            findCause<UnknownHostException>(error) != null ->
                "تعذّر حل عنوان خادم البث (DNS). تحقق من اتصال الإنترنت أو رابط الاشتراك."
            findCause<SocketTimeoutException>(error) != null ||
                error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ->
                "انتهت مهلة الاتصال أثناء تحميل البث."
            findCause<SSLException>(error) != null ->
                "تعذّر إنشاء اتصال آمن (SSL/TLS) مع خادم البث."
            findCause<ConnectException>(error) != null ||
                error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ->
                "تعذّر الوصول إلى خادم البث. تحقق من اتصال الإنترنت أو رابط الاشتراك."
            error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW ->
                "تأخر البث المباشر؛ جارٍ إعادة المزامنة."
            findCause<UnrecognizedInputFormatException>(error) != null ||
                error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
                error.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED ->
                "صيغة البث غير مدعومة أو استجابة غير صالحة."
            error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED ->
                "ترميز الصوت أو الفيديو غير مدعوم على هذا الجهاز."
            else -> "البث غير متاح مؤقتاً، يرجى المحاولة لاحقاً."
        }
    }

    fun backoffDelayMs(attempt: Int): Long {
        val safeAttempt = attempt.coerceIn(1, 6)
        return (1_500L * (1L shl (safeAttempt - 1))).coerceAtMost(10_000L)
    }
}
