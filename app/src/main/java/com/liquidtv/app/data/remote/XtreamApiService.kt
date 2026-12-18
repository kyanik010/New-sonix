package com.liquidtv.app.data.remote

import com.liquidtv.app.data.security.SafeErrorHandler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.BufferedReader
import java.io.IOException
import java.io.InterruptedIOException
import java.io.Reader
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import javax.net.ssl.SSLException
import kotlin.coroutines.resumeWithException

/**
 * Real Xtream Codes HTTP/HTTPS API client.
 * Supports arbitrary ports, paths, HTTP and HTTPS, configurable timeouts,
 * and never logs credentials or raw password query parameters.
 */
@Singleton
class XtreamApiService @Inject constructor(
    private val baseOkHttpClient: OkHttpClient,
) {
    fun normalizeServerUrl(rawInput: String): String = XtreamUrlBuilder.normalizeServerUrl(rawInput)

    private fun clientWithTimeout(timeoutSeconds: Int): OkHttpClient {
        val sec = timeoutSeconds.coerceIn(5, 60).toLong()
        return baseOkHttpClient.newBuilder()
            .connectTimeout(sec, TimeUnit.SECONDS)
            .readTimeout((sec * 2).coerceAtLeast(25L), TimeUnit.SECONDS)
            .writeTimeout(sec, TimeUnit.SECONDS)
            .build()
    }

    private fun buildApiUrl(
        serverUrl: String,
        username: String,
        password: String,
        action: String? = null,
        extraParams: Map<String, String> = emptyMap(),
    ): String {
        val base = normalizeServerUrl(serverUrl)
        val httpUrl = "$base/player_api.php".toHttpUrlOrNull()
            ?: throw IllegalArgumentException(SafeErrorHandler.MSG_INVALID_INPUT_URL)
        val builder = httpUrl.newBuilder()
            .addQueryParameter("username", username)
            .addQueryParameter("password", password)
        if (!action.isNullOrBlank()) {
            builder.addQueryParameter("action", action)
        }
        extraParams.forEach { (k, v) -> builder.addQueryParameter(k, v) }
        return builder.build().toString()
    }

    fun buildXmltvUrl(serverUrl: String, username: String, password: String): String {
        val base = normalizeServerUrl(serverUrl)
        val httpUrl = "$base/xmltv.php".toHttpUrlOrNull()
            ?: throw IllegalArgumentException(SafeErrorHandler.MSG_INVALID_INPUT_URL)
        return httpUrl.newBuilder()
            .addQueryParameter("username", username)
            .addQueryParameter("password", password)
            .build()
            .toString()
    }

    fun buildLiveStreamUrl(
        serverUrl: String,
        username: String,
        password: String,
        streamId: String,
        allowedFormats: List<String>,
        directSource: String? = null,
    ): String = XtreamUrlBuilder.buildLiveStreamUrl(
        serverUrl = serverUrl,
        username = username,
        password = password,
        streamId = streamId,
        allowedFormats = allowedFormats,
        directSource = directSource,
    )

    fun buildVodStreamUrl(
        serverUrl: String,
        username: String,
        password: String,
        streamId: String,
        containerExtension: String?,
        directSource: String? = null,
    ): String = XtreamUrlBuilder.buildVodStreamUrl(
        serverUrl = serverUrl,
        username = username,
        password = password,
        streamId = streamId,
        containerExtension = containerExtension,
        directSource = directSource,
    )

    fun buildSeriesStreamUrl(
        serverUrl: String,
        username: String,
        password: String,
        episodeId: String,
        containerExtension: String?,
        directSource: String? = null,
    ): String = XtreamUrlBuilder.buildSeriesStreamUrl(
        serverUrl = serverUrl,
        username = username,
        password = password,
        episodeId = episodeId,
        containerExtension = containerExtension,
        directSource = directSource,
    )

    suspend fun authenticate(
        serverUrl: String,
        username: String,
        password: String,
        timeoutSeconds: Int = 15,
    ): XtreamAuthResponse {
        currentCoroutineContext().ensureActive()
        val url = buildApiUrl(serverUrl, username, password)
        val raw = executeGet(url, timeoutSeconds)
        currentCoroutineContext().ensureActive()
        val authResponse = try {
            XtreamJsonParser.parseAuth(raw)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw XtreamParseException("Server returned an unexpected response (not a valid Xtream Codes API)", e)
        }

        val userInfo = authResponse.userInfo
            ?: throw XtreamParseException(SafeErrorHandler.MSG_INVALID_RESPONSE)

        if (userInfo.auth != 1) {
            throw XtreamAuthException(
                reason = XtreamAuthFailureReason.INVALID_CREDENTIALS,
                message = SafeErrorHandler.MSG_INVALID_CREDENTIALS,
            )
        }

        if (userInfo.status.equals("Expired", ignoreCase = true)) {
            throw XtreamAuthException(
                reason = XtreamAuthFailureReason.EXPIRED,
                message = SafeErrorHandler.MSG_SUBSCRIPTION_EXPIRED,
            )
        }
        if (userInfo.status.equals("Banned", ignoreCase = true) ||
            userInfo.status.equals("Disabled", ignoreCase = true)
        ) {
            throw XtreamAuthException(
                reason = XtreamAuthFailureReason.SUSPENDED,
                message = SafeErrorHandler.MSG_ACCOUNT_SUSPENDED,
            )
        }
        val exp = userInfo.expDateEpochSec
        if (exp != null && exp > 0 && exp * 1000L < System.currentTimeMillis()) {
            throw XtreamAuthException(
                reason = XtreamAuthFailureReason.EXPIRED,
                message = SafeErrorHandler.MSG_SUBSCRIPTION_EXPIRED,
            )
        }

        return authResponse
    }

    suspend fun fetchLiveCategories(serverUrl: String, username: String, password: String, timeoutSeconds: Int): List<XtreamCategoryDto> =
        executeGetStream(buildApiUrl(serverUrl, username, password, "get_live_categories"), timeoutSeconds) { reader ->
            XtreamJsonParser.parseCategoriesStrict(reader)
        }

    suspend fun fetchLiveStreams(serverUrl: String, username: String, password: String, timeoutSeconds: Int): List<XtreamLiveStreamDto> =
        executeGetStream(buildApiUrl(serverUrl, username, password, "get_live_streams"), timeoutSeconds) { reader ->
            XtreamJsonParser.parseLiveStreamsStrict(reader)
        }

    suspend fun fetchVodCategories(serverUrl: String, username: String, password: String, timeoutSeconds: Int): List<XtreamCategoryDto> =
        executeGetStream(buildApiUrl(serverUrl, username, password, "get_vod_categories"), timeoutSeconds) { reader ->
            XtreamJsonParser.parseCategoriesStrict(reader)
        }

    suspend fun fetchVodStreams(serverUrl: String, username: String, password: String, timeoutSeconds: Int): List<XtreamVodStreamDto> =
        executeGetStream(buildApiUrl(serverUrl, username, password, "get_vod_streams"), timeoutSeconds) { reader ->
            XtreamJsonParser.parseVodStreamsStrict(reader)
        }

    suspend fun fetchSeriesCategories(serverUrl: String, username: String, password: String, timeoutSeconds: Int): List<XtreamCategoryDto> =
        executeGetStream(buildApiUrl(serverUrl, username, password, "get_series_categories"), timeoutSeconds) { reader ->
            XtreamJsonParser.parseCategoriesStrict(reader)
        }

    suspend fun fetchSeriesList(serverUrl: String, username: String, password: String, timeoutSeconds: Int): List<XtreamSeriesDto> =
        executeGetStream(buildApiUrl(serverUrl, username, password, "get_series"), timeoutSeconds) { reader ->
            XtreamJsonParser.parseSeriesListStrict(reader)
        }

    suspend fun fetchSeriesInfo(
        serverUrl: String,
        username: String,
        password: String,
        seriesId: String,
        timeoutSeconds: Int,
    ): XtreamSeriesInfoDto {
        currentCoroutineContext().ensureActive()
        val raw = executeGet(
            buildApiUrl(
                serverUrl,
                username,
                password,
                action = "get_series_info",
                extraParams = mapOf("series_id" to seriesId),
            ),
            timeoutSeconds,
        )
        currentCoroutineContext().ensureActive()
        return XtreamJsonParser.parseSeriesInfo(raw)
    }

    suspend fun fetchShortEpg(
        serverUrl: String,
        username: String,
        password: String,
        streamId: String,
        limit: Int = 4,
        timeoutSeconds: Int = 10,
    ): List<XtreamShortEpgItemDto> = try {
        currentCoroutineContext().ensureActive()
        val raw = executeGet(
            buildApiUrl(
                serverUrl,
                username,
                password,
                action = "get_short_epg",
                extraParams = mapOf("stream_id" to streamId, "limit" to limit.toString()),
            ),
            timeoutSeconds,
        )
        currentCoroutineContext().ensureActive()
        XtreamJsonParser.parseShortEpg(raw)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyList()
    }

    internal suspend fun awaitCall(call: Call): Response {
        currentCoroutineContext().ensureActive()
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation {
                call.cancel()
            }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (continuation.isActive) {
                            SafeErrorHandler.logDiagnostic("XtreamApiService", "xtream_http_call", e)
                            continuation.resumeWithException(wrapNetworkException(e))
                        }
                    }

                    override fun onResponse(call: Call, response: Response) {
                        if (!continuation.isActive) {
                            response.close()
                            return
                        }
                        continuation.resume(response) { _, value, _ ->
                            value.close()
                        }
                    }
                },
            )
        }
    }

    private fun wrapNetworkException(e: IOException): XtreamNetworkException {
        if (e is XtreamNetworkException) return e
        val msg = e.message.orEmpty()
        val (kind, safeMsg) = when {
            e is UnknownHostException ->
                XtreamNetworkFailureKind.DNS to SafeErrorHandler.MSG_CONNECTION_FAILED
            e is SocketTimeoutException ||
                (e is InterruptedIOException && (msg.contains("timeout", true) || msg.contains("timed out", true))) ||
                msg.contains("timed out", true) || msg.contains("timeout", true) ->
                XtreamNetworkFailureKind.TIMEOUT to SafeErrorHandler.MSG_TIMEOUT
            e is SSLException ->
                XtreamNetworkFailureKind.TLS to SafeErrorHandler.MSG_CONNECTION_FAILED
            else ->
                XtreamNetworkFailureKind.CONNECT to SafeErrorHandler.MSG_CONNECTION_FAILED
        }
        return XtreamNetworkException(
            kind = kind,
            rootCauseType = e::class.java.simpleName.ifBlank { "IOException" },
            message = safeMsg,
        )
    }

    private suspend fun <T> executeGetStream(
        url: String,
        timeoutSeconds: Int,
        consume: (Reader) -> T,
    ): T {
        currentCoroutineContext().ensureActive()
        val request = Request.Builder()
            .url(url)
            .get()
            .build()
        try {
            awaitCall(clientWithTimeout(timeoutSeconds).newCall(request)).use { response ->
                currentCoroutineContext().ensureActive()
                if (!response.isSuccessful) {
                    SafeErrorHandler.logDiagnostic("XtreamApiService", "xtream_stream_http", null, httpCodeOverride = response.code)
                    throw XtreamHttpException(response.code)
                }
                val body = response.body ?: throw XtreamParseException("Empty response from server")
                return BufferedReader(body.charStream(), 16 * 1024).use { reader ->
                    reader.mark(STREAM_PEEK_MARK_LIMIT)
                    var hasNonWhitespace = false
                    var readCount = 0
                    while (readCount < STREAM_PEEK_READ_LIMIT) {
                        val ch = reader.read()
                        if (ch == -1) break
                        readCount++
                        if (!ch.toChar().isWhitespace()) {
                            hasNonWhitespace = true
                            break
                        }
                    }
                    if (!hasNonWhitespace && readCount < STREAM_PEEK_READ_LIMIT) {
                        throw XtreamParseException("Server returned an empty payload")
                    }
                    reader.reset()
                    currentCoroutineContext().ensureActive()
                    consume(reader)
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: XtreamHttpException) {
            throw e
        } catch (e: XtreamParseException) {
            throw e
        } catch (e: XtreamNetworkException) {
            throw e
        } catch (e: IOException) {
            SafeErrorHandler.logDiagnostic("XtreamApiService", "xtream_stream_io", e)
            throw wrapNetworkException(e)
        }
    }

    private suspend fun executeGet(url: String, timeoutSeconds: Int): String {
        currentCoroutineContext().ensureActive()
        val request = Request.Builder()
            .url(url)
            .get()
            .build()
        try {
            awaitCall(clientWithTimeout(timeoutSeconds).newCall(request)).use { response ->
                currentCoroutineContext().ensureActive()
                if (!response.isSuccessful) {
                    SafeErrorHandler.logDiagnostic("XtreamApiService", "xtream_get_http", null, httpCodeOverride = response.code)
                    throw XtreamHttpException(response.code)
                }
                val body = response.body?.string() ?: throw XtreamParseException("Empty response from server")
                if (body.isBlank()) throw XtreamParseException("Server returned an empty payload")
                return body
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: XtreamHttpException) {
            throw e
        } catch (e: XtreamParseException) {
            throw e
        } catch (e: XtreamNetworkException) {
            throw e
        } catch (e: IOException) {
            SafeErrorHandler.logDiagnostic("XtreamApiService", "xtream_get_io", e)
            throw wrapNetworkException(e)
        }
    }

    companion object {
        private const val STREAM_PEEK_MARK_LIMIT = 2048
        private const val STREAM_PEEK_READ_LIMIT = 1024
    }
}

data class XtreamStreamCandidate(
    val url: String,
    val explicitExtension: String?,
    val forceAutoSniff: Boolean = false,
)

/**
 * Pure URL builder and fallback candidate resolver for Xtream Codes streams.
 *
 * Key behavior:
 * - Safely percent-encodes username, password, and streamId via OkHttp's HttpUrl.Builder
 *   so special characters in credentials never break playback URLs.
 * - Uses canonical Xtream endpoints (`/live/`, `/movie/`, `/series/`) as primary instead of
 *   unconditionally letting `direct_source` override playback (many panels populate `direct_source`
 *   with internal origin/IP-locked/broken URLs), while keeping valid `direct_source` as a candidate.
 * - Respects provider `allowed_output_formats` order and produces alternate extension + auto-sniff
 *   candidates for runtime fallback without changing DB schema.
 */
object XtreamUrlBuilder {

    fun normalizeServerUrl(rawInput: String): String {
        val trimmed = rawInput.trim()
        require(trimmed.isNotBlank()) { "يرجى إدخال رابط السيرفر." }
        require(
            trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true),
        ) {
            "يجب أن يبدأ رابط السيرفر بـ http:// أو https://"
        }

        val parsed = trimmed.toHttpUrlOrNull()
            ?: throw IllegalArgumentException(SafeErrorHandler.MSG_INVALID_INPUT_URL)

        val cleanPath = parsed.encodedPath
            .replace(Regex("/(player_api\\.php|get\\.php|xmltv\\.php).*$", RegexOption.IGNORE_CASE), "")
            .trimEnd('/')

        val defaultPort = (parsed.scheme == "http" && parsed.port == 80) ||
            (parsed.scheme == "https" && parsed.port == 443)
        val portPart = if (defaultPort) "" else ":${parsed.port}"
        return "${parsed.scheme}://${parsed.host}$portPart$cleanPath"
    }

    private fun buildPathUrl(
        serverUrl: String,
        section: String,
        username: String,
        password: String,
        itemId: String,
        extension: String?,
    ): String? {
        val base = runCatching { normalizeServerUrl(serverUrl) }.getOrNull() ?: return null
        val parsed = base.toHttpUrlOrNull() ?: return null
        val cleanId = itemId.trim()
        if (cleanId.isEmpty()) return null
        val cleanExt = extension?.trim()?.trimStart('.')?.lowercase()?.takeIf { it.isNotEmpty() }
        val leaf = if (cleanExt != null) "$cleanId.$cleanExt" else cleanId
        return parsed.newBuilder()
            .addPathSegment(section)
            .addPathSegment(username)
            .addPathSegment(password)
            .addPathSegment(leaf)
            .build()
            .toString()
    }

    private fun validHttpUrlOrNull(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (!trimmed.startsWith("http://", true) && !trimmed.startsWith("https://", true)) {
            return null
        }
        return trimmed.toHttpUrlOrNull()?.toString() ?: trimmed
    }

    fun buildLiveStreamUrl(
        serverUrl: String,
        username: String,
        password: String,
        streamId: String,
        allowedFormats: List<String>,
        directSource: String? = null,
    ): String {
        val primaryExt = pickPrimaryLiveExtension(allowedFormats)
        return buildPathUrl(serverUrl, "live", username, password, streamId, primaryExt)
            ?: validHttpUrlOrNull(directSource)
            ?: "${normalizeServerUrl(serverUrl)}/live/$username/$password/$streamId.$primaryExt"
    }

    fun buildVodStreamUrl(
        serverUrl: String,
        username: String,
        password: String,
        streamId: String,
        containerExtension: String?,
        directSource: String? = null,
    ): String {
        val ext = containerExtension?.trim()?.trimStart('.')?.takeIf { it.isNotBlank() } ?: "mp4"
        return buildPathUrl(serverUrl, "movie", username, password, streamId, ext)
            ?: validHttpUrlOrNull(directSource)
            ?: "${normalizeServerUrl(serverUrl)}/movie/$username/$password/$streamId.$ext"
    }

    fun buildSeriesStreamUrl(
        serverUrl: String,
        username: String,
        password: String,
        episodeId: String,
        containerExtension: String?,
        directSource: String? = null,
    ): String {
        val ext = containerExtension?.trim()?.trimStart('.')?.takeIf { it.isNotBlank() } ?: "mp4"
        return buildPathUrl(serverUrl, "series", username, password, episodeId, ext)
            ?: validHttpUrlOrNull(directSource)
            ?: "${normalizeServerUrl(serverUrl)}/series/$username/$password/$episodeId.$ext"
    }

    fun buildLiveStreamCandidates(
        serverUrl: String,
        username: String,
        password: String,
        streamId: String,
        allowedFormats: List<String>,
        directSource: String? = null,
        storedPrimaryUrl: String? = null,
    ): List<XtreamStreamCandidate> {
        val result = mutableListOf<XtreamStreamCandidate>()
        val seen = HashSet<String>()

        fun addCandidate(url: String?, ext: String?, autoSniff: Boolean = false) {
            val clean = url?.trim()?.takeIf { it.isNotBlank() } ?: return
            val key = "$clean|${if (autoSniff) "AUTO" else ext.orEmpty()}"
            if (seen.add(key)) {
                result += XtreamStreamCandidate(clean, ext, forceAutoSniff = autoSniff)
            }
        }

        val primaryUrl = storedPrimaryUrl?.takeIf { it.isNotBlank() }
        val primaryExtFromUrl = primaryUrl?.let(::extractPathExtension)
        if (primaryUrl != null) {
            addCandidate(primaryUrl, primaryExtFromUrl, autoSniff = false)
            addCandidate(primaryUrl, null, autoSniff = true)
        }

        val orderedExts = orderedLiveExtensions(allowedFormats)
        for (ext in orderedExts) {
            val url = buildPathUrl(serverUrl, "live", username, password, streamId, ext)
            addCandidate(url, ext, autoSniff = false)
            addCandidate(url, null, autoSniff = true)
        }

        // Extensionless canonical Xtream live endpoint (works on panels rejecting .ts/.m3u8 suffix)
        val extensionless = buildPathUrl(serverUrl, "live", username, password, streamId, null)
        addCandidate(extensionless, null, autoSniff = true)

        // Direct source as last-resort candidate if canonical URLs fail
        validHttpUrlOrNull(directSource)?.let { ds ->
            val dsExt = extractPathExtension(ds)
            addCandidate(ds, dsExt, autoSniff = false)
            addCandidate(ds, null, autoSniff = true)
        }

        return result
    }

    fun buildVodOrSeriesCandidates(
        isSeries: Boolean,
        serverUrl: String,
        username: String,
        password: String,
        externalId: String,
        containerExtension: String?,
        directSource: String? = null,
        storedPrimaryUrl: String? = null,
    ): List<XtreamStreamCandidate> {
        val section = if (isSeries) "series" else "movie"
        val result = mutableListOf<XtreamStreamCandidate>()
        val seen = HashSet<String>()

        fun addCandidate(url: String?, ext: String?, autoSniff: Boolean = false) {
            val clean = url?.trim()?.takeIf { it.isNotBlank() } ?: return
            val key = "$clean|${if (autoSniff) "AUTO" else ext.orEmpty()}"
            if (seen.add(key)) {
                result += XtreamStreamCandidate(clean, ext, forceAutoSniff = autoSniff)
            }
        }

        val cleanDeclaredExt = containerExtension?.trim()?.trimStart('.')?.lowercase()?.takeIf { it.isNotBlank() }
        val primaryUrl = storedPrimaryUrl?.takeIf { it.isNotBlank() }
        if (primaryUrl != null) {
            val urlExt = extractPathExtension(primaryUrl) ?: cleanDeclaredExt
            addCandidate(primaryUrl, urlExt, autoSniff = false)
            addCandidate(primaryUrl, null, autoSniff = true)
        }

        val extCandidates = buildList {
            if (cleanDeclaredExt != null) add(cleanDeclaredExt)
            add("mp4")
            add("mkv")
            add("m3u8")
            add("ts")
        }.distinct()

        for (ext in extCandidates) {
            val canonical = buildPathUrl(serverUrl, section, username, password, externalId, ext)
            addCandidate(canonical, ext, autoSniff = false)
            addCandidate(canonical, null, autoSniff = true)
        }

        val extensionless = buildPathUrl(serverUrl, section, username, password, externalId, null)
        addCandidate(extensionless, null, autoSniff = true)

        validHttpUrlOrNull(directSource)?.let { ds ->
            val dsExt = extractPathExtension(ds) ?: cleanDeclaredExt
            addCandidate(ds, dsExt, autoSniff = false)
            addCandidate(ds, null, autoSniff = true)
        }

        return result
    }

    internal fun pickPrimaryLiveExtension(allowedFormats: List<String>): String {
        val normalized = allowedFormats.map { it.trim().lowercase().trimStart('.') }
        for (fmt in normalized) {
            if (fmt == "m3u8" || fmt == "ts") return fmt
        }
        return "ts"
    }

    private fun orderedLiveExtensions(allowedFormats: List<String>): List<String> {
        val normalized = allowedFormats.map { it.trim().lowercase().trimStart('.') }
        val list = mutableListOf<String>()
        for (fmt in normalized) {
            if ((fmt == "m3u8" || fmt == "ts") && fmt !in list) {
                list += fmt
            }
        }
        if ("m3u8" !in list) list += "m3u8"
        if ("ts" !in list) list += "ts"
        return list
    }

    private fun extractPathExtension(url: String): String? {
        val path = url.toHttpUrlOrNull()?.encodedPath ?: url.substringBefore('?').substringBefore('#')
        val last = path.substringAfterLast('/', "")
        if (!last.contains('.')) return null
        return last.substringAfterLast('.', "").lowercase().takeIf { it.matches(Regex("[a-z0-9]{1,8}")) }
    }
}
