package com.liquidtv.app.ui.screens.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.liquidtv.app.data.security.SafeErrorHandler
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
import javax.inject.Inject

data class HomeUiState(
    val activeSubscription: Subscription? = null,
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
        val featured: Channel?,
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
                userPreferencesRepository.userPreferences
                    .map { it.clockVisible to it.parentalControlEnabled }
                    .distinctUntilChanged(),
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
                @Suppress("UNCHECKED_CAST")
                val prefPair = values[8] as Pair<Boolean, Boolean>
                val clockVisible = prefPair.first
                val parentalControlEnabled = prefPair.second
                @Suppress("UNCHECKED_CAST")
                val lockedCats = values[9] as Set<String>

                val visibleChannels = if (parentalControlEnabled && lockedCats.isNotEmpty()) {
                    allChannels.filter { ch ->
                        val cat = ch.groupTitle?.trim()?.lowercase()
                        cat == null || cat !in lockedCats
                    }
                } else {
                    allChannels
                }

                val featured = visibleChannels.firstOrNull { !it.logoUrl.isNullOrBlank() } ?: visibleChannels.firstOrNull()
                BaseHomeSnapshot(
                    subscription = subscription,
                    featured = featured,
                    allChannels = visibleChannels.take(24),
                    movies = movies.take(15),
                    series = series.take(15),
                    recentlyWatched = recentlyWatched,
                    favorites = favorites,
                    categories = categories.take(12),
                    playlistInfo = playlistInfo,
                    clockVisible = clockVisible,
                )
            }.distinctUntilChanged()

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

                val rawError = (scopedManualError ?: repoError)?.let {
                    SafeErrorHandler.sanitizeUserMessage(it, SafeErrorHandler.MSG_CONNECTION_FAILED)
                }
                val effectiveError = if (effectiveIsLoading || (rawError != null && rawError == dismissedError)) {
                    null
                } else {
                    rawError
                }

                val hasNoContent = snapshot.allChannels.isEmpty() &&
                    snapshot.movies.isEmpty() &&
                    snapshot.series.isEmpty()

                HomeUiState(
                    activeSubscription = subscription,
                    featuredChannel = snapshot.featured,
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
                    val featured = state.featuredChannel
                    if (featured == null) {
                        flowOf(state)
                    } else {
                        channelRepository.observeChannelEpg(featured)
                            .distinctUntilChanged()
                            .combine(flowOf(state)) { epg, s ->
                                s.copy(featuredEpg = epg)
                            }
                    }
                }
                .catch { throwable ->
                    if (throwable is CancellationException) throw throwable
                    SafeErrorHandler.logDiagnostic("HomeViewModel", "home_state_stream", throwable)
                    val current = _uiState.value
                    emit(
                        current.copy(
                            isLoading = false,
                            error = SafeErrorHandler.toSafeMessage(throwable, SafeErrorHandler.MSG_UNKNOWN),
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

    fun toggleFavorite(channelId: String) {
        viewModelScope.launch {
            channelRepository.toggleFavorite(channelId)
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
                    SafeErrorHandler.logDiagnostic("HomeViewModel", "home_refresh_playlists", throwable)
                    val message = SafeErrorHandler.toSafeMessage(throwable, "فشل تحديث الاشتراك")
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
