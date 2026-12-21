package com.liquidtv.app.data.remote

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.liquidtv.app.data.audio.AudioHttpHeaderPolicy
import com.liquidtv.app.data.subtitles.SubtitlePipeline
import com.liquidtv.app.domain.model.AddonMarketResult
import com.liquidtv.app.domain.model.AddonSource
import com.liquidtv.app.domain.model.DefaultAddonsRegistry
import com.liquidtv.app.domain.model.MediaType
import com.liquidtv.app.domain.model.OnlineSubtitleResult
import com.liquidtv.app.domain.model.StremioAddon
import com.liquidtv.app.domain.model.StremioCatalogDescriptor
import com.liquidtv.app.domain.model.StremioResourceDescriptor
import com.liquidtv.app.domain.model.SubtitleLanguageCatalog
import com.liquidtv.app.domain.model.SubtitleMediaMetadata
import com.liquidtv.app.domain.model.TimedSubtitleCue
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

data class AddonEndpoints(
    val officialCatalogUrl: String = "https://api.strem.io/addonscollection.json",
    val communityCatalogPrimaryUrl: String = "https://stremio-addons.net/api/v0/addons?sort_by=stars&order=desc&limit=100&page=1",
    val communityCatalogFallbackUrl: String = "https://stremio-addons.com/addon_catalog/all/community.json",
    val cinemetaBaseUrl: String = "https://v3-cinemeta.strem.io",
)

data class ResolvedMediaIdentity(
    val type: String,
    val imdbId: String,
    val resourceId: String,
    val matchedTitle: String? = null,
)

data class SubtitleSearchOutcome(
    val identity: ResolvedMediaIdentity,
    val results: List<OnlineSubtitleResult>,
)

data class LoadedExternalSubtitle(
    val label: String,
    val language: String,
    val localFilePath: String,
    val extension: String,
    val cues: List<TimedSubtitleCue>,
)

data class StremioCatalogMeta(
    val id: String,
    val type: String,
    val name: String,
    val genres: List<String> = emptyList(),
    val poster: String? = null,
    val logo: String? = null,
    val background: String? = null,
    val description: String? = null,
    val releaseInfo: String? = null,
    val imdbRating: String? = null,
    val imdbId: String? = null,
)

data class StremioVideoItem(
    val id: String,
    val title: String,
    val season: Int,
    val episode: Int,
    val overview: String? = null,
    val thumbnail: String? = null,
    val released: String? = null,
)

data class StremioDetailedMeta(
    val id: String,
    val type: String,
    val name: String,
    val poster: String? = null,
    val background: String? = null,
    val logo: String? = null,
    val description: String? = null,
    val genres: List<String> = emptyList(),
    val releaseInfo: String? = null,
    val imdbRating: String? = null,
    val cast: List<String> = emptyList(),
    val director: List<String> = emptyList(),
    val imdbId: String? = null,
    val videos: List<StremioVideoItem> = emptyList(),
)

data class StremioStreamItem(
    val name: String = "",
    val title: String = "",
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val notWebReady: Boolean = false,
    val sourceAddonId: String? = null,
    val sourceAddonName: String? = null,
    val description: String = "",
    val isLive: Boolean? = null,
    val mimeType: String? = null,
    val filename: String? = null,
    val isLikelyAudioOnly: Boolean = false,
)

class AddonSchemaException(
    message: String,
) : IllegalStateException(message)

class AddonHttpStatusException(
    val statusCode: Int,
    message: String,
) : IllegalStateException(message)

@Singleton
class StremioAddonClient @Inject constructor(
    private val okHttpClient: OkHttpClient,
    @ApplicationContext private val context: Context,
) {
    var endpoints: AddonEndpoints = AddonEndpoints()

    suspend fun fetchMarketCatalogs(): AddonMarketResult = withContext(Dispatchers.IO) {
        val officialJson = fetchText(endpoints.officialCatalogUrl)
        val official = parseCatalogList(officialJson, AddonSource.OFFICIAL)

        var warning: String? = null
        val community = try {
            val primaryJson = fetchText(endpoints.communityCatalogPrimaryUrl)
            parseCatalogList(primaryJson, AddonSource.COMMUNITY)
        } catch (_: Exception) {
            try {
                val fallbackJson = fetchText(endpoints.communityCatalogFallbackUrl)
                parseCatalogList(fallbackJson, AddonSource.COMMUNITY)
            } catch (e: Exception) {
                warning = "تعذر تحميل إضافات المجتمع حالياً؛ تم عرض السوق الرسمي فقط."
                emptyList()
            }
        }

        AddonMarketResult(
            official = official.distinctBy { it.id },
            community = community.distinctBy { it.id },
            warningMessage = warning,
        )
    }

    suspend fun fetchAndNormalizeManifest(
        manifestUrl: String,
        source: AddonSource = AddonSource.CUSTOM,
        fallbackAddon: StremioAddon? = null,
    ): StremioAddon = withContext(Dispatchers.IO) {
        val normalizedUrl = normalizeManifestUrl(manifestUrl)
        require(normalizedUrl.startsWith("http://", true) || normalizedUrl.startsWith("https://", true)) {
            "أدخل رابط إضافة صالحاً يبدأ بـ https:// أو http://"
        }
        val body = fetchText(normalizedUrl)
        val json = JSONObject(body)
        val id = json.optString("id").trim().ifBlank { fallbackAddon?.id.orEmpty() }
        val name = json.optString("name").trim().ifBlank { fallbackAddon?.name.orEmpty() }
        require(id.isNotBlank() && name.isNotBlank()) {
            "ملف تعريف الإضافة غير مكتمل أو لا يحتوي على معرّف واسم صالحين."
        }
        require(!DefaultAddonsRegistry.isExcludedLegacyAddon(id, name)) {
            "هذه الإضافة غير مدعومة في SONIX ADDONS."
        }
        normalizeAddonObject(
            raw = json,
            source = source,
            explicitUrl = normalizedUrl,
            fallback = fallbackAddon,
        ) ?: throw IllegalArgumentException("تعذر قراءة بيانات الإضافة من الرابط.")
    }

    suspend fun resolveImdb(
        metadata: SubtitleMediaMetadata,
        installedAddons: List<StremioAddon>,
    ): ResolvedMediaIdentity = withContext(Dispatchers.IO) {
        require(metadata.isSearchEligible) {
            "البحث عن الترجمة متاح للأفلام والحلقات فقط."
        }
        val directImdb = metadata.imdbId?.trim()?.takeIf { IMDB_REGEX.matches(it) }
        val type = if (metadata.mediaType == MediaType.SERIES_EPISODE) "series" else "movie"
        if (directImdb != null) {
            val resourceId = formatResourceId(
                imdbId = directImdb,
                isSeries = type == "series",
                season = metadata.seasonNumber,
                episode = metadata.episodeNumber,
            )
            return@withContext ResolvedMediaIdentity(type, directImdb, resourceId, metadata.effectiveSearchTitle)
        }

        val rawTitle = metadata.effectiveSearchTitle.trim()
        require(rawTitle.isNotBlank()) { "اسم المحتوى غير متوفر للبحث عن الترجمة." }

        val titleQueries = buildSearchQueries(rawTitle)
        val candidates = mutableListOf<CatalogCandidate>()

        for (query in titleQueries) {
            val cinemetaUrl = "${endpoints.cinemetaBaseUrl.trimEnd('/')}/catalog/$type/top/search=${encodePathParam(query)}.json"
            runCatching {
                val jsonText = fetchText(cinemetaUrl)
                extractMetas(jsonText).forEach { candidates += it }
            }
            if (candidates.any { IMDB_REGEX.matches(it.imdbId) }) break
        }

        if (candidates.none { IMDB_REGEX.matches(it.imdbId) }) {
            val enabledAddons = installedAddons.filter {
                it.enabled && !DefaultAddonsRegistry.isExcludedLegacyAddon(it.id, it.name)
            }
            for (addon in enabledAddons) {
                val catalogIds = discoverSearchCatalogIds(addon, type)
                val base = addon.baseUrl()
                for (catalogId in catalogIds) {
                    for (query in titleQueries) {
                        val url = "$base/catalog/$type/${encodePathParam(catalogId)}/search=${encodePathParam(query)}.json"
                        runCatching {
                            extractMetas(fetchText(url)).forEach { candidates += it }
                        }
                    }
                }
            }
        }

        val targetNormalized = normalizeForMatch(titleQueries.lastOrNull() ?: rawTitle)
        val validCandidates = candidates
            .filter { IMDB_REGEX.matches(it.imdbId) }
            .distinctBy { it.imdbId }
            .sortedWith(
                compareBy<CatalogCandidate> { candidate ->
                    val norm = normalizeForMatch(candidate.name)
                    when {
                        norm == targetNormalized -> 0
                        norm.contains(targetNormalized) || targetNormalized.contains(norm) -> 1
                        else -> 2
                    }
                }.thenByDescending { candidate ->
                    tokenOverlapScore(normalizeTokens(candidate.name), normalizeTokens(titleQueries.lastOrNull() ?: rawTitle))
                }
            )

        val match = validCandidates.firstOrNull()
            ?: throw IllegalStateException("لم يتم العثور على معرّف مطابق في الإضافات المثبتة.")

        val resourceId = formatResourceId(
            imdbId = match.imdbId,
            isSeries = type == "series",
            season = metadata.seasonNumber,
            episode = metadata.episodeNumber,
        )
        ResolvedMediaIdentity(
            type = type,
            imdbId = match.imdbId,
            resourceId = resourceId,
            matchedTitle = match.name.ifBlank { rawTitle },
        )
    }

    suspend fun searchSubtitles(
        metadata: SubtitleMediaMetadata,
        preferredLanguage: String,
        installedAddons: List<StremioAddon>,
    ): SubtitleSearchOutcome = withContext(Dispatchers.IO) {
        val identity = resolveImdb(metadata, installedAddons)
        val normalizedPref = SubtitleLanguageCatalog.normalize(preferredLanguage).ifBlank { "all" }

        val subtitleAddons = installedAddons.filter { addon ->
            addon.enabled &&
                !DefaultAddonsRegistry.isExcludedLegacyAddon(addon.id, addon.name) &&
                addon.id != DefaultAddonsRegistry.CINEMETA_ID &&
                addon.supportsResource("subtitles") &&
                !addon.configurationRequired &&
                !addon.url.contains("/[config]/")
        }

        if (subtitleAddons.isEmpty()) {
            return@withContext SubtitleSearchOutcome(identity, emptyList())
        }

        val encodedResourceId = URLEncoder.encode(identity.resourceId, "UTF-8").replace("+", "%20")
        val allResults = coroutineScope {
            subtitleAddons.map { addon ->
                async {
                    val base = addon.baseUrl()
                    val url = "$base/subtitles/${identity.type}/$encodedResourceId.json"
                    runCatching {
                        val payload = fetchText(url)
                        val root = JSONObject(payload)
                        val rows = root.optJSONArray("subtitles") ?: return@runCatching emptyList()
                        buildList {
                            for (i in 0 until rows.length()) {
                                val row = rows.optJSONObject(i) ?: continue
                                val subUrl = row.optString("url").trim()
                                if (!subUrl.startsWith("http://", true) && !subUrl.startsWith("https://", true)) continue
                                val rawLang = row.optString("lang").ifBlank { row.optString("language") }
                                val lang = SubtitleLanguageCatalog.normalize(rawLang)
                                if (normalizedPref != "all" && lang != normalizedPref && !lang.startsWith("$normalizedPref-")) {
                                    continue
                                }
                                val label = row.optString("label").trim()
                                    .ifBlank { row.optString("title").trim() }
                                    .ifBlank { rawLang.trim() }
                                    .ifBlank { addon.name }
                                add(
                                    OnlineSubtitleResult(
                                        url = subUrl,
                                        label = label,
                                        language = lang.ifBlank { "und" },
                                        addonName = addon.name,
                                    )
                                )
                            }
                        }
                    }.getOrElse { emptyList() }
                }
            }.awaitAll().flatten()
        }

        val deduped = allResults
            .distinctBy { it.url }
            .sortedWith(
                compareBy<OnlineSubtitleResult> {
                    if (normalizedPref != "all" && it.language == normalizedPref) 0 else 1
                }.thenBy { it.addonName.lowercase(Locale.ROOT) }
            )

        SubtitleSearchOutcome(identity = identity, results = deduped)
    }

    suspend fun fetchCatalogDescriptors(
        addon: StremioAddon,
        forceRefresh: Boolean = false,
    ): List<StremioCatalogDescriptor> =
        withContext(Dispatchers.IO) {
            if (!forceRefresh && addon.catalogs.isNotEmpty()) return@withContext addon.catalogs
            val body = fetchText(addon.url)
            val manifest = parseJsonObject(body, "تعذر قراءة ملف تعريف الإضافة (${addon.name})")
            extractCatalogDescriptors(manifest)
        }

    suspend fun fetchAddonCatalog(
        addon: StremioAddon,
        catalogId: String,
        type: String = "tv",
        extraQuery: String? = null,
    ): List<StremioCatalogMeta> = withContext(Dispatchers.IO) {
        val base = addon.baseUrl()
        val encodedType = encodePathParam(type)
        val encodedCatalog = encodePathParam(catalogId)
        val extraSuffix = extraQuery?.trim()?.trimStart('/')?.takeIf { it.isNotEmpty() }?.let { "/$it" }.orEmpty()
        val url = "$base/catalog/$encodedType/$encodedCatalog$extraSuffix.json"
        val payload = fetchText(url, callTimeoutMs = ADDON_CATALOG_TIMEOUT_MS)
        val root = parseJsonObject(payload, "استجابة كتالوج غير صالحة من ${addon.name} ($type/$catalogId)")
        val remoteError = root.optString("error").trim().takeIf { it.isNotBlank() && !it.equals("null", true) }
        if (remoteError != null && !root.has("metas")) {
            throw AddonSchemaException("خطأ من ${addon.name} ($type/$catalogId): $remoteError")
        }
        val metas = root.optJSONArray("metas")
            ?: throw AddonSchemaException("استجابة الكتالوج لا تحتوي على مصفوفة metas صالحة (${addon.name}: $type/$catalogId)")
        buildList {
            for (i in 0 until metas.length()) {
                val obj = metas.optJSONObject(i) ?: continue
                val id = obj.optString("id").trim()
                val name = obj.optString("name").trim().ifBlank { obj.optString("title").trim() }
                if (id.isBlank() || name.isBlank()) continue
                val metaType = obj.optString("type").trim().ifBlank { type }
                val genres = extractStringList(obj.optJSONArray("genres")) { it.toString() }
                    .ifEmpty { extractStringList(obj.optJSONArray("genre")) { it.toString() } }
                val poster = obj.optString("poster").trim().takeIf { it.isNotBlank() }
                val logo = obj.optString("logo").trim().takeIf { it.isNotBlank() }
                val background = obj.optString("background").trim().takeIf { it.isNotBlank() }
                val description = obj.optString("description").trim().takeIf { it.isNotBlank() }
                val releaseInfo = obj.optString("releaseInfo").trim()
                    .ifBlank { obj.optString("year").trim() }
                    .takeIf { it.isNotBlank() }
                val imdbRating = obj.optString("imdbRating").trim().takeIf { it.isNotBlank() }
                val imdbId = obj.optString("imdb_id").trim()
                    .takeIf { IMDB_REGEX.matches(it) }
                    ?: id.takeIf { IMDB_REGEX.matches(it) }
                add(
                    StremioCatalogMeta(
                        id = id,
                        type = metaType,
                        name = name,
                        genres = genres,
                        poster = poster,
                        logo = logo,
                        background = background,
                        description = description,
                        releaseInfo = releaseInfo,
                        imdbRating = imdbRating,
                        imdbId = imdbId,
                    ),
                )
            }
        }
    }

    /**
     * Fetches full metadata and (for series) episode video entries from an addon's `/meta/` resource.
     */
    suspend fun fetchAddonMeta(
        addon: StremioAddon,
        type: String,
        itemId: String,
    ): StremioDetailedMeta? = withContext(Dispatchers.IO) {
        val base = addon.baseUrl()
        val encodedType = encodePathParam(type)
        val encodedItemId = encodePathParam(itemId)
        val url = "$base/meta/$encodedType/$encodedItemId.json"
        val payload = fetchText(url, callTimeoutMs = ADDON_CATALOG_TIMEOUT_MS)
        val root = parseJsonObject(payload, "استجابة بيانات وصفية غير صالحة من ${addon.name} ($type/$itemId)")
        val remoteError = root.optString("error").trim().takeIf { it.isNotBlank() && !it.equals("null", true) }
        if (remoteError != null && !root.has("meta")) {
            throw AddonSchemaException("خطأ من ${addon.name} ($type/$itemId): $remoteError")
        }
        val metaObj = root.optJSONObject("meta") ?: return@withContext null
        val id = metaObj.optString("id").trim().ifBlank { itemId }
        val name = metaObj.optString("name").trim().ifBlank { metaObj.optString("title").trim() }
        if (name.isBlank()) return@withContext null
        val metaType = metaObj.optString("type").trim().ifBlank { type }
        val genres = extractStringList(metaObj.optJSONArray("genres")) { it.toString() }
            .ifEmpty { extractStringList(metaObj.optJSONArray("genre")) { it.toString() } }
        val cast = extractStringList(metaObj.optJSONArray("cast")) { it.toString() }
        val director = extractStringList(metaObj.optJSONArray("director")) { it.toString() }
        val imdbId = metaObj.optString("imdb_id").trim()
            .takeIf { IMDB_REGEX.matches(it) }
            ?: id.takeIf { IMDB_REGEX.matches(it) }
            ?: itemId.takeIf { IMDB_REGEX.matches(it) }

        val videosArr = metaObj.optJSONArray("videos")
        val videos = buildList {
            if (videosArr != null) {
                for (i in 0 until videosArr.length()) {
                    val v = videosArr.optJSONObject(i) ?: continue
                    val vidId = v.optString("id").trim()
                    if (vidId.isBlank()) continue
                    val season = v.optInt("season", 1).coerceAtLeast(0)
                    val episode = v.optInt("episode", v.optInt("number", i + 1)).coerceAtLeast(1)
                    val title = v.optString("title").trim()
                        .ifBlank { v.optString("name").trim() }
                        .ifBlank { "الحلقة $episode" }
                    add(
                        StremioVideoItem(
                            id = vidId,
                            title = title,
                            season = if (season == 0) 1 else season,
                            episode = episode,
                            overview = v.optString("overview").trim()
                                .ifBlank { v.optString("description").trim() }
                                .takeIf { it.isNotBlank() },
                            thumbnail = v.optString("thumbnail").trim().takeIf { it.isNotBlank() },
                            released = v.optString("released").trim().takeIf { it.isNotBlank() },
                        ),
                    )
                }
            }
        }

        StremioDetailedMeta(
            id = id,
            type = metaType,
            name = name,
            poster = metaObj.optString("poster").trim().takeIf { it.isNotBlank() },
            background = metaObj.optString("background").trim().takeIf { it.isNotBlank() },
            logo = metaObj.optString("logo").trim().takeIf { it.isNotBlank() },
            description = metaObj.optString("description").trim().takeIf { it.isNotBlank() },
            genres = genres,
            releaseInfo = metaObj.optString("releaseInfo").trim()
                .ifBlank { metaObj.optString("year").trim() }
                .takeIf { it.isNotBlank() },
            imdbRating = metaObj.optString("imdbRating").trim().takeIf { it.isNotBlank() },
            cast = cast,
            director = director,
            imdbId = imdbId,
            videos = videos,
        )
    }

    /**
     * Fetches playable streams for content addons (Live TV channels, Movies, Series episodes)
     * WITHOUT applying the Audio Addons CLEAN/NO_FREEZE filter policy.
     */
    suspend fun fetchAddonContentStreams(
        addon: StremioAddon,
        type: String,
        itemId: String,
    ): List<StremioStreamItem> = fetchAddonStreamsInternal(
        addon = addon,
        type = type,
        itemId = itemId,
        applyAudioSourcePolicy = false,
    )

    suspend fun fetchAddonStreams(
        addon: StremioAddon,
        type: String,
        itemId: String,
    ): List<StremioStreamItem> = fetchAddonStreamsInternal(
        addon = addon,
        type = type,
        itemId = itemId,
        applyAudioSourcePolicy = true,
    )

    private suspend fun fetchAddonStreamsInternal(
        addon: StremioAddon,
        type: String,
        itemId: String,
        applyAudioSourcePolicy: Boolean,
    ): List<StremioStreamItem> = withContext(Dispatchers.IO) {
        val base = addon.baseUrl()
        val encodedType = encodePathParam(type)
        val encodedItemId = if (applyAudioSourcePolicy) {
            encodePathParam(itemId)
        } else {
            encodeVideoStreamItemId(itemId)
        }
        val url = "$base/stream/$encodedType/$encodedItemId.json"
        val payload = fetchText(url, callTimeoutMs = ADDON_STREAM_TIMEOUT_MS)
        val root = parseJsonObject(payload, "استجابة روابط بث غير صالحة من ${addon.name} ($type/$itemId)")
        val remoteError = root.optString("error").trim().takeIf { it.isNotBlank() && !it.equals("null", true) }
        if (remoteError != null && !root.has("streams")) {
            throw AddonSchemaException("خطأ من ${addon.name} ($type/$itemId): $remoteError")
        }
        val rows = root.optJSONArray("streams")
            ?: throw AddonSchemaException("استجابة البث لا تحتوي على مصفوفة streams صالحة (${addon.name}: $type/$itemId)")
        val parsedItems = buildList {
            for (i in 0 until rows.length()) {
                val obj = rows.optJSONObject(i) ?: continue
                val streamUrl = obj.optString("url").trim()
                if (!streamUrl.startsWith("http://", true) && !streamUrl.startsWith("https://", true)) {
                    continue
                }
                val name = obj.optString("name").trim()
                val description = obj.optString("description").trim()
                val title = obj.optString("title").trim()
                    .ifBlank { description }
                val hints = obj.optJSONObject("behaviorHints")
                val notWebReady = hints?.optBoolean("notWebReady", false) == true
                val isLiveHint = if (hints != null && hints.has("isLive")) hints.optBoolean("isLive") else null
                val filenameHint = hints?.optString("filename")?.trim()?.takeIf { it.isNotBlank() }
                val rawMimeHint = if (!applyAudioSourcePolicy) {
                    hints?.optString("mimeType")?.trim()?.takeIf { it.isNotBlank() }
                        ?: obj.optString("mimeType").trim().takeIf { it.isNotBlank() }
                        ?: obj.optString("contentType").trim().takeIf { it.isNotBlank() }
                } else {
                    null
                }
                val proxyHeadersObj = hints?.optJSONObject("proxyHeaders")
                val rawHeaders = buildMap {
                    extractHeadersObject(hints?.optJSONObject("headers"), this)
                    extractHeadersObject(obj.optJSONObject("headers"), this)
                    if (proxyHeadersObj != null && proxyHeadersObj.optJSONObject("request") == null) {
                        extractHeadersObject(proxyHeadersObj, this)
                    }
                    extractHeadersObject(proxyHeadersObj?.optJSONObject("request"), this)
                }
                val headers = if (applyAudioSourcePolicy) {
                    AudioHttpHeaderPolicy.normalizeHeaders(rawHeaders)
                } else {
                    com.liquidtv.app.player.VideoHttpHeaderPolicy.normalizeHeaders(rawHeaders)
                }
                val normalizedMime = if (!applyAudioSourcePolicy) {
                    com.liquidtv.app.player.VideoHttpHeaderPolicy.normalizeMimeType(rawMimeHint)
                } else {
                    null
                }
                val likelyAudioOnly = if (!applyAudioSourcePolicy) {
                    com.liquidtv.app.player.VideoHttpHeaderPolicy.isAudioAddonStream(
                        url = streamUrl,
                        name = name,
                        title = title,
                        description = description,
                        mimeType = normalizedMime,
                        sourceAddonId = addon.id,
                    )
                } else {
                    false
                }
                add(
                    StremioStreamItem(
                        name = name,
                        title = title,
                        url = streamUrl,
                        headers = headers,
                        notWebReady = notWebReady,
                        sourceAddonId = addon.id,
                        sourceAddonName = addon.name,
                        description = description,
                        isLive = isLiveHint,
                        mimeType = normalizedMime,
                        filename = filenameHint,
                        isLikelyAudioOnly = likelyAudioOnly,
                    ),
                )
            }
        }
        if (applyAudioSourcePolicy && com.liquidtv.app.data.audio.AddonAudioSourcePolicy.isAudioAddon(addon)) {
            com.liquidtv.app.data.audio.AddonAudioSourcePolicy.filterAllowedStreamItems(parsedItems)
        } else {
            parsedItems
        }
    }

    suspend fun downloadAndParseSubtitle(
        subtitleUrl: String,
        labelHint: String,
        preferredLang: String = "und",
    ): LoadedExternalSubtitle = withContext(Dispatchers.IO) {
        val trimmed = subtitleUrl.trim()
        require(trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) {
            "يجب أن يبدأ رابط الترجمة بـ http:// أو https://"
        }

        val req = Request.Builder()
            .url(trimmed)
            .header("Accept", "text/plain, text/vtt, application/x-subrip, application/zip, application/octet-stream, */*")
            .build()

        okHttpClient.newCall(req).execute().use { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("تعذر تنزيل الترجمة من الخادم حالياً")
            }
            val body = response.body ?: throw IllegalStateException("استجابة فارغة من خادم الترجمة")
            val contentLength = body.contentLength()
            require(contentLength <= SubtitlePipeline.MAX_SUBTITLE_BYTES) {
                "حجم ملف الترجمة أكبر من الحد المسموح (20MB)"
            }
            val rawBytes = readStreamBounded(body.byteStream(), SubtitlePipeline.MAX_SUBTITLE_BYTES)
            val parsed = SubtitlePipeline.decodeAndParse(
                rawBytes = rawBytes,
                contentEncoding = response.header("Content-Encoding"),
                sourceUrlOrName = trimmed,
                contentDisposition = response.header("Content-Disposition"),
            )

            val savedFile = persistCleanSubtitleFile(
                key = trimmed,
                extension = parsed.decoded.extension,
                content = parsed.decoded.text,
            )

            val resolvedLabel = labelHint.trim().ifBlank { parsed.decoded.fileName }
            val detectedLang = SubtitlePipeline.detectLanguage(resolvedLabel, parsed.decoded.fileName)
                .takeIf { it != "und" }
                ?: preferredLang.ifBlank { "und" }

            LoadedExternalSubtitle(
                label = resolvedLabel,
                language = detectedLang,
                localFilePath = savedFile.absolutePath,
                extension = parsed.decoded.extension,
                cues = parsed.cues,
            )
        }
    }

    suspend fun readAndParseLocalUri(uri: Uri): LoadedExternalSubtitle = withContext(Dispatchers.IO) {
        val displayName = resolveUriDisplayName(uri) ?: "local_subtitle.srt"
        val rawBytes = context.contentResolver.openInputStream(uri)?.use { stream ->
            readStreamBounded(stream, SubtitlePipeline.MAX_SUBTITLE_BYTES)
        } ?: throw IllegalStateException("تعذر فتح ملف الترجمة المختار")

        val parsed = SubtitlePipeline.decodeAndParse(
            rawBytes = rawBytes,
            contentEncoding = null,
            sourceUrlOrName = displayName,
            contentDisposition = null,
        )
        val savedFile = persistCleanSubtitleFile(
            key = uri.toString(),
            extension = parsed.decoded.extension,
            content = parsed.decoded.text,
        )
        val label = displayName.substringAfterLast('/')
        val lang = SubtitlePipeline.detectLanguage(label, parsed.decoded.fileName)
        LoadedExternalSubtitle(
            label = label,
            language = lang,
            localFilePath = savedFile.absolutePath,
            extension = parsed.decoded.extension,
            cues = parsed.cues,
        )
    }

    private fun resolveUriDisplayName(uri: Uri): String? {
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) return cursor.getString(idx)
                }
            }
        }
        return uri.lastPathSegment
    }

    private fun persistCleanSubtitleFile(key: String, extension: String, content: String): File {
        val dir = File(context.filesDir, "subtitles").apply { mkdirs() }
        // Keep subtitle cache bounded (max 15 most recent files)
        dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(14)?.forEach { old ->
            runCatching { old.delete() }
        }
        val hash = sha256Short(key)
        val safeExt = extension.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }.ifBlank { "srt" }
        val file = File(dir, "sub_$hash.$safeExt")
        file.writeText(content, Charsets.UTF_8)
        return file
    }

    private fun discoverSearchCatalogIds(addon: StremioAddon, type: String): List<String> {
        addon.searchCatalogIdsByType[type]?.takeIf { it.isNotEmpty() }?.let { return it }
        return runCatching {
            val manifestJson = JSONObject(fetchText(addon.url))
            extractSearchCatalogIds(manifestJson)[type].orEmpty()
        }.getOrElse { emptyList() }
    }

    private fun fetchText(url: String, callTimeoutMs: Long? = null): String {
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/json, text/plain, */*")
            .build()
        val client = if (callTimeoutMs != null) {
            okHttpClient.newBuilder()
                .connectTimeout(minOf(callTimeoutMs, 6_000L), TimeUnit.MILLISECONDS)
                .readTimeout(callTimeoutMs, TimeUnit.MILLISECONDS)
                .callTimeout(callTimeoutMs, TimeUnit.MILLISECONDS)
                .build()
        } else {
            okHttpClient
        }
        client.newCall(req).execute().use { response ->
            if (!response.isSuccessful) {
                val msg = when (response.code) {
                    401, 403 -> "تم رفض الوصول من خادم الإضافة (HTTP ${response.code})"
                    404, 410 -> "مسار البث غير متوفر في الإضافة (HTTP ${response.code})"
                    429 -> "تم تجاوز حد الطلبات على خادم الإضافة (HTTP 429)"
                    in 500..599 -> "خادم الإضافة غير متاح مؤقتاً (HTTP ${response.code})"
                    else -> "تعذر الاتصال بخادم الإضافة حالياً (HTTP ${response.code})"
                }
                throw AddonHttpStatusException(response.code, msg)
            }
            val body = response.body ?: throw IllegalStateException("استجابة فارغة من خادم الإضافة")
            val bytes = readStreamBounded(body.byteStream(), MAX_JSON_BYTES)
            return bytes.toString(Charsets.UTF_8)
        }
    }

    private fun readStreamBounded(input: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            require(total <= maxBytes) { "حجم الملف أكبر من الحد المسموح (${maxBytes / (1024 * 1024)}MB)" }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    fun parseCatalogList(jsonPayload: String, source: AddonSource): List<StremioAddon> {
        val parsed = JSONTokener(jsonPayload.trim()).nextValue()
        val array = when (parsed) {
            is JSONArray -> parsed
            is JSONObject -> {
                listOf("addons", "data", "results", "items")
                    .firstNotNullOfOrNull { parsed.optJSONArray(it) }
                    ?: JSONArray()
            }
            else -> JSONArray()
        }
        val list = mutableListOf<StremioAddon>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val normalized = normalizeAddonObject(obj, source) ?: continue
            if (!DefaultAddonsRegistry.isExcludedLegacyAddon(normalized.id, normalized.name)) {
                list += normalized
            }
        }
        return list
    }

    fun normalizeAddonObject(
        raw: JSONObject,
        source: AddonSource,
        explicitUrl: String? = null,
        fallback: StremioAddon? = null,
    ): StremioAddon? {
        val manifest = raw.optJSONObject("manifest") ?: raw
        val transportObj = raw.optJSONObject("transport")
        val rawUrl = explicitUrl
            ?: raw.optString("manifestUrl").takeIf { it.isNotBlank() }
            ?: raw.optString("transportUrl").takeIf { it.isNotBlank() }
            ?: raw.optString("manifest_url").takeIf { it.isNotBlank() }
            ?: transportObj?.optString("url")?.takeIf { it.isNotBlank() }
            ?: raw.optString("url").takeIf { it.isNotBlank() }
            ?: fallback?.url.orEmpty()

        val trimmedUrl = rawUrl.trim()
        if (!trimmedUrl.startsWith("http://", true) && !trimmedUrl.startsWith("https://", true)) {
            return null
        }

        val name = raw.optString("name").trim()
            .ifBlank { manifest.optString("name").trim() }
            .ifBlank { raw.optString("title").trim() }
            .ifBlank { fallback?.name.orEmpty() }
        if (name.isBlank()) return null

        val normalizedUrl = normalizeManifestUrl(trimmedUrl)
        val rawId = raw.optString("id").trim()
            .ifBlank { manifest.optString("id").trim() }
            .ifBlank { fallback?.id.orEmpty() }
            .ifBlank { normalizedUrl }

        if (DefaultAddonsRegistry.isExcludedLegacyAddon(rawId, name)) return null

        val effectiveSource = fallback?.source ?: source
        val id = if (fallback?.id?.equals(DefaultAddonsRegistry.SONIX_ADDONS_ID, ignoreCase = true) == true) {
            rawId
        } else {
            DefaultAddonsRegistry.resolveNonCollidingVideoAddonId(
                rawId = rawId,
                manifestUrl = normalizedUrl,
                source = effectiveSource,
            )
        }

        val version = raw.optString("version").trim()
            .ifBlank { manifest.optString("version").trim() }
            .ifBlank { fallback?.version.orEmpty() }
        val description = raw.optString("description").trim()
            .ifBlank { manifest.optString("description").trim() }
            .ifBlank { fallback?.description.orEmpty() }

        val resourceDescriptors = extractResourceDescriptors(manifest.optJSONArray("resources"))
            .ifEmpty { fallback?.resourceDescriptors.orEmpty() }
        val resources = resourceDescriptors.map { it.name }.distinct()
            .ifEmpty { fallback?.resources.orEmpty() }

        val searchCatalogs = extractSearchCatalogIds(manifest)
        val catalogDescriptors = extractCatalogDescriptors(manifest)
            .ifEmpty { fallback?.catalogs.orEmpty() }
        val idPrefixes = extractStringList(manifest.optJSONArray("idPrefixes")) { it.toString() }
            .ifEmpty { fallback?.idPrefixes.orEmpty() }

        val derivedTypesFromDescriptors = buildList {
            catalogDescriptors.forEach { add(it.type) }
            resourceDescriptors.forEach { addAll(it.types) }
        }.map { it.trim() }.filter { it.isNotBlank() }.distinct()

        val types = extractStringList(manifest.optJSONArray("types")) { it.toString() }
            .ifEmpty { derivedTypesFromDescriptors }
            .ifEmpty { fallback?.types.orEmpty() }
            .ifEmpty { listOf("movie", "series") }

        val behaviorHints = manifest.optJSONObject("behaviorHints")
        val configRequired = raw.optBoolean("configurationRequired", false) ||
            (behaviorHints?.optBoolean("configurationRequired", false) == true) ||
            normalizedUrl.contains("/[config]/")

        val explicitConfigureUrl = raw.optString("configureUrl").trim()
            .ifBlank { manifest.optString("configureUrl").trim() }
        val derivedConfigureUrl = if (configRequired && explicitConfigureUrl.isBlank()) {
            normalizedUrl
                .replace("/[config]", "")
                .replace(Regex("/manifest\\.json(?:\\?.*)?$", RegexOption.IGNORE_CASE), "")
                .trimEnd('/') + "/configure"
        } else {
            explicitConfigureUrl
        }

        return StremioAddon(
            id = id,
            name = name,
            version = version,
            description = description,
            url = normalizedUrl,
            types = types,
            resources = resources,
            enabled = if (raw.has("enabled")) raw.optBoolean("enabled", true) else (fallback?.enabled ?: true),
            source = fallback?.source ?: source,
            configurationRequired = configRequired,
            configureUrl = derivedConfigureUrl,
            hasSearchCatalog = searchCatalogs.values.any { it.isNotEmpty() } || (fallback?.hasSearchCatalog == true),
            searchCatalogIdsByType = if (searchCatalogs.isNotEmpty()) searchCatalogs else fallback?.searchCatalogIdsByType.orEmpty(),
            catalogs = catalogDescriptors,
            idPrefixes = idPrefixes,
            resourceDescriptors = resourceDescriptors,
        )
    }

    private fun parseJsonObject(payload: String, errorMessage: String): JSONObject {
        val trimmed = payload.trim()
        if (trimmed.isEmpty()) throw AddonSchemaException("$errorMessage (استجابة فارغة)")
        return runCatching { JSONObject(trimmed) }
            .getOrElse { throw AddonSchemaException(errorMessage) }
    }

    private fun extractResourceDescriptors(array: JSONArray?): List<StremioResourceDescriptor> {
        if (array == null) return emptyList()
        val merged = linkedMapOf<String, StremioResourceDescriptor>()
        for (i in 0 until array.length()) {
            val item = array.opt(i) ?: continue
            when (item) {
                is String -> {
                    val name = item.trim()
                    if (name.isNotBlank() && !merged.containsKey(name.lowercase(Locale.ROOT))) {
                        merged[name.lowercase(Locale.ROOT)] = StremioResourceDescriptor(name = name)
                    }
                }
                is JSONObject -> {
                    val name = item.optString("name").trim()
                    if (name.isBlank()) continue
                    val types = extractStringList(item.optJSONArray("types")) { it.toString() }
                    val prefixes = extractStringList(item.optJSONArray("idPrefixes")) { it.toString() }
                    val key = name.lowercase(Locale.ROOT)
                    val prev = merged[key]
                    merged[key] = if (prev == null) {
                        StremioResourceDescriptor(name = name, types = types, idPrefixes = prefixes)
                    } else {
                        StremioResourceDescriptor(
                            name = prev.name,
                            types = (prev.types + types).distinct(),
                            idPrefixes = (prev.idPrefixes + prefixes).distinct(),
                        )
                    }
                }
            }
        }
        return merged.values.toList()
    }

    private fun extractHeadersObject(obj: JSONObject?, out: MutableMap<String, String>) {
        if (obj == null) return
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()?.trim().orEmpty()
            if (k.isBlank() || obj.isNull(k)) continue
            val rawVal = obj.opt(k) ?: continue
            if (rawVal is JSONObject || rawVal is JSONArray) continue
            val v = rawVal.toString().trim()
            if (v.isNotBlank() && !v.equals("null", ignoreCase = true)) {
                out[k] = v
            }
        }
    }

    private fun extractCatalogDescriptors(manifest: JSONObject): List<StremioCatalogDescriptor> {
        val catalogs = manifest.optJSONArray("catalogs") ?: return emptyList()
        return buildList {
            for (i in 0 until catalogs.length()) {
                val cat = catalogs.optJSONObject(i) ?: continue
                val type = cat.optString("type").trim()
                val id = cat.optString("id").trim()
                if (type.isBlank() || id.isBlank()) continue
                val name = cat.optString("name").trim()
                val extraNames = mutableListOf<String>()
                val extraRequiredNames = mutableListOf<String>()
                val extraOptions = linkedMapOf<String, List<String>>()
                var searchRequired = false
                val extra = cat.optJSONArray("extra")
                if (extra != null) {
                    for (j in 0 until extra.length()) {
                        val extraObj = extra.optJSONObject(j) ?: continue
                        val eName = extraObj.optString("name").trim()
                        if (eName.isNotBlank()) {
                            extraNames += eName
                            val opts = extractStringList(extraObj.optJSONArray("options")) { it.toString() }
                            if (opts.isNotEmpty()) {
                                extraOptions[eName] = opts
                            }
                            if (extraObj.optBoolean("isRequired", false)) {
                                extraRequiredNames += eName
                                if (eName == "search") {
                                    searchRequired = true
                                }
                            }
                        }
                    }
                }
                val extraSupported = cat.optJSONArray("extraSupported")
                if (extraSupported != null) {
                    for (j in 0 until extraSupported.length()) {
                        val eName = extraSupported.optString(j).trim()
                        if (eName.isNotBlank() && eName !in extraNames) extraNames += eName
                    }
                }
                val extraRequired = cat.optJSONArray("extraRequired")
                if (extraRequired != null) {
                    for (j in 0 until extraRequired.length()) {
                        val reqName = extraRequired.optString(j).trim()
                        if (reqName.isNotBlank()) {
                            if (reqName !in extraRequiredNames) extraRequiredNames += reqName
                            if (reqName == "search") searchRequired = true
                        }
                    }
                }
                add(
                    StremioCatalogDescriptor(
                        type = type,
                        id = id,
                        name = name,
                        extraNames = extraNames.distinct(),
                        searchRequired = searchRequired,
                        extraRequired = extraRequiredNames.distinct(),
                        extraOptions = extraOptions,
                    ),
                )
            }
        }
    }

    private fun extractSearchCatalogIds(manifest: JSONObject): Map<String, List<String>> {
        val result = mutableMapOf<String, MutableList<String>>()
        for (descriptor in extractCatalogDescriptors(manifest)) {
            if ("search" in descriptor.extraNames) {
                result.getOrPut(descriptor.type) { mutableListOf() }.add(descriptor.id)
            }
        }
        return result
    }

    private fun extractStringList(array: JSONArray?, mapper: (Any) -> String): List<String> {
        if (array == null) return emptyList()
        return buildList {
            for (i in 0 until array.length()) {
                val value = array.opt(i) ?: continue
                val str = mapper(value).trim()
                if (str.isNotBlank()) add(str)
            }
        }.distinct()
    }

    private fun extractMetas(jsonPayload: String): List<CatalogCandidate> {
        val obj = JSONObject(jsonPayload)
        val metas = obj.optJSONArray("metas") ?: return emptyList()
        return buildList {
            for (i in 0 until metas.length()) {
                val m = metas.optJSONObject(i) ?: continue
                val imdb = m.optString("imdb_id").ifBlank { m.optString("id") }.trim()
                val name = m.optString("name").ifBlank { m.optString("title") }.trim()
                if (imdb.isNotBlank()) add(CatalogCandidate(imdb, name))
            }
        }
    }

    private fun buildSearchQueries(rawTitle: String): List<String> {
        val trimmed = rawTitle.trim()
        val cleaned = cleanMediaTitle(trimmed)
        return listOf(trimmed, cleaned)
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
    }

    companion object {
        private const val MAX_JSON_BYTES = 10 * 1024 * 1024
        private const val ADDON_CATALOG_TIMEOUT_MS = 15_000L
        private const val ADDON_STREAM_TIMEOUT_MS = 8_000L
        private val IMDB_REGEX = Regex("^tt\\d+$")

        fun normalizeManifestUrl(url: String): String {
            val trimmed = url.trim()
            val fragmentIdx = trimmed.indexOf('#')
            val withoutFragment = if (fragmentIdx >= 0) trimmed.substring(0, fragmentIdx) else trimmed
            val queryIdx = withoutFragment.indexOf('?')
            val pathPart = if (queryIdx >= 0) withoutFragment.substring(0, queryIdx) else withoutFragment
            val queryPart = if (queryIdx >= 0) withoutFragment.substring(queryIdx) else ""
            val normalizedPath = if (pathPart.lowercase(Locale.ROOT).endsWith("/manifest.json")) {
                pathPart
            } else {
                pathPart.trimEnd('/') + "/manifest.json"
            }
            return normalizedPath + queryPart
        }

        fun formatCatalogExtraQuery(params: Map<String, String>): String? {
            val parts = params.entries
                .filter { (k, v) -> k.isNotBlank() && v.isNotBlank() }
                .map { (k, v) -> "${encodePathParam(k)}=${encodePathParam(v)}" }
            return parts.takeIf { it.isNotEmpty() }?.joinToString("&")
        }

        fun formatResourceId(
            imdbId: String,
            isSeries: Boolean,
            season: Int,
            episode: Int,
        ): String {
            return if (isSeries && season > 0 && episode > 0) {
                "$imdbId:$season:$episode"
            } else {
                imdbId
            }
        }

        fun cleanMediaTitle(raw: String): String {
            return raw
                .replace(Regex("""\[[^\]]*]"""), " ")
                .replace(Regex("""\((?:19|20)\d{2}\)"""), " ")
                .replace(Regex("""\b(?:4K|8K|UHD|FHD|HD|SD|1080p|720p|2160p|HDR|WEB-DL|WEBRip|BluRay|MULTI|AR|EN)\b""", RegexOption.IGNORE_CASE), " ")
                .replace(Regex("""\s*\|\s*.*$"""), "")
                .replace(Regex("""\s+"""), " ")
                .trim()
        }

        private fun normalizeForMatch(value: String): String =
            value.lowercase(Locale.ROOT).replace(Regex("[^\\p{L}\\p{N}]"), "")

        private fun normalizeTokens(value: String): Set<String> =
            value.lowercase(Locale.ROOT)
                .split(Regex("[^\\p{L}\\p{N}]+"))
                .filter { it.isNotBlank() }
                .toSet()

        private fun tokenOverlapScore(a: Set<String>, b: Set<String>): Int {
            if (a.isEmpty() || b.isEmpty()) return 0
            return a.intersect(b).size
        }

        private val PERCENT_ENCODED_SEQ = Regex("%[0-9A-Fa-f]{2}")

        fun encodePathParam(value: String): String =
            URLEncoder.encode(value, "UTF-8").replace("+", "%20")

        /**
         * Encodes a video stream `itemId` path segment without double-encoding existing `%XX`
         * sequences returned by catalogs (e.g. `vavoo_BEIN%20SPORTS%204|group:ar`).
         */
        fun encodeVideoStreamItemId(value: String): String {
            if (value.isEmpty()) return value
            val out = StringBuilder(value.length + 8)
            var cursor = 0
            for (match in PERCENT_ENCODED_SEQ.findAll(value)) {
                if (match.range.first > cursor) {
                    out.append(encodePathParam(value.substring(cursor, match.range.first)))
                }
                out.append(match.value)
                cursor = match.range.last + 1
            }
            if (cursor < value.length) {
                out.append(encodePathParam(value.substring(cursor)))
            }
            return out.toString()
        }

        private fun sha256Short(value: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            return digest.take(12).joinToString("") { "%02x".format(it) }
        }
    }

    private data class CatalogCandidate(
        val imdbId: String,
        val name: String,
    )
}
