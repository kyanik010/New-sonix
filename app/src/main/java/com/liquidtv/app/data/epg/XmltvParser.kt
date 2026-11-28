package com.liquidtv.app.data.epg

import android.util.Xml
import com.liquidtv.app.data.local.entity.EpgProgramEntity
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.xmlpull.v1.XmlPullParser
import java.io.InputStream
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Streaming XMLTV parser for EPG guides (`xmltv.php` / `x-tvg-url`).
 * Keeps only programs relevant to the current/upcoming window so TV memory stays low.
 */
@Singleton
class XmltvParser @Inject constructor() {

    suspend fun parse(
        inputStream: InputStream,
        subscriptionId: String,
        channelTvgIdsFilter: Set<String>? = null,
        windowStartMs: Long = System.currentTimeMillis() - 3 * 3600_000L,
        windowEndMs: Long = System.currentTimeMillis() + 48 * 3600_000L,
        maxPrograms: Int = 40_000,
    ): List<EpgProgramEntity> {
        val programs = ArrayList<EpgProgramEntity>(512)
        val lowercaseFilter = channelTvgIdsFilter?.map { it.lowercase() }?.toSet()

        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(inputStream, "UTF-8")

        var inProgramme = false
        var currentChannelId: String? = null
        var currentStartMs: Long? = null
        var currentEndMs: Long? = null
        var currentTitle: String? = null
        var currentDesc: String? = null
        var currentCategory: String? = null
        var currentTag: String? = null
        var eventCount = 0

        var eventType = parser.eventType
        while (eventType != XmlPullParser.END_DOCUMENT) {
            eventCount++
            if (eventCount % 1000 == 0) {
                currentCoroutineContext().ensureActive()
            }
            when (eventType) {
                XmlPullParser.START_TAG -> {
                    val tagName = parser.name
                    if (tagName.equals("programme", ignoreCase = true)) {
                        val ch = parser.getAttributeValue(null, "channel")?.trim()
                        val startRaw = parser.getAttributeValue(null, "start")?.trim()
                        val stopRaw = parser.getAttributeValue(null, "stop")?.trim()
                        val startMs = parseXmltvTimestamp(startRaw)
                        val stopMs = parseXmltvTimestamp(stopRaw)
                        val matchesChannel = ch != null &&
                            (lowercaseFilter == null || ch.lowercase() in lowercaseFilter)
                        val inWindow = startMs != null && stopMs != null &&
                            stopMs >= windowStartMs && startMs <= windowEndMs

                        if (matchesChannel && inWindow) {
                            inProgramme = true
                            currentChannelId = ch
                            currentStartMs = startMs
                            currentEndMs = stopMs
                            currentTitle = null
                            currentDesc = null
                            currentCategory = null
                        } else {
                            inProgramme = false
                        }
                    } else if (inProgramme) {
                        currentTag = tagName.lowercase()
                    }
                }
                XmlPullParser.TEXT -> {
                    if (inProgramme && currentTag != null) {
                        val text = parser.text?.trim().orEmpty()
                        if (text.isNotEmpty()) {
                            when (currentTag) {
                                "title" -> if (currentTitle == null) currentTitle = text
                                "desc" -> if (currentDesc == null) currentDesc = text
                                "category" -> if (currentCategory == null) currentCategory = text
                            }
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name.equals("programme", ignoreCase = true) && inProgramme) {
                        val ch = currentChannelId
                        val start = currentStartMs
                        val end = currentEndMs
                        val title = currentTitle
                        if (ch != null && start != null && end != null && !title.isNullOrBlank()) {
                            programs.add(
                                EpgProgramEntity(
                                    subscriptionId = subscriptionId,
                                    channelTvgId = ch,
                                    title = title,
                                    description = currentDesc,
                                    startTimeMs = start,
                                    endTimeMs = end,
                                    category = currentCategory,
                                ),
                            )
                            if (programs.size >= maxPrograms) {
                                return programs
                            }
                        }
                        inProgramme = false
                        currentTag = null
                    } else {
                        currentTag = null
                    }
                }
            }
            eventType = parser.next()
        }
        return programs
    }

    companion object {
        private val UTC_TIME_ZONE: TimeZone = TimeZone.getTimeZone("UTC")

        /**
         * Fast zero-regex parser for XMLTV timestamps such as:
         * - `20261123143000 +0300`
         * - `20261123143000 -0500`
         * - `20261123143000 +0000`
         * - `20261123143000` (defaults to UTC)
         */
        fun parseXmltvTimestamp(raw: String?): Long? {
            if (raw.isNullOrBlank()) return null
            val n = raw.length
            var idx = 0
            while (idx < n && raw[idx].isWhitespace()) idx++
            var dateEnd = idx
            while (dateEnd < n && !raw[dateEnd].isWhitespace()) dateEnd++
            val dateLen = dateEnd - idx
            if (dateLen < 12) return null

            val year = parseDigits(raw, idx, 4) ?: return null
            val month = parseDigits(raw, idx + 4, 2) ?: return null
            val day = parseDigits(raw, idx + 6, 2) ?: return null
            val hour = parseDigits(raw, idx + 8, 2) ?: return null
            val minute = parseDigits(raw, idx + 10, 2) ?: return null
            val second = if (dateLen >= 14) {
                parseDigits(raw, idx + 12, 2) ?: return null
            } else {
                0
            }

            if (month !in 1..12 || day !in 1..31 || hour !in 0..23 || minute !in 0..59 || second !in 0..59) {
                return null
            }

            var tzStart = dateEnd
            while (tzStart < n && raw[tzStart].isWhitespace()) tzStart++
            var tzEnd = tzStart
            while (tzEnd < n && !raw[tzEnd].isWhitespace()) tzEnd++

            val tzOffsetMs: Long?
            var fallbackZone: TimeZone = UTC_TIME_ZONE
            if (tzStart >= tzEnd) {
                tzOffsetMs = 0L
            } else {
                val tzLen = tzEnd - tzStart
                val numericOffset = if (tzLen == 5 && (raw[tzStart] == '+' || raw[tzStart] == '-')) {
                    parseNumericTzOffsetMs(raw, tzStart)
                } else null

                if (numericOffset != null) {
                    tzOffsetMs = numericOffset
                } else {
                    val tzToken = raw.substring(tzStart, tzEnd)
                    if (tzToken.equals("UTC", ignoreCase = true) || tzToken == "Z") {
                        tzOffsetMs = 0L
                    } else {
                        tzOffsetMs = null
                        fallbackZone = TimeZone.getTimeZone(tzToken)
                    }
                }
            }

            return try {
                val cal = GregorianCalendar(fallbackZone, Locale.US).apply {
                    isLenient = true
                    clear()
                    set(year, month - 1, day, hour, minute, second)
                }
                val utcOrZoneMs = cal.timeInMillis
                if (tzOffsetMs != null) utcOrZoneMs - tzOffsetMs else utcOrZoneMs
            } catch (_: Exception) {
                null
            }
        }

        private fun parseDigits(src: String, start: Int, count: Int): Int? {
            if (start + count > src.length) return null
            var value = 0
            for (i in 0 until count) {
                val c = src[start + i]
                if (c < '0' || c > '9') return null
                value = value * 10 + (c - '0')
            }
            return value
        }

        private fun parseNumericTzOffsetMs(src: String, start: Int): Long? {
            val sign = when (src[start]) {
                '+' -> 1L
                '-' -> -1L
                else -> return null
            }
            val hours = parseDigits(src, start + 1, 2) ?: return null
            val minutes = parseDigits(src, start + 3, 2) ?: return null
            if (minutes > 59) return null
            return sign * ((hours * 60L + minutes) * 60_000L)
        }
    }
}
