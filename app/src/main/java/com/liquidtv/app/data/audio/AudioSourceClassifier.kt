package com.liquidtv.app.data.audio

import com.liquidtv.app.domain.model.AudioBrandFilter
import com.liquidtv.app.domain.model.AudioChannelBrand
import com.liquidtv.app.domain.model.ExternalAudioChannel

/**
 * Strict allow-list classifier and ranker for supported external audio brands
 * (beIN SPORTS & ALWAN), excluding VOD/movie/series entries.
 */
object AudioSourceClassifier {
    private val diacritics = Regex("[\\u064B-\\u065F\\u0670]")
    private val alefVariants = Regex("[أإآٱ]")
    private val separators = Regex("[^a-z0-9\\u0600-\\u06FF]+")
    private val firstDigits = Regex("""(\d+)""")

    private val nonLiveTerms = listOf(
        "movie", "movies", "film", "films", "cinema", "series", "serial", "episode", "episodes",
        "season", "vod", "مشاهدة", "فيلم", "افلام", "سينما", "مسلسل", "مسلسلات",
        "حلقة", "حلقات", "موسم", "الموسم",
    )

    private val episodePattern = Regex(
        """(^| )(s[0-9]{1,2}e[0-9]{1,3}|season [0-9]+ episode [0-9]+|episode [0-9]+)( |$)""",
    )

    private val beinPhrases = listOf(
        "bein sports", "bein sport", "beinsports", "beinsport",
        "be in sports", "be in sport",
        "بي ان سبورت", "بين سبورت", "بين سبورتس", "بيان سبورت",
    )

    private val alwanPhrases = listOf("alwan", "al wan", "elwan", "الوان")

    private val nonLivePhraseWords: List<List<String>> = nonLiveTerms.map(::toNormalizedWords)
    private val beinPhraseWords: List<List<String>> = beinPhrases.map(::toNormalizedWords)
    private val alwanPhraseWords: List<List<String>> = alwanPhrases.map(::toNormalizedWords)

    private val qualityLevels = listOf(
        0 to Regex("""(^| )sd( |$)"""),
        1 to Regex("""(^| )360p?( |$)"""),
        2 to Regex("""(^| )480p?( |$)"""),
        3 to Regex("""(^| )576p?( |$)"""),
        4 to Regex("""(^| )(720p?|hd)( |$)"""),
        5 to Regex("""(^| )(1080p?|fhd|full hd)( |$)"""),
        6 to Regex("""(^| )(1440p?|qhd)( |$)"""),
        7 to Regex("""(^| )(2160p?|uhd|4k)( |$)"""),
        8 to Regex("""(^| )(4320p?|8k)( |$)"""),
    )

    fun normalize(value: String?): String {
        if (value.isNullOrBlank()) return ""
        return value.trim()
            .replace(diacritics, "")
            .replace(alefVariants, "ا")
            .replace("ة", "ه")
            .replace("ى", "ي")
            .lowercase()
            .replace(separators, " ")
            .trim()
    }

    private fun toNormalizedWords(value: String): List<String> {
        val normalized = normalize(value)
        if (normalized.isEmpty()) return emptyList()
        return splitNormalizedWords(normalized)
    }

    private fun splitNormalizedWords(normalizedText: String): List<String> {
        if (normalizedText.isEmpty()) return emptyList()
        val words = ArrayList<String>(8)
        var start = 0
        val len = normalizedText.length
        while (start < len) {
            while (start < len && normalizedText[start] == ' ') start++
            if (start >= len) break
            var end = start
            while (end < len && normalizedText[end] != ' ') end++
            words.add(normalizedText.substring(start, end))
            start = end + 1
        }
        return words
    }

    private fun hasPhraseWords(textWords: List<String>, phraseWords: List<String>): Boolean {
        val pSize = phraseWords.size
        if (pSize == 0 || textWords.size < pSize) return false
        val lastStart = textWords.size - pSize
        for (i in 0..lastStart) {
            var matched = true
            for (j in 0 until pSize) {
                if (textWords[i + j] != phraseWords[j]) {
                    matched = false
                    break
                }
            }
            if (matched) return true
        }
        return false
    }

    internal fun joinNormalized(first: String, second: String): String = when {
        first.isNotEmpty() && second.isNotEmpty() -> "$first $second"
        first.isNotEmpty() -> first
        else -> second
    }

    internal fun classifyNormalized(normalizedText: String): AudioChannelBrand {
        if (normalizedText.isBlank()) return AudioChannelBrand.OTHER
        val textWords = splitNormalizedWords(normalizedText)
        if (textWords.isEmpty()) return AudioChannelBrand.OTHER

        if (nonLivePhraseWords.any { hasPhraseWords(textWords, it) } || episodePattern.containsMatchIn(normalizedText)) {
            return AudioChannelBrand.OTHER
        }

        if (beinPhraseWords.any { hasPhraseWords(textWords, it) }) return AudioChannelBrand.BEIN_SPORTS
        if (alwanPhraseWords.any { hasPhraseWords(textWords, it) }) return AudioChannelBrand.ALWAN
        return AudioChannelBrand.OTHER
    }

    fun classify(name: String?, categoryName: String? = null): AudioChannelBrand {
        val normalizedName = normalize(name)
        val normalizedCategory = normalize(categoryName)
        return classifyNormalized(joinNormalized(normalizedName, normalizedCategory))
    }

    fun isAudioCandidate(name: String?, categoryName: String? = null): Boolean =
        classify(name, categoryName) != AudioChannelBrand.OTHER

    /**
     * Ascending quality rank: SD/low resolutions first (less bandwidth because
     * secondary player disables video), then HD/FHD/UHD/4K/8K, unknown last (99).
     */
    fun qualityRank(name: String?, categoryName: String? = null): Int {
        if (name.isNullOrBlank() && categoryName.isNullOrBlank()) return 99
        val normalizedName = normalize(name)
        val normalizedCategory = normalize(categoryName)
        return qualityRankNormalized(joinNormalized(normalizedName, normalizedCategory))
    }

    internal fun qualityRankNormalized(normalizedText: String): Int {
        if (normalizedText.isEmpty()) return 99
        for (i in qualityLevels.lastIndex downTo 0) {
            val (rank, pattern) = qualityLevels[i]
            if (pattern.containsMatchIn(normalizedText)) {
                return rank
            }
        }
        return 99
    }

    fun qualityLabel(rank: Int): String = when (rank) {
        0 -> "SD"
        1 -> "360p"
        2 -> "480p"
        3 -> "576p"
        4 -> "HD"
        5 -> "FHD"
        6 -> "QHD"
        7 -> "4K"
        8 -> "8K"
        else -> ""
    }

    private class ChannelSortEntry(
        val channel: ExternalAudioChannel,
        val brandRank: Int,
        val sortNumber: Int,
        val normalizedName: String,
    ) : Comparable<ChannelSortEntry> {
        override fun compareTo(other: ChannelSortEntry): Int {
            var cmp = brandRank.compareTo(other.brandRank)
            if (cmp != 0) return cmp
            cmp = channel.qualityRank.compareTo(other.channel.qualityRank)
            if (cmp != 0) return cmp
            cmp = sortNumber.compareTo(other.sortNumber)
            if (cmp != 0) return cmp
            return normalizedName.compareTo(other.normalizedName)
        }
    }

    fun sortChannels(channels: List<ExternalAudioChannel>): List<ExternalAudioChannel> {
        if (channels.size <= 1) return channels.toList()
        val entries = ArrayList<ChannelSortEntry>(channels.size)
        for (channel in channels) {
            val brandRank = when (channel.brand) {
                AudioChannelBrand.BEIN_SPORTS -> 0
                AudioChannelBrand.ALWAN -> 1
                AudioChannelBrand.OTHER -> 2
            }
            entries.add(
                ChannelSortEntry(
                    channel = channel,
                    brandRank = brandRank,
                    sortNumber = extractSortNumber(channel.name, channel.number),
                    normalizedName = normalize(channel.name),
                ),
            )
        }
        entries.sort()
        return entries.map { it.channel }
    }

    fun filterChannels(
        channels: List<ExternalAudioChannel>,
        brandFilter: AudioBrandFilter,
        query: String,
    ): List<ExternalAudioChannel> {
        val normalizedQuery = normalize(query)
        return channels.filter { channel ->
            val matchesBrand = when (brandFilter) {
                AudioBrandFilter.ALL -> true
                AudioBrandFilter.BEIN_SPORTS -> channel.brand == AudioChannelBrand.BEIN_SPORTS
                AudioBrandFilter.ALWAN -> channel.brand == AudioChannelBrand.ALWAN
            }
            if (!matchesBrand) return@filter false
            if (normalizedQuery.isBlank()) return@filter true
            val brandAliases = when (channel.brand) {
                AudioChannelBrand.BEIN_SPORTS -> "bein sports بي ان سبورت بين سبورت"
                AudioChannelBrand.ALWAN -> "alwan الوان"
                AudioChannelBrand.OTHER -> ""
            }
            val searchable = normalize("${channel.name} ${channel.categoryName} ${channel.number} ${channel.qualityLabel} $brandAliases")
            searchable.contains(normalizedQuery)
        }
    }

    private fun extractSortNumber(name: String, chNo: String): Int {
        val fromName = firstDigits.find(name)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (fromName != null) return fromName
        return chNo.toIntOrNull() ?: Int.MAX_VALUE
    }
}
