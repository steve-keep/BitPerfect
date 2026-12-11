package com.bitperfect.app.library

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import androidx.documentfile.provider.DocumentFile
import java.net.URLDecoder
import java.io.BufferedReader

import com.bitperfect.core.utils.AppLogger
import org.json.JSONObject
import org.json.JSONArray
import kotlinx.coroutines.sync.Mutex
import java.io.InputStreamReader
import kotlinx.coroutines.sync.withLock
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.flac.FlacTag
import org.jaudiotagger.tag.vorbiscomment.VorbisCommentTag
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.channels.BufferOverflow
import com.bitperfect.app.usb.MediaScannerHelper

open class LibraryRepository(
    private val context: Context,
    private val artistMetadataCache: ArtistMetadataCache = ArtistMetadataCache(context)
) {

    internal fun escapeSqlLike(value: String): String {
        return value.replace("\\", "\\\\")
            .replace("%", "\\%")
            .replace("_", "\\_")
    }

    internal val artistsJsonMutex = Mutex()
    private var cachedArtistsData: Map<String, Pair<Set<String>, String>>? = null
    private var artistsFileLastModified: Long = 0L


    open val onLibraryUpdated = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    open fun getRecentlyPlayedAlbums(outputFolderUriString: String?, limit: Int = 10): List<Pair<ArtistInfo, AlbumInfo>> {
        return readAlbumLogEntries(outputFolderUriString, "recently-played.jsonl", limit)
    }

    open fun getLatestRippedAlbums(outputFolderUriString: String?, limit: Int = 10): List<Pair<ArtistInfo, AlbumInfo>> {
        return readAlbumLogEntries(outputFolderUriString, "new-releases.jsonl", limit)
    }

    private fun readAlbumLogEntries(
        outputFolderUriString: String?,
        fileName: String,
        limit: Int
    ): List<Pair<ArtistInfo, AlbumInfo>> {
        if (outputFolderUriString.isNullOrBlank()) {
            return emptyList()
        }

        val parentDir = try {
            DocumentFile.fromTreeUri(context, Uri.parse(outputFolderUriString))
        } catch (e: Exception) {
            null
        }

        if (parentDir == null || !parentDir.exists() || !parentDir.isDirectory) {
            return emptyList()
        }

        val logFile = try {
            parentDir.findFile(fileName)
        } catch (e: Exception) {
            null
        } ?: return emptyList()

        val libraryArtists = getLibrary(outputFolderUriString)
        return try {
            context.contentResolver.openInputStream(logFile.uri)?.use { inputStream ->
                parseAndResolveAlbumLog(inputStream, libraryArtists, limit)
            } ?: emptyList()
        } catch (e: Exception) {
            e.printStackTrace()
            emptyList()
        }
    }

    internal fun parseAndResolveAlbumLog(
        inputStream: java.io.InputStream,
        libraryArtists: List<ArtistInfo>,
        limit: Int = 10
    ): List<Pair<ArtistInfo, AlbumInfo>> {
        if (libraryArtists.isEmpty() || limit <= 0) {
            return emptyList()
        }

        val albumById = mutableMapOf<Long, Pair<ArtistInfo, AlbumInfo>>()
        val albumByArtistAndTitle = mutableMapOf<Pair<String, String>, Pair<ArtistInfo, AlbumInfo>>()
        val albumsByTitle = mutableMapOf<String, MutableList<Pair<ArtistInfo, AlbumInfo>>>()

        for (artistInfo in libraryArtists) {
            val normalizedArtist = artistInfo.name.trim().lowercase()
            for (albumInfo in artistInfo.albums) {
                val entry = Pair(artistInfo, albumInfo)
                albumById[albumInfo.id] = entry
                val normalizedTitle = albumInfo.title.trim().lowercase()
                albumByArtistAndTitle.putIfAbsent(Pair(normalizedArtist, normalizedTitle), entry)
                albumsByTitle.getOrPut(normalizedTitle) { mutableListOf() }.add(entry)
            }
        }

        // Preserve insertion order so re-played or newer entries move to the end
        val resolvedAlbumsMap = LinkedHashMap<Long, Pair<ArtistInfo, AlbumInfo>>()

        BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8)).use { reader ->
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                val trimmed = line!!.trim()
                if (trimmed.isEmpty()) continue
                try {
                    val json = JSONObject(trimmed)
                    val albumId = json.optLong("albumId", -1L)
                    val albumTitle = json.optString("albumTitle", "").trim()
                    val artistName = json.optString("artist", "").trim()
                    val albumArtist = json.optString("albumArtist", "").trim()

                    val resolved: Pair<ArtistInfo, AlbumInfo>? = when {
                        albumId != -1L && albumById.containsKey(albumId) -> albumById[albumId]
                        albumTitle.isNotEmpty() -> {
                            val normalizedTitle = albumTitle.lowercase()
                            val byAlbumArtist = if (albumArtist.isNotEmpty()) {
                                albumByArtistAndTitle[Pair(albumArtist.lowercase(), normalizedTitle)]
                            } else {
                                null
                            }
                            val byArtist = if (byAlbumArtist == null && artistName.isNotEmpty()) {
                                albumByArtistAndTitle[Pair(artistName.lowercase(), normalizedTitle)]
                            } else {
                                null
                            }
                            val candidates = albumsByTitle[normalizedTitle]
                            byAlbumArtist
                                ?: byArtist
                                ?: candidates?.firstOrNull { (libArtist, _) ->
                                    (albumArtist.isNotEmpty() && libArtist.name.contains(albumArtist, ignoreCase = true)) ||
                                        (artistName.isNotEmpty() && libArtist.name.contains(artistName, ignoreCase = true))
                                }
                                ?: candidates?.firstOrNull()
                        }
                        else -> null
                    }

                    if (resolved != null) {
                        val resolvedAlbumId = resolved.second.id
                        resolvedAlbumsMap.remove(resolvedAlbumId)
                        resolvedAlbumsMap[resolvedAlbumId] = resolved
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }

        return resolvedAlbumsMap.values.toList().takeLast(limit).reversed()
    }

    open fun readFlacFileMetadata(filePath: String): FlacFileMetadata {
        val file = File(filePath)
        if (!file.exists()) return FlacFileMetadata()

        readFlacHeaderLightweight(file)?.let { return it }

        return try {
            val f = AudioFileIO.read(file)
            val tag = f.tag
            val tagMap = mutableMapOf<String, String>()

            if (tag is FlacTag && tag.vorbisCommentTag != null) {
                val vorbis = tag.vorbisCommentTag
                val it = vorbis.fields
                while (it.hasNext()) {
                    val field = it.next()
                    val key = field.id.uppercase(java.util.Locale.ROOT)
                    val value = field.toString()
                    if (value.isNotBlank()) {
                        tagMap[key] = value
                    }
                }
            } else if (tag is VorbisCommentTag) {
                val it = tag.fields
                while (it.hasNext()) {
                    val field = it.next()
                    val key = field.id.uppercase(java.util.Locale.ROOT)
                    val value = field.toString()
                    if (value.isNotBlank()) {
                        tagMap[key] = value
                    }
                }
            }

            val header = f.audioHeader
            FlacFileMetadata(
                tags = tagMap,
                format = header?.format?.takeIf { it.isNotBlank() },
                bitsPerSample = header?.bitsPerSample?.takeIf { it > 0 },
                sampleRateHz = header?.sampleRateAsNumber?.takeIf { it > 0 },
                bitrateKbps = header?.bitRate?.takeIf { it.isNotBlank() }
            )
        } catch (t: Throwable) {
            AppLogger.w("LibraryRepository", "Failed reading audio metadata for $filePath: ${t.message}")
            FlacFileMetadata()
        }
    }

    internal fun readFlacHeaderLightweight(file: File): FlacFileMetadata? {
        if (!file.isFile || !file.canRead()) return null
        return try {
            java.io.BufferedInputStream(java.io.FileInputStream(file), 8192).use { input ->
                val magic = ByteArray(4)
                if (!readFully(input, magic, 4)) return null
                if (magic[0] != 0x66.toByte() || magic[1] != 0x4C.toByte() ||
                    magic[2] != 0x61.toByte() || magic[3] != 0x43.toByte()
                ) {
                    return null
                }

                var headerBytesRead = 4L
                var sampleRateHz: Int? = null
                var bitsPerSample: Int? = null
                var totalSamples = 0L
                val tagMap = mutableMapOf<String, String>()
                val blockHeader = ByteArray(4)

                for (blockIndex in 0 until MAX_FLAC_METADATA_BLOCKS) {
                    if (!readFully(input, blockHeader, 4)) break
                    val isLast = (blockHeader[0].toInt() and 0x80) != 0
                    val blockType = blockHeader[0].toInt() and 0x7F
                    val blockLength = ((blockHeader[1].toInt() and 0xFF) shl 16) or
                        ((blockHeader[2].toInt() and 0xFF) shl 8) or
                        (blockHeader[3].toInt() and 0xFF)
                    headerBytesRead += 4L + blockLength

                    when (blockType) {
                        FLAC_BLOCK_STREAMINFO -> {
                            val toRead = minOf(blockLength, 34)
                            if (toRead > 0) {
                                val streamInfo = ByteArray(toRead)
                                if (!readFully(input, streamInfo, toRead)) break
                                if (toRead >= 18) {
                                    val sr = ((streamInfo[10].toInt() and 0xFF) shl 12) or
                                        ((streamInfo[11].toInt() and 0xFF) shl 4) or
                                        ((streamInfo[12].toInt() and 0xF0) ushr 4)
                                    val bps = (((streamInfo[12].toInt() and 0x01) shl 4) or
                                        ((streamInfo[13].toInt() and 0xF0) ushr 4)) + 1
                                    val samples = ((streamInfo[13].toLong() and 0x0F) shl 32) or
                                        ((streamInfo[14].toLong() and 0xFF) shl 24) or
                                        ((streamInfo[15].toLong() and 0xFF) shl 16) or
                                        ((streamInfo[16].toLong() and 0xFF) shl 8) or
                                        (streamInfo[17].toLong() and 0xFF)
                                    if (sr > 0) sampleRateHz = sr
                                    if (bps > 0) bitsPerSample = bps
                                    if (samples > 0L) totalSamples = samples
                                }
                            }
                            if (blockLength > toRead && !skipFully(input, (blockLength - toRead).toLong())) break
                        }
                        FLAC_BLOCK_VORBIS_COMMENT -> {
                            if (blockLength in 8..MAX_VORBIS_COMMENT_BYTES) {
                                val commentBytes = ByteArray(blockLength)
                                if (!readFully(input, commentBytes, blockLength)) break
                                parseVorbisCommentBlock(commentBytes, tagMap)
                            } else if (!skipFully(input, blockLength.toLong())) {
                                break
                            }
                        }
                        else -> {
                            if (!skipFully(input, blockLength.toLong())) break
                        }
                    }

                    if (isLast) break
                }

                val bitrateKbps = if (sampleRateHz != null && sampleRateHz > 0 && totalSamples > 0L) {
                    val audioBytes = (file.length() - headerBytesRead).coerceAtLeast(0L)
                    val durationSec = totalSamples.toDouble() / sampleRateHz.toDouble()
                    if (audioBytes > 0L && durationSec > 0.0) {
                        kotlin.math.round((audioBytes * 8.0) / 1000.0 / durationSec)
                            .toInt()
                            .takeIf { it > 0 }
                            ?.toString()
                    } else {
                        null
                    }
                } else {
                    null
                }

                FlacFileMetadata(
                    tags = tagMap,
                    format = bitsPerSample?.let { "FLAC $it bits" } ?: "FLAC",
                    bitsPerSample = bitsPerSample,
                    sampleRateHz = sampleRateHz,
                    bitrateKbps = bitrateKbps
                )
            }
        } catch (t: Throwable) {
            AppLogger.w("LibraryRepository", "Lightweight FLAC parse failed for ${file.name}: ${t.message}")
            null
        }
    }

    private fun parseVorbisCommentBlock(bytes: ByteArray, outTags: MutableMap<String, String>) {
        if (bytes.size < 8) return
        val vendorLen = readLittleEndianInt(bytes, 0)
        if (vendorLen < 0 || 8L + vendorLen > bytes.size) return
        var offset = 4 + vendorLen
        if (offset + 4 > bytes.size) return
        val commentCount = readLittleEndianInt(bytes, offset)
        offset += 4
        if (commentCount <= 0) return

        val cappedCount = minOf(commentCount, MAX_VORBIS_COMMENTS)
        for (i in 0 until cappedCount) {
            if (offset + 4 > bytes.size) break
            val len = readLittleEndianInt(bytes, offset)
            offset += 4
            if (len < 0 || offset.toLong() + len > bytes.size) break
            val entry = String(bytes, offset, len, Charsets.UTF_8)
            offset += len
            val eqIndex = entry.indexOf('=')
            if (eqIndex > 0) {
                val key = entry.substring(0, eqIndex).trim().uppercase(java.util.Locale.ROOT)
                val value = entry.substring(eqIndex + 1)
                if (key.isNotEmpty() && value.isNotBlank()) {
                    outTags[key] = value
                }
            }
        }
    }

    private fun readLittleEndianInt(bytes: ByteArray, offset: Int): Int {
        return (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
    }

    private fun readFully(input: java.io.InputStream, buffer: ByteArray, length: Int): Boolean {
        var totalRead = 0
        while (totalRead < length) {
            val read = input.read(buffer, totalRead, length - totalRead)
            if (read < 0) return false
            totalRead += read
        }
        return true
    }

    private fun skipFully(input: java.io.InputStream, bytes: Long): Boolean {
        var remaining = bytes
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                if (input.read() < 0) return false
                remaining--
            }
        }
        return true
    }

    private companion object {
        const val FLAC_BLOCK_STREAMINFO = 0
        const val FLAC_BLOCK_VORBIS_COMMENT = 4
        const val MAX_FLAC_METADATA_BLOCKS = 512
        const val MAX_VORBIS_COMMENT_BYTES = 4 * 1024 * 1024
        const val MAX_VORBIS_COMMENTS = 10_000
    }

    internal fun readFlacTags(filePath: String): Map<String, String> {
        return readFlacFileMetadata(filePath).tags
    }

    open fun getTrackFlacTags(trackId: Long): Map<String, String> {
        val track = getTrack(trackId, null) ?: return emptyMap()
        val dataPath = track.dataPath ?: return emptyMap()
        return readFlacTags(dataPath)
    }

    open suspend fun appendNewRelease(outputFolderUriString: String?, albumId: Long, albumTitle: String, artist: String, trackId: Long? = null) {
        if (outputFolderUriString.isNullOrBlank()) return

        val parentDir = DocumentFile.fromTreeUri(context, Uri.parse(outputFolderUriString))
        if (parentDir == null || !parentDir.exists() || !parentDir.isDirectory) return

        val recentFile = parentDir.findFile("new-releases.jsonl") ?: parentDir.createFile("application/x-ndjson", "new-releases.jsonl")
        if (recentFile == null) return

        try {
            val json = JSONObject().apply {
                put("timestamp", System.currentTimeMillis())
                put("albumId", albumId)
                put("albumTitle", albumTitle)
                put("artist", artist)

                if (trackId != null) {
                    put("trackId", trackId)
                    val tags = getTrackFlacTags(trackId)
                    tags["GENRE"]?.let { put("genre", it) }
                    tags["DATE"]?.let { put("year", it) }
                    tags["ALBUMARTIST"]?.let { put("albumArtist", it) }
                    tags["MUSICBRAINZ_ALBUMID"]?.let { put("mbAlbumId", it) }

                    val styleTags = mutableListOf<String>()
                    for ((key, value) in tags) {
                        if (key == "STYLE" || key == "GENRE") {
                            styleTags.add(value)
                        }
                    }
                    if (styleTags.isNotEmpty()) {
                        val jsonArray = org.json.JSONArray()
                        styleTags.distinct().forEach { jsonArray.put(it) }
                        put("tags", jsonArray)
                    }

                    if (styleTags.isNotEmpty()) {

                        val updatesObj = JSONObject().apply {

                            val arr = JSONArray()

                            styleTags.distinct().forEach { arr.put(it.lowercase().trim()) }

                            put("styles", arr)

                        }

                            mergeArtistData(outputFolderUriString, artist, updatesObj)
                    }

                }
            }

            context.contentResolver.openOutputStream(recentFile.uri, "wa")?.use { out ->
                out.write((json.toString() + "\n").toByteArray(Charsets.UTF_8))
            }
            MediaScannerHelper.scanSafUri(context, recentFile.uri)
            onLibraryUpdated.tryEmit(Unit)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun getRelativePathFromUri(outputFolderUriString: String?): String? {
        if (outputFolderUriString.isNullOrBlank()) return null
        val decodedUri = URLDecoder.decode(outputFolderUriString, "UTF-8")
        val pathIndex = decodedUri.lastIndexOf(":")
        if (pathIndex == -1 || pathIndex == decodedUri.length - 1) {
            return null
        }
        var relativePath = decodedUri.substring(pathIndex + 1)
        if (relativePath.endsWith("/")) {
            relativePath = relativePath.dropLast(1)
        }
        if (relativePath.startsWith("/")) {
            relativePath = relativePath.drop(1)
        }
        return relativePath
    }

    open fun getTotalTracks(outputFolderUriString: String?): Int {
        if (outputFolderUriString.isNullOrBlank()) {
            return 0
        }

        val relativePath = getRelativePathFromUri(outputFolderUriString) ?: return 0

        val projection = arrayOf(MediaStore.Audio.Media._ID)
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? ESCAPE '\\'"
        val selectionArgs = arrayOf("${escapeSqlLike(relativePath)}/%")

        var total = 0
        context.contentResolver.query(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            projection,
            selection,
            selectionArgs,
            null
        )?.use { cursor ->
            total = cursor.count
        }
        return total
    }

    private fun normalizeArtistNameForSort(name: String): String {
        val lower = name.lowercase().trim()
        return when {
            lower.startsWith("the ") -> lower.substring(4)
            lower.startsWith("a ") -> lower.substring(2)
            lower.startsWith("an ") -> lower.substring(3)
            else -> lower
        }
    }


    open fun getListeningStatistics(outputFolderUriString: String?): ListeningStats? {
        if (outputFolderUriString.isNullOrBlank()) {
            return null
        }

        val parentDir = try {
            DocumentFile.fromTreeUri(context, Uri.parse(outputFolderUriString))
        } catch (e: Exception) {
            null
        }

        if (parentDir == null || !parentDir.exists() || !parentDir.isDirectory) {
            return null
        }

        val recentFile = try {
             parentDir.findFile("recently-played.jsonl")
        } catch (e: Exception) { null } ?: return null

        var totalTimeListenedMs = 0L
        val artistPlayCounts = mutableMapOf<String, Int>()
        // Top tracks counting Map<Pair<Title, Artist>, Count>
        val allTimeSongs = mutableMapOf<Pair<String, String>, Int>()
        val thisMonthSongs = mutableMapOf<Pair<String, String>, Int>()
        val thisYearSongs = mutableMapOf<Pair<String, String>, Int>()
        val songAlbums = mutableMapOf<Pair<String, String>, Pair<Long, String>>()

        val now = ZonedDateTime.now(ZoneId.systemDefault())
        val currentMonth = now.monthValue
        val currentYear = now.year

        var artistArtUriFallback = mutableMapOf<String, Uri>()

        try {
            context.contentResolver.openInputStream(recentFile.uri)?.use { inputStream ->
                BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8)).use { reader ->
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        if (line!!.isBlank()) continue
                        try {
                            val json = JSONObject(line!!)
                            val timestamp = json.optLong("timestamp", 0L)
                            val durationMs = json.optLong("durationMs", 0L)
                            val artistName = json.optString("artist")
                            val trackTitle = json.optString("trackTitle")
                            val albumId = json.optLong("albumId", -1L)

                            if (artistName.isNotEmpty() && trackTitle.isNotEmpty()) {
                                totalTimeListenedMs += durationMs
                                artistPlayCounts[artistName] = artistPlayCounts.getOrDefault(artistName, 0) + 1

                                val songKey = Pair(trackTitle, artistName)
                                allTimeSongs[songKey] = allTimeSongs.getOrDefault(songKey, 0) + 1
                                val albumTitle = json.optString("albumTitle", "")
                                songAlbums[songKey] = Pair(albumId, albumTitle)

                                if (timestamp > 0) {
                                    val playDate = ZonedDateTime.ofInstant(Instant.ofEpochMilli(timestamp), ZoneId.systemDefault())
                                    if (playDate.year == currentYear) {
                                        thisYearSongs[songKey] = thisYearSongs.getOrDefault(songKey, 0) + 1
                                        if (playDate.monthValue == currentMonth) {
                                            thisMonthSongs[songKey] = thisMonthSongs.getOrDefault(songKey, 0) + 1
                                        }
                                    }
                                }

                                if (albumId != -1L && !artistArtUriFallback.containsKey(artistName)) {
                                    val albumArtBaseUri = Uri.parse("content://media/external/audio/albumart")
                                    artistArtUriFallback[artistName] = ContentUris.withAppendedId(albumArtBaseUri, albumId)
                                }
                            }
                        } catch (e: Exception) {
                            // ignore malformed line
                        }
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
            return null
        }

        val topArtistEntry = artistPlayCounts.entries.maxByOrNull { it.value }
        val topArtist = topArtistEntry?.let { entry ->
            var thumbUriStr = getArtistThumbnailUrl(entry.key, outputFolderUriString)
            val thumbUri = if (thumbUriStr != null) Uri.parse(thumbUriStr) else artistArtUriFallback[entry.key]
            TopArtist(entry.key, entry.value, thumbUri)
        }

        val topSongsAllTime = allTimeSongs.entries
            .sortedByDescending { it.value }
            .take(5)
            .map {
                val albumInfo = songAlbums[it.key]
                TopSong(it.key.first, it.key.second, it.value, albumInfo?.first ?: -1L, albumInfo?.second ?: "")
            }

        val topSongsThisMonth = thisMonthSongs.entries
            .sortedByDescending { it.value }
            .take(3)
            .map {
                val albumInfo = songAlbums[it.key]
                TopSong(it.key.first, it.key.second, it.value, albumInfo?.first ?: -1L, albumInfo?.second ?: "")
            }

        val topSongsThisYear = thisYearSongs.entries
            .sortedByDescending { it.value }
            .take(3)
            .map {
                val albumInfo = songAlbums[it.key]
                TopSong(it.key.first, it.key.second, it.value, albumInfo?.first ?: -1L, albumInfo?.second ?: "")
            }

        return ListeningStats(
            mostListenedArtist = topArtist,
            totalTimeListenedMs = totalTimeListenedMs,
            topSongsAllTime = topSongsAllTime,
            topSongsThisMonth = topSongsThisMonth,
            topSongsThisYear = topSongsThisYear
        )
    }

    open fun getLibrary(outputFolderUriString: String?): List<ArtistInfo> {
        if (outputFolderUriString.isNullOrBlank()) {
            return emptyList()
        }

        val relativePath = getRelativePathFromUri(outputFolderUriString) ?: return emptyList()

        val projection = arrayOf(
            MediaStore.Audio.Media.ARTIST_ID,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM_ID,
            MediaStore.Audio.Media.ALBUM
        )

        // Add trailing % for LIKE query
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? ESCAPE '\\'"
        // Need a trailing slash to match a directory and everything under it
        val selectionArgs = arrayOf("${escapeSqlLike(relativePath)}/%")

        val sortOrder = "${MediaStore.Audio.Media.ARTIST} ASC, ${MediaStore.Audio.Media.ALBUM} ASC"

        val albumsByArtist = mutableMapOf<Long, MutableMap<Long, AlbumInfo>>()
        val artistNames = mutableMapOf<Long, String>()

        context.contentResolver.query(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            projection,
            selection,
            selectionArgs,
            sortOrder
        )?.use { cursor ->
            val artistIdCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST_ID)
            val artistCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
            val albumIdCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM_ID)
            val albumCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)

            val albumArtBaseUri = Uri.parse("content://media/external/audio/albumart")

            while (cursor.moveToNext()) {
                val artistId = cursor.getLong(artistIdCol)
                val artistName = cursor.getString(artistCol) ?: "Unknown Artist"
                val albumId = cursor.getLong(albumIdCol)
                val albumTitle = cursor.getString(albumCol) ?: "Unknown Album"

                artistNames[artistId] = artistName

                val artistAlbums = albumsByArtist.getOrPut(artistId) { mutableMapOf() }
                if (!artistAlbums.containsKey(albumId)) {
                    val artUri = ContentUris.withAppendedId(albumArtBaseUri, albumId)
                    artistAlbums[albumId] = AlbumInfo(albumId, albumTitle, artUri)
                }
            }
        }

        return albumsByArtist.map { (artistId, albumsMap) ->
            ArtistInfo(
                id = artistId,
                name = artistNames[artistId] ?: "Unknown Artist",
                albums = albumsMap.values.toList()
            )
        }.sortedBy { normalizeArtistNameForSort(it.name) }
    }

    open fun getArtistThumbnailUrl(artistName: String, outputFolderUriString: String?): String? {
        return artistMetadataCache.getRemoteThumbnailUrl(artistName, outputFolderUriString)
    }

    open fun getArtistInAppThumbnailModel(artistName: String, outputFolderUriString: String?): String? {
        return artistMetadataCache.getInAppThumbnailModel(artistName, outputFolderUriString)
    }

    open fun getArtistBio(artistName: String, outputFolderUriString: String?): String? {
        return artistMetadataCache.getBio(artistName, outputFolderUriString)
    }

    open fun getCachedArtistMetadata(artistName: String, outputFolderUriString: String?): CachedArtistMetadata? {
        return artistMetadataCache.getCachedMetadata(artistName, outputFolderUriString)
    }

    open suspend fun fetchAndCacheArtistMetadata(
        artistName: String,
        outputFolderUriString: String?,
        forceRefresh: Boolean = false
    ): CachedArtistMetadata? {
        return artistMetadataCache.ensureCached(artistName, outputFolderUriString, forceRefresh)
    }

    open suspend fun fetchAndCacheArtistMetadata(
        artistName: String,
        outputFolderUriString: String?,
        forceRefresh: Boolean,
        albumTitles: List<String>
    ): CachedArtistMetadata? {
        return if (albumTitles.isEmpty()) {
            fetchAndCacheArtistMetadata(artistName, outputFolderUriString, forceRefresh)
        } else {
            artistMetadataCache.ensureCached(artistName, outputFolderUriString, forceRefresh, albumTitles)
        }
    }

    open suspend fun prefetchArtistsMetadata(
        artistNames: List<String>,
        outputFolderUriString: String?,
        forceRefresh: Boolean = false
    ): Boolean = prefetchArtistsMetadata(
        artistNames = artistNames,
        outputFolderUriString = outputFolderUriString,
        forceRefresh = forceRefresh,
        albumTitlesByArtist = emptyMap()
    )

    open suspend fun prefetchArtistsMetadata(
        artistNames: List<String>,
        outputFolderUriString: String?,
        forceRefresh: Boolean,
        albumTitlesByArtist: Map<String, List<String>>
    ): Boolean {
        val uniqueNames = artistNames.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (uniqueNames.isEmpty()) return false

        var anyUpdated = false
        for (name in uniqueNames) {
            val albums = albumTitlesByArtist[name].orEmpty()
            val before = artistMetadataCache.getCachedMetadata(name, outputFolderUriString)
            val needsLegacyReverify = before != null &&
                before.cacheVersion < ArtistMetadataCache.CURRENT_CACHE_VERSION &&
                albums.isNotEmpty()
            val needsFetch = forceRefresh ||
                before == null ||
                needsLegacyReverify ||
                before.biography.isNullOrBlank() ||
                before.remoteImageUrl.isNullOrBlank() ||
                !before.hasValidLocalImage()
            if (needsFetch) {
                val after = if (albums.isNotEmpty()) {
                    artistMetadataCache.ensureCached(name, outputFolderUriString, forceRefresh, albums)
                } else {
                    artistMetadataCache.ensureCached(name, outputFolderUriString, forceRefresh)
                }
                if (after != null && after != before) {
                    anyUpdated = true
                }
            }
        }
        return anyUpdated
    }

    open suspend fun clearArtistMetadata(
        artistName: String,
        outputFolderUriString: String?
    ): Boolean {
        return artistMetadataCache.clearArtistCache(artistName, outputFolderUriString)
    }

    open suspend fun clearAllArtistMetadata(outputFolderUriString: String?): Int {
        return artistMetadataCache.clearAllArtistCaches(outputFolderUriString)
    }

    open fun getTracksForAlbum(albumId: Long, outputFolderUriString: String?): Pair<List<TrackInfo>, Int?> {
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.TRACK,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.DATA
        )

        val relativePath = getRelativePathFromUri(outputFolderUriString)

        val selection = if (relativePath != null) {
            "${MediaStore.Audio.Media.ALBUM_ID} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? ESCAPE '\\'"
        } else {
            "${MediaStore.Audio.Media.ALBUM_ID} = ?"
        }
        val selectionArgs = if (relativePath != null) {
            arrayOf(albumId.toString(), "${escapeSqlLike(relativePath)}/%")
        } else {
            arrayOf(albumId.toString())
        }
        val sortOrder = "${MediaStore.Audio.Media.TRACK} ASC"

        val tracks = mutableListOf<TrackInfo>()
        var expectedTrackCount: Int? = null

        context.contentResolver.query(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            projection,
            selection,
            selectionArgs,
            sortOrder
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
            val titleCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
            val trackCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TRACK)
            val durationCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
            val artistCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
            val albumCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
            val dataCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATA)

            // Cache verification status per folder to avoid reading the jsonl file multiple times for the same album
            val folderVerificationCache = mutableMapOf<String, Pair<Map<String, Boolean>, Int?>>()

            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val title = cursor.getString(titleCol) ?: "Unknown Track"
                val rawTrackNumber = cursor.getInt(trackCol)
                val durationMs = cursor.getLong(durationCol)
                val artist = cursor.getString(artistCol) ?: "Unknown Artist"
                val albumTitle = cursor.getString(albumCol) ?: "Unknown Album"
                val dataPath = cursor.getString(dataCol)

                val baseTrackNumber = if (rawTrackNumber >= 1000) rawTrackNumber % 1000 else rawTrackNumber
                val discNumber = if (rawTrackNumber >= 1000) rawTrackNumber / 1000 else 1

                var isVerified = false
                if (dataPath != null && !outputFolderUriString.isNullOrBlank()) {
                    val parts = dataPath.trimEnd('/').split('/')
                    val albumFolderName = if (parts.size >= 2) parts[parts.size - 2] else null
                    val artistFolderName = if (parts.size >= 3) parts[parts.size - 3] else null

                    if (albumFolderName != null && artistFolderName != null) {
                        val cacheKey = "$artistFolderName/$albumFolderName"
                        val cacheResult: Pair<Map<String, Boolean>, Int?> = folderVerificationCache.getOrPut(cacheKey) {
                            try {
                                val treeUri = Uri.parse(outputFolderUriString)
                                val rootDoc = DocumentFile.fromTreeUri(context, treeUri)
                                val artistDoc = rootDoc?.findFile(artistFolderName)
                                val albumDoc = artistDoc?.findFile(albumFolderName)
                                if (albumDoc != null) readVerificationMapForFolder(albumDoc) else Pair(emptyMap<String, Boolean>(), null as Int?)
                            } catch (e: Exception) {
                                Pair(emptyMap<String, Boolean>(), null as Int?)
                            }
                        }
                        val verificationMap = cacheResult.first
                        if (expectedTrackCount == null) expectedTrackCount = cacheResult.second
                        val key = "$discNumber-$baseTrackNumber"
                        isVerified = cacheResult.first[key] ?: false
                    }
                }

                tracks.add(TrackInfo(id, title, artist, albumTitle, durationMs, baseTrackNumber, dataPath, dataPath, albumId, discNumber, isVerified))
            }
        }

        return Pair(tracks, expectedTrackCount)
    }

    private fun readVerificationMapForFolder(albumDir: DocumentFile): Pair<Map<String, Boolean>, Int?> {
        val verificationMap = mutableMapOf<String, Boolean>()
        var expectedTrackCount: Int? = null
        try {
            val jsonlFile = albumDir.findFile("CDPocket.jsonl")
                ?: albumDir.findFile("BitPerfect.jsonl")
                ?: return Pair(verificationMap, null)
            context.contentResolver.openInputStream(jsonlFile.uri)?.use { inputStream ->
                BufferedReader(InputStreamReader(inputStream)).use { reader ->
                    reader.forEachLine { line ->
                        if (line.isNotBlank()) {
                            try {
                                val obj = JSONObject(line)
                                val disc = obj.optInt("disc", -1)
                                val track = obj.optInt("track", -1)
                                val totalTracks = if (obj.has("totalTracks")) obj.optInt("totalTracks", -1) else -1
                                if (totalTracks != -1 && expectedTrackCount == null) {
                                    expectedTrackCount = totalTracks
                                }
                                val accurateRip = obj.optJSONObject("accurateRip")
                                val isVerified = accurateRip?.optBoolean("isVerified", false) ?: false
                                if (disc != -1 && track != -1) {
                                    verificationMap["$disc-$track"] = isVerified
                                }
                            } catch (e: Exception) { /* ignore malformed lines */ }
                        }
                    }
                }
            }
        } catch (e: Exception) { /* ignore */ }
        return Pair(verificationMap, expectedTrackCount)
    }

    open fun getTrack(trackId: Long, outputFolderUriString: String?): TrackInfo? {
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.TRACK,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.ALBUM_ID,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.DATA
        )

        val relativePath = getRelativePathFromUri(outputFolderUriString)

        val selection = if (relativePath != null) {
            "${MediaStore.Audio.Media._ID} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? ESCAPE '\\'"
        } else {
            "${MediaStore.Audio.Media._ID} = ?"
        }
        val selectionArgs = if (relativePath != null) {
            arrayOf(trackId.toString(), "${escapeSqlLike(relativePath)}/%")
        } else {
            arrayOf(trackId.toString())
        }

        context.contentResolver.query(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            projection,
            selection,
            selectionArgs,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val titleCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val trackCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TRACK)
                val durationCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val albumIdCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM_ID)
                val artistCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val albumCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
                val dataCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATA)

                val id = cursor.getLong(idCol)
                val title = cursor.getString(titleCol) ?: "Unknown Track"
                val rawTrackNumber = cursor.getInt(trackCol)
                val durationMs = cursor.getLong(durationCol)
                val albumId = cursor.getLong(albumIdCol)
                val artist = cursor.getString(artistCol) ?: "Unknown Artist"
                val albumTitle = cursor.getString(albumCol) ?: "Unknown Album"
                val dataPath = cursor.getString(dataCol)

                val baseTrackNumber = if (rawTrackNumber >= 1000) rawTrackNumber % 1000 else rawTrackNumber
                val discNumber = if (rawTrackNumber >= 1000) rawTrackNumber / 1000 else 1

                var isVerified = false
                if (dataPath != null && !outputFolderUriString.isNullOrBlank()) {
                    val parts = dataPath.trimEnd('/').split('/')
                    val albumFolderName = if (parts.size >= 2) parts[parts.size - 2] else null
                    val artistFolderName = if (parts.size >= 3) parts[parts.size - 3] else null

                    if (albumFolderName != null && artistFolderName != null) {
                        val verificationMap = try {
                            val treeUri = Uri.parse(outputFolderUriString)
                            val rootDoc = DocumentFile.fromTreeUri(context, treeUri)
                            val artistDoc = rootDoc?.findFile(artistFolderName)
                            val albumDoc = artistDoc?.findFile(albumFolderName)
                            if (albumDoc != null) readVerificationMapForFolder(albumDoc) else Pair(emptyMap<String, Boolean>(), null as Int?)
                        } catch (e: Exception) {
                                Pair(emptyMap<String, Boolean>(), null as Int?)
                            }
                        val key = "$discNumber-$baseTrackNumber"
                        isVerified = verificationMap.first[key] ?: false
                    }
                }

                return TrackInfo(id, title, artist, albumTitle, durationMs, baseTrackNumber, dataPath, dataPath, albumId, discNumber, isVerified)
            }
        }

        return null
    }

    open fun searchTracks(
        query: String,
        outputFolderUriString: String?,
        limit: Int = 25
    ): List<TrackInfo> {
        val tokens = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.isEmpty() || limit <= 0 || outputFolderUriString.isNullOrBlank()) {
            return emptyList()
        }

        val relativePath = getRelativePathFromUri(outputFolderUriString) ?: return emptyList()
        val firstTokenLike = "%${escapeSqlLike(tokens.first())}%"

        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.TRACK,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.ALBUM_ID,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.DATA
        )

        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? ESCAPE '\\' AND (" +
            "${MediaStore.Audio.Media.TITLE} LIKE ? ESCAPE '\\' OR " +
            "${MediaStore.Audio.Media.ARTIST} LIKE ? ESCAPE '\\' OR " +
            "${MediaStore.Audio.Media.ALBUM} LIKE ? ESCAPE '\\')"
        val selectionArgs = arrayOf(
            "${escapeSqlLike(relativePath)}/%",
            firstTokenLike,
            firstTokenLike,
            firstTokenLike
        )
        val sortOrder = "${MediaStore.Audio.Media.TITLE} ASC"

        val tracks = mutableListOf<TrackInfo>()
        context.contentResolver.query(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            projection,
            selection,
            selectionArgs,
            sortOrder
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
            val titleCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
            val trackCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TRACK)
            val durationCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
            val albumIdCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM_ID)
            val artistCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
            val albumCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
            val dataCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATA)

            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val title = cursor.getString(titleCol) ?: "Unknown Track"
                val rawTrackNumber = cursor.getInt(trackCol)
                val durationMs = cursor.getLong(durationCol)
                val albumId = cursor.getLong(albumIdCol)
                val artist = cursor.getString(artistCol) ?: "Unknown Artist"
                val albumTitle = cursor.getString(albumCol) ?: "Unknown Album"
                val dataPath = cursor.getString(dataCol)

                val searchable = "${title.lowercase()} ${artist.lowercase()} ${albumTitle.lowercase()}"
                if (tokens.all { searchable.contains(it) }) {
                    val baseTrackNumber = if (rawTrackNumber >= 1000) rawTrackNumber % 1000 else rawTrackNumber
                    val discNumber = if (rawTrackNumber >= 1000) rawTrackNumber / 1000 else 1
                    tracks.add(
                        TrackInfo(
                            id = id,
                            title = title,
                            artist = artist,
                            albumTitle = albumTitle,
                            durationMs = durationMs,
                            trackNumber = baseTrackNumber,
                            filePath = dataPath,
                            dataPath = dataPath,
                            albumId = albumId,
                            discNumber = discNumber,
                            isAccurateRipVerified = false
                        )
                    )
                    if (tracks.size >= limit) break
                }
            }
        }
        return tracks
    }

    suspend fun mergeArtistData(
        outputFolderUriString: String?,
        artistName: String,
        updates: JSONObject
    ) {
        if (outputFolderUriString.isNullOrBlank()) return
        artistsJsonMutex.withLock {
            try {
                val parentDir = DocumentFile.fromTreeUri(context, Uri.parse(outputFolderUriString))
                if (parentDir == null || !parentDir.exists() || !parentDir.isDirectory) return@withLock

                val artistsFile = parentDir.findFile("artists.json") ?: parentDir.createFile("application/json", "artists.json")
                if (artistsFile == null) return@withLock

                val fileContent = context.contentResolver.openInputStream(artistsFile.uri)?.use {
                    InputStreamReader(it).readText()
                } ?: ""

                val root = if (fileContent.isNotBlank()) JSONObject(fileContent) else JSONObject()
                val artistEntry = root.optJSONObject(artistName) ?: JSONObject()

                updates.keys().forEach { key ->
                    val updateValue = updates.opt(key)
                    if (updateValue is JSONArray) {
                        val existingArray = artistEntry.optJSONArray(key) ?: JSONArray()
                        val set = mutableSetOf<String>()

                        for (i in 0 until existingArray.length()) {
                            existingArray.optString(i)?.lowercase()?.trim()?.takeIf { it.isNotBlank() }?.let { set.add(it) }
                        }
                        for (i in 0 until updateValue.length()) {
                            updateValue.optString(i)?.lowercase()?.trim()?.takeIf { it.isNotBlank() }?.let { set.add(it) }
                        }

                        val mergedArray = JSONArray()
                        set.forEach { mergedArray.put(it) }
                        artistEntry.put(key, mergedArray)
                    } else {
                        artistEntry.put(key, updateValue)
                    }
                }

                root.put(artistName, artistEntry)

                context.contentResolver.openOutputStream(artistsFile.uri, "wt")?.use { out ->
                    out.write(root.toString(2).toByteArray(Charsets.UTF_8))
                }
                cachedArtistsData = null
                artistsFileLastModified = 0L
                MediaScannerHelper.scanSafUri(context, artistsFile.uri)
            } catch (e: Exception) {
                AppLogger.e("LibraryRepository", "Failed to merge artist data", e)
            }
        }
    }

    suspend fun rebuildArtistIndex(outputFolderUriString: String?) {
        if (outputFolderUriString.isNullOrBlank()) return
        try {
            artistsJsonMutex.withLock {
                cachedArtistsData = null
                artistsFileLastModified = 0L
            }
            val parentDir = DocumentFile.fromTreeUri(context, Uri.parse(outputFolderUriString))
            if (parentDir != null) {
                parentDir.findFile("artists.json")?.delete()
            }

            val relativePath = getRelativePathFromUri(outputFolderUriString) ?: return

            val projection = arrayOf(
                MediaStore.Audio.Media.ARTIST,
                MediaStore.Audio.Media.DATA
            )
            val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
            val selectionArgs = arrayOf("$relativePath/%")

            val artistStyles = mutableMapOf<String, MutableSet<String>>()

            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                null
            )?.use { cursor ->
                val artistCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val dataCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATA)

                while (cursor.moveToNext()) {
                    val artistName = cursor.getString(artistCol) ?: continue
                    val dataPath = cursor.getString(dataCol) ?: continue

                    val tags = readFlacTags(dataPath)
                    val styleTags = artistStyles.getOrPut(artistName) { mutableSetOf() }

                    tags.forEach { (key, value) ->
                        if (key == "STYLE" || key == "GENRE") {
                            styleTags.add(value)
                        }
                    }
                }
            }

            artistStyles.forEach { (artistName, styleTags) ->
                if (styleTags.isNotEmpty()) {
                    val updatesObj = JSONObject().apply {
                        val arr = JSONArray()
                        styleTags.distinct().forEach { arr.put(it.lowercase().trim()) }
                        put("styles", arr)
                    }
                    mergeArtistData(outputFolderUriString, artistName, updatesObj)
                }
            }
        } catch (e: Exception) {
            AppLogger.e("LibraryRepository", "Failed to rebuild artist index", e)
        }
    }

    suspend fun getSimilarArtists(
        artistName: String,
        outputFolderUriString: String?,
        limit: Int = 6
    ): List<ArtistInfo> {
        if (outputFolderUriString.isNullOrBlank()) return emptyList()

        return try {
            val parentDir = DocumentFile.fromTreeUri(context, Uri.parse(outputFolderUriString))
            val artistsFile = parentDir?.findFile("artists.json") ?: return emptyList()

            val lastModified = artistsFile.lastModified()
            if (cachedArtistsData == null || lastModified != artistsFileLastModified) {
                val fileContent = context.contentResolver.openInputStream(artistsFile.uri)?.use {
                    InputStreamReader(it).readText()
                } ?: ""

                if (fileContent.isBlank()) return emptyList()
                val root = JSONObject(fileContent)

                val newCache = mutableMapOf<String, Pair<Set<String>, String>>()
                val iterator = root.keys()
                while (iterator.hasNext()) {
                    val keyObj = iterator.next()
                    val keyStr = keyObj as? String ?: keyObj?.toString()
                    if (keyStr != null) {
                        val obj = root.optJSONObject(keyStr)
                        if (obj != null) {
                            val arr = obj.optJSONArray("styles")
                            val styles = mutableSetOf<String>()
                            if (arr != null) {
                                for (i in 0 until arr.length()) {
                                    val str = arr.optString(i)
                                    if (str != null && str.isNotBlank()) {
                                        styles.add(str.lowercase().trim())
                                    }
                                }
                            }
                            val mood = obj.optString("mood", "")
                            newCache[keyStr] = Pair(styles, mood)
                        }
                    }
                }
                cachedArtistsData = newCache
                artistsFileLastModified = lastModified
            }

            val cache = cachedArtistsData ?: return emptyList()

            val targetData = cache[artistName] ?: return emptyList()
            val targetStyles = targetData.first
            if (targetStyles.isEmpty()) return emptyList()

            val targetMood = targetData.second

            val libraryArtists = getLibrary(outputFolderUriString)
            val candidates = mutableListOf<Pair<ArtistInfo, Pair<Double, Boolean>>>()

            for (artist in libraryArtists) {
                if (artist.name.equals(artistName, ignoreCase = true)) continue

                val candidateData = cache[artist.name] ?: continue
                val candidateStyles = candidateData.first

                if (candidateStyles.isEmpty()) continue

                val intersectionSize = targetStyles.intersect(candidateStyles).size
                val unionSize = targetStyles.union(candidateStyles).size
                val score = intersectionSize.toDouble() / unionSize

                if (score > 0.0) {
                    val candidateMood = candidateData.second
                    val moodMatch = candidateMood.isNotBlank() && candidateMood.equals(targetMood, ignoreCase = true)
                    candidates.add(Pair(artist, Pair(score, moodMatch)))
                }
            }

            candidates.sortWith(Comparator { a, b ->
                val scoreCompare = b.second.first.compareTo(a.second.first)
                if (scoreCompare != 0) return@Comparator scoreCompare

                val aMoodMatch = a.second.second
                val bMoodMatch = b.second.second
                if (aMoodMatch && !bMoodMatch) return@Comparator -1
                if (!aMoodMatch && bMoodMatch) return@Comparator 1

                a.first.name.compareTo(b.first.name, ignoreCase = true)
            })

            candidates.take(limit).map { it.first }
        } catch (e: Exception) {
            AppLogger.e("LibraryRepository", "Failed to get similar artists", e)
            emptyList()
        }
    }
}
