package com.liquidtv.app.data.remote

import android.util.JsonReader
import android.util.JsonToken
import android.util.MalformedJsonException
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.EOFException
import java.io.IOException
import java.io.Reader
import java.io.StringReader

class XtreamHttpException(
    val code: Int,
    message: String = "Server returned HTTP $code",
) : IOException(message)

class XtreamParseException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

enum class XtreamAuthFailureReason {
    INVALID_CREDENTIALS,
    EXPIRED,
    SUSPENDED,
}

class XtreamAuthException(
    val reason: XtreamAuthFailureReason,
    message: String,
) : SecurityException(message)

enum class XtreamNetworkFailureKind {
    DNS,
    TIMEOUT,
    TLS,
    CONNECT,
}

class XtreamNetworkException(
    val kind: XtreamNetworkFailureKind,
    val rootCauseType: String,
    message: String,
) : IOException(message)

/**
 * Xtream Codes server & user info returned by `player_api.php`.
 * Uses defensive JSON parsing because real-world IPTV panels vary wildly
 * in types (e.g., `auth` as 1 vs "1", `stream_id` as Int vs String, `exp_date` as null/"null"/epoch).
 */
data class XtreamAuthResponse(
    val userInfo: XtreamUserInfo?,
    val serverInfo: XtreamServerInfo?,
)

data class XtreamUserInfo(
    val username: String?,
    val status: String?,
    val auth: Int,
    val expDateEpochSec: Long?,
    val isTrial: Boolean?,
    val activeConnections: Int?,
    val maxConnections: Int?,
    val allowedOutputFormats: List<String>,
)

data class XtreamServerInfo(
    val url: String?,
    val port: String?,
    val httpsPort: String?,
    val serverProtocol: String?,
    val timezone: String?,
    val timeNow: String?,
)

data class XtreamCategoryDto(
    val categoryId: String,
    val categoryName: String,
)

data class XtreamLiveStreamDto(
    val streamId: String,
    val name: String,
    val streamIcon: String?,
    val epgChannelId: String?,
    val categoryId: String?,
    val num: Int?,
    val directSource: String?,
)

data class XtreamVodStreamDto(
    val streamId: String,
    val name: String,
    val streamIcon: String?,
    val categoryId: String?,
    val containerExtension: String?,
    val rating: String?,
    val directSource: String?,
)

data class XtreamSeriesDto(
    val seriesId: String,
    val name: String,
    val cover: String?,
    val plot: String?,
    val cast: String?,
    val director: String?,
    val genre: String?,
    val releaseDate: String?,
    val rating: String?,
    val lastModified: Long?,
    val categoryId: String?,
)

data class XtreamSeriesInfoDto(
    val plot: String?,
    val cast: String?,
    val director: String?,
    val genre: String?,
    val releaseDate: String?,
    val rating: String?,
    val cover: String?,
    val episodes: List<XtreamEpisodeDto>,
)

data class XtreamEpisodeDto(
    val id: String,
    val episodeNum: Int,
    val seasonNumber: Int,
    val title: String,
    val containerExtension: String?,
    val plot: String?,
    val durationSec: Int?,
    val coverUrl: String?,
    val directSource: String?,
)

data class XtreamShortEpgItemDto(
    val title: String,
    val description: String?,
    val startTimestampSec: Long?,
    val stopTimestampSec: Long?,
    val startText: String?,
    val endText: String?,
)

object XtreamJsonParser {

    fun parseAuth(rawJson: String): XtreamAuthResponse {
        val root = JSONObject(rawJson)
        val userObj = root.optJSONObject("user_info")
        val serverObj = root.optJSONObject("server_info")

        val userFormats = userObj?.optStringList("allowed_output_formats").orEmpty()
        val serverFormats = serverObj?.optStringList("allowed_output_formats").orEmpty()
        val effectiveFormats = (userFormats + serverFormats)
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() && it != "null" }
            .distinct()

        val userInfo = userObj?.let { u ->
            val authInt = u.optFlexibleInt("auth") ?: 0
            val expSec = u.optFlexibleLong("exp_date")?.takeIf { it > 0 }
            val trial = u.optFlexibleInt("is_trial")?.let { it == 1 }
            val activeCons = u.optFlexibleInt("active_cons")
            val maxCons = u.optFlexibleInt("max_connections")
            XtreamUserInfo(
                username = u.optCleanString("username"),
                status = u.optCleanString("status"),
                auth = authInt,
                expDateEpochSec = expSec,
                isTrial = trial,
                activeConnections = activeCons,
                maxConnections = maxCons,
                allowedOutputFormats = effectiveFormats,
            )
        }

        val serverInfo = serverObj?.let { s ->
            XtreamServerInfo(
                url = s.optCleanString("url"),
                port = s.optCleanString("port"),
                httpsPort = s.optCleanString("https_port"),
                serverProtocol = s.optCleanString("server_protocol"),
                timezone = s.optCleanString("timezone"),
                timeNow = s.optCleanString("time_now"),
            )
        }

        return XtreamAuthResponse(userInfo = userInfo, serverInfo = serverInfo)
    }

    inline fun <T> parseStrict(
        readerInput: Reader,
        endpointName: String = "Xtream response",
        parseArray: (JsonReader) -> List<T>,
    ): List<T> {
        val reader = JsonReader(readerInput).apply { isLenient = false }
        return try {
            val firstToken = reader.peek()
            if (firstToken != JsonToken.BEGIN_ARRAY) {
                throw XtreamParseException("Invalid $endpointName: expected JSON array but got $firstToken")
            }
            val items = parseArray(reader)
            val trailing = reader.peek()
            if (trailing != JsonToken.END_DOCUMENT) {
                throw XtreamParseException("Unexpected trailing JSON token in $endpointName: $trailing")
            }
            items
        } catch (e: XtreamParseException) {
            throw e
        } catch (e: EOFException) {
            throw XtreamParseException("Empty or truncated $endpointName JSON", e)
        } catch (e: MalformedJsonException) {
            throw XtreamParseException("Malformed $endpointName JSON", e)
        } catch (e: IllegalStateException) {
            throw XtreamParseException("Invalid $endpointName JSON structure", e)
        } catch (e: NumberFormatException) {
            throw XtreamParseException("Invalid number in $endpointName JSON", e)
        } catch (e: IOException) {
            throw XtreamParseException("Failed to parse $endpointName JSON", e)
        }
    }

    inline fun <T> parseStrict(
        rawJson: String,
        endpointName: String = "Xtream response",
        parseArray: (JsonReader) -> List<T>,
    ): List<T> {
        val trimmed = rawJson.trimStart()
        if (trimmed.isEmpty()) {
            throw XtreamParseException("Empty $endpointName payload")
        }
        return StringReader(trimmed).use { parseStrict(it, endpointName, parseArray) }
    }

    fun parseCategoriesStrict(rawJson: String): List<XtreamCategoryDto> =
        parseStrict(rawJson, "categories") { readCategoriesArray(it) }

    fun parseCategoriesStrict(readerInput: Reader): List<XtreamCategoryDto> =
        parseStrict(readerInput, "categories") { readCategoriesArray(it) }

    fun parseLiveStreamsStrict(rawJson: String): List<XtreamLiveStreamDto> =
        parseStrict(rawJson, "live streams") { readLiveStreamsArray(it) }

    fun parseLiveStreamsStrict(readerInput: Reader): List<XtreamLiveStreamDto> =
        parseStrict(readerInput, "live streams") { readLiveStreamsArray(it) }

    fun parseVodStreamsStrict(rawJson: String): List<XtreamVodStreamDto> =
        parseStrict(rawJson, "vod streams") { readVodStreamsArray(it) }

    fun parseVodStreamsStrict(readerInput: Reader): List<XtreamVodStreamDto> =
        parseStrict(readerInput, "vod streams") { readVodStreamsArray(it) }

    fun parseSeriesListStrict(rawJson: String): List<XtreamSeriesDto> =
        parseStrict(rawJson, "series list") { readSeriesListArray(it) }

    fun parseSeriesListStrict(readerInput: Reader): List<XtreamSeriesDto> =
        parseStrict(readerInput, "series list") { readSeriesListArray(it) }

    fun parseCategories(rawJson: String): List<XtreamCategoryDto> {
        val trimmed = rawJson.trimStart()
        if (!trimmed.startsWith("[")) return emptyList()
        return StringReader(trimmed).use { parseCategories(it) }
    }

    fun parseCategories(readerInput: Reader): List<XtreamCategoryDto> {
        val reader = JsonReader(readerInput).apply { isLenient = true }
        val firstToken = try {
            reader.peek()
        } catch (_: EOFException) {
            return emptyList()
        }
        if (firstToken != JsonToken.BEGIN_ARRAY) return emptyList()
        return readCategoriesArray(reader)
    }

    fun readCategoriesArray(reader: JsonReader): List<XtreamCategoryDto> {
        val result = ArrayList<XtreamCategoryDto>(64)
        reader.beginArray()
        while (reader.hasNext()) {
            if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                reader.skipValue()
                continue
            }
            var id: String? = null
            var name: String? = null
            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "category_id" -> id = reader.nextCleanString()
                    "category_name" -> name = reader.nextCleanString()
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
            if (id != null && name != null) {
                result.add(XtreamCategoryDto(categoryId = id, categoryName = name))
            }
        }
        reader.endArray()
        return result
    }

    fun parseLiveStreams(rawJson: String): List<XtreamLiveStreamDto> {
        val trimmed = rawJson.trimStart()
        if (!trimmed.startsWith("[")) return emptyList()
        return StringReader(trimmed).use { parseLiveStreams(it) }
    }

    fun parseLiveStreams(readerInput: Reader): List<XtreamLiveStreamDto> {
        val reader = JsonReader(readerInput).apply { isLenient = true }
        val firstToken = try {
            reader.peek()
        } catch (_: EOFException) {
            return emptyList()
        }
        if (firstToken != JsonToken.BEGIN_ARRAY) return emptyList()
        return readLiveStreamsArray(reader)
    }

    fun readLiveStreamsArray(reader: JsonReader): List<XtreamLiveStreamDto> {
        val result = ArrayList<XtreamLiveStreamDto>(256)
        reader.beginArray()
        while (reader.hasNext()) {
            if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                reader.skipValue()
                continue
            }
            var id: String? = null
            var name: String? = null
            var icon: String? = null
            var epgId: String? = null
            var catId: String? = null
            var num: Int? = null
            var directSource: String? = null
            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "stream_id" -> id = reader.nextCleanString()
                    "name" -> name = reader.nextCleanString()
                    "stream_icon" -> icon = reader.nextCleanString()
                    "epg_channel_id" -> epgId = reader.nextCleanString()
                    "category_id" -> catId = reader.nextCleanString()
                    "num" -> num = reader.nextFlexibleInt()
                    "direct_source" -> directSource = reader.nextCleanString()
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
            val resolvedId = id ?: continue
            result.add(
                XtreamLiveStreamDto(
                    streamId = resolvedId,
                    name = name ?: "Channel $resolvedId",
                    streamIcon = icon,
                    epgChannelId = epgId,
                    categoryId = catId,
                    num = num,
                    directSource = directSource,
                ),
            )
        }
        reader.endArray()
        return result
    }

    fun parseVodStreams(rawJson: String): List<XtreamVodStreamDto> {
        val trimmed = rawJson.trimStart()
        if (!trimmed.startsWith("[")) return emptyList()
        return StringReader(trimmed).use { parseVodStreams(it) }
    }

    fun parseVodStreams(readerInput: Reader): List<XtreamVodStreamDto> {
        val reader = JsonReader(readerInput).apply { isLenient = true }
        val firstToken = try {
            reader.peek()
        } catch (_: EOFException) {
            return emptyList()
        }
        if (firstToken != JsonToken.BEGIN_ARRAY) return emptyList()
        return readVodStreamsArray(reader)
    }

    fun readVodStreamsArray(reader: JsonReader): List<XtreamVodStreamDto> {
        val result = ArrayList<XtreamVodStreamDto>(256)
        reader.beginArray()
        while (reader.hasNext()) {
            if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                reader.skipValue()
                continue
            }
            var id: String? = null
            var name: String? = null
            var icon: String? = null
            var catId: String? = null
            var ext: String? = null
            var rating: String? = null
            var directSource: String? = null
            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "stream_id" -> id = reader.nextCleanString()
                    "name" -> name = reader.nextCleanString()
                    "stream_icon" -> icon = reader.nextCleanString()
                    "category_id" -> catId = reader.nextCleanString()
                    "container_extension" -> ext = reader.nextCleanString()
                    "rating" -> rating = reader.nextCleanString()
                    "direct_source" -> directSource = reader.nextCleanString()
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
            val resolvedId = id ?: continue
            result.add(
                XtreamVodStreamDto(
                    streamId = resolvedId,
                    name = name ?: "Movie $resolvedId",
                    streamIcon = icon,
                    categoryId = catId,
                    containerExtension = ext,
                    rating = rating,
                    directSource = directSource,
                ),
            )
        }
        reader.endArray()
        return result
    }

    fun parseSeriesList(rawJson: String): List<XtreamSeriesDto> {
        val trimmed = rawJson.trimStart()
        if (!trimmed.startsWith("[")) return emptyList()
        return StringReader(trimmed).use { parseSeriesList(it) }
    }

    fun parseSeriesList(readerInput: Reader): List<XtreamSeriesDto> {
        val reader = JsonReader(readerInput).apply { isLenient = true }
        val firstToken = try {
            reader.peek()
        } catch (_: EOFException) {
            return emptyList()
        }
        if (firstToken != JsonToken.BEGIN_ARRAY) return emptyList()
        return readSeriesListArray(reader)
    }

    fun readSeriesListArray(reader: JsonReader): List<XtreamSeriesDto> {
        val result = ArrayList<XtreamSeriesDto>(256)
        reader.beginArray()
        while (reader.hasNext()) {
            if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                reader.skipValue()
                continue
            }
            var id: String? = null
            var name: String? = null
            var cover: String? = null
            var plot: String? = null
            var cast: String? = null
            var director: String? = null
            var genre: String? = null
            var releaseDateUpper: String? = null
            var releaseDateSnake: String? = null
            var rating: String? = null
            var lastModified: Long? = null
            var catId: String? = null
            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "series_id" -> id = reader.nextCleanString()
                    "name" -> name = reader.nextCleanString()
                    "cover" -> cover = reader.nextCleanString()
                    "plot" -> plot = reader.nextCleanString()
                    "cast" -> cast = reader.nextCleanString()
                    "director" -> director = reader.nextCleanString()
                    "genre" -> genre = reader.nextCleanString()
                    "releaseDate" -> releaseDateUpper = reader.nextCleanString()
                    "release_date" -> releaseDateSnake = reader.nextCleanString()
                    "rating" -> rating = reader.nextCleanString()
                    "last_modified" -> lastModified = reader.nextFlexibleLong()
                    "category_id" -> catId = reader.nextCleanString()
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
            val resolvedId = id ?: continue
            result.add(
                XtreamSeriesDto(
                    seriesId = resolvedId,
                    name = name ?: "Series $resolvedId",
                    cover = cover,
                    plot = plot,
                    cast = cast,
                    director = director,
                    genre = genre,
                    releaseDate = releaseDateUpper ?: releaseDateSnake,
                    rating = rating,
                    lastModified = lastModified,
                    categoryId = catId,
                ),
            )
        }
        reader.endArray()
        return result
    }

    private fun JsonReader.nextCleanString(): String? = when (peek()) {
        JsonToken.NULL -> {
            nextNull()
            null
        }
        JsonToken.STRING, JsonToken.NUMBER -> {
            val raw = nextString().trim()
            raw.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
        }
        else -> {
            skipValue()
            null
        }
    }

    private fun JsonReader.nextFlexibleInt(): Int? {
        val s = nextCleanString() ?: return null
        return s.toIntOrNull() ?: s.toDoubleOrNull()?.toInt()
    }

    private fun JsonReader.nextFlexibleLong(): Long? {
        val s = nextCleanString() ?: return null
        return s.toLongOrNull() ?: s.toDoubleOrNull()?.toLong()
    }

    fun parseSeriesInfo(rawJson: String): XtreamSeriesInfoDto {
        val root = try {
            JSONObject(rawJson)
        } catch (e: JSONException) {
            throw XtreamParseException("Invalid series info payload", e)
        }
        val info = root.optJSONObject("info")
        val episodesList = mutableListOf<XtreamEpisodeDto>()
        val episodesAny = root.opt("episodes")

        when (episodesAny) {
            is JSONObject -> {
                val keys = episodesAny.keys()
                while (keys.hasNext()) {
                    val seasonKey = keys.next()
                    val arr = episodesAny.optJSONArray(seasonKey) ?: continue
                    val fallbackSeason = seasonKey.toIntOrNull() ?: 1
                    parseEpisodeArray(arr, fallbackSeason, episodesList)
                }
            }
            is JSONArray -> {
                for (i in 0 until episodesAny.length()) {
                    val item = episodesAny.opt(i)
                    if (item is JSONArray) {
                        parseEpisodeArray(item, i + 1, episodesList)
                    } else if (item is JSONObject) {
                        parseEpisodeObject(item, 1)?.let { episodesList.add(it) }
                    }
                }
            }
        }

        return XtreamSeriesInfoDto(
            plot = info?.optCleanString("plot"),
            cast = info?.optCleanString("cast"),
            director = info?.optCleanString("director"),
            genre = info?.optCleanString("genre"),
            releaseDate = info?.optCleanString("releaseDate") ?: info?.optCleanString("release_date"),
            rating = info?.optCleanString("rating"),
            cover = info?.optCleanString("cover"),
            episodes = episodesList,
        )
    }

    fun parseShortEpg(rawJson: String): List<XtreamShortEpgItemDto> {
        val root = JSONObject(rawJson)
        val arr = root.optJSONArray("epg_listings") ?: return emptyList()
        val result = mutableListOf<XtreamShortEpgItemDto>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val rawTitle = obj.optCleanString("title") ?: continue
            val title = decodeBase64IfEncoded(rawTitle)
            val rawDesc = obj.optCleanString("description")
            val desc = rawDesc?.let { decodeBase64IfEncoded(it) }
            result.add(
                XtreamShortEpgItemDto(
                    title = title,
                    description = desc,
                    startTimestampSec = obj.optFlexibleLong("start_timestamp"),
                    stopTimestampSec = obj.optFlexibleLong("stop_timestamp"),
                    startText = obj.optCleanString("start"),
                    endText = obj.optCleanString("end"),
                ),
            )
        }
        return result
    }

    private fun parseEpisodeArray(
        arr: JSONArray,
        fallbackSeason: Int,
        out: MutableList<XtreamEpisodeDto>,
    ) {
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            parseEpisodeObject(obj, fallbackSeason)?.let { out.add(it) }
        }
    }

    private fun parseEpisodeObject(obj: JSONObject, fallbackSeason: Int): XtreamEpisodeDto? {
        val id = obj.optCleanString("id") ?: return null
        val epNum = obj.optFlexibleInt("episode_num") ?: 1
        val season = obj.optFlexibleInt("season") ?: fallbackSeason
        val title = obj.optCleanString("title") ?: "Episode $epNum"
        val infoObj = obj.optJSONObject("info")
        return XtreamEpisodeDto(
            id = id,
            episodeNum = epNum,
            seasonNumber = season,
            title = title,
            containerExtension = obj.optCleanString("container_extension"),
            plot = infoObj?.optCleanString("plot"),
            durationSec = infoObj?.optFlexibleInt("duration_secs"),
            coverUrl = infoObj?.optCleanString("movie_image"),
            directSource = obj.optCleanString("direct_source"),
        )
    }

    private fun decodeBase64IfEncoded(text: String): String {
        if (text.isBlank()) return text
        // Xtream panels commonly base64-encode EPG titles & descriptions
        if (text.length % 4 == 0 && text.matches(Regex("^[A-Za-z0-9+/]+={0,2}$"))) {
            return try {
                val decoded = String(android.util.Base64.decode(text, android.util.Base64.DEFAULT), Charsets.UTF_8)
                if (decoded.isNotBlank() && decoded.none { it.code < 9 }) decoded else text
            } catch (_: Exception) {
                text
            }
        }
        return text
    }

    private fun JSONObject.optCleanString(key: String): String? {
        if (!has(key) || isNull(key)) return null
        val raw = opt(key)?.toString()?.trim() ?: return null
        return raw.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
    }

    private fun JSONObject.optFlexibleInt(key: String): Int? {
        val s = optCleanString(key) ?: return null
        return s.toIntOrNull() ?: s.toDoubleOrNull()?.toInt()
    }

    private fun JSONObject.optFlexibleLong(key: String): Long? {
        val s = optCleanString(key) ?: return null
        return s.toLongOrNull() ?: s.toDoubleOrNull()?.toLong()
    }

    private fun JSONObject.optStringList(key: String): List<String> {
        if (!has(key) || isNull(key)) return emptyList()
        val raw = opt(key) ?: return emptyList()
        return when (raw) {
            is JSONArray -> buildList {
                for (i in 0 until raw.length()) {
                    val value = raw.optString(i).trim()
                    if (value.isNotEmpty() && !value.equals("null", ignoreCase = true)) {
                        add(value)
                    }
                }
            }
            is String -> raw.split(',').map { it.trim() }
                .filter { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
            else -> emptyList()
        }
    }
}
