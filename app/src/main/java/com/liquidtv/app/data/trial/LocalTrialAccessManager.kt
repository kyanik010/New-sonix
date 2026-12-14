package com.liquidtv.app.data.trial

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.liquidtv.app.domain.model.TrialClockPolicy
import com.liquidtv.app.domain.model.TrialState
import com.liquidtv.app.domain.repository.TrialAccessManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.inject.Inject
import javax.inject.Singleton

private val Context.trialDataStore: DataStore<Preferences> by preferencesDataStore(name = "sonix_trial_guard")

@Singleton
class LocalTrialAccessManager @Inject constructor(
    @ApplicationContext private val context: Context,
) : TrialAccessManager {

    private object Keys {
        val FIRST_INSTALL_MS = longPreferencesKey("first_install_ms")
        val LAST_SEEN_WALL_MS = longPreferencesKey("last_seen_wall_ms")
        val LAST_SEEN_ELAPSED_MS = longPreferencesKey("last_seen_elapsed_ms")
        val MAX_ACCUMULATED_ELAPSED_MS = longPreferencesKey("max_accumulated_elapsed_ms")
        val EXPIRED_LOCKED = booleanPreferencesKey("expired_locked")
        val TAMPER_LOCKED = booleanPreferencesKey("tamper_locked")
        val SIGNATURE = stringPreferencesKey("guard_signature")
    }

    private val mutex = Mutex()
    private val prefs by lazy {
        context.getSharedPreferences("sonix_trial_mirror", Context.MODE_PRIVATE)
    }
    private val markerFile: File
        get() = File(context.noBackupFilesDir, ".sonix_trial_stamp")

    private val _trialState = MutableStateFlow(TrialState())
    override val trialState: StateFlow<TrialState> = _trialState.asStateFlow()

    override suspend fun refreshTrialStatus(): TrialState = withContext(Dispatchers.IO) {
        mutex.withLock {
            val nowWall = System.currentTimeMillis()
            val nowElapsed = SystemClock.elapsedRealtime()
            val packageInstallTime = readPackageFirstInstallTime()

            val dsRecord = readDataStoreRecord()
            val spRecord = readSharedPrefsRecord()
            val fileRecord = readFileRecord()

            // Pick the strictest (earliest install / highest elapsed / any expired or tampered) valid record.
            val mergedExisting = mergeRecords(
                listOfNotNull(dsRecord.record, spRecord.record, fileRecord.record),
            )
            val integrityBroken = dsRecord.tampered || spRecord.tampered || fileRecord.tampered

            val evaluated = TrialClockPolicy.evaluate(
                existing = mergedExisting?.let {
                    if (integrityBroken) it.copy(tamperLocked = true, expiredLocked = true) else it
                },
                nowWallMs = nowWall,
                nowElapsedMs = nowElapsed,
                packageFirstInstallMs = packageInstallTime,
            )

            val recordToPersist = if (integrityBroken) {
                evaluated.updatedRecord.copy(tamperLocked = true, expiredLocked = true)
            } else {
                evaluated.updatedRecord
            }
            val finalState = TrialClockPolicy.toTrialState(recordToPersist, nowWall)

            persistAllStores(recordToPersist)
            _trialState.value = finalState
            finalState
        }
    }

    private data class ReadResult(
        val record: TrialClockPolicy.PersistedRecord? = null,
        val tampered: Boolean = false,
    )

    private suspend fun readDataStoreRecord(): ReadResult {
        val data = context.trialDataStore.data
            .catch { e -> if (e is IOException) emit(emptyPreferences()) else throw e }
            .first()
        val firstInstall = data[Keys.FIRST_INSTALL_MS] ?: return ReadResult()
        val record = TrialClockPolicy.PersistedRecord(
            firstInstallMs = firstInstall,
            lastSeenWallMs = data[Keys.LAST_SEEN_WALL_MS] ?: 0L,
            lastSeenElapsedMs = data[Keys.LAST_SEEN_ELAPSED_MS] ?: 0L,
            maxAccumulatedElapsedMs = data[Keys.MAX_ACCUMULATED_ELAPSED_MS] ?: 0L,
            expiredLocked = data[Keys.EXPIRED_LOCKED] ?: false,
            tamperLocked = data[Keys.TAMPER_LOCKED] ?: false,
        )
        val sig = data[Keys.SIGNATURE].orEmpty()
        return if (verifySignature(record, sig)) {
            ReadResult(record = record)
        } else {
            ReadResult(record = record.copy(expiredLocked = true, tamperLocked = true), tampered = true)
        }
    }

    private fun readSharedPrefsRecord(): ReadResult {
        if (!prefs.contains(KEY_FIRST_INSTALL)) return ReadResult()
        val record = TrialClockPolicy.PersistedRecord(
            firstInstallMs = prefs.getLong(KEY_FIRST_INSTALL, 0L),
            lastSeenWallMs = prefs.getLong(KEY_LAST_WALL, 0L),
            lastSeenElapsedMs = prefs.getLong(KEY_LAST_ELAPSED, 0L),
            maxAccumulatedElapsedMs = prefs.getLong(KEY_ACCUMULATED, 0L),
            expiredLocked = prefs.getBoolean(KEY_EXPIRED, false),
            tamperLocked = prefs.getBoolean(KEY_TAMPERED, false),
        )
        val sig = prefs.getString(KEY_SIGNATURE, "").orEmpty()
        return if (verifySignature(record, sig)) {
            ReadResult(record = record)
        } else {
            ReadResult(record = record.copy(expiredLocked = true, tamperLocked = true), tampered = true)
        }
    }

    private fun readFileRecord(): ReadResult {
        val file = markerFile
        if (!file.isFile || file.length() <= 0L) return ReadResult()
        val line = runCatching { file.readText(StandardCharsets.UTF_8).trim() }.getOrNull().orEmpty()
        if (line.isBlank()) return ReadResult()
        val parts = line.split("|")
        if (parts.size != 7) {
            return ReadResult(tampered = true)
        }
        val firstInstall = parts[0].toLongOrNull() ?: return ReadResult(tampered = true)
        val lastWall = parts[1].toLongOrNull() ?: return ReadResult(tampered = true)
        val lastElapsed = parts[2].toLongOrNull() ?: return ReadResult(tampered = true)
        val acc = parts[3].toLongOrNull() ?: return ReadResult(tampered = true)
        val expired = parts[4].toBooleanStrictOrNull() ?: return ReadResult(tampered = true)
        val tampered = parts[5].toBooleanStrictOrNull() ?: return ReadResult(tampered = true)
        val sig = parts[6]
        val record = TrialClockPolicy.PersistedRecord(
            firstInstallMs = firstInstall,
            lastSeenWallMs = lastWall,
            lastSeenElapsedMs = lastElapsed,
            maxAccumulatedElapsedMs = acc,
            expiredLocked = expired,
            tamperLocked = tampered,
        )
        return if (verifySignature(record, sig)) {
            ReadResult(record = record)
        } else {
            ReadResult(record = record.copy(expiredLocked = true, tamperLocked = true), tampered = true)
        }
    }

    private suspend fun persistAllStores(record: TrialClockPolicy.PersistedRecord) {
        val sig = sign(record)
        runCatching {
            context.trialDataStore.edit { mutable ->
                mutable[Keys.FIRST_INSTALL_MS] = record.firstInstallMs
                mutable[Keys.LAST_SEEN_WALL_MS] = record.lastSeenWallMs
                mutable[Keys.LAST_SEEN_ELAPSED_MS] = record.lastSeenElapsedMs
                mutable[Keys.MAX_ACCUMULATED_ELAPSED_MS] = record.maxAccumulatedElapsedMs
                mutable[Keys.EXPIRED_LOCKED] = record.expiredLocked
                mutable[Keys.TAMPER_LOCKED] = record.tamperLocked
                mutable[Keys.SIGNATURE] = sig
            }
        }
        runCatching {
            prefs.edit()
                .putLong(KEY_FIRST_INSTALL, record.firstInstallMs)
                .putLong(KEY_LAST_WALL, record.lastSeenWallMs)
                .putLong(KEY_LAST_ELAPSED, record.lastSeenElapsedMs)
                .putLong(KEY_ACCUMULATED, record.maxAccumulatedElapsedMs)
                .putBoolean(KEY_EXPIRED, record.expiredLocked)
                .putBoolean(KEY_TAMPERED, record.tamperLocked)
                .putString(KEY_SIGNATURE, sig)
                .apply()
        }
        runCatching {
            val parent = markerFile.parentFile
            if (parent != null && !parent.exists()) parent.mkdirs()
            val payload = listOf(
                record.firstInstallMs,
                record.lastSeenWallMs,
                record.lastSeenElapsedMs,
                record.maxAccumulatedElapsedMs,
                record.expiredLocked,
                record.tamperLocked,
                sig,
            ).joinToString("|")
            markerFile.writeText(payload, StandardCharsets.UTF_8)
        }
    }

    private fun mergeRecords(records: List<TrialClockPolicy.PersistedRecord>): TrialClockPolicy.PersistedRecord? {
        if (records.isEmpty()) return null
        val earliestInstall = records.mapNotNull { it.firstInstallMs.takeIf { v -> v > 0L } }.minOrNull() ?: 0L
        val latestWall = records.maxOf { it.lastSeenWallMs }
        val maxElapsed = records.maxOf { it.lastSeenElapsedMs }
        val maxAccumulated = records.maxOf { it.maxAccumulatedElapsedMs }
        val expiredLocked = records.any { it.expiredLocked }
        val tamperLocked = records.any { it.tamperLocked }
        return TrialClockPolicy.PersistedRecord(
            firstInstallMs = earliestInstall,
            lastSeenWallMs = latestWall,
            lastSeenElapsedMs = maxElapsed,
            maxAccumulatedElapsedMs = maxAccumulated,
            expiredLocked = expiredLocked,
            tamperLocked = tamperLocked,
        )
    }

    @Suppress("DEPRECATION")
    private fun readPackageFirstInstallTime(): Long {
        return runCatching {
            val pm = context.packageManager
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0L))
            } else {
                pm.getPackageInfo(context.packageName, 0)
            }
            info.firstInstallTime
        }.getOrDefault(0L)
    }

    private fun sign(record: TrialClockPolicy.PersistedRecord): String {
        val raw = "${context.packageName}:${record.firstInstallMs}:${record.lastSeenWallMs}:" +
            "${record.lastSeenElapsedMs}:${record.maxAccumulatedElapsedMs}:" +
            "${record.expiredLocked}:${record.tamperLocked}"
        val keyBytes = ("${context.packageName}|sonix_trial_20d_integrity_v1")
            .toByteArray(StandardCharsets.UTF_8)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(keyBytes, "HmacSHA256"))
        return mac.doFinal(raw.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    private fun verifySignature(record: TrialClockPolicy.PersistedRecord, actualHex: String): Boolean {
        if (actualHex.isBlank()) return false
        val expectedHex = sign(record)
        if (expectedHex.length != actualHex.length) return false
        var diff = 0
        for (i in expectedHex.indices) {
            diff = diff or (expectedHex[i].code xor actualHex[i].code)
        }
        return diff == 0
    }

    private companion object {
        const val KEY_FIRST_INSTALL = "first_install_ms"
        const val KEY_LAST_WALL = "last_seen_wall_ms"
        const val KEY_LAST_ELAPSED = "last_seen_elapsed_ms"
        const val KEY_ACCUMULATED = "max_accumulated_elapsed_ms"
        const val KEY_EXPIRED = "expired_locked"
        const val KEY_TAMPERED = "tamper_locked"
        const val KEY_SIGNATURE = "guard_signature"
    }
}
