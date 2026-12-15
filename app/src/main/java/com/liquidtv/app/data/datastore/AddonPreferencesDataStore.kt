package com.liquidtv.app.data.datastore

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.liquidtv.app.domain.model.DefaultAddonsRegistry
import com.liquidtv.app.domain.model.SonixAddonControlState
import com.liquidtv.app.domain.model.StremioAddon
import com.liquidtv.app.domain.model.SubtitleStyleSettings
import com.liquidtv.app.domain.repository.AddonPreferencesRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

private val Context.addonsDataStore: DataStore<Preferences> by preferencesDataStore(name = "liquid_tv_addons_prefs")

@Singleton
class AddonPreferencesDataStore @Inject constructor(
    @ApplicationContext private val context: Context,
) : AddonPreferencesRepository {

    private object Keys {
        val INSTALLED_ADDONS_JSON = stringPreferencesKey("installed_addons_json")
        val SONIX_ADDON_CONTROL_JSON = stringPreferencesKey("sonix_addon_control_json")
        val SUBTITLE_STYLE_JSON = stringPreferencesKey("subtitle_style_json")
        val PREFERRED_SUBTITLE_LANG = stringPreferencesKey("preferred_subtitle_search_lang")
    }

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val store get() = context.addonsDataStore

    private fun <T> Flow<Preferences>.safeMap(transform: (Preferences) -> T): Flow<T> =
        catch { e -> if (e is IOException) emit(emptyPreferences()) else throw e }
            .map { prefs -> transform(prefs) }

    override val sonixAddonControlState: Flow<SonixAddonControlState> =
        store.data.safeMap { prefs ->
            decodeControlState(prefs[Keys.SONIX_ADDON_CONTROL_JSON])
        }

    override val installedAddons: Flow<List<StremioAddon>> =
        store.data.safeMap { prefs ->
            val controlState = decodeControlState(prefs[Keys.SONIX_ADDON_CONTROL_JSON])
            decodeAddons(prefs[Keys.INSTALLED_ADDONS_JSON], controlState)
        }

    override val subtitleStyle: Flow<SubtitleStyleSettings> =
        store.data.safeMap { prefs ->
            decodeStyle(prefs[Keys.SUBTITLE_STYLE_JSON])
        }

    override val preferredSubtitleSearchLanguage: Flow<String> =
        store.data.safeMap { prefs ->
            prefs[Keys.PREFERRED_SUBTITLE_LANG]?.takeIf { it.isNotBlank() } ?: "ar"
        }

    override suspend fun getInstalledAddonsOnce(): List<StremioAddon> =
        installedAddons.first()

    override suspend fun getSonixAddonControlStateOnce(): SonixAddonControlState =
        sonixAddonControlState.first()

    override suspend fun getSubtitleStyleOnce(): SubtitleStyleSettings =
        subtitleStyle.first()

    override suspend fun getPreferredSubtitleSearchLanguageOnce(): String =
        preferredSubtitleSearchLanguage.first()

    override suspend fun upsertAddon(addon: StremioAddon) {
        if (DefaultAddonsRegistry.isExcludedLegacyAddon(addon.id, addon.name)) return
        store.editAddons { prefs ->
            val controlState = decodeControlState(prefs[Keys.SONIX_ADDON_CONTROL_JSON])
            val current = decodeAddons(prefs[Keys.INSTALLED_ADDONS_JSON], controlState).toMutableList()
            val isTargetSonix = addon.id.equals(DefaultAddonsRegistry.SONIX_ADDONS_ID, ignoreCase = true)
            if (isTargetSonix && controlState.isCentrallyManaged) {
                if (!controlState.isCleared && addon.url.trim().equals(controlState.manifestUrl, ignoreCase = true)) {
                    val idx = current.indexOfFirst { it.id.equals(DefaultAddonsRegistry.SONIX_ADDONS_ID, ignoreCase = true) }
                    val updatedMeta = addon.copy(
                        id = DefaultAddonsRegistry.SONIX_ADDONS_ID,
                        url = controlState.manifestUrl,
                        enabled = controlState.isEnabled,
                    )
                    if (idx >= 0) current[idx] = updatedMeta else current.add(updatedMeta)
                }
            } else {
                val idx = current.indexOfFirst {
                    it.id.equals(addon.id, ignoreCase = true) ||
                        (addon.url.isNotBlank() && it.url.equals(addon.url, ignoreCase = true))
                }
                if (idx >= 0) {
                    current[idx] = addon
                } else {
                    current.add(addon)
                }
            }
            val normalized = DefaultAddonsRegistry.ensureDefaults(current, controlState)
            prefs[Keys.INSTALLED_ADDONS_JSON] = json.encodeToString(normalized)
        }
    }

    override suspend fun setAddonEnabled(addonId: String, enabled: Boolean) {
        store.editAddons { prefs ->
            val controlState = decodeControlState(prefs[Keys.SONIX_ADDON_CONTROL_JSON])
            if (addonId.equals(DefaultAddonsRegistry.SONIX_ADDONS_ID, ignoreCase = true) && controlState.isCentrallyManaged) {
                return@editAddons
            }
            val current = decodeAddons(prefs[Keys.INSTALLED_ADDONS_JSON], controlState).map { addon ->
                if (addon.id == addonId) addon.copy(enabled = enabled) else addon
            }
            val normalized = DefaultAddonsRegistry.ensureDefaults(current, controlState)
            prefs[Keys.INSTALLED_ADDONS_JSON] = json.encodeToString(normalized)
        }
    }

    override suspend fun removeAddon(addonId: String) {
        if (DefaultAddonsRegistry.isDefaultAddon(addonId)) return
        store.editAddons { prefs ->
            val controlState = decodeControlState(prefs[Keys.SONIX_ADDON_CONTROL_JSON])
            val current = decodeAddons(prefs[Keys.INSTALLED_ADDONS_JSON], controlState)
                .filterNot { it.id == addonId }
            val normalized = DefaultAddonsRegistry.ensureDefaults(current, controlState)
            prefs[Keys.INSTALLED_ADDONS_JSON] = json.encodeToString(normalized)
        }
    }

    override suspend fun replaceAddons(addons: List<StremioAddon>) {
        store.editAddons { prefs ->
            val controlState = decodeControlState(prefs[Keys.SONIX_ADDON_CONTROL_JSON])
            val normalized = DefaultAddonsRegistry.ensureDefaults(addons, controlState)
            prefs[Keys.INSTALLED_ADDONS_JSON] = json.encodeToString(normalized)
        }
    }

    override suspend fun applySonixAddonControl(state: SonixAddonControlState): Boolean {
        if (state.revision <= 0L) return false
        val incoming = state.normalized()
        var applied = false
        store.editAddons { prefs ->
            val currentControl = decodeControlState(prefs[Keys.SONIX_ADDON_CONTROL_JSON])
            if (incoming.revision < currentControl.revision) {
                applied = false
                return@editAddons
            }
            prefs[Keys.SONIX_ADDON_CONTROL_JSON] = json.encodeToString(incoming)
            val currentAddons = decodeAddons(prefs[Keys.INSTALLED_ADDONS_JSON], currentControl)
            val updatedAddons = DefaultAddonsRegistry.ensureDefaults(currentAddons, incoming)
            prefs[Keys.INSTALLED_ADDONS_JSON] = json.encodeToString(updatedAddons)
            applied = true
        }
        return applied
    }

    override suspend fun updateSubtitleStyle(transform: (SubtitleStyleSettings) -> SubtitleStyleSettings) {
        store.editAddons { prefs ->
            val current = decodeStyle(prefs[Keys.SUBTITLE_STYLE_JSON])
            val updated = transform(current).normalized()
            prefs[Keys.SUBTITLE_STYLE_JSON] = json.encodeToString(updated)
        }
    }

    override suspend fun saveSubtitleStyle(style: SubtitleStyleSettings) {
        store.editAddons { prefs ->
            prefs[Keys.SUBTITLE_STYLE_JSON] = json.encodeToString(style.normalized())
        }
    }

    override suspend fun setPreferredSubtitleSearchLanguage(languageCode: String) {
        val clean = languageCode.trim().lowercase().ifBlank { "ar" }
        store.editAddons { prefs ->
            prefs[Keys.PREFERRED_SUBTITLE_LANG] = clean
        }
    }

    private fun decodeControlState(raw: String?): SonixAddonControlState {
        if (raw.isNullOrBlank()) return SonixAddonControlState()
        return runCatching {
            json.decodeFromString<SonixAddonControlState>(raw).normalized()
        }.getOrElse {
            SonixAddonControlState()
        }
    }

    private fun decodeAddons(
        raw: String?,
        controlState: SonixAddonControlState,
    ): List<StremioAddon> {
        if (raw.isNullOrBlank()) {
            return DefaultAddonsRegistry.ensureDefaults(DefaultAddonsRegistry.defaultAddons, controlState)
        }
        return runCatching {
            val parsed = json.decodeFromString<List<StremioAddon>>(raw)
            DefaultAddonsRegistry.ensureDefaults(parsed, controlState)
        }.getOrElse {
            DefaultAddonsRegistry.ensureDefaults(DefaultAddonsRegistry.defaultAddons, controlState)
        }
    }

    private fun decodeStyle(raw: String?): SubtitleStyleSettings {
        if (raw.isNullOrBlank()) return SubtitleStyleSettings()
        return runCatching {
            json.decodeFromString<SubtitleStyleSettings>(raw).normalized()
        }.getOrElse {
            SubtitleStyleSettings()
        }
    }
}

private suspend fun DataStore<Preferences>.editAddons(transform: (MutablePreferences) -> Unit) {
    this.updateData { prefs -> prefs.toMutablePreferences().also(transform) }
}
