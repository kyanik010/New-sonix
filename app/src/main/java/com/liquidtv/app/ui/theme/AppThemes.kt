package com.liquidtv.app.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance

/**
 * Color palette for a SONIX theme using exact flat surface and accent tokens.
 */
@Immutable
data class ThemePalette(
    val background: Color,
    val surface: Color,
    val card: Color,
    val card2: Color,
    val accent: Color,
    val accent2: Color,
    val onAccent: Color,
    val text: Color,
    val muted: Color,
    val muted2: Color,
    val border: Color,
    val border2: Color,
    val danger: Color = LiquidColors.ErrorRed,
    val success: Color = LiquidColors.SuccessGreen,
    val warning: Color = LiquidColors.WarningAmber,
) {
    val isLight: Boolean
        get() = background.luminance() > 0.45f

    /** Primary panel surface alias mapped directly to [surface]. */
    val panel: Color
        get() = surface

    /** Selected/elevated card surface alias mapped directly to [card2]. */
    val selected: Color
        get() = card2

    /** Secondary text color alias mapped directly to [muted]. */
    val textSecondary: Color
        get() = muted

    /** Focus border/indicator color alias mapped directly to [accent2]. */
    val focus: Color
        get() = accent2

    /** Accent-colored text tint mapped directly to [accent2]. */
    val accentText: Color
        get() = accent2

    /** High-contrast foreground color on filled [danger] surfaces. */
    val onDanger: Color
        get() = background

    /** High-contrast foreground color on filled [success] surfaces. */
    val onSuccess: Color
        get() = background

    /** Scrim color behind modal dialogs and overlay sheets. */
    val dialogScrim: Color
        get() = Color.Black.copy(alpha = 0.72f)
}

@Immutable
data class ThemeDefinition(
    val id: String,
    val arabicName: String,
    val englishName: String,
    val sortOrder: Int,
    val isActive: Boolean,
    val isDefault: Boolean,
    val palette: ThemePalette,
) {
    val isLight: Boolean
        get() = palette.isLight
}

/**
 * Registry of the five supported SONIX themes: Azure, Cobalt, Night, Steel, and Carbon.
 */
object AppThemeCatalog {

    const val DEFAULT_THEME_ID = "azure"

    val Azure = ThemeDefinition(
        id = "azure",
        arabicName = "أزور",
        englishName = "Azure",
        sortOrder = 1,
        isActive = true,
        isDefault = true,
        palette = ThemePalette(
            background = Color(0xFF060E1A),
            surface = Color(0xFF0D1828),
            card = Color(0xFF132236),
            card2 = Color(0xFF1B2E47),
            accent = Color(0xFF3B82F6),
            accent2 = Color(0xFF60A5FA),
            onAccent = Color(0xFFFFFFFF),
            text = Color(0xFFEFF5FB),
            muted = Color(0xFF7E92A9),
            muted2 = Color(0xFF4F6075),
            border = Color(0xFF1A2B41),
            border2 = Color(0xFF263C56),
        ),
    )

    val Cobalt = ThemeDefinition(
        id = "cobalt",
        arabicName = "كوبالت",
        englishName = "Cobalt",
        sortOrder = 2,
        isActive = true,
        isDefault = false,
        palette = ThemePalette(
            background = Color(0xFF030710),
            surface = Color(0xFF080F1C),
            card = Color(0xFF0D1928),
            card2 = Color(0xFF122340),
            accent = Color(0xFF1D7FF5),
            accent2 = Color(0xFF4DA0FF),
            onAccent = Color(0xFFFFFFFF),
            text = Color(0xFFEDF3FA),
            muted = Color(0xFF6E87A0),
            muted2 = Color(0xFF3F566E),
            border = Color(0xFF132338),
            border2 = Color(0xFF1F3654),
        ),
    )

    val Night = ThemeDefinition(
        id = "night",
        arabicName = "نايت",
        englishName = "Night",
        sortOrder = 3,
        isActive = true,
        isDefault = false,
        palette = ThemePalette(
            background = Color(0xFF040810),
            surface = Color(0xFF0A1220),
            card = Color(0xFF0F1A2E),
            card2 = Color(0xFF16263F),
            accent = Color(0xFFBAE6FD),
            accent2 = Color(0xFFE0F2FE),
            onAccent = Color(0xFF0A1220),
            text = Color(0xFFF0F9FF),
            muted = Color(0xFF7891A8),
            muted2 = Color(0xFF485A6E),
            border = Color(0xFF142338),
            border2 = Color(0xFF203653),
        ),
    )

    val Steel = ThemeDefinition(
        id = "steel",
        arabicName = "ستيل",
        englishName = "Steel",
        sortOrder = 4,
        isActive = true,
        isDefault = false,
        palette = ThemePalette(
            background = Color(0xFF0B1015),
            surface = Color(0xFF121922),
            card = Color(0xFF1A2330),
            card2 = Color(0xFF243040),
            accent = Color(0xFF6B8CAE),
            accent2 = Color(0xFF8FAECB),
            onAccent = Color(0xFFFFFFFF),
            text = Color(0xFFE5EBF1),
            muted = Color(0xFF8294A5),
            muted2 = Color(0xFF556373),
            border = Color(0xFF212D3A),
            border2 = Color(0xFF2F3E4F),
        ),
    )

    val Carbon = ThemeDefinition(
        id = "carbon",
        arabicName = "كاربون",
        englishName = "Carbon",
        sortOrder = 5,
        isActive = true,
        isDefault = false,
        palette = ThemePalette(
            background = Color(0xFF0A0A0A),
            surface = Color(0xFF141414),
            card = Color(0xFF1C1C1E),
            card2 = Color(0xFF28282B),
            accent = Color(0xFFE4E4E7),
            accent2 = Color(0xFFFFFFFF),
            onAccent = Color(0xFF0A0A0A),
            text = Color(0xFFF5F5F7),
            muted = Color(0xFF8E8E93),
            muted2 = Color(0xFF5A5A5F),
            border = Color(0xFF26262A),
            border2 = Color(0xFF3A3A3F),
        ),
    )

    val allThemes: List<ThemeDefinition> = listOf(
        Azure,
        Cobalt,
        Night,
        Steel,
        Carbon,
    ).filter { it.isActive }.sortedBy { it.sortOrder }

    val defaultTheme: ThemeDefinition = Azure

    private val byId: Map<String, ThemeDefinition> = allThemes.associateBy { it.id }

    /**
     * Resolves a stored theme ID into one of the five supported [ThemeDefinition]s,
     * falling back safely to [Azure] if null, blank, legacy, or unrecognized.
     */
    fun resolve(themeId: String?): ThemeDefinition {
        if (themeId.isNullOrBlank()) return defaultTheme
        val normalized = themeId.trim().lowercase()
        return byId[normalized] ?: defaultTheme
    }
}
