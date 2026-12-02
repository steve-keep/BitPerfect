package com.bitperfect.app.library

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.net.Uri
import com.bitperfect.core.output.TrackInfo
import java.io.File
import java.io.FileOutputStream

data class PreviewSampleLibraryData(
    val artists: List<ArtistInfo>,
    val totalTracks: Int,
    val totalAlbums: Int,
    val recentlyPlayed: List<RecentlyPlayedItem>,
    val rediscover: List<Pair<ArtistInfo, AlbumInfo>>,
    val latestRipped: List<Pair<ArtistInfo, AlbumInfo>>,
    val tracksByAlbumId: Map<Long, List<TrackInfo>>,
    val artistThumbnails: Map<String, String>,
    val artistBios: Map<String, String>
)

object PreviewSampleLibrary {
    const val PREVIEW_ID_BASE = -10_000L

    private data class SeedArtist(
        val name: String,
        val bio: String,
        val albums: List<String>
    )

    private val seedArtists = listOf(
        SeedArtist(
            name = "Miles Davis",
            bio = "American jazz trumpeter, bandleader, and composer whose modal and electric periods reshaped modern music.",
            albums = listOf(
                "Kind of Blue",
                "Bitches Brew",
                "In a Silent Way",
                "Sketches of Spain",
                "Milestones",
                "Birth of the Cool"
            )
        ),
        SeedArtist(
            name = "Pink Floyd",
            bio = "English progressive rock band renowned for extended compositions, sonic experimentation, and conceptual albums.",
            albums = listOf(
                "The Dark Side of the Moon",
                "Wish You Were Here",
                "Animals",
                "Meddle",
                "The Wall",
                "Atom Heart Mother"
            )
        ),
        SeedArtist(
            name = "Radiohead",
            bio = "English rock band blending art rock, electronic textures, and orchestral arrangements across three decades.",
            albums = listOf(
                "OK Computer",
                "Kid A",
                "In Rainbows",
                "Amnesiac",
                "The Bends",
                "A Moon Shaped Pool"
            )
        ),
        SeedArtist(
            name = "Daft Punk",
            bio = "French electronic duo who fused house, funk, and analog studio craft into landmark dance records.",
            albums = listOf(
                "Discovery",
                "Random Access Memories",
                "Homework",
                "Human After All"
            )
        ),
        SeedArtist(
            name = "John Coltrane",
            bio = "Visionary tenor and soprano saxophonist whose spiritual improvisations defined post-bop and avant-garde jazz.",
            albums = listOf(
                "A Love Supreme",
                "Blue Train",
                "Giant Steps",
                "My Favorite Things",
                "Crescent"
            )
        ),
        SeedArtist(
            name = "Fleetwood Mac",
            bio = "British-American rock band pairing intricate vocal harmonies with polished acoustic and studio production.",
            albums = listOf(
                "Rumours",
                "Tusk",
                "Fleetwood Mac",
                "Mirage",
                "Tango in the Night"
            )
        ),
        SeedArtist(
            name = "Massive Attack",
            bio = "Bristol trip-hop pioneers layering dub basslines, sampled breaks, and atmospheric strings.",
            albums = listOf(
                "Mezzanine",
                "Blue Lines",
                "Protection",
                "Heligoland"
            )
        ),
        SeedArtist(
            name = "Steely Dan",
            bio = "Studio-perfectionist duo blending jazz harmony, session virtuosity, and wry storytelling.",
            albums = listOf(
                "Aja",
                "Gaucho",
                "Can't Buy a Thrill",
                "Pretzel Logic",
                "The Royal Scam"
            )
        ),
        SeedArtist(
            name = "Joni Mitchell",
            bio = "Canadian singer-songwriter and painter celebrated for open guitar tunings and jazz-inflected folk.",
            albums = listOf(
                "Blue",
                "Court and Spark",
                "Hejira",
                "The Hissing of Summer Lawns"
            )
        ),
        SeedArtist(
            name = "Talking Heads",
            bio = "New York art-punk band uniting angular funk grooves, polyrhythms, and minimalist songwriting.",
            albums = listOf(
                "Remain in Light",
                "Speaking in Tongues",
                "Fear of Music",
                "More Songs About Buildings and Food",
                "Stop Making Sense"
            )
        ),
        SeedArtist(
            name = "Portishead",
            bio = "Bristol electronic group pairing cinematic vinyl textures with haunting vocals.",
            albums = listOf(
                "Dummy",
                "Portishead",
                "Third"
            )
        ),
        SeedArtist(
            name = "Herbie Hancock",
            bio = "Pianist and synthesist bridging acoustic hard bop, jazz-funk fusion, and electro.",
            albums = listOf(
                "Head Hunters",
                "Maiden Voyage",
                "Thrust",
                "Empyrean Isles",
                "Sextant"
            )
        ),
        SeedArtist(
            name = "Kate Bush",
            bio = "Art-pop composer and producer known for theatrical storytelling and pioneering Fairlight CMI arrangements.",
            albums = listOf(
                "Hounds of Love",
                "The Dreaming",
                "The Kick Inside",
                "Never for Ever"
            )
        ),
        SeedArtist(
            name = "Boards of Canada",
            bio = "Scottish electronic duo crafting warm, tape-worn melodies and analog synth soundscapes.",
            albums = listOf(
                "Music Has the Right to Children",
                "Geogaddi",
                "The Campfire Headphase"
            )
        ),
        SeedArtist(
            name = "Nina Simone",
            bio = "Classical-trained pianist and vocalist weaving jazz, blues, gospel, and soul.",
            albums = listOf(
                "Pastel Blues",
                "I Put a Spell on You"
            )
        ),
        SeedArtist(
            name = "Bill Evans",
            bio = "Lyrical jazz pianist famed for impressionistic chord voicings and trio interplay.",
            albums = listOf(
                "Sunday at the Village Vanguard",
                "Waltz for Debby",
                "Explorations",
                "Portrait in Jazz"
            )
        )
    )

    private val palettePairs = listOf(
        0xFF1A237E.toInt() to 0xFF00ACC1.toInt(),
        0xFF311B92.toInt() to 0xFFEC407A.toInt(),
        0xFF004D40.toInt() to 0xFF26A69A.toInt(),
        0xFFBF360C.toInt() to 0xFFFFB300.toInt(),
        0xFF1B5E20.toInt() to 0xFF8BC34A.toInt(),
        0xFF4A148C.toInt() to 0xFF7E57C2.toInt(),
        0xFF0D47A1.toInt() to 0xFF42A5F5.toInt(),
        0xFF880E4F.toInt() to 0xFFFF7043.toInt(),
        0xFF263238.toInt() to 0xFF607D8B.toInt(),
        0xFF3E2723.toInt() to 0xFFFF8A65.toInt(),
        0xFF01579B.toInt() to 0xFF00E5FF.toInt(),
        0xFF212121.toInt() to 0xFF3DDC68.toInt()
    )

    fun isSampleId(id: Long): Boolean = id <= PREVIEW_ID_BASE

    fun build(context: Context): PreviewSampleLibraryData {
        val coverDir = File(context.cacheDir, "preview_covers").apply { mkdirs() }

        val artists = mutableListOf<ArtistInfo>()
        val tracksByAlbum = mutableMapOf<Long, List<TrackInfo>>()
        val artistThumbnails = mutableMapOf<String, String>()
        val artistBios = mutableMapOf<String, String>()
        val allPairs = mutableListOf<Pair<ArtistInfo, AlbumInfo>>()

        var nextArtistId = PREVIEW_ID_BASE
        var nextAlbumId = PREVIEW_ID_BASE - 1000L
        var nextTrackId = PREVIEW_ID_BASE - 100_000L
        var totalTracks = 0

        seedArtists.forEachIndexed { artistIdx, seed ->
            val artistId = nextArtistId--
            val artistAlbums = mutableListOf<AlbumInfo>()

            seed.albums.forEachIndexed { albumIdx, albumTitle ->
                val albumId = nextAlbumId--
                val coverUri = getOrCreateCoverUri(
                    coverDir = coverDir,
                    key = "album_${artistIdx}_$albumIdx",
                    paletteIndex = (artistIdx * 3 + albumIdx) % palettePairs.size,
                    variant = albumIdx
                )
                val albumInfo = AlbumInfo(
                    id = albumId,
                    title = albumTitle,
                    artUri = coverUri
                )
                artistAlbums.add(albumInfo)

                val trackCount = 8 + ((artistIdx + albumIdx) % 5)
                val tracks = (1..trackCount).map { trackNum ->
                    totalTracks++
                    TrackInfo(
                        id = nextTrackId--,
                        title = "$albumTitle — Track $trackNum",
                        artist = seed.name,
                        albumTitle = albumTitle,
                        durationMs = (185_000L + ((trackNum * 23_000L) % 140_000L)),
                        trackNumber = trackNum,
                        filePath = null,
                        dataPath = null,
                        albumId = albumId,
                        discNumber = 1,
                        isAccurateRipVerified = (artistIdx + trackNum) % 3 != 0
                    )
                }
                tracksByAlbum[albumId] = tracks
            }

            val artistInfo = ArtistInfo(
                id = artistId,
                name = seed.name,
                albums = artistAlbums
            )
            artists.add(artistInfo)
            artistBios[seed.name] = seed.bio
            artistThumbnails[seed.name] = getOrCreateCoverUri(
                coverDir = coverDir,
                key = "artist_$artistIdx",
                paletteIndex = (artistIdx * 5 + 1) % palettePairs.size,
                variant = artistIdx + 7
            ).toString()

            artistAlbums.forEach { album ->
                allPairs.add(artistInfo to album)
            }
        }

        val latestRipped = listOfNotNull(
            allPairs.getOrNull(0),
            allPairs.getOrNull(6),
            allPairs.getOrNull(12),
            allPairs.getOrNull(18),
            allPairs.getOrNull(22),
            allPairs.getOrNull(28)
        )

        val recentlyPlayed = buildList<RecentlyPlayedItem> {
            artists.getOrNull(0)?.let { artist ->
                artistThumbnails[artist.name]?.let { thumb ->
                    add(RecentlyPlayedItem.ArtistGroupItem(artist.name, thumb))
                }
            }
            allPairs.getOrNull(7)?.let { add(RecentlyPlayedItem.AlbumItem(it.second)) }
            allPairs.getOrNull(13)?.let { add(RecentlyPlayedItem.AlbumItem(it.second)) }
            artists.getOrNull(2)?.let { artist ->
                artistThumbnails[artist.name]?.let { thumb ->
                    add(RecentlyPlayedItem.ArtistGroupItem(artist.name, thumb))
                }
            }
            allPairs.getOrNull(19)?.let { add(RecentlyPlayedItem.AlbumItem(it.second)) }
            allPairs.getOrNull(23)?.let { add(RecentlyPlayedItem.AlbumItem(it.second)) }
            allPairs.getOrNull(31)?.let { add(RecentlyPlayedItem.AlbumItem(it.second)) }
            allPairs.getOrNull(37)?.let { add(RecentlyPlayedItem.AlbumItem(it.second)) }
            allPairs.getOrNull(44)?.let { add(RecentlyPlayedItem.AlbumItem(it.second)) }
        }

        val rediscover = allPairs
            .drop(4)
            .filterIndexed { index, _ -> index % 4 == 0 }
            .take(10)

        return PreviewSampleLibraryData(
            artists = artists,
            totalTracks = totalTracks,
            totalAlbums = allPairs.size,
            recentlyPlayed = recentlyPlayed,
            rediscover = rediscover,
            latestRipped = latestRipped,
            tracksByAlbumId = tracksByAlbum,
            artistThumbnails = artistThumbnails,
            artistBios = artistBios
        )
    }

    private fun getOrCreateCoverUri(
        coverDir: File,
        key: String,
        paletteIndex: Int,
        variant: Int
    ): Uri {
        val file = File(coverDir, "$key.jpg")
        if (!file.exists() || file.length() == 0L) {
            val size = 256
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            val (c1, c2) = palettePairs[paletteIndex % palettePairs.size]

            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = LinearGradient(
                    0f,
                    0f,
                    size.toFloat(),
                    size.toFloat(),
                    c1,
                    c2,
                    Shader.TileMode.CLAMP
                )
            }
            canvas.drawRect(0f, 0f, size.toFloat(), size.toFloat(), bgPaint)

            val cx = size * (0.35f + (variant % 4) * 0.1f)
            val cy = size * (0.35f + ((variant + 1) % 3) * 0.15f)
            val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = RadialGradient(
                    cx,
                    cy,
                    size * 0.65f,
                    Color.argb(115, 255, 255, 255),
                    Color.TRANSPARENT,
                    Shader.TileMode.CLAMP
                )
            }
            canvas.drawCircle(cx, cy, size * 0.65f, glowPaint)

            val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 3f
                color = Color.argb(60, 255, 255, 255)
            }
            canvas.drawCircle(size * 0.5f, size * 0.5f, size * 0.34f, ringPaint)
            canvas.drawCircle(size * 0.5f, size * 0.5f, size * 0.22f, ringPaint)

            val centerDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(140, 20, 20, 20)
            }
            canvas.drawCircle(size * 0.5f, size * 0.5f, size * 0.08f, centerDotPaint)

            FileOutputStream(file).use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)
            }
            bitmap.recycle()
        }
        return Uri.fromFile(file)
    }
}
