package com.liquidtv.app

import com.liquidtv.app.data.sonix.OfflineTrialSonixControlApi
import com.liquidtv.app.data.sonix.SonixApiResult
import com.liquidtv.app.domain.model.AudioBrandFilter
import com.liquidtv.app.domain.model.ExternalAudioUiState
import com.liquidtv.app.domain.model.TrialConstants
import com.liquidtv.app.ui.theme.AppThemeCatalog
import com.liquidtv.app.updater.AppUpdateManager
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class TrialFeatureLocksTest {

    @Test
    fun `themes catalog exposes all 10 visual themes while restricting active selection to 2 trial themes`() {
        assertEquals(10, AppThemeCatalog.allThemes.size)
        assertEquals(setOf("royal-navy", "emerald-palace"), AppThemeCatalog.ALLOWED_TRIAL_THEME_IDS)

        assertTrue(AppThemeCatalog.isAllowed("royal-navy"))
        assertTrue(AppThemeCatalog.isAllowed("emerald-palace"))
        assertEquals("royal-navy", AppThemeCatalog.resolve("royal-navy").id)
        assertEquals("emerald-palace", AppThemeCatalog.resolve("emerald-palace").id)

        val lockedThemes = AppThemeCatalog.allThemes.filter { it.id !in AppThemeCatalog.ALLOWED_TRIAL_THEME_IDS }
        assertEquals(8, lockedThemes.size)
        for (locked in lockedThemes) {
            assertFalse("Locked theme ${locked.id} must not be allowed", AppThemeCatalog.isAllowed(locked.id))
            assertEquals(AppThemeCatalog.DEFAULT_THEME_ID, AppThemeCatalog.resolve(locked.id).id)
        }
        assertEquals(AppThemeCatalog.DEFAULT_THEME_ID, AppThemeCatalog.resolve(null).id)
        assertEquals(AppThemeCatalog.DEFAULT_THEME_ID, AppThemeCatalog.resolve("nonexistent").id)
    }

    @Test
    fun `trial update channel rejects main version metadata and accepts trial channel only`() {
        assertEquals("Trail-only", AppUpdateManager.TRIAL_BRANCH)

        val missingChannelJson = """
            {
              "versionName": "1.2.0",
              "versionCode": 9,
              "apkUrl": "https://github.com/kyanik010/New-sonix/releases/download/trial-v1.2.0/app-release.apk"
            }
        """.trimIndent()
        assertNull(AppUpdateManager.parseTrialVersionJson(missingChannelJson))

        val stableChannelJson = """
            {
              "channel": "stable",
              "versionName": "1.2.0",
              "versionCode": 9,
              "apkUrl": "https://github.com/kyanik010/New-sonix/releases/download/trial-v1.2.0/app-release.apk"
            }
        """.trimIndent()
        assertNull(AppUpdateManager.parseTrialVersionJson(stableChannelJson))

        val trialChannelButMainReleaseApkJson = """
            {
              "channel": "trial",
              "versionName": "1.2.0",
              "versionCode": 9,
              "apkUrl": "https://github.com/kyanik010/New-sonix/releases/download/v1.2.0/app-release.apk"
            }
        """.trimIndent()
        assertNull(AppUpdateManager.parseTrialVersionJson(trialChannelButMainReleaseApkJson))

        val validTrialJson = """
            {
              "channel": "trial",
              "versionName": "1.2.0",
              "versionCode": 9,
              "releaseTitle": "SONIX IPTV Trial v1.2.0",
              "changelog": "Trial update",
              "apkUrl": "https://github.com/kyanik010/New-sonix/releases/download/trial-v1.2.0/app-release.apk"
            }
        """.trimIndent()
        val parsed = AppUpdateManager.parseTrialVersionJson(validTrialJson)
        assertNotNull(parsed)
        assertEquals("trial", parsed?.channel)
        assertEquals("1.2.0", parsed?.versionName)
    }

    @Test
    fun `trial github release selector ignores base v-tags and picks highest trial tag`() {
        val apiPayload = """
            [
              {
                "tag_name": "v2.0.0",
                "draft": false,
                "name": "Main Release",
                "assets": [
                  { "name": "app-release.apk", "browser_download_url": "https://github.com/kyanik010/New-sonix/releases/download/v2.0.0/app-release.apk", "size": 1000 }
                ]
              },
              {
                "tag_name": "trial-v1.1.4",
                "draft": false,
                "name": "Trial 1.1.4",
                "assets": [
                  { "name": "app-release.apk", "browser_download_url": "https://github.com/kyanik010/New-sonix/releases/download/trial-v1.1.4/app-release.apk", "size": 2000 }
                ]
              },
              {
                "tag_name": "trial-v1.1.5",
                "draft": false,
                "name": "Trial 1.1.5",
                "assets": [
                  { "name": "app-release.apk", "browser_download_url": "https://github.com/kyanik010/New-sonix/releases/download/trial-v1.1.5/app-release.apk", "size": 2500 }
                ]
              },
              {
                "tag_name": "trial-v1.9.0",
                "draft": true,
                "name": "Draft Trial",
                "assets": [
                  { "name": "app-release.apk", "browser_download_url": "https://github.com/kyanik010/New-sonix/releases/download/trial-v1.9.0/app-release.apk", "size": 3000 }
                ]
              }
            ]
        """.trimIndent()

        val selected = AppUpdateManager.selectLatestTrialGithubRelease(apiPayload)
        assertNotNull(selected)
        assertEquals("1.1.5", selected?.versionName)
        assertEquals("trial", selected?.channel)
    }

    @Test
    fun `external audio preserves all 3 UI pills while defaulting to Audio Addons`() {
        assertEquals(
            listOf(AudioBrandFilter.AUDIO_ADDONS, AudioBrandFilter.BEIN_SPORTS, AudioBrandFilter.ALWAN),
            AudioBrandFilter.uiTabs,
        )
        assertEquals(AudioBrandFilter.AUDIO_ADDONS, ExternalAudioUiState().selectedBrandFilter)
    }

    @Test
    fun `offline trial control api always refuses control requests`() = runTest {
        val api = OfflineTrialSonixControlApi()
        val result = api.callAction("sync", JsonObject(emptyMap()), null)
        assertTrue(result is SonixApiResult.Failure)
    }

    @Test
    fun `trial constants and BuildConfig contain exact Arabic strings and zero control secrets`() {
        assertEquals("تتوفر فقط لمشتركين بريميوم", TrialConstants.PREMIUM_CUSTOM_SERVERS_LOCK_MESSAGE)
        assertEquals("لمشتركي بريميوم فقط", TrialConstants.PREMIUM_FEATURE_LOCK_MESSAGE)
        assertEquals("انتهت فترتك التجريبية", TrialConstants.TRIAL_EXPIRED_TITLE)
        assertEquals("للاشتراك والتجديد تواصل معنا", TrialConstants.TRIAL_EXPIRED_SUBTITLE)
        assertEquals("+966548295936", TrialConstants.WHATSAPP_DISPLAY_NUMBER)
        assertEquals("https://wa.me/966548295936", TrialConstants.WHATSAPP_SUPPORT_URL)

        val fieldNames = BuildConfig::class.java.fields.map { it.name }
        assertFalse(fieldNames.any { it.contains("SONIX_SUPABASE", ignoreCase = true) })
        assertFalse(fieldNames.any { it.contains("SONIX_CONTROL", ignoreCase = true) })

        val versionJsonFile = listOf(
            File("version.json"),
            File("../version.json"),
        ).firstOrNull { it.exists() }
        assertNotNull("version.json should exist in repository root", versionJsonFile)
        val parsedRootVersion = AppUpdateManager.parseTrialVersionJson(versionJsonFile!!.readText())
        assertNotNull("Root version.json must parse as valid trial channel manifest", parsedRootVersion)
        assertEquals("trial", parsedRootVersion?.channel)
    }
}
