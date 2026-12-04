package com.bitperfect.app.player

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.media3.common.MediaItem
import com.bitperfect.app.library.LibraryRepository
import com.bitperfect.app.output.SpeakerTypeProvider
import com.bitperfect.core.utils.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Persists played tracks to `recently-played.jsonl` inside the user's configured music folder.
 *
 * Hosted by [PlaybackService] so playback initiated from Android Auto, lock screen controls,
 * Bluetooth headset buttons, or the phone UI all update the recently-played history uniformly.
 */
open class RecentlyPlayedRecorder(
    private val context: Context,
    private val libraryRepository: LibraryRepository,
    private val speakerTypeProviderProvider: () -> SpeakerTypeProvider? = { null },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val appendJsonLine: ((outputFolderUri: String, jsonLine: String) -> Boolean)? = null
) {
    private val writeMutex = Mutex()

    open suspend fun record(mediaItem: MediaItem, outputFolderUri: String?): Boolean {
        val trackId = mediaItem.mediaId.toLongOrNull() ?: return false
        val uriStr = outputFolderUri?.takeIf { it.isNotBlank() } ?: return false

        return withContext(Dispatchers.IO) {
            val track = libraryRepository.getTrack(trackId, uriStr) ?: return@withContext false
            val albumId = track.albumId
            if (albumId == -1L) return@withContext false

            try {
                val tags = libraryRepository.getTrackFlacTags(trackId)
                val speakerTypeProvider = speakerTypeProviderProvider()

                val json = JSONObject().apply {
                    put("timestamp", clockMs())
                    speakerTypeProvider?.let { provider ->
                        put("speakerType", provider.getCurrentType().id)
                    }
                    put("albumId", albumId)
                    put("albumTitle", track.albumTitle)
                    put("artist", track.artist)
                    put("trackId", track.id)
                    put("trackTitle", track.title)
                    put("trackNumber", track.trackNumber)

                    tags["BPM"]?.toFloatOrNull()?.let { put("bpm", it) }
                    tags["INITIALKEY"]?.let { put("initialKey", it) }
                    tags["ENERGY"]?.toFloatOrNull()?.let { put("energy", it) }
                    tags["REPLAYGAIN_TRACK_GAIN"]?.removeSuffix(" dB")?.toFloatOrNull()?.let { put("replayGainDb", it) }
                    tags["REPLAYGAIN_TRACK_PEAK"]?.toFloatOrNull()?.let { put("replayGainPeak", it) }

                    put("accurateRipVerified", track.isAccurateRipVerified)
                    tags["GENRE"]?.let { put("genre", it) }
                    tags["DATE"]?.let { put("year", it) }
                    tags["ALBUMARTIST"]?.let { put("albumArtist", it) }
                    put("discNumber", track.discNumber)
                    put("durationMs", track.durationMs)
                    tags["MUSICBRAINZ_ALBUMID"]?.let { put("mbAlbumId", it) }
                    tags["MUSICBRAINZ_TRACKID"]?.let { put("mbTrackId", it) }

                    val styleTags = mutableListOf<String>()
                    for ((key, value) in tags) {
                        if (key == "STYLE" || key == "GENRE") {
                            styleTags.add(value)
                        }
                    }
                    if (styleTags.isNotEmpty()) {
                        val jsonArray = JSONArray()
                        styleTags.distinct().forEach { jsonArray.put(it) }
                        put("tags", jsonArray)
                    }
                }

                val line = json.toString() + "\n"
                writeMutex.withLock {
                    if (appendJsonLine != null) {
                        return@withLock appendJsonLine.invoke(uriStr, line)
                    }

                    val parentDir = DocumentFile.fromTreeUri(context, Uri.parse(uriStr))
                    if (parentDir == null || !parentDir.exists() || !parentDir.isDirectory) {
                        return@withLock false
                    }
                    val recentFile = parentDir.findFile("recently-played.jsonl")
                        ?: parentDir.createFile("application/x-ndjson", "recently-played.jsonl")
                        ?: return@withLock false

                    val stream = context.contentResolver.openOutputStream(recentFile.uri, "wa")
                        ?: return@withLock false
                    stream.use { out ->
                        out.write(line.toByteArray(Charsets.UTF_8))
                    }
                    true
                }
            } catch (e: Exception) {
                AppLogger.w("RecentlyPlayedRecorder", "Failed to record recently played: ${e.message}")
                false
            }
        }
    }
}
