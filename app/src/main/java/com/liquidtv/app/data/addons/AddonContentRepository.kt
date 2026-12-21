package com.liquidtv.app.data.addons

import com.liquidtv.app.data.remote.StremioAddonClient
import com.liquidtv.app.data.remote.StremioCatalogMeta
import com.liquidtv.app.data.remote.StremioStreamItem
import com.liquidtv.app.domain.model.AddonContentStatus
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
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import android.util.Log
import com.liquidtv.app.player.VideoHttpHeaderPolicy
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Unified content provider backed strictly by enabled Stremio content addons.
 *
 * Isolation guarantees:
 * - Utility-only default addons (Cinemeta, OpenSubtitles V3, OpenSubtitles PRO)
 *   are NEVER treated as Live TV/Movie/Series content sources.
 * - Dual-capability addons (such as SONIX ADDONS declaring `catalog`/`stream` with
 *   video types like `tv`) participate in video discovery/playback independently while
 *   keeping their external audio role intact.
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

    // Bounded cache for items discovered via remote search-only/search-capable catalogs
    private val _searchDiscoveredChannels = ConcurrentHashMap<String, Channel>()
    private val _searchDiscoveredSeries = ConcurrentHashMap<String, SeriesItem>()

    // Stable user-state overlays keyed by canonical item id ("addon:<addonId>:<type>:<itemId>")
    private val _favoriteChannelIds = MutableStateFlow<Set<String>>(emptySet())
    private val _favoriteSeriesIds = MutableStateFlow<Set<String>>(emptySet())
    private val _lockedCategories = MutableStateFlow<Set<String>>(emptySet())
    private val _lastWatchedByItemId = MutableStateFlow<Map<String, Long>>(emptyMap())
    private val _resumeByItemId = MutableStateFlow<Map<String, Long>>(emptyMap())

    private val addonById = ConcurrentHashMap<String, StremioAddon>()
    @Volatile
    private var lastLoadedSignature: String? = null
    @Volatile
    internal var lastVideoResolutionDiagnostic: VideoStreamResolutionDiagnostic? = null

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
            if (status.sectionErrors.isNotEmpty()) {
                if (status.sectionErrors.containsKey(SyncSection.LIVE) && live.isEmpty()) add(SyncSection.LIVE)
                if (status.sectionErrors.containsKey(SyncSection.MOVIE) && vod.isEmpty()) add(SyncSection.MOVIE)
                if (status.sectionErrors.containsKey(SyncSection.SERIES) && ser.isEmpty()) add(SyncSection.SERIES)
            } else if (status.addonErrors.isNotEmpty()) {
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
        val effectiveError = when {
            status.sectionErrors.isNotEmpty() ->
                status.sectionErrors.entries.firstOrNull { it.key in failedSections }?.value
            status.addonErrors.isNotEmpty() && failedSections.isNotEmpty() ->
                status.primaryErrorMessage
            status.addonErrors.containsKey("sync") ->
                status.addonErrors["sync"]
            else -> null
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
            error = effectiveError,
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
                    syncContentAddons(contentAddons, force = false)
                }
        }
    }

    fun getSeriesById(seriesId: String): Flow<SeriesItem?> =
        series.map { list ->
            list.firstOrNull { it.id == seriesId }
                ?: _searchDiscoveredSeries[seriesId]?.let { item ->
                    item.copy(
                        isFavorite = item.id in _favoriteSeriesIds.value,
                        lastWatchedAt = _lastWatchedByItemId.value[item.id] ?: item.lastWatchedAt,
                    )
                }
        }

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
        val localFlow = combine(liveChannels, movies) { live, vod ->
            (live + vod).filter { ch ->
                ch.name.contains(q, ignoreCase = true) ||
                    (ch.groupTitle?.contains(q, ignoreCase = true) == true)
            }
        }
        val remoteFlow = flow {
            emit(emptyList<Channel>())
            val remote = queryRemoteChannelSearchCatalogs(q)
            if (remote.isNotEmpty()) {
                remote.forEach { _searchDiscoveredChannels[it.id] = it }
                emit(remote)
            }
        }
        return combine(localFlow, remoteFlow, _favoriteChannelIds, _lastWatchedByItemId, _resumeByItemId) { local, remote, favs, watched, resumes ->
            val remoteDecorated = remote.map { ch ->
                ch.copy(
                    isFavorite = ch.id in favs,
                    lastWatchedAt = watched[ch.id] ?: ch.lastWatchedAt,
                    resumePositionMs = resumes[ch.id] ?: ch.resumePositionMs,
                )
            }
            deduplicateChannels(local + remoteDecorated)
        }
    }

    fun searchSeries(query: String): Flow<List<SeriesItem>> {
        val q = query.trim()
        if (q.isEmpty()) return MutableStateFlow(emptyList())
        val localFlow = series.map { list ->
            list.filter { item ->
                item.name.contains(q, ignoreCase = true) ||
                    (item.categoryName?.contains(q, ignoreCase = true) == true) ||
                    (item.genre?.contains(q, ignoreCase = true) == true)
            }
        }
        val remoteFlow = flow {
            emit(emptyList<SeriesItem>())
            val remote = queryRemoteSeriesSearchCatalogs(q)
            if (remote.isNotEmpty()) {
                remote.forEach { _searchDiscoveredSeries[it.id] = it }
                emit(remote)
            }
        }
        return combine(localFlow, remoteFlow, _favoriteSeriesIds, _lastWatchedByItemId) { local, remote, favs, watched ->
            val remoteDecorated = remote.map { item ->
                item.copy(
                    isFavorite = item.id in favs,
                    lastWatchedAt = watched[item.id] ?: item.lastWatchedAt,
                )
            }
            deduplicateSeries(local + remoteDecorated)
        }
    }

    suspend fun getChannelById(id: String): Channel? {
        val live = _liveChannelsRaw.value.firstOrNull { it.id == id }
        val vod = if (live == null) _moviesRaw.value.firstOrNull { it.id == id } else null
        val found = live ?: vod ?: _searchDiscoveredChannels[id] ?: return null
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
        syncContentAddons(contentAddons, force = force)
    }

    suspend fun loadSeriesDetails(seriesId: String): Result<Unit> = withContext(Dispatchers.IO) {
        val item = _seriesRaw.value.firstOrNull { it.id == seriesId }
            ?: _searchDiscoveredSeries[seriesId]
            ?: return@withContext Result.failure(IllegalArgumentException("لم يتم العثور على المسلسل"))
        val installedAddons = currentAddonsSnapshot()
        val sourceAddon = item.addonId?.let { id -> installedAddons.firstOrNull { it.id == id } }

        try {
            var detailed: com.liquidtv.app.data.remote.StremioDetailedMeta? = null
            var videosSourceAddonId: String? = null

            if (sourceAddon != null && sourceAddon.enabled && sourceAddon.supportsMetaForType("series", item.externalSeriesId)) {
                val primaryMeta = runCatching {
                    stremioAddonClient.fetchAddonMeta(sourceAddon, "series", item.externalSeriesId)
                }.getOrNull()
                if (primaryMeta != null) {
                    detailed = primaryMeta
                    if (primaryMeta.videos.isNotEmpty()) {
                        videosSourceAddonId = sourceAddon.id
                    }
                }
            }

            val imdbFallbackId = item.imdbId
                ?: detailed?.imdbId
                ?: item.externalSeriesId.takeIf { IMDB_REGEX.matches(it) }

            // Try enabled Meta-capable addons (Cinemeta first when IMDb ID is available, then other custom Meta addons)
            if (detailed == null || detailed.videos.isEmpty()) {
                val metaCandidates = installedAddons
                    .filter { candidate ->
                        candidate.enabled &&
                            candidate.id != sourceAddon?.id &&
                            !candidate.isDedicatedExternalAudioAddon() &&
                            candidate.id != DefaultAddonsRegistry.OPENSUBTITLES_V3_ID &&
                            candidate.id != DefaultAddonsRegistry.OPENSUBTITLES_PRO_ID &&
                            candidate.supportsMetaForType("series") &&
                            !candidate.configurationRequired &&
                            !candidate.url.contains("/[config]/")
                    }
                    .sortedBy { if (it.id.equals(DefaultAddonsRegistry.CINEMETA_ID, ignoreCase = true)) 0 else 1 }

                for (metaAddon in metaCandidates) {
                    val lookupId = when {
                        !imdbFallbackId.isNullOrBlank() && metaAddon.matchesIdPrefix("meta", imdbFallbackId) -> imdbFallbackId
                        metaAddon.matchesIdPrefix("meta", item.externalSeriesId) -> item.externalSeriesId
                        else -> continue
                    }
                    val fallbackMeta = runCatching {
                        stremioAddonClient.fetchAddonMeta(metaAddon, "series", lookupId)
                    }.getOrNull() ?: continue
                    val hadVideos = detailed?.videos?.isNotEmpty() == true
                    detailed = detailed?.mergeWithFallback(
                        plotFallback = fallbackMeta.description,
                        fallbackImdbId = fallbackMeta.imdbId ?: imdbFallbackId,
                        fallbackVideos = fallbackMeta.videos,
                    ) ?: fallbackMeta
                    if (!hadVideos && fallbackMeta.videos.isNotEmpty()) {
                        videosSourceAddonId = metaAddon.id
                    }
                    if (detailed.videos.isNotEmpty()) break
                }
            }

            val resolvedMeta = detailed
                ?: return@withContext Result.failure(IllegalStateException("تعذر جلب حلقات المسلسل من الإضافة"))

            val resolvedImdbId = resolvedMeta.imdbId ?: imdbFallbackId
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
            if (_searchDiscoveredSeries.containsKey(seriesId)) {
                _searchDiscoveredSeries[seriesId] = updatedSeries
            }

            val ownerAddonId = sourceAddon?.id ?: videosSourceAddonId ?: item.addonId
            val actualMetaSourceId = videosSourceAddonId ?: ownerAddonId
            val episodes = resolvedMeta.videos
                .sortedWith(compareBy({ it.season }, { it.episode }))
                .map { v ->
                    val epIdKey = actualMetaSourceId ?: "unknown"
                    val epId = buildEpisodeItemId(epIdKey, v.id)
                    EpisodeItem(
                        id = epId,
                        subscriptionId = ADDON_SOURCE_SUBSCRIPTION_ID,
                        seriesId = seriesId,
                        externalEpisodeId = v.id,
                        seasonNumber = v.season,
                        episodeNumber = v.episode,
                        title = v.title,
                        streamUrl = buildAddonStreamPlaceholder("series", epIdKey, v.id),
                        plot = v.overview,
                        coverUrl = v.thumbnail ?: updatedSeries.coverUrl,
                        addonId = ownerAddonId,
                        addonItemType = "series",
                        metaSourceAddonId = actualMetaSourceId,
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
     * Resolves real playable HTTP/HTTPS streams across ALL enabled compatible Stream-capable addons
     * (including Stream-only addons collaborating with Catalog-only discovery addons), with per-addon
     * failure isolation and provenance tracking.
     */
    suspend fun resolvePlayableStreams(channel: Channel): Result<List<StremioStreamItem>> =
        withContext(Dispatchers.IO) {
            val allAddons = currentAddonsSnapshot()
            val candidateTypes = resolveCandidateStremioTypes(channel)
            val streamAddons = selectEnabledStreamAddons(allAddons)
                .filter { addon ->
                    !addon.configurationRequired &&
                        !addon.url.contains("/[config]/") &&
                        candidateTypes.any { type -> addon.supportsStreamForType(type) }
                }
                .sortedBy { addon ->
                    if (addon.id == channel.addonId) 0 else 1
                }

            if (streamAddons.isEmpty()) {
                val sourceAddon = channel.addonId?.let { id -> allAddons.firstOrNull { it.id == id } }
                val message = when {
                    sourceAddon != null && !sourceAddon.enabled ->
                        "تم تعطيل الإضافة المصدر (${sourceAddon.name}) ولا توجد إضافة بث بديلة مفعّلة."
                    else ->
                        "لا توجد إضافة بث متوافقة مفعّلة لتشغيل هذا المحتوى."
                }
                return@withContext Result.failure(IllegalStateException(message))
            }

            val errors = ConcurrentHashMap<String, String>()
            val skippedByPrefix = ConcurrentHashMap<String, String>()
            val testedCount = java.util.concurrent.atomic.AtomicInteger(0)

            val results = coroutineScope {
                streamAddons.map { addon ->
                    async {
                        val compatibleTypes = candidateTypes.filter { addon.supportsStreamForType(it) }
                        if (compatibleTypes.isEmpty()) return@async emptyList()
                        val requestId = resolveStreamRequestIdForAddon(addon, channel)
                        if (requestId == null) {
                            skippedByPrefix[addon.id] = addon.name
                            return@async emptyList()
                        }
                        testedCount.incrementAndGet()
                        val collected = mutableListOf<StremioStreamItem>()
                        var addonLastError: String? = null
                        for (effectiveType in compatibleTypes) {
                            try {
                                val streams = stremioAddonClient.fetchAddonContentStreams(
                                    addon = addon,
                                    type = effectiveType,
                                    itemId = requestId,
                                ).map { stream ->
                                    if (stream.sourceAddonId.isNullOrBlank()) {
                                        stream.copy(sourceAddonId = addon.id, sourceAddonName = addon.name)
                                    } else {
                                        stream
                                    }
                                }
                                if (streams.isNotEmpty()) {
                                    collected += streams
                                    // Stop checking secondary declared type once this addon returned valid streams.
                                    break
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                addonLastError = "${addon.name}: ${e.message ?: "خطأ في الاتصال"}"
                            }
                        }
                        if (collected.isEmpty() && addonLastError != null) {
                            errors[addon.id] = addonLastError
                        }
                        collected
                    }
                }.awaitAll().flatten()
            }

            val requireNoFreeze = channel.mediaType == MediaType.LIVE
            val ranked = rankVideoStreamCandidates(
                candidates = results,
                preferredSourceAddonId = channel.addonId,
                requireNoFreeze = requireNoFreeze,
            )

            val audioOnlyItems = results.filter {
                it.isLikelyAudioOnly || VideoHttpHeaderPolicy.isAudioAddonStream(
                    url = it.url,
                    name = it.name,
                    title = it.title,
                    description = it.description,
                    mimeType = it.mimeType,
                    sourceAddonId = it.sourceAddonId,
                )
            }
            val excludedItems = if (requireNoFreeze) {
                results.filter { item ->
                    item !in audioOnlyItems && VideoHttpHeaderPolicy.isExcludedVideoFormat(
                        url = item.url,
                        name = item.name,
                        title = item.title,
                        description = item.description,
                    )
                }
            } else {
                emptyList()
            }
            val videoClassifiedNames = results
                .filter { it !in audioOnlyItems }
                .map { formatStreamLabel(it) }
                .distinct()
            val selectedPrimary = ranked.firstOrNull()
            val diagnostic = VideoStreamResolutionDiagnostic(
                addonNames = streamAddons.map { it.name },
                channelName = channel.name,
                requestedStreamTypes = candidateTypes,
                totalReturnedCount = results.size,
                videoClassifiedNames = videoClassifiedNames,
                excludedVideoNames = excludedItems.map { formatStreamLabel(it) }.distinct(),
                audioOnlyCount = audioOnlyItems.size,
                noFreezeCount = if (requireNoFreeze) ranked.size else ranked.count {
                    VideoHttpHeaderPolicy.isNoFreezeVideoStream(it.url, it.name, it.title, it.description, it.mimeType, it.sourceAddonId)
                },
                selectedSourceName = selectedPrimary?.let { formatStreamLabel(it) },
                isNoFreezeSelected = selectedPrimary != null && VideoHttpHeaderPolicy.isNoFreezeVideoStream(
                    selectedPrimary.url,
                    selectedPrimary.name,
                    selectedPrimary.title,
                    selectedPrimary.description,
                    selectedPrimary.mimeType,
                    selectedPrimary.sourceAddonId,
                ),
                linkType = selectedPrimary?.let { VideoHttpHeaderPolicy.classifyVideoLinkType(it.url) },
                requiredHeaderNames = selectedPrimary?.headers?.keys?.sorted().orEmpty(),
            )
            lastVideoResolutionDiagnostic = diagnostic
            runCatching { Log.i(TAG, diagnostic.toSanitizedSummary()) }

            if (ranked.isNotEmpty()) {
                Result.success(ranked)
            } else if (errors.isNotEmpty() && results.isEmpty()) {
                val detail = errors.values.joinToString(" | ")
                Result.failure(IllegalStateException("تعذر جلب رابط البث من الإضافات: $detail"))
            } else if (testedCount.get() == 0 && skippedByPrefix.isNotEmpty()) {
                val names = skippedByPrefix.values.joinToString("، ")
                Result.failure(
                    IllegalStateException("معرّف القناة غير متوافق مع بادئة المعرّفات (idPrefixes) في الإضافات: $names"),
                )
            } else if (results.isEmpty()) {
                Result.failure(IllegalStateException("لم تُرجع الإضافات المتوافقة أي روابط بث متاحة لهذا المحتوى."))
            } else if (!requireNoFreeze) {
                Result.failure(
                    IllegalStateException("الإضافات المتوافقة أرجعت مصادر صوتية فقط ولا يوجد رابط فيديو متاح لهذا المحتوى."),
                )
            } else if (audioOnlyItems.size == results.size) {
                val hasVideoAddon = streamAddons.any { !it.isDedicatedExternalAudioAddon() }
                val message = if (!hasVideoAddon) {
                    val names = streamAddons.joinToString("، ") { it.name }
                    "الإضافة الحالية ($names) تُرجع مصادر صوتية فقط ولا يوجد مصدر فيديو بصيغة NoFreeze. ثبّت إضافة قنوات فيديو متوافقة (مثل TvVoo) لتشغيل القنوات."
                } else {
                    "الإضافات المتوافقة أرجعت مصادر صوتية فقط ولا يوجد مصدر فيديو بصيغة NoFreeze لهذه القناة."
                }
                Result.failure(IllegalStateException(message))
            } else if (excludedItems.isNotEmpty() && audioOnlyItems.size + excludedItems.size == results.size) {
                Result.failure(
                    IllegalStateException("تم استبعاد مصادر الفيديو غير المطلوبة (Clean/V2/Play3/Backup) ولا يوجد مصدر فيديو بصيغة NoFreeze متاح لهذه القناة."),
                )
            } else {
                Result.failure(
                    IllegalStateException("أرجعت الإضافات مصادر بث، لكن لا يوجد مصدر فيديو بصيغة NoFreeze متاح لهذه القناة."),
                )
            }
        }

    internal fun rankVideoStreamCandidates(
        candidates: List<StremioStreamItem>,
        preferredSourceAddonId: String?,
        requireNoFreeze: Boolean = true,
    ): List<StremioStreamItem> {
        if (candidates.isEmpty()) return emptyList()
        val deduped = linkedMapOf<String, StremioStreamItem>()
        for (item in candidates) {
            val cleanUrl = item.url.trim()
            if (cleanUrl.isEmpty()) continue
            val existing = deduped[cleanUrl]
            if (existing == null) {
                deduped[cleanUrl] = item
            } else {
                deduped[cleanUrl] = existing.copy(
                    name = existing.name.ifBlank { item.name },
                    title = existing.title.ifBlank { item.title },
                    headers = existing.headers.ifEmpty { item.headers },
                    mimeType = existing.mimeType ?: item.mimeType,
                    filename = existing.filename ?: item.filename,
                    description = existing.description.ifBlank { item.description },
                    isLive = existing.isLive ?: item.isLive,
                    isLikelyAudioOnly = existing.isLikelyAudioOnly || item.isLikelyAudioOnly,
                )
            }
        }
        return deduped.values
            .filter { item ->
                if (item.isLikelyAudioOnly) return@filter false
                if (VideoHttpHeaderPolicy.isAudioAddonStream(
                        url = item.url,
                        name = item.name,
                        title = item.title,
                        description = item.description,
                        mimeType = item.mimeType,
                        sourceAddonId = item.sourceAddonId,
                    )
                ) {
                    return@filter false
                }
                if (!requireNoFreeze) return@filter true
                VideoHttpHeaderPolicy.isNoFreezeVideoStream(
                    url = item.url,
                    name = item.name,
                    title = item.title,
                    description = item.description,
                    mimeType = item.mimeType,
                    sourceAddonId = item.sourceAddonId,
                )
            }
            .sortedWith(
                compareBy<StremioStreamItem>(
                    // 1. Prefer streams from the addon that discovered the channel.
                    { if (preferredSourceAddonId != null && it.sourceAddonId == preferredSourceAddonId) 0 else 1 },
                    // 2. Prefer streams with explicit/recognized playable video container/protocol.
                    { streamFormatPriority(it) },
                ),
            )
    }

    private fun formatStreamLabel(item: StremioStreamItem): String =
        listOf(item.name.trim(), item.title.trim())
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString(" | ")
            .ifBlank { "(unnamed)" }

    internal data class VideoStreamResolutionDiagnostic(
        val addonNames: List<String>,
        val channelName: String,
        val requestedStreamTypes: List<String>,
        val totalReturnedCount: Int,
        val videoClassifiedNames: List<String>,
        val excludedVideoNames: List<String>,
        val audioOnlyCount: Int,
        val noFreezeCount: Int,
        val selectedSourceName: String?,
        val isNoFreezeSelected: Boolean,
        val linkType: String?,
        val requiredHeaderNames: List<String>,
    ) {
        fun toSanitizedSummary(): String =
            "VideoResolve addons=${addonNames.joinToString(",")} " +
                "channel=\"$channelName\" " +
                "types=${requestedStreamTypes.joinToString(",")} " +
                "returned=$totalReturnedCount " +
                "audioOnly=$audioOnlyCount " +
                "excluded=${excludedVideoNames.joinToString(";")} " +
                "videoCandidates=${videoClassifiedNames.joinToString(";")} " +
                "noFreezeCount=$noFreezeCount " +
                "selected=\"${selectedSourceName ?: "NONE"}\" " +
                "isNoFreeze=$isNoFreezeSelected " +
                "linkType=${linkType ?: "none"} " +
                "requiredHeaders=[${requiredHeaderNames.joinToString(",")}]"
    }

    private fun streamFormatPriority(item: StremioStreamItem): Int {
        val path = item.url.substringBefore('?').substringBefore('#').lowercase()
        val mime = item.mimeType?.lowercase().orEmpty()
        return when {
            mime == "application/x-mpegurl" || path.endsWith(".m3u8") -> 0
            mime == "application/dash+xml" || path.endsWith(".mpd") -> 1
            mime == "video/mp2t" || path.endsWith(".ts") || path.endsWith(".mpegts") -> 2
            mime == "video/mp4" || path.endsWith(".mp4") -> 3
            mime == "video/x-matroska" || path.endsWith(".mkv") -> 4
            mime == "video/webm" || path.endsWith(".webm") -> 5
            mime.startsWith("video/") -> 6
            else -> 7
        }
    }

    private suspend fun syncContentAddons(
        contentAddons: List<StremioAddon>,
        force: Boolean = true,
    ): Result<Unit> =
        refreshMutex.withLock {
            val signature = computeContentSignature(contentAddons)
            val allInstalled = _installedAddonsCache.value
            val installedCount = allInstalled.size
            val disabledContentCount = allInstalled.count { !it.enabled && it.isPlayableContentAddon() }
            if (!force && signature == lastLoadedSignature) {
                _status.value = _status.value.copy(
                    installedAddonsCount = installedCount,
                    disabledContentAddonsCount = disabledContentCount,
                )
                return@withLock Result.success(Unit)
            }
            lastLoadedSignature = signature
            val catalogAddons = selectEnabledCatalogAddons(contentAddons)
            val streamAddons = selectEnabledStreamAddons(contentAddons)
            val streamOnlyCount = streamAddons.count { !it.canProvideCatalogContent() }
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
                    sectionErrors = emptyMap(),
                    searchOnlyAddonsCount = 0,
                    enabledStreamAddonsCount = 0,
                    lastSyncedAtMs = null,
                    installedAddonsCount = installedCount,
                    disabledContentAddonsCount = disabledContentCount,
                    enabledStreamOnlyAddonsCount = 0,
                    catalogFetchSucceeded = false,
                )
                return@withLock Result.success(Unit)
            }

            if (catalogAddons.isEmpty()) {
                // Only Stream-only addons are enabled — valid state, no catalog error!
                _liveChannelsRaw.value = emptyList()
                _moviesRaw.value = emptyList()
                _seriesRaw.value = emptyList()
                _status.value = AddonContentStatus(
                    enabledContentAddonsCount = contentAddons.size,
                    hasEnabledLiveAddon = hasLive,
                    hasEnabledMovieAddon = hasMovies,
                    hasEnabledSeriesAddon = hasSeries,
                    isSyncing = false,
                    syncProgress = 1f,
                    syncMessage = "تم تفعيل إضافات البث. أضف إضافة كتالوج لعرض القوائم.",
                    addonErrors = emptyMap(),
                    sectionErrors = emptyMap(),
                    searchOnlyAddonsCount = 0,
                    enabledStreamAddonsCount = streamAddons.size,
                    lastSyncedAtMs = System.currentTimeMillis(),
                    installedAddonsCount = installedCount,
                    disabledContentAddonsCount = disabledContentCount,
                    enabledStreamOnlyAddonsCount = streamOnlyCount,
                    catalogFetchSucceeded = false,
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
                sectionErrors = emptyMap(),
                enabledStreamAddonsCount = streamAddons.size,
                installedAddonsCount = installedCount,
                disabledContentAddonsCount = disabledContentCount,
                enabledStreamOnlyAddonsCount = streamOnlyCount,
                catalogFetchSucceeded = false,
            )

            val errors = ConcurrentHashMap<String, String>()
            val sectionErrors = ConcurrentHashMap<SyncSection, String>()
            val searchOnlyCounter = java.util.concurrent.atomic.AtomicInteger(0)
            val liveItems = mutableListOf<Channel>()
            val movieItems = mutableListOf<Channel>()
            val seriesItems = mutableListOf<SeriesItem>()

            try {
                val results = coroutineScope {
                    catalogAddons.map { addon ->
                        async { fetchAllCatalogsForAddon(addon, errors, sectionErrors, searchOnlyCounter) }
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

                val effectiveSectionErrors = buildMap {
                    sectionErrors.forEach { (section, msg) ->
                        val hasItems = when (section) {
                            SyncSection.LIVE -> liveItems.isNotEmpty()
                            SyncSection.MOVIE -> movieItems.isNotEmpty()
                            SyncSection.SERIES -> seriesItems.isNotEmpty()
                        }
                        if (!hasItems) put(section, msg)
                    }
                }

                val statusMessage = when {
                    errors.isNotEmpty() && liveItems.isEmpty() && movieItems.isEmpty() && seriesItems.isEmpty() ->
                        errors.values.first()
                    errors.isNotEmpty() ->
                        "تمت المزامنة مع بعض التنبيهات في ${errors.size} إضافة"
                    searchOnlyCounter.get() > 0 && liveItems.isEmpty() && movieItems.isEmpty() && seriesItems.isEmpty() ->
                        "الإضافات المفعّلة تعتمد على البحث. استخدم شريط البحث للوصول إلى المحتوى."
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
                    sectionErrors = effectiveSectionErrors,
                    searchOnlyAddonsCount = searchOnlyCounter.get(),
                    enabledStreamAddonsCount = streamAddons.size,
                    lastSyncedAtMs = System.currentTimeMillis(),
                    installedAddonsCount = installedCount,
                    disabledContentAddonsCount = disabledContentCount,
                    enabledStreamOnlyAddonsCount = streamOnlyCount,
                    catalogFetchSucceeded = errors.isEmpty() && effectiveSectionErrors.isEmpty(),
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
        sectionErrors: ConcurrentHashMap<SyncSection, String>,
        searchOnlyCounter: java.util.concurrent.atomic.AtomicInteger,
    ): AddonCatalogBundle {
        val compatIssue = addon.compatibilityIssueAr()
        if (compatIssue != null) {
            val msg = "${addon.name}: $compatIssue"
            errors[addon.id] = msg
            recordSectionErrorsForAddon(addon, msg, sectionErrors)
            return AddonCatalogBundle()
        }

        val hydratedCatalogs = if (addon.catalogs.isNotEmpty()) {
            addon.catalogs
        } else {
            try {
                stremioAddonClient.fetchCatalogDescriptors(addon)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = "${addon.name}: ${e.message ?: "تعذر قراءة الكتالوجات من ملف التعريف"}"
                errors[addon.id] = msg
                recordSectionErrorsForAddon(addon, msg, sectionErrors)
                return AddonCatalogBundle()
            }
        }

        if (hydratedCatalogs.isEmpty()) {
            val msg = "${addon.name}: لا تحتوي الإضافة على كتالوج قابل للتصفح."
            errors[addon.id] = msg
            recordSectionErrorsForAddon(addon, msg, sectionErrors)
            return AddonCatalogBundle()
        }

        val browsableCatalogs = hydratedCatalogs.filter { !it.searchRequired }
        if (browsableCatalogs.isEmpty()) {
            // Valid search-only addon (e.g., all catalogs require `search` extra)
            searchOnlyCounter.incrementAndGet()
            return AddonCatalogBundle()
        }

        val live = mutableListOf<Channel>()
        val movies = mutableListOf<Channel>()
        val series = mutableListOf<SeriesItem>()
        var anyCatalogSucceeded = false
        var lastError: String? = null
        val failedSectionsInAddon = mutableListOf<Pair<SyncSection, String>>()

        for (catalog in browsableCatalogs) {
            val typeLower = catalog.type.lowercase()
            val mappedSection = when {
                typeLower == "tv" || typeLower == "channel" -> SyncSection.LIVE
                typeLower == "movie" -> SyncSection.MOVIE
                typeLower == "series" -> SyncSection.SERIES
                else -> continue
            }

            val requiredExtraParams = resolveRequiredNonSearchExtras(catalog)
            if (requiredExtraParams == null) {
                val msg = "${addon.name}: الكتالوج (${catalog.id}) يتطلب معاملات إضافية غير متاحة."
                lastError = msg
                failedSectionsInAddon += mappedSection to msg
                continue
            }

            try {
                val pageResult = fetchCatalogWithPagination(
                    addon = addon,
                    catalog = catalog,
                    baseParams = requiredExtraParams,
                )
                anyCatalogSucceeded = true
                if (pageResult.partialError != null) {
                    lastError = pageResult.partialError
                    errors.putIfAbsent(addon.id, pageResult.partialError)
                }
                val defaultGroup = catalog.name.ifBlank { addon.name }
                val baseOrder = when (mappedSection) {
                    SyncSection.LIVE -> live.size
                    SyncSection.MOVIE -> movies.size
                    SyncSection.SERIES -> series.size
                }
                pageResult.items.forEachIndexed { idx, meta ->
                    val order = baseOrder + idx
                    when (mappedSection) {
                        SyncSection.LIVE -> live += meta.toChannel(addon, MediaType.LIVE, catalog.type, defaultGroup, order)
                        SyncSection.MOVIE -> movies += meta.toChannel(addon, MediaType.MOVIE, catalog.type, defaultGroup, order)
                        SyncSection.SERIES -> series += meta.toSeriesItem(addon, defaultGroup, order)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = "${addon.name}: ${e.message ?: "تعذر قراءة الكتالوج"}"
                lastError = msg
                failedSectionsInAddon += mappedSection to msg
            }
        }

        if (!anyCatalogSucceeded && lastError != null) {
            errors[addon.id] = lastError
        }
        for ((section, msg) in failedSectionsInAddon) {
            sectionErrors.putIfAbsent(section, msg)
        }

        return AddonCatalogBundle(live = live, movies = movies, series = series)
    }

    private suspend fun fetchCatalogWithPagination(
        addon: StremioAddon,
        catalog: com.liquidtv.app.domain.model.StremioCatalogDescriptor,
        baseParams: Map<String, String>,
    ): PaginatedCatalogResult {
        val collected = mutableListOf<StremioCatalogMeta>()
        val seenIds = HashSet<String>()
        val seenSkips = HashSet<Int>()
        val seenPageFingerprints = HashSet<String>()
        val supportsSkip = catalog.supportsSkip()
        var skip = 0
        var page = 0
        var partialError: String? = null

        while (page < MAX_CATALOG_SAFETY_PAGES) {
            if (!seenSkips.add(skip)) break
            val params = if (page == 0) {
                baseParams
            } else {
                baseParams + ("skip" to skip.toString())
            }
            val extraQuery = StremioAddonClient.formatCatalogExtraQuery(params)
            val batch = try {
                stremioAddonClient.fetchAddonCatalog(
                    addon = addon,
                    catalogId = catalog.id,
                    type = catalog.type,
                    extraQuery = extraQuery,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (page == 0) throw e
                partialError = "${addon.name} (${catalog.id}, skip=$skip): ${e.message ?: "تعذر قراءة الصفحة التالية"}"
                break
            }
            if (batch.isEmpty()) break
            val pageFingerprint = batch.joinToString("|") { "${it.type}:${it.id}" }
            if (!seenPageFingerprints.add(pageFingerprint)) break
            var addedCount = 0
            for (meta in batch) {
                if (seenIds.add("${meta.type}:${meta.id}")) {
                    collected += meta
                    addedCount++
                }
            }
            if (!supportsSkip || addedCount == 0) break
            val nextSkip = skip + batch.size
            if (nextSkip <= skip) break
            skip = nextSkip
            page++
        }
        if (supportsSkip && page >= MAX_CATALOG_SAFETY_PAGES && partialError == null) {
            partialError = "${addon.name} (${catalog.id}): تم الوصول للحد التقني الأقصى للصفحات ($MAX_CATALOG_SAFETY_PAGES)"
        }
        return PaginatedCatalogResult(items = collected, partialError = partialError)
    }

    private suspend fun queryRemoteChannelSearchCatalogs(query: String): List<Channel> {
        val addons = selectEnabledCatalogAddons(currentAddonsSnapshot())
            .filter { !it.configurationRequired && !it.url.contains("/[config]/") }
        if (addons.isEmpty()) return emptyList()
        return coroutineScope {
            addons.flatMap { addon ->
                val searchCatalogs = buildList {
                    addAll(addon.searchCatalogsForType("tv"))
                    addAll(addon.searchCatalogsForType("channel"))
                    addAll(addon.searchCatalogsForType("movie"))
                }.distinctBy { "${it.type.lowercase()}:${it.id}" }
                searchCatalogs.map { catalog ->
                    async {
                        val extraQuery = StremioAddonClient.formatCatalogExtraQuery(mapOf("search" to query))
                        runCatching {
                            val metas = stremioAddonClient.fetchAddonCatalog(
                                addon = addon,
                                catalogId = catalog.id,
                                type = catalog.type,
                                extraQuery = extraQuery,
                            )
                            val mediaType = if (catalog.type.equals("movie", true)) MediaType.MOVIE else MediaType.LIVE
                            val defaultGroup = catalog.name.ifBlank { addon.name }
                            metas.mapIndexed { idx, meta ->
                                meta.toChannel(addon, mediaType, catalog.type, defaultGroup, idx)
                            }
                        }.getOrDefault(emptyList())
                    }
                }
            }.awaitAll().flatten()
        }
    }

    private suspend fun queryRemoteSeriesSearchCatalogs(query: String): List<SeriesItem> {
        val addons = selectEnabledCatalogAddons(currentAddonsSnapshot())
            .filter { !it.configurationRequired && !it.url.contains("/[config]/") }
        if (addons.isEmpty()) return emptyList()
        return coroutineScope {
            addons.flatMap { addon ->
                addon.searchCatalogsForType("series")
                    .distinctBy { it.id }
                    .map { catalog ->
                        async {
                            val extraQuery = StremioAddonClient.formatCatalogExtraQuery(mapOf("search" to query))
                            runCatching {
                                val metas = stremioAddonClient.fetchAddonCatalog(
                                    addon = addon,
                                    catalogId = catalog.id,
                                    type = catalog.type,
                                    extraQuery = extraQuery,
                                )
                                val defaultGroup = catalog.name.ifBlank { addon.name }
                                metas.mapIndexed { idx, meta ->
                                    meta.toSeriesItem(addon, defaultGroup, idx)
                                }
                            }.getOrDefault(emptyList())
                        }
                    }
            }.awaitAll().flatten()
        }
    }

    private fun resolveRequiredNonSearchExtras(
        catalog: com.liquidtv.app.domain.model.StremioCatalogDescriptor,
    ): Map<String, String>? {
        val params = linkedMapOf<String, String>()
        for (reqName in catalog.extraRequired) {
            if (reqName.equals("search", ignoreCase = true)) continue
            val firstOption = catalog.extraOptions.entries
                .firstOrNull { it.key.equals(reqName, ignoreCase = true) }
                ?.value
                ?.firstOrNull { it.isNotBlank() }
                ?: return null
            params[reqName] = firstOption
        }
        return params
    }

    private fun recordSectionErrorsForAddon(
        addon: StremioAddon,
        message: String,
        sectionErrors: ConcurrentHashMap<SyncSection, String>,
    ) {
        if (addon.supportsLiveTvContent()) sectionErrors.putIfAbsent(SyncSection.LIVE, message)
        if (addon.supportsMoviesContent()) sectionErrors.putIfAbsent(SyncSection.MOVIE, message)
        if (addon.supportsSeriesContent()) sectionErrors.putIfAbsent(SyncSection.SERIES, message)
    }

    private suspend fun currentAddonsSnapshot(): List<StremioAddon> {
        val cached = _installedAddonsCache.value
        if (cached.isNotEmpty()) return cached
        val fetched = runCatching { addonPreferencesRepository.getInstalledAddonsOnce() }.getOrDefault(emptyList())
        if (fetched.isNotEmpty()) {
            _installedAddonsCache.value = fetched
            addonById.clear()
            fetched.forEach { addonById[it.id] = it }
        }
        return fetched
    }

    private fun resolveCandidateStremioTypes(channel: Channel): List<String> {
        val explicit = channel.addonItemType?.trim()?.takeIf { it.isNotEmpty() }
        return when (channel.mediaType) {
            MediaType.LIVE -> listOfNotNull(explicit, "tv", "channel").distinct()
            MediaType.MOVIE -> listOfNotNull(explicit, "movie").distinct()
            MediaType.SERIES_EPISODE -> listOfNotNull(explicit, "series").distinct()
        }
    }

    private fun resolveStreamRequestIdForAddon(
        addon: StremioAddon,
        channel: Channel,
    ): String? {
        val rawItemId = (channel.addonItemId ?: channel.externalId)?.trim()?.takeIf { it.isNotEmpty() }
        val imdbSeriesEpisodeId = if (
            channel.mediaType == MediaType.SERIES_EPISODE &&
            !channel.imdbId.isNullOrBlank() &&
            channel.seasonNumber > 0 &&
            channel.episodeNumber > 0
        ) {
            StremioAddonClient.formatResourceId(
                imdbId = channel.imdbId.trim(),
                isSeries = true,
                season = channel.seasonNumber,
                episode = channel.episodeNumber,
            )
        } else {
            null
        }
        val imdbMovieId = if (
            channel.mediaType == MediaType.MOVIE &&
            !channel.imdbId.isNullOrBlank()
        ) {
            channel.imdbId.trim()
        } else {
            null
        }
        val canonicalImdbId = imdbSeriesEpisodeId ?: imdbMovieId

        if (addon.id == channel.addonId) {
            if (rawItemId != null && addon.matchesIdPrefix("stream", rawItemId)) return rawItemId
            if (canonicalImdbId != null && addon.matchesIdPrefix("stream", canonicalImdbId)) return canonicalImdbId
            return null
        }

        // Third-party Stream addon: prefer canonical IMDb id (or imdb:S:E) when available
        if (canonicalImdbId != null && addon.matchesIdPrefix("stream", canonicalImdbId)) {
            return canonicalImdbId
        }
        if (rawItemId != null && addon.matchesIdPrefix("stream", rawItemId)) {
            return rawItemId
        }
        return null
    }

    private fun StremioCatalogMeta.toChannel(
        addon: StremioAddon,
        mediaType: MediaType,
        catalogType: String,
        defaultGroup: String,
        index: Int,
    ): Channel {
        val typeKey = type.trim().ifBlank { catalogType.trim() }
            .ifBlank { if (mediaType == MediaType.LIVE) "tv" else "movie" }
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
            addonItemType = typeKey,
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
        val merged = LinkedHashMap<String, Channel>(items.size)
        for (item in items) {
            val existing = merged[item.id]
            merged[item.id] = if (existing == null) {
                item
            } else {
                existing.copy(
                    logoUrl = preferNonBlank(existing.logoUrl, item.logoUrl),
                    groupTitle = preferNonBlank(existing.groupTitle, item.groupTitle),
                    categoryId = preferNonBlank(existing.categoryId, item.categoryId),
                    plot = preferNonBlank(existing.plot, item.plot),
                    rating = preferNonBlank(existing.rating, item.rating),
                    releaseYear = preferNonBlank(existing.releaseYear, item.releaseYear),
                    imdbId = preferNonBlank(existing.imdbId, item.imdbId),
                    addonId = preferNonBlank(existing.addonId, item.addonId),
                    addonItemId = preferNonBlank(existing.addonItemId, item.addonItemId),
                    addonItemType = preferNonBlank(existing.addonItemType, item.addonItemType),
                    isFavorite = existing.isFavorite || item.isFavorite,
                    lastWatchedAt = existing.lastWatchedAt ?: item.lastWatchedAt,
                    resumePositionMs = maxOf(existing.resumePositionMs, item.resumePositionMs),
                )
            }
        }
        return merged.values.toList()
    }

    private fun deduplicateSeries(items: List<SeriesItem>): List<SeriesItem> {
        val merged = LinkedHashMap<String, SeriesItem>(items.size)
        for (item in items) {
            val existing = merged[item.id]
            merged[item.id] = if (existing == null) {
                item
            } else {
                existing.copy(
                    coverUrl = preferNonBlank(existing.coverUrl, item.coverUrl),
                    categoryId = preferNonBlank(existing.categoryId, item.categoryId),
                    categoryName = preferNonBlank(existing.categoryName, item.categoryName),
                    plot = preferNonBlank(existing.plot, item.plot),
                    genre = preferNonBlank(existing.genre, item.genre),
                    releaseDate = preferNonBlank(existing.releaseDate, item.releaseDate),
                    rating = preferNonBlank(existing.rating, item.rating),
                    addonId = preferNonBlank(existing.addonId, item.addonId),
                    imdbId = preferNonBlank(existing.imdbId, item.imdbId),
                    isFavorite = existing.isFavorite || item.isFavorite,
                    lastWatchedAt = existing.lastWatchedAt ?: item.lastWatchedAt,
                )
            }
        }
        return merged.values.toList()
    }

    private fun preferNonBlank(primary: String?, fallback: String?): String? =
        primary?.takeIf { it.isNotBlank() } ?: fallback?.takeIf { it.isNotBlank() }

    private fun com.liquidtv.app.data.remote.StremioDetailedMeta.mergeWithFallback(
        plotFallback: String?,
        fallbackImdbId: String?,
        fallbackVideos: List<com.liquidtv.app.data.remote.StremioVideoItem>,
    ) = this.copy(
        description = this.description ?: plotFallback,
        imdbId = this.imdbId ?: fallbackImdbId,
        videos = this.videos.ifEmpty { fallbackVideos },
    )

    private data class PaginatedCatalogResult(
        val items: List<StremioCatalogMeta>,
        val partialError: String? = null,
    )

    private data class AddonCatalogBundle(
        val live: List<Channel> = emptyList(),
        val movies: List<Channel> = emptyList(),
        val series: List<SeriesItem> = emptyList(),
    )

    companion object {
        private const val TAG = "AddonContentRepo"
        const val ADDON_SOURCE_SUBSCRIPTION_ID = "sonix_addons_source"
        const val ADDON_STREAM_SCHEME = "addon-stream://"
        // Technical circuit breaker only (not a small content cap); normal pagination stops on empty/duplicate/no-progress pages.
        private const val MAX_CATALOG_SAFETY_PAGES = 200
        private val IMDB_REGEX = Regex("^tt\\d+$")

        fun selectEnabledContentAddons(addons: List<StremioAddon>): List<StremioAddon> =
            addons.filter { it.enabled && it.isPlayableContentAddon() }

        fun selectEnabledCatalogAddons(addons: List<StremioAddon>): List<StremioAddon> =
            addons.filter { it.enabled && it.canProvideCatalogContent() }

        fun selectEnabledStreamAddons(addons: List<StremioAddon>): List<StremioAddon> =
            addons.filter { it.enabled && it.canProvideStreams() }

        fun computeContentSignature(addons: List<StremioAddon>): String =
            addons.sortedBy { it.id }.joinToString("|") { addon ->
                val res = addon.resources.sorted().joinToString(",")
                val types = addon.types.sorted().joinToString(",")
                val prefixes = addon.idPrefixes.sorted().joinToString(",")
                val cats = addon.catalogs.sortedBy { "${it.type}:${it.id}" }
                    .joinToString(",") { "${it.type}:${it.id}:${it.searchRequired}" }
                "${addon.id}@${addon.version}:${addon.url}:${addon.enabled}:${addon.configurationRequired}:r=[$res]:t=[$types]:p=[$prefixes]:c=[$cats]:rd=${addon.resourceDescriptors.size}"
            }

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
