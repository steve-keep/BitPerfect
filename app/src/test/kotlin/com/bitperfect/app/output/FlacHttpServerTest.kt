package com.bitperfect.app.output

import androidx.test.core.app.ApplicationProvider
import com.bitperfect.core.output.TrackInfo
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

@RunWith(RobolectricTestRunner::class)
class FlacHttpServerTest {

    private lateinit var tempFile: File
    private lateinit var server: FlacHttpServer
    private lateinit var track1: TrackInfo
    private lateinit var track2: TrackInfo

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        tempFile = File.createTempFile("test_audio", ".flac").apply {
            writeBytes("0123456789ABCDEF".toByteArray(Charsets.US_ASCII))
            deleteOnExit()
        }
        track1 = TrackInfo(
            id = 101L,
            title = "Movies",
            artist = "Alien Ant Farm",
            albumTitle = "ANThology",
            durationMs = 195_000L,
            trackNumber = 2,
            filePath = tempFile.absolutePath,
            dataPath = tempFile.absolutePath,
            albumId = -1L
        )
        track2 = TrackInfo(
            id = 102L,
            title = "Courage",
            artist = "Alien Ant Farm",
            albumTitle = "ANThology",
            durationMs = 210_000L,
            trackNumber = 1,
            filePath = tempFile.absolutePath,
            dataPath = tempFile.absolutePath,
            albumId = -1L
        )
        server = FlacHttpServer(context, listOf(track1)) { "127.0.0.1" }
        server.start(0)
    }

    @After
    fun tearDown() {
        server.stop()
        tempFile.delete()
    }

    @Test
    fun `serves m3u8 playlist with track metadata and urls`() {
        val port = server.listeningPort
        val conn = URL("http://127.0.0.1:$port/playlist.m3u8").openConnection() as HttpURLConnection
        assertEquals(200, conn.responseCode)
        val body = conn.inputStream.bufferedReader().readText()
        assertTrue(body.contains("#EXTM3U"))
        assertTrue(body.contains("#EXTINF:195,Alien Ant Farm - Movies"))
        assertTrue(body.contains("http://127.0.0.1:$port/track/101.flac"))
    }

    @Test
    fun `serves full track and supports rfc7233 range 206 and 416`() {
        val port = server.listeningPort

        // Full 200
        val fullConn = URL("http://127.0.0.1:$port/track/101.flac").openConnection() as HttpURLConnection
        assertEquals(200, fullConn.responseCode)
        assertEquals("bytes", fullConn.getHeaderField("Accept-Ranges"))
        assertArrayEquals("0123456789ABCDEF".toByteArray(Charsets.US_ASCII), fullConn.inputStream.readBytes())

        // Range 4-9 -> 206
        val rangeConn = (URL("http://127.0.0.1:$port/track/101.flac").openConnection() as HttpURLConnection).apply {
            setRequestProperty("Range", "bytes=4-9")
        }
        assertEquals(206, rangeConn.responseCode)
        assertEquals("bytes 4-9/16", rangeConn.getHeaderField("Content-Range"))
        assertArrayEquals("456789".toByteArray(Charsets.US_ASCII), rangeConn.inputStream.readBytes())

        // Suffix range -4 -> 206
        val suffixConn = (URL("http://127.0.0.1:$port/track/101.flac").openConnection() as HttpURLConnection).apply {
            setRequestProperty("Range", "bytes=-4")
        }
        assertEquals(206, suffixConn.responseCode)
        assertEquals("bytes 12-15/16", suffixConn.getHeaderField("Content-Range"))
        assertArrayEquals("CDEF".toByteArray(Charsets.US_ASCII), suffixConn.inputStream.readBytes())

        // Out-of-bounds range -> 416
        val oobConn = (URL("http://127.0.0.1:$port/track/101.flac").openConnection() as HttpURLConnection).apply {
            setRequestProperty("Range", "bytes=100-200")
        }
        assertEquals(416, oobConn.responseCode)
        assertEquals("bytes */16", oobConn.getHeaderField("Content-Range"))
    }

    @Test
    fun `unknown track returns 404 and queue mutations update m3u8`() {
        val port = server.listeningPort
        val notFound = URL("http://127.0.0.1:$port/track/999.flac").openConnection() as HttpURLConnection
        assertEquals(404, notFound.responseCode)

        server.appendTrack(track2)
        assertEquals(listOf(track1, track2), server.getTracksSnapshot())

        server.moveTrack(1, 0)
        assertEquals(listOf(track2, track1), server.getTracksSnapshot())

        val playlist = server.buildPlaylistM3u8()
        val idx2 = playlist.indexOf("/track/102.flac")
        val idx1 = playlist.indexOf("/track/101.flac")
        assertTrue(idx2 in 0 until idx1)

        server.removeTrack(0)
        assertEquals(listOf(track1), server.getTracksSnapshot())
    }

    @Test
    fun `serves m3u playlist and handles HEAD track requests cleanly`() {
        val port = server.listeningPort
        val m3uConn = URL("http://127.0.0.1:$port/playlist.m3u").openConnection() as HttpURLConnection
        assertEquals(200, m3uConn.responseCode)
        assertTrue(m3uConn.contentType.contains("audio/x-mpegurl"))
        assertTrue(m3uConn.inputStream.bufferedReader().readText().contains("/track/101.flac"))

        val headConn = (URL("http://127.0.0.1:$port/track/101.flac").openConnection() as HttpURLConnection).apply {
            requestMethod = "HEAD"
        }
        assertEquals(200, headConn.responseCode)
        assertEquals(16, headConn.contentLength)
    }
}
