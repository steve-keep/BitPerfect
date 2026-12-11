package com.bitperfect.core.services

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AudioDbRepositoryTest {

    @Test
    fun `fetchArtistMetadata picks exact artist match, extracts strBiographyEN, ignores literal null, and upgrades http image`() = runBlocking {
        val mockEngine = MockEngine { request ->
            assertTrue(request.url.host.contains("theaudiodb.com"))
            val body = """
                {
                  "artists": [
                    {
                      "strArtist": "Miles Davis Tribute",
                      "strBiographyEN": "Wrong tribute bio",
                      "strArtistThumb": "http://example.com/wrong.jpg"
                    },
                    {
                      "strArtist": "Miles Davis",
                      "strBiographyEN": "American trumpeter, bandleader, and composer.",
                      "strArtistThumb": "null",
                      "strArtistWideThumb": "http://example.com/miles-wide.jpg",
                      "strGenre": "Jazz",
                      "intFormedYear": "1944"
                    }
                  ]
                }
            """.trimIndent()
            respond(
                content = body,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }

        val repo = AudioDbRepository(mockEngine)
        val result = repo.fetchArtistMetadata("Miles Davis")

        assertNotNull(result)
        assertEquals("Miles Davis", result!!.artistName)
        assertEquals("American trumpeter, bandleader, and composer.", result.biography)
        assertEquals("https://example.com/miles-wide.jpg", result.imageUrl)
        assertEquals("Jazz", result.genre)
        assertEquals("1944", result.formedYear)

        val canonicalJson = JSONObject(result.toAudioDbJsonString())
        val first = canonicalJson.getJSONArray("artists").getJSONObject(0)
        assertEquals("Miles Davis", first.getString("strArtist"))
        assertEquals("American trumpeter, bandleader, and composer.", first.getString("strBiographyEN"))
        assertEquals("https://example.com/miles-wide.jpg", first.getString("strArtistThumb"))
    }

    @Test
    fun `fetchArtistMetadata strips feat suffix when full query returns no AudioDB match`() = runBlocking {
        val queriedUrls = mutableListOf<String>()
        val mockEngine = MockEngine { request ->
            val urlStr = request.url.toString()
            queriedUrls.add(urlStr)
            if (urlStr.contains("theaudiodb.com") && urlStr.contains("feat")) {
                respond(
                    content = """{"artists": null}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
            } else if (urlStr.contains("theaudiodb.com")) {
                respond(
                    content = """
                        {
                          "artists": [
                            {
                              "strArtist": "Herbie Hancock",
                              "strBiographyEN": "Jazz keyboardist and composer.",
                              "strArtistFanart": "https://example.com/herbie.jpg"
                            }
                          ]
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
            } else {
                respondError(HttpStatusCode.NotFound)
            }
        }

        val repo = AudioDbRepository(mockEngine)
        val result = repo.fetchArtistMetadata("Herbie Hancock feat. Joni Mitchell")

        assertNotNull(result)
        assertEquals("Herbie Hancock", result!!.artistName)
        assertEquals("Jazz keyboardist and composer.", result.biography)
        assertEquals("https://example.com/herbie.jpg", result.imageUrl)
        assertTrue(queriedUrls.any { it.contains("theaudiodb.com") && !it.contains("feat") })
    }

    @Test
    fun `fetchArtistMetadata falls back to Wikipedia search rejecting non-music pages and selecting band page`() = runBlocking {
        val mockEngine = MockEngine { request ->
            val host = request.url.host
            val path = request.url.encodedPath
            when {
                host.contains("theaudiodb.com") -> respond(
                    content = """{"artists": null}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
                host.contains("en.wikipedia.org") && path.endsWith("/page/summary/Queen") -> respond(
                    content = """
                        {
                          "type": "standard",
                          "title": "Queen",
                          "description": "Popular female monarch title",
                          "extract": "A queen is a popular royal monarch ruling a kingdom."
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
                host.contains("en.wikipedia.org") && path.contains("/w/api.php") -> respond(
                    content = """
                        {
                          "query": {
                            "search": [
                              {
                                "title": "Queen (band)",
                                "snippet": "Queen are a British rock band formed in London in 1970."
                              }
                            ]
                          }
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
                host.contains("en.wikipedia.org") && path.contains("Queen_%28band%29") -> respond(
                    content = """
                        {
                          "type": "standard",
                          "title": "Queen (band)",
                          "description": "British rock band",
                          "extract": "Queen are a British rock band formed in London in 1970.",
                          "thumbnail": {
                            "source": "http://upload.wikimedia.org/queen.jpg"
                          }
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
                else -> respondError(HttpStatusCode.NotFound)
            }
        }

        val repo = AudioDbRepository(mockEngine)
        val result = repo.fetchArtistMetadata("Queen")

        assertNotNull(result)
        assertEquals("Queen are a British rock band formed in London in 1970.", result!!.biography)
        assertEquals("https://upload.wikimedia.org/queen.jpg", result.imageUrl)
    }

    @Test
    fun `fetchArtistMetadata falls back to Deezer for image when AudioDB and Wikipedia lack images`() = runBlocking {
        val mockEngine = MockEngine { request ->
            val host = request.url.host
            when {
                host.contains("theaudiodb.com") -> respond(
                    content = """
                        {
                          "artists": [
                            {
                              "strArtist": "Radiohead",
                              "strBiographyEN": "English rock band formed in Abingdon.",
                              "strArtistThumb": ""
                            }
                          ]
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
                host.contains("en.wikipedia.org") -> respondError(HttpStatusCode.NotFound)
                host.contains("api.deezer.com") -> respond(
                    content = """
                        {
                          "data": [
                            {
                              "name": "Radiohead Cover Band",
                              "picture_xl": "https://cdn.deezer.com/wrong.jpg"
                            },
                            {
                              "name": "Radiohead",
                              "picture_xl": "http://cdn.deezer.com/radiohead-xl.jpg"
                            }
                          ]
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
                else -> respondError(HttpStatusCode.NotFound)
            }
        }

        val repo = AudioDbRepository(mockEngine)
        val result = repo.fetchArtistMetadata("Radiohead")

        assertNotNull(result)
        assertEquals("English rock band formed in Abingdon.", result!!.biography)
        assertEquals("https://cdn.deezer.com/radiohead-xl.jpg", result.imageUrl)

        val serialized = repo.fetchArtist("Radiohead")
        assertNotNull(serialized)
        val parsed = JSONObject(serialized!!)
            .getJSONArray("artists")
            .getJSONObject(0)
        assertEquals("English rock band formed in Abingdon.", parsed.getString("strBiographyEN"))
        assertEquals("https://cdn.deezer.com/radiohead-xl.jpg", parsed.getString("strArtistThumb"))
    }

    @Test
    fun `downloadImageBytes returns bytes and extension for valid image and null for non-image or error`() = runBlocking {
        val samplePng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
        val mockEngine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/ok.png" -> respond(
                    content = samplePng,
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "image/png")
                )
                "/html" -> respond(
                    content = "<html>nope</html>",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "text/html")
                )
                else -> respondError(HttpStatusCode.NotFound)
            }
        }

        val repo = AudioDbRepository(mockEngine)

        val downloaded = repo.downloadImageBytes("http://example.com/ok.png")
        assertNotNull(downloaded)
        assertArrayEquals(samplePng, downloaded!!.first)
        assertEquals("png", downloaded.second)

        assertNull(repo.downloadImageBytes("https://example.com/html"))
        assertNull(repo.downloadImageBytes("https://example.com/missing.jpg"))
        assertNull(repo.downloadImageBytes("   "))
    }

    @Test
    fun `fetchArtistMetadata rejects John Bush partial match and verifies Bush using AudioDB albums`() = runBlocking {
        val mockEngine = MockEngine { request ->
            val urlStr = request.url.toString()
            when {
                urlStr.contains("theaudiodb.com") && urlStr.contains("/search.php") -> respond(
                    content = """
                        {
                          "artists": [
                            {
                              "idArtist": "111",
                              "strArtist": "John Bush",
                              "strBiographyEN": "John Bush is an American heavy metal singer.",
                              "strArtistThumb": "https://example.com/john-bush.jpg"
                            },
                            {
                              "idArtist": "222",
                              "strArtist": "Bush",
                              "strBiographyEN": "Bush are an English rock band formed in London in 1992.",
                              "strArtistThumb": "https://example.com/bush-band.jpg"
                            }
                          ]
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
                urlStr.contains("theaudiodb.com") && urlStr.contains("/album.php?i=222") -> respond(
                    content = """
                        {
                          "album": [
                            {"strAlbum": "Sixteen Stone"},
                            {"strAlbum": "Razorblade Suitcase (Remastered)"}
                          ]
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
                else -> respondError(HttpStatusCode.NotFound)
            }
        }

        val repo = AudioDbRepository(mockEngine)
        val result = repo.fetchArtistMetadata(
            artistName = "Bush",
            albumTitles = listOf("Razorblade Suitcase", "The Science of Things")
        )

        assertNotNull(result)
        assertEquals("Bush", result!!.artistName)
        assertEquals("Bush are an English rock band formed in London in 1992.", result.biography)
        assertEquals("https://example.com/bush-band.jpg", result.imageUrl)
    }

    @Test
    fun `fetchArtistMetadata uses MusicBrainz release-group and Wikipedia album verification when AudioDB mismatches albums`() = runBlocking {
        val mockEngine = MockEngine { request ->
            val urlStr = request.url.toString()
            val host = request.url.host
            val path = request.url.encodedPath
            when {
                host.contains("theaudiodb.com") && path.contains("search.php") -> respond(
                    content = """
                        {
                          "artists": [
                            {
                              "idArtist": "999",
                              "strArtist": "Bush",
                              "strBiographyEN": "Wrong namesaked singer called Bush.",
                              "strArtistThumb": "https://example.com/wrong-bush.jpg"
                            }
                          ]
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
                host.contains("theaudiodb.com") && urlStr.contains("album.php?i=999") -> respond(
                    content = """{"album": [{"strAlbum": "Completely Unrelated Album"}]}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
                host.contains("theaudiodb.com") && urlStr.contains("artist-mb.php?i=mb-bush-band") -> respond(
                    content = """{"artists": null}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
                host.contains("musicbrainz.org") && path.contains("/ws/2/release-group") -> respond(
                    content = """
                        {
                          "release-groups": [
                            {
                              "title": "Razorblade Suitcase",
                              "artist-credit": [
                                {
                                  "artist": {
                                    "id": "mb-bush-band",
                                    "name": "Bush",
                                    "disambiguation": "English rock band"
                                  }
                                }
                              ]
                            }
                          ]
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
                host.contains("musicbrainz.org") && path.contains("/ws/2/artist/mb-bush-band") -> respond(
                    content = """
                        {
                          "relations": [
                            {
                              "url": {
                                "resource": "https://en.wikipedia.org/wiki/Bush_(British_band)"
                              }
                            }
                          ]
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
                host.contains("en.wikipedia.org") && path.contains("Bush_%28British_band%29") -> respond(
                    content = """
                        {
                          "type": "standard",
                          "title": "Bush (British band)",
                          "description": "English rock band",
                          "extract": "Bush are an English post-grunge rock band formed in London in 1992.",
                          "thumbnail": {
                            "source": "https://upload.wikimedia.org/bush-live.jpg"
                          }
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
                else -> respondError(HttpStatusCode.NotFound)
            }
        }

        val repo = AudioDbRepository(mockEngine)
        val result = repo.fetchArtistMetadata(
            artistName = "Bush",
            albumTitles = listOf("Razorblade Suitcase", "The Science of Things")
        )

        assertNotNull(result)
        assertEquals("mb-bush-band", result!!.musicBrainzArtistId)
        assertEquals("Bush are an English post-grunge rock band formed in London in 1992.", result.biography)
        assertEquals("https://upload.wikimedia.org/bush-live.jpg", result.imageUrl)
    }

    @Test
    fun `fetchArtistMetadata ignores Wikipedia search hit John Bush for Bush and resolves Deezer by album`() = runBlocking {
        val mockEngine = MockEngine { request ->
            val host = request.url.host
            val path = request.url.encodedPath
            when {
                host.contains("theaudiodb.com") -> respond(
                    content = """{"artists": null}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
                host.contains("musicbrainz.org") -> respondError(HttpStatusCode.NotFound)
                host.contains("en.wikipedia.org") && path.endsWith("/page/summary/Bush") -> respond(
                    content = """{"type": "disambiguation", "title": "Bush"}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
                host.contains("en.wikipedia.org") && path.contains("/w/api.php") -> respond(
                    content = """
                        {
                          "query": {
                            "search": [
                              {
                                "title": "John Bush (musician)",
                                "snippet": "John Bush is an American heavy metal singer."
                              },
                              {
                                "title": "Bush (British band)",
                                "snippet": "English rock band known for Razorblade Suitcase."
                              }
                            ]
                          }
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
                host.contains("en.wikipedia.org") && path.contains("John_Bush") -> respond(
                    content = """
                        {
                          "type": "standard",
                          "title": "John Bush (musician)",
                          "description": "American singer",
                          "extract": "John Bush is an American heavy metal singer."
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
                host.contains("en.wikipedia.org") && path.contains("Bush_%28British_band%29") -> respond(
                    content = """
                        {
                          "type": "standard",
                          "title": "Bush (British band)",
                          "description": "British rock band",
                          "extract": "Bush are an English rock band formed in 1992."
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
                host.contains("api.deezer.com") && path.contains("/search/album") -> respond(
                    content = """
                        {
                          "data": [
                            {
                              "title": "Razorblade Suitcase",
                              "artist": {
                                "id": 444,
                                "name": "Bush",
                                "picture_xl": "https://cdn.deezer.com/bush-band-xl.jpg"
                              }
                            }
                          ]
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
                else -> respondError(HttpStatusCode.NotFound)
            }
        }

        val repo = AudioDbRepository(mockEngine)
        val result = repo.fetchArtistMetadata("Bush", listOf("Razorblade Suitcase"))

        assertNotNull(result)
        assertEquals("Bush are an English rock band formed in 1992.", result!!.biography)
        assertEquals("https://cdn.deezer.com/bush-band-xl.jpg", result.imageUrl)
    }
}
