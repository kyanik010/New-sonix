package com.liquidtv.app.data.sonix

import android.content.Context
import com.liquidtv.app.domain.model.SonixAudioSourceConfig
import com.liquidtv.app.domain.model.TrialConstants
import com.liquidtv.app.domain.repository.SonixControlRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

private fun trialDisabledPanelState(): SonixSyncState = SonixSyncState(
    isSyncing = false,
    isCatalogLoading = false,
    hasLoadedCatalog = true,
    catalogError = TrialConstants.PREMIUM_CUSTOM_SERVERS_LOCK_MESSAGE,
    isRegistered = false,
    deviceId = null,
    deviceUid = "",
    deviceCode = null,
    deviceStatus = SonixDeviceStatus.UNKNOWN,
    accessStatus = SonixAccessStatus.UNKNOWN,
    accessAllowed = true,
    subscription = null,
    settings = SonixAppSettings(
        allowPanelServers = false,
        allowNormalUrlLogin = true,
        maintenanceMode = false,
        maintenanceMessage = "",
    ),
    assignedServers = emptyList(),
    availableServers = emptyList(),
    pendingMessages = emptyList(),
    audioSource = SonixAudioSourceConfig(),
    lastSyncedAt = null,
    lastError = null,
)

/**
 * Permanently disconnected SonixControlRepository bound in the Trial edition.
 * Clears any legacy panel device data safely while keeping manual IPTV login active.
 */
@Singleton
class DisabledSonixControlRepository @Inject constructor(
    private val identityStore: SonixDeviceIdentityStore,
) : SonixControlRepository {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(trialDisabledPanelState())
    override val state: StateFlow<SonixSyncState> = _state.asStateFlow()

    init {
        scope.launch {
            identityStore.clearAllLegacyData()
        }
    }

    override suspend fun onAppForeground() = Unit

    override suspend fun syncNow(force: Boolean): Result<SonixSyncState> =
        Result.success(_state.value)

    override suspend fun refreshAssignedServers(): Result<List<SonixAssignedServer>> =
        Result.success(emptyList())

    override suspend fun refreshAvailableServers(): Result<List<SonixAssignedServer>> =
        Result.success(emptyList())

    override suspend fun refreshAvailableServers(forceSync: Boolean): Result<List<SonixAssignedServer>> =
        Result.success(emptyList())

    override suspend fun resolveAssignedServer(serverId: String): Result<SonixResolvedServer> =
        Result.failure(IllegalStateException(TrialConstants.PREMIUM_CUSTOM_SERVERS_LOCK_MESSAGE))

    override suspend fun acknowledgeMessage(messageId: String): Result<Unit> =
        Result.success(Unit)

    override suspend fun fetchAudioSources(): Result<SonixAudioSourceConfig> =
        Result.failure(IllegalStateException(TrialConstants.PREMIUM_FEATURE_LOCK_MESSAGE))

    override suspend fun checkForPanelUpdate(): Result<SonixReleaseUpdate?> =
        Result.success(null)
}

/**
 * Signature-compatible inert implementation for any direct instantiations.
 */
@Singleton
class SonixControlRepositoryImpl @Inject constructor(
    @Suppress("UNUSED_PARAMETER") @ApplicationContext private val context: Context,
    @Suppress("UNUSED_PARAMETER") private val api: SonixControlApi,
    private val identityStore: SonixDeviceIdentityStore,
) : SonixControlRepository {

    private val delegate = DisabledSonixControlRepository(identityStore)

    override val state: StateFlow<SonixSyncState> = delegate.state

    override suspend fun onAppForeground() = delegate.onAppForeground()

    override suspend fun syncNow(force: Boolean): Result<SonixSyncState> = delegate.syncNow(force)

    override suspend fun refreshAssignedServers(): Result<List<SonixAssignedServer>> =
        delegate.refreshAssignedServers()

    override suspend fun refreshAvailableServers(): Result<List<SonixAssignedServer>> =
        delegate.refreshAvailableServers()

    override suspend fun refreshAvailableServers(forceSync: Boolean): Result<List<SonixAssignedServer>> =
        delegate.refreshAvailableServers(forceSync)

    override suspend fun resolveAssignedServer(serverId: String): Result<SonixResolvedServer> =
        delegate.resolveAssignedServer(serverId)

    override suspend fun acknowledgeMessage(messageId: String): Result<Unit> =
        delegate.acknowledgeMessage(messageId)

    override suspend fun fetchAudioSources(): Result<SonixAudioSourceConfig> =
        delegate.fetchAudioSources()

    override suspend fun checkForPanelUpdate(): Result<SonixReleaseUpdate?> =
        delegate.checkForPanelUpdate()
}
