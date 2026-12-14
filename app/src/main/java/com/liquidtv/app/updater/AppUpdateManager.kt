package com.liquidtv.app.updater

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import com.liquidtv.app.BuildConfig
import com.liquidtv.app.domain.repository.SonixControlRepository
import com.liquidtv.app.domain.repository.UserPreferencesRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AppUpdateManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val okHttpClient: OkHttpClient,
    private val userPreferencesRepository: UserPreferencesRepository,
    @Suppress("unused") private val sonixControlRepository: SonixControlRepository? = null,
) {

    suspend fun checkForUpdate(repoOverride: String? = null): Result<AppUpdateInfo?> = withContext(Dispatchers.IO) {
        try {
            val userPrefs = userPreferencesRepository.userPreferences.firstOrNull()
            val rawRepo = repoOverride ?: userPrefs?.githubRepo ?: DEFAULT_REPO
            val repo = normalizeRepo(rawRepo)

            if (!isValidRepoFormat(repo)) {
                return@withContext Result.failure(IllegalArgumentException("تعذّر التحقق من إعدادات التحديثات"))
            }

            // Isolated Trial update channel: ONLY Trail-only/version.json and releases tagged trial-v* / trail-*.
            // Never query default release endpoints, base branches, or the control panel.
            val releaseResult = checkGithubTrialReleasesApi(repo)
            val jsonResult = checkRawTrialVersionJson(repo)

            val bestCandidate = pickBestCandidate(
                releaseInfo = releaseResult.getOrNull(),
                jsonInfo = jsonResult.getOrNull(),
            )
            if (bestCandidate != null) {
                val newerByCode = bestCandidate.versionCode != null && bestCandidate.versionCode > BuildConfig.VERSION_CODE
                return@withContext if (isNewer(bestCandidate.versionName, BuildConfig.VERSION_NAME) || newerByCode) {
                    Result.success(bestCandidate)
                } else {
                    Result.success(null)
                }
            }

            if (releaseResult.isFailure && jsonResult.isFailure) {
                return@withContext Result.failure(
                    releaseResult.exceptionOrNull()
                        ?: jsonResult.exceptionOrNull()
                        ?: Exception("تعذّر التحقق من وجود تحديثات للنسخة التجريبية"),
                )
            }

            Result.success(null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun pickBestCandidate(
        releaseInfo: AppUpdateInfo?,
        jsonInfo: AppUpdateInfo?,
    ): AppUpdateInfo? {
        if (releaseInfo == null) return jsonInfo
        if (jsonInfo == null) return releaseInfo
        return if (isNewer(jsonInfo.versionName, releaseInfo.versionName)) {
            jsonInfo
        } else {
            releaseInfo
        }
    }

    private fun checkGithubTrialReleasesApi(repo: String): Result<AppUpdateInfo?> {
        val url = "https://api.github.com/repos/$repo/releases?per_page=15"
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/vnd.github.v3+json")
            .header("User-Agent", "SONIX-Trial/${BuildConfig.VERSION_NAME}")
            .build()

        return try {
            okHttpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    runCatching { android.util.Log.w("AppUpdateManager", "Trial release check returned ${response.code}") }
                    return Result.failure(Exception("تعذّر التحقق من توفر تحديثات للنسخة التجريبية حالياً"))
                }

                val body = response.body?.string() ?: return Result.failure(Exception("استجابة التحديثات غير مكتملة"))
                Result.success(selectLatestTrialGithubRelease(body))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun checkRawTrialVersionJson(repo: String): Result<AppUpdateInfo?> {
        val url = "https://raw.githubusercontent.com/$repo/$TRIAL_BRANCH/version.json"
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "SONIX-Trial/${BuildConfig.VERSION_NAME}")
            .build()

        return try {
            okHttpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return Result.failure(Exception("لا توجد تحديثات جديدة متاحة للنسخة التجريبية حالياً"))
                }
                val body = response.body?.string()
                    ?: return Result.failure(Exception("استجابة التحديثات غير مكتملة"))
                val parsed = parseTrialVersionJson(body)
                    ?: return Result.failure(Exception("بيانات قناة التحديث التجريبية غير صالحة"))
                Result.success(parsed)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    @OptIn(InternalCoroutinesApi::class)
    suspend fun downloadUpdate(
        updateInfo: AppUpdateInfo,
        onProgress: (Float, Long, Long) -> Unit,
    ): Result<File> = withContext(Dispatchers.IO) {
        if (!isTrustedUpdateDownloadUrl(updateInfo, updateInfo.apkDownloadUrl)) {
            return@withContext Result.failure(SecurityException("Blocked untrusted trial APK download URL"))
        }

        val updateDir = File(context.cacheDir, "updates").apply { if (!exists()) mkdirs() }
        val safeVersion = updateInfo.versionName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val tempFile = File(updateDir, "sonix-trial-v$safeVersion.apk.tmp")
        val apkFile = File(updateDir, "sonix-trial-v$safeVersion.apk")

        updateDir.listFiles()?.forEach { existing ->
            if (existing.name.endsWith(".apk") || existing.name.endsWith(".apk.tmp")) {
                existing.delete()
            }
        }

        val coroutineContext = currentCoroutineContext()
        var activeCall: okhttp3.Call? = null
        val cancellationHandle = coroutineContext.job.invokeOnCompletion(onCancelling = true) { cause ->
            if (cause is CancellationException) activeCall?.cancel()
        }

        try {
            coroutineContext.ensureActive()
            if (tempFile.exists()) tempFile.delete()
            if (apkFile.exists()) apkFile.delete()

            val request = Request.Builder()
                .url(updateInfo.apkDownloadUrl)
                .header("User-Agent", "SONIX-Trial/${BuildConfig.VERSION_NAME}")
                .build()

            val call = okHttpClient.newCall(request).also { activeCall = it }
            coroutineContext.ensureActive()
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(Exception("تعذّر تنزيل ملف التحديث من الخادم"))
                }

                val finalUrl = response.request.url.toString()
                if (!isTrustedUpdateDownloadUrl(updateInfo, finalUrl)) {
                    return@withContext Result.failure(SecurityException("Blocked redirect to untrusted download host"))
                }

                val body = response.body ?: return@withContext Result.failure(Exception("Empty download response body"))
                val totalBytes = if (updateInfo.apkSize > 0) updateInfo.apkSize else body.contentLength()
                val digest = MessageDigest.getInstance("SHA-256")

                body.byteStream().use { input ->
                    FileOutputStream(tempFile).use { output ->
                        val buffer = ByteArray(8 * 1024)
                        var bytesRead: Int
                        var downloadedBytes = 0L

                        while (true) {
                            coroutineContext.ensureActive()
                            bytesRead = input.read(buffer)
                            if (bytesRead == -1) break
                            output.write(buffer, 0, bytesRead)
                            digest.update(buffer, 0, bytesRead)
                            downloadedBytes += bytesRead
                            val progress = if (totalBytes > 0) {
                                (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                            } else 0f
                            onProgress(progress, downloadedBytes, totalBytes)
                        }
                        output.flush()
                    }
                }

                if (!tempFile.exists() || tempFile.length() == 0L) {
                    tempFile.delete()
                    return@withContext Result.failure(Exception("Downloaded APK file is empty"))
                }

                updateInfo.sha256?.takeIf { it.isNotBlank() }?.let { expected ->
                    val actual = digest.digest().joinToString("") { "%02x".format(it) }
                    if (!actual.equals(expected.trim(), ignoreCase = true)) {
                        tempFile.delete()
                        return@withContext Result.failure(SecurityException("Downloaded APK checksum mismatch"))
                    }
                }
            }

            val verifyError = verifyApkFile(tempFile)
            if (verifyError != null) {
                tempFile.delete()
                return@withContext Result.failure(SecurityException(verifyError))
            }

            if (!tempFile.renameTo(apkFile)) {
                tempFile.copyTo(apkFile, overwrite = true)
                tempFile.delete()
            }

            Result.success(apkFile)
        } catch (e: CancellationException) {
            activeCall?.cancel()
            tempFile.delete()
            throw e
        } catch (e: Exception) {
            tempFile.delete()
            Result.failure(e)
        } finally {
            cancellationHandle.dispose()
            activeCall?.cancel()
        }
    }

    @Suppress("DEPRECATION")
    private fun verifyApkFile(apkFile: File): String? {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }

        val archiveInfo: PackageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            pm.getPackageArchiveInfo(apkFile.absolutePath, flags)
        } ?: return "Downloaded file is not a valid Android APK package"

        if (archiveInfo.packageName != context.packageName) {
            return "APK package ID mismatch (${archiveInfo.packageName})"
        }

        val archiveVersionCode = PackageInfoCompat.getLongVersionCode(archiveInfo)
        val installedInfo: PackageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            pm.getPackageInfo(context.packageName, flags)
        }
        val installedVersionCode = PackageInfoCompat.getLongVersionCode(installedInfo)
        if (archiveVersionCode < installedVersionCode) {
            return "Update APK version ($archiveVersionCode) is older than installed version ($installedVersionCode)"
        }

        val installedCerts = extractCertDigests(installedInfo)
        val archiveCerts = extractCertDigests(archiveInfo)
        if (installedCerts.isNotEmpty() && (archiveCerts.isEmpty() || archiveCerts.intersect(installedCerts).isEmpty())) {
            return "Update APK signing certificate does not match installed app signature"
        }

        return null
    }

    @Suppress("DEPRECATION")
    private fun extractCertDigests(info: PackageInfo): Set<String> {
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners
                ?: info.signingInfo?.signingCertificateHistory
        } else {
            info.signatures
        } ?: return emptySet()

        val md = MessageDigest.getInstance("SHA-256")
        return signatures.map { sig ->
            md.reset()
            md.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    fun canRequestPackageInstalls(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    fun installUpdate(apkFile: File): Result<Unit> {
        return try {
            if (!apkFile.exists()) {
                return Result.failure(Exception("ملف التحديث غير موجود على الجهاز"))
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
                val settingsIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}"),
                ).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
                context.startActivity(settingsIntent)
                return Result.failure(IllegalStateException("يرجى السماح بصلاحية تثبيت التطبيقات من مصادر غير معروفة لتطبيق SONIX IPTV ثم اضغط تثبيت مجدداً."))
            }

            val apkUri: Uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile,
            )

            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION
            }

            context.startActivity(installIntent)
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun sanitizeRepo(input: String): String {
        return input.trim()
            .removePrefix("https://github.com/")
            .removePrefix("http://github.com/")
            .removePrefix("github.com/")
            .removeSuffix(".git")
            .trim('/')
    }

    private fun normalizeRepo(input: String): String {
        val sanitized = sanitizeRepo(input)
        return if (sanitized.equals(LEGACY_REPO, ignoreCase = true)) DEFAULT_REPO else sanitized
    }

    private fun isValidRepoFormat(repo: String): Boolean {
        return Regex("^[a-zA-Z0-9._-]+/[a-zA-Z0-9._-]+$").matches(repo)
    }

    fun isTrustedUpdateDownloadUrl(updateInfo: AppUpdateInfo, rawUrl: String): Boolean {
        if (!updateInfo.channel.equals(TRIAL_CHANNEL, ignoreCase = true)) {
            return false
        }
        return isTrialApkDownloadUrl(rawUrl)
    }

    fun isTrustedGithubDownloadUrl(rawUrl: String): Boolean = isTrialApkDownloadUrl(rawUrl)

    fun isNewer(remoteVersion: String, currentVersion: String): Boolean =
        isNewerVersion(remoteVersion, currentVersion)

    companion object {
        const val DEFAULT_REPO = "kyanik010/New-sonix"
        const val TRIAL_BRANCH = "Trail-only"
        const val TRIAL_CHANNEL = "trial"
        private const val LEGACY_REPO = "kyanik010/LiquidTV"

        internal fun isTrialReleaseTag(tagName: String): Boolean {
            val lower = tagName.trim().lowercase()
            return lower.startsWith("trial-v") ||
                lower.startsWith("trial-") ||
                lower.startsWith("trail-")
        }

        internal fun extractVersionFromTrialTag(tagName: String): String {
            var cleaned = tagName.trim()
            val prefixes = listOf("trial-v", "trial-", "trail-v", "trail-", "v")
            for (prefix in prefixes) {
                if (cleaned.startsWith(prefix, ignoreCase = true)) {
                    cleaned = cleaned.substring(prefix.length)
                    break
                }
            }
            return cleaned.removePrefix("v").removePrefix("V").trim()
        }

        internal fun isTrialApkDownloadUrl(rawUrl: String): Boolean {
            val uri = try {
                URI(rawUrl.trim())
            } catch (_: Exception) {
                return false
            }
            val scheme = uri.scheme?.lowercase() ?: return false
            val host = uri.host?.lowercase() ?: return false
            if (scheme != "https") return false

            val trustedHost = host == "github.com" ||
                host == "api.github.com" ||
                host == "raw.githubusercontent.com" ||
                host == "objects.githubusercontent.com" ||
                host == "release-assets.githubusercontent.com" ||
                host == "github-releases.githubusercontent.com" ||
                host.endsWith(".githubusercontent.com")
            if (!trustedHost) return false

            val path = uri.path.orEmpty()
            val marker = "/releases/download/"
            val idx = path.indexOf(marker, ignoreCase = true)
            if (idx >= 0) {
                val remainder = path.substring(idx + marker.length)
                val tagSegment = remainder.substringBefore('/').trim()
                if (!isTrialReleaseTag(tagSegment)) {
                    return false
                }
            }
            return true
        }

        private val updateJson = Json { ignoreUnknownKeys = true }

        private fun JsonObject.str(key: String): String? =
            this[key]?.let { el ->
                runCatching { el.jsonPrimitive.contentOrNull }.getOrNull()
            }

        private fun JsonObject.intVal(key: String): Int? =
            this[key]?.let { el ->
                runCatching { el.jsonPrimitive.intOrNull }.getOrNull()
            }

        private fun JsonObject.longVal(key: String): Long? =
            this[key]?.let { el ->
                runCatching { el.jsonPrimitive.longOrNull }.getOrNull()
            }

        private fun JsonObject.boolVal(key: String): Boolean? =
            this[key]?.let { el ->
                runCatching { el.jsonPrimitive.booleanOrNull }.getOrNull()
            }

        internal fun parseTrialVersionJson(body: String): AppUpdateInfo? {
            val json = try {
                updateJson.parseToJsonElement(body).jsonObject
            } catch (_: Exception) {
                return null
            }
            val channel = json.str("channel").orEmpty().trim()
            if (!channel.equals(TRIAL_CHANNEL, ignoreCase = true)) {
                return null
            }
            val versionName = json.str("versionName").orEmpty()
                .removePrefix("v")
                .removePrefix("V")
                .trim()
            val apkUrl = json.str("apkUrl").orEmpty().trim()
            val sha256 = json.str("sha256").orEmpty().trim().takeIf { it.isNotBlank() }
            if (versionName.isBlank() || !isTrialApkDownloadUrl(apkUrl)) {
                return null
            }
            return AppUpdateInfo(
                versionName = versionName,
                versionCode = json.intVal("versionCode")?.takeIf { it > 0 },
                releaseTitle = json.str("releaseTitle")?.takeIf { it.isNotBlank() } ?: "SONIX Trial $versionName",
                releaseNotes = json.str("changelog") ?: json.str("releaseNotes").orEmpty(),
                apkDownloadUrl = apkUrl,
                apkSize = json.longVal("apkSize") ?: 0L,
                sha256 = sha256,
                source = "github-trial-json",
                channel = TRIAL_CHANNEL,
            )
        }

        internal fun selectLatestTrialGithubRelease(body: String): AppUpdateInfo? {
            val releases: JsonArray = try {
                updateJson.parseToJsonElement(body).jsonArray
            } catch (_: Exception) {
                return null
            }
            var best: AppUpdateInfo? = null
            for (element in releases) {
                val release = runCatching { element.jsonObject }.getOrNull() ?: continue
                if (release.boolVal("draft") == true) continue
                val rawTag = release.str("tag_name").orEmpty().trim()
                if (!isTrialReleaseTag(rawTag)) continue

                val versionName = extractVersionFromTrialTag(rawTag)
                if (versionName.isBlank()) continue

                val assets = release["assets"]?.let { runCatching { it.jsonArray }.getOrNull() } ?: continue
                var apkUrl: String? = null
                var apkSize = 0L
                for (assetEl in assets) {
                    val asset = runCatching { assetEl.jsonObject }.getOrNull() ?: continue
                    val name = asset.str("name").orEmpty()
                    if (name.endsWith(".apk", ignoreCase = true)) {
                        val candidate = asset.str("browser_download_url").orEmpty().trim()
                        if (isTrialApkDownloadUrl(candidate)) {
                            apkUrl = candidate
                            apkSize = asset.longVal("size") ?: 0L
                            break
                        }
                    }
                }
                if (apkUrl.isNullOrBlank()) continue

                val candidateInfo = AppUpdateInfo(
                    versionName = versionName,
                    releaseTitle = release.str("name")?.takeIf { it.isNotBlank() } ?: "SONIX Trial $versionName",
                    releaseNotes = release.str("body").orEmpty(),
                    apkDownloadUrl = apkUrl,
                    apkSize = apkSize,
                    publishedAt = release.str("published_at")?.takeIf { it.isNotBlank() },
                    source = "github-trial-release",
                    channel = TRIAL_CHANNEL,
                )
                if (best == null || isNewerVersion(candidateInfo.versionName, best.versionName)) {
                    best = candidateInfo
                }
            }
            return best
        }

        internal fun isNewerVersion(remoteVersion: String, currentVersion: String): Boolean {
            val remote = parseSemVer(remoteVersion) ?: return false
            val current = parseSemVer(currentVersion) ?: return false

            val maxCore = maxOf(remote.core.size, current.core.size)
            for (i in 0 until maxCore) {
                val r = remote.core.getOrElse(i) { 0 }
                val c = current.core.getOrElse(i) { 0 }
                if (r > c) return true
                if (r < c) return false
            }

            if (remote.prerelease.isEmpty() && current.prerelease.isNotEmpty()) return true
            if (remote.prerelease.isNotEmpty() && current.prerelease.isEmpty()) return false
            if (remote.prerelease.isEmpty() && current.prerelease.isEmpty()) return false

            val maxPre = maxOf(remote.prerelease.size, current.prerelease.size)
            for (i in 0 until maxPre) {
                val r = remote.prerelease.getOrNull(i) ?: return false
                val c = current.prerelease.getOrNull(i) ?: return true
                val rNum = r.toIntOrNull()
                val cNum = c.toIntOrNull()
                val cmp = when {
                    rNum != null && cNum != null -> rNum.compareTo(cNum)
                    rNum != null -> -1
                    cNum != null -> 1
                    else -> r.compareTo(c, ignoreCase = true)
                }
                if (cmp != 0) return cmp > 0
            }
            return false
        }

        private data class SemVer(
            val core: List<Int>,
            val prerelease: List<String>,
        )

        private fun parseSemVer(raw: String): SemVer? {
            val clean = raw.trim().removePrefix("v").removePrefix("V").substringBefore('+')
            if (clean.isEmpty()) return null
            val dashIndex = clean.indexOf('-')
            val coreStr = if (dashIndex >= 0) clean.substring(0, dashIndex) else clean
            val preStr = if (dashIndex >= 0) clean.substring(dashIndex + 1) else ""

            val core = coreStr.split('.').map { it.toIntOrNull() ?: return null }
            val pre = if (preStr.isBlank()) emptyList() else preStr.split('.', '-').filter { it.isNotBlank() }
            return SemVer(core, pre)
        }
    }
}
