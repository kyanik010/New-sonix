package com.liquidtv.app.ui.screens.home

import androidx.annotation.VisibleForTesting
import com.liquidtv.app.domain.model.Channel
import com.liquidtv.app.domain.model.MediaType
import com.liquidtv.app.domain.model.SeriesItem
import java.text.Normalizer
import java.util.Locale
import kotlin.random.Random

enum class FeaturedSource(val displayName: String) {
    THMANYAH("THMANYAH"),
    TOD_SPORTS("TOD SPORTS"),
    BEIN_SPORTS("BEIN SPORTS"),
    STARZPLAY_SPORTS("STARZPLAY SPORTS"),
    DAZN("DAZN"),
    NETFLIX("NETFLIX"),
    PRIME_VIDEO("PRIME VIDEO"),
    SKY_SPORTS("SKY SPORTS"),
}

sealed class FeaturedContent {
    abstract val id: String
    abstract val subscriptionId: String
    abstract val name: String
    abstract val categoryName: String?
    abstract val imageUrl: String?
    abstract val isFavorite: Boolean
    abstract val mediaType: MediaType
    abstract val matchedSource: FeaturedSource?

    val selectionKey: String
        get() = when (this) {
            is LiveChannel -> "LIVE:${channel.id}"
            is Movie -> "MOVIE:${channel.id}"
            is Series -> "SERIES:${series.id}"
        }

    val typeBadgeLabel: String
        get() = when (this) {
            is LiveChannel -> "مباشر"
            is Movie -> "فيلم"
            is Series -> "مسلسل"
        }

    data class LiveChannel(
        val channel: Channel,
        override val matchedSource: FeaturedSource? = null,
    ) : FeaturedContent() {
        override val id: String get() = channel.id
        override val subscriptionId: String get() = channel.subscriptionId
        override val name: String get() = channel.name
        override val categoryName: String? get() = channel.groupTitle
        override val imageUrl: String? get() = channel.logoUrl
        override val isFavorite: Boolean get() = channel.isFavorite
        override val mediaType: MediaType get() = MediaType.LIVE
    }

    data class Movie(
        val channel: Channel,
        override val matchedSource: FeaturedSource? = null,
    ) : FeaturedContent() {
        override val id: String get() = channel.id
        override val subscriptionId: String get() = channel.subscriptionId
        override val name: String get() = channel.name
        override val categoryName: String? get() = channel.groupTitle
        override val imageUrl: String? get() = channel.logoUrl
        override val isFavorite: Boolean get() = channel.isFavorite
        override val mediaType: MediaType get() = MediaType.MOVIE
    }

    data class Series(
        val series: SeriesItem,
        override val matchedSource: FeaturedSource? = null,
    ) : FeaturedContent() {
        override val id: String get() = series.id
        override val subscriptionId: String get() = series.subscriptionId
        override val name: String get() = series.name
        override val categoryName: String? get() = series.categoryName
        override val imageUrl: String? get() = series.coverUrl
        override val isFavorite: Boolean get() = series.isFavorite
        override val mediaType: MediaType get() = MediaType.SERIES_EPISODE
    }
}

object FeaturedSourceMatcher {
    private val COMBINING_MARKS_REGEX = Regex("\\p{Mn}+")
    private val ARABIC_DIACRITICS_REGEX = Regex("[\\u064B-\\u065F\\u0670\\u06D6-\\u06ED\\u0640]")
    private val LETTER_DIGIT_BOUNDARY_REGEX = Regex("(?<=\\p{L})(?=\\p{N})|(?<=\\p{N})(?=\\p{L})")
    private val NON_ALNUM_REGEX = Regex("[^\\p{L}\\p{N}]+")

    private val THMANYAH_SINGLE_TOKENS = setOf(
        "thmanyah", "thamanyah", "thamaniya", "thmania", "thamania", "ثمانيه",
    )
    private val TOD_SINGLE_TOKENS = setOf(
        "tod", "todsports", "todsport", "todtv", "تود",
    )
    private val BEIN_SINGLE_TOKENS = setOf(
        "bein", "beinsports", "beinsport", "beinsportshd",
        "بينسبورت", "بينسبورتس", "بيانسبورت",
    )
    private val STARZPLAY_SINGLE_TOKENS = setOf(
        "starzplay", "starzplaysports", "starzplaysport", "ستارزبلاي", "ستارزبلي",
    )
    private val DAZN_SINGLE_TOKENS = setOf(
        "dazn", "دازن",
    )
    private val NETFLIX_SINGLE_TOKENS = setOf(
        "netflix", "نتفلكس", "نتفليكس",
    )
    private val PRIME_VIDEO_SINGLE_TOKENS = setOf(
        "primevideo", "amazonprime", "amazonprimevideo", "برايمفيديو", "امازونبرايم",
    )
    private val SKY_SPORTS_SINGLE_TOKENS = setOf(
        "skysports", "skysport", "سكايسبورت", "سكايسبورتس",
    )

    fun normalize(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val decomposed = Normalizer.normalize(raw, Normalizer.Form.NFKC)
        val withoutArabicMarks = ARABIC_DIACRITICS_REGEX.replace(decomposed, "")
        val withoutCombiningMarks = COMBINING_MARKS_REGEX.replace(withoutArabicMarks, "")
        val mapped = buildString(withoutCombiningMarks.length) {
            for (ch in withoutCombiningMarks) {
                append(
                    when (ch) {
                        'أ', 'إ', 'آ', 'ٱ' -> 'ا'
                        'ة' -> 'ه'
                        'ى' -> 'ي'
                        'ؤ' -> 'و'
                        'ئ' -> 'ي'
                        else -> ch
                    },
                )
            }
        }.lowercase(Locale.ROOT)
        val splitDigits = LETTER_DIGIT_BOUNDARY_REGEX.replace(mapped, " ")
        return NON_ALNUM_REGEX.replace(splitDigits, " ").trim()
    }

    fun tokenize(raw: String?): List<String> {
        val normalized = normalize(raw)
        if (normalized.isEmpty()) return emptyList()
        return normalized.split(' ').filter { it.isNotEmpty() }
    }

    fun matchChannel(channel: Channel): FeaturedSource? =
        matchText(channel.name)
            ?: matchText(channel.groupTitle)
            ?: matchText(channel.tvgName)

    fun matchSeries(series: SeriesItem): FeaturedSource? =
        matchText(series.name)
            ?: matchText(series.categoryName)

    fun matchText(raw: String?): FeaturedSource? {
        val tokens = tokenize(raw)
        if (tokens.isEmpty()) return null
        return matchTokens(tokens)
    }

    private fun matchTokens(tokens: List<String>): FeaturedSource? {
        if (tokens.any { it in THMANYAH_SINGLE_TOKENS }) return FeaturedSource.THMANYAH
        if (tokens.any { it in TOD_SINGLE_TOKENS }) return FeaturedSource.TOD_SPORTS
        if (matchesBein(tokens)) return FeaturedSource.BEIN_SPORTS
        if (matchesStarzplay(tokens)) return FeaturedSource.STARZPLAY_SPORTS
        if (matchesDazn(tokens)) return FeaturedSource.DAZN
        if (matchesNetflix(tokens)) return FeaturedSource.NETFLIX
        if (matchesPrimeVideo(tokens)) return FeaturedSource.PRIME_VIDEO
        if (matchesSkySports(tokens)) return FeaturedSource.SKY_SPORTS
        return null
    }

    private fun matchesBein(tokens: List<String>): Boolean {
        if (tokens.any { it in BEIN_SINGLE_TOKENS }) return true
        if (containsSequence(tokens, "بي", "ان")) return true
        if (containsSequence(tokens, "بين", "سبورت") || containsSequence(tokens, "بين", "سبورتس")) return true
        if (containsSequence(tokens, "be", "in", "sport") || containsSequence(tokens, "be", "in", "sports")) return true
        return false
    }

    private fun matchesStarzplay(tokens: List<String>): Boolean {
        if (tokens.any { it in STARZPLAY_SINGLE_TOKENS }) return true
        if (containsSequence(tokens, "starz", "play")) return true
        if (containsSequence(tokens, "ستارز", "بلاي") || containsSequence(tokens, "ستارز", "بلي")) return true
        return false
    }

    private fun matchesDazn(tokens: List<String>): Boolean {
        if (tokens.any { it in DAZN_SINGLE_TOKENS }) return true
        if (containsSequence(tokens, "دا", "زن")) return true
        return false
    }

    private fun matchesNetflix(tokens: List<String>): Boolean {
        if (tokens.any { it in NETFLIX_SINGLE_TOKENS }) return true
        if (containsSequence(tokens, "net", "flix")) return true
        if (containsSequence(tokens, "نت", "فلكس") || containsSequence(tokens, "نت", "فليكس")) return true
        return false
    }

    private fun matchesPrimeVideo(tokens: List<String>): Boolean {
        if (tokens.any { it in PRIME_VIDEO_SINGLE_TOKENS }) return true
        if (containsSequence(tokens, "prime", "video") || containsSequence(tokens, "amazon", "prime")) return true
        if (containsSequence(tokens, "برايم", "فيديو") || containsSequence(tokens, "امازون", "برايم")) return true
        if (containsSequence(tokens, "اما", "زون", "برايم")) return true
        return false
    }

    private fun matchesSkySports(tokens: List<String>): Boolean {
        if (tokens.any { it in SKY_SPORTS_SINGLE_TOKENS }) return true
        if (containsSequence(tokens, "sky", "sport") || containsSequence(tokens, "sky", "sports")) return true
        if (containsSequence(tokens, "سكاي", "سبورت") || containsSequence(tokens, "سكاي", "سبورتس")) return true
        return false
    }

    private fun containsSequence(tokens: List<String>, vararg sequence: String): Boolean {
        if (tokens.size < sequence.size) return false
        val limit = tokens.size - sequence.size
        for (i in 0..limit) {
            var matched = true
            for (j in sequence.indices) {
                if (tokens[i + j] != sequence[j]) {
                    matched = false
                    break
                }
            }
            if (matched) return true
        }
        return false
    }
}

internal data class SessionFeaturedEntry(
    val subscriptionKey: String,
    val content: FeaturedContent,
    val isFallback: Boolean,
)

object FeaturedSessionStore {
    private val lock = Any()
    private var entry: SessionFeaturedEntry? = null

    internal fun get(subscriptionKey: String): SessionFeaturedEntry? = synchronized(lock) {
        entry?.takeIf { it.subscriptionKey == subscriptionKey }
    }

    internal fun put(subscriptionKey: String, content: FeaturedContent, isFallback: Boolean) = synchronized(lock) {
        entry = SessionFeaturedEntry(
            subscriptionKey = subscriptionKey,
            content = content,
            isFallback = isFallback,
        )
    }

    internal fun clearIfMatches(subscriptionKey: String) = synchronized(lock) {
        if (entry?.subscriptionKey == subscriptionKey) {
            entry = null
        }
    }

    @VisibleForTesting
    fun resetSession() = synchronized(lock) {
        entry = null
    }
}

data class FeaturedSelectionOutcome(
    val content: FeaturedContent?,
    val isFallback: Boolean,
)

object FeaturedContentSelector {
    fun selectForNewSession(
        liveChannels: List<Channel>,
        movies: List<Channel>,
        series: List<SeriesItem>,
        parentalControlEnabled: Boolean,
        lockedCategories: Set<String>,
        lastFeaturedKey: String?,
        random: Random = Random.Default,
    ): FeaturedSelectionOutcome {
        val lockedSet = lockedCategories.map { it.trim().lowercase(Locale.ROOT) }.toSet()

        val visibleLive = filterChannels(liveChannels, parentalControlEnabled, lockedSet)
        val visibleMovies = filterChannels(movies, parentalControlEnabled, lockedSet)
        val visibleSeries = filterSeries(series, parentalControlEnabled, lockedSet)

        val eligible = buildList<FeaturedContent> {
            for (ch in visibleLive) {
                val src = FeaturedSourceMatcher.matchChannel(ch) ?: continue
                add(FeaturedContent.LiveChannel(channel = ch, matchedSource = src))
            }
            for (movie in visibleMovies) {
                val src = FeaturedSourceMatcher.matchChannel(movie) ?: continue
                add(FeaturedContent.Movie(channel = movie, matchedSource = src))
            }
            for (sr in visibleSeries) {
                val src = FeaturedSourceMatcher.matchSeries(sr) ?: continue
                add(FeaturedContent.Series(series = sr, matchedSource = src))
            }
        }

        if (eligible.isNotEmpty()) {
            val candidates = if (!lastFeaturedKey.isNullOrBlank() && eligible.size > 1) {
                eligible.filter { it.selectionKey != lastFeaturedKey }.ifEmpty { eligible }
            } else {
                eligible
            }
            val chosen = candidates[random.nextInt(candidates.size)]
            return FeaturedSelectionOutcome(content = chosen, isFallback = false)
        }

        val fallbackChannel = visibleLive.firstOrNull { !it.logoUrl.isNullOrBlank() } ?: visibleLive.firstOrNull()
        return FeaturedSelectionOutcome(
            content = fallbackChannel?.let { FeaturedContent.LiveChannel(channel = it, matchedSource = null) },
            isFallback = true,
        )
    }

    fun isCategoryAllowed(
        categoryName: String?,
        parentalControlEnabled: Boolean,
        lockedCategories: Set<String>,
    ): Boolean {
        if (!parentalControlEnabled || lockedCategories.isEmpty()) return true
        val normalized = categoryName?.trim()?.lowercase(Locale.ROOT) ?: return true
        return normalized !in lockedCategories.map { it.trim().lowercase(Locale.ROOT) }.toSet()
    }

    private fun filterChannels(
        items: List<Channel>,
        parentalControlEnabled: Boolean,
        lockedSet: Set<String>,
    ): List<Channel> {
        if (!parentalControlEnabled || lockedSet.isEmpty()) return items
        return items.filter { ch ->
            val cat = ch.groupTitle?.trim()?.lowercase(Locale.ROOT)
            cat == null || cat !in lockedSet
        }
    }

    private fun filterSeries(
        items: List<SeriesItem>,
        parentalControlEnabled: Boolean,
        lockedSet: Set<String>,
    ): List<SeriesItem> {
        if (!parentalControlEnabled || lockedSet.isEmpty()) return items
        return items.filter { sr ->
            val cat = sr.categoryName?.trim()?.lowercase(Locale.ROOT)
            cat == null || cat !in lockedSet
        }
    }
}
