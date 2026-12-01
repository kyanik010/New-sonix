package com.liquidtv.app.ui.screens.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.liquidtv.app.domain.model.Category
import com.liquidtv.app.domain.model.Channel
import com.liquidtv.app.domain.model.ChannelEpgSummary
import com.liquidtv.app.domain.model.MediaType
import com.liquidtv.app.domain.model.PlaylistInfo
import com.liquidtv.app.domain.model.SeriesItem
import com.liquidtv.app.domain.model.Subscription
import com.liquidtv.app.domain.model.SyncStage
import com.liquidtv.app.domain.model.UserPreferences
import com.liquidtv.app.domain.repository.ChannelRepository
import com.liquidtv.app.domain.repository.SubscriptionRepository
import com.liquidtv.app.domain.repository.UserPreferencesRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale
import javax.inject.Inject

data class HomeUiState(
    val activeSubscription: Subscription? = null,
    val featuredContent: FeaturedContent? = null,
    val featuredChannel: Channel? = null,
    val featuredEpg: ChannelEpgSummary = ChannelEpgSummary(),
    val allChannels: List<Channel> = emptyList(),
    val featuredMovies: List<Channel> = emptyList(),
    val featuredSeries: List<SeriesItem> = emptyList(),
    val recentlyWatched: List<Channel> = emptyList(),
    val favoriteChannels: List<Channel> = emptyList(),
    val popularCategories: List<Category> = emptyList(),
    val clockVisible: Boolean = true,
    val isLoading: Boolean = true,
    val loadingProgress: Float = 0f,
    val loadingMessage: String? = null,
    val playlistInfo: PlaylistInfo? = null,
    val error: String? = null,
    val isTrueEmpty: Boolean = false,
    val isSyncError: Boolean = false,
)

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class HomeViewModel @Inject constructor(
    private val channelRepository: ChannelRepository,
    private val subscriptionRepository: SubscriptionRepository,
    private val userPreferencesRepository: UserPreferencesRepository,
) : ViewModel() {

    private data class ManualErrorState(
        val subscriptionId: String?,
        val message: String,
    )

    private data class BaseHomeSnapshot(
        val subscription: Subscription?,
        val featured: FeaturedContent?,
        val allChannels: List<Channel>,
        val movies: List<Channel>,
        val series: List<SeriesItem>,
        val recentlyWatched: List<Channel>,
        val favorites: List<Channel>,
        val categories: List<Category>,
        val playlistInfo: PlaylistInfo,
        val clockVisible: Boolean,
    )

    private val _uiState = MutableStateFlow(HomeUiState())
    val state: StateFlow<HomeUiState> = _uiState.asStateFlow()
    val uiState: StateFlow<HomeUiState> = state

    private val _manualError = MutableStateFlow<ManualErrorState?>(null)
    private val _isRefreshing = MutableStateFlow(false)
    private val _dismissedError = MutableStateFlow<String?>(null)
    private val selectionMutex = Mutex()
    private var lastFallbackSignatureBySub = mutableMapOf<String, String>()
    private var refreshJob: Job? = null

    init {
        observeSubscriptionChanges()
        observeSyncCompletion()
        loadData()
    }

    private fun observeSubscriptionChanges() {
        viewModelScope.launch {
            subscriptionRepository.activeSubscription
                .map { it?.id }
                .distinctUntilChanged()
                .collect {
                    _manualError.value = null
                    _dismissedError.value = null
                }
        }
    }

    private fun observeSyncCompletion() {
        viewModelScope.launch {
            channelRepository.getPlaylistInfo()
                .map { Triple(it.subscriptionId, it.isLoading, it.stage) }
                .distinctUntilChanged()
                .collect { (_, isLoading, stage) ->
                    if (isLoading || (stage == SyncStage.COMPLETED && !_isRefreshing.value)) {
                        _manualError.value = null
                    }
                    if (isLoading || stage == SyncStage.COMPLETED) {
                        _dismissedError.value = null
                    }
                }
        }
    }

    private fun loadData() {
        viewModelScope.launch {
            val baseSnapshotFlow = combine(
                subscriptionRepository.activeSubscription,
                channelRepository.getLiveChannelsPreview(60),
                channelRepository.getMoviesPreview(20),
                channelRepository.getSeriesPreview(20),
                channelRepository.getRecentlyWatched(),
                channelRepository.getFavoriteChannels(),
                channelRepository.getAllCategories(MediaType.LIVE),
                channelRepository.getPlaylistInfo(),
                userPreferencesRepository.userPreferences,
                channelRepository.getLockedCategoryNames(),
            ) { values ->
                @Suppress("UNCHECKED_CAST")
                val subscription = values[0] as Subscription?
                @Suppress("UNCHECKED_CAST")
                val allChannels = values[1] as List<Channel>
                @Suppress("UNCHECKED_CAST")
                val movies = values[2] as List<Channel>
                @Suppress("UNCHECKED_CAST")
                val series = values[3] as List<SeriesItem>
                @Suppress("UNCHECKED_CAST")
                val recentlyWatched = values[4] as List<Channel>
                @Suppress("UNCHECKED_CAST")
                val favorites = values[5] as List<Channel>
                @Suppress("UNCHECKED_CAST")
                val categories = values[6] as List<Category>
                val playlistInfo = values[7] as PlaylistInfo
                val prefs = values[8] as UserPreferences
                @Suppress("UNCHECKED_CAST")
                val lockedCats = values[9] as Set<String>

                val visibleChannels = filterVisibleChannels(allChannels, prefs.parentalControlEnabled, lockedCats)
                val visibleMovies = filterVisibleChannels(movies, prefs.parentalControlEnabled, lockedCats)
                val visibleSeries = filterVisibleSeries(series, prefs.parentalControlEnabled, lockedCats)

                val subKey = subscription?.id.orEmpty()
                val scanSignature = "${playlistInfo.stage}:${playlistInfo.isLoading}:${allChannels.size}:${movies.size}:${series.size}:${prefs.parentalControlEnabled}:${lockedCats.sorted().joinToString(",")}"
                val featured = resolveFeaturedForSession(
                    subscriptionKey = subKey,
                    scanSignature = scanSignature,
                    parentalControlEnabled = prefs.parentalControlEnabled,
                    lockedCats = lockedCats,
                    previewChannels = visibleChannels,
                )

                BaseHomeSnapshot(
                    subscription = subscription,
                    featured = featured,
                    allChannels = visibleChannels.take(24),
                    movies = visibleMovies.take(15),
                    series = visibleSeries.take(15),
                    recentlyWatched = recentlyWatched,
                    favorites = favorites,
                    categories = categories.take(12),
                    playlistInfo = playlistInfo,
                    clockVisible = prefs.clockVisible,
                )
            }

            combine(
                baseSnapshotFlow,
                _manualError,
                _isRefreshing,
                _dismissedError,
            ) { snapshot, manualError, isRefreshing, dismissedError ->
                val subscription = snapshot.subscription
                val playlistInfo = snapshot.playlistInfo
                val effectiveIsLoading = isRefreshing || playlistInfo.isLoading

                val scopedManualError = manualError
                    ?.takeIf { it.subscriptionId == subscription?.id }
                    ?.message

                val syncCompletedCleanly = playlistInfo.subscriptionId == subscription?.id &&
                    playlistInfo.stage == SyncStage.COMPLETED &&
                    playlistInfo.error == null &&
                    playlistInfo.failedSections.isEmpty()

                val repoError = when {
                    playlistInfo.error != null -> playlistInfo.error
                    syncCompletedCleanly -> null
                    else -> subscription?.lastError
                }

                val rawError = scopedManualError ?: repoError
                val effectiveError = if (effectiveIsLoading || (rawError != null && rawError == dismissedError)) {
                    null
                } else {
                    rawError
                }

                val hasNoContent = snapshot.allChannels.isEmpty() &&
                    snapshot.movies.isEmpty() &&
                    snapshot.series.isEmpty()

                val initialFeaturedChannel = when (val featured = snapshot.featured) {
                    is FeaturedContent.LiveChannel -> featured.channel
                    is FeaturedContent.Movie -> featured.channel
                    is FeaturedContent.Series, null -> null
                }

                HomeUiState(
                    activeSubscription = subscription,
                    featuredContent = snapshot.featured,
                    featuredChannel = initialFeaturedChannel,
                    allChannels = snapshot.allChannels,
                    featuredMovies = snapshot.movies,
                    featuredSeries = snapshot.series,
                    recentlyWatched = snapshot.recentlyWatched,
                    favoriteChannels = snapshot.favorites,
                    popularCategories = snapshot.categories,
                    clockVisible = snapshot.clockVisible,
                    isLoading = effectiveIsLoading,
                    loadingProgress = playlistInfo.loadingProgress,
                    loadingMessage = playlistInfo.statusMessage
                        ?: if (effectiveIsLoading) "جارٍ مزامنة الاشتراك..." else null,
                    playlistInfo = playlistInfo,
                    error = effectiveError,
                    isTrueEmpty = !effectiveIsLoading && effectiveError == null && hasNoContent,
                    isSyncError = !effectiveIsLoading && effectiveError != null,
                )
            }
                .flatMapLatest { state ->
                    when (val featured = state.featuredContent) {
                        is FeaturedContent.LiveChannel -> {
                            combine(
                                channelRepository.observeChannelById(featured.id),
                                channelRepository.observeChannelEpg(featured.channel),
                            ) { latestChannel, epg ->
                                val resolved = latestChannel ?: featured.channel
                                state.copy(
                                    featuredContent = featured.copy(channel = resolved),
                                    featuredChannel = resolved,
                                    featuredEpg = epg,
                                )
                            }
                        }

                        is FeaturedContent.Movie -> {
                            channelRepository.observeChannelById(featured.id).map { latestMovie ->
                                val resolved = latestMovie ?: featured.channel
                                state.copy(
                                    featuredContent = featured.copy(channel = resolved),
                                    featuredChannel = resolved,
                                    featuredEpg = ChannelEpgSummary(),
                                )
                            }
                        }

                        is FeaturedContent.Series -> {
                            channelRepository.getSeriesById(featured.id).map { latestSeries ->
                                val resolved = latestSeries ?: featured.series
                                state.copy(
                                    featuredContent = featured.copy(series = resolved),
                                    featuredChannel = null,
                                    featuredEpg = ChannelEpgSummary(),
                                )
                            }
                        }

                        null -> flowOf(state)
                    }
                }
                .catch { throwable ->
                    if (throwable is CancellationException) throw throwable
                    val current = _uiState.value
                    emit(
                        current.copy(
                            isLoading = false,
                            error = throwable.message ?: "حدث خطأ غير متوقع",
                            isTrueEmpty = false,
                            isSyncError = true,
                        )
                    )
                }
                .collect { state ->
                    _uiState.value = state
                }
        }
    }

    private suspend fun resolveFeaturedForSession(
        subscriptionKey: String,
        scanSignature: String,
        parentalControlEnabled: Boolean,
        lockedCats: Set<String>,
        previewChannels: List<Channel>,
    ): FeaturedContent? = selectionMutex.withLock {
        val existing = FeaturedSessionStore.get(subscriptionKey)
        if (existing != null) {
            val categoryAllowed = FeaturedContentSelector.isCategoryAllowed(
                categoryName = existing.content.categoryName,
                parentalControlEnabled = parentalControlEnabled,
                lockedCategories = lockedCats,
            )
            if (categoryAllowed) {
                if (!existing.isFallback || lastFallbackSignatureBySub[subscriptionKey] == scanSignature) {
                    return@withLock existing.content
                }
            } else {
                FeaturedSessionStore.clearIfMatches(subscriptionKey)
            }
        }

        val (liveSnapshot, movieSnapshot, seriesSnapshot) = withContext(Dispatchers.IO) {
            Triple(
                channelRepository.getLiveChannelsSnapshot(),
                channelRepository.getMoviesSnapshot(),
                channelRepository.getSeriesSnapshot(),
            )
        }

        if (liveSnapshot.isEmpty() && movieSnapshot.isEmpty() && seriesSnapshot.isEmpty()) {
            val fallback = previewChannels.firstOrNull { !it.logoUrl.isNullOrBlank() } ?: previewChannels.firstOrNull()
            return@withLock fallback?.let { FeaturedContent.LiveChannel(it, matchedSource = null) }
        }

        val lastKey = userPreferencesRepository.getLastFeaturedContentKey()
        val outcome = FeaturedContentSelector.selectForNewSession(
            liveChannels = liveSnapshot,
            movies = movieSnapshot,
            series = seriesSnapshot,
            parentalControlEnabled = parentalControlEnabled,
            lockedCategories = lockedCats,
            lastFeaturedKey = lastKey,
        )

        val chosen = outcome.content
        if (chosen != null) {
            FeaturedSessionStore.put(
                subscriptionKey = subscriptionKey,
                content = chosen,
                isFallback = outcome.isFallback,
            )
            if (outcome.isFallback) {
                lastFallbackSignatureBySub[subscriptionKey] = scanSignature
            } else {
                lastFallbackSignatureBySub.remove(subscriptionKey)
                userPreferencesRepository.setLastFeaturedContentKey(chosen.selectionKey)
            }
        }
        chosen
    }

    private fun filterVisibleChannels(
        channels: List<Channel>,
        parentalControlEnabled: Boolean,
        lockedCats: Set<String>,
    ): List<Channel> {
        if (!parentalControlEnabled || lockedCats.isEmpty()) return channels
        return channels.filter { ch ->
            val cat = ch.groupTitle?.trim()?.lowercase(Locale.ROOT)
            cat == null || cat !in lockedCats
        }
    }

    private fun filterVisibleSeries(
        series: List<SeriesItem>,
        parentalControlEnabled: Boolean,
        lockedCats: Set<String>,
    ): List<SeriesItem> {
        if (!parentalControlEnabled || lockedCats.isEmpty()) return series
        return series.filter { sr ->
            val cat = sr.categoryName?.trim()?.lowercase(Locale.ROOT)
            cat == null || cat !in lockedCats
        }
    }

    fun toggleFavorite(channelId: String) {
        viewModelScope.launch {
            channelRepository.toggleFavorite(channelId)
        }
    }

    fun toggleFeaturedFavorite() {
        val featured = _uiState.value.featuredContent ?: return
        viewModelScope.launch {
            when (featured) {
                is FeaturedContent.LiveChannel -> channelRepository.toggleFavorite(featured.id)
                is FeaturedContent.Movie -> channelRepository.toggleFavorite(featured.id)
                is FeaturedContent.Series -> channelRepository.toggleSeriesFavorite(featured.id)
            }
        }
    }

    fun refreshPlaylists() {
        if (refreshJob?.isActive == true) return
        val targetSubId = _uiState.value.activeSubscription?.id
        refreshJob = viewModelScope.launch {
            _manualError.value = null
            _dismissedError.value = null
            _isRefreshing.value = true
            try {
                val result = channelRepository.refreshPlaylists()
                result.onFailure { throwable ->
                    if (throwable is CancellationException) throw throwable
                    val message = throwable.message ?: "فشل تحديث الاشتراك"
                    _manualError.value = ManualErrorState(subscriptionId = targetSubId, message = message)
                }
            } catch (ce: CancellationException) {
                throw ce
            } finally {
                _isRefreshing.value = false
            }
        }
    }

    fun dismissError() {
        val currentError = _uiState.value.error
        _manualError.value = null
        if (currentError != null) {
            _dismissedError.value = currentError
        }
    }
}
