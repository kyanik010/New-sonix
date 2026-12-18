package com.liquidtv.app.data.repository

import android.content.Context
import android.util.Log
import androidx.room.withTransaction
import com.liquidtv.app.data.epg.XmltvParser
import com.liquidtv.app.data.local.LiquidTVDatabase
import com.liquidtv.app.data.local.dao.*
import com.liquidtv.app.data.local.entity.*
import com.liquidtv.app.data.remote.XtreamApiService
import com.liquidtv.app.data.remote.XtreamAuthResponse
import com.liquidtv.app.data.remote.XtreamCategoryDto
import com.liquidtv.app.data.security.CredentialCrypto
import com.liquidtv.app.data.security.SafeErrorHandler
import com.liquidtv.app.domain.model.*
import com.liquidtv.app.domain.repository.SonixControlRepository
import com.liquidtv.app.domain.repository.SubscriptionRepository
import com.liquidtv.app.domain.repository.UserPreferencesRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SubscriptionRepositoryImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val database: LiquidTVDatabase,
    private val subscriptionDao: SubscriptionDao,
    private val channelDao: ChannelDao,
    private val seriesDao: SeriesDao,
    private val categoryDao: CategoryDao,
    private val epgDao: EpgDao,
    private val xtreamApi: XtreamApiService,
    private val okHttpClient: OkHttpClient,
    private val xmltvParser: XmltvParser,
    private val crypto: CredentialCrypto,
    private val prefs: UserPreferencesRepository,
    private val sonixControlRepository: SonixControlRepository? = null,
) : SubscriptionRepository {

    private val syncJob = SupervisorJob()
    private val syncScope = CoroutineScope(syncJob + Dispatchers.IO)

    private val registryMutex = Mutex()
    private val taskControlLocks = ConcurrentHashMap<String, Mutex>()
    private val subscriptionLocks = ConcurrentHashMap<String, Mutex>()
    private val activeSyncTasks = mutableMapOf<String, SyncTaskEntry>()
    private val pendingFailedSections = ConcurrentHashMap<String, Set<SyncSection>>()
    private val deletedSubscriptionIds = ConcurrentHashMap.newKeySet<String>()

    private val _syncStates = MutableStateFlow<Map<String, PlaylistInfo>>(emptyMap())
    private val _onboardingSubId = MutableStateFlow<String?>(null)

    override val allSubscriptions: Flow<List<Subscription>> =
        subscriptionDao.getAllSubscriptions().map { list -> list.map { it.toDomain() } }

    override val activeSubscription: Flow<Subscription?> =
        subscriptionDao.getActiveSubscription().map { it?.toDomain() }

    override val syncInfo: Flow<PlaylistInfo> = combine(
        activeSubscription,
        _syncStates,
        _onboardingSubId,
    ) { activeSub, statesMap, onboardingId ->
        val targetId = activeSub?.id ?: onboardingId
        if (targetId == null) {
            PlaylistInfo()
        } else {
            statesMap[targetId] ?: activeSub?.let { sub ->
                PlaylistInfo(
                    subscriptionId = sub.id,
                    url = sub.serverUrl,
                    name = sub.name,
                    lastRefreshed = sub.lastSyncedAt,
                    error = sub.lastError?.let {
                        SafeErrorHandler.sanitizeUserMessage(it, SafeErrorHandler.MSG_CONNECTION_FAILED)
                    },
                    failedSections = pendingFailedSections[sub.id].orEmpty(),
                    stage = when {
                        sub.lastError != null -> SyncStage.FAILED
                        sub.lastSyncedAt != null -> SyncStage.COMPLETED
                        else -> SyncStage.IDLE
                    },
                )
            } ?: PlaylistInfo(subscriptionId = targetId)
        }
    }.distinctUntilChanged()

    override suspend fun getActiveSubscriptionOnce(): Subscription? =
        subscriptionDao.getActiveSubscriptionOnce()?.toDomain()

    override suspend fun getSubscriptionById(id: String): Subscription? =
        subscriptionDao.getSubscriptionById(id)?.toDomain()

    override suspend fun hasAnySubscription(): Boolean =
        subscriptionDao.getAllSubscriptionsOnce().isNotEmpty()

    @androidx.annotation.VisibleForTesting
    internal fun shutdownForTesting() {
        syncJob.cancel()
    }

    override suspend fun addOrUpdateXtreamSubscription(
        existingId: String?,
        displayName: String,
        serverUrl: String,
        username: String,
        password: String,
        origin: SubscriptionOrigin,
        panelServerId: String?,
        panelServerName: String?,
        activate: Boolean,
    ): Result<Subscription> {
        currentCoroutineContext().ensureActive()
        val cleanUser = username.trim()
        val cleanPass = password.trim()
        if (cleanUser.isEmpty()) {
            return Result.failure(IllegalArgumentException("اسم المستخدم مطلوب"))
        }
        if (cleanPass.isEmpty()) {
            return Result.failure(IllegalArgumentException("كلمة المرور مطلوبة"))
        }

        val normalizedUrl = try {
            xtreamApi.normalizeServerUrl(serverUrl)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Result.failure(SafeErrorHandler.toSafeException(e, SafeErrorHandler.MSG_INVALID_INPUT_URL))
        }

        val subId = existingId ?: UUID.randomUUID().toString()
        deletedSubscriptionIds.remove(subId)

        val finalName = displayName.trim().ifBlank {
            when (origin) {
                SubscriptionOrigin.PANEL_SERVER -> panelServerName?.takeIf { it.isNotBlank() } ?: "سيرفر مخصص"
                SubscriptionOrigin.NORMAL_URL -> normalizedUrl.toHttpUrlOrNull()?.host ?: "قائمة البث"
            }
        }

        val fingerprint = SyncRequestKey.AddOrUpdate(
            subId = subId,
            displayName = finalName,
            serverUrl = normalizedUrl,
            username = cleanUser,
            passwordHash = cleanPass.hashCode(),
            origin = origin,
            panelServerId = panelServerId,
            panelServerName = panelServerName,
            activate = activate,
        )

        val task = obtainOrStartSyncTask(
            subId = subId,
            fingerprint = fingerprint,
            setOnboarding = activate,
        ) { taskId ->
            executeAddOrUpdateInternal(
                taskId = taskId,
                subId = subId,
                existingId = existingId,
                displayName = finalName,
                normalizedUrl = normalizedUrl,
                username = cleanUser,
                password = cleanPass,
                origin = origin,
                panelServerId = panelServerId,
                panelServerName = panelServerName,
                activate = activate,
            )
        }

        return task.deferred.await()
    }

    override suspend fun activateSubscription(subscriptionId: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val sub = subscriptionDao.getSubscriptionById(subscriptionId)
                ?: return@withContext Result.failure(IllegalArgumentException("قائمة التشغيل غير موجودة"))
            if (sub.origin == SubscriptionOrigin.PANEL_SERVER.name) {
                val panelState = sonixControlRepository?.state?.value
                if (panelState != null && (panelState.isBlockedOrRevoked || panelState.isPanelExpired)) {
                    val reason = if (panelState.isBlockedOrRevoked) {
                        "تم إيقاف هذا الجهاز حالياً"
                    } else {
                        "انتهت صلاحية اشتراك هذا الجهاز"
                    }
                    return@withContext Result.failure(IllegalStateException(reason))
                }
            }
            subscriptionDao.setActiveSubscription(subscriptionId)
            val liveCount = channelDao.countChannelsByType(subscriptionId, MediaType.LIVE.name)
            val movieCount = channelDao.countChannelsByType(subscriptionId, MediaType.MOVIE.name)
            val seriesCount = seriesDao.countSeries(subscriptionId)
            val failed = pendingFailedSections[subscriptionId].orEmpty()

            val isActivelySyncing = registryMutex.withLock {
                activeSyncTasks[subscriptionId]?.job?.isActive == true
            }
            if (!isActivelySyncing) {
                _syncStates.update { map ->
                    map + (
                        subscriptionId to PlaylistInfo(
                            subscriptionId = subscriptionId,
                            url = sub.serverUrl,
                            name = sub.name,
                            totalChannels = liveCount,
                            totalMovies = movieCount,
                            totalSeries = seriesCount,
                            lastRefreshed = sub.lastSyncedAt,
                            isLoading = false,
                            error = sub.lastError?.let {
                                SafeErrorHandler.sanitizeUserMessage(it, SafeErrorHandler.MSG_CONNECTION_FAILED)
                            },
                            failedSections = failed,
                            stage = when {
                                failed.isNotEmpty() || sub.lastError != null -> SyncStage.FAILED
                                sub.lastSyncedAt != null -> SyncStage.COMPLETED
                                else -> SyncStage.IDLE
                            },
                        )
                    )
                }
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SafeErrorHandler.logDiagnostic("SubscriptionRepo", "activate_subscription", e)
            Result.failure(SafeErrorHandler.toSafeException(e, "تعذّر تفعيل قائمة التشغيل"))
        }
    }

    override suspend fun syncSubscription(subscriptionId: String): Result<Unit> {
        currentCoroutineContext().ensureActive()
        deletedSubscriptionIds.remove(subscriptionId)
        val existingSub = subscriptionDao.getSubscriptionById(subscriptionId)
            ?: return Result.failure(IllegalArgumentException("قائمة التشغيل غير موجودة"))

        val task = obtainOrStartSyncTask(
            subId = subscriptionId,
            fingerprint = SyncRequestKey.SyncExisting(subscriptionId),
            setOnboarding = existingSub.isActive,
        ) { taskId ->
            executeSyncSubscriptionInternal(
                taskId = taskId,
                subscriptionId = subscriptionId,
            )
        }

        return task.deferred.await().map { Unit }
    }

    override suspend fun syncActiveSubscription(): Result<Unit> {
        val active = subscriptionDao.getActiveSubscriptionOnce()
            ?: return Result.failure(IllegalStateException("لا توجد قائمة تشغيل مفعّلة"))
        return syncSubscription(active.id)
    }

    override suspend fun syncActiveEpg(): Result<Unit> = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        val sub = subscriptionDao.getActiveSubscriptionOnce()
            ?: return@withContext Result.failure(IllegalStateException("لا يوجد اشتراك مفعّل"))
        val xmltvUrl = sub.xmltvUrl?.takeIf { it.isNotBlank() }
            ?: return@withContext Result.success(Unit)

        try {
            val timeoutSec = prefs.userPreferences.first().connectionTimeout.coerceAtLeast(20).toLong()
            val channels = channelDao.getAllChannelsOnce(sub.id)
            val tvgIds = channels.mapNotNull { it.tvgId?.takeIf { id -> id.isNotBlank() } }.toSet()

            val client = okHttpClient.newBuilder()
                .connectTimeout(timeoutSec, TimeUnit.SECONDS)
                .readTimeout((timeoutSec * 3).coerceAtLeast(45L), TimeUnit.SECONDS)
                .build()
            val req = Request.Builder().url(xmltvUrl).get().build()

            xtreamApi.awaitCall(client.newCall(req)).use { resp ->
                currentCoroutineContext().ensureActive()
                if (!resp.isSuccessful) {
                    SafeErrorHandler.logDiagnostic("SubscriptionRepo", "sync_epg_http", null, httpCodeOverride = resp.code)
                    return@withContext Result.failure(
                        SafeErrorHandler.toSafeException(
                            com.liquidtv.app.data.remote.XtreamHttpException(resp.code),
                            "تعذّر تحميل دليل البرامج من السيرفر",
                        ),
                    )
                }
                val body = resp.body ?: return@withContext Result.failure(
                    IllegalStateException("استجابة دليل البرامج غير مكتملة"),
                )
                val programs = body.byteStream().use { stream ->
                    xmltvParser.parse(
                        inputStream = stream,
                        subscriptionId = sub.id,
                        channelTvgIdsFilter = tvgIds.takeIf { it.isNotEmpty() },
                    )
                }
                currentCoroutineContext().ensureActive()
                epgDao.replaceEpgForSubscriptionAtomically(sub.id, programs)
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SafeErrorHandler.logDiagnostic("SubscriptionRepo", "sync_epg", e)
            Result.failure(SafeErrorHandler.toSafeException(e, "تعذّر تحديث دليل البرامج حالياً"))
        }
    }

    override suspend fun deleteSubscription(subscriptionId: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            deletedSubscriptionIds.add(subscriptionId)
            taskControlLocks.getOrPut(subscriptionId) { Mutex() }.withLock {
                val runningTask = registryMutex.withLock { activeSyncTasks[subscriptionId] }
                runningTask?.job?.cancelAndJoin()
            }

            subscriptionLocks.getOrPut(subscriptionId) { Mutex() }.withLock {
                database.withTransaction {
                    val wasActive = subscriptionDao.getSubscriptionById(subscriptionId)?.isActive == true
                    subscriptionDao.deleteSubscriptionById(subscriptionId)
                    if (wasActive) {
                        val remaining = subscriptionDao.getAllSubscriptionsOnce().firstOrNull()
                        if (remaining != null) {
                            subscriptionDao.setActiveSubscription(remaining.id)
                        }
                    }
                }
                pendingFailedSections.remove(subscriptionId)
                _syncStates.update { it - subscriptionId }
                if (_onboardingSubId.value == subscriptionId) {
                    _onboardingSubId.value = null
                }
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SafeErrorHandler.logDiagnostic("SubscriptionRepo", "delete_subscription", e)
            Result.failure(SafeErrorHandler.toSafeException(e, "فشل حذف قائمة التشغيل"))
        }
    }

    override suspend fun getDecryptedXtreamPassword(subscriptionId: String): String? =
        subscriptionDao.getSubscriptionById(subscriptionId)?.encryptedPassword?.let {
            runCatching { crypto.decrypt(it) }.getOrNull()
        }

    private suspend fun obtainOrStartSyncTask(
        subId: String,
        fingerprint: SyncRequestKey,
        setOnboarding: Boolean,
        runner: suspend (taskId: String) -> Result<Subscription>,
    ): SyncTaskEntry {
        val controlLock = taskControlLocks.getOrPut(subId) { Mutex() }
        return controlLock.withLock {
            val existing = registryMutex.withLock { activeSyncTasks[subId] }
            if (existing != null && existing.job.isActive) {
                if (existing.fingerprint == fingerprint) {
                    return@withLock existing
                }
                existing.job.cancelAndJoin()
            }

            val taskId = createSafeSyncTaskId(subId)
            val deferred = CompletableDeferred<Result<Subscription>>()
            val job = syncScope.launch(start = CoroutineStart.LAZY) {
                if (setOnboarding && subscriptionDao.getActiveSubscriptionOnce() == null) {
                    _onboardingSubId.value = subId
                }
                val subLock = subscriptionLocks.getOrPut(subId) { Mutex() }
                try {
                    val result = subLock.withLock {
                        runner(taskId)
                    }
                    deferred.complete(result)
                } catch (ce: CancellationException) {
                    withContext(NonCancellable) {
                        markTaskCancelledState(subId, taskId)
                    }
                    deferred.cancel(ce)
                    throw ce
                } catch (t: Throwable) {
                    SafeErrorHandler.logDiagnostic("SubscriptionRepo", "sync_task_unhandled", t)
                    val safeEx = SafeErrorHandler.toSafeException(t, SafeErrorHandler.MSG_CONNECTION_FAILED)
                    val safeMsg = safeEx.safeMessage
                    withContext(NonCancellable) {
                        publishState(
                            subId = subId,
                            info = (_syncStates.value[subId] ?: PlaylistInfo(subscriptionId = subId)).copy(
                                isLoading = false,
                                statusMessage = null,
                                error = safeMsg,
                                stage = SyncStage.FAILED,
                                syncTaskId = taskId,
                                failedSections = pendingFailedSections[subId].orEmpty(),
                            ),
                        )
                    }
                    deferred.complete(Result.failure(safeEx))
                } finally {
                    withContext(NonCancellable) {
                        registryMutex.withLock {
                            if (activeSyncTasks[subId]?.taskId == taskId) {
                                activeSyncTasks.remove(subId)
                            }
                        }
                        if (_onboardingSubId.value == subId) {
                            _onboardingSubId.value = null
                        }
                    }
                }
            }

            val entry = SyncTaskEntry(
                taskId = taskId,
                deferred = deferred,
                job = job,
                fingerprint = fingerprint,
            )
            registryMutex.withLock {
                activeSyncTasks[subId] = entry
            }
            job.start()
            entry
        }
    }

    private suspend fun executeAddOrUpdateInternal(
        taskId: String,
        subId: String,
        existingId: String?,
        displayName: String,
        normalizedUrl: String,
        username: String,
        password: String,
        origin: SubscriptionOrigin,
        panelServerId: String?,
        panelServerName: String?,
        activate: Boolean,
    ): Result<Subscription> {
        currentCoroutineContext().ensureActive()
        ensureNotDeleted(subId)

        val timeoutSec = prefs.userPreferences.first().connectionTimeout
        val existing = existingId?.let { subscriptionDao.getSubscriptionById(it) }

        publishState(
            subId = subId,
            info = PlaylistInfo(
                subscriptionId = subId,
                url = normalizedUrl,
                name = displayName,
                isLoading = true,
                loadingProgress = 0.08f,
                statusMessage = "جارٍ الاتصال بالسيرفر...",
                stage = SyncStage.AUTHENTICATING,
                syncTaskId = taskId,
                failedSections = pendingFailedSections[subId].orEmpty(),
            ),
        )

        val authResponse = try {
            xtreamApi.authenticate(
                serverUrl = normalizedUrl,
                username = username,
                password = password,
                timeoutSeconds = timeoutSec,
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            SafeErrorHandler.logDiagnostic("SubscriptionRepo", "xtream_login_auth", e)
            val safeEx = SafeErrorHandler.toSafeException(e, SafeErrorHandler.MSG_CONNECTION_FAILED)
            val safeMsg = safeEx.safeMessage
            if (existing != null) {
                subscriptionDao.updateSyncStatus(subId, resolveFailureStatus(safeMsg), safeMsg, existing.lastSyncedAt)
            }
            publishState(
                subId = subId,
                info = PlaylistInfo(
                    subscriptionId = subId,
                    url = normalizedUrl,
                    name = displayName,
                    lastRefreshed = existing?.lastSyncedAt,
                    isLoading = false,
                    statusMessage = null,
                    error = safeMsg,
                    stage = SyncStage.FAILED,
                    syncTaskId = taskId,
                    failedSections = pendingFailedSections[subId].orEmpty(),
                ),
            )
            return Result.failure(safeEx)
        }

        currentCoroutineContext().ensureActive()
        ensureNotDeleted(subId)

        val xmltvUrl = xtreamApi.buildXmltvUrl(normalizedUrl, username, password)
        val userInfo = authResponse.userInfo
        val shouldBeActive = activate || existing?.isActive == true || !hasAnySubscription()

        val candidateEntity = SubscriptionEntity(
            id = subId,
            name = displayName,
            type = SubscriptionType.XTREAM.name,
            origin = origin.name,
            serverUrl = normalizedUrl,
            panelServerId = if (origin == SubscriptionOrigin.PANEL_SERVER) panelServerId else null,
            panelServerName = if (origin == SubscriptionOrigin.PANEL_SERVER) panelServerName else null,
            username = username,
            encryptedPassword = crypto.encrypt(password),
            xmltvUrl = xmltvUrl,
            isActive = shouldBeActive,
            connectionStatus = SubscriptionStatus.CONNECTED.name,
            lastError = null,
            accountStatus = userInfo?.status,
            expDateEpochSec = userInfo?.expDateEpochSec,
            maxConnections = userInfo?.maxConnections,
            activeConnections = userInfo?.activeConnections,
            isTrial = userInfo?.isTrial,
            lastSyncedAt = existing?.lastSyncedAt,
            createdAt = existing?.createdAt ?: System.currentTimeMillis(),
        )

        return syncSectionsAndPersist(
            taskId = taskId,
            subscription = candidateEntity,
            isExistingInDb = existing != null,
            password = password,
            authResponse = authResponse,
            timeoutSec = timeoutSec,
            sectionsToSync = ALL_SECTIONS,
        )
    }

    private suspend fun executeSyncSubscriptionInternal(
        taskId: String,
        subscriptionId: String,
    ): Result<Subscription> {
        currentCoroutineContext().ensureActive()
        ensureNotDeleted(subscriptionId)

        val sub = subscriptionDao.getSubscriptionById(subscriptionId)
            ?: return Result.failure(IllegalArgumentException("قائمة التشغيل غير موجودة"))
        val timeoutSec = prefs.userPreferences.first().connectionTimeout

        val existingLiveCount = channelDao.countChannelsByType(sub.id, MediaType.LIVE.name)
        val existingMovieCount = channelDao.countChannelsByType(sub.id, MediaType.MOVIE.name)
        val existingSeriesCount = seriesDao.countSeries(sub.id)
        val existingFailed = pendingFailedSections[sub.id].orEmpty()

        publishState(
            subId = sub.id,
            info = PlaylistInfo(
                subscriptionId = sub.id,
                url = sub.serverUrl,
                name = sub.name,
                totalChannels = existingLiveCount,
                totalMovies = existingMovieCount,
                totalSeries = existingSeriesCount,
                lastRefreshed = sub.lastSyncedAt,
                isLoading = true,
                loadingProgress = 0.06f,
                statusMessage = "جارٍ الاتصال بـ ${sub.name}...",
                stage = SyncStage.AUTHENTICATING,
                syncTaskId = taskId,
                failedSections = existingFailed,
            ),
        )

        val updatedSub: SubscriptionEntity
        val pass: String
        val auth: XtreamAuthResponse
        try {
            val sonixSnapshot = sonixControlRepository?.state?.value
            if (sonixSnapshot?.isBlockedOrRevoked == true) {
                throw IllegalStateException("تم إيقاف هذا الجهاز حالياً")
            }
            if (sonixSnapshot?.isPanelExpired == true) {
                throw IllegalStateException("انتهت صلاحية اشتراك هذا الجهاز")
            }

            var activeServerUrl = sub.serverUrl
            var activePanelName = sub.panelServerName

            if (sub.origin == SubscriptionOrigin.PANEL_SERVER.name &&
                !sub.panelServerId.isNullOrBlank() &&
                sonixControlRepository != null
            ) {
                val resolved = sonixControlRepository.resolveAssignedServer(sub.panelServerId)
                    .getOrElse { err -> throw err }
                activeServerUrl = xtreamApi.normalizeServerUrl(resolved.serverUrl)
                activePanelName = resolved.name
            }

            currentCoroutineContext().ensureActive()
            ensureNotDeleted(sub.id)

            val user = sub.username ?: throw IllegalStateException("اسم المستخدم غير موجود")
            pass = sub.encryptedPassword?.let { crypto.decrypt(it) }
                ?: throw IllegalStateException("كلمة المرور غير موجودة")

            auth = xtreamApi.authenticate(activeServerUrl, user, pass, timeoutSec)
            updatedSub = sub.copy(
                serverUrl = activeServerUrl,
                panelServerName = activePanelName,
                xmltvUrl = xtreamApi.buildXmltvUrl(activeServerUrl, user, pass),
                connectionStatus = SubscriptionStatus.CONNECTED.name,
                lastError = null,
                accountStatus = auth.userInfo?.status,
                expDateEpochSec = auth.userInfo?.expDateEpochSec,
                maxConnections = auth.userInfo?.maxConnections,
                activeConnections = auth.userInfo?.activeConnections,
                isTrial = auth.userInfo?.isTrial,
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            SafeErrorHandler.logDiagnostic("SubscriptionRepo", "xtream_sync_auth", e)
            val safeEx = SafeErrorHandler.toSafeException(e, SafeErrorHandler.MSG_CONNECTION_FAILED)
            val safeMsg = safeEx.safeMessage
            subscriptionDao.updateSyncStatus(sub.id, resolveFailureStatus(safeMsg), safeMsg, sub.lastSyncedAt)
            publishState(
                subId = sub.id,
                info = PlaylistInfo(
                    subscriptionId = sub.id,
                    url = sub.serverUrl,
                    name = sub.name,
                    totalChannels = existingLiveCount,
                    totalMovies = existingMovieCount,
                    totalSeries = existingSeriesCount,
                    lastRefreshed = sub.lastSyncedAt,
                    isLoading = false,
                    statusMessage = null,
                    error = safeMsg,
                    stage = SyncStage.FAILED,
                    syncTaskId = taskId,
                    failedSections = existingFailed,
                ),
            )
            return Result.failure(safeEx)
        }

        val sectionsToSync = existingFailed.takeIf { it.isNotEmpty() } ?: ALL_SECTIONS
        return syncSectionsAndPersist(
            taskId = taskId,
            subscription = updatedSub,
            isExistingInDb = true,
            password = pass,
            authResponse = auth,
            timeoutSec = timeoutSec,
            sectionsToSync = sectionsToSync,
        )
    }

    private suspend fun syncSectionsAndPersist(
        taskId: String,
        subscription: SubscriptionEntity,
        isExistingInDb: Boolean,
        password: String,
        authResponse: XtreamAuthResponse,
        timeoutSec: Int,
        sectionsToSync: Set<SyncSection>,
    ): Result<Subscription> {
        val subId = subscription.id
        val username = subscription.username ?: ""
        val serverUrl = subscription.serverUrl
        val allowedFormats = authResponse.userInfo?.allowedOutputFormats.orEmpty()

        val preservedChannels = if (isExistingInDb) {
            channelDao.getPreservedUserState(subId).associateBy { it.id }
        } else {
            emptyMap()
        }
        val preservedSeries = if (isExistingInDb) {
            seriesDao.getPreservedSeriesState(subId).associateBy { it.id }
        } else {
            emptyMap()
        }
        val existingCategories = if (isExistingInDb) {
            categoryDao.getAllCategoriesOnce(subId)
        } else {
            emptyList()
        }
        val existingLockedCategories = existingCategories
            .filter { it.isLocked }
            .map { it.name.trim().lowercase() }
            .toSet()

        val existingLiveCatMap = existingCategories
            .filter { it.contentType == MediaType.LIVE.name && !it.externalCategoryId.isNullOrBlank() }
            .associate { it.externalCategoryId!! to it.name }
        val existingVodCatMap = existingCategories
            .filter { it.contentType == MediaType.MOVIE.name && !it.externalCategoryId.isNullOrBlank() }
            .associate { it.externalCategoryId!! to it.name }
        val existingSeriesCatMap = existingCategories
            .filter { it.contentType == MediaType.SERIES_EPISODE.name && !it.externalCategoryId.isNullOrBlank() }
            .associate { it.externalCategoryId!! to it.name }

        var liveOutcome: SectionOutcome<ChannelEntity>? = null
        var movieOutcome: SectionOutcome<ChannelEntity>? = null
        var seriesOutcome: SectionOutcome<SeriesEntity>? = null

        if (SyncSection.LIVE in sectionsToSync) {
            currentCoroutineContext().ensureActive()
            ensureNotDeleted(subId)
            publishState(
                subId = subId,
                info = (_syncStates.value[subId] ?: PlaylistInfo(subscriptionId = subId, name = subscription.name)).copy(
                    isLoading = true,
                    loadingProgress = 0.28f,
                    statusMessage = "جارٍ تحميل القنوات المباشرة...",
                    error = null,
                    stage = SyncStage.SYNCING_LIVE,
                    syncTaskId = taskId,
                ),
            )
            liveOutcome = fetchLiveSection(
                subId = subId,
                serverUrl = serverUrl,
                username = username,
                password = password,
                timeoutSec = timeoutSec,
                allowedFormats = allowedFormats,
                preservedChannels = preservedChannels,
                existingLockedCategories = existingLockedCategories,
                fallbackCategoryMap = existingLiveCatMap,
            )
        }

        if (SyncSection.MOVIE in sectionsToSync) {
            currentCoroutineContext().ensureActive()
            ensureNotDeleted(subId)
            publishState(
                subId = subId,
                info = (_syncStates.value[subId] ?: PlaylistInfo(subscriptionId = subId, name = subscription.name)).copy(
                    isLoading = true,
                    loadingProgress = 0.55f,
                    statusMessage = "جارٍ تحميل مكتبة الأفلام...",
                    error = null,
                    stage = SyncStage.SYNCING_MOVIES,
                    syncTaskId = taskId,
                ),
            )
            movieOutcome = fetchMovieSection(
                subId = subId,
                serverUrl = serverUrl,
                username = username,
                password = password,
                timeoutSec = timeoutSec,
                preservedChannels = preservedChannels,
                existingLockedCategories = existingLockedCategories,
                fallbackCategoryMap = existingVodCatMap,
            )
        }

        if (SyncSection.SERIES in sectionsToSync) {
            currentCoroutineContext().ensureActive()
            ensureNotDeleted(subId)
            publishState(
                subId = subId,
                info = (_syncStates.value[subId] ?: PlaylistInfo(subscriptionId = subId, name = subscription.name)).copy(
                    isLoading = true,
                    loadingProgress = 0.78f,
                    statusMessage = "جارٍ تحميل المسلسلات...",
                    error = null,
                    stage = SyncStage.SYNCING_SERIES,
                    syncTaskId = taskId,
                ),
            )
            seriesOutcome = fetchSeriesSection(
                subId = subId,
                serverUrl = serverUrl,
                username = username,
                password = password,
                timeoutSec = timeoutSec,
                preservedSeries = preservedSeries,
                existingLockedCategories = existingLockedCategories,
                fallbackCategoryMap = existingSeriesCatMap,
            )
        }

        currentCoroutineContext().ensureActive()
        ensureNotDeleted(subId)

        val streamSucceededSections = mutableSetOf<SyncSection>()
        val fullySucceededSections = mutableSetOf<SyncSection>()
        val failedInThisRun = mutableSetOf<SyncSection>()
        val sectionErrors = mutableMapOf<SyncSection, String>()
        var firstErrorException: Exception? = null

        fun inspectOutcome(section: SyncSection, outcome: SectionOutcome<*>?) {
            when (outcome) {
                is SectionOutcome.Success<*> -> {
                    streamSucceededSections += section
                    if (outcome.categoryError == null) {
                        fullySucceededSections += section
                    } else {
                        failedInThisRun += section
                        sectionErrors[section] = outcome.categoryError
                    }
                }
                is SectionOutcome.Failure -> {
                    failedInThisRun += section
                    sectionErrors[section] = outcome.message
                    if (firstErrorException == null) {
                        firstErrorException = outcome.error
                    }
                }
                null -> Unit
            }
        }

        inspectOutcome(SyncSection.LIVE, liveOutcome)
        inspectOutcome(SyncSection.MOVIE, movieOutcome)
        inspectOutcome(SyncSection.SERIES, seriesOutcome)

        val priorFailed = pendingFailedSections[subId].orEmpty()
        val remainingFailed = ((priorFailed - fullySucceededSections) + failedInThisRun).toSet()

        if (streamSucceededSections.isEmpty()) {
            val existingLive = if (isExistingInDb) channelDao.countChannelsByType(subId, MediaType.LIVE.name) else 0
            val existingMovie = if (isExistingInDb) channelDao.countChannelsByType(subId, MediaType.MOVIE.name) else 0
            val existingSeries = if (isExistingInDb) seriesDao.countSeries(subId) else 0
            val failureMsg = buildPartialErrorMessage(remainingFailed, sectionErrors)
                ?: "فشلت مزامنة الاشتراك"

            if (isExistingInDb) {
                pendingFailedSections[subId] = remainingFailed
                subscriptionDao.updateSyncStatus(subId, resolveFailureStatus(failureMsg), failureMsg, subscription.lastSyncedAt)
            }
            publishState(
                subId = subId,
                info = PlaylistInfo(
                    subscriptionId = subId,
                    url = serverUrl,
                    name = subscription.name,
                    totalChannels = existingLive,
                    totalMovies = existingMovie,
                    totalSeries = existingSeries,
                    lastRefreshed = subscription.lastSyncedAt,
                    isLoading = false,
                    loadingProgress = 0f,
                    statusMessage = null,
                    error = failureMsg,
                    stage = SyncStage.FAILED,
                    syncTaskId = taskId,
                    failedSections = remainingFailed,
                ),
            )
            val safeFailureEx = firstErrorException
                ?.let { SafeErrorHandler.toSafeException(it, failureMsg) }
                ?: SafeErrorHandler.toSafeException(IllegalStateException(failureMsg), failureMsg)
            return Result.failure(safeFailureEx)
        }

        publishState(
            subId = subId,
            info = (_syncStates.value[subId] ?: PlaylistInfo(subscriptionId = subId, name = subscription.name)).copy(
                isLoading = true,
                loadingProgress = 0.92f,
                statusMessage = "جارٍ حفظ البيانات...",
                stage = SyncStage.SAVING,
                syncTaskId = taskId,
            ),
        )

        val now = System.currentTimeMillis()
        val partialErrorMsg = if (remainingFailed.isNotEmpty()) {
            buildPartialErrorMessage(remainingFailed, sectionErrors)
        } else {
            null
        }
        val persistedSubEntity = subscription.copy(
            connectionStatus = SubscriptionStatus.CONNECTED.name,
            lastError = partialErrorMsg,
            lastSyncedAt = now,
        )

        database.withTransaction {
            ensureNotDeleted(subId)
            subscriptionDao.upsertSubscription(persistedSubEntity)
            if (persistedSubEntity.isActive) {
                subscriptionDao.setActiveSubscription(subId)
            }

            if (liveOutcome is SectionOutcome.Success) {
                channelDao.replaceChannelsAtomically(subId, MediaType.LIVE.name, liveOutcome.items)
                if (liveOutcome.categoriesSucceeded) {
                    categoryDao.replaceCategoriesAtomically(subId, MediaType.LIVE.name, liveOutcome.categories)
                }
            }
            if (movieOutcome is SectionOutcome.Success) {
                channelDao.replaceChannelsAtomically(subId, MediaType.MOVIE.name, movieOutcome.items)
                if (movieOutcome.categoriesSucceeded) {
                    categoryDao.replaceCategoriesAtomically(subId, MediaType.MOVIE.name, movieOutcome.categories)
                }
            }
            if (seriesOutcome is SectionOutcome.Success) {
                seriesDao.replaceSeriesAtomically(subId, seriesOutcome.items)
                if (seriesOutcome.categoriesSucceeded) {
                    categoryDao.replaceCategoriesAtomically(subId, MediaType.SERIES_EPISODE.name, seriesOutcome.categories)
                }
            }
        }

        if (remainingFailed.isEmpty()) {
            pendingFailedSections.remove(subId)
        } else {
            pendingFailedSections[subId] = remainingFailed
        }

        val totalLive = channelDao.countChannelsByType(subId, MediaType.LIVE.name)
        val totalMovies = channelDao.countChannelsByType(subId, MediaType.MOVIE.name)
        val totalSeries = seriesDao.countSeries(subId)
        val finalStage = if (remainingFailed.isEmpty()) SyncStage.COMPLETED else SyncStage.FAILED

        publishState(
            subId = subId,
            info = PlaylistInfo(
                subscriptionId = subId,
                url = serverUrl,
                name = persistedSubEntity.name,
                totalChannels = totalLive,
                totalMovies = totalMovies,
                totalSeries = totalSeries,
                lastRefreshed = now,
                isLoading = false,
                loadingProgress = 1f,
                statusMessage = null,
                error = partialErrorMsg,
                stage = finalStage,
                syncTaskId = taskId,
                failedSections = remainingFailed,
            ),
        )

        val saved = subscriptionDao.getSubscriptionById(subId) ?: persistedSubEntity
        return Result.success(saved.toDomain())
    }

    private suspend fun fetchLiveSection(
        subId: String,
        serverUrl: String,
        username: String,
        password: String,
        timeoutSec: Int,
        allowedFormats: List<String>,
        preservedChannels: Map<String, ChannelUserStateTuple>,
        existingLockedCategories: Set<String>,
        fallbackCategoryMap: Map<String, String>,
    ): SectionOutcome<ChannelEntity> {
        val catOutcome = fetchCategoriesOutcome(SyncSection.LIVE) {
            xtreamApi.fetchLiveCategories(serverUrl, username, password, timeoutSec)
        }
        currentCoroutineContext().ensureActive()

        val catMap = when (catOutcome) {
            is CategoryOutcome.Success -> catOutcome.categories.associate { it.categoryId to it.categoryName }
            is CategoryOutcome.Failure -> fallbackCategoryMap
        }

        val streams = try {
            xtreamApi.fetchLiveStreams(serverUrl, username, password, timeoutSec)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            return SectionOutcome.Failure(SyncSection.LIVE, e, sanitizeError(e))
        }

        val entities = streams.mapIndexed { index, dto ->
            val id = "${subId}_live_${dto.streamId}"
            val prev = preservedChannels[id]
            val streamUrl = xtreamApi.buildLiveStreamUrl(
                serverUrl = serverUrl,
                username = username,
                password = password,
                streamId = dto.streamId,
                allowedFormats = allowedFormats,
                directSource = dto.directSource,
            )
            ChannelEntity(
                id = id,
                subscriptionId = subId,
                externalId = dto.streamId,
                mediaType = MediaType.LIVE.name,
                name = dto.name,
                streamUrl = streamUrl,
                logoUrl = dto.streamIcon,
                groupTitle = dto.categoryId?.let { catMap[it] },
                categoryId = dto.categoryId,
                tvgId = dto.epgChannelId ?: dto.streamId,
                tvgName = dto.name,
                channelNumber = dto.num,
                isFavorite = prev?.isFavorite ?: false,
                lastWatchedAt = prev?.lastWatchedAt,
                resumePositionMs = prev?.resumePositionMs ?: 0L,
                sourceOrder = index,
            )
        }

        val catEntities = if (catOutcome is CategoryOutcome.Success) {
            catOutcome.categories.mapIndexed { i, c ->
                CategoryEntity(
                    id = "${subId}_LIVE_${c.categoryId}",
                    subscriptionId = subId,
                    externalCategoryId = c.categoryId,
                    contentType = MediaType.LIVE.name,
                    name = c.categoryName,
                    sortOrder = i,
                    isLocked = c.categoryName.trim().lowercase() in existingLockedCategories,
                )
            }
        } else {
            emptyList()
        }

        return SectionOutcome.Success(
            items = entities,
            categories = catEntities,
            categoriesSucceeded = catOutcome is CategoryOutcome.Success,
            categoryError = (catOutcome as? CategoryOutcome.Failure)?.message,
        )
    }

    private suspend fun fetchMovieSection(
        subId: String,
        serverUrl: String,
        username: String,
        password: String,
        timeoutSec: Int,
        preservedChannels: Map<String, ChannelUserStateTuple>,
        existingLockedCategories: Set<String>,
        fallbackCategoryMap: Map<String, String>,
    ): SectionOutcome<ChannelEntity> {
        val catOutcome = fetchCategoriesOutcome(SyncSection.MOVIE) {
            xtreamApi.fetchVodCategories(serverUrl, username, password, timeoutSec)
        }
        currentCoroutineContext().ensureActive()

        val catMap = when (catOutcome) {
            is CategoryOutcome.Success -> catOutcome.categories.associate { it.categoryId to it.categoryName }
            is CategoryOutcome.Failure -> fallbackCategoryMap
        }

        val streams = try {
            xtreamApi.fetchVodStreams(serverUrl, username, password, timeoutSec)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            return SectionOutcome.Failure(SyncSection.MOVIE, e, sanitizeError(e))
        }

        val entities = streams.mapIndexed { index, dto ->
            val id = "${subId}_movie_${dto.streamId}"
            val prev = preservedChannels[id]
            val streamUrl = xtreamApi.buildVodStreamUrl(
                serverUrl = serverUrl,
                username = username,
                password = password,
                streamId = dto.streamId,
                containerExtension = dto.containerExtension,
                directSource = dto.directSource,
            )
            ChannelEntity(
                id = id,
                subscriptionId = subId,
                externalId = dto.streamId,
                mediaType = MediaType.MOVIE.name,
                name = dto.name,
                streamUrl = streamUrl,
                logoUrl = dto.streamIcon,
                groupTitle = dto.categoryId?.let { catMap[it] },
                categoryId = dto.categoryId,
                containerExtension = dto.containerExtension,
                rating = dto.rating,
                isFavorite = prev?.isFavorite ?: false,
                lastWatchedAt = prev?.lastWatchedAt,
                resumePositionMs = prev?.resumePositionMs ?: 0L,
                sourceOrder = index,
            )
        }

        val catEntities = if (catOutcome is CategoryOutcome.Success) {
            catOutcome.categories.mapIndexed { i, c ->
                CategoryEntity(
                    id = "${subId}_MOVIE_${c.categoryId}",
                    subscriptionId = subId,
                    externalCategoryId = c.categoryId,
                    contentType = MediaType.MOVIE.name,
                    name = c.categoryName,
                    sortOrder = i,
                    isLocked = c.categoryName.trim().lowercase() in existingLockedCategories,
                )
            }
        } else {
            emptyList()
        }

        return SectionOutcome.Success(
            items = entities,
            categories = catEntities,
            categoriesSucceeded = catOutcome is CategoryOutcome.Success,
            categoryError = (catOutcome as? CategoryOutcome.Failure)?.message,
        )
    }

    private suspend fun fetchSeriesSection(
        subId: String,
        serverUrl: String,
        username: String,
        password: String,
        timeoutSec: Int,
        preservedSeries: Map<String, SeriesUserStateTuple>,
        existingLockedCategories: Set<String>,
        fallbackCategoryMap: Map<String, String>,
    ): SectionOutcome<SeriesEntity> {
        val catOutcome = fetchCategoriesOutcome(SyncSection.SERIES) {
            xtreamApi.fetchSeriesCategories(serverUrl, username, password, timeoutSec)
        }
        currentCoroutineContext().ensureActive()

        val catMap = when (catOutcome) {
            is CategoryOutcome.Success -> catOutcome.categories.associate { it.categoryId to it.categoryName }
            is CategoryOutcome.Failure -> fallbackCategoryMap
        }

        val seriesList = try {
            xtreamApi.fetchSeriesList(serverUrl, username, password, timeoutSec)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            return SectionOutcome.Failure(SyncSection.SERIES, e, sanitizeError(e))
        }

        val entities = seriesList.mapIndexed { index, dto ->
            val id = "${subId}_series_${dto.seriesId}"
            val prev = preservedSeries[id]
            SeriesEntity(
                id = id,
                subscriptionId = subId,
                externalSeriesId = dto.seriesId,
                name = dto.name,
                coverUrl = dto.cover,
                categoryId = dto.categoryId,
                categoryName = dto.categoryId?.let { catMap[it] },
                plot = dto.plot,
                cast = dto.cast,
                director = dto.director,
                genre = dto.genre,
                releaseDate = dto.releaseDate,
                rating = dto.rating,
                lastModified = dto.lastModified,
                isFavorite = prev?.isFavorite ?: false,
                lastWatchedAt = prev?.lastWatchedAt,
                sourceOrder = index,
            )
        }

        val catEntities = if (catOutcome is CategoryOutcome.Success) {
            catOutcome.categories.mapIndexed { i, c ->
                CategoryEntity(
                    id = "${subId}_SERIES_${c.categoryId}",
                    subscriptionId = subId,
                    externalCategoryId = c.categoryId,
                    contentType = MediaType.SERIES_EPISODE.name,
                    name = c.categoryName,
                    sortOrder = i,
                    isLocked = c.categoryName.trim().lowercase() in existingLockedCategories,
                )
            }
        } else {
            emptyList()
        }

        return SectionOutcome.Success(
            items = entities,
            categories = catEntities,
            categoriesSucceeded = catOutcome is CategoryOutcome.Success,
            categoryError = (catOutcome as? CategoryOutcome.Failure)?.message,
        )
    }

    private suspend fun fetchCategoriesOutcome(
        section: SyncSection,
        block: suspend () -> List<XtreamCategoryDto>,
    ): CategoryOutcome = try {
        CategoryOutcome.Success(block())
    } catch (ce: CancellationException) {
        throw ce
    } catch (e: Exception) {
        val safeMsg = sanitizeError(e)
        SafeErrorHandler.logDiagnostic("SubscriptionRepo", "fetch_categories_$section", e)
        CategoryOutcome.Failure(e, safeMsg)
    }

    private suspend fun markTaskCancelledState(subId: String, taskId: String) {
        val current = _syncStates.value[subId] ?: return
        if (current.syncTaskId == taskId && current.isLoading) {
            publishState(
                subId = subId,
                info = current.copy(
                    isLoading = false,
                    statusMessage = null,
                    stage = SyncStage.FAILED,
                ),
            )
        }
    }

    private fun publishState(subId: String, info: PlaylistInfo) {
        if (subId in deletedSubscriptionIds) return
        _syncStates.update { map -> map + (subId to info) }
    }

    private fun ensureNotDeleted(subId: String) {
        if (subId in deletedSubscriptionIds) {
            throw CancellationException("Subscription $subId was deleted")
        }
    }

    private fun createSafeSyncTaskId(subId: String): String =
        "sync-${subId.take(8)}-${UUID.randomUUID().toString().take(8)}"

    private fun buildPartialErrorMessage(
        failedSections: Set<SyncSection>,
        sectionErrors: Map<SyncSection, String>,
    ): String? {
        if (failedSections.isEmpty()) return null
        val labels = failedSections.joinToString("، ") { section ->
            when (section) {
                SyncSection.LIVE -> "القنوات المباشرة"
                SyncSection.MOVIE -> "الأفلام"
                SyncSection.SERIES -> "المسلسلات"
            }
        }
        val detail = failedSections.firstNotNullOfOrNull { sectionErrors[it] }
        return if (!detail.isNullOrBlank()) {
            "تعذّرت مزامنة ($labels): $detail"
        } else {
            "تعذّرت مزامنة ($labels). يمكنك إعادة المحاولة."
        }
    }

    private fun resolveFailureStatus(safeMsg: String): String =
        if (safeMsg.contains("expired", ignoreCase = true) ||
            safeMsg.contains("منتهي", ignoreCase = true) ||
            safeMsg.contains("انتهت", ignoreCase = true)
        ) {
            SubscriptionStatus.EXPIRED.name
        } else {
            SubscriptionStatus.ERROR.name
        }

    private fun sanitizeError(e: Exception): String {
        SafeErrorHandler.logDiagnostic("SubscriptionRepo", "subscription_operation", e)
        return SafeErrorHandler.toSafeMessage(e, SafeErrorHandler.MSG_CONNECTION_FAILED)
    }

    private fun SubscriptionEntity.toDomain(): Subscription {
        val parsedOrigin = runCatching { SubscriptionOrigin.valueOf(origin) }
            .getOrDefault(SubscriptionOrigin.NORMAL_URL)
        return Subscription(
            id = id,
            name = name,
            type = SubscriptionType.XTREAM,
            origin = parsedOrigin,
            serverUrl = serverUrl,
            panelServerId = panelServerId,
            panelServerName = panelServerName,
            username = username,
            maskedCredentialHint = when (parsedOrigin) {
                SubscriptionOrigin.PANEL_SERVER ->
                    panelServerName?.takeIf { it.isNotBlank() }?.let { "سيرفر: $it" }
                        ?: username?.let { "المستخدم: $it" }
                SubscriptionOrigin.NORMAL_URL -> username?.let { "المستخدم: $it" }
            },
            xmltvUrl = xmltvUrl,
            isActive = isActive,
            connectionStatus = runCatching { SubscriptionStatus.valueOf(connectionStatus) }
                .getOrDefault(SubscriptionStatus.DISCONNECTED),
            lastError = lastError?.let {
                SafeErrorHandler.sanitizeUserMessage(it, SafeErrorHandler.MSG_CONNECTION_FAILED)
            },
            accountStatus = accountStatus,
            expDateEpochSec = expDateEpochSec,
            maxConnections = maxConnections,
            activeConnections = activeConnections,
            isTrial = isTrial,
            lastSyncedAt = lastSyncedAt,
            createdAt = createdAt,
        )
    }

    private data class SyncTaskEntry(
        val taskId: String,
        val deferred: CompletableDeferred<Result<Subscription>>,
        val job: Job,
        val fingerprint: SyncRequestKey,
    )

    private sealed interface SyncRequestKey {
        data class AddOrUpdate(
            val subId: String,
            val displayName: String,
            val serverUrl: String,
            val username: String,
            val passwordHash: Int,
            val origin: SubscriptionOrigin,
            val panelServerId: String?,
            val panelServerName: String?,
            val activate: Boolean,
        ) : SyncRequestKey

        data class SyncExisting(val subId: String) : SyncRequestKey
    }

    private sealed interface CategoryOutcome {
        data class Success(val categories: List<XtreamCategoryDto>) : CategoryOutcome
        data class Failure(val error: Exception, val message: String) : CategoryOutcome
    }

    private sealed interface SectionOutcome<out T> {
        data class Success<T>(
            val items: List<T>,
            val categories: List<CategoryEntity>,
            val categoriesSucceeded: Boolean,
            val categoryError: String? = null,
        ) : SectionOutcome<T>

        data class Failure(
            val section: SyncSection,
            val error: Exception,
            val message: String,
        ) : SectionOutcome<Nothing>
    }

    companion object {
        private val ALL_SECTIONS = setOf(
            SyncSection.LIVE,
            SyncSection.MOVIE,
            SyncSection.SERIES,
        )
    }
}
