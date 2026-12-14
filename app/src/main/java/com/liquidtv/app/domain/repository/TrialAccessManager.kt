package com.liquidtv.app.domain.repository

import com.liquidtv.app.domain.model.TrialState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

interface TrialAccessManager {
    val trialState: StateFlow<TrialState>
    suspend fun refreshTrialStatus(): TrialState
}

/**
 * Safe fallback for unit tests that do not exercise trial expiration directly.
 */
object ActiveTrialAccessManagerStub : TrialAccessManager {
    private val _state = MutableStateFlow(TrialState())
    override val trialState: StateFlow<TrialState> = _state.asStateFlow()
    override suspend fun refreshTrialStatus(): TrialState = _state.value
}
