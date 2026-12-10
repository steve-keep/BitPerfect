package com.bitperfect.app.library

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.bitperfect.core.services.ArtistMetadataResult
import com.bitperfect.core.services.AudioDbRepository
import com.bitperfect.core.utils.AppLogger
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

data class CachedArtistMetadata(
    val artistName: String,
    val biography: String? = null,
    val remoteImageUrl: String? = null,
    val localImagePath: String? = null,
    val genre: String? = null,
    val style: String? = null,
    val mood: String? = null,
    val country: String? = null,
    val formedYear: String? = null,
    val label: String? = null,
    val musicBrainzArtistId: String? = null,
    val fetchedAtMs: Long = 0L
) {
    fun hasValidLocalImage(): Boolean {
        val path = localImagePath ?: return false
        val file = File(path)
        return file.exists() && file.length() > 0L
    }

    fun bestInAppImageModel(): String? {
        if (hasValidLocalImage()) {
            return Uri.fromFile(File(localImagePath!!)).toString()
        }
        return remoteImageUrl?.takeIf { it.isNotBlank() }
    }

    fun bestRemoteImageUrl(): String? {
        return remoteImageUrl?.takeIf { it.isNotBlank() }
    }
}

open class ArtistMetadataCache(
    private val context: Context,
    private val audioDbRepository: AudioDbRepository = AudioDbRepository(),
    private val cacheRootDir: File = File(context.filesDir, "artist_cache"),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val treeDirectoryResolver: (String) -> DocumentFile? = { uriStr ->
        try {
            DocumentFile.fromTreeUri(context, Uri.parse(uriStr))
        } catch (_: Exception) {
            null
        }
    }
) {
    private val memoryCache = ConcurrentHashMap<String, CachedArtistMetadata>()
    private val artistMutexes = ConcurrentHashMap<String, Mutex>()
    private val networkSemaphore = Semaphore(3)

    open fun getCachedMetadata(
        artistName: String,
        outputFolderUriString: String?
    ): CachedArtistMetadata? {
        val key = normalizeKey(artistName) ?: return null
        memoryCache[key]?.let { return it }

        val fromDisk = readFromDiskCache(artistName, key)
        if (fromDisk != null) {
            memoryCache[key] = fromDisk
            return fromDisk
        }

        val fromSaf = readFromSafArtistJson(artistName, outputFolderUriString)
        if (fromSaf != null) {
            memoryCache[key] = fromSaf
            writeToDiskCache(key, fromSaf)
            return fromSaf
        }

        return null
    }

    open fun getInAppThumbnailModel(
        artistName: String,
        outputFolderUriString: String?
    ): String? {
        return getCachedMetadata(artistName, outputFolderUriString)?.bestInAppImageModel()
    }

    open fun getRemoteThumbnailUrl(
        artistName: String,
        outputFolderUriString: String?
    ): String? {
        val cached = getCachedMetadata(artistName, outputFolderUriString) ?: return null
        return cached.bestRemoteImageUrl() ?: cached.bestInAppImageModel()
    }

    open fun getBio(
        artistName: String,
        outputFolderUriString: String?
    ): String? {
        return getCachedMetadata(artistName, outputFolderUriString)
            ?.biography
            ?.takeIf { it.isNotBlank() }
    }

    open suspend fun ensureCached(
        artistName: String,
        outputFolderUriString: String?,
        forceRefresh: Boolean = false
    ): CachedArtistMetadata? {
        val key = normalizeKey(artistName) ?: return null
        val mutex = artistMutexes.getOrPut(key) { Mutex() }

        return mutex.withLock {
            val existing = getCachedMetadata(artistName, outputFolderUriString)
            val now = clockMs()

            val needsRemoteFetch = when {
                forceRefresh -> true
                existing == null -> true
                existing.biography.isNullOrBlank() || existing.remoteImageUrl.isNullOrBlank() ->
                    (now - existing.fetchedAtMs) >= MISSING_FIELD_RETRY_COOLDOWN_MS || existing.fetchedAtMs == 0L
                else -> (now - existing.fetchedAtMs) >= FULL_REFRESH_TTL_MS
            }

            var current = existing
            var fetchedRemote: ArtistMetadataResult? = null

            if (needsRemoteFetch) {
                fetchedRemote = networkSemaphore.withPermit {
                    audioDbRepository.fetchArtistMetadata(artistName)
                }

                current = mergeMetadata(
                    artistName = artistName.trim(),
                    existing = existing,
                    fetched = fetchedRemote,
                    fetchedAtMs = now
                )
            }

            val imageUrl = current?.remoteImageUrl
            if (!imageUrl.isNullOrBlank() && (forceRefresh || !current!!.hasValidLocalImage())) {
                val downloaded = networkSemaphore.withPermit {
                    audioDbRepository.downloadImageBytes(imageUrl)
                }
                if (downloaded != null) {
                    val savedPath = saveImageFile(key, downloaded.first, downloaded.second)
                    if (savedPath != null) {
                        current = current!!.copy(localImagePath = savedPath)
                    }
                }
            }

            if (current != null) {
                memoryCache[key] = current
                writeToDiskCache(key, current)

                if (fetchedRemote != null && !outputFolderUriString.isNullOrBlank()) {
                    syncToSafIfArtistDirExists(artistName, outputFolderUriString, current, fetchedRemote)
                }
            }

            current?.takeIf {
                !it.biography.isNullOrBlank() ||
                    !it.remoteImageUrl.isNullOrBlank() ||
                    it.hasValidLocalImage()
            }
        }
    }

    private fun mergeMetadata(
        artistName: String,
        existing: CachedArtistMetadata?,
        fetched: ArtistMetadataResult?,
        fetchedAtMs: Long
    ): CachedArtistMetadata {
        return CachedArtistMetadata(
            artistName = fetched?.artistName?.takeIf { it.isNotBlank() } ?: existing?.artistName ?: artistName,
            biography = fetched?.biography?.takeIf { it.isNotBlank() } ?: existing?.biography,
            remoteImageUrl = fetched?.imageUrl?.takeIf { it.isNotBlank() } ?: existing?.remoteImageUrl,
            localImagePath = existing?.localImagePath?.takeIf { File(it).exists() },
            genre = fetched?.genre?.takeIf { it.isNotBlank() } ?: existing?.genre,
            style = fetched?.style?.takeIf { it.isNotBlank() } ?: existing?.style,
            mood = fetched?.mood?.takeIf { it.isNotBlank() } ?: existing?.mood,
            country = fetched?.country?.takeIf { it.isNotBlank() } ?: existing?.country,
            formedYear = fetched?.formedYear?.takeIf { it.isNotBlank() } ?: existing?.formedYear,
            label = fetched?.label?.takeIf { it.isNotBlank() } ?: existing?.label,
            musicBrainzArtistId = fetched?.musicBrainzArtistId?.takeIf { it.isNotBlank() } ?: existing?.musicBrainzArtistId,
            fetchedAtMs = fetchedAtMs
        )
    }

    private fun readFromDiskCache(artistName: String, key: String): CachedArtistMetadata? {
        val metaFile = File(artistDirForKey(key), METADATA_FILE_NAME)
        if (!metaFile.exists() || metaFile.length() == 0L) return null
        return try {
            val json = JSONObject(metaFile.readText(Charsets.UTF_8))
            CachedArtistMetadata(
                artistName = AudioDbRepository.cleanJsonString(json, "artistName") ?: artistName,
                biography = AudioDbRepository.cleanJsonString(json, "biography"),
                remoteImageUrl = AudioDbRepository.normalizeImageUrl(AudioDbRepository.cleanJsonString(json, "remoteImageUrl")),
                localImagePath = AudioDbRepository.cleanJsonString(json, "localImagePath"),
                genre = AudioDbRepository.cleanJsonString(json, "genre"),
                style = AudioDbRepository.cleanJsonString(json, "style"),
                mood = AudioDbRepository.cleanJsonString(json, "mood"),
                country = AudioDbRepository.cleanJsonString(json, "country"),
                formedYear = AudioDbRepository.cleanJsonString(json, "formedYear"),
                label = AudioDbRepository.cleanJsonString(json, "label"),
                musicBrainzArtistId = AudioDbRepository.cleanJsonString(json, "musicBrainzArtistId"),
                fetchedAtMs = json.optLong("fetchedAtMs", 0L)
            )
        } catch (e: Exception) {
            AppLogger.w(TAG, "Failed reading cached artist metadata for $artistName: ${e.message}")
            null
        }
    }

    private fun writeToDiskCache(key: String, metadata: CachedArtistMetadata) {
        try {
            val dir = artistDirForKey(key)
            if (!dir.exists()) dir.mkdirs()
            val json = JSONObject().apply {
                put("artistName", metadata.artistName)
                metadata.biography?.let { put("biography", it) }
                metadata.remoteImageUrl?.let { put("remoteImageUrl", it) }
                metadata.localImagePath?.let { put("localImagePath", it) }
                metadata.genre?.let { put("genre", it) }
                metadata.style?.let { put("style", it) }
                metadata.mood?.let { put("mood", it) }
                metadata.country?.let { put("country", it) }
                metadata.formedYear?.let { put("formedYear", it) }
                metadata.label?.let { put("label", it) }
                metadata.musicBrainzArtistId?.let { put("musicBrainzArtistId", it) }
                put("fetchedAtMs", metadata.fetchedAtMs)
            }
            val targetFile = File(dir, METADATA_FILE_NAME)
            val tempFile = File(dir, "$METADATA_FILE_NAME.tmp")
            tempFile.writeText(json.toString(), Charsets.UTF_8)
            if (!tempFile.renameTo(targetFile)) {
                targetFile.writeText(json.toString(), Charsets.UTF_8)
                tempFile.delete()
            }
        } catch (e: Exception) {
            AppLogger.w(TAG, "Failed writing disk artist cache: ${e.message}")
        }
    }

    private fun saveImageFile(key: String, bytes: ByteArray, ext: String): String? {
        if (bytes.isEmpty()) return null
        return try {
            val dir = artistDirForKey(key)
            if (!dir.exists()) dir.mkdirs()
            val targetFile = File(dir, "artist_image.$ext")
            val tempFile = File(dir, "artist_image.$ext.tmp")
            tempFile.writeBytes(bytes)
            if (!tempFile.renameTo(targetFile)) {
                targetFile.writeBytes(bytes)
                tempFile.delete()
            }
            targetFile.absolutePath
        } catch (e: Exception) {
            AppLogger.w(TAG, "Failed saving cached artist image: ${e.message}")
            null
        }
    }

    private fun readFromSafArtistJson(artistName: String, outputFolderUriString: String?): CachedArtistMetadata? {
        if (outputFolderUriString.isNullOrBlank()) return null
        val parentDir = treeDirectoryResolver(outputFolderUriString) ?: return null
        val artistDir = findArtistDirInSaf(parentDir, artistName) ?: return null
        val artistJsonFile = artistDir.findFile("artist.json") ?: return null

        return try {
            context.contentResolver.openInputStream(artistJsonFile.uri)?.use { inputStream ->
                val jsonString = BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8)).use { it.readText() }
                val root = JSONObject(jsonString)
                val artistsArray = root.optJSONArray("artists") ?: return@use null
                if (artistsArray.length() == 0) return@use null
                val firstArtist = artistsArray.getJSONObject(0)
                val bio = AudioDbRepository.extractAudioDbBio(firstArtist)
                val thumb = AudioDbRepository.extractAudioDbImageUrl(firstArtist)
                val lastModified = runCatching { artistJsonFile.lastModified() }.getOrDefault(0L)
                CachedArtistMetadata(
                    artistName = AudioDbRepository.cleanJsonString(firstArtist, "strArtist") ?: artistName,
                    biography = bio,
                    remoteImageUrl = thumb,
                    genre = AudioDbRepository.cleanJsonString(firstArtist, "strGenre"),
                    style = AudioDbRepository.cleanJsonString(firstArtist, "strStyle"),
                    mood = AudioDbRepository.cleanJsonString(firstArtist, "strMood"),
                    country = AudioDbRepository.cleanJsonString(firstArtist, "strCountry"),
                    formedYear = AudioDbRepository.cleanJsonString(firstArtist, "intFormedYear")
                        ?: AudioDbRepository.cleanJsonString(firstArtist, "intBornYear"),
                    label = AudioDbRepository.cleanJsonString(firstArtist, "strLabel"),
                    musicBrainzArtistId = AudioDbRepository.cleanJsonString(firstArtist, "strMusicBrainzID"),
                    fetchedAtMs = if (lastModified > 0L) lastModified else 0L
                )
            }
        } catch (e: Exception) {
            AppLogger.w(TAG, "Failed reading SAF artist.json for $artistName: ${e.message}")
            null
        }
    }

    private fun syncToSafIfArtistDirExists(
        artistName: String,
        outputFolderUriString: String,
        cached: CachedArtistMetadata,
        fetchedRemote: ArtistMetadataResult
    ) {
        try {
            val parentDir = treeDirectoryResolver(outputFolderUriString) ?: return
            val artistDir = findArtistDirInSaf(parentDir, artistName) ?: return
            val existingFile = artistDir.findFile("artist.json")
            val shouldWrite = if (existingFile == null) {
                true
            } else {
                val existingSaf = readFromSafArtistJson(artistName, outputFolderUriString)
                (existingSaf?.biography.isNullOrBlank() && !cached.biography.isNullOrBlank()) ||
                    (existingSaf?.remoteImageUrl.isNullOrBlank() && !cached.remoteImageUrl.isNullOrBlank())
            }
            if (!shouldWrite) return

            val mergedPayload = fetchedRemote.copy(
                biography = cached.biography ?: fetchedRemote.biography,
                imageUrl = cached.remoteImageUrl ?: fetchedRemote.imageUrl
            ).toAudioDbJsonString()

            val targetFile = existingFile ?: artistDir.createFile("application/json", "artist.json") ?: return
            context.contentResolver.openOutputStream(targetFile.uri, "wt")?.use { out ->
                out.write(mergedPayload.toByteArray(Charsets.UTF_8))
            }
        } catch (e: Exception) {
            AppLogger.w(TAG, "Failed syncing artist.json to SAF for $artistName: ${e.message}")
        }
    }

    private fun findArtistDirInSaf(parentDir: DocumentFile, artistName: String): DocumentFile? {
        val safeArtist = artistName.replace("/", "_").trim()
        if (safeArtist.isEmpty()) return null
        parentDir.findFile(safeArtist)?.let { return it }

        val targetNormalized = AudioDbRepository.normalizeForComparison(safeArtist)
        return runCatching {
            parentDir.listFiles().firstOrNull { child ->
                child.isDirectory && child.name?.let {
                    AudioDbRepository.normalizeForComparison(it) == targetNormalized
                } == true
            }
        }.getOrNull()
    }

    private fun artistDirForKey(key: String): File {
        return File(cacheRootDir, key)
    }

    internal fun clearMemoryCache() {
        memoryCache.clear()
    }

    companion object {
        private const val TAG = "ArtistMetadataCache"
        private const val METADATA_FILE_NAME = "metadata.json"
        private const val MISSING_FIELD_RETRY_COOLDOWN_MS = 12L * 60L * 60L * 1000L // 12 hours
        private const val FULL_REFRESH_TTL_MS = 30L * 24L * 60L * 60L * 1000L // 30 days

        internal fun normalizeKey(artistName: String): String? {
            val normalized = AudioDbRepository.normalizeForComparison(artistName)
            if (normalized.isEmpty()) return null
            val prefix = normalized
                .replace(Regex("[^a-z0-9]+"), "_")
                .trim('_')
                .take(32)
                .ifEmpty { "artist" }
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(normalized.toByteArray(Charsets.UTF_8))
                .take(6)
                .joinToString("") { "%02x".format(it) }
            return "${prefix}_$digest"
        }
    }
}
