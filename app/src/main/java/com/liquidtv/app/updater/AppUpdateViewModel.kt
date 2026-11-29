package com.liquidtv.app.updater

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.liquidtv.app.domain.repository.UserPreferencesRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

@HiltViewModel
class AppUpdateViewModel @Inject constructor(
    private val appUpdateManager: AppUpdateManager,
    private val userPreferencesRepository: UserPreferencesRepository,
) : ViewModel() {

    private val _updateState = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val updateState: StateFlow<UpdateState> = _updateState.asStateFlow()

    private var downloadedApkFile: File? = null
    private var downloadJob: Job? = null
    private var activeUpdateInfo: AppUpdateInfo? = null

    init {
        checkAutoUpdateOnLaunch()
    }

    private fun checkAutoUpdateOnLaunch() {
        viewModelScope.launch {
            val prefs = userPreferencesRepository.userPreferences.firstOrNull()
            if (prefs?.autoCheckUpdates == true) {
                val result = appUpdateManager.checkForUpdate()
                if (result.isSuccess) {
                    val info = result.getOrNull()
                    if (info != null) {
                        _updateState.value = UpdateState.Available(info)
                    }
                }
            }
        }
    }

    fun checkForUpdate(repoOverride: String? = null) {
        viewModelScope.launch {
            _updateState.value = UpdateState.Checking
            val result = appUpdateManager.checkForUpdate(repoOverride)
            if (result.isSuccess) {
                val info = result.getOrNull()
                if (info != null) {
                    _updateState.value = UpdateState.Available(info)
                } else {
                    _updateState.value = UpdateState.UpToDate
                }
            } else {
                val raw = result.exceptionOrNull()
                runCatching { android.util.Log.w("AppUpdateViewModel", "checkForUpdate failed", raw) }
                _updateState.value = UpdateState.Error("تعذّر التحقق من التحديثات حالياً، يرجى المحاولة لاحقاً.")
            }
        }
    }

    fun startDownload(updateInfo: AppUpdateInfo) {
        if (downloadJob?.isCompleted == false) return
        activeUpdateInfo = updateInfo
        lateinit var job: Job
        job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            _updateState.value = UpdateState.Downloading(0f, 0L, updateInfo.apkSize, updateInfo.isMandatory)
            try {
                val result = appUpdateManager.downloadUpdate(updateInfo) { progress, downloaded, total ->
                    _updateState.value = UpdateState.Downloading(progress, downloaded, total, updateInfo.isMandatory)
                }
                if (result.isSuccess) {
                    val file = result.getOrNull()!!
                    downloadedApkFile = file
                    _updateState.value = UpdateState.ReadyToInstall(file.absolutePath)
                    installCurrentUpdate()
                } else {
                    val raw = result.exceptionOrNull()
                    runCatching { android.util.Log.w("AppUpdateViewModel", "downloadUpdate failed", raw) }
                    _updateState.value = UpdateState.Error("فشل تحميل التحديث حالياً، يرجى المحاولة لاحقاً.")
                }
            } catch (cancelled: CancellationException) {
                _updateState.value = UpdateState.Idle
                throw cancelled
            } finally {
                if (downloadJob === job) {
                    downloadJob = null
                    activeUpdateInfo = null
                }
            }
        }
        downloadJob = job
        job.start()
    }

    fun cancelDownload() {
        if (activeUpdateInfo?.isMandatory == true) return
        downloadJob?.cancel()
        _updateState.value = UpdateState.Idle
    }

    fun installCurrentUpdate() {
        val file = downloadedApkFile ?: return
        val result = appUpdateManager.installUpdate(file)
        if (result.isFailure) {
            val raw = result.exceptionOrNull()
            runCatching { android.util.Log.w("AppUpdateViewModel", "installUpdate failed", raw) }
            val msg = raw?.message?.takeIf { !it.contains("HTTP", ignoreCase = true) && !it.contains("GitHub", ignoreCase = true) }
                ?: "فشل تثبيت التحديث"
            _updateState.value = UpdateState.Error(msg)
        }
    }

    fun dismiss() {
        val current = _updateState.value
        if (current is UpdateState.Available && current.info.isMandatory) return
        if (current is UpdateState.Downloading) {
            cancelDownload()
            return
        }
        _updateState.value = UpdateState.Idle
    }

    fun setGithubRepo(repo: String) {
        viewModelScope.launch {
            userPreferencesRepository.setGithubRepo(repo)
        }
    }
}
