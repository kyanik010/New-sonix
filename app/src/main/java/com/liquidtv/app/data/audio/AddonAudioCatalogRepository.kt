package com.liquidtv.app.data.audio

import com.liquidtv.app.data.remote.StremioAddonClient
import com.liquidtv.app.data.remote.StremioCatalogMeta
import com.liquidtv.app.domain.model.AudioChannelBrand
import com.liquidtv.app.domain.model.DefaultAddonsRegistry
import com.liquidtv.app.domain.model.ExternalAudioChannel
import com.liquidtv.app.domain.model.ExternalAudioSourceType
import com.liquidtv.app.domain.model.ExternalAudioStreamCandidate
import com.liquidtv.app.domain.model.StremioAddon
import com.liquidtv.app.domain.model.StremioCatalogDescriptor
import com.liquidtv.app.domain.repository.AddonPreferencesRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.URI
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

data class AddonAudioCatalogOutcome(
    val addonInstalled: Boolean,
    val addonEnabled: Boolean,
    val addonId: String? = null,
    val addonName: String? = null,
    val channels: List<ExternalAudioChannel> = emptyList(),
    val errorMessage: String? = null,
    val fromCache: Boolean = false,
)

interface AddonAudioCatalogRepository {
    fun findCandidateAddon(addons: List<StremioAddon>): StremioAddon?
    fun peekCached(manifestUrl: String): AddonAudioCatalogOutcome?
    suspend fun loadCatalog(forceRefresh: Boolean = false): AddonAudioCatalogOutcome
    suspend fun resolveStreamForChannel(channel: ExternalAudioChannel): Result<ExternalAudioChannel>
    fun clearCache()
}

@Singleton
class DefaultAddonAudioCatalogRepository(
    private val addonPreferencesRepository: AddonPreferencesRepository,
    private val stremioAddonClient: StremioAddonClient,
    private val clockMs: () -> Long,
) : AddonAudioCatalogRepository {

    @Inject
    constructor(
        addonPreferencesRepository: AddonPreferencesRepository,
        stremioAddonClient: StremioAddonClient,
    ) : this(
        addonPreferencesRepository = addonPreferencesRepository,
        stremioAddonClient = stremioAddonClient,
        clockMs = { System.currentTimeMillis() },
    )

    private data class CacheEntry(
        val manifestUrl: String,
        val fetchedAtMs: Long,
        val outcome: AddonAudioCatalogOutcome,
    )

    private val loadMutex = Mutex()

    @Volatile
    private var cachedEntry: CacheEntry? = null

    override fun findCandidateAddon(addons: List<StremioAddon>): StremioAddon? {
        val validAddons = addons.filterNot {
            DefaultAddonsRegistry.isExcludedLegacyAddon(it.id, it.name) ||
                DefaultAddonsRegistry.isDefaultAddon(it.id)
        }
        return validAddons.firstOrNull { it.id.equals(SONIX_ADDONS_ID, ignoreCase = true) }
            ?: validAddons.firstOrNull {
                it.name.contains("sonix addons", ignoreCase = true) &&
                    it.supportsResource("catalog") &&
                    it.supportsResource("stream")
            }
            ?: validAddons.firstOrNull {
                it.supportsType("tv") &&
                    it.supportsResource("catalog") &&
                    it.supportsResource("stream")
            }
    }

    override fun peekCached(manifestUrl: String): AddonAudioCatalogOutcome? {
        val entry = cachedEntry ?: return null
        if (!entry.manifestUrl.equals(manifestUrl, ignoreCase = true)) return null
        if ((clockMs() - entry.fetchedAtMs) > CACHE_TTL_MS) return null
        return entry.outcome.copy(fromCache = true)
    }

    override suspend fun loadCatalog(forceRefresh: Boolean): AddonAudioCatalogOutcome {
        val addons = addonPreferencesRepository.getInstalledAddonsOnce()
        val addon = findCandidateAddon(addons)
            ?: return AddonAudioCatalogOutcome(
                addonInstalled = false,
                addonEnabled = false,
                channels = emptyList(),
                errorMessage = null,
            )

        if (!addon.enabled) {
            return AddonAudioCatalogOutcome(
                addonInstalled = true,
                addonEnabled = false,
                addonId = addon.id,
                addonName = addon.name,
                channels = emptyList(),
                errorMessage = "إضافة ${addon.name} معطّلة حالياً. فعّلها من شاشة الإضافات لاستخدام قنوات الصوت.",
            )
        }

        if (addon.configurationRequired || addon.url.contains("/[config]/")) {
            return AddonAudioCatalogOutcome(
                addonInstalled = true,
                addonEnabled = true,
                addonId = addon.id,
                addonName = addon.name,
                channels = emptyList(),
                errorMessage = "إضافة ${addon.name} تتطلب إكمال التهيئة قبل استخدامها.",
            )
        }

        if (!forceRefresh) {
            peekCached(addon.url)?.let { return it }
        }

        return loadMutex.withLock {
            val latestAddons = addonPreferencesRepository.getInstalledAddonsOnce()
            val latestAddon = findCandidateAddon(latestAddons)
                ?: return@withLock AddonAudioCatalogOutcome(
                    addonInstalled = false,
                    addonEnabled = false,
                    channels = emptyList(),
                )
            if (!latestAddon.enabled) {
                return@withLock AddonAudioCatalogOutcome(
                    addonInstalled = true,
                    addonEnabled = false,
                    addonId = latestAddon.id,
                    addonName = latestAddon.name,
                    channels = emptyList(),
                    errorMessage = "إضافة ${latestAddon.name} معطّلة حالياً. فعّلها من شاشة الإضافات لاستخدام قنوات الصوت.",
                )
            }
            if (!forceRefresh) {
                peekCached(latestAddon.url)?.let { return@withLock it }
            }

            try {
                val descriptors = stremioAddonClient.fetchCatalogDescriptors(latestAddon)
                val targetCatalog = selectArabiaTvCatalog(descriptors)
                    ?: throw IllegalStateException("لم يتم العثور على كتالوج القنوات العربية داخل إضافة ${latestAddon.name}.")

                val metas = stremioAddonClient.fetchAddonCatalog(
                    addon = latestAddon,
                    catalogId = targetCatalog.id,
                    type = targetCatalog.type,
                )
                val channels = extractBeinSportsChannels(
                    addon = latestAddon,
                    catalogName = targetCatalog.name.ifBlank { "Arabia" },
                    metas = metas,
                )
                if (channels.isEmpty()) {
                    throw IllegalStateException("لم يتم العثور على قنوات beIN SPORTS رياضية داخل كتالوج ${latestAddon.name}.")
                }

                val freshOutcome = AddonAudioCatalogOutcome(
                    addonInstalled = true,
                    addonEnabled = true,
                    addonId = latestAddon.id,
                    addonName = latestAddon.name,
                    channels = channels,
                    errorMessage = null,
                    fromCache = false,
                )
                cachedEntry = CacheEntry(
                    manifestUrl = latestAddon.url,
                    fetchedAtMs = clockMs(),
                    outcome = freshOutcome,
                )
                freshOutcome
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                val stale = cachedEntry?.takeIf { it.manifestUrl.equals(latestAddon.url, ignoreCase = true) }
                val message = e.message ?: "تعذّر جلب كتالوج الصوتيات من إضافة ${latestAddon.name}"
                if (stale != null && stale.outcome.channels.isNotEmpty()) {
                    stale.outcome.copy(
                        fromCache = true,
                        errorMessage = message,
                    )
                } else {
                    AddonAudioCatalogOutcome(
                        addonInstalled = true,
                        addonEnabled = true,
                        addonId = latestAddon.id,
                        addonName = latestAddon.name,
                        channels = emptyList(),
                        errorMessage = message,
                    )
                }
            }
        }
    }

    override suspend fun resolveStreamForChannel(channel: ExternalAudioChannel): Result<ExternalAudioChannel> {
        val addons = addonPreferencesRepository.getInstalledAddonsOnce()
        val addon = findAddonForChannel(addons, channel.addonId)
            ?: return Result.failure(
                IllegalStateException("إضافة Audio Addons غير مثبتة حالياً."),
            )
        if (!addon.enabled) {
            return Result.failure(
                IllegalStateException("إضافة ${addon.name} معطّلة حالياً. فعّلها من شاشة الإضافات."),
            )
        }
        val itemId = channel.addonItemId?.trim().takeIf { !it.isNullOrEmpty() }
            ?: return Result.failure(IllegalStateException("معرّف القناة داخل الإضافة غير متاح."))

        return try {
            val rawStreams = stremioAddonClient.fetchAddonStreams(
                addon = addon,
                type = "tv",
                itemId = itemId,
            )
            if (rawStreams.isEmpty()) {
                return Result.failure(IllegalStateException("لا توجد مسارات بث متاحة لقناة ${channel.name} في الإضافة."))
            }

            val prioritized = rawStreams.sortedBy { streamPriority(it.name, it.title, it.url, it.notWebReady) }
            val candidates = mutableListOf<ExternalAudioStreamCandidate>()
            val seenUrls = HashSet<String>()
            for (item in prioritized) {
                val cleanUrl = item.url.trim()
                if (cleanUrl.isEmpty() || !seenUrls.add(cleanUrl)) continue
                val ext = inferStreamExtension(cleanUrl)
                candidates += ExternalAudioStreamCandidate(
                    url = cleanUrl,
                    httpHeaders = item.headers,
                    containerExtension = ext,
                )
            }
            if (candidates.isEmpty()) {
                return Result.failure(IllegalStateException("لم تُعد الإضافة روابط بث صالحة لقناة ${channel.name}."))
            }

            val primary = candidates.first()
            Result.success(
                channel.copy(
                    streamUrl = primary.url,
                    containerExtension = primary.containerExtension.ifBlank { "m3u8" },
                    httpHeaders = primary.httpHeaders,
                    fallbackCandidates = candidates.drop(1),
                ),
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Result.failure(
                IllegalStateException(e.message ?: "تعذّر جلب رابط الصوت لقناة ${channel.name} من الإضافة", e),
            )
        }
    }

    override fun clearCache() {
        cachedEntry = null
    }

    private fun findAddonForChannel(addons: List<StremioAddon>, targetAddonId: String?): StremioAddon? {
        if (!targetAddonId.isNullOrBlank()) {
            addons.firstOrNull { it.id == targetAddonId }?.let { return it }
        }
        return findCandidateAddon(addons)
    }

    internal fun selectArabiaTvCatalog(descriptors: List<StremioCatalogDescriptor>): StremioCatalogDescriptor? {
        val tvCatalogs = descriptors.filter {
            it.type.equals("tv", ignoreCase = true) && !it.searchRequired
        }
        if (tvCatalogs.isEmpty()) return null
        return tvCatalogs.firstOrNull { it.id.equals("vavoo_tv_ar", ignoreCase = true) }
            ?: tvCatalogs.firstOrNull { it.id.equals("vavoo_tv_home_ar", ignoreCase = true) }
            ?: tvCatalogs.firstOrNull { it.id.endsWith("_ar", ignoreCase = true) }
            ?: tvCatalogs.firstOrNull {
                it.name.equals("Arabia", ignoreCase = true) ||
                    it.name.contains("arab", ignoreCase = true) ||
                    it.name.contains("عرب", ignoreCase = true)
            }
            ?: tvCatalogs.firstOrNull()
    }

    internal fun extractBeinSportsChannels(
        addon: StremioAddon,
        catalogName: String,
        metas: List<StremioCatalogMeta>,
    ): List<ExternalAudioChannel> {
        val filtered = mutableListOf<ExternalAudioChannel>()
        val seenIds = HashSet<String>()
        var seq = 0
        for (meta in metas) {
            if (!AudioSourceClassifier.isAddonBeinSportsChannel(meta.name, meta.genres)) continue
            if (!seenIds.add(meta.id)) continue
            seq++
            val qRank = AudioSourceClassifier.qualityRank(meta.name, meta.genres.joinToString(" "))
            filtered += ExternalAudioChannel(
                id = "addon:${addon.id}:${meta.id}",
                name = meta.name,
                number = seq.toString(),
                streamUrl = "",
                brand = AudioChannelBrand.BEIN_SPORTS,
                categoryName = "Audio Addons • $catalogName",
                containerExtension = "m3u8",
                qualityRank = qRank,
                qualityLabel = AudioSourceClassifier.qualityLabel(qRank),
                sourceType = ExternalAudioSourceType.ADDON,
                addonId = addon.id,
                addonItemId = meta.id,
            )
        }
        return AudioSourceClassifier.sortChannels(filtered).mapIndexed { idx, ch ->
            ch.copy(number = (idx + 1).toString())
        }
    }

    private fun streamPriority(name: String, title: String, url: String, notWebReady: Boolean): Int {
        val n = name.lowercase(Locale.ROOT)
        val t = title.lowercase(Locale.ROOT)
        val u = url.lowercase(Locale.ROOT)
        val base = when {
            n == "proxy" || t.contains("proxy") -> 0
            n == "nofreeze" || t.contains("no-freeze") || u.contains("/live/manifest.m3u8") -> 1
            t.contains("(clean)") || n == "vavoo" && u.contains("/hls/") -> 2
            t.contains("(v2)") -> 3
            t.contains("(play3)") || u.contains("/live2/play3/") -> 4
            else -> 5
        }
        return if (notWebReady) base + 10 else base
    }

    private fun inferStreamExtension(url: String): String {
        val path = runCatching { URI(url).path.orEmpty() }.getOrDefault("")
        return when {
            path.endsWith(".m3u8", ignoreCase = true) -> "m3u8"
            path.endsWith(".ts", ignoreCase = true) -> "ts"
            path.endsWith(".mp3", ignoreCase = true) -> "mp3"
            path.endsWith(".aac", ignoreCase = true) -> "aac"
            else -> "m3u8"
        }
    }

    companion object {
        const val SONIX_ADDONS_ID = "org.stremio.vavoo.clean"
        private const val CACHE_TTL_MS = 5 * 60 * 1000L
    }
}
