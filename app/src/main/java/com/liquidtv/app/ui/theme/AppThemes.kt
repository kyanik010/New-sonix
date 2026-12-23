package com.liquidtv.app.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance

/**
 * Atmosphere slugs ported verbatim from SONIX (`public.app_themes.atmosphere`).
 */
enum class ThemeAtmosphere(val slug: String) {
    ROYAL_NAVY("royal-navy"),
    CELESTIAL_CYAN("celestial-cyan"),
    RUBY_VELVET("ruby-velvet"),
    PEARL_MARBLE("pearl-marble"),
    EMERALD_PALACE("emerald-palace"),
    MIDNIGHT_SAPPHIRE("midnight-sapphire"),
    CARRARA_MARBLE("carrara-marble"),
    IMPERIAL_AMETHYST("imperial-amethyst"),
    IMPERIAL_BRONZE("imperial-bronze"),
    BLACK_ONYX("black-onyx"),
}

/**
 * Complete color palette for a LiquidTV global theme, with derived high-contrast helper tokens.
 */
@Immutable
data class ThemePalette(
    val background: Color,
    val backgroundTop: Color,
    val backgroundBottom: Color,
    val card: Color,
    val text: Color,
    val textSecondary: Color,
    val muted: Color,
    val panel: Color,
    val surface: Color,
    val accent: Color,
    val border: Color,
    val focus: Color,
    val selected: Color,
    val danger: Color,
    val success: Color,
    val waveOne: Color,
    val waveTwo: Color,
) {
    val isLight: Boolean
        get() = background.luminance() > 0.45f

    /** High-contrast foreground color rendered on top of filled [accent] surfaces (buttons, pills). */
    val onAccent: Color
        get() = if (accent.luminance() > 0.22f) {
            if (isLight) lerp(text, Color.Black, 0.45f) else background
        } else {
            Color.White
        }

    /** High-contrast foreground color rendered on top of filled [danger] surfaces. */
    val onDanger: Color
        get() = if (danger.luminance() > 0.28f) {
            if (isLight) lerp(text, Color.Black, 0.45f) else background
        } else {
            Color.White
        }

    /** High-contrast foreground color rendered on top of filled [success] surfaces. */
    val onSuccess: Color
        get() = if (success.luminance() > 0.28f) {
            if (isLight) lerp(text, Color.Black, 0.45f) else background
        } else {
            Color.White
        }

    /** Foreground tint for accent-colored text on [card]/[surface]/[panel] so small text stays crisp on light themes. */
    val accentText: Color
        get() = if (isLight) lerp(text, accent, 0.48f) else accent

    /** Secondary accent used for subtle dual-stop theme gradients. */
    val accentSecondary: Color
        get() = waveTwo

    /** Soft focus glow tint derived from [focus] and [accent]. */
    val focusGlow: Color
        get() = focus

    /** Harmonized warning amber shifted for contrast on light vs dark surfaces. */
    val warning: Color
        get() = if (isLight) Color(0xFFB5690A) else Color(0xFFFFB547)

    /** Overlay scrim color for modal dialogs and bottom sheets. */
    val dialogScrim: Color
        get() = Color.Black.copy(alpha = if (isLight) 0.48f else 0.68f)
}

@Immutable
data class ThemeDefinition(
    val id: String,
    val arabicName: String,
    val englishName: String,
    val sortOrder: Int,
    val isActive: Boolean,
    val isDefault: Boolean,
    val atmosphere: ThemeAtmosphere,
    val palette: ThemePalette,
) {
    val isLight: Boolean
        get() = palette.isLight
}

/**
 * Curated registry of ten premium dark Liquid Glass themes. Stable IDs are retained so saved user selections continue to resolve.
 */
object AppThemeCatalog {

    const val DEFAULT_THEME_ID = "midnight-sapphire"

    val RoyalNavy = ThemeDefinition(
        id = "royal-navy",
        arabicName = "الأوبسيديان الملكي",
        englishName = "Royal Obsidian",
        sortOrder = 10,
        isActive = true,
        isDefault = false,
        atmosphere = ThemeAtmosphere.ROYAL_NAVY,
        palette = ThemePalette(
            background = Color(0xFF0B0D12),
            backgroundTop = Color(0xFF141923),
            backgroundBottom = Color(0xFF07090D),
            card = Color(0xFF1C2230),
            text = Color(0xFFF4F6FA),
            textSecondary = Color(0xFFC5CDDC),
            muted = Color(0xFF8B96AB),
            panel = Color(0xFF10131B),
            surface = Color(0xFF171C27),
            accent = Color(0xFF9AB4E8),
            border = Color(0xFF344057),
            focus = Color(0xFFDCE6FA),
            selected = Color(0xFF263044),
            danger = Color(0xFFF07381),
            success = Color(0xFF5CD19C),
            waveOne = Color(0xFF24324D),
            waveTwo = Color(0xFF6F8CC7),
        ),
    )

    val CelestialCyan = ThemeDefinition(
        id = "celestial-cyan",
        arabicName = "المحيط العميق",
        englishName = "Deep Ocean",
        sortOrder = 14,
        isActive = true,
        isDefault = false,
        atmosphere = ThemeAtmosphere.CELESTIAL_CYAN,
        palette = ThemePalette(
            background = Color(0xFF050D1A),
            backgroundTop = Color(0xFF0B2240),
            backgroundBottom = Color(0xFF08172E),
            card = Color(0xFF102744),
            text = Color(0xFFF0F8FF),
            textSecondary = Color(0xFFBDD8F0),
            muted = Color(0xFF80A3C4),
            panel = Color(0xFF081529),
            surface = Color(0xFF0D2038),
            accent = Color(0xFF38C2EB),
            border = Color(0xFF244E78),
            focus = Color(0xFFA6E8FA),
            selected = Color(0xFF17375E),
            danger = Color(0xFFF27A8A),
            success = Color(0xFF59D4A5),
            waveOne = Color(0xFF124A7A),
            waveTwo = Color(0xFF2DA3CC),
        ),
    )

    val RubyVelvet = ThemeDefinition(
        id = "ruby-velvet",
        arabicName = "العقيق الدموي",
        englishName = "Blood Garnet",
        sortOrder = 13,
        isActive = true,
        isDefault = false,
        atmosphere = ThemeAtmosphere.RUBY_VELVET,
        palette = ThemePalette(
            background = Color(0xFF100709),
            backgroundTop = Color(0xFF291016),
            backgroundBottom = Color(0xFF180A0D),
            card = Color(0xFF2D161C),
            text = Color(0xFFFDF3F4),
            textSecondary = Color(0xFFE2C2C7),
            muted = Color(0xFFAE888F),
            panel = Color(0xFF180B0E),
            surface = Color(0xFF251217),
            accent = Color(0xFFE8687B),
            border = Color(0xFF63323E),
            focus = Color(0xFFFFC2CB),
            selected = Color(0xFF45212A),
            danger = Color(0xFFFF7082),
            success = Color(0xFF68CF9F),
            waveOne = Color(0xFF6B2130),
            waveTwo = Color(0xFFC95065),
        ),
    )

    val PearlMarble = ThemeDefinition(
        id = "pearl-marble",
        arabicName = "الورد المخملي",
        englishName = "Velvet Rose",
        sortOrder = 19,
        isActive = true,
        isDefault = false,
        atmosphere = ThemeAtmosphere.PEARL_MARBLE,
        palette = ThemePalette(
            background = Color(0xFF10090E),
            backgroundTop = Color(0xFF281722),
            backgroundBottom = Color(0xFF1A0E16),
            card = Color(0xFF2B1B26),
            text = Color(0xFFFCF4F6),
            textSecondary = Color(0xFFDFC7CE),
            muted = Color(0xFFA88D96),
            panel = Color(0xFF170E14),
            surface = Color(0xFF23151F),
            accent = Color(0xFFE29EB2),
            border = Color(0xFF5F3E53),
            focus = Color(0xFFF9D5DF),
            selected = Color(0xFF402938),
            danger = Color(0xFFF5768C),
            success = Color(0xFF6ACDA1),
            waveOne = Color(0xFF663450),
            waveTwo = Color(0xFFC98298),
        ),
    )

    val EmeraldPalace = ThemeDefinition(
        id = "emerald-palace",
        arabicName = "الغابة المخملية",
        englishName = "Velvet Forest",
        sortOrder = 11,
        isActive = true,
        isDefault = false,
        atmosphere = ThemeAtmosphere.EMERALD_PALACE,
        palette = ThemePalette(
            background = Color(0xFF07100C),
            backgroundTop = Color(0xFF11251C),
            backgroundBottom = Color(0xFF0A1912),
            card = Color(0xFF162F23),
            text = Color(0xFFF2FAF6),
            textSecondary = Color(0xFFBEDBCD),
            muted = Color(0xFF84A897),
            panel = Color(0xFF0B1A13),
            surface = Color(0xFF12271D),
            accent = Color(0xFF4CC991),
            border = Color(0xFF2E5944),
            focus = Color(0xFFB2F0D3),
            selected = Color(0xFF204433),
            danger = Color(0xFFEC7A7F),
            success = Color(0xFF63D69A),
            waveOne = Color(0xFF1A573C),
            waveTwo = Color(0xFF44B07F),
        ),
    )

    val MidnightSapphire = ThemeDefinition(
        id = "midnight-sapphire",
        arabicName = "النيلي الكهربائي",
        englishName = "Electric Indigo",
        sortOrder = 18,
        isActive = true,
        isDefault = true,
        atmosphere = ThemeAtmosphere.MIDNIGHT_SAPPHIRE,
        palette = ThemePalette(
            background = Color(0xFF07091B),
            backgroundTop = Color(0xFF171D4B),
            backgroundBottom = Color(0xFF293A75),
            card = Color(0xFF171C3A),
            text = Color(0xFFF5F6FF),
            textSecondary = Color(0xFFCDD2F4),
            muted = Color(0xFF969FC9),
            panel = Color(0xFF10142D),
            surface = Color(0xFF1D2550),
            accent = Color(0xFF7185FF),
            border = Color(0xFF4653A0),
            focus = Color(0xFFC0C8FF),
            selected = Color(0xFF2D3973),
            danger = Color(0xFFEF7889),
            success = Color(0xFF68D2A2),
            waveOne = Color(0xFF4659CC),
            waveTwo = Color(0xFF7788F0),
        ),
    )

    val CarraraMarble = ThemeDefinition(
        id = "carrara-marble",
        arabicName = "التيتانيوم المتطور",
        englishName = "Titanium Tech",
        sortOrder = 16,
        isActive = true,
        isDefault = false,
        atmosphere = ThemeAtmosphere.CARRARA_MARBLE,
        palette = ThemePalette(
            background = Color(0xFF0A0D10),
            backgroundTop = Color(0xFF192028),
            backgroundBottom = Color(0xFF10141A),
            card = Color(0xFF202933),
            text = Color(0xFFF4F7FA),
            textSecondary = Color(0xFFC7D0DA),
            muted = Color(0xFF8E9AA8),
            panel = Color(0xFF11161C),
            surface = Color(0xFF192028),
            accent = Color(0xFFA9C0D6),
            border = Color(0xFF455466),
            focus = Color(0xFFE2ECF5),
            selected = Color(0xFF2D3947),
            danger = Color(0xFFE87A82),
            success = Color(0xFF68CC9D),
            waveOne = Color(0xFF3C4D61),
            waveTwo = Color(0xFF87A2BC),
        ),
    )

    val ImperialAmethyst = ThemeDefinition(
        id = "imperial-amethyst",
        arabicName = "الأرجواني الملكي",
        englishName = "Royal Purple",
        sortOrder = 15,
        isActive = true,
        isDefault = false,
        atmosphere = ThemeAtmosphere.IMPERIAL_AMETHYST,
        palette = ThemePalette(
            background = Color(0xFF0C0814),
            backgroundTop = Color(0xFF1E1330),
            backgroundBottom = Color(0xFF130D21),
            card = Color(0xFF231938),
            text = Color(0xFFF7F3FF),
            textSecondary = Color(0xFFD3C6E8),
            muted = Color(0xFF9A8AB5),
            panel = Color(0xFF130D1F),
            surface = Color(0xFF1D152E),
            accent = Color(0xFFB18CFA),
            border = Color(0xFF4D3970),
            focus = Color(0xFFE2D1FF),
            selected = Color(0xFF342552),
            danger = Color(0xFFF27996),
            success = Color(0xFF65CFA6),
            waveOne = Color(0xFF4A2B7A),
            waveTwo = Color(0xFF956EE0),
        ),
    )

    val ImperialBronze = ThemeDefinition(
        id = "imperial-bronze",
        arabicName = "البترولي الفاخر",
        englishName = "Luxury Petrol",
        sortOrder = 17,
        isActive = true,
        isDefault = false,
        atmosphere = ThemeAtmosphere.IMPERIAL_BRONZE,
        palette = ThemePalette(
            background = Color(0xFF061111),
            backgroundTop = Color(0xFF0E2827),
            backgroundBottom = Color(0xFF0A1D1C),
            card = Color(0xFF13302F),
            text = Color(0xFFEFF9F8),
            textSecondary = Color(0xFFBBDAD8),
            muted = Color(0xFF7FA6A4),
            panel = Color(0xFF091A19),
            surface = Color(0xFF0F2726),
            accent = Color(0xFF4BBFB3),
            border = Color(0xFF2B5957),
            focus = Color(0xFFAEEBE4),
            selected = Color(0xFF1B403E),
            danger = Color(0xFFEC7C7E),
            success = Color(0xFF63D1A0),
            waveOne = Color(0xFF15524F),
            waveTwo = Color(0xFF3D9E95),
        ),
    )

    val BlackOnyx = ThemeDefinition(
        id = "black-onyx",
        arabicName = "الشمبانيا الذهبية",
        englishName = "Golden Champagne",
        sortOrder = 12,
        isActive = true,
        isDefault = false,
        atmosphere = ThemeAtmosphere.BLACK_ONYX,
        palette = ThemePalette(
            background = Color(0xFF0C0A08),
            backgroundTop = Color(0xFF1E1912),
            backgroundBottom = Color(0xFF13100B),
            card = Color(0xFF262018),
            text = Color(0xFFFAF7F0),
            textSecondary = Color(0xFFDCD3C2),
            muted = Color(0xFFA39780),
            panel = Color(0xFF14110D),
            surface = Color(0xFF1E1913),
            accent = Color(0xFFDFC086),
            border = Color(0xFF594A35),
            focus = Color(0xFFF7E8C6),
            selected = Color(0xFF393023),
            danger = Color(0xFFEC7D72),
            success = Color(0xFF70C999),
            waveOne = Color(0xFF6E5631),
            waveTwo = Color(0xFFC7A66B),
        ),
    )

    val allThemes: List<ThemeDefinition> = listOf(
        RoyalNavy,
        EmeraldPalace,
        BlackOnyx,
        RubyVelvet,
        CelestialCyan,
        ImperialAmethyst,
        CarraraMarble,
        ImperialBronze,
        MidnightSapphire,
        PearlMarble,
    ).filter { it.isActive }.sortedBy { it.sortOrder }

    val defaultTheme: ThemeDefinition = MidnightSapphire

    private val byId: Map<String, ThemeDefinition> = allThemes.associateBy { it.id }

    /**
     * Resolves a stored theme ID (or atmosphere slug) into a valid [ThemeDefinition],
     * falling back safely to [MidnightSapphire] (Electric Indigo) if null, blank, unknown, or corrupted.
     */
    fun resolve(themeId: String?): ThemeDefinition {
        if (themeId.isNullOrBlank()) return defaultTheme
        val normalized = themeId.trim().lowercase()
        return byId[normalized] ?: defaultTheme
    }
}
