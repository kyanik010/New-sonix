package com.liquidtv.app.data.audio

import android.content.Context
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.liquidtv.app.BuildConfig
import com.liquidtv.app.data.remote.AddonHttpStatusException
import com.liquidtv.app.data.remote.StremioAddonClient
import com.liquidtv.app.data.remote.StremioCatalogMeta
import com.liquidtv.app.data.remote.StremioStreamItem
import com.liquidtv.app.data.security.CredentialCrypto
import com.liquidtv.app.data.security.SafeErrorHandler
import com.liquidtv.app.domain.model.AudioChannelBrand
import com.liquidtv.app.domain.model.DefaultAddonsRegistry
import com.liquidtv.app.domain.model.ExternalAudioChannel
import com.liquidtv.app.domain.model.ExternalAudioSourceType
import com.liquidtv.app.domain.model.ExternalAudioStreamCandidate
import com.liquidtv.app.domain.model.StremioAddon
import com.liquidtv.app.domain.model.StremioCatalogDescriptor
import com.liquidtv.app.domain.repository.AddonPreferencesRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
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
    val lastSyncedAtMs: Long? = null,
)

interface AddonAudioCatalogRepository {
    val refinedStreamEvents: SharedFlow<ExternalAudioChannel>
        get() = MutableSharedFlow<ExternalAudioChannel>().asSharedFlow()

    fun findCandidateAddon(addons: List<StremioAddon>): StremioAddon?
    fun peekCached(manifestUrl: String): AddonAudioCatalogOutcome?
    suspend fun preloadCached(): AddonAudioCatalogOutcome? = null
    suspend fun loadCatalog(forceRefresh: Boolean = false): AddonAudioCatalogOutcome
    suspend fun resolveStreamForChannel(
        channel: ExternalAudioChannel,
        forceRefresh: Boolean = false,
    ): Result<ExternalAudioChannel>
    fun clearCache()
}

@Serializable
private data class CachedAddonAudioCatalogEnvelope(
    val version: Int = 1,
    val manifestUrl: String = "",
    val channelOrder: List<String> = emptyList(),
    val fetchedAtMs: Long = 0L,
    val addonId: String? = null,
    val addonName: String? = null,
    val channels: List<ExternalAudioChannel> = emptyList(),
)

@Singleton
class DefaultAddonAudioCatalogRepository internal constructor(
    private val addonPreferencesRepository: AddonPreferencesRepository,
    private val stremioAddonClient: StremioAddonClient,
    private val addonStreamProbe: AddonStreamProbe,
    private val clockMs: () -> Long,
    private val context: Context?,
    private val credentialCrypto: CredentialCrypto?,
) : AddonAudioCatalogRepository {

    @Inject
    constructor(
        @ApplicationContext context: Context,
        credentialCrypto: CredentialCrypto,
        addonPreferencesRepository: AddonPreferencesRepository,
        stremioAddonClient: StremioAddonClient,
        addonStreamProbe: AddonStreamProbe,
    ) : this(
        addonPreferencesRepository = addonPreferencesRepository,
        stremioAddonClient = stremioAddonClient,
        addonStreamProbe = addonStreamProbe,
        clockMs = { System.currentTimeMillis() },
        context = context,
        credentialCrypto = credentialCrypto,
    )

    constructor(
        addonPreferencesRepository: AddonPreferencesRepository,
        stremioAddonClient: StremioAddonClient,
        addonStreamProbe: AddonStreamProbe,
        clockMs: () -> Long,
    ) : this(
        addonPreferencesRepository = addonPreferencesRepository,
        stremioAddonClient = stremioAddonClient,
        addonStreamProbe = addonStreamProbe,
        clockMs = clockMs,
        context = null,
        credentialCrypto = null,
    )

    constructor(
        addonPreferencesRepository: AddonPreferencesRepository,
        stremioAddonClient: StremioAddonClient,
        addonStreamProbe: AddonStreamProbe,
    ) : this(
        addonPreferencesRepository = addonPreferencesRepository,
        stremioAddonClient = stremioAddonClient,
        addonStreamProbe = addonStreamProbe,
        clockMs = { System.currentTimeMillis() },
        context = null,
        credentialCrypto = null,
    )

    constructor(
        addonPreferencesRepository: AddonPreferencesRepository,
        stremioAddonClient: StremioAddonClient,
        clockMs: () -> Long = { System.currentTimeMillis() },
    ) : this(
        addonPreferencesRepository = addonPreferencesRepository,
        stremioAddonClient = stremioAddonClient,
        addonStreamProbe = NoOpAddonStreamProbe,
        clockMs = clockMs,
        context = null,
        credentialCrypto = null,
    )

    private data class CacheEntry(
        val manifestUrl: String,
        val channelOrder: List<String>,
        val fetchedAtMs: Long,
        val outcome: AddonAudioCatalogOutcome,
    )

    private data class StreamCacheEntry(
        val fetchedAtMs: Long,
        val candidates: List<ExternalAudioStreamCandidate>,
        val policyVersion: Int = AddonAudioSourcePolicy.POLICY_VERSION,
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val loadMutex = Mutex()
    private val diskLock = Any()
    private val streamCache = ConcurrentHashMap<String, StreamCacheEntry>()
    private val probeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val backgroundProbeJobs = ConcurrentHashMap<String, Job>()
    private val _refinedStreamEvents = MutableSharedFlow<ExternalAudioChannel>(extraBufferCapacity = 8)
    override val refinedStreamEvents: SharedFlow<ExternalAudioChannel> = _refinedStreamEvents.asSharedFlow()

    @Volatile
    private var cachedEntry: CacheEntry? = null

    private val cacheFile: File?
        get() = context?.let { File(it.filesDir, ADDON_CACHE_FILE_NAME) }

    override fun findCandidateAddon(addons: List<StremioAddon>): StremioAddon? {
        val validAddons = addons.filterNot {
            DefaultAddonsRegistry.isExcludedLegacyAddon(it.id, it.name) ||
                (DefaultAddonsRegistry.isDefaultAddon(it.id) &&
                    !it.id.equals(SONIX_ADDONS_ID, ignoreCase = true))
        }
        val explicitSonix = validAddons.firstOrNull { it.id.equals(SONIX_ADDONS_ID, ignoreCase = true) }
        if (explicitSonix != null) {
            return explicitSonix.takeIf { it.url.isNotBlank() }
        }
        return validAddons.firstOrNull {
            it.name.contains("sonix addons", ignoreCase = true) &&
                it.url.isNotBlank() &&
                it.supportsResource("catalog") &&
                it.supportsResource("stream")
        } ?: validAddons.firstOrNull {
            it.url.isNotBlank() &&
                it.supportsType("tv") &&
                it.supportsResource("catalog") &&
                it.supportsResource("stream")
        }
    }

    override fun peekCached(manifestUrl: String): AddonAudioCatalogOutcome? =
        peekCachedForOrder(manifestUrl = manifestUrl, channelOrder = null)

    override suspend fun preloadCached(): AddonAudioCatalogOutcome? {
        val control = addonPreferencesRepository.getSonixAddonControlStateOnce().normalized()
        if (control.isCentrallyManaged && control.isCleared) return null
        val addon = findCandidateAddon(addonPreferencesRepository.getInstalledAddonsOnce()) ?: return null
        if (!addon.enabled || addon.configurationRequired || addon.url.contains("/[config]/")) return null
        val entry = ensureEntryLoadedFromDiskIfMissing(addon.url, control.channelOrder) ?: return null
        if (!entry.manifestUrl.equals(addon.url, ignoreCase = true)) return null
        val ordered = if (entry.channelOrder == control.channelOrder) {
            entry.outcome.channels
        } else {
            AudioSourceClassifier.applyAddonChannelOrder(entry.outcome.channels, control.channelOrder)
        }
        return entry.outcome.copy(
            channels = ordered,
            fromCache = true,
            lastSyncedAtMs = entry.fetchedAtMs.takeIf { it > 0L },
        )
    }

    private fun peekCachedForOrder(
        manifestUrl: String,
        channelOrder: List<String>?,
    ): AddonAudioCatalogOutcome? {
        val entry = ensureEntryLoadedFromDiskIfMissing(manifestUrl, channelOrder) ?: return null
        if (!entry.manifestUrl.equals(manifestUrl, ignoreCase = true)) return null
        if (channelOrder != null && entry.channelOrder != channelOrder) return null
        if ((clockMs() - entry.fetchedAtMs) > CACHE_TTL_MS) return null
        return entry.outcome.copy(
            fromCache = true,
            lastSyncedAtMs = entry.fetchedAtMs.takeIf { it > 0L },
        )
    }

    private fun ensureEntryLoadedFromDiskIfMissing(
        manifestUrl: String,
        channelOrder: List<String>?,
    ): CacheEntry? {
        cachedEntry?.let { return it }
        val file = cacheFile ?: return null
        val crypto = credentialCrypto ?: return null
        return synchronized(diskLock) {
            cachedEntry?.let { return@synchronized it }
            if (!file.isFile || file.length() <= 0L) return@synchronized null
            val envelope = runCatching {
                val decrypted = crypto.decrypt(file.readText(Charsets.UTF_8))
                json.decodeFromString<CachedAddonAudioCatalogEnvelope>(decrypted)
            }.getOrNull() ?: return@synchronized null
            if (envelope.channels.isEmpty() || !envelope.manifestUrl.equals(manifestUrl, ignoreCase = true)) {
                return@synchronized null
            }
            val ordered = AudioSourceClassifier.applyAddonChannelOrder(
                envelope.channels,
                channelOrder ?: envelope.channelOrder,
            )
            val restored = CacheEntry(
                manifestUrl = envelope.manifestUrl,
                channelOrder = channelOrder ?: envelope.channelOrder,
                fetchedAtMs = envelope.fetchedAtMs,
                outcome = AddonAudioCatalogOutcome(
                    addonInstalled = true,
                    addonEnabled = true,
                    addonId = envelope.addonId,
                    addonName = envelope.addonName,
                    channels = ordered,
                    fromCache = true,
                    lastSyncedAtMs = envelope.fetchedAtMs.takeIf { it > 0L },
                ),
            )
            cachedEntry = restored
            restored
        }
    }

    private fun persistCacheEntryEncrypted(entry: CacheEntry) {
        val file = cacheFile ?: return
        val crypto = credentialCrypto ?: return
        synchronized(diskLock) {
            runCatching {
                val parent = file.parentFile ?: return@runCatching
                if (!parent.exists()) parent.mkdirs()
                val envelope = CachedAddonAudioCatalogEnvelope(
                    version = 1,
                    manifestUrl = entry.manifestUrl,
                    channelOrder = entry.channelOrder,
                    fetchedAtMs = entry.fetchedAtMs,
                    addonId = entry.outcome.addonId,
                    addonName = entry.outcome.addonName,
                    channels = entry.outcome.channels,
                )
                val encrypted = crypto.encrypt(json.encodeToString(envelope)).toByteArray(Charsets.UTF_8)
                val temp = File(parent, "${file.name}.tmp")
                FileOutputStream(temp).use { out ->
                    out.write(encrypted)
                    out.flush()
                    out.fd.sync()
                }
                if (file.exists()) file.delete()
                if (!temp.renameTo(file)) {
                    temp.delete()
                }
            }
        }
    }

    override suspend fun loadCatalog(forceRefresh: Boolean): AddonAudioCatalogOutcome {
        val initialControl = addonPreferencesRepository.getSonixAddonControlStateOnce().normalized()
        if (initialControl.isCentrallyManaged && initialControl.isCleared) {
            clearCache()
            return AddonAudioCatalogOutcome(
                addonInstalled = false,
                addonEnabled = false,
                addonId = SONIX_ADDONS_ID,
                addonName = "SONIX ADDONS",
                channels = emptyList(),
                errorMessage = CLEARED_ADDON_MESSAGE_AR,
            )
        }

        val addons = addonPreferencesRepository.getInstalledAddonsOnce()
        val addon = findCandidateAddon(addons)
            ?: return AddonAudioCatalogOutcome(
                addonInstalled = false,
                addonEnabled = false,
                channels = emptyList(),
                errorMessage = null,
            )

        if (!addon.enabled) {
            clearCache()
            return AddonAudioCatalogOutcome(
                addonInstalled = true,
                addonEnabled = false,
                addonId = addon.id,
                addonName = addon.name,
                channels = emptyList(),
                errorMessage = "إضافة ${addon.name} معطّلة حالياً. فعّلها من لوحة التحكم لاستخدام قنوات الصوت.",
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
            peekCachedForOrder(addon.url, initialControl.channelOrder)?.let { return it }
        }

        return loadMutex.withLock {
            val controlState = addonPreferencesRepository.getSonixAddonControlStateOnce().normalized()
            if (controlState.isCentrallyManaged && controlState.isCleared) {
                clearCache()
                return@withLock AddonAudioCatalogOutcome(
                    addonInstalled = false,
                    addonEnabled = false,
                    addonId = SONIX_ADDONS_ID,
                    addonName = "SONIX ADDONS",
                    channels = emptyList(),
                    errorMessage = CLEARED_ADDON_MESSAGE_AR,
                )
            }
            val latestAddons = addonPreferencesRepository.getInstalledAddonsOnce()
            val latestAddon = findCandidateAddon(latestAddons)
                ?: return@withLock AddonAudioCatalogOutcome(
                    addonInstalled = false,
                    addonEnabled = false,
                    channels = emptyList(),
                )
            if (!latestAddon.enabled) {
                clearCache()
                return@withLock AddonAudioCatalogOutcome(
                    addonInstalled = true,
                    addonEnabled = false,
                    addonId = latestAddon.id,
                    addonName = latestAddon.name,
                    channels = emptyList(),
                    errorMessage = "إضافة ${latestAddon.name} معطّلة حالياً. فعّلها من لوحة التحكم لاستخدام قنوات الصوت.",
                )
            }
            if (!forceRefresh) {
                peekCachedForOrder(latestAddon.url, controlState.channelOrder)?.let { return@withLock it }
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
                val channels = extractAudioAddonChannels(
                    addon = latestAddon,
                    catalogName = targetCatalog.name.ifBlank { "Arabia" },
                    metas = metas,
                    channelOrder = controlState.channelOrder,
                )
                if (channels.isEmpty()) {
                    throw IllegalStateException("لم يتم العثور على قنوات beIN SPORTS أو ALWAN داخل كتالوج ${latestAddon.name}.")
                }

                val syncedAtMs = clockMs()
                val freshOutcome = AddonAudioCatalogOutcome(
                    addonInstalled = true,
                    addonEnabled = true,
                    addonId = latestAddon.id,
                    addonName = latestAddon.name,
                    channels = channels,
                    errorMessage = null,
                    fromCache = false,
                    lastSyncedAtMs = syncedAtMs,
                )
                val entry = CacheEntry(
                    manifestUrl = latestAddon.url,
                    channelOrder = controlState.channelOrder,
                    fetchedAtMs = syncedAtMs,
                    outcome = freshOutcome,
                )
                cachedEntry = entry
                persistCacheEntryEncrypted(entry)
                freshOutcome
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                SafeErrorHandler.logDiagnostic(TAG, "addon_audio_catalog", e)
                val stale = ensureEntryLoadedFromDiskIfMissing(latestAddon.url, controlState.channelOrder)
                    ?.takeIf { it.manifestUrl.equals(latestAddon.url, ignoreCase = true) }
                val message = SafeErrorHandler.toSafeMessage(
                    e,
                    "تعذّر جلب كتالوج الصوتيات من إضافة ${latestAddon.name}",
                )
                if (stale != null && stale.outcome.channels.isNotEmpty()) {
                    val reorderedChannels = AudioSourceClassifier.applyAddonChannelOrder(
                        stale.outcome.channels,
                        controlState.channelOrder,
                    )
                    stale.outcome.copy(
                        channels = reorderedChannels,
                        fromCache = true,
                        errorMessage = message,
                        lastSyncedAtMs = stale.fetchedAtMs.takeIf { it > 0L },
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

    override suspend fun resolveStreamForChannel(
        channel: ExternalAudioChannel,
        forceRefresh: Boolean,
    ): Result<ExternalAudioChannel> {
        val controlState = addonPreferencesRepository.getSonixAddonControlStateOnce().normalized()
        if (controlState.isCentrallyManaged && controlState.isCleared) {
            return Result.failure(IllegalStateException(CLEARED_ADDON_MESSAGE_AR))
        }
        val addons = addonPreferencesRepository.getInstalledAddonsOnce()
        val addon = findAddonForChannel(addons, channel.addonId)
            ?: return Result.failure(
                IllegalStateException("إضافة Audio Addons غير مثبتة حالياً."),
            )
        if (addon.url.isBlank()) {
            return Result.failure(IllegalStateException(CLEARED_ADDON_MESSAGE_AR))
        }
        if (!addon.enabled) {
            return Result.failure(
                IllegalStateException("إضافة ${addon.name} معطّلة حالياً."),
            )
        }
        val itemId = channel.addonItemId?.trim().takeIf { !it.isNullOrEmpty() }
            ?: return Result.failure(IllegalStateException("معرّف القناة داخل الإضافة غير متاح."))

        val cacheKey = "${addon.id}:${addon.baseUrl()}:$itemId"
        if (!forceRefresh) {
            val cached = streamCache[cacheKey]
            val validCachedCandidates = if (cached != null &&
                cached.policyVersion == AddonAudioSourcePolicy.POLICY_VERSION &&
                (clockMs() - cached.fetchedAtMs) <= STREAM_CACHE_TTL_MS
            ) {
                AddonAudioSourcePolicy.filterAllowedCandidates(cached.candidates)
            } else {
                emptyList()
            }
            if (validCachedCandidates.isNotEmpty()) {
                val primary = validCachedCandidates.first()
                return Result.success(
                    channel.copy(
                        streamUrl = primary.url,
                        containerExtension = primary.containerExtension,
                        httpHeaders = primary.httpHeaders,
                        fallbackCandidates = validCachedCandidates.drop(1),
                        activeSourceLabel = primary.sourceLabel,
                    ),
                )
            } else if (cached != null && cached.policyVersion != AddonAudioSourcePolicy.POLICY_VERSION) {
                streamCache.remove(cacheKey)
            }
        } else {
            streamCache.remove(cacheKey)
            backgroundProbeJobs.remove(cacheKey)?.cancel()
        }

        return try {
            val startedMs = clockMs()
            val rawStreams = stremioAddonClient.fetchAddonStreams(
                addon = addon,
                type = "tv",
                itemId = itemId,
            )
            if (rawStreams.isEmpty()) {
                return Result.failure(IllegalStateException("لا توجد مسارات بث متاحة لقناة ${channel.name} في الإضافة."))
            }

            val allowedStreams = AddonAudioSourcePolicy.filterAllowedStreamItems(rawStreams)
            if (allowedStreams.isEmpty()) {
                return Result.failure(IllegalStateException(AddonAudioSourcePolicy.NO_ALLOWED_SOURCES_ERROR_AR))
            }

            // Immediately build statically ranked candidates (0ms probe delay) from CLEAN/NO_FREEZE only.
            val initialEval = NoOpAddonStreamProbe.evaluateAndOrder(allowedStreams)
            val initialCandidates = buildCandidatesFromProbeResults(initialEval.orderedResults)
            if (initialCandidates.isEmpty()) {
                return Result.failure(IllegalStateException(AddonAudioSourcePolicy.NO_ALLOWED_SOURCES_ERROR_AR))
            }

            streamCache[cacheKey] = StreamCacheEntry(
                fetchedAtMs = startedMs,
                candidates = initialCandidates,
                policyVersion = AddonAudioSourcePolicy.POLICY_VERSION,
            )

            // Run probe asynchronously in background solely to refine candidate ordering and codec hints
            // without ever blocking or rejecting Media3 playback startup.
            scheduleBackgroundProbe(
                cacheKey = cacheKey,
                fetchedAtMs = startedMs,
                channel = channel,
                rawStreams = allowedStreams,
            )

            val primary = initialCandidates.first()
            Result.success(
                channel.copy(
                    streamUrl = primary.url,
                    containerExtension = primary.containerExtension,
                    httpHeaders = primary.httpHeaders,
                    fallbackCandidates = initialCandidates.drop(1),
                    activeSourceLabel = primary.sourceLabel,
                ),
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: AddonHttpStatusException) {
            Result.failure(e)
        } catch (e: SocketTimeoutException) {
            Result.failure(IllegalStateException("انتهت مهلة الاتصال بخادم الإضافة أثناء جلب روابط الصوت.", e))
        } catch (e: Exception) {
            SafeErrorHandler.logDiagnostic(TAG, "addon_audio_resolve", e)
            Result.failure(
                SafeErrorHandler.toSafeException(
                    e,
                    "تعذّر جلب رابط الصوت لقناة ${channel.name} من الإضافة",
                ),
            )
        }
    }

    private fun scheduleBackgroundProbe(
        cacheKey: String,
        fetchedAtMs: Long,
        channel: ExternalAudioChannel,
        rawStreams: List<StremioStreamItem>,
    ) {
        if (addonStreamProbe === NoOpAddonStreamProbe) return
        val allowedStreams = AddonAudioSourcePolicy.filterAllowedStreamItems(rawStreams)
        if (allowedStreams.isEmpty()) return
        backgroundProbeJobs.remove(cacheKey)?.cancel()
        val job = probeScope.launch {
            val probeStartMs = clockMs()
            val evaluation = runCatching { addonStreamProbe.evaluateAndOrder(allowedStreams) }
                .getOrNull()
                ?: return@launch
            // Keep ALL ordered CLEAN/NO_FREEZE results without introducing blocked sources.
            val refinedCandidates = buildCandidatesFromProbeResults(evaluation.orderedResults)
            if (refinedCandidates.isEmpty()) return@launch

            if (BuildConfig.DEBUG) {
                Log.i(
                    TAG,
                    "stream_bg_probe channelId=${channel.id}, elapsedMs=${(clockMs() - probeStartMs).coerceAtLeast(0L)}, " +
                        "summary=[${evaluation.diagnosticSummary}]",
                )
            }

            val current = streamCache[cacheKey]
            if (current != null && current.fetchedAtMs == fetchedAtMs) {
                streamCache[cacheKey] = current.copy(
                    candidates = refinedCandidates,
                    policyVersion = AddonAudioSourcePolicy.POLICY_VERSION,
                )
                val primary = refinedCandidates.first()
                _refinedStreamEvents.tryEmit(
                    channel.copy(
                        streamUrl = primary.url,
                        containerExtension = primary.containerExtension,
                        httpHeaders = primary.httpHeaders,
                        fallbackCandidates = refinedCandidates.drop(1),
                        activeSourceLabel = primary.sourceLabel,
                    ),
                )
            }
        }
        backgroundProbeJobs[cacheKey] = job
        job.invokeOnCompletion {
            backgroundProbeJobs.remove(cacheKey, job)
        }
    }

    private fun buildCandidatesFromProbeResults(
        results: List<AddonStreamProbeResult>,
    ): List<ExternalAudioStreamCandidate> {
        val candidates = mutableListOf<ExternalAudioStreamCandidate>()
        val seenKeys = HashSet<String>()
        for (result in results) {
            if (!AddonAudioSourcePolicy.isAllowedProbeResult(result)) continue
            val item = result.item
            val cleanUrl = item.url.trim()
            if (cleanUrl.isEmpty()) continue
            val cleanHeaders = AudioHttpHeaderPolicy.normalizeHeaders(item.headers)
            val dedupKey = "$cleanUrl|${cleanHeaders.entries.sortedBy { it.key.lowercase() }.joinToString("&") { "${it.key.lowercase()}=${it.value}" }}"
            if (!seenKeys.add(dedupKey)) continue
            val ext = inferStreamExtension(cleanUrl, result.detectedExtension)
            val candidate = ExternalAudioStreamCandidate(
                url = cleanUrl,
                httpHeaders = cleanHeaders,
                containerExtension = ext,
                sourceLabel = result.kind.label,
            )
            if (AddonAudioSourcePolicy.isAllowedCandidate(candidate)) {
                candidates += candidate
            }
        }
        return candidates
    }

    @VisibleForTesting
    internal suspend fun awaitPendingProbesForTesting() {
        val snapshot = backgroundProbeJobs.values.toList()
        snapshot.forEach { it.join() }
    }

    override fun clearCache() {
        cachedEntry = null
        streamCache.clear()
        val jobs = backgroundProbeJobs.values.toList()
        backgroundProbeJobs.clear()
        jobs.forEach { it.cancel() }
        cacheFile?.let { file ->
            synchronized(diskLock) {
                runCatching {
                    if (file.exists()) file.delete()
                    File(file.parentFile, "${file.name}.tmp").takeIf { it.exists() }?.delete()
                }
            }
        }
    }

    private fun findAddonForChannel(addons: List<StremioAddon>, targetAddonId: String?): StremioAddon? {
        if (!targetAddonId.isNullOrBlank()) {
            addons.firstOrNull { it.id == targetAddonId && it.url.isNotBlank() }?.let { return it }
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
    ): List<ExternalAudioChannel> = extractAudioAddonChannels(
        addon = addon,
        catalogName = catalogName,
        metas = metas,
        channelOrder = emptyList(),
    )

    internal fun extractAudioAddonChannels(
        addon: StremioAddon,
        catalogName: String,
        metas: List<StremioCatalogMeta>,
        channelOrder: List<String> = emptyList(),
    ): List<ExternalAudioChannel> {
        val filtered = mutableListOf<ExternalAudioChannel>()
        val seenIds = HashSet<String>()
        var seq = 0
        for (meta in metas) {
            val brand = AudioSourceClassifier.classifyAddonAudioBrand(meta.name, meta.genres) ?: continue
            if (!seenIds.add(meta.id)) continue
            seq++
            val qRank = AudioSourceClassifier.qualityRank(meta.name, meta.genres.joinToString(" "))
            filtered += ExternalAudioChannel(
                id = "addon:${addon.id}:${meta.id}",
                name = meta.name,
                number = seq.toString(),
                streamUrl = "",
                brand = brand,
                categoryName = "Audio Addons • $catalogName",
                containerExtension = "m3u8",
                qualityRank = qRank,
                qualityLabel = AudioSourceClassifier.qualityLabel(qRank),
                sourceType = ExternalAudioSourceType.ADDON,
                addonId = addon.id,
                addonItemId = meta.id,
            )
        }
        return AudioSourceClassifier.applyAddonChannelOrder(filtered, channelOrder)
    }

    private fun inferStreamExtension(url: String, probeDetectedExt: String? = null): String {
        val path = runCatching { URI(url).path.orEmpty() }.getOrDefault("")
        return when {
            path.endsWith(".m3u8", ignoreCase = true) -> "m3u8"
            path.endsWith(".ts", ignoreCase = true) -> "ts"
            path.endsWith(".mp3", ignoreCase = true) -> "mp3"
            path.endsWith(".aac", ignoreCase = true) -> "aac"
            !probeDetectedExt.isNullOrBlank() -> probeDetectedExt
            else -> ""
        }
    }

    companion object {
        private const val TAG = "AddonAudioCatalogRepo"
        private const val ADDON_CACHE_FILE_NAME = "liquidtv_addon_audio_catalog_v1.enc"
        const val SONIX_ADDONS_ID = "org.stremio.vavoo.clean"
        const val CLEARED_ADDON_MESSAGE_AR = "تم إفراغ وتعطيل إضافة SONIX ADDONS من لوحة التحكم."
        private const val CACHE_TTL_MS = 5 * 60 * 1000L
        private const val STREAM_CACHE_TTL_MS = 25_000L
    }
}
