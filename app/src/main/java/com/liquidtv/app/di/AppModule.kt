package com.liquidtv.app.di

import android.content.Context
import androidx.room.Room
import com.liquidtv.app.data.datastore.AddonPreferencesDataStore
import com.liquidtv.app.data.datastore.UserPreferencesDataStore
import com.liquidtv.app.data.local.LiquidTVDatabase
import com.liquidtv.app.data.local.dao.*
import com.liquidtv.app.data.repository.ChannelRepositoryImpl
import com.liquidtv.app.data.repository.SubscriptionRepositoryImpl
import com.liquidtv.app.data.security.AndroidKeystoreCredentialCrypto
import com.liquidtv.app.data.security.CredentialCrypto
import com.liquidtv.app.data.security.LogSanitizer
import com.liquidtv.app.BuildConfig
import com.liquidtv.app.data.audio.AddonAudioCatalogRepository
import com.liquidtv.app.data.audio.AddonStreamProbe
import com.liquidtv.app.data.audio.DefaultAddonAudioCatalogRepository
import com.liquidtv.app.data.audio.DefaultExternalAudioCatalogRepository
import com.liquidtv.app.data.audio.ExternalAudioCatalogRepository
import com.liquidtv.app.data.audio.OkHttpAddonStreamProbe
import com.liquidtv.app.data.sonix.DisabledSonixControlRepository
import com.liquidtv.app.data.sonix.OfflineTrialSonixControlApi
import com.liquidtv.app.data.sonix.SonixControlApi
import com.liquidtv.app.data.trial.LocalTrialAccessManager
import com.liquidtv.app.player.ExternalAudioController
import com.liquidtv.app.player.Media3ExternalAudioController
import com.liquidtv.app.domain.repository.AddonPreferencesRepository
import com.liquidtv.app.domain.repository.ChannelRepository
import com.liquidtv.app.domain.repository.SonixControlRepository
import com.liquidtv.app.domain.repository.SubscriptionRepository
import com.liquidtv.app.domain.repository.TrialAccessManager
import com.liquidtv.app.domain.repository.UserPreferencesRepository
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {

    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): LiquidTVDatabase =
        Room.databaseBuilder(context, LiquidTVDatabase::class.java, "liquid_tv.db")
            .addMigrations(
                LiquidTVDatabase.MIGRATION_1_2,
                LiquidTVDatabase.MIGRATION_2_3,
                LiquidTVDatabase.MIGRATION_3_4,
            )
            .build()

    @Provides
    fun provideSubscriptionDao(db: LiquidTVDatabase): SubscriptionDao = db.subscriptionDao()

    @Provides
    fun provideChannelDao(db: LiquidTVDatabase): ChannelDao = db.channelDao()

    @Provides
    fun provideSeriesDao(db: LiquidTVDatabase): SeriesDao = db.seriesDao()

    @Provides
    fun provideCategoryDao(db: LiquidTVDatabase): CategoryDao = db.categoryDao()

    @Provides
    fun provideWatchHistoryDao(db: LiquidTVDatabase): WatchHistoryDao = db.watchHistoryDao()

    @Provides
    fun provideEpgDao(db: LiquidTVDatabase): EpgDao = db.epgDao()
}

/**
 * Thread-safe in-memory CookieJar that preserves session/CDN/load-balancer cookies across
 * Xtream API calls, HTTP 302 redirects, HLS playlists, MPEG-TS streams, and external audio.
 */
internal class InMemoryCookieJar(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) : CookieJar {
    private val store = ConcurrentHashMap<String, MutableList<Cookie>>()

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if (cookies.isEmpty()) return
        val hostKey = url.host.lowercase()
        val now = clockMs()
        val bucket = store.computeIfAbsent(hostKey) { mutableListOf() }
        synchronized(bucket) {
            bucket.removeAll { it.expiresAt < now }
            for (incoming in cookies) {
                bucket.removeAll {
                    it.name == incoming.name &&
                        it.domain == incoming.domain &&
                        it.path == incoming.path
                }
                if (incoming.expiresAt >= now) {
                    bucket.add(incoming)
                }
            }
            if (bucket.size > MAX_COOKIES_PER_HOST) {
                val excess = bucket.size - MAX_COOKIES_PER_HOST
                repeat(excess) { bucket.removeAt(0) }
            }
        }
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        if (store.isEmpty()) return emptyList()
        val now = clockMs()
        val matched = mutableListOf<Cookie>()
        val expiredHosts = mutableListOf<String>()
        for ((hostKey, bucket) in store) {
            synchronized(bucket) {
                bucket.removeAll { it.expiresAt < now }
                if (bucket.isEmpty()) {
                    expiredHosts += hostKey
                } else {
                    for (cookie in bucket) {
                        if (cookie.matches(url)) {
                            matched += cookie
                        }
                    }
                }
            }
        }
        expiredHosts.forEach { key ->
            val bucket = store[key]
            if (bucket != null) {
                synchronized(bucket) {
                    if (bucket.isEmpty()) store.remove(key, bucket)
                }
            }
        }
        return matched
    }

    private companion object {
        const val MAX_COOKIES_PER_HOST = 64
    }
}

@Module
@InstallIn(SingletonComponent::class)
object NetworkModule {

    const val DEFAULT_MEDIA_USER_AGENT =
        "ExoPlayerLib/2.19.1 (Linux; Android 13) AndroidXMedia3/1.5.0"

    @Provides
    @Singleton
    fun provideOkHttpClient(): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .cookieJar(InMemoryCookieJar())
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)

        if (BuildConfig.DEBUG) {
            val safeLogger = HttpLoggingInterceptor { message ->
                android.util.Log.d("LiquidHttp", LogSanitizer.sanitizeUrl(message))
            }.apply {
                level = HttpLoggingInterceptor.Level.BASIC
            }
            builder.addInterceptor(safeLogger)
        }

        return builder
            .addInterceptor { chain ->
                val req = chain.request()
                val reqBuilder = req.newBuilder()
                if (req.header("User-Agent") == null) {
                    reqBuilder.header("User-Agent", DEFAULT_MEDIA_USER_AGENT)
                }
                chain.proceed(reqBuilder.build())
            }
            .build()
    }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class RepositoryModule {

    @Binds
    @Singleton
    abstract fun bindCredentialCrypto(impl: AndroidKeystoreCredentialCrypto): CredentialCrypto

    @Binds
    @Singleton
    abstract fun bindSonixControlApi(impl: OfflineTrialSonixControlApi): SonixControlApi

    @Binds
    @Singleton
    abstract fun bindSonixControlRepository(impl: DisabledSonixControlRepository): SonixControlRepository

    @Binds
    @Singleton
    abstract fun bindTrialAccessManager(impl: LocalTrialAccessManager): TrialAccessManager

    @Binds
    @Singleton
    abstract fun bindSubscriptionRepository(impl: SubscriptionRepositoryImpl): SubscriptionRepository

    @Binds
    @Singleton
    abstract fun bindChannelRepository(impl: ChannelRepositoryImpl): ChannelRepository

    @Binds
    @Singleton
    abstract fun bindUserPreferencesRepository(impl: UserPreferencesDataStore): UserPreferencesRepository

    @Binds
    @Singleton
    abstract fun bindAddonPreferencesRepository(impl: AddonPreferencesDataStore): AddonPreferencesRepository

    @Binds
    @Singleton
    abstract fun bindExternalAudioCatalogRepository(
        impl: DefaultExternalAudioCatalogRepository,
    ): ExternalAudioCatalogRepository

    @Binds
    @Singleton
    abstract fun bindAddonStreamProbe(
        impl: OkHttpAddonStreamProbe,
    ): AddonStreamProbe

    @Binds
    @Singleton
    abstract fun bindAddonAudioCatalogRepository(
        impl: DefaultAddonAudioCatalogRepository,
    ): AddonAudioCatalogRepository

    @Binds
    @Singleton
    abstract fun bindExternalAudioController(
        impl: Media3ExternalAudioController,
    ): ExternalAudioController
}
