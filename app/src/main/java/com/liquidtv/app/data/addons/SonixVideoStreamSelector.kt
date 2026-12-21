package com.liquidtv.app.data.addons

import android.util.Log
import com.liquidtv.app.data.remote.StremioStreamItem
import com.liquidtv.app.data.security.LogSanitizer
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URI
import java.util.Locale

/**
 * Deterministic priority tier for SONIX VIDEO stream candidates.
 * Lower [priority] value is always tried first.
 */
enum class VideoStreamTier(val priority: Int, val label: String) {
    NO_FREEZE(1, "NoFreeze"),
    VAVOO_CLEAN(2, "Vavoo Clean"),
    OTHER_VALID(3, "Other Valid"),
    FALLBACK_VALID(4, "Fallback Valid"),
}

data class RankedVideoStream(
    val stream: StremioStreamItem,
    val tier: VideoStreamTier,
    val score: Int,
    val streamFormat: String,
    val reason: String,
    val originalIndex: Int,
) {
    fun diagnosticLabel(): String {
        val raw = listOf(stream.name, stream.title)
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .joinToString(" | ")
            .ifBlank { tier.label }
        return LogSanitizer.sanitizeMessage(raw)
    }
}

data class ExcludedVideoStream(
    val stream: StremioStreamItem,
    val reason: String,
    val originalIndex: Int,
)

data class VideoStreamSelectionReport(
    val channelName: String,
    val receivedCount: Int,
    val ranked: List<RankedVideoStream>,
    val excluded: List<ExcludedVideoStream>,
) {
    val selected: RankedVideoStream?
        get() = ranked.firstOrNull()
}

/**
 * Smart source selector and ranker for SONIX VIDEO Live TV streams.
 *
 * Strictly isolated from external audio (`AddonAudioSourcePolicy`).
 *
 * Priority order:
 * 1. NoFreeze / No-Freeze (highest priority, validated URL required)
 * 2. Vavoo (Clean) (second priority, excluding explicitly unwanted patterns)
 * 3. Other valid non-excluded video streams with strong stream hints
 * 4. Remaining valid HTTP/HTTPS streams
 *
 * Explicitly excluded Vavoo patterns (narrow match only — does NOT block all Vavoo or all 4K):
 * - "4K TR: EUROSPORT 1 HD (V2)" (with optional "Vavoo" prefix and brackets/icons like "[]" / "[🔓]")
 * - "4K TR: EUROSPORT 1 HD (Play3)" (with optional "Vavoo" prefix and brackets/icons like "[▷]" / "[▶️]")
 */
object SonixVideoStreamSelector {

    private const val TAG = "SonixVideoSelector"

    private val NO_FREEZE_REGEX = Regex(
        pattern = """\bno[\s\-_]*freeze\b""",
        option = RegexOption.IGNORE_CASE,
    )

    private val VAVOO_REGEX = Regex(
        pattern = """\bvavoo\b""",
        option = RegexOption.IGNORE_CASE,
    )

    private val CLEAN_REGEX = Regex(
        pattern = """(?:\(\s*clean\s*\)|\[\s*clean\s*]|\bclean\b)""",
        option = RegexOption.IGNORE_CASE,
    )

    private val EXCLUDED_EUROSPORT_V2_REGEX = Regex(
        pattern = """4k\s*tr\s*:\s*eurosport\s*1\s*hd\s*\(\s*v2\s*\)""",
        option = RegexOption.IGNORE_CASE,
    )

    private val EXCLUDED_EUROSPORT_PLAY3_REGEX = Regex(
        pattern = """4k\s*tr\s*:\s*eurosport\s*1\s*hd\s*\(\s*play3\s*\)""",
        option = RegexOption.IGNORE_CASE,
    )

    private val NON_ALNUM_NOISE_REGEX = Regex("""[^\p{L}\p{N}():\s\-_./]""")
    private val MULTI_SPACE_REGEX = Regex("""\s+""")

    fun rankStreams(
        channelName: String,
        streams: List<StremioStreamItem>,
    ): VideoStreamSelectionReport {
        val ranked = mutableListOf<RankedVideoStream>()
        val excluded = mutableListOf<ExcludedVideoStream>()

        streams.forEachIndexed { index, stream ->
            val validationError = validateStreamUrl(stream.url)
            if (validationError != null) {
                excluded += ExcludedVideoStream(
                    stream = stream,
                    reason = validationError,
                    originalIndex = index,
                )
                return@forEachIndexed
            }

            val exclusionReason = matchExcludedPattern(stream)
            if (exclusionReason != null) {
                excluded += ExcludedVideoStream(
                    stream = stream,
                    reason = exclusionReason,
                    originalIndex = index,
                )
                return@forEachIndexed
            }

            val format = detectStreamFormat(stream.url, stream.filename)
            val (tier, baseReason) = classifyTier(stream)
            val score = computeSecondaryScore(stream, format)

            ranked += RankedVideoStream(
                stream = stream,
                tier = tier,
                score = score,
                streamFormat = format,
                reason = "$baseReason (format=$format, score=$score)",
                originalIndex = index,
            )
        }

        val sorted = ranked.sortedWith(
            compareBy<RankedVideoStream> { it.tier.priority }
                .thenByDescending { it.score }
                .thenBy { it.originalIndex },
        )

        return VideoStreamSelectionReport(
            channelName = channelName,
            receivedCount = streams.size,
            ranked = sorted,
            excluded = excluded,
        )
    }

    fun selectAndLog(
        channelName: String,
        streams: List<StremioStreamItem>,
        logger: (String) -> Unit = ::defaultLog,
    ): VideoStreamSelectionReport {
        val report = rankStreams(channelName, streams)
        emitDiagnostics(report, logger)
        return report
    }

    fun inferExplicitExtension(url: String, filenameHint: String? = null): String? {
        val path = extractCleanPathLower(url)
        val fromUrl = extensionFromPath(path)
        if (fromUrl != null) return fromUrl
        val hintPath = filenameHint?.trim()?.lowercase(Locale.ROOT)?.substringBefore('?')?.substringBefore('#').orEmpty()
        return extensionFromPath(hintPath)
    }

    private fun extensionFromPath(path: String): String? = when {
        path.endsWith(".m3u8") -> "m3u8"
        path.endsWith(".mpd") -> "mpd"
        path.endsWith(".ts") || path.endsWith(".mpegts") -> "ts"
        path.endsWith(".mp4") || path.endsWith(".m4v") -> "mp4"
        path.endsWith(".mkv") -> "mkv"
        path.endsWith(".webm") -> "webm"
        else -> null
    }

    private fun validateStreamUrl(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return "excluded: empty stream URL"
        if (AddonContentRepository.isAddonPlaceholderUrl(trimmed)) {
            return "excluded: unresolved addon placeholder URL"
        }
        val lower = trimmed.lowercase(Locale.ROOT)
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return "excluded: unsupported URL scheme"
        }
        val parsedHost = runCatching { URI(trimmed).host }.getOrNull()?.trim().orEmpty()
            .ifEmpty { trimmed.toHttpUrlOrNull()?.host?.trim().orEmpty() }
        if (parsedHost.isEmpty()) {
            return "excluded: malformed stream URL or missing host"
        }
        return null
    }

    private fun matchExcludedPattern(stream: StremioStreamItem): String? {
        val normalizedLabel = normalizeForPatternMatch("${stream.name} ${stream.title}")
        if (EXCLUDED_EUROSPORT_V2_REGEX.containsMatchIn(normalizedLabel)) {
            return "excluded: matches unwanted Vavoo pattern '4K TR: EUROSPORT 1 HD (V2)'"
        }
        if (EXCLUDED_EUROSPORT_PLAY3_REGEX.containsMatchIn(normalizedLabel)) {
            return "excluded: matches unwanted Vavoo pattern '4K TR: EUROSPORT 1 HD (Play3)'"
        }
        return null
    }

    private fun classifyTier(stream: StremioStreamItem): Pair<VideoStreamTier, String> {
        val combined = normalizeForPatternMatch("${stream.name} ${stream.title}")
        val isNoFreeze = NO_FREEZE_REGEX.containsMatchIn(combined)
        if (isNoFreeze) {
            return VideoStreamTier.NO_FREEZE to "priority 1: matched NoFreeze/No-Freeze"
        }

        val isVavoo = VAVOO_REGEX.containsMatchIn(combined)
        val isClean = CLEAN_REGEX.containsMatchIn(combined)
        if (isVavoo && isClean) {
            return VideoStreamTier.VAVOO_CLEAN to "priority 2: matched Vavoo Clean"
        }

        val format = detectStreamFormat(stream.url, stream.filename)
        if (format != "unknown" || stream.headers.isNotEmpty() || isVavoo) {
            return VideoStreamTier.OTHER_VALID to "priority 3: valid non-excluded video source"
        }

        return VideoStreamTier.FALLBACK_VALID to "priority 4: fallback valid HTTP/HTTPS stream"
    }

    private fun computeSecondaryScore(stream: StremioStreamItem, format: String): Int {
        var score = 0
        val label = "${stream.name} ${stream.title}".uppercase(Locale.ROOT)
        val lowerUrl = stream.url.trim().lowercase(Locale.ROOT)

        // Format preference for live TV playback stability in Media3
        score += when (format) {
            "hls" -> 40
            "dash" -> 30
            "mpegts" -> 25
            "mp4" -> 15
            else -> 5
        }

        // Transport preference
        if (lowerUrl.startsWith("https://")) score += 20

        // Presence of explicit headers required by upstream streams
        if (stream.headers.keys.any { it.equals("User-Agent", ignoreCase = true) }) score += 10
        if (stream.headers.keys.any { it.equals("Referer", ignoreCase = true) }) score += 5
        if (stream.headers.keys.any { it.equals("Origin", ignoreCase = true) }) score += 2

        // Explicit quality hint scoring (only as secondary tie-breaker within the same tier)
        score += when {
            label.contains("4K") || label.contains("UHD") || label.contains("2160") -> 12
            label.contains("FHD") || label.contains("1080") -> 10
            label.contains("HD") || label.contains("720") -> 8
            label.contains("SD") || label.contains("480") -> 4
            else -> 0
        }

        return score
    }

    private fun detectStreamFormat(url: String, filenameHint: String? = null): String {
        return when (inferExplicitExtension(url, filenameHint)) {
            "m3u8" -> "hls"
            "mpd" -> "dash"
            "ts" -> "mpegts"
            "mp4" -> "mp4"
            "mkv" -> "mkv"
            "webm" -> "webm"
            else -> "unknown"
        }
    }

    private fun extractCleanPathLower(url: String): String {
        val trimmed = url.trim()
        return runCatching {
            URI(trimmed).path?.lowercase(Locale.ROOT)
        }.getOrNull().orEmpty().ifBlank {
            trimmed.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        }
    }

    private fun normalizeForPatternMatch(raw: String): String {
        return raw
            .replace(NON_ALNUM_NOISE_REGEX, " ")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()
            .lowercase(Locale.ROOT)
    }

    private fun emitDiagnostics(
        report: VideoStreamSelectionReport,
        logger: (String) -> Unit,
    ) {
        logger(
            "[$TAG] channel='${LogSanitizer.sanitizeMessage(report.channelName)}' " +
                "received=${report.receivedCount} ranked=${report.ranked.size} excluded=${report.excluded.size}",
        )
        report.excluded.forEach { ex ->
            logger(
                "[$TAG] EXCLUDED #${ex.originalIndex + 1} " +
                    "name='${LogSanitizer.sanitizeMessage(ex.stream.name)}' " +
                    "title='${LogSanitizer.sanitizeMessage(ex.stream.title)}' " +
                    "url=${LogSanitizer.sanitizeUrl(ex.stream.url)} " +
                    "reason=${ex.reason}",
            )
        }
        report.ranked.forEachIndexed { pos, item ->
            logger(
                "[$TAG] RANK #${pos + 1} tier=${item.tier.label} " +
                    "name='${LogSanitizer.sanitizeMessage(item.stream.name)}' " +
                    "title='${LogSanitizer.sanitizeMessage(item.stream.title)}' " +
                    "headers=${item.stream.headers.keys.sorted()} " +
                    "url=${LogSanitizer.sanitizeUrl(item.stream.url)} " +
                    "reason=${item.reason}",
            )
        }
    }

    private fun defaultLog(message: String) {
        runCatching { Log.i(TAG, message) }
    }
}
