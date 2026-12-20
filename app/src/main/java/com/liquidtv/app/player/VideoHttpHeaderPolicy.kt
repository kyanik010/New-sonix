package com.liquidtv.app.player

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale

/**
 * Video-playback-only HTTP header normalization, cross-origin redirect scoping,
 * and MIME type normalization helpers.
 *
 * Strictly isolated from [com.liquidtv.app.data.audio.AudioHttpHeaderPolicy] so
 * Audio Addons behavior, headers, cookies, and redirect rules remain untouched.
 */
object VideoHttpHeaderPolicy {

    private val CANONICAL_NAMES = mapOf(
        "user-agent" to "User-Agent",
        "referer" to "Referer",
        "referrer" to "Referer",
        "origin" to "Origin",
        "authorization" to "Authorization",
        "cookie" to "Cookie",
        "accept" to "Accept",
        "accept-language" to "Accept-Language",
        "range" to "Range",
        "x-forwarded-for" to "X-Forwarded-For",
        "x-real-ip" to "X-Real-IP",
    )

    private val SENSITIVE_HEADERS = setOf("authorization", "cookie")
    private val BLOCKED_HEADERS = setOf("host", "content-length", "connection", "transfer-encoding")

    private val TWO_LABEL_PUBLIC_SUFFIXES = setOf(
        "co.uk", "org.uk", "ac.uk", "gov.uk",
        "com.au", "net.au", "org.au",
        "com.br", "com.mx", "com.ar", "com.tr",
        "co.jp", "ne.jp", "or.jp",
        "co.kr", "com.cn", "net.cn", "org.cn",
        "com.eg", "com.sa", "com.ae",
    )

    fun canonicalHeaderName(rawName: String): String {
        val trimmed = rawName.trim()
        return CANONICAL_NAMES[trimmed.lowercase(Locale.ROOT)] ?: trimmed
    }

    fun normalizeHeaders(raw: Map<String, String>): Map<String, String> {
        if (raw.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        val keyByLower = HashMap<String, String>()
        for ((rawKey, rawVal) in raw) {
            val key = rawKey.trim()
            if (key.isEmpty() || containsControlOrSeparator(key, forbidColon = true)) continue
            val lower = key.lowercase(Locale.ROOT)
            if (lower in BLOCKED_HEADERS) continue
            val value = rawVal.trim()
            if (value.isEmpty() || value.equals("null", ignoreCase = true) || value.equals("undefined", ignoreCase = true)) {
                continue
            }
            if (containsControlOrSeparator(value, forbidColon = false)) continue

            val canonical = CANONICAL_NAMES[lower] ?: key
            val existingKey = keyByLower[lower]
            if (existingKey != null && existingKey != canonical) {
                out.remove(existingKey)
            }
            keyByLower[lower] = canonical
            out[canonical] = value
        }
        return out
    }

    /**
     * Filters headers for a target request or redirect URL:
     * - Preserves non-sensitive playback headers (`User-Agent`, `Referer`, `Origin`, `Accept`, `Range`, etc.) across CDN hops.
     * - Strips `Authorization` and `Cookie` across untrusted origins or HTTPS -> HTTP downgrades.
     */
    fun filterHeadersForTargetUrl(
        headers: Map<String, String>,
        originUrl: String,
        targetUrl: String,
    ): Map<String, String> {
        val normalized = normalizeHeaders(headers)
        if (normalized.isEmpty()) return emptyMap()
        if (originUrl.isBlank() || targetUrl.isBlank()) return normalized
        if (isSameTrustedOrigin(originUrl, targetUrl)) return normalized
        return normalized.filterKeys { it.lowercase(Locale.ROOT) !in SENSITIVE_HEADERS }
    }

    fun isSameTrustedOrigin(originUrl: String, targetUrl: String): Boolean {
        val origin = originUrl.toHttpUrlOrNull() ?: return false
        val target = targetUrl.toHttpUrlOrNull() ?: return false

        if (origin.isHttps && !target.isHttps) return false

        val originHost = origin.host.lowercase(Locale.ROOT)
        val targetHost = target.host.lowercase(Locale.ROOT)

        if (isIpOrLocalhost(originHost) || isIpOrLocalhost(targetHost)) {
            return originHost == targetHost &&
                origin.port == target.port &&
                origin.scheme.equals(target.scheme, ignoreCase = true)
        }

        if (originHost == targetHost && origin.port == target.port) {
            return true
        }

        val originSite = registrableDomain(originHost) ?: return false
        val targetSite = registrableDomain(targetHost) ?: return false
        return originSite == targetSite && (origin.port == target.port || (origin.isHttps && target.isHttps))
    }

    /**
     * Normalizes HTTP `Content-Type` or addon-declared MIME hints into canonical Media3 MIME strings.
     */
    fun normalizeMimeType(rawMime: String?): String? {
        val base = rawMime
            ?.substringBefore(';')
            ?.trim()
            ?.lowercase(Locale.ROOT)
            ?.takeIf { it.isNotEmpty() && it != "null" }
            ?: return null
        return when (base) {
            "application/vnd.apple.mpegurl",
            "application/x-mpegurl",
            "application/mpegurl",
            "audio/mpegurl",
            "audio/x-mpegurl",
            -> "application/x-mpegURL"
            "application/dash+xml",
            "video/vnd.mpeg.dash.mpd",
            -> "application/dash+xml"
            "application/vnd.ms-sstr+xml" -> "application/vnd.ms-sstr+xml"
            "video/mp2t", "video/mpeg2", "video/mpeg" -> "video/mp2t"
            "video/mp4", "video/m4v", "video/quicktime" -> "video/mp4"
            "video/x-matroska", "video/mkv" -> "video/x-matroska"
            "video/webm" -> "video/webm"
            "audio/aac", "audio/aacp" -> "audio/aac"
            "audio/mpeg", "audio/mp3" -> "audio/mpeg"
            else -> if (base.startsWith("video/") || base.startsWith("audio/")) base else null
        }
    }

    fun isLikelyAudioOnlyStream(
        url: String,
        name: String = "",
        title: String = "",
        description: String = "",
        mimeType: String? = null,
    ): Boolean {
        val normMime = normalizeMimeType(mimeType)
        if (normMime != null && normMime.startsWith("audio/")) return true
        val lowerPath = url.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        val combinedText = "$name $title $description".lowercase(Locale.ROOT)
        val hasVideoKeyword = Regex("""\b(video|tv|hd|fhd|uhd|4k|1080p|720p|480p|hevc|h264|h\.264|h265)\b""")
            .containsMatchIn(combinedText)
        if (lowerPath.contains("/live/audio/") || lowerPath.endsWith("/audio") || lowerPath.contains("/audio-only/")) {
            return true
        }
        val explicitAudioOnlyText =
            combinedText.contains("audio only") ||
                combinedText.contains("صوت فقط") ||
                (combinedText.contains("audio") && !hasVideoKeyword)
        return explicitAudioOnlyText
    }

    private fun isIpOrLocalhost(host: String): Boolean {
        if (host == "localhost" || host.endsWith(".localhost")) return true
        if (host.contains(':')) return true
        val parts = host.split('.')
        return parts.size == 4 && parts.all { part ->
            val num = part.toIntOrNull()
            num != null && num in 0..255
        }
    }

    private fun registrableDomain(host: String): String? {
        val parts = host.split('.').filter { it.isNotEmpty() }
        if (parts.size < 2) return null
        val lastTwo = "${parts[parts.size - 2]}.${parts[parts.size - 1]}"
        return if (parts.size >= 3 && lastTwo in TWO_LABEL_PUBLIC_SUFFIXES) {
            "${parts[parts.size - 3]}.$lastTwo"
        } else {
            lastTwo
        }
    }

    private fun containsControlOrSeparator(value: String, forbidColon: Boolean): Boolean {
        for (ch in value) {
            if (ch == '\r' || ch == '\n' || ch == '\u0000') return true
            if (forbidColon && ch == ':') return true
        }
        return false
    }
}
