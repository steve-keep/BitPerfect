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
import kotlinx.coroutines.sync.withLock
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
    private val mbMutex = kotlinx.coroutines.sync.Mutex()
    private var lastMbRequestMs = 0L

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
        // Reflection-free marker using a field: see companion helper below
        mockClientEngines.add(client)
    }

    open suspend fun fetchArtist(artistName: String): String? = withContext(Dispatchers.IO) {
        fetchArtistMetadata(artistName)?.toAudioDbJsonString()
    }

    open suspend fun fetchArtist(artistName: String, albumTitles: List<String>): String? = withContext(Dispatchers.IO) {
        fetchArtistMetadata(artistName, albumTitles)?.toAudioDbJsonString()
    }

    open suspend fun fetchArtistMetadata(artistName: String): ArtistMetadataResult? = withContext(Dispatchers.IO) {
        fetchArtistMetadataInternal(artistName, emptyList())
    }

    open suspend fun fetchArtistMetadata(
        artistName: String,
        albumTitles: List<String>
    ): ArtistMetadataResult? = withContext(Dispatchers.IO) {
        if (albumTitles.isEmpty()) {
            fetchArtistMetadata(artistName)
        } else {
            fetchArtistMetadataInternal(artistName, albumTitles)
        }
    }

    private suspend fun fetchArtistMetadataInternal(
        artistName: String,
        albumTitles: List<String>
    ): ArtistMetadataResult? = withContext(Dispatchers.IO) {
        val cleanedCandidates = buildQueryCandidates(artistName)
        if (cleanedCandidates.isEmpty()) return@withContext null
        val cleanedAlbums = albumTitles
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

        var bestAudioDb: AudioDbLookupOutcome? = null
        for (candidate in cleanedCandidates) {
            val outcome = fetchFromAudioDb(candidate, cleanedAlbums)
            if (outcome != null) {
                bestAudioDb = outcome
                if (outcome.verifiedByAlbums || cleanedAlbums.isEmpty()) {
                    break
                }
            }
        }

        var mbContext: MusicBrainzArtistContext? = null
        if (cleanedAlbums.isNotEmpty() && bestAudioDb?.verifiedByAlbums != true) {
            for (candidate in cleanedCandidates) {
                mbContext = resolveMusicBrainzArtistContext(candidate, cleanedAlbums)
                if (mbContext != null) break
            }

            if (mbContext?.mbid != null) {
                val mbAudioDb = fetchAudioDbByMbid(mbContext.mbid, cleanedCandidates.first(), cleanedAlbums)
                if (mbAudioDb != null && (mbAudioDb.verifiedByAlbums || bestAudioDb?.result == null || bestAudioDb.albumMismatch)) {
                    bestAudioDb = mbAudioDb
                } else if (bestAudioDb != null && !bestAudioDb.verifiedByAlbums) {
                    val existingMbid = bestAudioDb.result?.musicBrainzArtistId
                    if ((existingMbid == null && !mbContext.wikipediaTitle.isNullOrBlank()) ||
                        (existingMbid != null && !existingMbid.equals(mbContext.mbid, ignoreCase = true))
                    ) {
                        bestAudioDb = null
                    }
                }
            }
        }

        if (bestAudioDb?.albumMismatch == true) {
            bestAudioDb = null
        }

        var bestResult = bestAudioDb?.result
        var biography = bestResult?.biography
        var imageUrl = bestResult?.imageUrl

        if (biography.isNullOrBlank() || imageUrl.isNullOrBlank()) {
            val wikiQueries = linkedSetOf<String>().apply {
                bestResult?.artistName?.takeIf { it.isNotBlank() }?.let { add(it) }
                addAll(cleanedCandidates)
            }
            for (wikiQuery in wikiQueries) {
                val wiki = fetchFromWikipedia(wikiQuery, cleanedAlbums, mbContext)
                if (wiki != null) {
                    if (biography.isNullOrBlank()) biography = wiki.first
                    if (imageUrl.isNullOrBlank()) imageUrl = wiki.second
                }
                if (!biography.isNullOrBlank() && !imageUrl.isNullOrBlank()) break
            }
        }

        if (imageUrl.isNullOrBlank()) {
            for (candidate in cleanedCandidates) {
                val deezerImage = fetchImageFromDeezer(candidate, cleanedAlbums)
                if (!deezerImage.isNullOrBlank()) {
                    imageUrl = deezerImage
                    break
                }
            }
        }

        if (bestResult == null && biography.isNullOrBlank() && imageUrl.isNullOrBlank()) {
            return@withContext null
        }

        (bestResult ?: ArtistMetadataResult(
            artistName = artistName.trim(),
            musicBrainzArtistId = mbContext?.mbid
        )).copy(
            biography = biography,
            imageUrl = imageUrl,
            musicBrainzArtistId = bestResult?.musicBrainzArtistId ?: mbContext?.mbid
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

    private data class AudioDbLookupOutcome(
        val result: ArtistMetadataResult?,
        val verifiedByAlbums: Boolean = false,
        val albumMismatch: Boolean = false
    )

    private enum class AlbumVerificationStatus {
        MATCHED,
        MISMATCH,
        UNKNOWN
    }

    private data class MusicBrainzArtistContext(
        val mbid: String,
        val artistName: String,
        val disambiguation: String? = null,
        val wikipediaTitle: String? = null
    )

    private suspend fun fetchFromAudioDb(
        artistQuery: String,
        albumTitles: List<String>
    ): AudioDbLookupOutcome? {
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

            val exactCandidates = mutableListOf<JSONObject>()
            val partialCandidates = mutableListOf<JSONObject>()
            for (i in 0 until artistsArr.length()) {
                val obj = artistsArr.optJSONObject(i) ?: continue
                val candidateName = obj.optString("strArtist", "")
                if (matchesArtistName(candidateName, artistQuery)) {
                    exactCandidates.add(obj)
                } else {
                    partialCandidates.add(obj)
                }
            }

            if (albumTitles.isEmpty()) {
                val matched = exactCandidates.firstOrNull() ?: return null
                return AudioDbLookupOutcome(result = mapAudioDbArtistObject(matched, artistQuery))
            }

            val candidatesToCheck = (exactCandidates + partialCandidates).take(4)
            var unverifiedExact: JSONObject? = null
            var mismatchedExact: JSONObject? = null

            for (obj in candidatesToCheck) {
                val isExact = exactCandidates.contains(obj)
                val idArtist = cleanJsonString(obj, "idArtist")
                val status = if (idArtist != null) {
                    checkAudioDbArtistAlbums(idArtist, albumTitles)
                } else {
                    AlbumVerificationStatus.UNKNOWN
                }
                when (status) {
                    AlbumVerificationStatus.MATCHED -> {
                        return AudioDbLookupOutcome(
                            result = mapAudioDbArtistObject(obj, artistQuery),
                            verifiedByAlbums = true
                        )
                    }
                    AlbumVerificationStatus.UNKNOWN -> {
                        if (isExact && unverifiedExact == null) {
                            unverifiedExact = obj
                        }
                    }
                    AlbumVerificationStatus.MISMATCH -> {
                        if (isExact && mismatchedExact == null) {
                            mismatchedExact = obj
                        }
                    }
                }
            }

            if (unverifiedExact != null) {
                return AudioDbLookupOutcome(
                    result = mapAudioDbArtistObject(unverifiedExact, artistQuery),
                    verifiedByAlbums = false
                )
            }

            if (mismatchedExact != null) {
                return AudioDbLookupOutcome(
                    result = mapAudioDbArtistObject(mismatchedExact, artistQuery),
                    verifiedByAlbums = false,
                    albumMismatch = true
                )
            }

            null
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

    private suspend fun fetchAudioDbByMbid(
        mbid: String,
        artistQuery: String,
        albumTitles: List<String>
    ): AudioDbLookupOutcome? {
        return try {
            val encodedMbid = URLEncoder.encode(mbid, "UTF-8")
            val url = "https://www.theaudiodb.com/api/v1/json/2/artist-mb.php?i=$encodedMbid"
            val httpResponse = client.get(url)
            if (httpResponse.status != HttpStatusCode.OK) return null
            val body = httpResponse.bodyAsText()
            if (body.isBlank()) return null
            val arr = JSONObject(body).optJSONArray("artists") ?: return null
            if (arr.length() == 0) return null
            val obj = arr.optJSONObject(0) ?: return null
            val idArtist = cleanJsonString(obj, "idArtist")
            val verified = if (albumTitles.isNotEmpty() && idArtist != null) {
                checkAudioDbArtistAlbums(idArtist, albumTitles) == AlbumVerificationStatus.MATCHED
            } else {
                true
            }
            AudioDbLookupOutcome(
                result = mapAudioDbArtistObject(obj, artistQuery),
                verifiedByAlbums = verified
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w(TAG, "AudioDb MBID lookup failed for $mbid: ${e.message}")
            null
        }
    }

    private suspend fun checkAudioDbArtistAlbums(
        idArtist: String,
        albumTitles: List<String>
    ): AlbumVerificationStatus {
        return try {
            val encodedId = URLEncoder.encode(idArtist, "UTF-8")
            val url = "https://www.theaudiodb.com/api/v1/json/2/album.php?i=$encodedId"
            val response = client.get(url)
            if (response.status != HttpStatusCode.OK) return AlbumVerificationStatus.UNKNOWN
            val body = response.bodyAsText()
            if (body.isBlank()) return AlbumVerificationStatus.UNKNOWN
            val albumArr = JSONObject(body).optJSONArray("album") ?: return AlbumVerificationStatus.UNKNOWN
            if (albumArr.length() == 0) return AlbumVerificationStatus.UNKNOWN

            for (i in 0 until albumArr.length()) {
                val albumObj = albumArr.optJSONObject(i) ?: continue
                val strAlbum = cleanJsonString(albumObj, "strAlbum") ?: continue
                if (albumTitleMatchesAny(albumTitles, strAlbum)) {
                    return AlbumVerificationStatus.MATCHED
                }
            }
            AlbumVerificationStatus.MISMATCH
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            AlbumVerificationStatus.UNKNOWN
        }
    }

    private fun mapAudioDbArtistObject(matched: JSONObject, artistQuery: String): ArtistMetadataResult {
        val imageUrl = extractAudioDbImageUrl(matched)
        val bio = extractAudioDbBio(matched)
        val canonicalRoot = JSONObject().apply {
            put("artists", JSONArray().apply { put(matched) })
        }
        return ArtistMetadataResult(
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
    }

    private suspend fun resolveMusicBrainzArtistContext(
        artistName: String,
        albumTitles: List<String>
    ): MusicBrainzArtistContext? {
        if (albumTitles.isEmpty()) return null
        val isMock = mockClientEngines.contains(client)
        for (albumTitle in albumTitles.take(3)) {
            val cleanedAlbum = normalizeAlbumTitleBase(albumTitle)
            if (cleanedAlbum.isEmpty()) continue
            try {
                val luceneQuery = "artist:\"${escapeLucene(artistName)}\" AND releasegroup:\"${escapeLucene(cleanedAlbum)}\""
                val encodedQuery = URLEncoder.encode(luceneQuery, "UTF-8")
                val url = "https://musicbrainz.org/ws/2/release-group?query=$encodedQuery&fmt=json&limit=5"
                val response = getMusicBrainzWithThrottle(url, isMock)
                if (response.status != HttpStatusCode.OK) continue
                val body = response.bodyAsText()
                if (body.isBlank()) continue
                val releaseGroups = JSONObject(body).optJSONArray("release-groups") ?: continue
                for (i in 0 until releaseGroups.length()) {
                    val rg = releaseGroups.optJSONObject(i) ?: continue
                    val rgTitle = rg.optString("title", "").trim()
                    if (!albumTitleMatchesAny(listOf(albumTitle), rgTitle)) continue
                    val credits = rg.optJSONArray("artist-credit") ?: continue
                    for (j in 0 until credits.length()) {
                        val creditArtist = credits.optJSONObject(j)?.optJSONObject("artist") ?: continue
                        val mbArtistName = creditArtist.optString("name", "").trim()
                        val mbid = creditArtist.optString("id", "").trim()
                        if (mbid.isNotEmpty() && matchesArtistName(mbArtistName, artistName)) {
                            val disambiguation = cleanJsonString(creditArtist, "disambiguation")
                            val wikiTitle = fetchMusicBrainzWikipediaTitle(mbid, isMock)
                            return MusicBrainzArtistContext(
                                mbid = mbid,
                                artistName = mbArtistName,
                                disambiguation = disambiguation,
                                wikipediaTitle = wikiTitle
                            )
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.w(TAG, "MusicBrainz artist disambiguation failed for $artistName: ${e.message}")
            }
        }
        return null
    }

    private suspend fun fetchMusicBrainzWikipediaTitle(mbid: String, isMock: Boolean): String? {
        return try {
            val url = "https://musicbrainz.org/ws/2/artist/${URLEncoder.encode(mbid, "UTF-8")}?inc=url-rels&fmt=json"
            val response = getMusicBrainzWithThrottle(url, isMock)
            if (response.status != HttpStatusCode.OK) return null
            val body = response.bodyAsText()
            if (body.isBlank()) return null
            val relations = JSONObject(body).optJSONArray("relations") ?: return null
            for (i in 0 until relations.length()) {
                val rel = relations.optJSONObject(i) ?: continue
                val resource = rel.optJSONObject("url")?.optString("resource", "").orEmpty()
                val marker = "en.wikipedia.org/wiki/"
                val idx = resource.indexOf(marker, ignoreCase = true)
                if (idx != -1) {
                    val rawTitle = resource.substring(idx + marker.length)
                        .substringBefore('#')
                        .substringBefore('?')
                        .trim()
                    if (rawTitle.isNotEmpty()) {
                        return java.net.URLDecoder.decode(rawTitle, "UTF-8")
                    }
                }
            }
            null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun getMusicBrainzWithThrottle(url: String, isMock: Boolean) = mbMutex.withLock {
        if (!isMock && lastMbRequestMs > 0L) {
            val elapsed = System.currentTimeMillis() - lastMbRequestMs
            if (elapsed < 1050L) {
                kotlinx.coroutines.delay(1050L - elapsed)
            }
        }
        val resp = client.get(url)
        lastMbRequestMs = System.currentTimeMillis()
        resp
    }

    private suspend fun fetchFromWikipedia(
        artistName: String,
        albumTitles: List<String>,
        mbContext: MusicBrainzArtistContext?
    ): Pair<String?, String?>? {
        return try {
            if (!mbContext?.wikipediaTitle.isNullOrBlank()) {
                val preferred = fetchWikipediaSummary(mbContext!!.wikipediaTitle!!.replace(' ', '_'))
                if (preferred != null && isLikelyMusicSummary(preferred)) {
                    return extractWikipediaBioAndImage(preferred)
                }
            }

            if (albumTitles.isNotEmpty()) {
                for (albumTitle in albumTitles.take(2)) {
                    val baseAlbum = normalizeAlbumTitleBase(albumTitle)
                    if (baseAlbum.isEmpty()) continue
                    val albumQuery = "\"$artistName\" \"$baseAlbum\""
                    val encodedAlbumSearch = URLEncoder.encode(albumQuery, "UTF-8")
                    val albumSearchUrl =
                        "https://en.wikipedia.org/w/api.php?action=query&list=search&srsearch=$encodedAlbumSearch&format=json&srlimit=5"
                    val albumSearchResp = client.get(albumSearchUrl)
                    if (albumSearchResp.status == HttpStatusCode.OK) {
                        val hits = JSONObject(albumSearchResp.bodyAsText())
                            .optJSONObject("query")
                            ?.optJSONArray("search")
                        if (hits != null) {
                            for (i in 0 until hits.length()) {
                                val hit = hits.optJSONObject(i) ?: continue
                                val title = hit.optString("title", "").trim()
                                val snippet = hit.optString("snippet", "")
                                if (title.isNotEmpty() &&
                                    matchesWikipediaArtistTitle(title, artistName)
                                ) {
                                    val summary = fetchWikipediaSummary(title.replace(' ', '_'))
                                    if (summary != null && isLikelyMusicSummary(summary)) {
                                        return extractWikipediaBioAndImage(summary)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            val directTitle = artistName.trim().replace(' ', '_')
            val directSummary = fetchWikipediaSummary(directTitle)
            if (directSummary != null &&
                isLikelyMusicSummary(directSummary) &&
                matchesWikipediaArtistTitle(directSummary.optString("title", artistName), artistName)
            ) {
                return extractWikipediaBioAndImage(directSummary)
            }

            val disambigSuffix = mbContext?.disambiguation?.takeIf { it.isNotBlank() }
            val searchTerms = if (disambigSuffix != null) {
                "\"$artistName\" \"$disambigSuffix\""
            } else {
                "\"$artistName\" band OR musician OR singer"
            }
            val encodedSearch = URLEncoder.encode(searchTerms, "UTF-8")
            val searchUrl =
                "https://en.wikipedia.org/w/api.php?action=query&list=search&srsearch=$encodedSearch&format=json&srlimit=5"
            val searchResponse = client.get(searchUrl)
            if (searchResponse.status == HttpStatusCode.OK) {
                val searchJson = JSONObject(searchResponse.bodyAsText())
                val hits = searchJson.optJSONObject("query")?.optJSONArray("search")
                if (hits != null) {
                    for (i in 0 until hits.length()) {
                        val hit = hits.optJSONObject(i) ?: continue
                        val title = hit.optString("title", "").trim()
                        val snippet = hit.optString("snippet", "").lowercase(Locale.ROOT)
                        if (title.isNotEmpty() &&
                            matchesWikipediaArtistTitle(title, artistName) &&
                            containsMusicKeyword("$title $snippet")
                        ) {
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

    private suspend fun fetchImageFromDeezer(
        artistName: String,
        albumTitles: List<String>
    ): String? {
        return try {
            if (albumTitles.isNotEmpty()) {
                for (albumTitle in albumTitles.take(2)) {
                    val baseAlbum = normalizeAlbumTitleBase(albumTitle)
                    if (baseAlbum.isEmpty()) continue
                    val albumQuery = URLEncoder.encode("artist:\"$artistName\" album:\"$baseAlbum\"", "UTF-8")
                    val albumUrl = "https://api.deezer.com/search/album?q=$albumQuery&limit=5"
                    val albumResp = client.get(albumUrl)
                    if (albumResp.status == HttpStatusCode.OK) {
                        val albumData = JSONObject(albumResp.bodyAsText()).optJSONArray("data")
                        if (albumData != null) {
                            for (i in 0 until albumData.length()) {
                                val item = albumData.optJSONObject(i) ?: continue
                                val itemAlbumTitle = item.optString("title", "")
                                val artistObj = item.optJSONObject("artist") ?: continue
                                val itemArtistName = artistObj.optString("name", "")
                                if (albumTitleMatchesAny(listOf(albumTitle), itemAlbumTitle) &&
                                    matchesArtistName(itemArtistName, artistName)
                                ) {
                                    val directUrl = extractDeezerArtistImage(artistObj)
                                    if (directUrl != null) return directUrl
                                    val artistId = artistObj.optLong("id", -1L)
                                    if (artistId > 0L) {
                                        val fetched = fetchDeezerArtistImageById(artistId)
                                        if (fetched != null) return fetched
                                    }
                                }
                            }
                        }
                    }
                }
            }

            val encodedName = URLEncoder.encode(artistName, "UTF-8")
            val url = "https://api.deezer.com/search/artist?q=$encodedName&limit=5"
            val response = client.get(url)
            if (response.status != HttpStatusCode.OK) return null
            val body = response.bodyAsText()
            if (body.isBlank()) return null
            val data = JSONObject(body).optJSONArray("data") ?: return null
            if (data.length() == 0) return null

            val exactMatches = mutableListOf<JSONObject>()
            for (i in 0 until data.length()) {
                val obj = data.optJSONObject(i) ?: continue
                if (matchesArtistName(obj.optString("name", ""), artistName)) {
                    exactMatches.add(obj)
                }
            }
            if (exactMatches.isEmpty()) return null

            if (albumTitles.isNotEmpty() && exactMatches.size > 1) {
                for (obj in exactMatches) {
                    val artistId = obj.optLong("id", -1L)
                    if (artistId > 0L && checkDeezerArtistHasAlbum(artistId, albumTitles)) {
                        extractDeezerArtistImage(obj)?.let { return it }
                    }
                }
            }

            extractDeezerArtistImage(exactMatches.first())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w(TAG, "Deezer artist image fallback failed for $artistName: ${e.message}")
            null
        }
    }

    private fun extractDeezerArtistImage(obj: JSONObject): String? {
        val rawUrl = cleanJsonString(obj, "picture_xl")
            ?: cleanJsonString(obj, "picture_big")
            ?: cleanJsonString(obj, "picture_medium")
            ?: cleanJsonString(obj, "picture")
        return normalizeImageUrl(rawUrl)
    }

    private suspend fun fetchDeezerArtistImageById(artistId: Long): String? {
        return try {
            val response = client.get("https://api.deezer.com/artist/$artistId")
            if (response.status != HttpStatusCode.OK) return null
            val body = response.bodyAsText()
            if (body.isBlank()) return null
            extractDeezerArtistImage(JSONObject(body))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun checkDeezerArtistHasAlbum(artistId: Long, albumTitles: List<String>): Boolean {
        return try {
            val response = client.get("https://api.deezer.com/artist/$artistId/albums?limit=50")
            if (response.status != HttpStatusCode.OK) return false
            val body = response.bodyAsText()
            if (body.isBlank()) return false
            val data = JSONObject(body).optJSONArray("data") ?: return false
            for (i in 0 until data.length()) {
                val title = data.optJSONObject(i)?.optString("title", "").orEmpty()
                if (title.isNotEmpty() && albumTitleMatchesAny(albumTitles, title)) {
                    return true
                }
            }
            false
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    private fun escapeLucene(value: String): String {
        return value.replace("\\", "\\\\").replace("\"", "\\\"")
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

        private val mockClientEngines =
            java.util.Collections.newSetFromMap(java.util.WeakHashMap<HttpClient, Boolean>())

        fun normalizeForComparison(value: String): String {
            val nfd = Normalizer.normalize(value.trim(), Normalizer.Form.NFD)
            return nfd
                .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
                .lowercase(Locale.ROOT)
                .replace("&", "and")
                .replace(Regex("\\s+"), " ")
                .trim()
        }

        fun matchesArtistName(candidate: String, query: String): Boolean {
            val normCandidate = normalizeForComparison(candidate)
            val normQuery = normalizeForComparison(query)
            if (normCandidate.isEmpty() || normQuery.isEmpty()) return false
            if (normCandidate == normQuery) return true
            val strippedCandidate = normCandidate.removePrefix("the ").trim()
            val strippedQuery = normQuery.removePrefix("the ").trim()
            return strippedCandidate.isNotEmpty() && strippedCandidate == strippedQuery
        }

        fun matchesWikipediaArtistTitle(pageTitle: String, artistQuery: String): Boolean {
            val withoutParens = pageTitle
                .replace(Regex("\\s*\\([^)]*\\)\\s*$"), "")
                .trim()
            return matchesArtistName(withoutParens, artistQuery)
        }

        fun normalizeAlbumTitleBase(title: String): String {
            return title
                .replace(Regex("\\s*\\[[^]]*]"), "")
                .replace(
                    Regex(
                        "\\s*\\([^)]*(?:deluxe|remaster|edition|version|expanded|anniversary|bonus|disc\\s*\\d+|live)[^)]*\\)",
                        RegexOption.IGNORE_CASE
                    ),
                    ""
                )
                .replace(Regex("\\s+"), " ")
                .trim()
        }

        fun albumTitleMatchesAny(targetAlbums: List<String>, candidateTitle: String): Boolean {
            if (targetAlbums.isEmpty() || candidateTitle.isBlank()) return false
            val candBase = normalizeForComparison(normalizeAlbumTitleBase(candidateTitle))
            val candFull = normalizeForComparison(candidateTitle)
            if (candBase.isEmpty() && candFull.isEmpty()) return false

            for (target in targetAlbums) {
                val targetBase = normalizeForComparison(normalizeAlbumTitleBase(target))
                val targetFull = normalizeForComparison(target)
                if (targetFull == candFull || (targetBase.isNotEmpty() && targetBase == candBase)) {
                    return true
                }
                val tStripped = targetBase.removePrefix("the ").trim()
                val cStripped = candBase.removePrefix("the ").trim()
                if (tStripped.isNotEmpty() && tStripped == cStripped) {
                    return true
                }
                if (tStripped.length >= 5 && cStripped.length >= 5 &&
                    (cStripped.contains(tStripped) || tStripped.contains(cStripped))
                ) {
                    return true
                }
            }
            return false
        }
    }
}
