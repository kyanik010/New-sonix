package com.liquidtv.app.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.liquidtv.app.data.sonix.SonixSyncState
import com.liquidtv.app.domain.model.Subscription
import com.liquidtv.app.domain.model.TrialState
import com.liquidtv.app.domain.model.UserPreferences
import com.liquidtv.app.domain.repository.ActiveTrialAccessManagerStub
import com.liquidtv.app.domain.repository.SonixControlRepository
import com.liquidtv.app.domain.repository.SubscriptionRepository
import com.liquidtv.app.domain.repository.TrialAccessManager
import com.liquidtv.app.domain.repository.UserPreferencesRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject

sealed interface AppStartupGate {
    data object Checking : AppStartupGate
    data object NeedsLogin : AppStartupGate
    data class Ready(val activeSubscription: Subscription) : AppStartupGate
}

data class RootUiState(
    val gate: AppStartupGate = AppStartupGate.Checking,
    val preferences: UserPreferences = UserPreferences(),
    val sonixState: SonixSyncState = SonixSyncState(),
    val trialState: TrialState = TrialState(),
)

@HiltViewModel
class StartupViewModel @Inject constructor(
    subscriptionRepository: SubscriptionRepository,
    private val userPreferencesRepository: UserPreferencesRepository,
    @Suppress("UNUSED_PARAMETER") private val sonixControlRepository: SonixControlRepository,
    private val trialAccessManager: TrialAccessManager,
) : ViewModel() {

    constructor(
        subscriptionRepository: SubscriptionRepository,
        userPreferencesRepository: UserPreferencesRepository,
        sonixControlRepository: SonixControlRepository,
    ) : this(
        subscriptionRepository = subscriptionRepository,
        userPreferencesRepository = userPreferencesRepository,
        sonixControlRepository = sonixControlRepository,
        trialAccessManager = ActiveTrialAccessManagerStub,
    )

    private val _isSplashFinished = MutableStateFlow(false)
    val isSplashFinished: StateFlow<Boolean> = _isSplashFinished.asStateFlow()

    private val _welcomeDismissedInSession = MutableStateFlow(false)
    val welcomeDismissedInSession: StateFlow<Boolean> = _welcomeDismissedInSession.asStateFlow()

    @Volatile
    var splashResumeProgress: Float = 0f
        private set

    init {
        if (trialAccessManager !== ActiveTrialAccessManagerStub) {
            viewModelScope.launch {
                while (isActive) {
                    trialAccessManager.refreshTrialStatus()
                    delay(TRIAL_RECHECK_INTERVAL_MS)
                }
            }
        }
    }

    val rootState: StateFlow<RootUiState> = combine(
        subscriptionRepository.allSubscriptions,
        subscriptionRepository.activeSubscription,
        userPreferencesRepository.userPreferences,
        sonixControlRepository.state,
        trialAccessManager.trialState,
    ) { allSubscriptions, activeSubscription, prefs, sonix, trial ->
        val gate = when {
            allSubscriptions.isEmpty() || activeSubscription == null -> AppStartupGate.NeedsLogin
            else -> AppStartupGate.Ready(activeSubscription)
        }
        RootUiState(
            gate = gate,
            preferences = prefs,
            sonixState = sonix,
            trialState = trial,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = RootUiState(),
    )

    fun updateSplashProgress(progress: Float) {
        if (!_isSplashFinished.value) {
            splashResumeProgress = progress.coerceIn(0f, 0.98f)
        }
    }

    fun markSplashFinished() {
        splashResumeProgress = 1f
        _isSplashFinished.value = true
    }

    fun dismissTelegramWelcome() {
        _welcomeDismissedInSession.value = true
        viewModelScope.launch {
            userPreferencesRepository.setTelegramWelcomeDismissed(true)
        }
    }

    fun refreshPanelStatus() = Unit

    fun acknowledgeMessage(@Suppress("UNUSED_PARAMETER") messageId: String) = Unit

    private companion object {
        const val TRIAL_RECHECK_INTERVAL_MS = 30_000L
    }
}
