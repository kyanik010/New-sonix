package com.liquidtv.app.player

import okhttp3.Cookie
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.ProtocolException
import java.net.URI
import java.util.Locale

/**
 * Video-playback-only HTTP header normalization, cross-origin redirect scoping,
 * MIME type normalization, and strict NoFreeze video-stream classification helpers.
 *
 * Strictly isolated from [com.liquidtv.app.data.audio.AudioHttpHeaderPolicy] so
 * Audio Addons behavior, headers, cookies, and redirect rules remain untouched.
 */
object VideoHttpHeaderPolicy {

    private const val MAX_REDIRECTS = 10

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

    private val BLOCKED_REDIRECT_HOSTNAMES = setOf(
        "localhost",
        "metadata.google.internal",
        "instance-data",
        "169.254.169.254",
        "169.254.170.2",
        "100.100.100.200",
        "168.63.129.16",
        "fd00:ec2::254",
    )

    private val VIDEO_KEYWORD_REGEX =
        Regex("""\b(video|tv|hd|fhd|uhd|4k|1080p|720p|480p|hevc|h264|h\.264|h265)\b""")
    private val TRACK_AUDIO_DESC_REGEX =
        Regex("""\b(arabic|english|french|spanish|german|italian|turkish|multi|dual|original|surround|stereo|dolby|atmos|aac|ac3|eac3)\s+audio\b""")
    private val NO_FREEZE_TOKEN_REGEX = Regex("""\bno[\s_-]*freeze\b""", RegexOption.IGNORE_CASE)
    private val NO_FREEZE_PATH_REGEX = Regex("""/(?:no[\s_-]*freeze)(?:/|$|\.)""", RegexOption.IGNORE_CASE)
    private val EXCLUDED_CLEAN_TEXT_REGEX = Regex("""\bclean\b""", RegexOption.IGNORE_CASE)
    private val EXCLUDED_V2_TEXT_REGEX = Regex("""\bv2\b""", RegexOption.IGNORE_CASE)
    private val EXCLUDED_PLAY3_TEXT_REGEX = Regex("""\bplay[\s_-]*3\b""", RegexOption.IGNORE_CASE)
    private val EXCLUDED_BACKUP_TEXT_REGEX = Regex("""\bbackup\b""", RegexOption.IGNORE_CASE)
    private val CHANNEL_BACKUP_BEFORE_NOFREEZE_REGEX =
        Regex("""\(\s*backup(?:\s+\d+)?\s*\)\s*(?=[\(\[]\s*no[\s_-]*freeze\s*[\)\]])""", RegexOption.IGNORE_CASE)
    private val EXCLUDED_PATH_REGEX =
        Regex("""/(?:clean|v2|play[\s_-]*3|live2/play[\s_-]*3|backup)(?:/|$|\.)""", RegexOption.IGNORE_CASE)

    /**
     * Video-only request header context, decoupled from AudioHttpHeaderPolicy.
     */
    data class VideoRequestHeaderContext(
        val originUrl: String,
        val baseHeaders: Map<String, String>,
    )

    /**
     * Safe zero-secret HTTP transport snapshot captured by [VideoSafeRedirectInterceptor].
     * Never contains cookies, tokens, Authorization values, or URL query strings.
     */
    data class VideoTransportDiagnostics(
        val requestUrl: String,
        val finalUrl: String,
        val finalOrigin: String,
        val httpCode: Int,
        val contentType: String?,
        val rangeSupported: Boolean?,
        val sentHeaderNames: List<String>,
        val redirectCount: Int,
    )

    /**
     * Optional cookie scoping bridge used by [VideoSafeRedirectInterceptor] so callers can
     * supply a session-scoped cookie store without coupling this policy to audio packages.
     */
    interface VideoCookieBridge {
        fun mergedCookieHeader(url: HttpUrl, originUrl: String, explicitCookie: String?): String?
        fun markRequestPolicy(url: HttpUrl, originUrl: String, hasExplicitCookie: Boolean)
    }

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
        if (lowerPath.contains("/live/audio/") || lowerPath.endsWith("/audio") || lowerPath.contains("/audio-only/")) {
            return true
        }
        val combinedText = "$name $title $description".lowercase(Locale.ROOT)
        if (isExplicitAudioAddonLabel(combinedText)) {
            return true
        }
        val hasVideoKeyword = VIDEO_KEYWORD_REGEX.containsMatchIn(combinedText)
        val hasTrackAudioDesc = TRACK_AUDIO_DESC_REGEX.containsMatchIn(combinedText)
        return combinedText.contains("audio only") ||
            combinedText.contains("صوت فقط") ||
            (combinedText.contains("audio") && !hasVideoKeyword && !hasTrackAudioDesc)
    }

    /**
     * Identifies Audio Addon streams (such as `SONIX Audio`, `SONIX | NoFreeze Audio`,
     * `SONIX | Vavoo Clean Audio`, or `/live/audio/` paths) so they are NEVER misclassified
     * as video `NoFreeze` sources even when the channel name includes `HD`.
     */
    fun isAudioAddonStream(
        url: String,
        name: String = "",
        title: String = "",
        description: String = "",
        mimeType: String? = null,
        @Suppress("UNUSED_PARAMETER") sourceAddonId: String? = null,
    ): Boolean {
        val combinedText = "$name $title $description".lowercase(Locale.ROOT)
        if (isExplicitAudioAddonLabel(combinedText)) return true
        return isLikelyAudioOnlyStream(
            url = url,
            name = name,
            title = title,
            description = description,
            mimeType = mimeType,
        )
    }

    private fun isExplicitAudioAddonLabel(lowerCombined: String): Boolean =
        lowerCombined.contains("sonix audio") ||
            lowerCombined.contains("nofreeze audio") ||
            lowerCombined.contains("no-freeze audio") ||
            lowerCombined.contains("no freeze audio") ||
            lowerCombined.contains("vavoo clean audio") ||
            lowerCombined.contains("clean audio") ||
            lowerCombined.contains("audio addon") ||
            lowerCombined.contains("audio only") ||
            lowerCombined.contains("صوت فقط")

    /**
     * Strictly excludes disallowed video formats (`Clean`, `V2`, `Play3`, `Backup`) from video playback.
     * Allows a catalog channel name containing `(BACKUP)` only when immediately followed by `(NoFreeze)`.
     */
    fun isExcludedVideoFormat(
        url: String,
        name: String = "",
        title: String = "",
        description: String = "",
    ): Boolean {
        val cleanPath = url.substringBefore('?').substringBefore('#')
        if (EXCLUDED_PATH_REGEX.containsMatchIn(cleanPath)) return true
        val combined = "$name $title $description"
        if (EXCLUDED_CLEAN_TEXT_REGEX.containsMatchIn(combined)) return true
        if (EXCLUDED_V2_TEXT_REGEX.containsMatchIn(combined)) return true
        if (EXCLUDED_PLAY3_TEXT_REGEX.containsMatchIn(combined)) return true
        val withoutChannelBackupTag = CHANNEL_BACKUP_BEFORE_NOFREEZE_REGEX.replace(combined, " ")
        return EXCLUDED_BACKUP_TEXT_REGEX.containsMatchIn(withoutChannelBackupTag)
    }

    /**
     * Returns true ONLY for genuine video `NoFreeze` streams:
     * - Must NOT be an Audio Addon / audio-only stream (e.g. `SONIX | NoFreeze Audio`).
     * - Must NOT be an excluded format (`Clean`, `V2`, `Play3`, `Backup`).
     * - Must explicitly identify as `NoFreeze` via stream name/title/description or URL path.
     */
    fun isNoFreezeVideoStream(
        url: String,
        name: String = "",
        title: String = "",
        description: String = "",
        mimeType: String? = null,
        sourceAddonId: String? = null,
    ): Boolean {
        if (isAudioAddonStream(url, name, title, description, mimeType, sourceAddonId)) {
            return false
        }
        if (isExcludedVideoFormat(url, name, title, description)) {
            return false
        }
        val combined = "$name $title $description"
        val cleanPath = url.substringBefore('?').substringBefore('#')
        return NO_FREEZE_TOKEN_REGEX.containsMatchIn(combined) ||
            NO_FREEZE_PATH_REGEX.containsMatchIn(cleanPath)
    }

    fun classifyVideoLinkType(url: String): String {
        val lowerPath = url.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        return when {
            lowerPath.contains("/proxy/") || lowerPath.contains("/live/proxy/") -> "proxy"
            lowerPath.contains("/redirect/") || lowerPath.contains("/redir/") -> "redirect"
            else -> "direct"
        }
    }

    fun extractSafeOrigin(url: HttpUrl): String {
        val defaultPort = if (url.isHttps) 443 else 80
        return if (url.port == defaultPort) {
            "${url.scheme}://${url.host}"
        } else {
            "${url.scheme}://${url.host}:${url.port}"
        }
    }

    /**
     * Self-contained SSRF validator for video redirects (decoupled from data.audio).
     * Blocks loopback, link-local, multicast, and cloud metadata endpoints while preserving
     * legitimate local/RFC1918 IPTV boxes.
     */
    fun assertSafeVideoRedirectUrl(
        urlString: String?,
        dnsResolver: (String) -> Array<InetAddress> = { host -> InetAddress.getAllByName(host) },
    ) {
        require(!urlString.isNullOrBlank()) { "رابط إعادة التوجيه فارغ" }
        val trimmed = urlString.trim()
        val uri = try {
            URI(trimmed)
        } catch (e: Exception) {
            throw IllegalArgumentException("عنوان إعادة التوجيه غير صالح: ${e.message}")
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        require(scheme == "http" || scheme == "https") {
            "بروتوكول إعادة التوجيه غير مسموح"
        }
        val host = uri.host?.removePrefix("[")?.removeSuffix("]")?.lowercase(Locale.ROOT)
        require(!host.isNullOrBlank()) { "عنوان المضيف فارغ في رابط إعادة التوجيه" }
        if (BLOCKED_REDIRECT_HOSTNAMES.any { host == it || host.endsWith(".$it") } ||
            host.startsWith("127.") ||
            host == "::1" ||
            host == "0:0:0:0:0:0:0:1" ||
            host == "0.0.0.0" ||
            host.startsWith("169.254.")
        ) {
            throw SecurityException("تم رفض إعادة التوجيه لعنوان محلي أو محظور")
        }
        try {
            val addresses = dnsResolver(host)
            require(addresses.isNotEmpty()) { "تعذّر تحديد عنوان خادم إعادة التوجيه" }
            addresses.firstOrNull { isBlockedRedirectAddress(it) }?.let {
                throw SecurityException("تم حظر إعادة التوجيه لعنوان غير مسموح")
            }
        } catch (e: SecurityException) {
            throw e
        } catch (_: Exception) {
            // Preserve compatibility with IPTV/CDN hostnames resolved at connect time.
        }
    }

    private fun isBlockedRedirectAddress(address: InetAddress): Boolean {
        if (address.isLoopbackAddress ||
            address.isAnyLocalAddress ||
            address.isLinkLocalAddress ||
            address.isMulticastAddress
        ) {
            return true
        }
        val bytes = address.address
        if (bytes.size == 4) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            if (b0 == 127 || b0 == 0) return true
            if (b0 == 169 && b1 == 254) return true
            if ((b0 == 100 && b1 == 100 && (bytes[2].toInt() and 0xFF) == 100 && (bytes[3].toInt() and 0xFF) == 200) ||
                (b0 == 168 && b1 == 63 && (bytes[2].toInt() and 0xFF) == 129 && (bytes[3].toInt() and 0xFF) == 16)
            ) {
                return true
            }
            if (b0 in 224..239 || (b0 == 255 && b1 == 255)) return true
        } else if (bytes.size == 16) {
            val awsMetadataV6 = byteArrayOf(
                0xFD.toByte(), 0x00, 0x0E, 0xC2.toByte(),
                0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x02, 0x54,
            )
            if (bytes.contentEquals(awsMetadataV6)) return true
        }
        return false
    }

    /**
     * Standalone OkHttp interceptor for video playback redirects.
     * - Preserves `User-Agent`, `Referer`, `Origin`, `Accept`, `Range`, etc. across all CDN redirect hops.
     * - Strips `Authorization` and `Cookie` on untrusted cross-origin redirects and HTTPS -> HTTP downgrades.
     * - Registers every intermediate redirect hop via [onRedirectHop].
     * - Reports zero-secret response metadata via [onTransportResponse].
     */
    class VideoSafeRedirectInterceptor(
        private val allowLoopbackForTesting: Boolean,
        private val contextProvider: ((Request) -> VideoRequestHeaderContext?)? = null,
        private val cookieBridge: VideoCookieBridge? = null,
        private val onRedirectHop: ((fromUrl: String, toUrl: String) -> Unit)? = null,
        private val onTransportResponse: ((VideoTransportDiagnostics) -> Unit)? = null,
    ) : Interceptor {

        override fun intercept(chain: Interceptor.Chain): Response {
            val initialRequest = chain.request()
            val explicitContext = initialRequest.tag(VideoRequestHeaderContext::class.java)
                ?: contextProvider?.invoke(initialRequest)

            val originUrl = explicitContext?.originUrl?.takeIf { it.isNotBlank() }
                ?: initialRequest.url.toString()

            val initialHeadersMap = buildMap<String, String> {
                val reqHeaders = initialRequest.headers
                for (i in 0 until reqHeaders.size) {
                    put(reqHeaders.name(i), reqHeaders.value(i))
                }
                explicitContext?.baseHeaders?.forEach { (k, v) -> put(k, v) }
            }
            val normalizedInitialHeaders = normalizeHeaders(initialHeadersMap)
            val initialExplicitCookie = normalizedInitialHeaders.entries
                .firstOrNull { it.key.equals("Cookie", ignoreCase = true) }?.value
            val initialManagedHeaders = filterHeadersForTargetUrl(
                headers = normalizedInitialHeaders,
                originUrl = originUrl,
                targetUrl = initialRequest.url.toString(),
            ).toMutableMap()

            if (cookieBridge != null && isSameTrustedOrigin(originUrl, initialRequest.url.toString())) {
                val merged = cookieBridge.mergedCookieHeader(
                    url = initialRequest.url,
                    originUrl = originUrl,
                    explicitCookie = initialExplicitCookie,
                )
                if (!merged.isNullOrBlank()) {
                    initialManagedHeaders["Cookie"] = merged
                }
            }
            cookieBridge?.markRequestPolicy(
                url = initialRequest.url,
                originUrl = originUrl,
                hasExplicitCookie = initialManagedHeaders.keys.any { it.equals("Cookie", ignoreCase = true) },
            )

            var currentReq = rebuildRequestWithHeaders(
                template = initialRequest,
                targetUrl = initialRequest.url,
                headers = initialManagedHeaders,
            )

            val localRedirectCookies = LinkedHashMap<String, String>()
            var response = chain.proceed(currentReq)
            var redirects = 0

            while (isRedirectCode(response.code)) {
                val location = response.header("Location")?.trim()
                if (location.isNullOrEmpty()) break

                val previousUrl = currentReq.url
                val nextUrl = previousUrl.resolve(location)
                if (nextUrl == null) {
                    response.close()
                    throw ProtocolException("Invalid redirect Location")
                }

                if (!allowLoopbackForTesting) {
                    try {
                        assertSafeVideoRedirectUrl(nextUrl.toString())
                    } catch (sec: Exception) {
                        response.close()
                        throw IOException("Blocked unsafe redirect target", sec)
                    }
                }

                if (++redirects > MAX_REDIRECTS) {
                    response.close()
                    throw ProtocolException("Too many follow-up requests: $redirects")
                }

                onRedirectHop?.invoke(previousUrl.toString(), nextUrl.toString())

                val sameTrustedOrigin = isSameTrustedOrigin(originUrl, nextUrl.toString())
                if (sameTrustedOrigin) {
                    val setCookies = response.headers("Set-Cookie")
                    if (setCookies.isNotEmpty()) {
                        for (raw in setCookies) {
                            Cookie.parse(previousUrl, raw)?.let { c ->
                                localRedirectCookies[c.name] = c.value
                            }
                        }
                    }
                }

                response.close()

                val filtered = filterHeadersForTargetUrl(
                    headers = normalizedInitialHeaders,
                    originUrl = originUrl,
                    targetUrl = nextUrl.toString(),
                ).toMutableMap()

                if (sameTrustedOrigin) {
                    val existingCookie = filtered.entries
                        .firstOrNull { it.key.equals("Cookie", ignoreCase = true) }?.value
                    val mergedCookie = if (cookieBridge != null) {
                        cookieBridge.mergedCookieHeader(
                            url = nextUrl,
                            originUrl = originUrl,
                            explicitCookie = existingCookie,
                        )
                    } else if (localRedirectCookies.isNotEmpty()) {
                        mergeCookies(existingCookie, localRedirectCookies)
                    } else {
                        existingCookie
                    }
                    if (!mergedCookie.isNullOrBlank()) {
                        filtered["Cookie"] = mergedCookie
                    }
                }

                cookieBridge?.markRequestPolicy(
                    url = nextUrl,
                    originUrl = originUrl,
                    hasExplicitCookie = filtered.keys.any { it.equals("Cookie", ignoreCase = true) },
                )

                val method = if (response.code == 303 ||
                    ((response.code == 301 || response.code == 302) && currentReq.method !in setOf("GET", "HEAD"))
                ) {
                    "GET"
                } else {
                    currentReq.method
                }

                val nextBuilder = currentReq.newBuilder().url(nextUrl)
                if (method != currentReq.method) {
                    nextBuilder.method(method, null)
                }
                currentReq = rebuildRequestWithHeaders(
                    template = nextBuilder.build(),
                    targetUrl = nextUrl,
                    headers = filtered,
                )
                response = chain.proceed(currentReq)
            }

            if (onTransportResponse != null) {
                val acceptRanges = response.header("Accept-Ranges")?.trim()?.lowercase(Locale.ROOT)
                val hasContentRange = !response.header("Content-Range").isNullOrBlank()
                val rangeSupported: Boolean? = when {
                    response.code == 206 || hasContentRange || acceptRanges == "bytes" -> true
                    acceptRanges == "none" -> false
                    else -> null
                }
                onTransportResponse.invoke(
                    VideoTransportDiagnostics(
                        requestUrl = initialRequest.url.toString(),
                        finalUrl = response.request.url.toString(),
                        finalOrigin = extractSafeOrigin(response.request.url),
                        httpCode = response.code,
                        contentType = response.header("Content-Type")?.trim()?.takeIf { it.isNotEmpty() },
                        rangeSupported = rangeSupported,
                        sentHeaderNames = currentReq.headers.names().sorted(),
                        redirectCount = redirects,
                    ),
                )
            }

            return response
        }

        private fun rebuildRequestWithHeaders(
            template: Request,
            targetUrl: HttpUrl,
            headers: Map<String, String>,
        ): Request {
            val builder = template.newBuilder().url(targetUrl)
            for (name in template.headers.names()) {
                builder.removeHeader(name)
            }
            headers.forEach { (k, v) ->
                if (k.isNotBlank() && v.isNotBlank()) {
                    builder.header(k, v)
                }
            }
            return builder.build()
        }

        private fun mergeCookies(existing: String?, additions: Map<String, String>): String {
            val map = LinkedHashMap<String, String>()
            if (!existing.isNullOrBlank()) {
                existing.split(';').forEach { pair ->
                    val idx = pair.indexOf('=')
                    if (idx > 0) {
                        val k = pair.substring(0, idx).trim()
                        val v = pair.substring(idx + 1).trim()
                        if (k.isNotEmpty()) map[k] = v
                    }
                }
            }
            map.putAll(additions)
            return map.entries.joinToString("; ") { "${it.key}=${it.value}" }
        }

        private fun isRedirectCode(code: Int): Boolean =
            code == 301 || code == 302 || code == 303 || code == 307 || code == 308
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
