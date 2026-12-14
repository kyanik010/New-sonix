package com.liquidtv.app.data.sonix

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import com.liquidtv.app.data.security.CredentialCrypto
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

private val Context.sonixDeviceStore: DataStore<Preferences> by preferencesDataStore(name = "sonix_control_device")

/**
 * Standalone Trial edition: hardware device identification, device tokens,
 * and control-panel snapshots are permanently disabled. Any pre-existing local
 * panel state from older installs is cleared safely without touching manual IPTV playlists.
 */
@Singleton
class SonixDeviceIdentityStore @Inject constructor(
    @ApplicationContext private val context: Context,
    @Suppress("UNUSED_PARAMETER") private val crypto: CredentialCrypto,
) {
    suspend fun getOrCreateDeviceUid(): String = ""

    suspend fun getDeviceToken(): String? = null

    suspend fun saveDeviceToken(@Suppress("UNUSED_PARAMETER") rawToken: String) = Unit

    suspend fun clearDeviceToken() {
        clearAllLegacyData()
    }

    suspend fun loadCachedSnapshot(): SonixSyncSnapshot? = null

    suspend fun saveCachedSnapshot(@Suppress("UNUSED_PARAMETER") snapshot: SonixSyncSnapshot) = Unit

    suspend fun clearAllLegacyData() {
        runCatching {
            context.sonixDeviceStore.edit { mutable ->
                mutable.clear()
            }
        }
    }
}
