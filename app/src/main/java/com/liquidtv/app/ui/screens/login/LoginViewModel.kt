package com.liquidtv.app.ui.screens.login

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.liquidtv.app.data.sonix.SonixSyncState
import com.liquidtv.app.domain.model.Subscription
import com.liquidtv.app.domain.model.SubscriptionOrigin
import com.liquidtv.app.domain.repository.SonixControlRepository
import com.liquidtv.app.domain.repository.SubscriptionRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

enum class LoginSection {
    SERVER_SELECTION,
    PLAYLISTS,
}

data class LoginUiState(
    val activeSection: LoginSection = LoginSection.SERVER_SELECTION,
    val isServerSelectorExpanded: Boolean = false,
    val isServerFormDialogOpen: Boolean = false,
    val editingSubscriptionId: String? = null,
    val editingOrigin: SubscriptionOrigin? = null,
    val serverMode: SubscriptionOrigin = SubscriptionOrigin.NORMAL_URL,
    val isNormalUrlSelected: Boolean = false,
    val selectedPanelServerId: String? = null,
    val selectedPanelServerName: String? = null,
    val displayName: String = "",
    val serverUrl: String = "",
    val username: String = "",
    val password: String = "",
    val showPassword: Boolean = false,
    val isConnecting: Boolean = false,
    val busyPlaylistId: String? = null,
    val progress: Float = 0f,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    val playlistMessage: String? = null,
    val isSuccess: Boolean = false,
    val savedPlaylists: List<Subscription> = emptyList(),
    val sonixState: SonixSyncState = SonixSyncState(),
)

@HiltViewModel
class LoginViewModel @Inject constructor(
    private val subscriptionRepository: SubscriptionRepository,
    private val sonixControlRepository: SonixControlRepository,
) : ViewModel() {

    private val _uiState = MutableStateFlow(LoginUiState())
    val uiState: StateFlow<LoginUiState> = _uiState.asStateFlow()

    private var connectJob: Job? = null

    init {
        viewModelScope.launch {
            combine(
                subscriptionRepository.allSubscriptions,
                sonixControlRepository.state,
                subscriptionRepository.syncInfo,
            ) { playlists, sonix, sync ->
                Triple(playlists, sonix, sync)
            }.collect { (playlists, sonix, sync) ->
                _uiState.update { current ->
                    current.copy(
                        savedPlaylists = playlists,
                        sonixState = sonix,
                        serverMode = SubscriptionOrigin.NORMAL_URL,
                        selectedPanelServerId = null,
                        selectedPanelServerName = null,
                        progress = if (current.isConnecting) sync.loadingProgress else current.progress,
                        statusMessage = if (current.isConnecting) (sync.statusMessage ?: current.statusMessage) else current.statusMessage,
                    )
                }
            }
        }
    }

    fun selectSection(section: LoginSection) {
        if (_uiState.value.isConnecting) return
        _uiState.update { it.copy(activeSection = section, errorMessage = null, playlistMessage = null) }
    }

    fun toggleServerSelector() = Unit

    fun collapseServerSelector() {
        if (_uiState.value.isConnecting) return
        _uiState.update { state ->
            state.copy(
                isServerSelectorExpanded = false,
                errorMessage = null,
            )
        }
    }

    fun dismissServerFormDialog() {
        val current = _uiState.value
        if (current.isConnecting) return
        if (current.editingSubscriptionId != null) {
            clearEditMode()
            return
        }
        _uiState.update { state ->
            state.copy(
                isServerFormDialogOpen = false,
                isNormalUrlSelected = false,
                selectedPanelServerId = null,
                selectedPanelServerName = null,
                errorMessage = null,
            )
        }
    }

    fun switchServerFromDialog() = Unit

    fun toggleNormalUrlSection() {
        val current = _uiState.value
        if (current.isConnecting) return
        if (current.editingOrigin == SubscriptionOrigin.PANEL_SERVER) {
            return
        }
        _uiState.update { state ->
            val shouldClose = state.isNormalUrlSelected && state.isServerFormDialogOpen
            val nextOpen = !shouldClose
            state.copy(
                isServerSelectorExpanded = false,
                isServerFormDialogOpen = nextOpen,
                serverMode = SubscriptionOrigin.NORMAL_URL,
                isNormalUrlSelected = nextOpen,
                selectedPanelServerId = null,
                selectedPanelServerName = null,
                errorMessage = null,
            )
        }
    }

    fun selectServerMode(mode: SubscriptionOrigin) {
        val current = _uiState.value
        if (current.isConnecting) return
        if (mode == SubscriptionOrigin.PANEL_SERVER) return
        if (current.editingOrigin == SubscriptionOrigin.PANEL_SERVER) return
        _uiState.update { state ->
            state.copy(
                isServerSelectorExpanded = false,
                isServerFormDialogOpen = true,
                serverMode = SubscriptionOrigin.NORMAL_URL,
                isNormalUrlSelected = true,
                selectedPanelServerId = null,
                selectedPanelServerName = null,
                errorMessage = null,
            )
        }
    }

    fun selectPanelServer(
        @Suppress("UNUSED_PARAMETER") serverId: String,
        @Suppress("UNUSED_PARAMETER") serverName: String,
    ) = Unit

    fun refreshPanelServers() = Unit

    fun notifyDeviceIdCopied(@Suppress("UNUSED_PARAMETER") deviceCode: String) = Unit

    fun loadForEdit(subscriptionId: String?) {
        if (subscriptionId.isNullOrBlank()) return
        if (_uiState.value.editingSubscriptionId == subscriptionId) return
        viewModelScope.launch {
            val sub = subscriptionRepository.getSubscriptionById(subscriptionId) ?: return@launch
            loadSubscriptionIntoEditor(sub)
        }
    }

    fun startEditingPlaylist(sub: Subscription) {
        viewModelScope.launch {
            loadSubscriptionIntoEditor(sub)
        }
    }

    fun clearEditMode() {
        _uiState.update {
            it.copy(
                isServerSelectorExpanded = false,
                isServerFormDialogOpen = false,
                editingSubscriptionId = null,
                editingOrigin = null,
                isNormalUrlSelected = false,
                displayName = "",
                serverUrl = "",
                username = "",
                password = "",
                selectedPanelServerId = null,
                selectedPanelServerName = null,
                errorMessage = null,
            )
        }
    }

    private suspend fun loadSubscriptionIntoEditor(sub: Subscription) {
        val existingPass = subscriptionRepository.getDecryptedXtreamPassword(sub.id).orEmpty()
        _uiState.update {
            it.copy(
                activeSection = LoginSection.SERVER_SELECTION,
                isServerSelectorExpanded = false,
                isServerFormDialogOpen = true,
                editingSubscriptionId = sub.id,
                editingOrigin = sub.origin,
                serverMode = sub.origin,
                isNormalUrlSelected = sub.origin == SubscriptionOrigin.NORMAL_URL,
                selectedPanelServerId = sub.panelServerId,
                selectedPanelServerName = sub.panelServerName,
                displayName = sub.name,
                // Security: NEVER copy raw Host URL into form state for PANEL_SERVER playlists
                serverUrl = if (sub.origin == SubscriptionOrigin.NORMAL_URL) sub.serverUrl else "",
                username = sub.username.orEmpty(),
                password = existingPass,
                errorMessage = null,
                playlistMessage = null,
            )
        }
    }

    fun setDisplayName(value: String) = _uiState.update { it.copy(displayName = value, errorMessage = null) }
    fun setServerUrl(value: String) = _uiState.update { it.copy(serverUrl = value, errorMessage = null) }
    fun setUsername(value: String) = _uiState.update { it.copy(username = value, errorMessage = null) }
    fun setPassword(value: String) = _uiState.update { it.copy(password = value, errorMessage = null) }
    fun togglePasswordVisibility() = _uiState.update { it.copy(showPassword = !it.showPassword) }
    fun clearError() = _uiState.update { it.copy(errorMessage = null, playlistMessage = null) }

    fun connect() {
        val current = _uiState.value
        if (current.isConnecting || connectJob?.isActive == true) return
        val validationError = validateInputs(current)
        if (validationError != null) {
            _uiState.update { it.copy(errorMessage = validationError) }
            return
        }

        connectJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isConnecting = true,
                    progress = 0.05f,
                    statusMessage = "جارٍ التحقق والاتصال بالسيرفر...",
                    errorMessage = null,
                    isSuccess = false,
                )
            }

            try {
                val result = when (current.serverMode) {
                    SubscriptionOrigin.NORMAL_URL -> {
                        subscriptionRepository.addOrUpdateXtreamSubscription(
                            existingId = current.editingSubscriptionId,
                            displayName = current.displayName,
                            serverUrl = current.serverUrl,
                            username = current.username,
                            password = current.password,
                            origin = SubscriptionOrigin.NORMAL_URL,
                            panelServerId = null,
                            panelServerName = null,
                            activate = true,
                        )
                    }

                    SubscriptionOrigin.PANEL_SERVER -> {
                        Result.failure(IllegalStateException(com.liquidtv.app.domain.model.TrialConstants.PREMIUM_CUSTOM_SERVERS_LOCK_MESSAGE))
                    }
                }

                result.onSuccess {
                    _uiState.update {
                        it.copy(
                            isConnecting = false,
                            progress = 1f,
                            statusMessage = "تم الاتصال بنجاح",
                            errorMessage = null,
                            isSuccess = true,
                        )
                    }
                }.onFailure { throwable ->
                    if (throwable is CancellationException) throw throwable
                    _uiState.update {
                        it.copy(
                            isConnecting = false,
                            progress = 0f,
                            statusMessage = null,
                            errorMessage = throwable.message ?: "تعذّر الاتصال. تأكد من صحة البيانات وحاول مجدداً.",
                            isSuccess = false,
                        )
                    }
                }
            } catch (ce: CancellationException) {
                _uiState.update {
                    it.copy(
                        isConnecting = false,
                        progress = 0f,
                        statusMessage = null,
                    )
                }
                throw ce
            }
        }
    }

    fun activatePlaylist(subscriptionId: String) {
        viewModelScope.launch {
            _uiState.update { it.copy(busyPlaylistId = subscriptionId, errorMessage = null, playlistMessage = null) }
            try {
                subscriptionRepository.activateSubscription(subscriptionId)
                    .onSuccess {
                        _uiState.update {
                            it.copy(
                                busyPlaylistId = null,
                                playlistMessage = "تم تفعيل قائمة التشغيل",
                                isSuccess = true,
                            )
                        }
                    }
                    .onFailure { err ->
                        if (err is CancellationException) throw err
                        _uiState.update {
                            it.copy(
                                busyPlaylistId = null,
                                errorMessage = err.message ?: "تعذّر تفعيل القائمة",
                            )
                        }
                    }
            } catch (ce: CancellationException) {
                _uiState.update { it.copy(busyPlaylistId = null) }
                throw ce
            }
        }
    }

    fun syncPlaylist(subscriptionId: String) {
        viewModelScope.launch {
            _uiState.update { it.copy(busyPlaylistId = subscriptionId, errorMessage = null, playlistMessage = null) }
            try {
                subscriptionRepository.syncSubscription(subscriptionId)
                    .onSuccess {
                        val syncInfo = subscriptionRepository.syncInfo.firstOrNull()
                        val partialError = if (syncInfo != null &&
                            syncInfo.subscriptionId == subscriptionId &&
                            syncInfo.failedSections.isNotEmpty()
                        ) {
                            syncInfo.error ?: "اكتملت المزامنة جزئياً مع تعذّر بعض الأقسام"
                        } else {
                            null
                        }
                        if (partialError != null) {
                            _uiState.update {
                                it.copy(
                                    busyPlaylistId = null,
                                    errorMessage = partialError,
                                )
                            }
                        } else {
                            _uiState.update {
                                it.copy(
                                    busyPlaylistId = null,
                                    playlistMessage = "تمت مزامنة قائمة التشغيل بنجاح",
                                )
                            }
                        }
                    }
                    .onFailure { err ->
                        if (err is CancellationException) throw err
                        _uiState.update {
                            it.copy(
                                busyPlaylistId = null,
                                errorMessage = err.message ?: "فشلت المزامنة",
                            )
                        }
                    }
            } catch (ce: CancellationException) {
                _uiState.update { it.copy(busyPlaylistId = null) }
                throw ce
            }
        }
    }

    fun deletePlaylist(subscriptionId: String) {
        viewModelScope.launch {
            _uiState.update { it.copy(busyPlaylistId = subscriptionId, errorMessage = null, playlistMessage = null) }
            try {
                subscriptionRepository.deleteSubscription(subscriptionId)
                    .onSuccess {
                        _uiState.update { current ->
                            val resetEdit = current.editingSubscriptionId == subscriptionId
                            current.copy(
                                busyPlaylistId = null,
                                isServerFormDialogOpen = if (resetEdit) false else current.isServerFormDialogOpen,
                                editingSubscriptionId = if (resetEdit) null else current.editingSubscriptionId,
                                editingOrigin = if (resetEdit) null else current.editingOrigin,
                                playlistMessage = "تم حذف قائمة التشغيل",
                            )
                        }
                    }
                    .onFailure { err ->
                        if (err is CancellationException) throw err
                        _uiState.update {
                            it.copy(
                                busyPlaylistId = null,
                                errorMessage = err.message ?: "فشل حذف القائمة",
                            )
                        }
                    }
            } catch (ce: CancellationException) {
                _uiState.update { it.copy(busyPlaylistId = null) }
                throw ce
            }
        }
    }

    private fun validateInputs(state: LoginUiState): String? {
        return when (state.serverMode) {
            SubscriptionOrigin.NORMAL_URL -> {
                val url = state.serverUrl.trim()
                when {
                    state.displayName.isBlank() -> "يرجى إدخال اسم قائمة التشغيل."
                    state.username.isBlank() -> "يرجى إدخال اسم المستخدم."
                    state.password.isBlank() -> "يرجى إدخال كلمة المرور."
                    url.isEmpty() -> "يرجى إدخال Host URL (يبدأ بـ http:// أو https://)."
                    !url.startsWith("http://", true) && !url.startsWith("https://", true) ->
                        "يجب أن يبدأ Host URL بـ http:// أو https://"
                    else -> null
                }
            }

            SubscriptionOrigin.PANEL_SERVER -> {
                com.liquidtv.app.domain.model.TrialConstants.PREMIUM_CUSTOM_SERVERS_LOCK_MESSAGE
            }
        }
    }
}
