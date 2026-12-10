package com.bitperfect.core.services

import com.bitperfect.core.utils.AppLogger
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.text.Normalizer
import java.util.Locale

data class ArtistMetadataResult(
    val artistName: String,
    val biography: String? = null,
    val imageUrl: String? = null,
    val genre: String? = null,
    val style: String? = null,
    val mood: String? = null,
    val country: String? = null,
    val formedYear: String? = null,
    val label: String? = null,
    val musicBrainzArtistId: String? = null,
    val rawAudioDbJson: String? = null
) {
    fun toAudioDbJsonString(): String {
        val baseRoot = rawAudioDbJson?.let { raw ->
            runCatching { JSONObject(raw) }.getOrNull()
        } ?: JSONObject()

        val artistsArr = baseRoot.optJSONArray("artists") ?: JSONArray()
        val entry = if (artistsArr.length() > 0) {
            artistsArr.optJSONObject(0) ?: JSONObject()
        } else {
            JSONObject()
        }

        if (entry.optString("strArtist", "").isBlank()) {
            entry.put("strArtist", artistName)
        }
        biography?.takeIf { it.isNotBlank() }?.let {
            if (cleanString(entry, "strBiographyEN") == null) {
                entry.put("strBiographyEN", it)
            }
        }
        imageUrl?.takeIf { it.isNotBlank() }?.let {
            if (cleanString(entry, "strArtistThumb") == null) {
                entry.put("strArtistThumb", it)
            }
        }
        genre?.takeIf { it.isNotBlank() && cleanString(entry, "strGenre") == null }?.let {
            entry.put("strGenre", it)
        }
        style?.takeIf { it.isNotBlank() && cleanString(entry, "strStyle") == null }?.let {
            entry.put("strStyle", it)
        }
        mood?.takeIf { it.isNotBlank() && cleanString(entry, "strMood") == null }?.let {
            entry.put("strMood", it)
        }
        country?.takeIf { it.isNotBlank() && cleanString(entry, "strCountry") == null }?.let {
            entry.put("strCountry", it)
        }
        formedYear?.takeIf { it.isNotBlank() && cleanString(entry, "intFormedYear") == null }?.let {
            entry.put("intFormedYear", it)
        }
        label?.takeIf { it.isNotBlank() && cleanString(entry, "strLabel") == null }?.let {
            entry.put("strLabel", it)
        }
        musicBrainzArtistId?.takeIf { it.isNotBlank() && cleanString(entry, "strMusicBrainzID") == null }?.let {
            entry.put("strMusicBrainzID", it)
        }

        val normalizedArtists = JSONArray().apply { put(entry) }
        return JSONObject().apply {
            put("artists", normalizedArtists)
        }.toString()
    }

    private fun cleanString(obj: JSONObject, key: String): String? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val value = obj.optString(key, "").trim()
        return value.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
    }
}

open class AudioDbRepository() {
    private val TAG = "AudioDbRepository"

    private var client: HttpClient = sharedClient

    internal constructor(engine: HttpClientEngine) : this() {
        client = HttpClient(engine) {
            install(ContentNegotiation) {
                json(sharedJson)
                json(sharedJson, contentType = ContentType.Text.Plain)
            }
            defaultRequest {
                header("User-Agent", "CDPocket/1.0 (https://github.com/steve-keep/BitPerfect)")
            }
            expectSuccess = false
        }
    }

    open suspend fun fetchArtist(artistName: String): String? = withContext(Dispatchers.IO) {
        fetchArtistMetadata(artistName)?.toAudioDbJsonString()
    }

    open suspend fun fetchArtistMetadata(artistName: String): ArtistMetadataResult? = withContext(Dispatchers.IO) {
        val cleanedCandidates = buildQueryCandidates(artistName)
        if (cleanedCandidates.isEmpty()) return@withContext null

        var bestResult: ArtistMetadataResult? = null

        for (candidate in cleanedCandidates) {
            val audioDb = fetchFromAudioDb(candidate)
            if (audioDb != null) {
                bestResult = audioDb
                break
            }
        }

        var biography = bestResult?.biography
        var imageUrl = bestResult?.imageUrl

        if (biography.isNullOrBlank() || imageUrl.isNullOrBlank()) {
            val wikiQueries = linkedSetOf<String>().apply {
                bestResult?.artistName?.takeIf { it.isNotBlank() }?.let { add(it) }
                addAll(cleanedCandidates)
            }
            for (wikiQuery in wikiQueries) {
                val wiki = fetchFromWikipedia(wikiQuery)
                if (wiki != null) {
                    if (biography.isNullOrBlank()) biography = wiki.first
                    if (imageUrl.isNullOrBlank()) imageUrl = wiki.second
                }
                if (!biography.isNullOrBlank() && !imageUrl.isNullOrBlank()) break
            }
        }

        if (imageUrl.isNullOrBlank()) {
            for (candidate in cleanedCandidates) {
                val deezerImage = fetchImageFromDeezer(candidate)
                if (!deezerImage.isNullOrBlank()) {
                    imageUrl = deezerImage
                    break
                }
            }
        }

        if (bestResult == null && biography.isNullOrBlank() && imageUrl.isNullOrBlank()) {
            return@withContext null
        }

        (bestResult ?: ArtistMetadataResult(artistName = artistName.trim())).copy(
            biography = biography,
            imageUrl = imageUrl
        )
    }

    open suspend fun downloadImageBytes(imageUrl: String): Pair<ByteArray, String>? = withContext(Dispatchers.IO) {
        val cleanUrl = normalizeImageUrl(imageUrl) ?: return@withContext null
        try {
            val response = client.get(cleanUrl)
            if (response.status != HttpStatusCode.OK) {
                AppLogger.w(TAG, "Image download failed (${response.status.value}) for $cleanUrl")
                return@withContext null
            }
            val mimeSubtype = response.contentType()?.contentSubtype?.lowercase(Locale.ROOT)
            if (mimeSubtype != null && response.contentType()?.contentType?.equals("image", ignoreCase = true) == false) {
                AppLogger.w(TAG, "Non-image content-type returned for $cleanUrl: ${response.contentType()}")
                return@withContext null
            }
            val bytes: ByteArray = response.body()
            if (bytes.isEmpty()) return@withContext null
            val ext = when {
                mimeSubtype == "png" || cleanUrl.endsWith(".png", ignoreCase = true) -> "png"
                mimeSubtype == "webp" || cleanUrl.endsWith(".webp", ignoreCase = true) -> "webp"
                else -> "jpg"
            }
            bytes to ext
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w(TAG, "Failed downloading artist image from $cleanUrl: ${e.message}")
            null
        }
    }

    private suspend fun fetchFromAudioDb(artistQuery: String): ArtistMetadataResult? {
        return try {
            AppLogger.d(TAG, "Fetching AudioDB artist data for: $artistQuery")
            val encodedName = URLEncoder.encode(artistQuery, "UTF-8")
            val url = "https://www.theaudiodb.com/api/v1/json/2/search.php?s=$encodedName"
            val httpResponse = client.get(url)

            if (httpResponse.status != HttpStatusCode.OK) {
                AppLogger.w(TAG, "AudioDb API returned non-200 status: ${httpResponse.status}")
                return null
            }

            val body = httpResponse.bodyAsText()
            if (body.isBlank()) return null

            val root = JSONObject(body)
            val artistsArr = root.optJSONArray("artists") ?: return null
            if (artistsArr.length() == 0) return null

            val matched = pickBestAudioDbArtist(artistsArr, artistQuery)
            val imageUrl = extractAudioDbImageUrl(matched)
            val bio = cleanJsonString(matched, "strBiographyEN")
                ?: cleanJsonString(matched, "strBiography")

            val canonicalRoot = JSONObject().apply {
                put("artists", JSONArray().apply { put(matched) })
            }

            ArtistMetadataResult(
                artistName = cleanJsonString(matched, "strArtist") ?: artistQuery,
                biography = bio,
                imageUrl = imageUrl,
                genre = cleanJsonString(matched, "strGenre"),
                style = cleanJsonString(matched, "strStyle"),
                mood = cleanJsonString(matched, "strMood"),
                country = cleanJsonString(matched, "strCountry"),
                formedYear = cleanJsonString(matched, "intFormedYear") ?: cleanJsonString(matched, "intBornYear"),
                label = cleanJsonString(matched, "strLabel"),
                musicBrainzArtistId = cleanJsonString(matched, "strMusicBrainzID"),
                rawAudioDbJson = canonicalRoot.toString()
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            AppLogger.w(TAG, "AudioDb network error: ${e.message}")
            null
        } catch (e: Exception) {
            AppLogger.w(TAG, "AudioDb parse error: ${e.message}")
            null
        }
    }

    private suspend fun fetchFromWikipedia(artistName: String): Pair<String?, String?>? {
        return try {
            val directTitle = artistName.trim().replace(' ', '_')
            val directSummary = fetchWikipediaSummary(directTitle)
            if (directSummary != null && isLikelyMusicSummary(directSummary)) {
                return extractWikipediaBioAndImage(directSummary)
            }

            val encodedSearch = URLEncoder.encode("\"$artistName\" band OR musician OR singer", "UTF-8")
            val searchUrl =
                "https://en.wikipedia.org/w/api.php?action=query&list=search&srsearch=$encodedSearch&format=json&srlimit=3"
            val searchResponse = client.get(searchUrl)
            if (searchResponse.status == HttpStatusCode.OK) {
                val searchJson = JSONObject(searchResponse.bodyAsText())
                val hits = searchJson.optJSONObject("query")?.optJSONArray("search")
                if (hits != null) {
                    for (i in 0 until hits.length()) {
                        val hit = hits.optJSONObject(i) ?: continue
                        val title = hit.optString("title", "").trim()
                        val snippet = hit.optString("snippet", "").lowercase(Locale.ROOT)
                        if (title.isNotEmpty() && containsMusicKeyword("$title $snippet")) {
                            val summary = fetchWikipediaSummary(title.replace(' ', '_'))
                            if (summary != null && isLikelyMusicSummary(summary)) {
                                return extractWikipediaBioAndImage(summary)
                            }
                        }
                    }
                }
            }
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w(TAG, "Wikipedia fallback failed for $artistName: ${e.message}")
            null
        }
    }

    private suspend fun fetchWikipediaSummary(pageTitleUnderscored: String): JSONObject? {
        val encodedTitle = URLEncoder.encode(pageTitleUnderscored, "UTF-8").replace("+", "%20")
        val url = "https://en.wikipedia.org/api/rest_v1/page/summary/$encodedTitle"
        val response = client.get(url)
        if (response.status != HttpStatusCode.OK) return null
        val body = response.bodyAsText()
        if (body.isBlank()) return null
        val json = runCatching { JSONObject(body) }.getOrNull() ?: return null
        if (json.optString("type", "") == "disambiguation") return null
        return json
    }

    private fun isLikelyMusicSummary(summary: JSONObject): Boolean {
        val description = summary.optString("description", "")
        val extract = summary.optString("extract", "")
        return containsMusicKeyword("$description $extract")
    }

    private fun containsMusicKeyword(text: String): Boolean {
        val lower = text.lowercase(Locale.ROOT)
        return MUSIC_KEYWORD_REGEX.containsMatchIn(lower)
    }

    private fun extractWikipediaBioAndImage(summary: JSONObject): Pair<String?, String?> {
        val bio = cleanJsonString(summary, "extract")
        val thumb = summary.optJSONObject("thumbnail")?.let { cleanJsonString(it, "source") }
            ?: summary.optJSONObject("originalimage")?.let { cleanJsonString(it, "source") }
        return bio to normalizeImageUrl(thumb)
    }

    private suspend fun fetchImageFromDeezer(artistName: String): String? {
        return try {
            val encodedName = URLEncoder.encode(artistName, "UTF-8")
            val url = "https://api.deezer.com/search/artist?q=$encodedName&limit=5"
            val response = client.get(url)
            if (response.status != HttpStatusCode.OK) return null
            val body = response.bodyAsText()
            if (body.isBlank()) return null
            val data = JSONObject(body).optJSONArray("data") ?: return null
            if (data.length() == 0) return null

            val normalizedTarget = normalizeForComparison(artistName)
            var matched: JSONObject? = null
            for (i in 0 until data.length()) {
                val obj = data.optJSONObject(i) ?: continue
                val candidateName = normalizeForComparison(obj.optString("name", ""))
                if (candidateName == normalizedTarget) {
                    matched = obj
                    break
                }
            }
            if (matched == null) {
                matched = data.optJSONObject(0)
            }
            val candidateObj = matched ?: return null
            val rawUrl = cleanJsonString(candidateObj, "picture_xl")
                ?: cleanJsonString(candidateObj, "picture_big")
                ?: cleanJsonString(candidateObj, "picture_medium")
                ?: cleanJsonString(candidateObj, "picture")
            normalizeImageUrl(rawUrl)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w(TAG, "Deezer artist image fallback failed for $artistName: ${e.message}")
            null
        }
    }

    private fun pickBestAudioDbArtist(artistsArr: JSONArray, query: String): JSONObject {
        val normalizedQuery = normalizeForComparison(query)
        val strippedQuery = normalizedQuery.removePrefix("the ").trim()

        var fallback: JSONObject? = null
        for (i in 0 until artistsArr.length()) {
            val obj = artistsArr.optJSONObject(i) ?: continue
            if (fallback == null) fallback = obj
            val candidate = normalizeForComparison(obj.optString("strArtist", ""))
            if (candidate == normalizedQuery || candidate.removePrefix("the ").trim() == strippedQuery) {
                return obj
            }
        }
        return fallback ?: artistsArr.getJSONObject(0)
    }

    private fun buildQueryCandidates(artistName: String): List<String> {
        val normalised = artistName
            .replace('\u2010', '-')
            .replace('\u2011', '-')
            .replace('\u2012', '-')
            .replace('\u2013', '-')
            .replace('\u2014', '-')
            .trim()
        if (normalised.isEmpty()) return emptyList()

        val candidates = linkedSetOf(normalised)
        val withoutFeat = normalised
            .replace(Regex("\\s+(feat\\.?|ft\\.?|featuring)\\s+.*$", RegexOption.IGNORE_CASE), "")
            .trim()
        if (withoutFeat.isNotEmpty()) {
            candidates.add(withoutFeat)
        }
        return candidates.toList()
    }

    companion object {
        private val sharedJson = Json { ignoreUnknownKeys = true }

        private val sharedClient by lazy {
            HttpClient(OkHttp) {
                install(ContentNegotiation) {
                    json(sharedJson)
                    json(sharedJson, contentType = ContentType.Text.Plain)
                }
                defaultRequest {
                    header("User-Agent", "CDPocket/1.0 (https://github.com/steve-keep/BitPerfect)")
                }
                expectSuccess = false
            }
        }

        private val AUDIO_DB_IMAGE_KEYS = listOf(
            "strArtistThumb",
            "strArtistWideThumb",
            "strArtistFanart",
            "strArtistFanart2",
            "strArtistFanart3",
            "strArtistBanner",
            "strArtistCutout"
        )

        private val MUSIC_KEYWORDS = listOf(
            "band",
            "musician",
            "singer",
            "songwriter",
            "rapper",
            "composer",
            "disc jockey",
            "record producer",
            "musical group",
            "musical duo",
            "rock",
            "jazz",
            "pop",
            "hip hop",
            "electronic",
            "metal",
            "classical",
            "folk",
            "soul",
            "blues",
            "country",
            "reggae",
            "punk",
            "indie",
            "discography",
            "orchestra",
            "pianist",
            "guitarist",
            "bassist",
            "drummer",
            "vocalist",
            "saxophonist",
            "trumpeter",
            "violinist",
            "conductor",
            "studio album",
            "recording artist"
        )

        private val MUSIC_KEYWORD_REGEX = Regex(
            MUSIC_KEYWORDS.joinToString(separator = "|") { "\\b${Regex.escape(it)}\\b" }
        )

        fun extractAudioDbImageUrl(artistObj: JSONObject): String? {
            for (key in AUDIO_DB_IMAGE_KEYS) {
                val url = cleanJsonString(artistObj, key)
                val normalized = normalizeImageUrl(url)
                if (normalized != null) return normalized
            }
            return null
        }

        fun extractAudioDbBio(artistObj: JSONObject): String? {
            return cleanJsonString(artistObj, "strBiographyEN")
                ?: cleanJsonString(artistObj, "strBiography")
        }

        fun normalizeImageUrl(rawUrl: String?): String? {
            val trimmed = rawUrl?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
                ?: return null
            return if (trimmed.startsWith("http://", ignoreCase = true)) {
                "https://" + trimmed.substring("http://".length)
            } else {
                trimmed
            }
        }

        fun cleanJsonString(obj: JSONObject, key: String): String? {
            if (!obj.has(key) || obj.isNull(key)) return null
            val value = obj.optString(key, "").trim()
            return value.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
        }

        fun normalizeForComparison(value: String): String {
            val nfd = Normalizer.normalize(value.trim(), Normalizer.Form.NFD)
            return nfd
                .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
                .lowercase(Locale.ROOT)
                .replace("&", "and")
                .replace(Regex("\\s+"), " ")
                .trim()
        }
    }
}
