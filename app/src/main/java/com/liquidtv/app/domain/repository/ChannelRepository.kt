package com.liquidtv.app.domain.repository

import com.liquidtv.app.domain.model.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

interface ChannelRepository {
    fun getAllChannels(): Flow<List<Channel>>
    fun getLiveChannelsPreview(limit: Int = 60): Flow<List<Channel>> =
        getAllChannels().map { it.take(limit) }
    fun getMovies(): Flow<List<Channel>>
    fun getMoviesPreview(limit: Int = 20): Flow<List<Channel>> =
        getMovies().map { it.take(limit) }
    fun getSeries(): Flow<List<SeriesItem>>
    fun getSeriesPreview(limit: Int = 20): Flow<List<SeriesItem>> =
        getSeries().map { it.take(limit) }
    fun getSeriesById(seriesId: String): Flow<SeriesItem?>
    fun getEpisodesForSeries(seriesId: String): Flow<List<EpisodeItem>>
    suspend fun loadSeriesDetails(seriesId: String): Result<Unit>

    fun getFavoriteChannels(): Flow<List<Channel>>
    fun getRecentlyWatched(): Flow<List<Channel>>
    fun getChannelsByCategory(category: String, mediaType: MediaType = MediaType.LIVE): Flow<List<Channel>>
    fun getChannelsByLanguage(language: String): Flow<List<Channel>>
    fun getChannelsByCountry(country: String): Flow<List<Channel>>
    fun searchChannels(query: String): Flow<List<Channel>>
    fun searchSeries(query: String): Flow<List<SeriesItem>>
    fun getAllCategories(mediaType: MediaType = MediaType.LIVE): Flow<List<Category>>
    fun getAllLanguages(): Flow<List<Language>>
    fun getAllCountries(): Flow<List<Country>>
    fun getLockedCategoryNames(): Flow<Set<String>>
    suspend fun setCategoryLocked(categoryName: String, locked: Boolean)

    suspend fun getLiveChannelsSnapshot(): List<Channel> = getAllChannels().first()
    suspend fun getMoviesSnapshot(): List<Channel> = getMovies().first()
    suspend fun getSeriesSnapshot(): List<SeriesItem> = getSeries().first()
    fun observeChannelById(id: String): Flow<Channel?> =
        combine(getAllChannels(), getMovies()) { live, movies ->
            live.firstOrNull { it.id == id } ?: movies.firstOrNull { it.id == id }
        }
    suspend fun getChannelById(id: String): Channel?
    suspend fun getEpisodeById(episodeId: String): EpisodeItem?
    suspend fun toggleFavorite(channelId: String)
    suspend fun toggleSeriesFavorite(seriesId: String)
    suspend fun recordWatch(channelId: String, positionMs: Long = 0L, durationMs: Long = 0L)
    suspend fun recordEpisodeWatch(episodeId: String, positionMs: Long = 0L, durationMs: Long = 0L)
    suspend fun updateResumePosition(itemId: String, mediaType: MediaType, positionMs: Long)

    fun observeChannelEpg(channel: Channel): Flow<ChannelEpgSummary>
    suspend fun fetchShortEpgIfNeeded(channel: Channel): ChannelEpgSummary

    suspend fun refreshPlaylists(): Result<Unit>
    suspend fun clearWatchHistory()
    fun getPlaylistInfo(): Flow<PlaylistInfo>
}
