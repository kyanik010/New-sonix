package com.liquidtv.app.domain.model

import androidx.annotation.FontRes
import com.liquidtv.app.R
import kotlinx.serialization.Serializable
import java.security.MessageDigest
import java.util.Locale

@Serializable
enum class AddonSource {
    DEFAULT,
    OFFICIAL,
    COMMUNITY,
    CUSTOM,
}

@Serializable
data class StremioResourceDescriptor(
    val name: String,
    val types: List<String> = emptyList(),
    val idPrefixes: List<String> = emptyList(),
)

@Serializable
data class StremioCatalogDescriptor(
    val type: String,
    val id: String,
    val name: String = "",
    val extraNames: List<String> = emptyList(),
    val searchRequired: Boolean = false,
    val extraRequired: List<String> = emptyList(),
    val extraOptions: Map<String, List<String>> = emptyMap(),
) {
    fun supportsExtra(name: String): Boolean =
        extraNames.any { it.equals(name, ignoreCase = true) }

    fun supportsSearch(): Boolean =
        supportsExtra("search") || searchRequired

    fun supportsSkip(): Boolean =
        supportsExtra("skip")
}

/**
 * Functional classification for installed Stremio addons so content sections
 * (Channels, Movies, Series) never mix with Subtitles, Metadata, or External Audio.
 */
@Serializable
enum class AddonRole(val labelAr: String) {
    CHANNELS("قنوات"),
    MOVIES("أفلام"),
    SERIES("مسلسلات"),
    EXTERNAL_AUDIO("صوت خارجي"),
    SUBTITLES("ترجمة"),
    METADATA("بيانات وصفية"),
    UTILITY("مساعدة"),
}

@Serializable
data class StremioAddon(
    val id: String,
    val name: String,
    val version: String = "",
    val description: String = "",
    val url: String,
    val types: List<String> = listOf("movie", "series"),
    val resources: List<String> = emptyList(),
    val enabled: Boolean = true,
    val source: AddonSource = AddonSource.COMMUNITY,
    val configurationRequired: Boolean = false,
    val configureUrl: String = "",
    val hasSearchCatalog: Boolean = false,
    val searchCatalogIdsByType: Map<String, List<String>> = emptyMap(),
    val catalogs: List<StremioCatalogDescriptor> = emptyList(),
    val idPrefixes: List<String> = emptyList(),
    val resourceDescriptors: List<StremioResourceDescriptor> = emptyList(),
) {
    fun resourceDescriptor(resourceName: String): StremioResourceDescriptor? =
        resourceDescriptors.firstOrNull { it.name.equals(resourceName, ignoreCase = true) }

    fun supportsResource(resourceName: String): Boolean =
        resources.any { it.equals(resourceName, ignoreCase = true) } ||
            resourceDescriptors.any { it.name.equals(resourceName, ignoreCase = true) }

    fun supportsType(typeName: String): Boolean =
        types.any { it.equals(typeName, ignoreCase = true) }

    private fun effectiveTypesForResource(resourceName: String): List<String> {
        val descTypes = resourceDescriptor(resourceName)?.types?.filter { it.isNotBlank() }.orEmpty()
        return if (descTypes.isNotEmpty()) descTypes else types
    }

    private fun effectiveIdPrefixesForResource(resourceName: String): List<String> {
        val descPrefixes = resourceDescriptor(resourceName)?.idPrefixes?.filter { it.isNotBlank() }.orEmpty()
        return if (descPrefixes.isNotEmpty()) descPrefixes else idPrefixes
    }

    fun matchesIdPrefix(resourceName: String, itemId: String?): Boolean {
        if (itemId.isNullOrBlank()) return true
        val prefixes = effectiveIdPrefixesForResource(resourceName)
        if (prefixes.isEmpty()) return true
        return prefixes.any { prefix -> itemId.startsWith(prefix, ignoreCase = false) }
    }

    fun supportsResourceForType(resourceName: String, typeName: String, itemId: String? = null): Boolean {
        if (!supportsResource(resourceName)) return false
        val effectiveTypes = effectiveTypesForResource(resourceName)
        val typeMatches = effectiveTypes.any { it.equals(typeName, ignoreCase = true) } ||
            (resourceName.equals("catalog", ignoreCase = true) && catalogs.any { it.type.equals(typeName, ignoreCase = true) })
        if (!typeMatches) return false
        return matchesIdPrefix(resourceName, itemId)
    }

    fun supportsCatalogForType(typeName: String): Boolean =
        supportsResourceForType("catalog", typeName)

    fun supportsStreamForType(typeName: String, itemId: String? = null): Boolean =
        supportsResourceForType("stream", typeName, itemId)

    fun supportsMetaForType(typeName: String, itemId: String? = null): Boolean =
        supportsResourceForType("meta", typeName, itemId)

    fun baseUrl(): String =
        url.replace(Regex("/manifest\\.json(?:\\?.*)?$", RegexOption.IGNORE_CASE), "")
            .trimEnd('/')

    fun browsableCatalogsForType(typeName: String): List<StremioCatalogDescriptor> =
        catalogs.filter {
            it.type.equals(typeName, ignoreCase = true) && !it.searchRequired
        }

    fun searchCatalogsForType(typeName: String): List<StremioCatalogDescriptor> {
        val fromDescriptors = catalogs.filter {
            it.type.equals(typeName, ignoreCase = true) && it.supportsSearch()
        }
        if (fromDescriptors.isNotEmpty()) return fromDescriptors
        return searchCatalogIdsByType.entries
            .firstOrNull { it.key.equals(typeName, ignoreCase = true) }
            ?.value
            ?.map { id ->
                StremioCatalogDescriptor(
                    type = typeName,
                    id = id,
                    name = name,
                    extraNames = listOf("search"),
                    searchRequired = false,
                )
            }
            .orEmpty()
    }

    fun isProtectedDefault(): Boolean = DefaultAddonsRegistry.isDefaultAddon(id)

    fun isDedicatedExternalAudioAddon(): Boolean =
        id.equals(DefaultAddonsRegistry.SONIX_ADDONS_ID, ignoreCase = true)

    fun isDedicatedVideoAddon(): Boolean =
        id.equals(DefaultAddonsRegistry.SONIX_VIDEO_ADDON_ID, ignoreCase = true) ||
            id.startsWith("${DefaultAddonsRegistry.SONIX_VIDEO_ADDON_ID}.", ignoreCase = true)

    private fun isProtectedNonContentDefault(): Boolean =
        id.equals(DefaultAddonsRegistry.CINEMETA_ID, ignoreCase = true) ||
            id.equals(DefaultAddonsRegistry.OPENSUBTITLES_V3_ID, ignoreCase = true) ||
            id.equals(DefaultAddonsRegistry.OPENSUBTITLES_PRO_ID, ignoreCase = true)

    private fun declaresContentType(vararg targetTypes: String): Boolean =
        targetTypes.any { t ->
            supportsType(t) ||
                catalogs.any { it.type.equals(t, ignoreCase = true) } ||
                effectiveTypesForResource("catalog").any { it.equals(t, ignoreCase = true) } ||
                effectiveTypesForResource("stream").any { it.equals(t, ignoreCase = true) }
        }

    /**
     * True if this custom addon can discover content via `/catalog/` (either browsable or search-based),
     * even if it does NOT declare `/stream/`.
     */
    fun canProvideCatalogContent(): Boolean {
        if (isProtectedNonContentDefault()) return false
        if (!supportsResource("catalog")) return false
        return declaresContentType("tv", "channel", "movie", "series")
    }

    /**
     * True if this custom addon can resolve playable streams via `/stream/`,
     * even if it does NOT declare `/catalog/` (Stream-only addon).
     */
    fun canProvideStreams(): Boolean {
        if (isProtectedNonContentDefault()) return false
        if (!supportsResource("stream")) return false
        return declaresContentType("tv", "channel", "movie", "series")
    }

    /**
     * True if this addon can supply metadata via `/meta/`.
     */
    fun canProvideMetadata(): Boolean =
        id.equals(DefaultAddonsRegistry.CINEMETA_ID, ignoreCase = true) || supportsResource("meta")

    fun roles(): Set<AddonRole> = buildSet {
        val isCinemeta = id.equals(DefaultAddonsRegistry.CINEMETA_ID, ignoreCase = true)
        val isSonixAudio = isDedicatedExternalAudioAddon()

        if (isSonixAudio) {
            add(AddonRole.EXTERNAL_AUDIO)
            if (supportsResource("meta")) add(AddonRole.METADATA)
            if (supportsResource("catalog") || supportsResource("stream")) {
                if (declaresContentType("tv", "channel")) {
                    add(AddonRole.CHANNELS)
                }
                if (declaresContentType("movie")) {
                    add(AddonRole.MOVIES)
                }
                if (declaresContentType("series")) {
                    add(AddonRole.SERIES)
                }
            }
            return@buildSet
        }

        if (isDedicatedVideoAddon()) {
            if (supportsResource("catalog") || supportsResource("stream")) {
                if (declaresContentType("tv", "channel")) {
                    add(AddonRole.CHANNELS)
                }
                if (declaresContentType("movie")) {
                    add(AddonRole.MOVIES)
                }
                if (declaresContentType("series")) {
                    add(AddonRole.SERIES)
                }
            }
            if (supportsResource("meta")) add(AddonRole.METADATA)
            if (isEmpty()) add(AddonRole.UTILITY)
            return@buildSet
        }

        if (supportsResource("subtitles")) {
            add(AddonRole.SUBTITLES)
        }

        if (isCinemeta || supportsResource("meta")) {
            add(AddonRole.METADATA)
        }

        val providesCatalogOrStream = !isCinemeta && (supportsResource("catalog") || supportsResource("stream"))
        if (providesCatalogOrStream) {
            if (declaresContentType("tv", "channel")) {
                add(AddonRole.CHANNELS)
            }
            if (declaresContentType("movie")) {
                add(AddonRole.MOVIES)
            }
            if (declaresContentType("series")) {
                add(AddonRole.SERIES)
            }
        }

        if (isEmpty()) {
            add(AddonRole.UTILITY)
        }
    }

    /**
     * Returns true when this addon participates in Live TV, Movie, or Series discovery
     * (`catalog`) or playback (`stream`) based on its declared Manifest capabilities,
     * including independent Catalog-only, Stream-only, and dual Audio+Video addons.
     * Explicitly returns false for utility-only defaults (Cinemeta, OpenSubtitles).
     */
    fun isPlayableContentAddon(): Boolean {
        if (isProtectedNonContentDefault()) return false
        return canProvideCatalogContent() || canProvideStreams()
    }

    fun supportsLiveTvContent(): Boolean =
        isPlayableContentAddon() && AddonRole.CHANNELS in roles()

    fun supportsMoviesContent(): Boolean =
        isPlayableContentAddon() && AddonRole.MOVIES in roles()

    fun supportsSeriesContent(): Boolean =
        isPlayableContentAddon() && AddonRole.SERIES in roles()

    fun compatibilityIssueAr(): String? = when {
        configurationRequired || url.contains("/[config]/") ->
            "تتطلب هذه الإضافة إكمال التهيئة الخارجية قبل جلب المحتوى."
        resources.isEmpty() && resourceDescriptors.isEmpty() ->
            "لم تُعلن هذه الإضافة عن أي موارد مدعومة في ملف Manifest."
        !supportsResource("catalog") && !supportsResource("meta") && !supportsResource("stream") && !supportsResource("subtitles") ->
            "موارد هذه الإضافة غير مدعومة حالياً في SONIX ADDONS."
        else -> null
    }
}

/**
 * Live state describing which content addon capabilities are currently installed, enabled, and synced.
 * Utility defaults (Cinemeta, OpenSubtitles) and audio-only addons do NOT count as video content addons;
 * dual-capability addons (declaring both audio and video catalog/stream resources) participate in both paths independently.
 */
data class AddonContentStatus(
    val enabledContentAddonsCount: Int = 0,
    val hasEnabledLiveAddon: Boolean = false,
    val hasEnabledMovieAddon: Boolean = false,
    val hasEnabledSeriesAddon: Boolean = false,
    val isSyncing: Boolean = false,
    val syncProgress: Float = 0f,
    val syncMessage: String? = null,
    val addonErrors: Map<String, String> = emptyMap(),
    val sectionErrors: Map<SyncSection, String> = emptyMap(),
    val searchOnlyAddonsCount: Int = 0,
    val enabledStreamAddonsCount: Int = 0,
    val lastSyncedAtMs: Long? = null,
    val installedAddonsCount: Int = 0,
    val disabledContentAddonsCount: Int = 0,
    val enabledStreamOnlyAddonsCount: Int = 0,
    val catalogFetchSucceeded: Boolean = false,
) {
    val hasAnyContentAddonEnabled: Boolean
        get() = enabledContentAddonsCount > 0

    val hasAnyAddonInstalled: Boolean
        get() = installedAddonsCount > 0

    val primaryErrorMessage: String?
        get() = addonErrors.values.firstOrNull { it.isNotBlank() }
}

data class AddonMarketResult(
    val official: List<StremioAddon>,
    val community: List<StremioAddon>,
    val warningMessage: String? = null,
)

@Serializable
enum class SubtitleFontOption(
    val id: String,
    val displayNameAr: String,
    val englishName: String,
    val actualWeight: Int,
    @FontRes val fontResId: Int,
) {
    NOTO_SANS_ARABIC_BOLD(
        id = "noto_sans_arabic_bold",
        displayNameAr = "نوتو سانس العربي",
        englishName = "Noto Sans Arabic Bold",
        actualWeight = 700,
        fontResId = R.font.sub_noto_sans_arabic_bold,
    ),
    NOTO_KUFI_ARABIC_BOLD(
        id = "noto_kufi_arabic_bold",
        displayNameAr = "نوتو كوفي العربي",
        englishName = "Noto Kufi Arabic Bold",
        actualWeight = 700,
        fontResId = R.font.sub_noto_kufi_arabic_bold,
    ),
    TAJAWAL_EXTRABOLD(
        id = "tajawal_extrabold",
        displayNameAr = "تجول عريض جداً",
        englishName = "Tajawal ExtraBold",
        actualWeight = 800,
        fontResId = R.font.sub_tajawal_extrabold,
    ),
    CAIRO_BOLD(
        id = "cairo_bold",
        displayNameAr = "القاهرة عريض",
        englishName = "Cairo Bold",
        actualWeight = 700,
        fontResId = R.font.sub_cairo_bold,
    ),
    IBM_PLEX_SANS_ARABIC_BOLD(
        id = "ibm_plex_sans_arabic_bold",
        displayNameAr = "آي بي إم بليكس العربي",
        englishName = "IBM Plex Sans Arabic Bold",
        actualWeight = 700,
        fontResId = R.font.sub_ibm_plex_sans_arabic_bold,
    ),
    ALMARAI_EXTRABOLD(
        id = "almarai_extrabold",
        displayNameAr = "المراعي عريض جداً",
        englishName = "Almarai ExtraBold",
        actualWeight = 800,
        fontResId = R.font.sub_almarai_extrabold,
    ),
    READEX_PRO_BOLD(
        id = "readex_pro_bold",
        displayNameAr = "ريدكس برو عريض",
        englishName = "Readex Pro Bold",
        actualWeight = 700,
        fontResId = R.font.sub_readex_pro_bold,
    ),
    ALEXANDRIA_BOLD(
        id = "alexandria_bold",
        displayNameAr = "الإسكندرية عريض",
        englishName = "Alexandria Bold",
        actualWeight = 700,
        fontResId = R.font.sub_alexandria_bold,
    ),
    CHANGA_BOLD(
        id = "changa_bold",
        displayNameAr = "تشانجا عريض",
        englishName = "Changa Bold",
        actualWeight = 700,
        fontResId = R.font.sub_changa_bold,
    ),
    EL_MESSIRI_BOLD(
        id = "el_messiri_bold",
        displayNameAr = "المسيري عريض",
        englishName = "El Messiri Bold",
        actualWeight = 700,
        fontResId = R.font.sub_el_messiri_bold,
    );

    companion object {
        fun fromId(id: String?): SubtitleFontOption =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: NOTO_SANS_ARABIC_BOLD
    }
}

@Serializable
enum class SubtitleColorOption(
    val id: String,
    val labelAr: String,
    val argbHex: Long,
) {
    WHITE("white", "أبيض", 0xFFFFFFFF),
    YELLOW("yellow", "أصفر", 0xFFFFFF00),
    CYAN("cyan", "سماوي", 0xFF00FFFF),
    GREEN("green", "أخضر", 0xFF00FF66);

    companion object {
        fun fromId(id: String?): SubtitleColorOption =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: WHITE
    }
}

@Serializable
enum class SubtitleBackgroundOption(
    val id: String,
    val labelAr: String,
) {
    OFF("off", "بدون خلفية"),
    TRANSLUCENT("translucent", "شبه شفافة"),
    SOLID("solid", "سوداء داكنة");

    companion object {
        fun fromId(id: String?): SubtitleBackgroundOption =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: TRANSLUCENT
    }
}

@Serializable
enum class SubtitleEdgeOption(
    val id: String,
    val labelAr: String,
) {
    NONE("none", "بدون حدود"),
    SHADOW("shadow", "ظل خفيف"),
    OUTLINE("outline", "حدود واضحة");

    companion object {
        fun fromId(id: String?): SubtitleEdgeOption =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: OUTLINE
    }
}

@Serializable
enum class SubtitlePositionOption(
    val id: String,
    val labelAr: String,
) {
    BOTTOM("bottom", "أسفل الشاشة"),
    RAISED("raised", "مرتفع قليلاً"),
    MIDDLE("middle", "المنتصف");

    companion object {
        fun fromId(id: String?): SubtitlePositionOption =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: BOTTOM
    }
}

@Serializable
data class SubtitleStyleSettings(
    val fontId: String = SubtitleFontOption.NOTO_SANS_ARABIC_BOLD.id,
    val fontSizeSp: Int = 24,
    val colorId: String = SubtitleColorOption.WHITE.id,
    val backgroundId: String = SubtitleBackgroundOption.TRANSLUCENT.id,
    val edgeId: String = SubtitleEdgeOption.OUTLINE.id,
    val positionId: String = SubtitlePositionOption.BOTTOM.id,
    val delayMs: Int = 0,
) {
    val fontOption: SubtitleFontOption get() = SubtitleFontOption.fromId(fontId)
    val colorOption: SubtitleColorOption get() = SubtitleColorOption.fromId(colorId)
    val backgroundOption: SubtitleBackgroundOption get() = SubtitleBackgroundOption.fromId(backgroundId)
    val edgeOption: SubtitleEdgeOption get() = SubtitleEdgeOption.fromId(edgeId)
    val positionOption: SubtitlePositionOption get() = SubtitlePositionOption.fromId(positionId)

    fun normalized(): SubtitleStyleSettings {
        val allowedSizes = listOf(18, 22, 24, 26, 32)
        val closestSize = allowedSizes.minByOrNull { kotlin.math.abs(it - fontSizeSp) } ?: 24
        return copy(
            fontId = fontOption.id,
            fontSizeSp = closestSize,
            colorId = colorOption.id,
            backgroundId = backgroundOption.id,
            edgeId = edgeOption.id,
            positionId = positionOption.id,
            delayMs = delayMs.coerceIn(-5000, 5000),
        )
    }

    companion object {
        val SUPPORTED_SIZES = listOf(18, 22, 24, 26, 32)
        const val MIN_DELAY_MS = -5000
        const val MAX_DELAY_MS = 5000
    }
}

data class SubtitleLanguageChoice(
    val code: String,
    val labelAr: String,
)

object SubtitleLanguageCatalog {
    val choices = listOf(
        SubtitleLanguageChoice("ar", "العربية"),
        SubtitleLanguageChoice("en", "الإنجليزية"),
        SubtitleLanguageChoice("hi", "الهندية"),
        SubtitleLanguageChoice("ur", "الأردية"),
        SubtitleLanguageChoice("fr", "الفرنسية"),
        SubtitleLanguageChoice("tr", "التركية"),
        SubtitleLanguageChoice("all", "كل اللغات"),
    )

    fun normalize(raw: String?): String {
        val cleaned = raw.orEmpty().trim().lowercase().replace('_', '-')
        return when (cleaned) {
            "ara", "ar-sa", "ar-eg", "arabic" -> "ar"
            "eng", "en-us", "en-gb", "english" -> "en"
            "hin", "hindi" -> "hi"
            "urd", "urdu" -> "ur"
            "fra", "fre", "french" -> "fr"
            "tur", "turkish" -> "tr"
            "spa", "spanish" -> "es"
            "deu", "ger", "german" -> "de"
            else -> cleaned
        }
    }
}

data class OnlineSubtitleResult(
    val url: String,
    val label: String,
    val language: String,
    val addonName: String,
)

data class TimedSubtitleCue(
    val startMs: Long,
    val endMs: Long,
    val text: String,
)

data class SubtitleMediaMetadata(
    val title: String,
    val mediaType: MediaType,
    val seriesName: String? = null,
    val seasonNumber: Int = 0,
    val episodeNumber: Int = 0,
    val imdbId: String? = null,
) {
    val isSearchEligible: Boolean
        get() = mediaType == MediaType.MOVIE || mediaType == MediaType.SERIES_EPISODE

    val effectiveSearchTitle: String
        get() = if (mediaType == MediaType.SERIES_EPISODE) {
            seriesName?.takeIf { it.isNotBlank() } ?: title
        } else {
            title
        }
}

/**
 * Canonical default Stremio addons migrated from SONIX, explicitly EXCLUDING `SONIX AUDIO`.
 */
object DefaultAddonsRegistry {
    const val CINEMETA_ID = "com.linvo.cinemeta"
    const val OPENSUBTITLES_V3_ID = "org.stremio.opensubtitlesv3"
    const val OPENSUBTITLES_PRO_ID = "opensubtitles-pro"
    const val SONIX_ADDONS_ID = "org.stremio.vavoo.clean"
    const val SONIX_ADDONS_URL = "https://28f6c7afa502-sonix-addons-docker.baby-beamup.club/manifest.json"
    const val SONIX_VIDEO_ADDON_ID = "org.stremio.sonix.video"
    private const val SONIX_ADDONS_HOST = "28f6c7afa502-sonix-addons-docker.baby-beamup.club"

    private val EXCLUDED_LEGACY_IDS = setOf("sonix.audio")

    val defaultAddons: List<StremioAddon> = listOf(
        StremioAddon(
            id = CINEMETA_ID,
            name = "Cinemeta",
            version = "3.0.14",
            description = "كتالوج بيانات الأفلام والمسلسلات",
            url = "https://v3-cinemeta.strem.io/manifest.json",
            types = listOf("movie", "series"),
            resources = listOf("catalog", "meta", "addon_catalog"),
            enabled = true,
            source = AddonSource.DEFAULT,
            hasSearchCatalog = true,
            searchCatalogIdsByType = mapOf(
                "movie" to listOf("top"),
                "series" to listOf("top"),
            ),
        ),
        StremioAddon(
            id = OPENSUBTITLES_V3_ID,
            name = "OpenSubtitles V3",
            version = "1.0.0",
            description = "إضافة الترجمات الرسمية متعددة اللغات للأفلام والمسلسلات",
            url = "https://opensubtitles-v3.strem.io/manifest.json",
            types = listOf("movie", "series"),
            resources = listOf("subtitles"),
            enabled = true,
            source = AddonSource.DEFAULT,
        ),
        StremioAddon(
            id = OPENSUBTITLES_PRO_ID,
            name = "OpenSubtitles PRO",
            version = "0.1.0",
            description = "مصدر إضافي موثوق للترجمات متعددة اللغات",
            url = "https://opensubtitlesv3-pro.dexter21767.com/manifest.json",
            types = listOf("movie", "series"),
            resources = listOf("subtitles"),
            enabled = true,
            source = AddonSource.DEFAULT,
        ),
        StremioAddon(
            id = SONIX_ADDONS_ID,
            name = "SONIX ADDONS",
            version = "5.1.0",
            description = "إضافة قنوات البث المباشر والصوت الخارجي",
            url = SONIX_ADDONS_URL,
            types = listOf("tv"),
            resources = listOf("catalog", "meta", "stream"),
            enabled = true,
            source = AddonSource.DEFAULT,
            configurationRequired = false,
        ),
    )

    private val defaultIds = defaultAddons.map { it.id.lowercase() }.toSet()

    fun isDefaultAddon(id: String): Boolean = id.trim().lowercase() in defaultIds

    fun isCanonicalSonixAudioUrl(url: String?): Boolean {
        val clean = url.orEmpty().trim().trimEnd('/').lowercase(Locale.ROOT)
        if (clean.isEmpty()) return false
        return clean == SONIX_ADDONS_URL.trimEnd('/').lowercase(Locale.ROOT) ||
            clean.contains("://$SONIX_ADDONS_HOST/") ||
            clean.endsWith("://$SONIX_ADDONS_HOST")
    }

    /**
     * Prevents third-party video addons (e.g. TvVoo) that share `org.stremio.vavoo.clean`
     * from colliding with or overwriting the built-in audio-only `SONIX ADDONS` record.
     */
    fun resolveNonCollidingVideoAddonId(
        rawId: String,
        manifestUrl: String,
        source: AddonSource,
    ): String {
        val cleanId = rawId.trim()
        if (source == AddonSource.DEFAULT ||
            !cleanId.equals(SONIX_ADDONS_ID, ignoreCase = true) ||
            isCanonicalSonixAudioUrl(manifestUrl)
        ) {
            return cleanId
        }
        val normalizedUrl = manifestUrl.trim().trimEnd('/').lowercase(Locale.ROOT)
        val digest = MessageDigest.getInstance("SHA-256").digest(normalizedUrl.toByteArray(Charsets.UTF_8))
        val suffix = digest.take(4).joinToString("") { "%02x".format(it) }
        return "$SONIX_VIDEO_ADDON_ID.$suffix"
    }

    fun isExcludedLegacyAddon(id: String?, name: String?): Boolean {
        val cleanId = id.orEmpty().trim().lowercase()
        val cleanName = name.orEmpty().trim().lowercase()
        return cleanId in EXCLUDED_LEGACY_IDS || cleanName == "sonix audio"
    }

    fun ensureDefaults(stored: List<StremioAddon>): List<StremioAddon> {
        val filtered = stored.filterNot { isExcludedLegacyAddon(it.id, it.name) }.toMutableList()
        for (seed in defaultAddons) {
            val normalizedSeedUrl = seed.url.trim().trimEnd('/')
            val idx = filtered.indexOfFirst { it.id.equals(seed.id, ignoreCase = true) }
                .takeIf { it >= 0 }
                ?: filtered.indexOfFirst { candidate ->
                    val sameUrl = candidate.url.trim().trimEnd('/').equals(normalizedSeedUrl, ignoreCase = true)
                    val isVideoVsAudio = seed.id.equals(SONIX_ADDONS_ID, ignoreCase = true) &&
                        candidate.isDedicatedVideoAddon()
                    sameUrl && !isVideoVsAudio
                }
            if (idx < 0) {
                filtered.add(seed)
            } else {
                val existing = filtered[idx]
                // Preserve all user-stored fields (enabled, url, catalogs, custom metadata, etc.)
                // across ALL protected auto-installed addons; only backfill missing blank fields from seed.
                filtered[idx] = existing.copy(
                    id = seed.id,
                    name = existing.name.ifBlank { seed.name },
                    version = existing.version.ifBlank { seed.version },
                    description = existing.description.ifBlank { seed.description },
                    url = existing.url.ifBlank { seed.url },
                    types = existing.types.ifEmpty { seed.types },
                    resources = existing.resources.ifEmpty { seed.resources },
                    hasSearchCatalog = existing.hasSearchCatalog || seed.hasSearchCatalog,
                    searchCatalogIdsByType = existing.searchCatalogIdsByType.ifEmpty { seed.searchCatalogIdsByType },
                    catalogs = existing.catalogs.ifEmpty { seed.catalogs },
                )
            }
        }
        return filtered.distinctBy { it.id.lowercase() }
    }
}
