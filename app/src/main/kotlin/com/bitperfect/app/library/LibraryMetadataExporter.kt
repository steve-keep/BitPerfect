package com.bitperfect.app.library

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.documentfile.provider.DocumentFile
import com.bitperfect.core.output.TrackInfo
import com.bitperfect.core.utils.AppLogger
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

data class LibraryMetadataExportResult(
    val fileName: String,
    val savedUri: Uri?,
    val artistCount: Int,
    val albumCount: Int,
    val trackCount: Int
)

fun interface DownloadsFileWriter {
    fun writeToDownloads(fileName: String, mimeType: String, content: ByteArray): Uri?
}

class MediaStoreDownloadsWriter(private val context: Context) : DownloadsFileWriter {
    override fun writeToDownloads(fileName: String, mimeType: String, content: ByteArray): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Unable to create file in Downloads")

        try {
            val stream = resolver.openOutputStream(uri)
                ?: throw IOException("Unable to open output stream for $uri")
            stream.use { out ->
                out.write(content)
                out.flush()
            }
            val publishValues = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            runCatching { resolver.update(uri, publishValues, null, null) }
            return uri
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }
    }
}

open class LibraryMetadataExporter(
    private val context: Context,
    private val libraryRepository: LibraryRepository,
    private val downloadsWriter: DownloadsFileWriter = MediaStoreDownloadsWriter(context),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val treeDirectoryResolver: (String) -> DocumentFile? = { uriStr ->
        try {
            DocumentFile.fromTreeUri(context, Uri.parse(uriStr))
        } catch (_: Exception) {
            null
        }
    }
) {
    private data class ArtistsJsonEntry(
        val styles: Set<String> = emptySet(),
        val mood: String? = null
    )

    private data class AudioDbArtistDetails(
        val biography: String? = null,
        val genre: String? = null,
        val style: String? = null,
        val mood: String? = null,
        val country: String? = null,
        val formedYear: String? = null,
        val label: String? = null,
        val musicBrainzArtistId: String? = null,
        val thumbnailUrl: String? = null
    )

    private data class NewReleaseEntry(
        val timestamp: Long?,
        val genre: String?,
        val year: String?,
        val albumArtist: String?,
        val mbAlbumId: String?,
        val tags: List<String>
    )

    private data class TrackPlayStats(
        var playCount: Int = 0,
        var lastPlayedMs: Long = 0L,
        val speakerTypes: MutableSet<String> = linkedSetOf(),
        var bpm: Double? = null,
        var initialKey: String? = null,
        var energy: Double? = null,
        var replayGainDb: Double? = null,
        var replayGainPeak: Double? = null
    )

    private data class AggregatePlayStats(
        var playCount: Int = 0,
        var lastPlayedMs: Long = 0L,
        var totalListeningMs: Long = 0L
    )

    private data class RecentPlaySummary(
        val timestampMs: Long,
        val artist: String,
        val albumTitle: String,
        val trackTitle: String,
        val speakerType: String?,
        val durationMs: Long
    )

    private data class PlayLogIndex(
        val totalPlays: Int = 0,
        val totalListeningMs: Long = 0L,
        val byTrackId: Map<Long, TrackPlayStats> = emptyMap(),
        val byTrackKey: Map<String, TrackPlayStats> = emptyMap(),
        val byAlbumId: Map<Long, AggregatePlayStats> = emptyMap(),
        val byAlbumKey: Map<String, AggregatePlayStats> = emptyMap(),
        val byArtistKey: Map<String, AggregatePlayStats> = emptyMap(),
        val recentPlays: List<RecentPlaySummary> = emptyList()
    )

    private data class AlbumRipRecord(
        val expectedTrackCount: Int? = null,
        val trackRecords: Map<String, JSONObject> = emptyMap()
    )

    open fun buildExportJson(
        outputFolderUriString: String?,
        previewSampleData: PreviewSampleLibraryData? = null
    ): Pair<JSONObject, LibraryMetadataExportResult>? {
        val realArtists = libraryRepository.getLibrary(outputFolderUriString)
        val usePreview = realArtists.isEmpty() && previewSampleData != null && previewSampleData.artists.isNotEmpty()
        val artists = if (usePreview) previewSampleData!!.artists else realArtists
        if (artists.isEmpty()) {
            return null
        }

        val rootDoc = if (!usePreview && !outputFolderUriString.isNullOrBlank()) {
            treeDirectoryResolver(outputFolderUriString)
                ?.takeIf { it.exists() && it.isDirectory }
        } else {
            null
        }

        val rootChildrenByName = rootDoc?.listFiles()?.associateBy { it.name.orEmpty() } ?: emptyMap()
        val artistsJsonIndex = readArtistsJson(rootChildrenByName["artists.json"])
        val (newReleasesByAlbumId, newReleasesByKey) = readNewReleasesIndex(rootChildrenByName["new-releases.jsonl"])
        val playLogIndex = readRecentlyPlayedIndex(rootChildrenByName["recently-played.jsonl"])
        val albumRipCache = mutableMapOf<String, AlbumRipRecord>()

        val exportedAtMs = clockMs()
        var totalAlbums = 0
        var totalTracks = 0
        var totalDurationMs = 0L
        var verifiedTracks = 0

        val artistsJsonArray = JSONArray()

        for (artist in artists) {
            if (Thread.currentThread().isInterrupted) {
                throw InterruptedException("Library metadata export cancelled")
            }
            val artistKey = artist.name.trim().lowercase(Locale.ROOT)
            val artistsJsonEntry = artistsJsonIndex[artistKey]
            val artistFolderName = artist.name.replace("/", "_")
            val artistDir = rootChildrenByName[artistFolderName]
                ?: rootChildrenByName.entries.firstOrNull { it.key.equals(artistFolderName, ignoreCase = true) }?.value
            val artistDirChildren = if (artistDir != null && artistDir.isDirectory) {
                runCatching { artistDir.listFiles().associateBy { it.name.orEmpty() } }.getOrElse { emptyMap() }
            } else {
                emptyMap()
            }

            val audioDbDetails = if (usePreview) {
                AudioDbArtistDetails(
                    biography = previewSampleData?.artistBios?.get(artist.name),
                    thumbnailUrl = previewSampleData?.artistThumbnails?.get(artist.name)
                )
            } else {
                val safDetails = readArtistJsonDetails(artistDirChildren["artist.json"])
                val cached = runCatching {
                    libraryRepository.getCachedArtistMetadata(artist.name, null)
                }.getOrNull()
                if (safDetails != null || cached != null) {
                    AudioDbArtistDetails(
                        biography = safDetails?.biography ?: cached?.biography,
                        genre = safDetails?.genre ?: cached?.genre,
                        style = safDetails?.style ?: cached?.style,
                        mood = safDetails?.mood ?: cached?.mood,
                        country = safDetails?.country ?: cached?.country,
                        formedYear = safDetails?.formedYear ?: cached?.formedYear,
                        label = safDetails?.label ?: cached?.label,
                        musicBrainzArtistId = safDetails?.musicBrainzArtistId ?: cached?.musicBrainzArtistId,
                        thumbnailUrl = safDetails?.thumbnailUrl ?: cached?.bestRemoteImageUrl()
                    )
                } else {
                    null
                }
            }

            val mergedStyles = linkedSetOf<String>()
            artistsJsonEntry?.styles?.let { mergedStyles.addAll(it) }
            audioDbDetails?.style?.split(',', ';', '/')
                ?.map { it.trim().lowercase(Locale.ROOT) }
                ?.filter { it.isNotEmpty() }
                ?.let { mergedStyles.addAll(it) }

            val resolvedMood = artistsJsonEntry?.mood?.takeIf { it.isNotBlank() }
                ?: audioDbDetails?.mood?.takeIf { it.isNotBlank() }

            val albumsJsonArray = JSONArray()
            var artistTrackCount = 0

            for (album in artist.albums) {
                totalAlbums++
                val (tracks, expectedFromRepo) = if (usePreview) {
                    val sampleTracks = previewSampleData?.tracksByAlbumId?.get(album.id).orEmpty()
                    sampleTracks to sampleTracks.size
                } else {
                    libraryRepository.getTracksForAlbum(album.id, outputFolderUriString)
                }

                val sortedTracks = tracks.sortedWith(compareBy({ it.discNumber }, { it.trackNumber }, { it.title }))
                val newRelease = newReleasesByAlbumId[album.id]
                    ?: newReleasesByKey[normalizeAlbumKey(artist.name, album.title)]

                val albumPlayStats = playLogIndex.byAlbumId[album.id]
                    ?: playLogIndex.byAlbumKey[normalizeAlbumKey(artist.name, album.title)]

                var albumDurationMs = 0L
                var albumVerifiedCount = 0
                var albumExpectedTrackCount = expectedFromRepo ?: newRelease?.let { null }
                val albumGenres = linkedSetOf<String>()
                val albumYears = linkedSetOf<String>()
                val albumArtistsSet = linkedSetOf<String>()
                val albumMbIds = linkedSetOf<String>()
                val albumLabels = linkedSetOf<String>()
                val albumStyles = linkedSetOf<String>()

                newRelease?.genre?.takeIf { it.isNotBlank() }?.let { albumGenres.add(it) }
                newRelease?.year?.takeIf { it.isNotBlank() }?.let { albumYears.add(it) }
                newRelease?.albumArtist?.takeIf { it.isNotBlank() }?.let { albumArtistsSet.add(it) }
                newRelease?.mbAlbumId?.takeIf { it.isNotBlank() }?.let { albumMbIds.add(it) }
                newRelease?.tags?.forEach { if (it.isNotBlank()) albumStyles.add(it) }

                val tracksJsonArray = JSONArray()
                for (track in sortedTracks) {
                    if (Thread.currentThread().isInterrupted) {
                        throw InterruptedException("Library metadata export cancelled")
                    }
                    totalTracks++
                    artistTrackCount++
                    albumDurationMs += track.durationMs
                    totalDurationMs += track.durationMs

                    val flacMetadata = if (usePreview || (track.dataPath.isNullOrBlank() && track.id <= 0L)) {
                        FlacFileMetadata()
                    } else {
                        readTrackMetadata(track)
                    }
                    val tags = flacMetadata.tags

                    tags["GENRE"]?.let { albumGenres.add(it) }
                    (tags["DATE"] ?: tags["ORIGINALDATE"] ?: tags["YEAR"])?.let { albumYears.add(it) }
                    tags["ALBUMARTIST"]?.let { albumArtistsSet.add(it) }
                    tags["MUSICBRAINZ_ALBUMID"]?.let { albumMbIds.add(it) }
                    (tags["LABEL"] ?: tags["ORGANIZATION"] ?: tags["PUBLISHER"])?.let { albumLabels.add(it) }
                    tags["STYLE"]?.let {
                        albumStyles.add(it)
                        mergedStyles.add(it.lowercase(Locale.ROOT))
                    }
                    tags["GENRE"]?.let { mergedStyles.add(it.lowercase(Locale.ROOT)) }

                    val ripRecord = if (!usePreview && rootDoc != null) {
                        resolveAlbumRipRecord(
                            track = track,
                            albumTitle = album.title,
                            currentArtistDirName = artistDir?.name,
                            rootChildrenByName = rootChildrenByName,
                            artistDirChildren = artistDirChildren,
                            cache = albumRipCache
                        )
                    } else {
                        AlbumRipRecord()
                    }
                    if (albumExpectedTrackCount == null && ripRecord.expectedTrackCount != null) {
                        albumExpectedTrackCount = ripRecord.expectedTrackCount
                    }

                    val trackJsonlEntry = ripRecord.trackRecords["${track.discNumber}-${track.trackNumber}"]
                    val accurateRipObj = trackJsonlEntry?.optJSONObject("accurateRip")
                    val isVerified = (accurateRipObj?.optBoolean("isVerified", false) == true) || track.isAccurateRipVerified
                    if (isVerified) {
                        albumVerifiedCount++
                        verifiedTracks++
                    }

                    val trackPlayStats = playLogIndex.byTrackId[track.id]
                        ?: playLogIndex.byTrackKey[normalizeTrackKey(track.artist, track.albumTitle, track.title)]

                    val trackJson = JSONObject().apply {
                        put("id", track.id)
                        put("discNumber", track.discNumber)
                        put("trackNumber", track.trackNumber)
                        put("title", track.title)
                        put("artist", track.artist)
                        tags["ALBUMARTIST"]?.let { put("albumArtist", it) }
                        put("durationMs", track.durationMs)
                        track.dataPath?.let { put("filePath", it) }

                        if (flacMetadata.format != null || flacMetadata.bitsPerSample != null || flacMetadata.sampleRateHz != null || flacMetadata.bitrateKbps != null) {
                            put("audioFormat", JSONObject().apply {
                                flacMetadata.format?.let { put("format", it) }
                                flacMetadata.bitsPerSample?.let { put("bitsPerSample", it) }
                                flacMetadata.sampleRateHz?.let { put("sampleRateHz", it) }
                                flacMetadata.bitrateKbps?.let { put("bitrateKbps", it) }
                            })
                        }

                        if (accurateRipObj != null) {
                            put("accurateRip", JSONObject(accurateRipObj.toString()).apply {
                                put("isVerified", isVerified)
                            })
                        } else {
                            put("accurateRip", JSONObject().apply {
                                put("isVerified", isVerified)
                            })
                        }

                        if (trackPlayStats != null) {
                            put("playCount", trackPlayStats.playCount)
                            if (trackPlayStats.lastPlayedMs > 0L) {
                                put("lastPlayedAt", formatIsoTimestamp(trackPlayStats.lastPlayedMs))
                            }
                            if (trackPlayStats.speakerTypes.isNotEmpty()) {
                                put("speakerTypesUsed", JSONArray(trackPlayStats.speakerTypes.toList()))
                            }
                            trackPlayStats.bpm?.let { put("bpm", it) }
                            trackPlayStats.initialKey?.let { put("initialKey", it) }
                            trackPlayStats.energy?.let { put("energy", it) }
                            trackPlayStats.replayGainDb?.let { put("replayGainDb", it) }
                            trackPlayStats.replayGainPeak?.let { put("replayGainPeak", it) }
                        } else {
                            put("playCount", 0)
                        }

                        if (tags.isNotEmpty()) {
                            put("tags", JSONObject().apply {
                                tags.toSortedMap().forEach { (k, v) -> put(k, v) }
                            })
                        }
                    }
                    tracksJsonArray.put(trackJson)
                }

                val albumJson = JSONObject().apply {
                    put("id", album.id)
                    put("title", album.title)
                    albumArtistsSet.firstOrNull()?.let { put("albumArtist", it) }
                    albumYears.firstOrNull()?.let { put("year", it) }
                    albumGenres.firstOrNull()?.let { put("genre", it) }
                    if (albumGenres.size > 1) {
                        put("genres", JSONArray(albumGenres.toList()))
                    }
                    if (albumStyles.isNotEmpty()) {
                        put("styles", JSONArray(albumStyles.toList()))
                    }
                    albumMbIds.firstOrNull()?.let { put("musicBrainzAlbumId", it) }
                    albumLabels.firstOrNull()?.let { put("label", it) }
                    albumExpectedTrackCount?.let { put("expectedTrackCount", it) }
                    newRelease?.timestamp?.takeIf { it > 0L }?.let {
                        put("addedAt", formatIsoTimestamp(it))
                    }
                    put("trackCount", sortedTracks.size)
                    put("totalDurationMs", albumDurationMs)
                    put("verifiedTrackCount", albumVerifiedCount)
                    put("playCount", albumPlayStats?.playCount ?: 0)
                    albumPlayStats?.lastPlayedMs?.takeIf { it > 0L }?.let {
                        put("lastPlayedAt", formatIsoTimestamp(it))
                    }
                    put("tracks", tracksJsonArray)
                }
                albumsJsonArray.put(albumJson)
            }

            val artistPlayStats = playLogIndex.byArtistKey[artistKey]
            val artistJson = JSONObject().apply {
                put("id", artist.id)
                put("name", artist.name)
                if (mergedStyles.isNotEmpty()) {
                    put("styles", JSONArray(mergedStyles.toList()))
                }
                resolvedMood?.let { put("mood", it) }
                audioDbDetails?.genre?.takeIf { it.isNotBlank() }?.let { put("genre", it) }
                audioDbDetails?.country?.takeIf { it.isNotBlank() }?.let { put("country", it) }
                audioDbDetails?.formedYear?.takeIf { it.isNotBlank() }?.let { put("formedYear", it) }
                audioDbDetails?.label?.takeIf { it.isNotBlank() }?.let { put("label", it) }
                audioDbDetails?.musicBrainzArtistId?.takeIf { it.isNotBlank() }?.let { put("musicBrainzArtistId", it) }
                audioDbDetails?.biography?.takeIf { it.isNotBlank() }?.let { put("biography", it) }
                audioDbDetails?.thumbnailUrl?.takeIf { it.isNotBlank() }?.let { put("thumbnailUrl", it) }
                put("albumCount", artist.albums.size)
                put("trackCount", artistTrackCount)
                put("playCount", artistPlayStats?.playCount ?: 0)
                artistPlayStats?.lastPlayedMs?.takeIf { it > 0L }?.let {
                    put("lastPlayedAt", formatIsoTimestamp(it))
                }
                put("albums", albumsJsonArray)
            }
            artistsJsonArray.put(artistJson)
        }

        val fileName = buildExportFileName(exportedAtMs)
        val rootJson = JSONObject().apply {
            put("schema", SCHEMA_VERSION)
            put("app", "CDPocket")
            put("exportedAt", formatIsoTimestamp(exportedAtMs))
            put("isSampleLibrary", usePreview)
            put("summary", JSONObject().apply {
                put("totalArtists", artists.size)
                put("totalAlbums", totalAlbums)
                put("totalTracks", totalTracks)
                put("totalDurationMs", totalDurationMs)
                put("verifiedTracks", verifiedTracks)
                put("totalPlays", playLogIndex.totalPlays)
                put("totalListeningTimeMs", playLogIndex.totalListeningMs)
            })
            if (playLogIndex.totalPlays > 0 || playLogIndex.recentPlays.isNotEmpty()) {
                put("listeningProfile", buildListeningProfileJson(playLogIndex))
            }
            put("artists", artistsJsonArray)
        }

        val result = LibraryMetadataExportResult(
            fileName = fileName,
            savedUri = null,
            artistCount = artists.size,
            albumCount = totalAlbums,
            trackCount = totalTracks
        )
        return rootJson to result
    }

    open fun exportToDeviceDownloads(
        outputFolderUriString: String?,
        previewSampleData: PreviewSampleLibraryData? = null
    ): LibraryMetadataExportResult? {
        val (rootJson, meta) = buildExportJson(outputFolderUriString, previewSampleData) ?: return null
        val jsonText = if (meta.trackCount > COMPACT_JSON_TRACK_THRESHOLD) {
            rootJson.toString()
        } else {
            rootJson.toString(2)
        }
        val bytes = jsonText.toByteArray(Charsets.UTF_8)
        val savedUri = downloadsWriter.writeToDownloads(
            fileName = meta.fileName,
            mimeType = "application/json",
            content = bytes
        )
        return meta.copy(savedUri = savedUri)
    }

    private fun readTrackMetadata(track: TrackInfo): FlacFileMetadata {
        val dataPath = track.dataPath
        if (!dataPath.isNullOrBlank()) {
            return libraryRepository.readFlacFileMetadata(dataPath)
        }
        if (track.id <= 0L) return FlacFileMetadata()
        val fallbackTags = runCatching { libraryRepository.getTrackFlacTags(track.id) }.getOrNull().orEmpty()
        return FlacFileMetadata(tags = fallbackTags)
    }

    private fun resolveAlbumRipRecord(
        track: TrackInfo,
        albumTitle: String,
        currentArtistDirName: String?,
        rootChildrenByName: Map<String, DocumentFile>,
        artistDirChildren: Map<String, DocumentFile>,
        cache: MutableMap<String, AlbumRipRecord>
    ): AlbumRipRecord {
        val dataPath = track.dataPath
        if (!dataPath.isNullOrBlank()) {
            val parts = dataPath.trimEnd('/').split('/')
            val albumFolderName = if (parts.size >= 2) parts[parts.size - 2] else null
            val artistFolderName = if (parts.size >= 3) parts[parts.size - 3] else null
            if (!albumFolderName.isNullOrBlank() && !artistFolderName.isNullOrBlank()) {
                val cacheKey = "$artistFolderName/$albumFolderName"
                return cache.getOrPut(cacheKey) {
                    val albumDoc = if (currentArtistDirName != null &&
                        currentArtistDirName.equals(artistFolderName, ignoreCase = true)
                    ) {
                        artistDirChildren[albumFolderName]
                            ?: artistDirChildren.entries.firstOrNull {
                                it.key.equals(albumFolderName, ignoreCase = true)
                            }?.value
                    } else {
                        rootChildrenByName[artistFolderName]?.findFile(albumFolderName)
                    }
                    readAlbumJsonl(albumDoc)
                }
            }
        }

        val safeAlbum = albumTitle.replace("/", "_")
        val fallbackDoc = artistDirChildren[safeAlbum]
            ?: artistDirChildren.entries.firstOrNull { it.key.equals(safeAlbum, ignoreCase = true) }?.value
        if (fallbackDoc != null) {
            val cacheKey = fallbackDoc.uri.toString()
            return cache.getOrPut(cacheKey) { readAlbumJsonl(fallbackDoc) }
        }
        return AlbumRipRecord()
    }

    private fun readAlbumJsonl(albumDir: DocumentFile?): AlbumRipRecord {
        if (albumDir == null || !albumDir.isDirectory) return AlbumRipRecord()
        val jsonlFile = albumDir.findFile("CDPocket.jsonl")
            ?: albumDir.findFile("BitPerfect.jsonl")
            ?: return AlbumRipRecord()

        var expectedTrackCount: Int? = null
        val trackRecords = mutableMapOf<String, JSONObject>()

        try {
            context.contentResolver.openInputStream(jsonlFile.uri)?.use { stream ->
                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                    reader.forEachLine { line ->
                        if (line.isNotBlank()) {
                            runCatching {
                                val obj = JSONObject(line)
                                val disc = obj.optInt("disc", -1)
                                val track = obj.optInt("track", -1)
                                val total = if (obj.has("totalTracks")) obj.optInt("totalTracks", -1) else -1
                                if (total > 0 && expectedTrackCount == null) {
                                    expectedTrackCount = total
                                }
                                if (disc != -1 && track != -1) {
                                    trackRecords["$disc-$track"] = obj
                                }
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            AppLogger.w(TAG, "Failed reading album jsonl: ${e.message}")
        }

        return AlbumRipRecord(expectedTrackCount = expectedTrackCount, trackRecords = trackRecords)
    }

    private fun readArtistsJson(artistsFile: DocumentFile?): Map<String, ArtistsJsonEntry> {
        if (artistsFile == null) return emptyMap()
        val content = readTextFromUri(artistsFile.uri) ?: return emptyMap()
        if (content.isBlank()) return emptyMap()

        return try {
            val root = JSONObject(content)
            val result = mutableMapOf<String, ArtistsJsonEntry>()
            val keys = root.keys()
            while (keys.hasNext()) {
                val artistKey = keys.next()
                val obj = root.optJSONObject(artistKey) ?: continue
                val styles = linkedSetOf<String>()
                val arr = obj.optJSONArray("styles")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        arr.optString(i)?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }?.let {
                            styles.add(it)
                        }
                    }
                }
                val mood = obj.optString("mood", "").trim().takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
                result[artistKey.trim().lowercase(Locale.ROOT)] = ArtistsJsonEntry(styles = styles, mood = mood)
            }
            result
        } catch (e: Exception) {
            AppLogger.w(TAG, "Failed reading artists.json: ${e.message}")
            emptyMap()
        }
    }

    private fun readArtistJsonDetails(artistJsonFile: DocumentFile?): AudioDbArtistDetails? {
        if (artistJsonFile == null) return null
        val content = readTextFromUri(artistJsonFile.uri) ?: return null
        if (content.isBlank()) return null

        return try {
            val root = JSONObject(content)
            val arr = root.optJSONArray("artists") ?: return null
            if (arr.length() == 0) return null
            val first = arr.getJSONObject(0)
            AudioDbArtistDetails(
                biography = cleanJsonString(first, "strBiography") ?: cleanJsonString(first, "strBiographyEN"),
                genre = cleanJsonString(first, "strGenre"),
                style = cleanJsonString(first, "strStyle"),
                mood = cleanJsonString(first, "strMood"),
                country = cleanJsonString(first, "strCountry"),
                formedYear = cleanJsonString(first, "intFormedYear") ?: cleanJsonString(first, "intBornYear"),
                label = cleanJsonString(first, "strLabel"),
                musicBrainzArtistId = cleanJsonString(first, "strMusicBrainzID"),
                thumbnailUrl = cleanJsonString(first, "strArtistThumb")
            )
        } catch (e: Exception) {
            AppLogger.w(TAG, "Failed reading artist.json: ${e.message}")
            null
        }
    }

    private fun readNewReleasesIndex(file: DocumentFile?): Pair<Map<Long, NewReleaseEntry>, Map<String, NewReleaseEntry>> {
        if (file == null) return emptyMap<Long, NewReleaseEntry>() to emptyMap()
        val byId = mutableMapOf<Long, NewReleaseEntry>()
        val byKey = mutableMapOf<String, NewReleaseEntry>()

        try {
            context.contentResolver.openInputStream(file.uri)?.use { stream ->
                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                    reader.forEachLine { line ->
                        if (line.isNotBlank()) {
                            runCatching {
                                val obj = JSONObject(line)
                                val albumId = obj.optLong("albumId", -1L)
                                val artist = obj.optString("artist", "").trim()
                                val albumTitle = obj.optString("albumTitle", "").trim()
                                val tagsList = mutableListOf<String>()
                                val tagsArr = obj.optJSONArray("tags")
                                if (tagsArr != null) {
                                    for (i in 0 until tagsArr.length()) {
                                        tagsArr.optString(i)?.trim()?.takeIf { it.isNotEmpty() }?.let { tagsList.add(it) }
                                    }
                                }
                                val entry = NewReleaseEntry(
                                    timestamp = obj.optLong("timestamp", 0L).takeIf { it > 0L },
                                    genre = cleanJsonString(obj, "genre"),
                                    year = cleanJsonString(obj, "year"),
                                    albumArtist = cleanJsonString(obj, "albumArtist"),
                                    mbAlbumId = cleanJsonString(obj, "mbAlbumId"),
                                    tags = tagsList
                                )
                                if (albumId != -1L) {
                                    byId[albumId] = entry
                                }
                                if (artist.isNotEmpty() && albumTitle.isNotEmpty()) {
                                    byKey[normalizeAlbumKey(artist, albumTitle)] = entry
                                }
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            AppLogger.w(TAG, "Failed reading new-releases.jsonl: ${e.message}")
        }

        return byId to byKey
    }

    private fun readRecentlyPlayedIndex(file: DocumentFile?): PlayLogIndex {
        if (file == null) return PlayLogIndex()
        var totalPlays = 0
        var overallListeningMs = 0L
        val byTrackId = mutableMapOf<Long, TrackPlayStats>()
        val byTrackKey = mutableMapOf<String, TrackPlayStats>()
        val byAlbumId = mutableMapOf<Long, AggregatePlayStats>()
        val byAlbumKey = mutableMapOf<String, AggregatePlayStats>()
        val byArtistKey = mutableMapOf<String, AggregatePlayStats>()
        val recentPlays = ArrayDeque<RecentPlaySummary>()

        try {
            context.contentResolver.openInputStream(file.uri)?.use { stream ->
                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                    reader.forEachLine { line ->
                        if (line.isNotBlank()) {
                            runCatching {
                                val obj = JSONObject(line)
                                val artist = obj.optString("artist", "").trim()
                                val trackTitle = obj.optString("trackTitle", "").trim()
                                val albumTitle = obj.optString("albumTitle", "").trim()
                                val trackId = obj.optLong("trackId", -1L)
                                val albumId = obj.optLong("albumId", -1L)
                                val timestamp = obj.optLong("timestamp", 0L)
                                val durationMs = obj.optLong("durationMs", 0L).coerceAtLeast(0L)
                                val speakerType = cleanJsonString(obj, "speakerType")

                                if (artist.isNotEmpty() && trackTitle.isNotEmpty()) {
                                    totalPlays++
                                    overallListeningMs += durationMs

                                    fun updateTrackStats(stats: TrackPlayStats) {
                                        stats.playCount++
                                        if (timestamp > stats.lastPlayedMs) stats.lastPlayedMs = timestamp
                                        speakerType?.let { stats.speakerTypes.add(it) }
                                        if (obj.has("bpm")) stats.bpm = obj.optDouble("bpm").takeIf { !it.isNaN() }
                                        cleanJsonString(obj, "initialKey")?.let { stats.initialKey = it }
                                        if (obj.has("energy")) stats.energy = obj.optDouble("energy").takeIf { !it.isNaN() }
                                        if (obj.has("replayGainDb")) stats.replayGainDb = obj.optDouble("replayGainDb").takeIf { !it.isNaN() }
                                        if (obj.has("replayGainPeak")) stats.replayGainPeak = obj.optDouble("replayGainPeak").takeIf { !it.isNaN() }
                                    }

                                    fun updateAggregateStats(stats: AggregatePlayStats) {
                                        stats.playCount++
                                        if (timestamp > stats.lastPlayedMs) stats.lastPlayedMs = timestamp
                                        stats.totalListeningMs += durationMs
                                    }

                                    if (trackId > 0L) {
                                        updateTrackStats(byTrackId.getOrPut(trackId) { TrackPlayStats() })
                                    }
                                    val tKey = normalizeTrackKey(artist, albumTitle, trackTitle)
                                    updateTrackStats(byTrackKey.getOrPut(tKey) { TrackPlayStats() })

                                    if (albumId > 0L) {
                                        updateAggregateStats(byAlbumId.getOrPut(albumId) { AggregatePlayStats() })
                                    }
                                    if (albumTitle.isNotEmpty()) {
                                        updateAggregateStats(byAlbumKey.getOrPut(normalizeAlbumKey(artist, albumTitle)) { AggregatePlayStats() })
                                    }

                                    updateAggregateStats(byArtistKey.getOrPut(artist.lowercase(Locale.ROOT)) { AggregatePlayStats() })

                                    recentPlays.addLast(
                                        RecentPlaySummary(
                                            timestampMs = timestamp,
                                            artist = artist,
                                            albumTitle = albumTitle,
                                            trackTitle = trackTitle,
                                            speakerType = speakerType,
                                            durationMs = durationMs
                                        )
                                    )
                                    if (recentPlays.size > MAX_RECENT_PLAYS) {
                                        recentPlays.removeFirst()
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            AppLogger.w(TAG, "Failed reading recently-played.jsonl: ${e.message}")
        }

        return PlayLogIndex(
            totalPlays = totalPlays,
            totalListeningMs = overallListeningMs,
            byTrackId = byTrackId,
            byTrackKey = byTrackKey,
            byAlbumId = byAlbumId,
            byAlbumKey = byAlbumKey,
            byArtistKey = byArtistKey,
            recentPlays = recentPlays.toList().reversed()
        )
    }

    private fun buildListeningProfileJson(playLogIndex: PlayLogIndex): JSONObject {
        return JSONObject().apply {
            put("totalPlays", playLogIndex.totalPlays)
            put("totalListeningTimeMs", playLogIndex.totalListeningMs)

            val topArtistsArray = JSONArray()
            playLogIndex.byArtistKey.entries
                .sortedByDescending { it.value.playCount }
                .take(10)
                .forEach { (artistKey, stats) ->
                    topArtistsArray.put(JSONObject().apply {
                        put("artistKey", artistKey)
                        put("playCount", stats.playCount)
                        put("totalListeningMs", stats.totalListeningMs)
                        if (stats.lastPlayedMs > 0L) {
                            put("lastPlayedAt", formatIsoTimestamp(stats.lastPlayedMs))
                        }
                    })
                }
            if (topArtistsArray.length() > 0) {
                put("topArtists", topArtistsArray)
            }

            val recentArray = JSONArray()
            playLogIndex.recentPlays.forEach { entry ->
                recentArray.put(JSONObject().apply {
                    if (entry.timestampMs > 0L) {
                        put("playedAt", formatIsoTimestamp(entry.timestampMs))
                    }
                    put("artist", entry.artist)
                    if (entry.albumTitle.isNotEmpty()) put("albumTitle", entry.albumTitle)
                    put("trackTitle", entry.trackTitle)
                    entry.speakerType?.let { put("speakerType", it) }
                    put("durationMs", entry.durationMs)
                })
            }
            if (recentArray.length() > 0) {
                put("recentPlays", recentArray)
            }
        }
    }

    private fun readTextFromUri(uri: Uri): String? {
        return try {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                readStreamUtf8(stream)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun readStreamUtf8(stream: InputStream): String {
        return BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
    }

    private fun cleanJsonString(obj: JSONObject, key: String): String? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val value = obj.optString(key, "").trim()
        return value.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
    }

    private fun normalizeAlbumKey(artist: String, albumTitle: String): String {
        return "${artist.trim().lowercase(Locale.ROOT)}|${albumTitle.trim().lowercase(Locale.ROOT)}"
    }

    private fun normalizeTrackKey(artist: String, albumTitle: String, trackTitle: String): String {
        return "${artist.trim().lowercase(Locale.ROOT)}|${albumTitle.trim().lowercase(Locale.ROOT)}|${trackTitle.trim().lowercase(Locale.ROOT)}"
    }

    companion object {
        private const val TAG = "LibraryMetadataExporter"
        const val SCHEMA_VERSION = "cdpocket.library.metadata.v1"
        private const val MAX_RECENT_PLAYS = 25
        private const val COMPACT_JSON_TRACK_THRESHOLD = 200

        private val FILE_TIMESTAMP_FORMATTER = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.US)
            .withZone(ZoneOffset.UTC)

        fun buildExportFileName(timestampMs: Long): String {
            val stamp = FILE_TIMESTAMP_FORMATTER.format(Instant.ofEpochMilli(timestampMs))
            return "cdpocket-library-metadata-$stamp.json"
        }

        fun formatIsoTimestamp(timestampMs: Long): String {
            return DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(timestampMs))
        }
    }
}
