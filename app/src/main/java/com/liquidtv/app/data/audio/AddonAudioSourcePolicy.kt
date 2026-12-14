package com.liquidtv.app.data.audio

import com.liquidtv.app.data.remote.StremioStreamItem
import com.liquidtv.app.domain.model.DefaultAddonsRegistry
import com.liquidtv.app.domain.model.ExternalAudioChannel
import com.liquidtv.app.domain.model.ExternalAudioSourceType
import com.liquidtv.app.domain.model.ExternalAudioStreamCandidate
import com.liquidtv.app.domain.model.StremioAddon
import java.util.Locale

/**
 * Strict source policy for SONIX Audio Addons:
 * ONLY [AddonStreamSourceKind.CLEAN] and [AddonStreamSourceKind.NO_FREEZE] are permitted.
 * All other addon stream sources (V2, Play3, Proxy, Direct/Other, Unknown) are strictly blocked
 * across catalog resolution, background probing, stream cache, and playback rotation/renewal.
 *
 * Strictly isolated from M3U external audio sources, embedded video audio/subtitle tracks,
 * and non-Audio-Addon Stremio addons (such as subtitle addons or metadata catalogs).
 */
object AddonAudioSourcePolicy {

    const val POLICY_VERSION: Int = 2
    const val NO_ALLOWED_SOURCES_ERROR_AR: String =
        "لا توجد مصادر Clean أو No-Freeze صالحة لقناة الصوت المحددة حالياً."

    val ALLOWED_KINDS: Set<AddonStreamSourceKind> = setOf(
        AddonStreamSourceKind.CLEAN,
        AddonStreamSourceKind.NO_FREEZE,
    )

    private val BLOCKED_URL_MARKERS = listOf(
        "/v2/",
        "/live2/play3/",
        "/play3/",
        "/proxy/",
        "(v2)",
        "[v2]",
        "(play3)",
        "[play3]",
        "(proxy)",
        "[proxy]",
    )

    private val ALLOWED_SOURCE_LABELS = setOf(
        "clean",
        "nofreeze",
        "no-freeze",
        "no freeze",
    )

    fun isAudioAddon(addon: StremioAddon): Boolean {
        if (DefaultAddonsRegistry.isExcludedLegacyAddon(addon.id, addon.name)) {
            return false
        }
        if (addon.id.equals(DefaultAddonAudioCatalogRepository.SONIX_ADDONS_ID, ignoreCase = true)) {
            return true
        }
        if (DefaultAddonsRegistry.isDefaultAddon(addon.id)) {
            return false
        }
        if (addon.name.contains("sonix addons", ignoreCase = true) &&
            addon.supportsResource("stream")
        ) {
            return true
        }
        return addon.supportsType("tv") &&
            addon.supportsResource("catalog") &&
            addon.supportsResource("stream")
    }

    fun isAllowedKind(kind: AddonStreamSourceKind): Boolean = kind in ALLOWED_KINDS

    fun isAllowedStreamItem(item: StremioStreamItem): Boolean {
        val kind = AddonStreamProbe.classifySourceKind(item)
        return isAllowedKind(kind) && !hasBlockedUrlOrTextTokens(item.url, item.name, item.title)
    }

    fun filterAllowedStreamItems(items: List<StremioStreamItem>): List<StremioStreamItem> =
        items.filter(::isAllowedStreamItem)

    fun isAllowedProbeResult(result: AddonStreamProbeResult): Boolean =
        isAllowedKind(result.kind) && isAllowedStreamItem(result.item)

    fun isAllowedCandidate(candidate: ExternalAudioStreamCandidate): Boolean =
        isAllowedCandidateUrlAndLabel(candidate.url, candidate.sourceLabel)

    fun isAllowedCandidateUrlAndLabel(url: String, sourceLabel: String): Boolean {
        val cleanUrl = url.trim()
        if (cleanUrl.isEmpty()) return false
        val lowerUrl = cleanUrl.lowercase(Locale.ROOT)
        if (BLOCKED_URL_MARKERS.any { lowerUrl.contains(it) }) {
            return false
        }
        val normalizedLabel = sourceLabel.trim().lowercase(Locale.ROOT)
        if (normalizedLabel !in ALLOWED_SOURCE_LABELS) {
            return false
        }
        val syntheticKind = AddonStreamProbe.classifySourceKind(
            StremioStreamItem(
                name = sourceLabel,
                title = sourceLabel,
                url = cleanUrl,
            ),
        )
        return isAllowedKind(syntheticKind)
    }

    fun filterAllowedCandidates(
        candidates: List<ExternalAudioStreamCandidate>,
    ): List<ExternalAudioStreamCandidate> = candidates.filter(::isAllowedCandidate)

    fun filterAllowedChannel(channel: ExternalAudioChannel): ExternalAudioChannel? {
        if (channel.sourceType != ExternalAudioSourceType.ADDON) {
            return channel
        }
        val combined = buildList {
            if (channel.streamUrl.isNotBlank()) {
                add(
                    ExternalAudioStreamCandidate(
                        url = channel.streamUrl.trim(),
                        httpHeaders = channel.httpHeaders,
                        containerExtension = channel.containerExtension,
                        sourceLabel = channel.activeSourceLabel,
                    ),
                )
            }
            addAll(channel.fallbackCandidates)
        }
        val allowed = filterAllowedCandidates(combined)
        val primary = allowed.firstOrNull() ?: return null
        return channel.copy(
            streamUrl = primary.url,
            containerExtension = primary.containerExtension,
            httpHeaders = primary.httpHeaders,
            fallbackCandidates = allowed.drop(1),
            activeSourceLabel = primary.sourceLabel,
        )
    }

    private fun hasBlockedUrlOrTextTokens(url: String, name: String, title: String): Boolean {
        val lowerUrl = url.lowercase(Locale.ROOT)
        if (BLOCKED_URL_MARKERS.any { lowerUrl.contains(it) }) return true
        val lowerName = name.lowercase(Locale.ROOT)
        val lowerTitle = title.lowercase(Locale.ROOT)
        return lowerName == "v2" ||
            lowerName == "play3" ||
            lowerName == "proxy" ||
            lowerTitle.contains("(v2)") ||
            lowerTitle.contains("[v2]") ||
            lowerTitle.contains("(play3)") ||
            lowerTitle.contains("[play3]") ||
            lowerTitle.contains("(proxy)") ||
            lowerTitle.contains("[proxy]")
    }
}
