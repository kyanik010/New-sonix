package com.liquidtv.app.data.addons

import com.liquidtv.app.data.remote.StremioAddonClient
import com.liquidtv.app.data.remote.StremioCatalogMeta
import com.liquidtv.app.data.remote.StremioStreamItem
import com.liquidtv.app.domain.model.AddonContentStatus
import com.liquidtv.app.domain.model.AddonRole
import com.liquidtv.app.domain.model.Category
import com.liquidtv.app.domain.model.Channel
import com.liquidtv.app.domain.model.DefaultAddonsRegistry
import com.liquidtv.app.domain.model.EpisodeItem
import com.liquidtv.app.domain.model.MediaType
import com.liquidtv.app.domain.model.PlaylistInfo
import com.liquidtv.app.domain.model.SeriesItem
import com.liquidtv.app.domain.model.StremioAddon
import com.liquidtv.app.domain.model.SyncSection
import com.liquidtv.app.domain.model.SyncStage
import com.liquidtv.app.domain.repository.AddonPreferencesRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Unified content provider backed strictly by enabled Stremio content addons.
 *
 * Isolation guarantees:
 * - Protected default utility addons (Cinemeta, OpenSubtitles V3, OpenSubtitles PRO,
 *   and SONIX ADDONS external audio) are NEVER treated as Live TV/Movie/Series sources.
 * - External Audio (`AddonAudioCatalogRepository`, `ExternalAudioCatalogRepository`)
 *   and Subtitles (`SubtitlePipeline`, `ExternalSubtitleEngine`) remain completely untouched.
 * - Streams are fetched via [StremioAddonClient.fetchAddonContentStreams] so normal Live TV
 *   and VOD streams are NOT filtered by `AddonAudioSourcePolicy`.
 */
@Singleton
class AddonContentRepository @Inject constructor(
    private val addonPreferencesRepository: AddonPreferencesRepository,
    private val stremioAddonClient: StremioAddonClient,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshMutex = Mutex()

    private val _liveChannelsRaw = MutableStateFlow<List<Channel>>(emptyList())
    private val _moviesRaw = MutableStateFlow<List<Channel>>(emptyList())
    private val _seriesRaw = MutableStateFlow<List<SeriesItem>>(emptyList())
    private val _episodesBySeries = MutableStateFlow<Map<String, List<EpisodeItem>>>(emptyMap())
    private val _status = MutableStateFlow(AddonContentStatus())
    private val _installedAddonsCache = MutableStateFlow<List<StremioAddon>>(emptyList())

    // Stable user-state overlays keyed by canonical item id ("addon:<addonId>:<type>:<itemId>")
    private val _favoriteChannelIds = MutableStateFlow<Set<String>>(emptySet())
    private val _favoriteSeriesIds = MutableStateFlow<Set<String>>(emptySet())
    private val _lockedCategories = MutableStateFlow<Set<String>>(emptySet())
    private val _lastWatchedByItemId = MutableStateFlow<Map<String, Long>>(emptyMap())
    private val _resumeByItemId = MutableStateFlow<Map<String, Long>>(emptyMap())

    private val addonById = ConcurrentHashMap<String, StremioAddon>()
    private var lastLoadedSignature: String? = null

    val contentStatus: StateFlow<AddonContentStatus> = _status.asStateFlow()

    val liveChannels: Flow<List<Channel>> = combine(
        _liveChannelsRaw,
        _favoriteChannelIds,
        _lastWatchedByItemId,
        _resumeByItemId,
    ) { items, favs, watched, resumes ->
        items.map { ch ->
            ch.copy(
                isFavorite = ch.id in favs,
                lastWatchedAt = watched[ch.id] ?: ch.lastWatchedAt,
                resumePositionMs = resumes[ch.id] ?: ch.resumePositionMs,
            )
        }
    }

    val movies: Flow<List<Channel>> = combine(
        _moviesRaw,
        _favoriteChannelIds,
        _lastWatchedByItemId,
        _resumeByItemId,
    ) { items, favs, watched, resumes ->
        items.map { ch ->
            ch.copy(
                isFavorite = ch.id in favs,
                lastWatchedAt = watched[ch.id] ?: ch.lastWatchedAt,
                resumePositionMs = resumes[ch.id] ?: ch.resumePositionMs,
            )
        }
    }

    val series: Flow<List<SeriesItem>> = combine(
        _seriesRaw,
        _favoriteSeriesIds,
        _lastWatchedByItemId,
    ) { items, favs, watched ->
        items.map { item ->
            item.copy(
                isFavorite = item.id in favs,
                lastWatchedAt = watched[item.id] ?: item.lastWatchedAt,
            )
        }
    }

    val favoriteChannels: Flow<List<Channel>> = combine(liveChannels, movies) { live, vod ->
        (live + vod).filter { it.isFavorite }
    }

    val recentlyWatched: Flow<List<Channel>> = combine(liveChannels, movies) { live, vod ->
        (live + vod)
            .filter { (it.lastWatchedAt ?: 0L) > 0L }
            .sortedByDescending { it.lastWatchedAt ?: 0L }
            .take(30)
    }

    val lockedCategoryNames: Flow<Set<String>> = _lockedCategories.asStateFlow()

    val playlistInfo: Flow<PlaylistInfo> = combine(
        _status,
        _liveChannelsRaw,
        _moviesRaw,
        _seriesRaw,
    ) { status, live, vod, ser ->
        val failedSections = buildSet {
            if (status.addonErrors.isNotEmpty()) {
                if (status.hasEnabledLiveAddon && live.isEmpty()) add(SyncSection.LIVE)
                if (status.hasEnabledMovieAddon && vod.isEmpty()) add(SyncSection.MOVIE)
                if (status.hasEnabledSeriesAddon && ser.isEmpty()) add(SyncSection.SERIES)
            }
        }
        val stage = when {
            status.isSyncing -> SyncStage.SYNCING_LIVE
            status.addonErrors.isNotEmpty() && live.isEmpty() && vod.isEmpty() && ser.isEmpty() -> SyncStage.FAILED
            status.lastSyncedAtMs != null -> SyncStage.COMPLETED
            else -> SyncStage.IDLE
        }
        PlaylistInfo(
            subscriptionId = ADDON_SOURCE_SUBSCRIPTION_ID,
            name = "SONIX ADDONS",
            totalChannels = live.size,
            totalMovies = vod.size,
            totalSeries = ser.size,
            lastRefreshed = status.lastSyncedAtMs,
            isLoading = status.isSyncing,
            loadingProgress = status.syncProgress,
            statusMessage = status.syncMessage,
            error = status.primaryErrorMessage,
            stage = stage,
            failedSections = failedSections,
        )
    }

    init {
        scope.launch {
            addonPreferencesRepository.installedAddons
                .distinctUntilChanged()
                .collect { addons ->
                    _installedAddonsCache.value = addons
                    addonById.clear()
                    addons.forEach { addonById[it.id] = it }
                    val contentAddons = selectEnabledContentAddons(addons)
                    val signature = contentAddons
                        .sortedBy { it.id }
                        .joinToString("|") { "${it.id}@${it.version}:${it.url}:${it.enabled}" }
                    if (signature != lastLoadedSignature) {
                        lastLoadedSignature = signature
                        syncContentAddons(contentAddons)
                    }
                }
        }
    }

    fun getSeriesById(seriesId: String): Flow<SeriesItem?> =
        series.map { list -> list.firstOrNull { it.id == seriesId } }

    fun getEpisodesForSeries(seriesId: String): Flow<List<EpisodeItem>> = combine(
        _episodesBySeries,
        _lastWatchedByItemId,
        _resumeByItemId,
    ) { map, watched, resumes ->
        (map[seriesId] ?: emptyList()).map { ep ->
            ep.copy(
                lastWatchedAt = watched[ep.id] ?: ep.lastWatchedAt,
                resumePositionMs = resumes[ep.id] ?: ep.resumePositionMs,
            )
        }
    }

    fun getCategories(mediaType: MediaType): Flow<List<Category>> = when (mediaType) {
        MediaType.LIVE -> combine(liveChannels, _lockedCategories) { list, locked ->
            buildCategories(list.mapNotNull { it.groupTitle }, MediaType.LIVE, locked)
        }
        MediaType.MOVIE -> combine(movies, _lockedCategories) { list, locked ->
            buildCategories(list.mapNotNull { it.groupTitle }, MediaType.MOVIE, locked)
        }
        MediaType.SERIES_EPISODE -> combine(series, _lockedCategories) { list, locked ->
            buildCategories(list.mapNotNull { it.categoryName }, MediaType.SERIES_EPISODE, locked)
        }
    }

    fun getChannelsByCategory(category: String, mediaType: MediaType): Flow<List<Channel>> {
        val target = category.trim()
        val source = if (mediaType == MediaType.MOVIE) movies else liveChannels
        return source.map { list ->
            list.filter { it.groupTitle.equals(target, ignoreCase = true) }
        }
    }

    fun getChannelsByLanguage(language: String): Flow<List<Channel>> = liveChannels.map { list ->
        list.filter { it.language.equals(language, ignoreCase = true) }
    }

    fun getChannelsByCountry(country: String): Flow<List<Channel>> = liveChannels.map { list ->
        list.filter { it.country.equals(country, ignoreCase = true) }
    }

    fun searchChannels(query: String): Flow<List<Channel>> {
        val q = query.trim()
        if (q.isEmpty()) return MutableStateFlow(emptyList())
        return combine(liveChannels, movies) { live, vod ->
            (live + vod).filter { ch ->
                ch.name.contains(q, ignoreCase = true) ||
                    (ch.groupTitle?.contains(q, ignoreCase = true) == true)
            }
        }
    }

    fun searchSeries(query: String): Flow<List<SeriesItem>> {
        val q = query.trim()
        if (q.isEmpty()) return MutableStateFlow(emptyList())
        return series.map { list ->
            list.filter { item ->
                item.name.contains(q, ignoreCase = true) ||
                    (item.categoryName?.contains(q, ignoreCase = true) == true) ||
                    (item.genre?.contains(q, ignoreCase = true) == true)
            }
        }
    }

    suspend fun getChannelById(id: String): Channel? {
        val live = _liveChannelsRaw.value.firstOrNull { it.id == id }
        val vod = if (live == null) _moviesRaw.value.firstOrNull { it.id == id } else null
        val found = live ?: vod ?: return null
        return found.copy(
            isFavorite = found.id in _favoriteChannelIds.value,
            lastWatchedAt = _lastWatchedByItemId.value[found.id] ?: found.lastWatchedAt,
            resumePositionMs = _resumeByItemId.value[found.id] ?: found.resumePositionMs,
        )
    }

    suspend fun getEpisodeById(episodeId: String): EpisodeItem? {
        val found = _episodesBySeries.value.values
            .asSequence()
            .flatten()
            .firstOrNull { it.id == episodeId }
            ?: return null
        return found.copy(
            lastWatchedAt = _lastWatchedByItemId.value[found.id] ?: found.lastWatchedAt,
            resumePositionMs = _resumeByItemId.value[found.id] ?: found.resumePositionMs,
        )
    }

    fun toggleFavorite(channelId: String) {
        val next = _favoriteChannelIds.value.toMutableSet()
        if (!next.add(channelId)) next.remove(channelId)
        _favoriteChannelIds.value = next
    }

    fun toggleSeriesFavorite(seriesId: String) {
        val next = _favoriteSeriesIds.value.toMutableSet()
        if (!next.add(seriesId)) next.remove(seriesId)
        _favoriteSeriesIds.value = next
    }

    fun setCategoryLocked(categoryName: String, locked: Boolean) {
        val key = categoryName.trim().lowercase()
        if (key.isEmpty()) return
        val next = _lockedCategories.value.toMutableSet()
        if (locked) next.add(key) else next.remove(key)
        _lockedCategories.value = next
    }

    fun recordWatch(itemId: String, positionMs: Long = 0L) {
        val now = System.currentTimeMillis()
        _lastWatchedByItemId.value = _lastWatchedByItemId.value + (itemId to now)
        if (positionMs > 0L) {
            _resumeByItemId.value = _resumeByItemId.value + (itemId to positionMs)
        }
    }

    fun updateResumePosition(itemId: String, positionMs: Long) {
        _lastWatchedByItemId.value = _lastWatchedByItemId.value + (itemId to System.currentTimeMillis())
        _resumeByItemId.value = _resumeByItemId.value + (itemId to positionMs.coerceAtLeast(0L))
    }

    fun clearWatchHistory() {
        _lastWatchedByItemId.value = emptyMap()
        _resumeByItemId.value = emptyMap()
    }

    suspend fun refreshAll(force: Boolean = true): Result<Unit> = withContext(Dispatchers.IO) {
        val addons = runCatching { addonPreferencesRepository.getInstalledAddonsOnce() }
            .getOrElse { _installedAddonsCache.value }
        _installedAddonsCache.value = addons
        addonById.clear()
        addons.forEach { addonById[it.id] = it }
        val contentAddons = selectEnabledContentAddons(addons)
        if (force) lastLoadedSignature = null
        syncContentAddons(contentAddons)
    }

    suspend fun loadSeriesDetails(seriesId: String): Result<Unit> = withContext(Dispatchers.IO) {
        val item = _seriesRaw.value.firstOrNull { it.id == seriesId }
            ?: return@withContext Result.failure(IllegalArgumentException("لم يتم العثور على المسلسل"))
        val addon = item.addonId?.let { addonById[it] }
            ?: return@withContext Result.failure(IllegalStateException("الإضافة المصدر لهذا المسلسل غير مفعّلة حالياً"))

        try {
            var detailed = if (addon.supportsResource("meta")) {
                runCatching {
                    stremioAddonClient.fetchAddonMeta(addon, "series", item.externalSeriesId)
                }.getOrNull()
            } else {
                null
            }

            // Fallback strictly to Cinemeta for metadata/episodes list when content addon lacks meta
            val imdbFallbackId = item.imdbId ?: detailed?.imdbId
            if ((detailed == null || detailed.videos.isEmpty()) && !imdbFallbackId.isNullOrBlank()) {
                val cinemeta = addonById[DefaultAddonsRegistry.CINEMETA_ID]
                    ?: _installedAddonsCache.value.firstOrNull {
                        it.id.equals(DefaultAddonsRegistry.CINEMETA_ID, ignoreCase = true)
                    }
                if (cinemeta != null && cinemeta.enabled) {
                    val cinemetaMeta = runCatching {
                        stremioAddonClient.fetchAddonMeta(cinemeta, "series", imdbFallbackId)
                    }.getOrNull()
                    if (cinemetaMeta != null) {
                        detailed = detailed?.mergeWithFallback(
                            plotFallback = cinemetaMeta.description,
                            fallbackImdbId = cinemetaMeta.imdbId ?: imdbFallbackId,
                            fallbackVideos = cinemetaMeta.videos,
                        ) ?: cinemetaMeta
                    }
                }
            }

            val resolvedMeta = detailed
                ?: return@withContext Result.failure(IllegalStateException("تعذر جلب حلقات المسلسل من الإضافة"))

            val resolvedImdbId = resolvedMeta.imdbId ?: item.imdbId
            val updatedSeries = item.copy(
                plot = resolvedMeta.description ?: item.plot,
                cast = resolvedMeta.cast.takeIf { it.isNotEmpty() }?.joinToString(", ") ?: item.cast,
                director = resolvedMeta.director.takeIf { it.isNotEmpty() }?.joinToString(", ") ?: item.director,
                genre = resolvedMeta.genres.takeIf { it.isNotEmpty() }?.joinToString(" • ") ?: item.genre,
                releaseDate = resolvedMeta.releaseInfo ?: item.releaseDate,
                rating = resolvedMeta.imdbRating ?: item.rating,
                coverUrl = resolvedMeta.poster ?: item.coverUrl,
                imdbId = resolvedImdbId,
            )

            _seriesRaw.value = _seriesRaw.value.map { existing ->
                if (existing.id == seriesId) updatedSeries else existing
            }

            val episodes = resolvedMeta.videos
                .sortedWith(compareBy({ it.season }, { it.episode }))
                .map { v ->
                    val epId = buildEpisodeItemId(addon.id, v.id)
                    EpisodeItem(
                        id = epId,
                        subscriptionId = ADDON_SOURCE_SUBSCRIPTION_ID,
                        seriesId = seriesId,
                        externalEpisodeId = v.id,
                        seasonNumber = v.season,
                        episodeNumber = v.episode,
                        title = v.title,
                        streamUrl = buildAddonStreamPlaceholder("series", addon.id, v.id),
                        plot = v.overview,
                        coverUrl = v.thumbnail ?: updatedSeries.coverUrl,
                        addonId = addon.id,
                        imdbId = resolvedImdbId,
                        seriesName = updatedSeries.name,
                    )
                }

            _episodesBySeries.value = _episodesBySeries.value + (seriesId to episodes)
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Resolves real playable HTTP/HTTPS streams for an addon-backed channel, movie, or series episode
     * using [StremioAddonClient.fetchAddonContentStreams] (no audio-addon policy filtering).
     */
    suspend fun resolvePlayableStreams(channel: Channel): Result<List<StremioStreamItem>> =
        withContext(Dispatchers.IO) {
            val addonId = channel.addonId
                ?: return@withContext Result.failure(IllegalArgumentException("العنصر لا ينتمي إلى إضافة"))
            val itemId = channel.addonItemId ?: channel.externalId
                ?: return@withContext Result.failure(IllegalArgumentException("معرّف العنصر غير متوفر"))
            val addon = addonById[addonId]
                ?: runCatching { addonPreferencesRepository.getInstalledAddonsOnce() }
                    .getOrDefault(emptyList())
                    .firstOrNull { it.id == addonId }
                ?: return@withContext Result.failure(IllegalStateException("الإضافة المصدر غير مثبتة"))

            if (!addon.enabled) {
                return@withContext Result.failure(IllegalStateException("تم تعطيل الإضافة المصدر (${addon.name})"))
            }

            val stremioType = when (channel.mediaType) {
                MediaType.LIVE -> if (addon.supportsType("tv")) "tv" else "channel"
                MediaType.MOVIE -> "movie"
                MediaType.SERIES_EPISODE -> "series"
            }

            try {
                val streams = stremioAddonClient.fetchAddonContentStreams(
                    addon = addon,
                    type = stremioType,
                    itemId = itemId,
                )
                if (streams.isEmpty()) {
                    Result.failure(IllegalStateException("لم تُرجع الإضافة (${addon.name}) أي روابط بث متاحة لهذا المحتوى."))
                } else {
                    Result.success(streams)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(IllegalStateException("تعذر جلب رابط البث من ${addon.name}: ${e.message ?: "خطأ في الاتصال"}"))
            }
        }

    private suspend fun syncContentAddons(contentAddons: List<StremioAddon>): Result<Unit> =
        refreshMutex.withLock {
            val hasLive = contentAddons.any { it.supportsLiveTvContent() }
            val hasMovies = contentAddons.any { it.supportsMoviesContent() }
            val hasSeries = contentAddons.any { it.supportsSeriesContent() }

            if (contentAddons.isEmpty()) {
                _liveChannelsRaw.value = emptyList()
                _moviesRaw.value = emptyList()
                _seriesRaw.value = emptyList()
                _episodesBySeries.value = emptyMap()
                _status.value = AddonContentStatus(
                    enabledContentAddonsCount = 0,
                    hasEnabledLiveAddon = false,
                    hasEnabledMovieAddon = false,
                    hasEnabledSeriesAddon = false,
                    isSyncing = false,
                    syncProgress = 0f,
                    syncMessage = null,
                    addonErrors = emptyMap(),
                    lastSyncedAtMs = null,
                )
                return@withLock Result.success(Unit)
            }

            _status.value = _status.value.copy(
                enabledContentAddonsCount = contentAddons.size,
                hasEnabledLiveAddon = hasLive,
                hasEnabledMovieAddon = hasMovies,
                hasEnabledSeriesAddon = hasSeries,
                isSyncing = true,
                syncProgress = 0.15f,
                syncMessage = "جاري جلب المحتوى من الإضافات المفعّلة...",
                addonErrors = emptyMap(),
            )

            val errors = ConcurrentHashMap<String, String>()
            val liveItems = mutableListOf<Channel>()
            val movieItems = mutableListOf<Channel>()
            val seriesItems = mutableListOf<SeriesItem>()

            try {
                val results = coroutineScope {
                    contentAddons.map { addon ->
                        async { fetchAllCatalogsForAddon(addon, errors) }
                    }.awaitAll()
                }
                for (result in results) {
                    liveItems += result.live
                    movieItems += result.movies
                    seriesItems += result.series
                }

                _liveChannelsRaw.value = deduplicateChannels(liveItems)
                _moviesRaw.value = deduplicateChannels(movieItems)
                _seriesRaw.value = deduplicateSeries(seriesItems)

                val statusMessage = when {
                    errors.isNotEmpty() && liveItems.isEmpty() && movieItems.isEmpty() && seriesItems.isEmpty() ->
                        errors.values.first()
                    errors.isNotEmpty() ->
                        "تمت المزامنة مع بعض التنبيهات في ${errors.size} إضافة"
                    else -> null
                }

                _status.value = AddonContentStatus(
                    enabledContentAddonsCount = contentAddons.size,
                    hasEnabledLiveAddon = hasLive,
                    hasEnabledMovieAddon = hasMovies,
                    hasEnabledSeriesAddon = hasSeries,
                    isSyncing = false,
                    syncProgress = 1f,
                    syncMessage = statusMessage,
                    addonErrors = errors.toMap(),
                    lastSyncedAtMs = System.currentTimeMillis(),
                )

                if (errors.isNotEmpty() && liveItems.isEmpty() && movieItems.isEmpty() && seriesItems.isEmpty()) {
                    Result.failure(IllegalStateException(errors.values.first()))
                } else {
                    Result.success(Unit)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = e.message ?: "تعذر تحديث المحتوى من الإضافات"
                _status.value = _status.value.copy(
                    isSyncing = false,
                    syncProgress = 0f,
                    syncMessage = msg,
                    addonErrors = mapOf("sync" to msg),
                )
                Result.failure(e)
            }
        }

    private suspend fun fetchAllCatalogsForAddon(
        addon: StremioAddon,
        errors: ConcurrentHashMap<String, String>,
    ): AddonCatalogBundle {
        val compatIssue = addon.compatibilityIssueAr()
        if (compatIssue != null) {
            errors[addon.id] = "${addon.name}: $compatIssue"
            return AddonCatalogBundle()
        }

        val live = mutableListOf<Channel>()
        val movies = mutableListOf<Channel>()
        val series = mutableListOf<SeriesItem>()
        var anyCatalogSucceeded = false
        var lastError: String? = null

        val targetCatalogs = addon.catalogs.filter { !it.searchRequired }.ifEmpty {
            // If manifest declared types + catalog resource without explicit descriptors, skip safely
            emptyList()
        }

        if (targetCatalogs.isEmpty()) {
            errors[addon.id] = "${addon.name}: لا تحتوي الإضافة على كتالوج قابل للتصفح."
            return AddonCatalogBundle()
        }

        for (catalog in targetCatalogs) {
            val typeLower = catalog.type.lowercase()
            val mappedRole = when {
                typeLower == "tv" || typeLower == "channel" -> AddonRole.CHANNELS
                typeLower == "movie" -> AddonRole.MOVIES
                typeLower == "series" -> AddonRole.SERIES
                else -> continue
            }

            try {
                val metas = stremioAddonClient.fetchAddonCatalog(
                    addon = addon,
                    catalogId = catalog.id,
                    type = catalog.type,
                )
                anyCatalogSucceeded = true
                val defaultGroup = catalog.name.ifBlank { addon.name }
                metas.forEachIndexed { idx, meta ->
                    when (mappedRole) {
                        AddonRole.CHANNELS -> live += meta.toChannel(addon, MediaType.LIVE, defaultGroup, idx)
                        AddonRole.MOVIES -> movies += meta.toChannel(addon, MediaType.MOVIE, defaultGroup, idx)
                        AddonRole.SERIES -> series += meta.toSeriesItem(addon, defaultGroup, idx)
                        else -> Unit
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = "${addon.name}: ${e.message ?: "تعذر قراءة الكتالوج"}"
            }
        }

        if (!anyCatalogSucceeded && lastError != null) {
            errors[addon.id] = lastError
        }

        return AddonCatalogBundle(live = live, movies = movies, series = series)
    }

    private fun StremioCatalogMeta.toChannel(
        addon: StremioAddon,
        mediaType: MediaType,
        defaultGroup: String,
        index: Int,
    ): Channel {
        val typeKey = if (mediaType == MediaType.LIVE) "tv" else "movie"
        val group = genres.firstOrNull()?.takeIf { it.isNotBlank() } ?: defaultGroup
        return Channel(
            id = buildContentItemId(addon.id, typeKey, id),
            subscriptionId = ADDON_SOURCE_SUBSCRIPTION_ID,
            externalId = id,
            mediaType = mediaType,
            name = name,
            streamUrl = buildAddonStreamPlaceholder(typeKey, addon.id, id),
            logoUrl = logo ?: poster ?: background,
            groupTitle = group,
            categoryId = "${addon.id}_${typeKey}_${group.lowercase()}",
            plot = description,
            rating = imdbRating,
            releaseYear = releaseInfo,
            sourceOrder = index,
            addonId = addon.id,
            addonItemId = id,
            imdbId = imdbId,
        )
    }

    private fun StremioCatalogMeta.toSeriesItem(
        addon: StremioAddon,
        defaultGroup: String,
        index: Int,
    ): SeriesItem {
        val category = genres.firstOrNull()?.takeIf { it.isNotBlank() } ?: defaultGroup
        return SeriesItem(
            id = buildContentItemId(addon.id, "series", id),
            subscriptionId = ADDON_SOURCE_SUBSCRIPTION_ID,
            externalSeriesId = id,
            name = name,
            coverUrl = poster ?: background ?: logo,
            categoryId = "${addon.id}_series_${category.lowercase()}",
            categoryName = category,
            plot = description,
            genre = genres.takeIf { it.isNotEmpty() }?.joinToString(" • "),
            releaseDate = releaseInfo,
            rating = imdbRating,
            sourceOrder = index,
            addonId = addon.id,
            imdbId = imdbId,
        )
    }

    private fun buildCategories(
        rawGroups: List<String>,
        mediaType: MediaType,
        lockedSet: Set<String>,
    ): List<Category> {
        val counts = linkedMapOf<String, Pair<String, Int>>()
        for (raw in rawGroups) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) continue
            val key = trimmed.lowercase()
            val prev = counts[key]
            if (prev == null) {
                counts[key] = trimmed to 1
            } else {
                counts[key] = prev.first to (prev.second + 1)
            }
        }
        return counts.entries.map { (key, pair) ->
            Category(
                id = "addon_${mediaType.name}_$key",
                subscriptionId = ADDON_SOURCE_SUBSCRIPTION_ID,
                contentType = mediaType,
                name = pair.first,
                channelCount = pair.second,
                iconName = if (mediaType == MediaType.MOVIE) "movies" else "live_tv",
                isLocked = key in lockedSet,
            )
        }
    }

    private fun deduplicateChannels(items: List<Channel>): List<Channel> {
        val seen = HashSet<String>(items.size)
        return items.filter { seen.add(it.id) }
    }

    private fun deduplicateSeries(items: List<SeriesItem>): List<SeriesItem> {
        val seen = HashSet<String>(items.size)
        return items.filter { seen.add(it.id) }
    }

    private fun com.liquidtv.app.data.remote.StremioDetailedMeta.mergeWithFallback(
        plotFallback: String?,
        fallbackImdbId: String?,
        fallbackVideos: List<com.liquidtv.app.data.remote.StremioVideoItem>,
    ) = this.copy(
        description = this.description ?: plotFallback,
        imdbId = this.imdbId ?: fallbackImdbId,
        videos = this.videos.ifEmpty { fallbackVideos },
    )

    private data class AddonCatalogBundle(
        val live: List<Channel> = emptyList(),
        val movies: List<Channel> = emptyList(),
        val series: List<SeriesItem> = emptyList(),
    )

    companion object {
        const val ADDON_SOURCE_SUBSCRIPTION_ID = "sonix_addons_source"
        const val ADDON_STREAM_SCHEME = "addon-stream://"

        fun selectEnabledContentAddons(addons: List<StremioAddon>): List<StremioAddon> =
            addons.filter { it.enabled && it.isPlayableContentAddon() }

        fun buildContentItemId(addonId: String, type: String, itemId: String): String =
            "addon:$addonId:$type:$itemId"

        fun buildEpisodeItemId(addonId: String, episodeItemId: String): String =
            "addon:$addonId:episode:$episodeItemId"

        fun buildAddonStreamPlaceholder(type: String, addonId: String, itemId: String): String =
            "$ADDON_STREAM_SCHEME$addonId/$type/$itemId"

        fun isAddonPlaceholderUrl(url: String?): Boolean =
            url.isNullOrBlank() || url.startsWith(ADDON_STREAM_SCHEME, ignoreCase = true)
    }
}
