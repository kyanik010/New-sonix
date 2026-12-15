package com.liquidtv.app.domain.repository

import com.liquidtv.app.domain.model.SonixAddonControlState
import com.liquidtv.app.domain.model.StremioAddon
import com.liquidtv.app.domain.model.SubtitleStyleSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

interface AddonPreferencesRepository {
    val installedAddons: Flow<List<StremioAddon>>
    val sonixAddonControlState: Flow<SonixAddonControlState>
        get() = flowOf(SonixAddonControlState())
    val subtitleStyle: Flow<SubtitleStyleSettings>
    val preferredSubtitleSearchLanguage: Flow<String>

    suspend fun getInstalledAddonsOnce(): List<StremioAddon>
    suspend fun getSonixAddonControlStateOnce(): SonixAddonControlState = SonixAddonControlState()
    suspend fun getSubtitleStyleOnce(): SubtitleStyleSettings
    suspend fun getPreferredSubtitleSearchLanguageOnce(): String

    suspend fun upsertAddon(addon: StremioAddon)
    suspend fun setAddonEnabled(addonId: String, enabled: Boolean)
    suspend fun removeAddon(addonId: String)
    suspend fun replaceAddons(addons: List<StremioAddon>)
    suspend fun applySonixAddonControl(state: SonixAddonControlState): Boolean = false

    suspend fun updateSubtitleStyle(transform: (SubtitleStyleSettings) -> SubtitleStyleSettings)
    suspend fun saveSubtitleStyle(style: SubtitleStyleSettings)
    suspend fun setPreferredSubtitleSearchLanguage(languageCode: String)
}
