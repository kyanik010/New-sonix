package com.liquidtv.app.player

import android.net.Uri
import android.os.Bundle
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.source.UnrecognizedInputFormatException
import com.liquidtv.app.domain.model.TrackInfo
import com.liquidtv.app.domain.model.UserPreferences
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.util.Locale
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

    fun shouldTryAlternateCandidate(error: PlaybackException): Boolean {
        val code = extractHttpStatusCode(error)
        if (code != null) {
            return code !in setOf(401, 451)
        }
        return error.errorCode != PlaybackException.ERROR_CODE_DRM_CONTENT_ERROR &&
            error.errorCode != PlaybackException.ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED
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

    fun backoffDelayMs(attempt: Int): Long {
        val safeAttempt = attempt.coerceIn(1, 6)
        return (1_500L * (1L shl (safeAttempt - 1))).coerceAtMost(10_000L)
    }
}
