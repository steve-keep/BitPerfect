package com.bitperfect.core.services

import android.content.Context
import com.bitperfect.core.models.DiscMetadata
import com.bitperfect.core.models.DiscToc
import com.bitperfect.core.utils.AppLogger
import com.bitperfect.core.utils.computeMusicBrainzTocString
import com.bitperfect.core.utils.computeMusicBrainzDiscId
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import java.io.File

class MusicBrainzRepository(private val context: Context) {
    companion object {
        const val CACHE_EXPIRY_MS = 60L * 60 * 1000 // 1 hour
        const val MIN_REQUEST_INTERVAL_MS = 1050L
        const val MAX_RETRY_ATTEMPTS = 3
        const val BASE_RETRY_DELAY_MS = 1100L
        const val MAX_RETRY_DELAY_MS = 5000L
    }

    private val TAG = "MusicBrainzRepository"

    private val json = Json { ignoreUnknownKeys = true }

    private var delayFn: suspend (Long) -> Unit = { delay(it) }
    private var nowMsFn: () -> Long = { System.currentTimeMillis() }
    private val requestMutex = Mutex()
    private var lastRequestTimeMs = 0L

    private var client = HttpClient(OkHttp) {
        install(ContentNegotiation) {
            json(json)
            json(json, contentType = ContentType.Text.Plain)
        }
        defaultRequest {
            header("User-Agent", "BitPerfect/1.0 (https://github.com/steve-keep/BitPerfect)")
        }
    }

    init {
        CoroutineScope(Dispatchers.IO).launch {
            cleanupExpiredCache()
        }
    }

    internal constructor(
        context: Context,
        engine: HttpClientEngine,
        nowMsFn: () -> Long = { System.currentTimeMillis() },
        delayFn: suspend (Long) -> Unit = { delay(it) }
    ) : this(context) {
        this.nowMsFn = nowMsFn
        this.delayFn = delayFn
        client = HttpClient(engine) {
            install(ContentNegotiation) {
                json(json)
                json(json, contentType = ContentType.Text.Plain)
            }
            defaultRequest {
                header("User-Agent", "BitPerfect/1.0 (https://github.com/steve-keep/BitPerfect)")
            }
        }
    }

    private suspend fun getWithRetry(url: String): HttpResponse {
        var attempt = 1
        while (true) {
            val response = requestMutex.withLock {
                val now = nowMsFn()
                val elapsed = now - lastRequestTimeMs
                if (lastRequestTimeMs > 0L && elapsed < MIN_REQUEST_INTERVAL_MS) {
                    delayFn(MIN_REQUEST_INTERVAL_MS - elapsed)
                }
                val resp = client.get(url)
                lastRequestTimeMs = nowMsFn()
                resp
            }

            val isBusyOrRateLimited = response.status == HttpStatusCode.ServiceUnavailable ||
                response.status == HttpStatusCode.TooManyRequests
            if (!isBusyOrRateLimited || attempt >= MAX_RETRY_ATTEMPTS) {
                return response
            }

            val retryAfterSeconds = response.headers[HttpHeaders.RetryAfter]?.trim()?.toLongOrNull()
            val waitMs = if (retryAfterSeconds != null && retryAfterSeconds > 0L) {
                (retryAfterSeconds * 1000L).coerceIn(500L, MAX_RETRY_DELAY_MS)
            } else {
                (BASE_RETRY_DELAY_MS * attempt).coerceAtMost(MAX_RETRY_DELAY_MS)
            }
            AppLogger.w(
                TAG,
                "MusicBrainz returned ${response.status} on attempt $attempt/$MAX_RETRY_ATTEMPTS; retrying in ${waitMs}ms"
            )
            delayFn(waitMs)
            attempt++
        }
    }

    private fun cleanupExpiredCache() {
        try {
            val cacheDir = context.cacheDir
            if (cacheDir.exists() && cacheDir.isDirectory) {
                val files = cacheDir.listFiles { _, name -> name.startsWith("mb_") && name.endsWith(".json") }
                if (files != null) {
                    val now = System.currentTimeMillis()
                    for (file in files) {
                        if (now - file.lastModified() >= CACHE_EXPIRY_MS) {
                            val deleted = file.delete()
                            if (deleted) {
                                AppLogger.d(TAG, "Deleted expired cache file: ${file.name}")
                            } else {
                                AppLogger.e(TAG, "Failed to delete expired cache file: ${file.name}")
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            AppLogger.e(TAG, "Error cleaning up expired cache: ${e.message}")
        }
    }

    suspend fun lookup(toc: DiscToc): DiscMetadata? = withContext(Dispatchers.IO) {
        val discId = computeMusicBrainzDiscId(toc)
        val cacheFile = File(context.cacheDir, "mb_$discId.json")

        try {
            if (cacheFile.exists() && System.currentTimeMillis() - cacheFile.lastModified() < CACHE_EXPIRY_MS) {
                val jsonString = cacheFile.readText()
                val response: MbDiscIdResponse = json.decodeFromString(jsonString)
                AppLogger.d(TAG, "Loaded metadata from cache for discId: $discId")
                return@withContext mapToMetadata(response, discId)
            }
        } catch (e: Exception) {
            AppLogger.e(TAG, "Error reading from cache for discId $discId: ${e.message}")
        }

        try {
            AppLogger.d(TAG, "Fetching metadata from MusicBrainz for discId: $discId")
            val url = "https://musicbrainz.org/ws/2/discid/$discId?fmt=json&inc=artist-credits+recordings+tags+genres"
            val httpResponse = getWithRetry(url)

            if (httpResponse.status == HttpStatusCode.NotFound) {
                AppLogger.d(TAG, "Disc ID not found, attempting TOC fuzzy lookup")
                return@withContext lookupByToc(toc, discId, cacheFile)
            }

            if (httpResponse.status != HttpStatusCode.OK) {
                AppLogger.w(TAG, "MusicBrainz API unavailable (${httpResponse.status}): ${httpResponse.bodyAsText()}")
                return@withContext null
            }

            val responseBody = httpResponse.bodyAsText()
            val response: MbDiscIdResponse = json.decodeFromString(responseBody)

            var finalResponse = response
            var finalResponseBody = responseBody

            val mappedMetadata = mapToMetadata(response, discId)

            // Secondary TOC fuzzy lookup if no cover art but barcode is present.
            // The barcode may come from a matched release (normal shape) OR from the stub root field
            // (flat CDstub shape where resolvedReleases() is empty).
            if (mappedMetadata != null && !mappedMetadata.hasFrontCoverArt) {
                val selectedRelease = findSelectedRelease(response, discId)
                val barcodeForLookup = selectedRelease?.barcode?.takeIf { it.isNotBlank() }
                    ?: response.barcode?.takeIf { it.isNotBlank() }

                if (!barcodeForLookup.isNullOrBlank()) {
                    AppLogger.d(TAG, "No cover art found but barcode present ($barcodeForLookup), attempting TOC fuzzy lookup and filtering by barcode")
                    val tocStr = computeMusicBrainzTocString(toc)
                    val tocUrl = "https://musicbrainz.org/ws/2/discid/-?toc=$tocStr&fmt=json&inc=artist-credits+recordings+tags+genres&cdstubs=no"

                    val tocHttpResponse = getWithRetry(tocUrl)
                    if (tocHttpResponse.status == HttpStatusCode.OK) {
                        val tocResponseBody = tocHttpResponse.bodyAsText()
                        val tocResponse: MbDiscIdResponse = json.decodeFromString(tocResponseBody)

                        val matchedRelease = tocResponse.resolvedReleases().find {
                            it.barcode == barcodeForLookup
                        }

                        if (matchedRelease != null) {
                            AppLogger.d(TAG, "Found release via TOC barcode match (release id: ${matchedRelease.id}, hasCoverArt: ${matchedRelease.coverArtArchive?.front})")
                            // Replace the response with the matched one, ensuring we wrap the matched release
                            finalResponse = tocResponse.copy(
                                releases = listOf(matchedRelease),
                                disc = null // Drop disc info so resolvedReleases() uses releases list
                            )
                            // Serialize back to update the body to cache
                            finalResponseBody = json.encodeToString(finalResponse)
                        } else {
                            AppLogger.d(TAG, "No release found via TOC barcode match for barcode $barcodeForLookup")
                        }
                    }
                }
            }

            // On success, save the raw network JSON string to the cache file
            try {
                cacheFile.writeText(finalResponseBody)
                AppLogger.d(TAG, "Saved metadata to cache for discId: $discId")
            } catch (e: Exception) {
                AppLogger.e(TAG, "Error writing to cache for discId $discId: ${e.message}")
            }

            return@withContext mapToMetadata(finalResponse, discId)
        } catch (e: Exception) {
            AppLogger.e(TAG, "Error fetching from MusicBrainz for discId $discId: ${e.message}")
            throw e
        }
    }

    private suspend fun lookupByToc(toc: DiscToc, discId: String, cacheFile: File): DiscMetadata? {
        // Build MB TOC string: firstTrack + trackCount + leadOutLba+150 + (lba+150 for each track)
        val tocStr = computeMusicBrainzTocString(toc)
        val url = "https://musicbrainz.org/ws/2/discid/-?toc=$tocStr&fmt=json&inc=artist-credits+recordings+tags+genres&cdstubs=no"

        AppLogger.d(TAG, "TOC fuzzy lookup: $url")
        val httpResponse = getWithRetry(url)
        if (httpResponse.status != HttpStatusCode.OK) {
            AppLogger.w(TAG, "TOC fuzzy lookup unavailable (${httpResponse.status}): ${httpResponse.bodyAsText()}")
            return null
        }

        val responseBody = httpResponse.bodyAsText()
        val response: MbDiscIdResponse = json.decodeFromString(responseBody)
        try { cacheFile.writeText(responseBody) } catch (e: Exception) { /* best effort */ }
        return mapToMetadata(response, discId)
    }

    private fun findSelectedRelease(response: MbDiscIdResponse, queryDiscId: String): MbRelease? {
        return response.resolvedReleases().maxByOrNull { release ->
            var score = 0
            // Exact disc ID match is the strongest signal
            if (release.media.any { m -> m.discs.any { d -> d.id == queryDiscId } }) score += 100
            // Prefer releases with cover art
            if (release.coverArtArchive?.front == true) score += 10
            // Prefer releases with a date
            if (!release.date.isNullOrBlank()) score += 5
            // Prefer releases with a barcode
            if (!release.barcode.isNullOrBlank()) score += 2
            score
        }
    }

    private fun mapToMetadata(response: MbDiscIdResponse, queryDiscId: String): DiscMetadata? {
        if (response.resolvedReleases().isEmpty()) {
            if (!response.title.isNullOrBlank() && !response.id.isNullOrBlank()) {
                return DiscMetadata(
                    albumTitle = response.title,
                    artistName = response.artist ?: "Unknown Artist",
                    trackTitles = response.tracks.map { it.title },
                    mbReleaseId = response.id,
                    year = null,
                    genre = null,
                    albumArtist = null,
                    discNumber = 1,
                    totalDiscs = 1,
                    releaseTags = emptyList(),
                    trackTags = emptyList(),
                    hasFrontCoverArt = false
                )
            }
            return null
        }

        val release = findSelectedRelease(response, queryDiscId) ?: return null

        val albumTitle = release.title
        val artistName = release.artistCredit.firstOrNull()?.artist?.name ?: "Unknown Artist"

        // Find the specific media object corresponding to the queried discId
        val targetMedia = release.media.find { media ->
            media.discs.any { disc -> disc.id == queryDiscId }
        } ?: release.media.firstOrNull()

                val trackTitles = targetMedia?.tracks?.map { it.title }?.takeIf { it.isNotEmpty() } ?: emptyList()
        val discNumber = targetMedia?.position
        val totalDiscs = release.media.size.takeIf { it > 0 }
        val mbReleaseId = release.id

        val year = release.date?.takeIf { it.length >= 4 }?.substring(0, 4)

        val albumArtist = release.artistCredit.joinToString("") {
            (it.name ?: it.artist.name) + (it.joinphrase ?: "")
        }.takeIf { it.isNotBlank() }

        val genre = release.genres.firstOrNull()?.name
            ?: release.artistCredit.firstOrNull()?.artist?.genres?.firstOrNull()?.name

        val releaseTags = release.tags.map { it.name }
        val trackTags = targetMedia?.tracks?.map { track ->
            track.recording?.tags?.map { it.name } ?: emptyList()
        } ?: emptyList()
        val hasFrontCoverArt = release.coverArtArchive?.front == true

        return DiscMetadata(
            albumTitle = albumTitle,
            artistName = artistName,
            trackTitles = trackTitles,
            mbReleaseId = mbReleaseId,
            year = year,
            genre = genre,
            albumArtist = albumArtist,
            discNumber = discNumber,
            totalDiscs = totalDiscs,
            releaseTags = releaseTags,
            trackTags = trackTags,
            hasFrontCoverArt = hasFrontCoverArt
        )
    }
}
