package com.bitperfect.app.player

import android.content.ContentUris
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.session.MediaConstants
import com.bitperfect.app.library.AlbumInfo
import com.bitperfect.app.library.ArtistInfo
import com.bitperfect.app.library.LibraryRepository
import com.bitperfect.core.output.TrackInfo

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
object AndroidAutoSearchHelper {

    private val whitespaceRegex = Regex("\\s+")
    private val albumArtBaseUri: Uri = Uri.parse("content://media/external/audio/albumart")

    internal fun tokenize(query: String): List<String> {
        return query.trim()
            .lowercase()
            .split(whitespaceRegex)
            .filter { it.isNotEmpty() }
    }

    internal fun searchMediaItems(
        query: String,
        artists: List<ArtistInfo>,
        tracks: List<TrackInfo>,
        artistThumbnailProvider: (String) -> String? = { null },
        artistsGroupTitle: String = "Artists",
        albumsGroupTitle: String = "Albums",
        songsGroupTitle: String = "Songs"
    ): List<MediaItem> {
        val normalizedQuery = query.trim().lowercase()
        val tokens = tokenize(query)
        if (tokens.isEmpty()) return emptyList()

        // 1. Match Artists
        val matchedArtists = artists.mapNotNull { artist ->
            val artistLower = artist.name.lowercase()
            if (tokens.all { artistLower.contains(it) }) {
                val rank = when {
                    artistLower == normalizedQuery -> 0
                    artistLower.startsWith(normalizedQuery) -> 1
                    artistLower.contains(normalizedQuery) -> 2
                    else -> 3
                }
                rank to artist
            } else {
                null
            }
        }.sortedWith(compareBy<Pair<Int, ArtistInfo>> { it.first }.thenBy { it.second.name.lowercase() })

        val artistItems = matchedArtists.map { (_, artist) ->
            val thumbnailUrl = artistThumbnailProvider(artist.name)
            val artworkUri = thumbnailUrl?.let { Uri.parse(it) } ?: artist.albums.firstOrNull()?.artUri
            buildArtistMediaItem(artist = artist, artworkUri = artworkUri, groupTitle = artistsGroupTitle)
        }

        // 2. Match Albums (by album title, artist name, or combined "artist album" tokens)
        val matchedAlbums = mutableListOf<Pair<Int, Pair<ArtistInfo, AlbumInfo>>>()
        val seenAlbumIds = mutableSetOf<Long>()
        for (artist in artists) {
            val artistLower = artist.name.lowercase()
            val artistMatchesTokens = tokens.all { artistLower.contains(it) }
            for (album in artist.albums) {
                val albumLower = album.title.lowercase()
                val combinedLower = "$artistLower $albumLower"
                val rank = when {
                    albumLower == normalizedQuery -> 0
                    albumLower.startsWith(normalizedQuery) -> 1
                    albumLower.contains(normalizedQuery) -> 2
                    tokens.all { albumLower.contains(it) } -> 3
                    artistMatchesTokens -> when {
                        artistLower == normalizedQuery -> 4
                        artistLower.startsWith(normalizedQuery) -> 5
                        else -> 6
                    }
                    tokens.all { combinedLower.contains(it) } -> 7
                    else -> null
                }
                if (rank != null && seenAlbumIds.add(album.id)) {
                    matchedAlbums.add(rank to (artist to album))
                }
            }
        }
        val sortedAlbums = matchedAlbums.sortedWith(
            compareBy<Pair<Int, Pair<ArtistInfo, AlbumInfo>>> { it.first }
                .thenBy { it.second.first.name.lowercase() }
                .thenBy { it.second.second.title.lowercase() }
        )
        val albumItems = sortedAlbums.map { (_, pair) ->
            buildAlbumMediaItem(
                artistName = pair.first.name,
                album = pair.second,
                groupTitle = albumsGroupTitle
            )
        }

        // 3. Match Tracks
        val matchedTracks = tracks.mapNotNull { track ->
            val titleLower = track.title.lowercase()
            val artistLower = track.artist.lowercase()
            val albumLower = track.albumTitle.lowercase()
            val combinedLower = "$titleLower $artistLower $albumLower"
            if (tokens.all { combinedLower.contains(it) }) {
                val rank = when {
                    titleLower == normalizedQuery -> 0
                    titleLower.startsWith(normalizedQuery) -> 1
                    titleLower.contains(normalizedQuery) -> 2
                    tokens.all { titleLower.contains(it) } -> 3
                    else -> 4
                }
                rank to track
            } else {
                null
            }
        }.sortedWith(
            compareBy<Pair<Int, TrackInfo>> { it.first }
                .thenBy { it.second.title.lowercase() }
                .thenBy { it.second.trackNumber }
        )

        val trackItems = matchedTracks.distinctBy { it.second.id }.map { (_, track) ->
            buildPlayableTrackMediaItem(track = track, groupTitle = songsGroupTitle)
        }

        return artistItems + albumItems + trackItems
    }

    internal fun resolveVoiceSearchTracks(
        searchQuery: String?,
        extras: Bundle?,
        artists: List<ArtistInfo>,
        libraryRepository: LibraryRepository,
        outputFolderUri: String?
    ): List<TrackInfo> {
        val rawQuery = searchQuery?.trim().orEmpty()
        val focus = extras?.getString(MediaStore.EXTRA_MEDIA_FOCUS)
        val extraArtist = extras?.getString(MediaStore.EXTRA_MEDIA_ARTIST)?.trim().orEmpty()
        val extraAlbum = extras?.getString(MediaStore.EXTRA_MEDIA_ALBUM)?.trim().orEmpty()
        val extraTitle = extras?.getString(MediaStore.EXTRA_MEDIA_TITLE)?.trim().orEmpty()

        if (rawQuery.isEmpty() && extraArtist.isEmpty() && extraAlbum.isEmpty() && extraTitle.isEmpty()) {
            val recentAlbum = libraryRepository.getRecentlyPlayedAlbums(outputFolderUri, 1).firstOrNull()?.second
                ?: libraryRepository.getLatestRippedAlbums(outputFolderUri, 1).firstOrNull()?.second
                ?: artists.firstOrNull()?.albums?.firstOrNull()
            return if (recentAlbum != null) {
                libraryRepository.getTracksForAlbum(recentAlbum.id, outputFolderUri).first
            } else {
                emptyList()
            }
        }

        fun findBestAlbum(albumQuery: String, artistHint: String = ""): AlbumInfo? {
            val albumTokens = tokenize(albumQuery)
            if (albumTokens.isEmpty()) return null
            val albumLowerQuery = albumQuery.trim().lowercase()
            val artistLowerHint = artistHint.trim().lowercase()
            val candidates = mutableListOf<Pair<Int, AlbumInfo>>()
            for (artist in artists) {
                val artistMatchesHint = artistLowerHint.isEmpty() || artist.name.lowercase().contains(artistLowerHint)
                for (album in artist.albums) {
                    val albumLower = album.title.lowercase()
                    val combinedLower = "${artist.name.lowercase()} $albumLower"
                    val baseRank = when {
                        albumLower == albumLowerQuery -> 0
                        albumLower.startsWith(albumLowerQuery) -> 1
                        albumLower.contains(albumLowerQuery) -> 2
                        albumTokens.all { albumLower.contains(it) } -> 3
                        albumTokens.all { combinedLower.contains(it) } -> 4
                        else -> null
                    }
                    if (baseRank != null) {
                        val effectiveRank = if (artistMatchesHint) baseRank else baseRank + 10
                        candidates.add(effectiveRank to album)
                    }
                }
            }
            return candidates.minByOrNull { it.first }?.second
        }

        fun findBestArtist(artistQuery: String): ArtistInfo? {
            val artistTokens = tokenize(artistQuery)
            if (artistTokens.isEmpty()) return null
            val artistLowerQuery = artistQuery.trim().lowercase()
            val candidates = artists.mapNotNull { artist ->
                val lower = artist.name.lowercase()
                val rank = when {
                    lower == artistLowerQuery -> 0
                    lower.startsWith(artistLowerQuery) -> 1
                    lower.contains(artistLowerQuery) -> 2
                    artistTokens.all { lower.contains(it) } -> 3
                    else -> null
                }
                rank?.let { it to artist }
            }
            return candidates.minByOrNull { it.first }?.second
        }

        fun tracksForArtist(artist: ArtistInfo): List<TrackInfo> {
            return artist.albums.flatMap { album ->
                libraryRepository.getTracksForAlbum(album.id, outputFolderUri).first
            }
        }

        if (focus == MediaStore.Audio.Albums.ENTRY_CONTENT_TYPE || extraAlbum.isNotEmpty()) {
            val matchedAlbum = findBestAlbum(extraAlbum.ifEmpty { rawQuery }, extraArtist)
            if (matchedAlbum != null) {
                return libraryRepository.getTracksForAlbum(matchedAlbum.id, outputFolderUri).first
            }
        }

        if (focus == MediaStore.Audio.Artists.ENTRY_CONTENT_TYPE ||
            (extraArtist.isNotEmpty() && extraAlbum.isEmpty() && extraTitle.isEmpty())
        ) {
            val matchedArtist = findBestArtist(extraArtist.ifEmpty { rawQuery })
            if (matchedArtist != null) {
                return tracksForArtist(matchedArtist)
            }
        }

        val effectiveQuery = extraTitle.ifEmpty { rawQuery }

        // Try exact/direct album match or exact/direct artist match for unstructured queries
        val albumByQuery = findBestAlbum(effectiveQuery, extraArtist)
        val artistByQuery = findBestArtist(effectiveQuery)

        if (albumByQuery != null && artistByQuery == null) {
            return libraryRepository.getTracksForAlbum(albumByQuery.id, outputFolderUri).first
        }
        if (artistByQuery != null && albumByQuery == null) {
            return tracksForArtist(artistByQuery)
        }
        if (albumByQuery != null && artistByQuery != null) {
            val lower = effectiveQuery.lowercase()
            return if (albumByQuery.title.lowercase() == lower) {
                libraryRepository.getTracksForAlbum(albumByQuery.id, outputFolderUri).first
            } else {
                tracksForArtist(artistByQuery)
            }
        }

        // Fall back to track search
        val trackMatches = libraryRepository.searchTracks(effectiveQuery, outputFolderUri, limit = 25)
        if (trackMatches.isNotEmpty()) {
            return trackMatches
        }

        return emptyList()
    }

    internal fun buildArtistMediaItem(
        artist: ArtistInfo,
        artworkUri: Uri?,
        groupTitle: String? = null
    ): MediaItem {
        val extras = Bundle().apply {
            putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM)
            putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM)
            if (!groupTitle.isNullOrBlank()) {
                putString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, groupTitle)
            }
        }
        val subtitle = if (artist.albums.size == 1) "1 album" else "${artist.albums.size} albums"
        return MediaItem.Builder()
            .setMediaId("artist_${artist.name}")
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(artist.name)
                    .setSubtitle(subtitle)
                    .setArtworkUri(artworkUri)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_ARTIST)
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .setExtras(extras)
                    .build()
            )
            .build()
    }

    internal fun buildAlbumMediaItem(
        artistName: String,
        album: AlbumInfo,
        groupTitle: String? = null
    ): MediaItem {
        val extras = Bundle().apply {
            putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM)
            putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM)
            if (!groupTitle.isNullOrBlank()) {
                putString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, groupTitle)
            }
        }
        return MediaItem.Builder()
            .setMediaId("album_${album.id}")
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(album.title)
                    .setSubtitle(artistName)
                    .setArtist(artistName)
                    .setArtworkUri(album.artUri)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_ALBUM)
                    .setIsBrowsable(true)
                    .setIsPlayable(true)
                    .setExtras(extras)
                    .build()
            )
            .build()
    }

    internal fun buildPlayableTrackMediaItem(
        track: TrackInfo,
        groupTitle: String? = null
    ): MediaItem {
        val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, track.id)
        val albumArtUri = if (track.albumId != -1L) {
            ContentUris.withAppendedId(albumArtBaseUri, track.albumId)
        } else {
            null
        }
        val extras = Bundle().apply {
            putLong("track_duration_ms", track.durationMs)
            putString("track_file_path", track.filePath)
            putString("track_data_path", track.dataPath)
            if (!groupTitle.isNullOrBlank()) {
                putString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, groupTitle)
            }
        }
        val subtitle = if (track.albumTitle.isNotBlank()) {
            "${track.artist} • ${track.albumTitle}"
        } else {
            track.artist
        }
        return MediaItem.Builder()
            .setMediaId("${track.id}")
            .setUri(uri)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(track.title)
                    .setSubtitle(subtitle)
                    .setArtist(track.artist)
                    .setAlbumTitle(track.albumTitle)
                    .setTrackNumber(track.trackNumber)
                    .setArtworkUri(albumArtUri)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                    .setIsBrowsable(false)
                    .setIsPlayable(true)
                    .setExtras(extras)
                    .build()
            )
            .build()
    }
}
