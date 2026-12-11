package com.liquidtv.app.data.audio

import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.ProtocolException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Canonical header normalization and cross-origin redirect security policy for Audio Addons
 * (used by StremioAddonClient, OkHttpAddonStreamProbe, and Media3ExternalAudioController).
 */
object AudioHttpHeaderPolicy {
    private const val MAX_REDIRECTS = 6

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

    data class RequestHeaderContext(
        val originUrl: String,
        val baseHeaders: Map<String, String>,
    )

    fun canonicalHeaderName(rawName: String): String {
        val trimmed = rawName.trim()
        val lower = trimmed.lowercase(Locale.ROOT)
        return CANONICAL_NAMES[lower] ?: trimmed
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

        // Never leak Authorization/Cookie on HTTPS -> HTTP downgrade.
        if (origin.isHttps && !target.isHttps) return false

        val originHost = origin.host.lowercase(Locale.ROOT)
        val targetHost = target.host.lowercase(Locale.ROOT)

        val originIsIpOrLocal = isIpOrLocalhost(originHost)
        val targetIsIpOrLocal = isIpOrLocalhost(targetHost)

        if (originIsIpOrLocal || targetIsIpOrLocal) {
            return originHost == targetHost &&
                origin.port == target.port &&
                origin.scheme.equals(target.scheme, ignoreCase = true)
        }

        if (originHost == targetHost && origin.port == target.port) {
            return true
        }

        // Allow trusted subdomains sharing the same registrable domain (e.g. edge1.vavoo.to -> edge2.vavoo.to)
        // on default or matching ports without scheme downgrade.
        val originSite = registrableDomain(originHost) ?: return false
        val targetSite = registrableDomain(targetHost) ?: return false
        return originSite == targetSite && (origin.port == target.port || (origin.isHttps && target.isHttps))
    }

    private fun isIpOrLocalhost(host: String): Boolean {
        if (host == "localhost" || host.endsWith(".localhost")) return true
        if (host.contains(':')) return true // IPv6 literal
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

    /**
     * OkHttp interceptor that manually follows HTTP 301/302/303/307/308 redirects while:
     * 1. Preserving non-sensitive playback headers (User-Agent, Referer, Origin, Accept, Range) across CDN hops.
     * 2. Stripping Authorization & Cookie whenever redirecting across untrusted origins or downgrading HTTPS->HTTP.
     * 3. Keeping Set-Cookie scoped to trusted origins only (never leaking cookies across candidates or untrusted hosts).
     */
    class SafeRedirectInterceptor(
        private val allowLoopbackForTesting: Boolean,
        private val contextProvider: ((Request) -> RequestHeaderContext?)? = null,
        private val scopedCookieJar: ScopedAudioCookieJar? = null,
    ) : Interceptor {

        override fun intercept(chain: Interceptor.Chain): Response {
            val initialRequest = chain.request()
            val explicitContext = initialRequest.tag(RequestHeaderContext::class.java)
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

            // Tell ScopedAudioCookieJar whether this interceptor manages Cookie merging for this request
            // so BridgeInterceptor will NOT overwrite the merged Cookie header.
            val initialExplicitCookie = normalizedInitialHeaders.entries
                .firstOrNull { it.key.equals("Cookie", ignoreCase = true) }?.value
            val initialManagedHeaders = filterHeadersForTargetUrl(
                headers = normalizedInitialHeaders,
                originUrl = originUrl,
                targetUrl = initialRequest.url.toString(),
            ).toMutableMap()
            if (scopedCookieJar != null && isSameTrustedOrigin(originUrl, initialRequest.url.toString())) {
                val merged = scopedCookieJar.mergedCookieHeader(
                    url = initialRequest.url,
                    originUrl = originUrl,
                    explicitCookie = initialExplicitCookie,
                )
                if (!merged.isNullOrBlank()) {
                    initialManagedHeaders["Cookie"] = merged
                }
            }
            val initialHasExplicitOrManagedCookie =
                initialManagedHeaders.keys.any { it.equals("Cookie", ignoreCase = true) }
            if (scopedCookieJar != null) {
                scopedCookieJar.markRequestPolicy(
                    url = initialRequest.url,
                    originUrl = originUrl,
                    hasExplicitCookie = initialHasExplicitOrManagedCookie,
                )
            }

            var currentReq = rebuildRequestWithHeaders(
                template = initialRequest,
                targetUrl = initialRequest.url,
                headers = initialManagedHeaders,
            )

            // Per-call local Set-Cookie store (isolated when no shared ScopedAudioCookieJar is used)
            val localRedirectCookies = LinkedHashMap<String, String>()
            var response = chain.proceed(currentReq)
            var redirects = 0

            while (isRedirectCode(response.code)) {
                val location = response.header("Location")?.trim()
                if (location.isNullOrEmpty()) return response

                val nextUrl = currentReq.url.resolve(location)
                if (nextUrl == null) {
                    response.close()
                    throw ProtocolException("Invalid redirect Location")
                }

                if (!allowLoopbackForTesting) {
                    try {
                        AudioNetworkSecurityValidator.assertSafeUrl(nextUrl.toString())
                    } catch (sec: Exception) {
                        response.close()
                        throw IOException("Blocked unsafe redirect target", sec)
                    }
                }

                if (++redirects > MAX_REDIRECTS) {
                    response.close()
                    throw ProtocolException("Too many follow-up requests: $redirects")
                }

                val sameTrustedOrigin = isSameTrustedOrigin(originUrl, nextUrl.toString())
                if (sameTrustedOrigin) {
                    // Capture Set-Cookie from trusted redirect hop
                    val setCookies = response.headers("Set-Cookie")
                    if (setCookies.isNotEmpty()) {
                        for (raw in setCookies) {
                            Cookie.parse(currentReq.url, raw)?.let { c ->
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
                    val existingCookie = filtered.entries.firstOrNull { it.key.equals("Cookie", ignoreCase = true) }?.value
                    val mergedCookie = if (scopedCookieJar != null) {
                        scopedCookieJar.mergedCookieHeader(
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

                scopedCookieJar?.markRequestPolicy(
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

                val nextBuilder = currentReq.newBuilder()
                    .url(nextUrl)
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

            return response
        }

        private fun rebuildRequestWithHeaders(
            template: Request,
            targetUrl: HttpUrl,
            headers: Map<String, String>,
        ): Request {
            val builder = template.newBuilder().url(targetUrl)
            // Clear existing copy of normalized/sensitive headers before applying clean filtered set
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

    /**
     * Thread-safe CookieJar scoped strictly to a single active playback session/candidate.
     * Prevents cookies from Candidate A or unrelated domains from contaminating Candidate B,
     * and never overwrites explicit Cookie headers supplied by an addon stream.
     */
    class ScopedAudioCookieJar(
        private val clockMs: () -> Long = { System.currentTimeMillis() },
    ) : CookieJar {

        private data class RequestPolicy(
            val originUrl: String,
            val hasExplicitCookie: Boolean,
        )

        private val store = ConcurrentHashMap<String, MutableList<Cookie>>()
        private val requestPolicies = ConcurrentHashMap<String, RequestPolicy>()

        fun markRequestPolicy(url: HttpUrl, originUrl: String, hasExplicitCookie: Boolean) {
            if (requestPolicies.size > MAX_COOKIES_PER_HOST * 4) {
                requestPolicies.clear()
            }
            requestPolicies[url.toString()] = RequestPolicy(originUrl, hasExplicitCookie)
        }

        fun clear() {
            store.clear()
            requestPolicies.clear()
        }

        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            if (cookies.isEmpty()) return
            val policy = requestPolicies[url.toString()]
            if (policy != null && !isSameTrustedOrigin(policy.originUrl, url.toString())) {
                // Do not store cookies set by untrusted external redirect targets
                return
            }
            val hostKey = url.host.lowercase(Locale.ROOT)
            val now = clockMs()
            val bucket = store.computeIfAbsent(hostKey) { mutableListOf() }
            synchronized(bucket) {
                bucket.removeAll { it.expiresAt < now }
                for (incoming in cookies) {
                    bucket.removeAll {
                        it.name == incoming.name &&
                            it.domain == incoming.domain &&
                            it.path == incoming.path
                    }
                    if (incoming.expiresAt >= now) {
                        bucket.add(incoming)
                    }
                }
                if (bucket.size > MAX_COOKIES_PER_HOST) {
                    val excess = bucket.size - MAX_COOKIES_PER_HOST
                    repeat(excess) { bucket.removeAt(0) }
                }
            }
        }

        fun mergedCookieHeader(
            url: HttpUrl,
            originUrl: String,
            explicitCookie: String?,
        ): String? {
            if (!isSameTrustedOrigin(originUrl, url.toString())) return null
            val merged = LinkedHashMap<String, String>()
            if (!explicitCookie.isNullOrBlank()) {
                explicitCookie.split(';').forEach { pair ->
                    val idx = pair.indexOf('=')
                    if (idx > 0) {
                        val k = pair.substring(0, idx).trim()
                        val v = pair.substring(idx + 1).trim()
                        if (k.isNotEmpty()) merged[k] = v
                    }
                }
            }
            if (store.isNotEmpty()) {
                val now = clockMs()
                for ((_, bucket) in store) {
                    synchronized(bucket) {
                        bucket.removeAll { it.expiresAt < now }
                        for (cookie in bucket) {
                            if (cookie.matches(url)) {
                                merged[cookie.name] = cookie.value
                            }
                        }
                    }
                }
            }
            if (merged.isEmpty()) return null
            return merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val policy = requestPolicies[url.toString()]
            if (policy != null) {
                if (policy.hasExplicitCookie) {
                    // Explicit Cookie header was provided on the request; never let CookieJar overwrite it.
                    return emptyList()
                }
                if (!isSameTrustedOrigin(policy.originUrl, url.toString())) {
                    // Never send session cookies across untrusted external domains.
                    return emptyList()
                }
            }
            if (store.isEmpty()) return emptyList()
            val now = clockMs()
            val matched = mutableListOf<Cookie>()
            for ((_, bucket) in store) {
                synchronized(bucket) {
                    bucket.removeAll { it.expiresAt < now }
                    for (cookie in bucket) {
                        if (cookie.matches(url)) {
                            matched += cookie
                        }
                    }
                }
            }
            return matched
        }

        private companion object {
            const val MAX_COOKIES_PER_HOST = 64
        }
    }
}
