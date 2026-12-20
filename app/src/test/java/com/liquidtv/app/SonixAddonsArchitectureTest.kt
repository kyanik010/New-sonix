package com.liquidtv.app

import com.liquidtv.app.data.addons.AddonContentRepository
import com.liquidtv.app.domain.model.AddonContentStatus
import com.liquidtv.app.domain.model.AddonRole
import com.liquidtv.app.domain.model.AddonSource
import com.liquidtv.app.domain.model.DefaultAddonsRegistry
import com.liquidtv.app.domain.model.MediaType
import com.liquidtv.app.domain.model.StremioAddon
import com.liquidtv.app.domain.model.StremioCatalogDescriptor
import com.liquidtv.app.domain.model.SubtitleMediaMetadata
import com.liquidtv.app.ui.screens.home.HomeUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SonixAddonsArchitectureTest {

    @Test
    fun defaultAddons_arePreservedAndUtilityDefaultsNeverCountAsContentAddons() {
        val defaults = DefaultAddonsRegistry.defaultAddons
        assertEquals(4, defaults.size)

        val ids = defaults.map { it.id }.toSet()
        assertTrue(DefaultAddonsRegistry.CINEMETA_ID in ids)
        assertTrue(DefaultAddonsRegistry.OPENSUBTITLES_V3_ID in ids)
        assertTrue(DefaultAddonsRegistry.OPENSUBTITLES_PRO_ID in ids)
        assertTrue(DefaultAddonsRegistry.SONIX_ADDONS_ID in ids)

        for (addon in defaults) {
            assertTrue("Protected default should be recognized: ${addon.id}", addon.isProtectedDefault())
            if (addon.id == DefaultAddonsRegistry.SONIX_ADDONS_ID) {
                assertTrue(
                    "Dual-capability SONIX ADDONS declaring tv catalog/stream MUST count as playable content",
                    addon.isPlayableContentAddon(),
                )
            } else {
                assertFalse(
                    "Utility-only default addon must NOT count as a content addon: ${addon.id}",
                    addon.isPlayableContentAddon(),
                )
            }
        }
        val selected = AddonContentRepository.selectEnabledContentAddons(defaults)
        assertEquals(listOf(DefaultAddonsRegistry.SONIX_ADDONS_ID), selected.map { it.id })
    }

    @Test
    fun ensureDefaults_preservesUserModifiedFieldsForProtectedAddons() {
        val customSonix = DefaultAddonsRegistry.defaultAddons
            .first { it.id == DefaultAddonsRegistry.SONIX_ADDONS_ID }
            .copy(enabled = false, description = "Custom user note")

        val merged = DefaultAddonsRegistry.ensureDefaults(listOf(customSonix))
        val sonixAfter = merged.first { it.id == DefaultAddonsRegistry.SONIX_ADDONS_ID }
        assertFalse(sonixAfter.enabled)
        assertEquals("Custom user note", sonixAfter.description)
        assertEquals(
            "https://28f6c7afa502-sonix-addons-docker.baby-beamup.club/manifest.json",
            sonixAfter.url,
        )
        assertEquals(4, merged.size)
    }

    @Test
    fun sonixAddons_keepsDedicatedExternalAudioRoleAndSupportsDeclaredLiveTvContent() {
        val sonix = DefaultAddonsRegistry.defaultAddons
            .first { it.id == DefaultAddonsRegistry.SONIX_ADDONS_ID }
        assertTrue(sonix.isDedicatedExternalAudioAddon())
        assertTrue(AddonRole.EXTERNAL_AUDIO in sonix.roles())
        assertTrue(AddonRole.CHANNELS in sonix.roles())
        assertTrue(AddonRole.METADATA in sonix.roles())
        assertTrue(sonix.isPlayableContentAddon())
        assertTrue(sonix.supportsLiveTvContent())
        assertFalse(sonix.supportsMoviesContent())
        assertFalse(sonix.supportsSeriesContent())

        val disabledSonix = sonix.copy(enabled = false)
        assertTrue(AddonContentRepository.selectEnabledContentAddons(listOf(disabledSonix)).isEmpty())
    }

    @Test
    fun audioOnlyAddon_neverBecomesVideoContentSource() {
        val musicCatalogAddon = StremioAddon(
            id = "com.example.music",
            name = "Music Only",
            url = "https://music.example/manifest.json",
            types = listOf("music", "radio"),
            resources = listOf("catalog", "stream"),
            enabled = true,
            source = AddonSource.CUSTOM,
        )
        assertFalse(musicCatalogAddon.isPlayableContentAddon())
        assertFalse(musicCatalogAddon.supportsLiveTvContent())
        assertTrue(AddonContentRepository.selectEnabledContentAddons(listOf(musicCatalogAddon)).isEmpty())

        val audioResourceOnly = StremioAddon(
            id = "com.example.audioonly",
            name = "Audio Resource Only",
            url = "https://audio.example/manifest.json",
            types = listOf("tv"),
            resources = listOf("audio"),
            enabled = true,
            source = AddonSource.CUSTOM,
        )
        assertFalse(audioResourceOnly.isPlayableContentAddon())
        assertFalse(audioResourceOnly.supportsLiveTvContent())
        assertTrue(AddonContentRepository.selectEnabledContentAddons(listOf(audioResourceOnly)).isEmpty())
    }

    @Test
    fun homeUiState_distinguishesNoInstalledDisabledAndIncompatibleAddons() {
        val noneInstalled = HomeUiState(
            addonContentStatus = AddonContentStatus(
                installedAddonsCount = 0,
                enabledContentAddonsCount = 0,
                disabledContentAddonsCount = 0,
            ),
        )
        assertTrue(noneInstalled.isNoContentAddonsEnabled)
        assertFalse(noneInstalled.hasInstalledAddons)
        assertFalse(noneInstalled.hasDisabledContentAddons)

        val disabledInstalled = HomeUiState(
            addonContentStatus = AddonContentStatus(
                installedAddonsCount = 4,
                enabledContentAddonsCount = 0,
                disabledContentAddonsCount = 1,
            ),
        )
        assertTrue(disabledInstalled.isNoContentAddonsEnabled)
        assertTrue(disabledInstalled.hasInstalledAddons)
        assertTrue(disabledInstalled.hasDisabledContentAddons)

        val incompatibleInstalled = HomeUiState(
            addonContentStatus = AddonContentStatus(
                installedAddonsCount = 3,
                enabledContentAddonsCount = 0,
                disabledContentAddonsCount = 0,
            ),
        )
        assertTrue(incompatibleInstalled.isNoContentAddonsEnabled)
        assertTrue(incompatibleInstalled.hasInstalledAddons)
        assertFalse(incompatibleInstalled.hasDisabledContentAddons)
    }

    @Test
    fun customContentAddon_classifiesChannelsMoviesAndSeriesCorrectly() {
        val contentAddon = StremioAddon(
            id = "com.example.allinone",
            name = "All In One",
            url = "https://example.com/manifest.json",
            types = listOf("tv", "movie", "series"),
            resources = listOf("catalog", "meta", "stream"),
            source = AddonSource.CUSTOM,
            enabled = true,
            catalogs = listOf(
                StremioCatalogDescriptor(type = "tv", id = "live", name = "Live"),
                StremioCatalogDescriptor(type = "movie", id = "movies", name = "Movies"),
                StremioCatalogDescriptor(type = "series", id = "series", name = "Series"),
            ),
        )

        assertTrue(contentAddon.isPlayableContentAddon())
        assertTrue(contentAddon.supportsLiveTvContent())
        assertTrue(contentAddon.supportsMoviesContent())
        assertTrue(contentAddon.supportsSeriesContent())
        assertEquals(1, AddonContentRepository.selectEnabledContentAddons(listOf(contentAddon)).size)
    }

    @Test
    fun configurableAddon_reportsCompatibilityWarning() {
        val needsConfig = StremioAddon(
            id = "com.example.config",
            name = "Needs Config",
            url = "https://example.com/[config]/manifest.json",
            resources = listOf("catalog", "stream"),
            configurationRequired = true,
        )
        assertNotNull(needsConfig.compatibilityIssueAr())
    }

    @Test
    fun subtitleMetadata_preservesSeriesImdbProvenance() {
        val meta = SubtitleMediaMetadata(
            title = "Pilot",
            mediaType = MediaType.SERIES_EPISODE,
            seriesName = "Example Show",
            seasonNumber = 1,
            episodeNumber = 1,
            imdbId = "tt1234567",
        )
        assertTrue(meta.isSearchEligible)
        assertEquals("Example Show", meta.effectiveSearchTitle)
        assertEquals("tt1234567", meta.imdbId)
    }

    @Test
    fun dedicatedVideoAddon_isIsolatedFromExternalAudioRole() {
        val videoAddon = StremioAddon(
            id = DefaultAddonsRegistry.SONIX_VIDEO_ADDON_ID,
            name = "SONIX VIDEO",
            version = "5.1.0",
            description = "Independent video addon",
            url = "https://example.invalid/manifest.json",
            types = listOf("tv"),
            resources = listOf("catalog", "meta", "stream"),
            enabled = true,
            source = AddonSource.CUSTOM,
        )
        assertTrue(videoAddon.isDedicatedVideoAddon())
        assertFalse(videoAddon.isDedicatedExternalAudioAddon())
        assertTrue(videoAddon.isPlayableContentAddon())
        assertTrue(AddonRole.CHANNELS in videoAddon.roles())
        assertFalse(AddonRole.EXTERNAL_AUDIO in videoAddon.roles())
        assertEquals(1, AddonContentRepository.selectEnabledContentAddons(listOf(videoAddon)).size)
    }

    @Test
    fun audioAddon_remainsDistinctFromVideoAddonId() {
        assertFalse(
            DefaultAddonsRegistry.SONIX_ADDONS_ID.equals(
                DefaultAddonsRegistry.SONIX_VIDEO_ADDON_ID,
                ignoreCase = true,
            ),
        )
        assertEquals("org.stremio.vavoo.clean", DefaultAddonsRegistry.SONIX_ADDONS_ID)
        assertEquals("org.stremio.sonix.video", DefaultAddonsRegistry.SONIX_VIDEO_ADDON_ID)
    }

    @Test
    fun dedicatedVideoAddon_catalogOnlyAndStreamOnly_areClassifiedWithoutExternalAudio() {
        val catalogOnly = StremioAddon(
            id = DefaultAddonsRegistry.SONIX_VIDEO_ADDON_ID,
            name = "SONIX VIDEO CAT",
            url = "https://video-cat.example/manifest.json",
            types = listOf("tv"),
            resources = listOf("catalog"),
            enabled = true,
            source = AddonSource.CUSTOM,
            catalogs = listOf(StremioCatalogDescriptor(type = "tv", id = "all_tv", name = "All TV")),
        )
        assertTrue(catalogOnly.isDedicatedVideoAddon())
        assertTrue(catalogOnly.canProvideCatalogContent())
        assertFalse(catalogOnly.canProvideStreams())
        assertTrue(catalogOnly.isPlayableContentAddon())
        assertTrue(catalogOnly.supportsLiveTvContent())
        assertTrue(AddonRole.CHANNELS in catalogOnly.roles())
        assertFalse(AddonRole.EXTERNAL_AUDIO in catalogOnly.roles())

        val streamOnly = StremioAddon(
            id = DefaultAddonsRegistry.SONIX_VIDEO_ADDON_ID,
            name = "SONIX VIDEO STREAM",
            url = "https://video-stream.example/manifest.json",
            types = listOf("channel"),
            resources = listOf("stream"),
            enabled = true,
            source = AddonSource.CUSTOM,
        )
        assertTrue(streamOnly.isDedicatedVideoAddon())
        assertFalse(streamOnly.canProvideCatalogContent())
        assertTrue(streamOnly.canProvideStreams())
        assertTrue(streamOnly.isPlayableContentAddon())
        assertTrue(streamOnly.supportsLiveTvContent())
        assertTrue(AddonRole.CHANNELS in streamOnly.roles())
        assertFalse(AddonRole.EXTERNAL_AUDIO in streamOnly.roles())
    }

    @Test
    fun dedicatedVideoAddon_withDeclaredMoviesAndSeries_keepsContentRolesWithoutExternalAudio() {
        val multiTypeVideo = StremioAddon(
            id = DefaultAddonsRegistry.SONIX_VIDEO_ADDON_ID,
            name = "SONIX VIDEO MULTI",
            url = "https://video-multi.example/manifest.json",
            types = listOf("tv", "channel", "movie", "series"),
            resources = listOf("catalog", "meta"),
            enabled = true,
            source = AddonSource.CUSTOM,
        )
        val roles = multiTypeVideo.roles()
        assertTrue(AddonRole.CHANNELS in roles)
        assertTrue(AddonRole.MOVIES in roles)
        assertTrue(AddonRole.SERIES in roles)
        assertTrue(AddonRole.METADATA in roles)
        assertFalse(AddonRole.EXTERNAL_AUDIO in roles)

        val metaOnly = StremioAddon(
            id = DefaultAddonsRegistry.SONIX_VIDEO_ADDON_ID,
            name = "SONIX VIDEO META",
            url = "https://video-meta.example/manifest.json",
            types = listOf("tv"),
            resources = listOf("meta"),
            enabled = true,
            source = AddonSource.CUSTOM,
        )
        assertEquals(setOf(AddonRole.METADATA), metaOnly.roles())
        assertFalse(metaOnly.isPlayableContentAddon())
    }
}
