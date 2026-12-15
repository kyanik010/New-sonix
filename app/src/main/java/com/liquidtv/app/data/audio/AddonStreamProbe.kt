package com.liquidtv.app.data.audio

import com.liquidtv.app.data.remote.StremioStreamItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.net.URI
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

enum class AddonStreamSourceKind(
    val label: String,
    val isProxy: Boolean,
    val baseOrder: Int,
) {
    CLEAN("Clean", isProxy = false, baseOrder = 0),
    V2("V2", isProxy = false, baseOrder = 1),
    PLAY3("Play3", isProxy = false, baseOrder = 2),
    OTHER("Direct", isProxy = false, baseOrder = 3),
    NO_FREEZE("NoFreeze", isProxy = true, baseOrder = 4),
    PROXY("Proxy", isProxy = true, baseOrder = 5),
}

enum class AddonProbeFailureStage(val label: String) {
    NONE("none"),
    URL_VALIDATION("url_validation"),
    MANIFEST("manifest"),
    VARIANT("variant"),
    KEY("key"),
    SEGMENT("segment"),
    DIRECT_MEDIA("direct_media"),
}

enum class AddonStreamProbeVerdict(val priorityTier: Int, val isPlayable: Boolean) {
    VERIFIED_AUDIO(0, isPlayable = true),
    MANIFEST_OK_UNCONFIRMED(1, isPlayable = true),
    UNPROBED(2, isPlayable = true),
    TIMEOUT(3, isPlayable = false),
    NETWORK_ERROR(4, isPlayable = false),
    HTTP_ERROR(5, isPlayable = false),
    INVALID_MANIFEST(6, isPlayable = false),
    NO_AUDIO_TRACK(7, isPlayable = false),
}

data class AddonStreamProbeResult(
    val item: StremioStreamItem,
    val kind: AddonStreamSourceKind,
    val verdict: AddonStreamProbeVerdict,
    val httpCode: Int? = null,
    val ttfbMs: Long = Long.MAX_VALUE,
    val totalProbeMs: Long = Long.MAX_VALUE,
    val hasHeaders: Boolean = false,
    val audioCodecHint: String? = null,
    val detail: String = "",
    val detectedExtension: String? = null,
    val failureStage: AddonProbeFailureStage = AddonProbeFailureStage.NONE,
)

data class AddonStreamEvaluationOutcome(
    val orderedResults: List<AddonStreamProbeResult>,
    val failureMessageAr: String? = null,
    val diagnosticSummary: String = "",
)

interface AddonStreamProbe {
    suspend fun evaluateAndOrder(items: List<StremioStreamItem>): AddonStreamEvaluationOutcome

    companion object {
        fun classifySourceKind(item: StremioStreamItem): AddonStreamSourceKind {
            val n = item.name.trim().lowercase(Locale.ROOT)
            val t = item.title.trim().lowercase(Locale.ROOT)
            val u = item.url.trim().lowercase(Locale.ROOT)
            return when {
                n == "proxy" ||
                    n.contains("(proxy)") ||
                    n.contains("[proxy]") ||
                    t.contains("(proxy)") ||
                    t.contains("[proxy]") ||
                    u.contains("/proxy/") ->
                    AddonStreamSourceKind.PROXY
                n == "v2" ||
                    n.contains("(v2)") ||
                    n.contains("[v2]") ||
                    t.contains("(v2)") ||
                    t.contains("[v2]") ||
                    t.contains("al yawm (v2)") ||
                    u.contains("/v2/") ->
                    AddonStreamSourceKind.V2
                n == "play3" ||
                    n.contains("(play3)") ||
                    n.contains("[play3]") ||
                    t.contains("(play3)") ||
                    t.contains("[play3]") ||
                    t.contains("al yawm (play3)") ||
                    u.contains("/live2/play3/") ||
                    u.contains("/play3/") ->
                    AddonStreamSourceKind.PLAY3
                n == "nofreeze" ||
                    n == "no-freeze" ||
                    n == "no freeze" ||
                    n.contains("(nofreeze)") ||
                    n.contains("no-freeze") ||
                    t.contains("no-freeze") ||
                    t.contains("(nofreeze)") ||
                    t.contains("[nofreeze]") ||
                    t.contains("nofreeze") ||
                    u.contains("/live/manifest.m3u8") ->
                    AddonStreamSourceKind.NO_FREEZE
                n == "clean" ||
                    t.contains("(clean)") ||
                    t.contains("[clean]") ||
                    (n == "vavoo" && u.contains("/hls/")) ->
                    AddonStreamSourceKind.CLEAN
                else -> AddonStreamSourceKind.OTHER
            }
        }

        fun rankResults(results: List<AddonStreamProbeResult>): List<AddonStreamProbeResult> =
            results.sortedWith(
                compareBy<AddonStreamProbeResult> { it.verdict.priorityTier }
                    .thenBy { if (it.kind.isProxy) 1 else 0 }
                    .thenBy { if (it.hasHeaders || it.kind.isProxy) 0 else 1 }
                    .thenBy { it.totalProbeMs }
                    .thenBy { it.ttfbMs }
                    .thenBy { it.kind.baseOrder },
            )
    }
}

/**
 * Pure static-but-smart fallback ordering without performing network probes.
 */
object NoOpAddonStreamProbe : AddonStreamProbe {
    override suspend fun evaluateAndOrder(items: List<StremioStreamItem>): AddonStreamEvaluationOutcome {
        val allowedItems = AddonAudioSourcePolicy.filterAllowedStreamItems(items)
        if (allowedItems.isEmpty()) {
            return AddonStreamEvaluationOutcome(
                orderedResults = emptyList(),
                failureMessageAr = AddonAudioSourcePolicy.NO_ALLOWED_SOURCES_ERROR_AR,
                diagnosticSummary = "probe=noop;allowed=0",
            )
        }
        val results = allowedItems.map { item ->
            val kind = AddonStreamProbe.classifySourceKind(item)
            AddonStreamProbeResult(
                item = item,
                kind = kind,
                verdict = AddonStreamProbeVerdict.UNPROBED,
                totalProbeMs = kind.baseOrder.toLong(),
                hasHeaders = item.headers.isNotEmpty(),
            )
        }
        return AddonStreamEvaluationOutcome(
            orderedResults = AddonStreamProbe.rankResults(results),
            failureMessageAr = null,
            diagnosticSummary = "probe=noop",
        )
    }
}

/**
 * Probes HLS manifests and initial MPEG-TS / audio bytes in parallel within a tight deadline,
 * rejecting fake 200 HTML/error responses and video-only streams lacking audio tracks, and
 * prioritizing fast direct playable sources over slower proxy relays.
 */
@Singleton
class OkHttpAddonStreamProbe internal constructor(
    private val okHttpClient: OkHttpClient,
    private val allowLoopbackForTesting: Boolean,
    private val probeBudgetMs: Long,
) : AddonStreamProbe {

    @Inject
    constructor(okHttpClient: OkHttpClient) : this(
        okHttpClient = okHttpClient,
        allowLoopbackForTesting = false,
        probeBudgetMs = DEFAULT_PROBE_BUDGET_MS,
    )

    private val probeBaseClient: OkHttpClient by lazy {
        okHttpClient.newBuilder()
            .cookieJar(CookieJar.NO_COOKIES)
            .connectTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .callTimeout(CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private fun newCandidateClient(candidateCookieJar: AudioHttpHeaderPolicy.ScopedAudioCookieJar): OkHttpClient =
        probeBaseClient.newBuilder()
            .cookieJar(candidateCookieJar)
            .addInterceptor(
                AudioHttpHeaderPolicy.SafeRedirectInterceptor(
                    allowLoopbackForTesting = allowLoopbackForTesting,
                    scopedCookieJar = candidateCookieJar,
                ),
            )
            .build()

    override suspend fun evaluateAndOrder(items: List<StremioStreamItem>): AddonStreamEvaluationOutcome {
        val allowedItems = AddonAudioSourcePolicy.filterAllowedStreamItems(items)
        if (allowedItems.isEmpty()) {
            val msg = if (items.isEmpty()) {
                "لا توجد مسارات بث متاحة"
            } else {
                AddonAudioSourcePolicy.NO_ALLOWED_SOURCES_ERROR_AR
            }
            return AddonStreamEvaluationOutcome(emptyList(), msg, diagnosticSummary = "allowed=0")
        }

        val initial = allowedItems.map { item ->
            AddonStreamProbeResult(
                item = item,
                kind = AddonStreamProbe.classifySourceKind(item),
                verdict = AddonStreamProbeVerdict.TIMEOUT,
                hasHeaders = item.headers.isNotEmpty(),
                detail = "budget_timeout",
            )
        }.toMutableList()

        coroutineScope {
            val jobs = allowedItems.mapIndexed { idx, item ->
                async {
                    idx to runCatching { probeSingle(item) }.getOrElse { err ->
                        if (err is CancellationException) throw err
                        val kind = AddonStreamProbe.classifySourceKind(item)
                        val verdict = when {
                            err is SocketTimeoutException -> AddonStreamProbeVerdict.TIMEOUT
                            err is IOException -> AddonStreamProbeVerdict.NETWORK_ERROR
                            else -> AddonStreamProbeVerdict.NETWORK_ERROR
                        }
                        AddonStreamProbeResult(
                            item = item,
                            kind = kind,
                            verdict = verdict,
                            hasHeaders = item.headers.isNotEmpty(),
                            detail = err.javaClass.simpleName,
                        )
                    }
                }
            }

            withTimeoutOrNull(probeBudgetMs) {
                var remaining = jobs.toMutableList()
                var directAudioReadyAtMs: Long? = null
                val directTotal = allowedItems.count { !AddonStreamProbe.classifySourceKind(it).isProxy }
                var directCompleted = 0

                while (remaining.isNotEmpty()) {
                    val waitGraceMs = if (directAudioReadyAtMs != null) {
                        val elapsed = System.currentTimeMillis() - directAudioReadyAtMs
                        (DIRECT_GRACE_AFTER_AUDIO_MS - elapsed).coerceAtLeast(1L)
                    } else {
                        probeBudgetMs
                    }

                    val completed: Pair<Int, AddonStreamProbeResult>? = select {
                        remaining.forEach { d ->
                            d.onAwait { res ->
                                remaining.remove(d)
                                res
                            }
                        }
                        if (directAudioReadyAtMs != null) {
                            onTimeout(waitGraceMs) { null }
                        }
                    }

                    if (completed == null) {
                        // Grace window after first verified direct audio expired; stop waiting on slow relays.
                        break
                    }

                    val (idx, result) = completed
                    initial[idx] = result
                    if (!result.kind.isProxy) {
                        directCompleted++
                        if (result.verdict == AddonStreamProbeVerdict.VERIFIED_AUDIO && directAudioReadyAtMs == null) {
                            directAudioReadyAtMs = System.currentTimeMillis()
                        }
                    }

                    val hasVerifiedDirect = initial.any {
                        !it.kind.isProxy && it.verdict == AddonStreamProbeVerdict.VERIFIED_AUDIO
                    }
                    if (hasVerifiedDirect && directCompleted >= directTotal) {
                        // All direct candidates have answered and at least one verified audio works.
                        break
                    }
                }
            }

            jobs.forEach { if (it.isActive) it.cancel() }
        }

        val ranked = AddonStreamProbe.rankResults(initial)
        val playable = ranked.filter { it.verdict.isPlayable }
        val summary = ranked.joinToString("; ") { r ->
            "${r.kind.label}:${r.verdict.name}(stage=${r.failureStage.label},http=${r.httpCode ?: "-"},ms=${if (r.totalProbeMs == Long.MAX_VALUE) -1 else r.totalProbeMs})"
        }

        val failureMsg = if (playable.isEmpty()) {
            summarizeAllFailedMessage(ranked)
        } else {
            null
        }

        return AddonStreamEvaluationOutcome(
            orderedResults = ranked,
            failureMessageAr = failureMsg,
            diagnosticSummary = summary,
        )
    }

    private suspend fun probeSingle(item: StremioStreamItem): AddonStreamProbeResult {
        val kind = AddonStreamProbe.classifySourceKind(item)
        val startedMs = System.currentTimeMillis()
        val normalizedHeaders = AudioHttpHeaderPolicy.normalizeHeaders(item.headers)
        val hasHeaders = normalizedHeaders.isNotEmpty()

        if (!allowLoopbackForTesting) {
            try {
                AudioNetworkSecurityValidator.assertSafeUrl(item.url)
            } catch (sec: Exception) {
                return AddonStreamProbeResult(
                    item = item,
                    kind = kind,
                    verdict = AddonStreamProbeVerdict.NETWORK_ERROR,
                    totalProbeMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L),
                    hasHeaders = hasHeaders,
                    detail = sec.javaClass.simpleName,
                    failureStage = AddonProbeFailureStage.URL_VALIDATION,
                )
            }
        }

        // Strict per-candidate cookie & redirect isolation (never shared with other candidates)
        val candidateCookieJar = AudioHttpHeaderPolicy.ScopedAudioCookieJar()
        val candidateClient = newCandidateClient(candidateCookieJar)
        try {
            val firstResp = executeGet(
                client = candidateClient,
                url = item.url,
                originUrl = item.url,
                headers = normalizedHeaders,
                maxBytes = MAX_PLAYLIST_BYTES,
                rangeHeader = null,
            )
            val ttfbMs = firstResp.ttfbMs
            if (firstResp.error != null) {
                val verdict = if (firstResp.error is SocketTimeoutException) {
                    AddonStreamProbeVerdict.TIMEOUT
                } else {
                    AddonStreamProbeVerdict.NETWORK_ERROR
                }
                return AddonStreamProbeResult(
                    item = item,
                    kind = kind,
                    verdict = verdict,
                    ttfbMs = ttfbMs,
                    totalProbeMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L),
                    hasHeaders = hasHeaders,
                    detail = firstResp.error.javaClass.simpleName,
                    failureStage = AddonProbeFailureStage.MANIFEST,
                )
            }

            if (firstResp.httpCode !in 200..299) {
                return AddonStreamProbeResult(
                    item = item,
                    kind = kind,
                    verdict = AddonStreamProbeVerdict.HTTP_ERROR,
                    httpCode = firstResp.httpCode,
                    ttfbMs = ttfbMs,
                    totalProbeMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L),
                    hasHeaders = hasHeaders,
                    detail = "http_${firstResp.httpCode}",
                    failureStage = AddonProbeFailureStage.MANIFEST,
                )
            }

            val contentType = firstResp.contentType.lowercase(Locale.ROOT)
            val bytes = firstResp.bytes
            if (bytes.isEmpty()) {
                return AddonStreamProbeResult(
                    item = item,
                    kind = kind,
                    verdict = AddonStreamProbeVerdict.INVALID_MANIFEST,
                    httpCode = firstResp.httpCode,
                    ttfbMs = ttfbMs,
                    totalProbeMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L),
                    hasHeaders = hasHeaders,
                    detail = "empty_body",
                    failureStage = AddonProbeFailureStage.MANIFEST,
                )
            }

            // Reject HTTP 200 HTML/JSON error pages disguised as stream responses.
            val textPreview = bytes.toString(Charsets.UTF_8).trimStart('\uFEFF', ' ', '\t', '\r', '\n')
            if (looksLikeHtmlOrJsonError(textPreview, contentType)) {
                return AddonStreamProbeResult(
                    item = item,
                    kind = kind,
                    verdict = AddonStreamProbeVerdict.INVALID_MANIFEST,
                    httpCode = firstResp.httpCode,
                    ttfbMs = ttfbMs,
                    totalProbeMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L),
                    hasHeaders = hasHeaders,
                    detail = "html_or_json_on_200",
                    failureStage = AddonProbeFailureStage.MANIFEST,
                )
            }

            // Case 1: HLS playlist (#EXTM3U)
            if (textPreview.startsWith("#EXTM3U", ignoreCase = true)) {
                val hlsCheck = inspectHlsPlaylist(
                    client = candidateClient,
                    originUrl = item.url,
                    baseUrl = firstResp.finalUrl ?: item.url,
                    playlistText = textPreview,
                    headers = normalizedHeaders,
                    depth = 0,
                )
                return AddonStreamProbeResult(
                    item = item,
                    kind = kind,
                    verdict = hlsCheck.verdict,
                    httpCode = hlsCheck.httpCode ?: firstResp.httpCode,
                    ttfbMs = ttfbMs,
                    totalProbeMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L),
                    hasHeaders = hasHeaders,
                    audioCodecHint = hlsCheck.audioCodecHint,
                    detail = hlsCheck.detail,
                    detectedExtension = "m3u8",
                    failureStage = hlsCheck.stage,
                )
            }

            // Case 2: Raw MPEG-TS / ADTS / MP3 stream
            val binaryInspection = MediaStreamAudioInspector.inspectSegmentBytes(bytes)
            val verdict = when (binaryInspection.kind) {
                SegmentAudioStatus.AUDIO_CONFIRMED -> AddonStreamProbeVerdict.VERIFIED_AUDIO
                SegmentAudioStatus.VIDEO_ONLY_NO_AUDIO -> AddonStreamProbeVerdict.NO_AUDIO_TRACK
                SegmentAudioStatus.UNKNOWN_MEDIA -> AddonStreamProbeVerdict.MANIFEST_OK_UNCONFIRMED
                SegmentAudioStatus.NOT_MEDIA -> AddonStreamProbeVerdict.INVALID_MANIFEST
            }
            val stage = if (verdict.isPlayable) AddonProbeFailureStage.NONE else AddonProbeFailureStage.DIRECT_MEDIA
            val inferredExt = inferBinaryExtension(binaryInspection, contentType, firstResp.finalUrl ?: item.url)
            return AddonStreamProbeResult(
                item = item,
                kind = kind,
                verdict = verdict,
                httpCode = firstResp.httpCode,
                ttfbMs = ttfbMs,
                totalProbeMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L),
                hasHeaders = hasHeaders,
                audioCodecHint = binaryInspection.codecHint,
                detail = binaryInspection.detail,
                detectedExtension = inferredExt,
                failureStage = stage,
            )
        } finally {
            candidateCookieJar.clear()
        }
    }

    private fun inferBinaryExtension(
        inspection: SegmentAudioInspection,
        contentType: String,
        url: String,
    ): String? {
        val detail = inspection.detail.lowercase(Locale.ROOT)
        val codec = inspection.codecHint.orEmpty().lowercase(Locale.ROOT)
        return when {
            detail.startsWith("pmt_") || detail.startsWith("ts_") || contentType.contains("mp2t") -> "ts"
            codec.contains("mp3") || contentType.contains("audio/mpeg") -> "mp3"
            codec == "aac-adts" || contentType.contains("audio/aac") -> "aac"
            url.substringBefore('?').endsWith(".ts", ignoreCase = true) -> "ts"
            url.substringBefore('?').endsWith(".aac", ignoreCase = true) -> "aac"
            url.substringBefore('?').endsWith(".mp3", ignoreCase = true) -> "mp3"
            else -> null
        }
    }

    private data class HlsCheckResult(
        val verdict: AddonStreamProbeVerdict,
        val httpCode: Int? = null,
        val audioCodecHint: String? = null,
        val detail: String = "",
        val stage: AddonProbeFailureStage = AddonProbeFailureStage.NONE,
    )

    private data class HlsAudioRenditionCandidate(
        val resolvedUrl: String,
        val isDefault: Boolean,
        val isAutoSelect: Boolean,
    )

    private data class HlsVariantCandidate(
        val resolvedUrl: String,
        val hasAudioHint: Boolean,
    )

    private fun pickBetterHlsFailure(current: HlsCheckResult?, candidate: HlsCheckResult): HlsCheckResult {
        if (current == null) return candidate
        if (candidate.stage == AddonProbeFailureStage.KEY && current.stage != AddonProbeFailureStage.KEY) {
            return candidate
        }
        val candAuth = candidate.httpCode == 401 || candidate.httpCode == 403
        val currAuth = current.httpCode == 401 || current.httpCode == 403
        if (candAuth && !currAuth) return candidate
        if (currAuth && !candAuth) return current
        return if (candidate.verdict.priorityTier < current.verdict.priorityTier) candidate else current
    }

    private suspend fun inspectHlsPlaylist(
        client: OkHttpClient,
        originUrl: String,
        baseUrl: String,
        playlistText: String,
        headers: Map<String, String>,
        depth: Int,
    ): HlsCheckResult {
        if (depth > 2) {
            return HlsCheckResult(
                verdict = AddonStreamProbeVerdict.INVALID_MANIFEST,
                detail = "hls_depth_exceeded",
                stage = if (depth == 0) AddonProbeFailureStage.MANIFEST else AddonProbeFailureStage.VARIANT,
            )
        }

        val lines = playlistText.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()

        // Master playlist: explore all suitable #EXT-X-MEDIA TYPE=AUDIO renditions (DEFAULT/AUTOSELECT first).
        val audioRenditions = lines.mapNotNull { line ->
            if (line.startsWith("#EXT-X-MEDIA:", ignoreCase = true) &&
                line.contains("TYPE=AUDIO", ignoreCase = true)
            ) {
                val uri = extractQuotedAttr(line, "URI") ?: return@mapNotNull null
                HlsAudioRenditionCandidate(
                    resolvedUrl = resolveRelativeUrl(baseUrl, uri),
                    isDefault = extractAttr(line, "DEFAULT").equals("YES", ignoreCase = true),
                    isAutoSelect = extractAttr(line, "AUTOSELECT").equals("YES", ignoreCase = true),
                )
            } else {
                null
            }
        }
            .sortedWith(
                compareByDescending<HlsAudioRenditionCandidate> { it.isDefault }
                    .thenByDescending { it.isAutoSelect },
            )
            .distinctBy { it.resolvedUrl }
            .take(MAX_HLS_AUDIO_RENDITIONS)

        var bestAudioUnconfirmed: HlsCheckResult? = null
        var bestAudioFailure: HlsCheckResult? = null
        for (rendition in audioRenditions) {
            val sub = fetchAndInspectChildPlaylistOrSegment(
                client = client,
                originUrl = originUrl,
                url = rendition.resolvedUrl,
                headers = headers,
                depth = depth + 1,
            )
            when (sub.verdict) {
                AddonStreamProbeVerdict.VERIFIED_AUDIO -> return sub
                AddonStreamProbeVerdict.MANIFEST_OK_UNCONFIRMED -> {
                    if (bestAudioUnconfirmed == null) bestAudioUnconfirmed = sub
                }
                else -> bestAudioFailure = pickBetterHlsFailure(bestAudioFailure, sub)
            }
        }

        // Collect all #EXT-X-STREAM-INF variants (ignoring #EXT-X-I-FRAME-STREAM-INF).
        val variants = buildList {
            for (i in lines.indices) {
                val line = lines[i]
                if (line.startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) {
                    val uriLine = lines.drop(i + 1).firstOrNull { !it.startsWith("#") }
                    if (!uriLine.isNullOrBlank()) {
                        val codecs = extractQuotedAttr(line, "CODECS").orEmpty().lowercase(Locale.ROOT)
                        val audioGroup = extractQuotedAttr(line, "AUDIO")
                        val hasAudioHint = audioGroup != null ||
                            codecs.contains("mp4a") ||
                            codecs.contains("ac-3") ||
                            codecs.contains("ec-3") ||
                            codecs.contains("opus") ||
                            codecs.contains("flac") ||
                            codecs.contains("mp3")
                        add(
                            HlsVariantCandidate(
                                resolvedUrl = resolveRelativeUrl(baseUrl, uriLine),
                                hasAudioHint = hasAudioHint,
                            ),
                        )
                    }
                }
            }
        }
            .sortedByDescending { it.hasAudioHint }
            .distinctBy { it.resolvedUrl }
            .take(MAX_HLS_VARIANTS)

        val hasMasterTags = audioRenditions.isNotEmpty() ||
            lines.any { it.startsWith("#EXT-X-STREAM-INF", ignoreCase = true) }

        if (hasMasterTags) {
            if (bestAudioUnconfirmed != null && variants.isEmpty()) {
                return bestAudioUnconfirmed
            }

            var bestVariantUnconfirmed: HlsCheckResult? = null
            var bestVariantFailure: HlsCheckResult? = null
            for (variant in variants) {
                val sub = fetchAndInspectChildPlaylistOrSegment(
                    client = client,
                    originUrl = originUrl,
                    url = variant.resolvedUrl,
                    headers = headers,
                    depth = depth + 1,
                )
                when (sub.verdict) {
                    AddonStreamProbeVerdict.VERIFIED_AUDIO -> return sub
                    AddonStreamProbeVerdict.MANIFEST_OK_UNCONFIRMED -> {
                        if (bestVariantUnconfirmed == null) {
                            bestVariantUnconfirmed = sub
                        }
                    }
                    else -> bestVariantFailure = pickBetterHlsFailure(bestVariantFailure, sub)
                }
            }

            // Never let a video-only variant downgrade a valid separate audio rendition!
            if (bestAudioUnconfirmed != null) return bestAudioUnconfirmed
            if (bestVariantUnconfirmed != null) return bestVariantUnconfirmed

            if (variants.isEmpty() && audioRenditions.isEmpty()) {
                return HlsCheckResult(
                    verdict = AddonStreamProbeVerdict.INVALID_MANIFEST,
                    detail = "master_no_variant_uri",
                    stage = AddonProbeFailureStage.VARIANT,
                )
            }
            return listOfNotNull(bestAudioFailure, bestVariantFailure)
                .reduceOrNull { acc, next -> pickBetterHlsFailure(acc, next) }
                ?: HlsCheckResult(
                    verdict = AddonStreamProbeVerdict.MANIFEST_OK_UNCONFIRMED,
                    detail = "master_unconfirmed",
                    stage = AddonProbeFailureStage.NONE,
                )
        }

        // Media playlist: verify #EXT-X-KEY encryption key reachability & auth before segment inspection.
        var hasEncryptionKey = false
        val keyUris = lines.mapNotNull { line ->
            if (line.startsWith("#EXT-X-KEY:", ignoreCase = true)) {
                val method = extractAttr(line, "METHOD")
                if (method.equals("NONE", ignoreCase = true)) {
                    null
                } else {
                    hasEncryptionKey = true
                    extractQuotedAttr(line, "URI")
                }
            } else {
                null
            }
        }.distinct()

        for (keyUri in keyUris) {
            if (keyUri.startsWith("data:", ignoreCase = true)) continue
            val keyResult = probeHlsKeyUrl(
                client = client,
                originUrl = originUrl,
                targetUrl = resolveRelativeUrl(baseUrl, keyUri),
                headers = headers,
            )
            if (keyResult != null) {
                return keyResult
            }
        }

        // Media playlist: check #EXT-X-MAP init segment and first segments (trying second if first fails non-auth).
        val mapUri = lines.firstNotNullOfOrNull { line ->
            if (line.startsWith("#EXT-X-MAP:", ignoreCase = true)) extractQuotedAttr(line, "URI") else null
        }
        val mediaSegments = lines.filter { !it.startsWith("#") }.take(MAX_HLS_SEGMENTS_PER_PLAYLIST)
        val targets = if (mediaSegments.isNotEmpty()) {
            mediaSegments
        } else if (mapUri != null) {
            listOf(mapUri)
        } else {
            return HlsCheckResult(
                verdict = AddonStreamProbeVerdict.INVALID_MANIFEST,
                detail = "hls_no_segments",
                stage = if (depth == 0) AddonProbeFailureStage.MANIFEST else AddonProbeFailureStage.VARIANT,
            )
        }

        var lastSegResult: HlsCheckResult? = null
        for (targetSegment in targets) {
            val segResult = probeHlsSegmentUrl(
                client = client,
                originUrl = originUrl,
                targetUrl = resolveRelativeUrl(baseUrl, targetSegment),
                headers = headers,
                isEncrypted = hasEncryptionKey,
            )
            if (segResult.verdict == AddonStreamProbeVerdict.VERIFIED_AUDIO) {
                return segResult
            }
            if (segResult.verdict == AddonStreamProbeVerdict.MANIFEST_OK_UNCONFIRMED) {
                // If first media segment was encrypted or fMP4 moof without init moov and #EXT-X-MAP exists, inspect init map too.
                if (mapUri != null && targetSegment != mapUri) {
                    val mapResult = probeHlsSegmentUrl(
                        client = client,
                        originUrl = originUrl,
                        targetUrl = resolveRelativeUrl(baseUrl, mapUri),
                        headers = headers,
                        isEncrypted = false,
                    )
                    if (mapResult.verdict == AddonStreamProbeVerdict.VERIFIED_AUDIO ||
                        mapResult.verdict == AddonStreamProbeVerdict.NO_AUDIO_TRACK ||
                        (mapResult.verdict == AddonStreamProbeVerdict.HTTP_ERROR && mapResult.httpCode in setOf(401, 403))
                    ) {
                        return mapResult
                    }
                }
                return segResult
            }
            lastSegResult = segResult
            // Auth rejections apply to the playlist token; no need to probe additional segments.
            if (segResult.httpCode == 401 || segResult.httpCode == 403) {
                return segResult
            }
        }
        return lastSegResult ?: HlsCheckResult(
            verdict = AddonStreamProbeVerdict.MANIFEST_OK_UNCONFIRMED,
            detail = "hls_segments_unconfirmed",
            stage = AddonProbeFailureStage.NONE,
        )
    }

    /**
     * Probes an HLS encryption key (#EXT-X-KEY) URI.
     * Returns null when the key is reachable and non-empty binary; returns an explicit failure HlsCheckResult otherwise.
     */
    private suspend fun probeHlsKeyUrl(
        client: OkHttpClient,
        originUrl: String,
        targetUrl: String,
        headers: Map<String, String>,
    ): HlsCheckResult? {
        if (!allowLoopbackForTesting) {
            try {
                AudioNetworkSecurityValidator.assertSafeUrl(targetUrl)
            } catch (_: Exception) {
                return HlsCheckResult(
                    verdict = AddonStreamProbeVerdict.NETWORK_ERROR,
                    detail = "key_blocked",
                    stage = AddonProbeFailureStage.KEY,
                )
            }
        }

        val keyResp = executeGet(
            client = client,
            url = targetUrl,
            originUrl = originUrl,
            headers = headers,
            maxBytes = MAX_KEY_BYTES,
            rangeHeader = null,
        )
        if (keyResp.error != null) {
            val verdict = if (keyResp.error is SocketTimeoutException) {
                AddonStreamProbeVerdict.TIMEOUT
            } else {
                AddonStreamProbeVerdict.NETWORK_ERROR
            }
            return HlsCheckResult(
                verdict = verdict,
                detail = "key_${keyResp.error.javaClass.simpleName}",
                stage = AddonProbeFailureStage.KEY,
            )
        }
        if (keyResp.httpCode !in 200..299) {
            return HlsCheckResult(
                verdict = AddonStreamProbeVerdict.HTTP_ERROR,
                httpCode = keyResp.httpCode,
                detail = "key_http_${keyResp.httpCode}",
                stage = AddonProbeFailureStage.KEY,
            )
        }
        val ct = keyResp.contentType.lowercase(Locale.ROOT)
        val preview = keyResp.bytes.toString(Charsets.UTF_8).trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (keyResp.bytes.isEmpty() || looksLikeHtmlOrJsonError(preview, ct)) {
            return HlsCheckResult(
                verdict = AddonStreamProbeVerdict.INVALID_MANIFEST,
                httpCode = keyResp.httpCode,
                detail = "key_invalid_body",
                stage = AddonProbeFailureStage.KEY,
            )
        }
        return null
    }

    private suspend fun probeHlsSegmentUrl(
        client: OkHttpClient,
        originUrl: String,
        targetUrl: String,
        headers: Map<String, String>,
        isEncrypted: Boolean = false,
    ): HlsCheckResult {
        if (!allowLoopbackForTesting) {
            try {
                AudioNetworkSecurityValidator.assertSafeUrl(targetUrl)
            } catch (_: Exception) {
                return HlsCheckResult(
                    verdict = AddonStreamProbeVerdict.NETWORK_ERROR,
                    detail = "segment_blocked",
                    stage = AddonProbeFailureStage.SEGMENT,
                )
            }
        }

        var segResp = executeGet(
            client = client,
            url = targetUrl,
            originUrl = originUrl,
            headers = headers,
            maxBytes = SEGMENT_PROBE_BYTES,
            rangeHeader = "bytes=0-${SEGMENT_PROBE_BYTES - 1}",
        )
        // Some HLS CDNs reject Range headers (400/405/416/501); fall back cleanly to bounded GET without Range.
        if (segResp.error == null && segResp.httpCode in setOf(400, 405, 416, 501)) {
            segResp = executeGet(
                client = client,
                url = targetUrl,
                originUrl = originUrl,
                headers = headers,
                maxBytes = SEGMENT_PROBE_BYTES,
                rangeHeader = null,
            )
        }

        if (segResp.error != null) {
            // Hard network/SSL/connect failures at segment stage vs segment read timeout after HTTP 200 #EXTM3U.
            if (segResp.error is SocketTimeoutException) {
                return HlsCheckResult(
                    verdict = AddonStreamProbeVerdict.MANIFEST_OK_UNCONFIRMED,
                    httpCode = 200,
                    detail = "manifest_ok_seg_SocketTimeoutException",
                    stage = AddonProbeFailureStage.SEGMENT,
                )
            }
            return HlsCheckResult(
                verdict = AddonStreamProbeVerdict.NETWORK_ERROR,
                detail = "seg_${segResp.error.javaClass.simpleName}",
                stage = AddonProbeFailureStage.SEGMENT,
            )
        }
        if (segResp.httpCode !in 200..299 && segResp.httpCode != 206) {
            return HlsCheckResult(
                verdict = AddonStreamProbeVerdict.HTTP_ERROR,
                httpCode = segResp.httpCode,
                detail = "seg_http_${segResp.httpCode}",
                stage = AddonProbeFailureStage.SEGMENT,
            )
        }

        val ct = segResp.contentType.lowercase(Locale.ROOT)
        if (isEncrypted) {
            val preview = segResp.bytes.copyOfRange(0, minOf(segResp.bytes.size, 64))
                .toString(Charsets.UTF_8)
                .trimStart()
            if (segResp.bytes.isEmpty() || ct.contains("text/html") || ct.contains("application/json")) {
                return HlsCheckResult(
                    verdict = AddonStreamProbeVerdict.INVALID_MANIFEST,
                    httpCode = segResp.httpCode,
                    detail = if (segResp.bytes.isEmpty()) "empty_encrypted_segment" else "encrypted_seg_html_json",
                    stage = AddonProbeFailureStage.SEGMENT,
                )
            }
            if (looksLikeHtmlOrJsonError(preview, ct)) {
                return HlsCheckResult(
                    verdict = AddonStreamProbeVerdict.MANIFEST_OK_UNCONFIRMED,
                    httpCode = segResp.httpCode,
                    detail = "encrypted_segment_unconfirmed",
                    stage = AddonProbeFailureStage.NONE,
                )
            }
            return HlsCheckResult(
                verdict = AddonStreamProbeVerdict.MANIFEST_OK_UNCONFIRMED,
                httpCode = segResp.httpCode,
                detail = "encrypted_segment_ok",
                stage = AddonProbeFailureStage.NONE,
            )
        }

        val inspection = MediaStreamAudioInspector.inspectSegmentBytes(segResp.bytes)
        return when (inspection.kind) {
            SegmentAudioStatus.AUDIO_CONFIRMED -> HlsCheckResult(
                verdict = AddonStreamProbeVerdict.VERIFIED_AUDIO,
                httpCode = segResp.httpCode,
                audioCodecHint = inspection.codecHint,
                detail = inspection.detail,
                stage = AddonProbeFailureStage.NONE,
            )
            SegmentAudioStatus.VIDEO_ONLY_NO_AUDIO -> HlsCheckResult(
                verdict = AddonStreamProbeVerdict.NO_AUDIO_TRACK,
                httpCode = segResp.httpCode,
                detail = inspection.detail,
                stage = AddonProbeFailureStage.SEGMENT,
            )
            SegmentAudioStatus.UNKNOWN_MEDIA -> HlsCheckResult(
                verdict = AddonStreamProbeVerdict.MANIFEST_OK_UNCONFIRMED,
                httpCode = segResp.httpCode,
                detail = inspection.detail,
                stage = AddonProbeFailureStage.NONE,
            )
            SegmentAudioStatus.NOT_MEDIA -> HlsCheckResult(
                verdict = AddonStreamProbeVerdict.INVALID_MANIFEST,
                httpCode = segResp.httpCode,
                detail = inspection.detail,
                stage = AddonProbeFailureStage.SEGMENT,
            )
        }
    }

    private suspend fun fetchAndInspectChildPlaylistOrSegment(
        client: OkHttpClient,
        originUrl: String,
        url: String,
        headers: Map<String, String>,
        depth: Int,
    ): HlsCheckResult {
        if (!allowLoopbackForTesting) {
            try {
                AudioNetworkSecurityValidator.assertSafeUrl(url)
            } catch (_: Exception) {
                return HlsCheckResult(
                    verdict = AddonStreamProbeVerdict.NETWORK_ERROR,
                    detail = "child_blocked",
                    stage = AddonProbeFailureStage.VARIANT,
                )
            }
        }
        val resp = executeGet(
            client = client,
            url = url,
            originUrl = originUrl,
            headers = headers,
            maxBytes = MAX_PLAYLIST_BYTES,
            rangeHeader = null,
        )
        if (resp.error != null) {
            val verdict = if (resp.error is SocketTimeoutException) {
                AddonStreamProbeVerdict.TIMEOUT
            } else {
                AddonStreamProbeVerdict.NETWORK_ERROR
            }
            return HlsCheckResult(
                verdict = verdict,
                detail = "variant_${resp.error.javaClass.simpleName}",
                stage = AddonProbeFailureStage.VARIANT,
            )
        }
        if (resp.httpCode !in 200..299) {
            return HlsCheckResult(
                verdict = AddonStreamProbeVerdict.HTTP_ERROR,
                httpCode = resp.httpCode,
                detail = "child_http_${resp.httpCode}",
                stage = AddonProbeFailureStage.VARIANT,
            )
        }
        val text = resp.bytes.toString(Charsets.UTF_8).trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (looksLikeHtmlOrJsonError(text, resp.contentType.lowercase(Locale.ROOT))) {
            return HlsCheckResult(
                verdict = AddonStreamProbeVerdict.INVALID_MANIFEST,
                httpCode = resp.httpCode,
                detail = "child_html",
                stage = AddonProbeFailureStage.VARIANT,
            )
        }
        return if (text.startsWith("#EXTM3U", ignoreCase = true)) {
            inspectHlsPlaylist(client, originUrl, resp.finalUrl ?: url, text, headers, depth)
        } else {
            val inspection = MediaStreamAudioInspector.inspectSegmentBytes(resp.bytes)
            when (inspection.kind) {
                SegmentAudioStatus.AUDIO_CONFIRMED -> HlsCheckResult(AddonStreamProbeVerdict.VERIFIED_AUDIO, resp.httpCode, inspection.codecHint, inspection.detail)
                SegmentAudioStatus.VIDEO_ONLY_NO_AUDIO -> HlsCheckResult(AddonStreamProbeVerdict.NO_AUDIO_TRACK, resp.httpCode, detail = inspection.detail, stage = AddonProbeFailureStage.SEGMENT)
                SegmentAudioStatus.UNKNOWN_MEDIA -> HlsCheckResult(AddonStreamProbeVerdict.MANIFEST_OK_UNCONFIRMED, resp.httpCode, detail = inspection.detail)
                SegmentAudioStatus.NOT_MEDIA -> HlsCheckResult(AddonStreamProbeVerdict.INVALID_MANIFEST, resp.httpCode, detail = inspection.detail, stage = AddonProbeFailureStage.SEGMENT)
            }
        }
    }

    private data class RawGetResult(
        val httpCode: Int = 0,
        val contentType: String = "",
        val bytes: ByteArray = ByteArray(0),
        val ttfbMs: Long = Long.MAX_VALUE,
        val finalUrl: String? = null,
        val error: Throwable? = null,
    )

    private suspend fun executeGet(
        client: OkHttpClient,
        url: String,
        originUrl: String,
        headers: Map<String, String>,
        maxBytes: Int,
        rangeHeader: String?,
    ): RawGetResult {
        currentCoroutineContext().ensureActive()
        val started = System.currentTimeMillis()
        val scopedHeaders = AudioHttpHeaderPolicy.filterHeadersForTargetUrl(
            headers = headers,
            originUrl = originUrl,
            targetUrl = url,
        ).toMutableMap()
        if (rangeHeader != null && scopedHeaders.keys.none { it.equals("Range", ignoreCase = true) }) {
            scopedHeaders["Range"] = rangeHeader
        }
        val reqBuilder = Request.Builder()
            .url(url)
            .tag(
                AudioHttpHeaderPolicy.RequestHeaderContext::class.java,
                AudioHttpHeaderPolicy.RequestHeaderContext(
                    originUrl = originUrl,
                    baseHeaders = scopedHeaders,
                ),
            )
        scopedHeaders.forEach { (k, v) ->
            if (k.isNotBlank() && v.isNotBlank()) {
                reqBuilder.header(k, v)
            }
        }
        val call = client.newCall(reqBuilder.build())
        @OptIn(InternalCoroutinesApi::class)
        val cancelHandle = currentCoroutineContext().job.invokeOnCompletion(onCancelling = true) { call.cancel() }
        return try {
            call.execute().use { resp ->
                currentCoroutineContext().ensureActive()
                val ttfb = (System.currentTimeMillis() - started).coerceAtLeast(0L)
                val body = resp.body
                val bytes = if (body != null && (resp.isSuccessful || resp.code == 206)) {
                    readBounded(body.byteStream(), maxBytes)
                } else {
                    ByteArray(0)
                }
                RawGetResult(
                    httpCode = resp.code,
                    contentType = resp.header("Content-Type").orEmpty(),
                    bytes = bytes,
                    ttfbMs = ttfb,
                    finalUrl = resp.request.url.toString(),
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            if (!currentCoroutineContext().isActive) {
                throw CancellationException("Probe cancelled", t)
            }
            RawGetResult(
                ttfbMs = (System.currentTimeMillis() - started).coerceAtLeast(0L),
                error = t,
            )
        } finally {
            cancelHandle.dispose()
        }
    }

    private fun readBounded(input: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        var total = 0
        while (total < maxBytes) {
            val toRead = minOf(buf.size, maxBytes - total)
            val n = input.read(buf, 0, toRead)
            if (n < 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }

    private fun looksLikeHtmlOrJsonError(text: String, contentType: String): Boolean {
        if (contentType.contains("text/html") || contentType.contains("application/json")) return true
        val prefix = text.take(64).lowercase(Locale.ROOT)
        return prefix.startsWith("<!doctype") ||
            prefix.startsWith("<html") ||
            prefix.startsWith("{") ||
            prefix.startsWith("[")
    }

    private fun extractQuotedAttr(line: String, attrName: String): String? {
        val regex = Regex("""\b$attrName="([^"]+)"""", RegexOption.IGNORE_CASE)
        return regex.find(line)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun extractAttr(line: String, attrName: String): String? {
        val regex = Regex("""\b$attrName=([^,\s]+)""", RegexOption.IGNORE_CASE)
        return regex.find(line)?.groupValues?.getOrNull(1)?.trim('"')?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun resolveRelativeUrl(baseUrl: String, relative: String): String {
        if (relative.startsWith("http://", true) || relative.startsWith("https://", true)) {
            return relative
        }
        return runCatching { URI(baseUrl).resolve(relative).toString() }.getOrDefault(relative)
    }

    private fun summarizeAllFailedMessage(results: List<AddonStreamProbeResult>): String {
        val noAudioOnly = results.isNotEmpty() && results.all { it.verdict == AddonStreamProbeVerdict.NO_AUDIO_TRACK }
        if (noAudioOnly) {
            return "البث المتاح حالياً يحتوي على فيديو فقط بدون مسار صوتي."
        }
        val httpCodes = results.mapNotNull { it.httpCode }
        val authResult = results.firstOrNull { it.httpCode == 401 || it.httpCode == 403 }
        return when {
            authResult != null -> {
                val stageHint = when (authResult.failureStage) {
                    AddonProbeFailureStage.KEY -> " (مفتاح التشفير)"
                    AddonProbeFailureStage.SEGMENT -> " (مقاطع البث)"
                    AddonProbeFailureStage.VARIANT -> " (قائمة الجودة)"
                    else -> ""
                }
                "تم رفض الوصول للبث من المصدر (HTTP ${authResult.httpCode}$stageHint)؛ قد تكون الجلسة منتهية أو الترويسة مرفوضة."
            }
            httpCodes.any { it == 429 } ->
                "خادم البث مشغول أو تم تجاوز حد الطلبات (HTTP 429)، يرجى المحاولة لاحقاً."
            httpCodes.all { it == 404 || it == 410 } && httpCodes.isNotEmpty() ->
                "رابط البث غير متوفر على الخادم حالياً (HTTP ${httpCodes.first()})."
            httpCodes.any { it in 500..599 } ->
                "خادم البث غير متاح مؤقتاً (HTTP ${httpCodes.first { it in 500..599 }})."
            results.any { it.verdict == AddonStreamProbeVerdict.INVALID_MANIFEST } &&
                results.all { it.verdict == AddonStreamProbeVerdict.INVALID_MANIFEST || it.verdict == AddonStreamProbeVerdict.HTTP_ERROR } ->
                "أعاد الخادم استجابة غير صالحة للبث بدلاً من قائمة HLS."
            results.all { it.verdict == AddonStreamProbeVerdict.TIMEOUT } ->
                "انتهت مهلة الاتصال بجميع مصادر البث لهذه القناة."
            else ->
                "تعذّر العثور على مسار صوتي يعمل لهذه القناة حالياً."
        }
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 1_800L
        private const val READ_TIMEOUT_MS = 2_200L
        private const val CALL_TIMEOUT_MS = 2_400L
        private const val DEFAULT_PROBE_BUDGET_MS = 4_500L
        private const val DIRECT_GRACE_AFTER_AUDIO_MS = 350L
        private const val MAX_PLAYLIST_BYTES = 128 * 1024
        private const val MAX_KEY_BYTES = 16 * 1024
        private const val SEGMENT_PROBE_BYTES = 24 * 1024
        private const val MAX_HLS_AUDIO_RENDITIONS = 4
        private const val MAX_HLS_VARIANTS = 4
        private const val MAX_HLS_SEGMENTS_PER_PLAYLIST = 2
    }
}

enum class SegmentAudioStatus {
    AUDIO_CONFIRMED,
    VIDEO_ONLY_NO_AUDIO,
    UNKNOWN_MEDIA,
    NOT_MEDIA,
}

data class SegmentAudioInspection(
    val kind: SegmentAudioStatus,
    val codecHint: String? = null,
    val detail: String = "",
)

/**
 * Parses ISO/IEC 13818-1 MPEG-TS PAT & PMT tables, ADTS AAC, MP3, and fMP4 headers
 * from the opening bytes of a segment to confirm whether an audio elementary stream exists.
 */
object MediaStreamAudioInspector {

    fun inspectSegmentBytes(bytes: ByteArray): SegmentAudioInspection {
        if (bytes.isEmpty()) {
            return SegmentAudioInspection(SegmentAudioStatus.NOT_MEDIA, detail = "empty_segment")
        }

        // Check text error disguised inside segment
        val headText = bytes.copyOfRange(0, minOf(bytes.size, 64)).toString(Charsets.UTF_8).trimStart()
        if (headText.startsWith("<!DOCTYPE", true) || headText.startsWith("<html", true) || headText.startsWith("{")) {
            return SegmentAudioInspection(SegmentAudioStatus.NOT_MEDIA, detail = "text_error_segment")
        }

        // Check MPEG-TS (188-byte packets with 0x47 sync byte)
        val tsOffset = findMpegTsSyncOffset(bytes)
        if (tsOffset >= 0) {
            return inspectMpegTs(bytes, tsOffset)
        }

        // Check fMP4 boxes (ftyp / moov / moof / styp / sidx)
        if (bytes.size >= 8) {
            val box = String(bytes, 4, 4, Charsets.US_ASCII)
            if (box in setOf("ftyp", "styp", "moov", "moof", "sidx")) {
                val hasSoun = containsAsciiBytes(bytes, "soun")
                val hasAudioAtom = containsAsciiBytes(bytes, "mp4a") ||
                    containsAsciiBytes(bytes, "ac-3") ||
                    containsAsciiBytes(bytes, "ec-3") ||
                    containsAsciiBytes(bytes, "opus") ||
                    containsAsciiBytes(bytes, "fLaC") ||
                    containsAsciiBytes(bytes, "alac") ||
                    containsAsciiBytes(bytes, "mlpa")
                return if (hasSoun || hasAudioAtom) {
                    SegmentAudioInspection(SegmentAudioStatus.AUDIO_CONFIRMED, codecHint = "fmp4-audio", detail = "fmp4_soun")
                } else {
                    SegmentAudioInspection(SegmentAudioStatus.UNKNOWN_MEDIA, detail = "fmp4_no_soun_in_head")
                }
            }
        }

        // Check ADTS AAC (0xFF 0xF0..0xF9), LATM AAC (0x56 0xE0..0xFF), ID3, or MP3 frame sync
        if (bytes.size >= 4) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            if (b0 == 0x49 && b1 == 0x44 && (bytes[2].toInt() and 0xFF) == 0x33) {
                return SegmentAudioInspection(SegmentAudioStatus.AUDIO_CONFIRMED, codecHint = "mp3-id3", detail = "id3_mp3")
            }
            if (b0 == 0xFF && (b1 and 0xF6) == 0xF0) {
                return SegmentAudioInspection(SegmentAudioStatus.AUDIO_CONFIRMED, codecHint = "aac-adts", detail = "adts_aac")
            }
            if (b0 == 0x56 && (b1 and 0xE0) == 0xE0) {
                return SegmentAudioInspection(SegmentAudioStatus.AUDIO_CONFIRMED, codecHint = "aac-latm", detail = "latm_aac")
            }
            if (b0 == 0xFF && (b1 and 0xE0) == 0xE0) {
                return SegmentAudioInspection(SegmentAudioStatus.AUDIO_CONFIRMED, codecHint = "mp3", detail = "mp3_frame")
            }
        }

        return SegmentAudioInspection(SegmentAudioStatus.UNKNOWN_MEDIA, detail = "binary_unknown")
    }

    private fun findMpegTsSyncOffset(bytes: ByteArray): Int {
        val maxSearch = minOf(bytes.size - 1, 376)
        for (i in 0..maxSearch) {
            if (bytes[i] == 0x47.toByte()) {
                val second = i + 188
                if (second >= bytes.size || bytes[second] == 0x47.toByte()) {
                    return i
                }
            }
        }
        return -1
    }

    private fun inspectMpegTs(bytes: ByteArray, startOffset: Int): SegmentAudioInspection {
        val pmtPids = HashSet<Int>()
        val audioPids = LinkedHashMap<Int, String>()
        val videoPids = LinkedHashSet<Int>()
        var sawPmt = false

        var offset = startOffset
        while (offset + 188 <= bytes.size) {
            if (bytes[offset] != 0x47.toByte()) {
                offset++
                continue
            }
            val b1 = bytes[offset + 1].toInt() and 0xFF
            val b2 = bytes[offset + 2].toInt() and 0xFF
            val b3 = bytes[offset + 3].toInt() and 0xFF
            val pusi = (b1 and 0x40) != 0
            val pid = ((b1 and 0x1F) shl 8) or b2
            val afc = (b3 ushr 4) and 0x03

            var payloadStart = offset + 4
            if (afc == 0 || afc == 2) {
                offset += 188
                continue
            }
            if (afc == 3) {
                if (payloadStart >= offset + 188) {
                    offset += 188
                    continue
                }
                val afl = bytes[payloadStart].toInt() and 0xFF
                payloadStart += 1 + afl
            }
            val packetEnd = offset + 188
            if (payloadStart < packetEnd && pusi) {
                val pointerField = bytes[payloadStart].toInt() and 0xFF
                val tableStart = payloadStart + 1 + pointerField
                if (tableStart + 3 <= packetEnd) {
                    val tableId = bytes[tableStart].toInt() and 0xFF
                    if (pid == 0x0000 && tableId == 0x00) {
                        parsePat(bytes, tableStart, packetEnd, pmtPids)
                    } else if (pid in pmtPids && tableId == 0x02) {
                        sawPmt = true
                        parsePmt(bytes, tableStart, packetEnd, audioPids, videoPids)
                    }
                }
            }

            offset += 188
        }

        if (audioPids.isNotEmpty()) {
            return SegmentAudioInspection(
                kind = SegmentAudioStatus.AUDIO_CONFIRMED,
                codecHint = audioPids.values.first(),
                detail = "pmt_audio(${audioPids.values.distinct().joinToString(",")})",
            )
        }
        if (sawPmt && videoPids.isNotEmpty()) {
            return SegmentAudioInspection(
                kind = SegmentAudioStatus.VIDEO_ONLY_NO_AUDIO,
                detail = "pmt_video_only(pids=${videoPids.size})",
            )
        }
        return SegmentAudioInspection(
            kind = SegmentAudioStatus.UNKNOWN_MEDIA,
            detail = if (sawPmt) "pmt_empty" else "ts_no_pmt_in_head",
        )
    }

    private fun parsePat(bytes: ByteArray, tableStart: Int, limit: Int, outPmtPids: MutableSet<Int>) {
        if (tableStart + 8 > limit) return
        val sectionLength = ((bytes[tableStart + 1].toInt() and 0x0F) shl 8) or (bytes[tableStart + 2].toInt() and 0xFF)
        val sectionEnd = minOf(limit, tableStart + 3 + sectionLength - 4)
        var pos = tableStart + 8
        while (pos + 4 <= sectionEnd) {
            val programNum = ((bytes[pos].toInt() and 0xFF) shl 8) or (bytes[pos + 1].toInt() and 0xFF)
            val pmtPid = ((bytes[pos + 2].toInt() and 0x1F) shl 8) or (bytes[pos + 3].toInt() and 0xFF)
            if (programNum != 0 && pmtPid != 0x1FFF) {
                outPmtPids += pmtPid
            }
            pos += 4
        }
    }

    private fun parsePmt(
        bytes: ByteArray,
        tableStart: Int,
        limit: Int,
        outAudioPids: MutableMap<Int, String>,
        outVideoPids: MutableSet<Int>,
    ) {
        if (tableStart + 12 > limit) return
        val sectionLength = ((bytes[tableStart + 1].toInt() and 0x0F) shl 8) or (bytes[tableStart + 2].toInt() and 0xFF)
        val sectionEnd = minOf(limit, tableStart + 3 + sectionLength - 4)
        val programInfoLen = ((bytes[tableStart + 10].toInt() and 0x0F) shl 8) or (bytes[tableStart + 11].toInt() and 0xFF)
        var pos = tableStart + 12 + programInfoLen
        while (pos + 5 <= sectionEnd) {
            val streamType = bytes[pos].toInt() and 0xFF
            val esPid = ((bytes[pos + 1].toInt() and 0x1F) shl 8) or (bytes[pos + 2].toInt() and 0xFF)
            val esInfoLen = ((bytes[pos + 3].toInt() and 0x0F) shl 8) or (bytes[pos + 4].toInt() and 0xFF)
            val descStart = pos + 5
            val descEnd = minOf(sectionEnd, descStart + esInfoLen)

            when (streamType) {
                0x03 -> outAudioPids[esPid] = "mp1/mp2"
                0x04 -> outAudioPids[esPid] = "mp3/mp2"
                0x0F -> outAudioPids[esPid] = "aac-adts"
                0x11 -> outAudioPids[esPid] = "aac-latm"
                0x81 -> outAudioPids[esPid] = "ac3"
                0x87 -> outAudioPids[esPid] = "eac3"
                0x06 -> {
                    val audioDesc = inspectPrivatePesDescriptors(bytes, descStart, descEnd)
                    if (audioDesc != null) {
                        outAudioPids[esPid] = audioDesc
                    }
                }
                0x01, 0x02, 0x10, 0x1B, 0x24, 0xEA -> outVideoPids += esPid
            }
            pos = descStart + esInfoLen
        }
    }

    private fun inspectPrivatePesDescriptors(bytes: ByteArray, start: Int, end: Int): String? {
        var pos = start
        var hasLang = false
        var hasSubtitleOrTeletext = false
        var explicitAudio: String? = null
        while (pos + 2 <= end) {
            val tag = bytes[pos].toInt() and 0xFF
            val len = bytes[pos + 1].toInt() and 0xFF
            when (tag) {
                0x6A -> explicitAudio = "ac3"
                0x7A -> explicitAudio = "eac3"
                0x7B -> explicitAudio = "dts"
                0x7C -> explicitAudio = "aac"
                0x0A -> hasLang = true
                0x56, 0x59 -> hasSubtitleOrTeletext = true
            }
            pos += 2 + len
        }
        return explicitAudio ?: if (hasLang && !hasSubtitleOrTeletext) "pes-audio" else null
    }

    private fun containsAsciiBytes(haystack: ByteArray, needle: String): Boolean {
        val nBytes = needle.toByteArray(Charsets.US_ASCII)
        if (haystack.size < nBytes.size) return false
        outer@ for (i in 0..(haystack.size - nBytes.size)) {
            for (j in nBytes.indices) {
                if (haystack[i + j] != nBytes[j]) continue@outer
            }
            return true
        }
        return false
    }
}
