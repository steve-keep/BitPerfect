package com.bitperfect.app.output

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import com.bitperfect.core.output.TrackInfo
import com.bitperfect.core.utils.AppLogger
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Lightweight embedded HTTP/1.1 server serving M3U8 playlists, FLAC/audio files with
 * RFC 7233 Range support (206 / 416), and album artwork to Wi-Fi network speakers.
 */
class FlacHttpServer(
    private val context: Context,
    initialTracks: List<TrackInfo>,
    private val hostIpProvider: () -> String = { "127.0.0.1" }
) {
    companion object {
        private const val TAG = "FlacHttpServer"
        private const val STREAM_BUFFER_SIZE = 32 * 1024
    }

    private val trackList = CopyOnWriteArrayList(initialTracks)

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    private var executor: ExecutorService? = null

    @Volatile
    private var running = false

    val listeningPort: Int
        get() = serverSocket?.localPort ?: -1

    fun start(port: Int = 0): Int {
        if (running && listeningPort > 0) return listeningPort
        stop()

        val ss = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(port))
        }
        serverSocket = ss
        running = true
        val pool = Executors.newCachedThreadPool()
        executor = pool

        val thread = Thread {
            while (running && !ss.isClosed) {
                try {
                    val client = ss.accept()
                    pool.execute { handleClient(client) }
                } catch (_: SocketException) {
                    break
                } catch (e: Exception) {
                    if (running) {
                        AppLogger.w(TAG, "Accept error: ${e.message}")
                    }
                }
            }
        }.apply {
            name = "FlacHttpServer-Accept"
            isDaemon = true
            start()
        }
        acceptThread = thread
        return ss.localPort
    }

    fun stop() {
        running = false
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
        executor?.shutdownNow()
        executor = null
    }

    fun getTracksSnapshot(): List<TrackInfo> = trackList.toList()

    fun replaceTracks(tracks: List<TrackInfo>) {
        trackList.clear()
        trackList.addAll(tracks)
    }

    fun appendTrack(track: TrackInfo) {
        trackList.add(track)
    }

    fun appendTracks(tracks: List<TrackInfo>) {
        trackList.addAll(tracks)
    }

    fun insertTrackAfterIndex(index: Int, track: TrackInfo) {
        val targetIndex = (index + 1).coerceIn(0, trackList.size)
        trackList.add(targetIndex, track)
    }

    fun insertTracksAfterIndex(index: Int, tracks: List<TrackInfo>) {
        val targetIndex = (index + 1).coerceIn(0, trackList.size)
        trackList.addAll(targetIndex, tracks)
    }

    fun moveTrack(fromIndex: Int, toIndex: Int) {
        if (fromIndex !in trackList.indices || toIndex !in trackList.indices || fromIndex == toIndex) return
        val item = trackList.removeAt(fromIndex)
        trackList.add(toIndex, item)
    }

    fun removeTrack(index: Int) {
        if (index in trackList.indices) {
            trackList.removeAt(index)
        }
    }

    fun buildPlaylistM3u8(baseIp: String = hostIpProvider()): String {
        val port = listeningPort
        return buildString {
            appendLine("#EXTM3U")
            for (track in trackList) {
                val seconds = if (track.durationMs > 0) track.durationMs / 1000 else -1L
                appendLine("#EXTINF:$seconds,${track.artist} - ${track.title}")
                appendLine("http://$baseIp:$port/track/${track.id}.flac")
            }
        }
    }

    private fun handleClient(socket: Socket) {
        val remote = socket.remoteSocketAddress?.toString() ?: "unknown"
        try {
            socket.use { client ->
                client.soTimeout = 10_000
                val input = BufferedInputStream(client.getInputStream())
                val output = client.getOutputStream()

                val requestLines = readHttpHeaders(input)
                if (requestLines.isEmpty()) return

                val requestLineParts = requestLines.first().split(" ")
                val method = requestLineParts.getOrNull(0)?.uppercase() ?: return
                val rawPath = requestLineParts.getOrNull(1)?.substringBefore("?") ?: "/"
                val headers = parseHeaders(requestLines.drop(1))
                val rangeHdr = headers["range"] ?: "-"
                val ua = headers["user-agent"] ?: "-"
                AppLogger.i(TAG, "HTTP <- $remote $method $rawPath Range=$rangeHdr UA=$ua")

                when {
                    rawPath == "/playlist.m3u8" || rawPath == "/playlist.m3u" ->
                        servePlaylist(method, rawPath, output)
                    rawPath.startsWith("/track/") ->
                        serveTrack(method, rawPath, headers, output)
                    rawPath.startsWith("/art/") ->
                        serveArt(method, rawPath, output)
                    else -> {
                        AppLogger.w(TAG, "HTTP -> 404 Unknown path $rawPath for $remote")
                        sendSimpleResponse(output, 404, "Not Found", "text/plain", "Not Found".toByteArray())
                    }
                }
            }
        } catch (e: SocketException) {
            AppLogger.d(TAG, "HTTP client $remote closed socket: ${e.message}")
        } catch (t: Throwable) {
            AppLogger.w(TAG, "HTTP handler error for $remote: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun readHttpHeaders(input: InputStream): List<String> {
        val lines = mutableListOf<String>()
        val lineBuf = ByteArrayOutputStream()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) break
            if (b == '\n'.code) {
                val line = lineBuf.toString(Charsets.UTF_8.name()).trimEnd('\r')
                lineBuf.reset()
                if (line.isEmpty()) break
                lines.add(line)
                if (lines.size > 64) break
            } else {
                lineBuf.write(b)
            }
            prev = b
        }
        return lines
    }

    private fun parseHeaders(lines: List<String>): Map<String, String> {
        val map = mutableMapOf<String, String>()
        for (line in lines) {
            val idx = line.indexOf(':')
            if (idx > 0) {
                map[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            }
        }
        return map
    }

    private fun servePlaylist(method: String, rawPath: String, output: OutputStream) {
        val host = hostIpProvider()
        val body = buildPlaylistM3u8(host).toByteArray(Charsets.UTF_8)
        val contentType = if (rawPath.endsWith(".m3u")) {
            "audio/x-mpegurl; charset=utf-8"
        } else {
            "application/vnd.apple.mpegurl; charset=utf-8"
        }
        writeHeaders(
            output = output,
            statusCode = 200,
            statusText = "OK",
            contentType = contentType,
            contentLength = body.size.toLong(),
            extraHeaders = mapOf("Accept-Ranges" to "none")
        )
        if (method != "HEAD") {
            output.write(body)
        }
        output.flush()
        AppLogger.i(TAG, "HTTP -> 200 $rawPath ($contentType, ${body.size} bytes)")
    }

    private fun serveTrack(
        method: String,
        rawPath: String,
        headers: Map<String, String>,
        output: OutputStream
    ) {
        val fileName = rawPath.removePrefix("/track/")
        val idPart = fileName.substringBeforeLast(".")
        val trackId = idPart.toLongOrNull()
        val track = trackId?.let { id -> trackList.find { it.id == id } }
        if (track == null) {
            AppLogger.w(TAG, "HTTP -> 404 Track id=$idPart not in active trackList (size=${trackList.size})")
            sendSimpleResponse(output, 404, "Not Found", "text/plain", "Track not found".toByteArray())
            return
        }

        val file = resolveTrackFile(track)
        if (file != null) {
            AppLogger.d(TAG, "Serving track id=${track.id} via File(${file.absolutePath}, len=${file.length()})")
            if (serveFileWithRanges(method, file, "audio/flac", headers["range"], output)) {
                return
            }
        }

        val uriCandidates = buildList {
            listOfNotNull(track.dataPath, track.filePath)
                .filter { it.startsWith("content://") }
                .forEach { rawUri -> runCatching { add(Uri.parse(rawUri)) } }
            if (track.id > 0L) {
                add(ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, track.id))
            }
        }.distinct()

        for (contentUri in uriCandidates) {
            try {
                val afd = context.contentResolver.openAssetFileDescriptor(contentUri, "r")
                if (afd != null) {
                    afd.use { descriptor ->
                        val resolvedLen = descriptor.length.takeIf { it > 0L }
                            ?: descriptor.parcelFileDescriptor.statSize.takeIf { it > 0L }
                            ?: queryMediaStoreSize(contentUri)
                        AppLogger.d(TAG, "Serving track id=${track.id} via ContentUri($contentUri, resolvedLen=$resolvedLen)")
                        if (resolvedLen != null && resolvedLen > 0L) {
                            val rangeHeader = headers["range"]
                            val parsedRange = parseByteRange(rangeHeader, resolvedLen)
                            if (rangeHeader != null && parsedRange == null) {
                                AppLogger.w(TAG, "HTTP -> 416 $rawPath Range=$rangeHeader len=$resolvedLen")
                                writeRangeNotSatisfiable(output, resolvedLen)
                                return
                            }
                            if (parsedRange != null) {
                                val (start, end) = parsedRange
                                val length = end - start + 1
                                val stream = if (method != "HEAD") descriptor.createInputStream() else null
                                writeHeaders(
                                    output = output,
                                    statusCode = 206,
                                    statusText = "Partial Content",
                                    contentType = "audio/flac",
                                    contentLength = length,
                                    extraHeaders = mapOf(
                                        "Accept-Ranges" to "bytes",
                                        "Content-Range" to "bytes $start-$end/$resolvedLen"
                                    )
                                )
                                var sent = 0L
                                if (stream != null) {
                                    stream.use { s ->
                                        skipExact(s, start)
                                        sent = copyBounded(s, output, length)
                                    }
                                }
                                output.flush()
                                AppLogger.i(TAG, "HTTP -> 206 $rawPath ContentUri bytes $start-$end/$resolvedLen sent=$sent")
                                return
                            } else {
                                val stream = if (method != "HEAD") descriptor.createInputStream() else null
                                writeHeaders(
                                    output = output,
                                    statusCode = 200,
                                    statusText = "OK",
                                    contentType = "audio/flac",
                                    contentLength = resolvedLen,
                                    extraHeaders = mapOf("Accept-Ranges" to "bytes")
                                )
                                var sent = 0L
                                if (stream != null) {
                                    stream.use { s ->
                                        sent = copyBounded(s, output, resolvedLen)
                                    }
                                }
                                output.flush()
                                AppLogger.i(TAG, "HTTP -> 200 $rawPath ContentUri len=$resolvedLen sent=$sent")
                                return
                            }
                        } else {
                            AppLogger.w(TAG, "ContentUri $contentUri has unknown length; skipping to next source")
                        }
                    }
                }
            } catch (e: Exception) {
                AppLogger.w(TAG, "Failed opening track URI $contentUri: ${e.javaClass.simpleName}: ${e.message}")
            }
        }

        AppLogger.e(
            TAG,
            "HTTP -> 404 Track file unavailable id=${track.id} dataPath=${track.dataPath} filePath=${track.filePath}"
        )
        sendSimpleResponse(output, 404, "Not Found", "text/plain", "Track file unavailable".toByteArray())
    }

    private fun queryMediaStoreSize(uri: Uri): Long? {
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                    if (idx >= 0) cursor.getLong(idx).takeIf { it > 0L } else null
                } else {
                    null
                }
            }
        } catch (e: Exception) {
            AppLogger.d(TAG, "MediaColumns.SIZE query failed for $uri: ${e.message}")
            null
        }
    }

    private fun resolveTrackFile(track: TrackInfo): File? {
        val candidates = listOfNotNull(track.dataPath, track.filePath)
        for (path in candidates) {
            if (path.isBlank() || path.startsWith("content://")) continue
            val f = File(path)
            if (f.exists() && f.isFile && f.canRead()) {
                return f
            }
            AppLogger.d(TAG, "Skipping unreadable/missing File($path) exists=${f.exists()} canRead=${f.canRead()}")
        }
        return null
    }

    private fun serveFileWithRanges(
        method: String,
        file: File,
        mimeType: String,
        rangeHeader: String?,
        output: OutputStream
    ): Boolean {
        val fileLen = file.length()
        if (fileLen <= 0L) {
            AppLogger.w(TAG, "File ${file.absolutePath} reports non-positive length $fileLen")
            return false
        }
        val parsedRange = parseByteRange(rangeHeader, fileLen)
        if (rangeHeader != null && parsedRange == null) {
            AppLogger.w(TAG, "HTTP -> 416 ${file.name} Range=$rangeHeader len=$fileLen")
            writeRangeNotSatisfiable(output, fileLen)
            return true
        }

        return try {
            if (parsedRange != null) {
                val (start, end) = parsedRange
                val len = end - start + 1
                val raf = if (method != "HEAD") RandomAccessFile(file, "r") else null
                writeHeaders(
                    output = output,
                    statusCode = 206,
                    statusText = "Partial Content",
                    contentType = mimeType,
                    contentLength = len,
                    extraHeaders = mapOf(
                        "Accept-Ranges" to "bytes",
                        "Content-Range" to "bytes $start-$end/$fileLen"
                    )
                )
                var sent = 0L
                if (raf != null) {
                    raf.use { r ->
                        r.seek(start)
                        val buffer = ByteArray(STREAM_BUFFER_SIZE)
                        var remaining = len
                        while (remaining > 0) {
                            val toRead = minOf(remaining, buffer.size.toLong()).toInt()
                            val read = r.read(buffer, 0, toRead)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            remaining -= read
                            sent += read
                        }
                    }
                }
                output.flush()
                AppLogger.i(TAG, "HTTP -> 206 ${file.name} bytes $start-$end/$fileLen sent=$sent")
                true
            } else {
                val input = if (method != "HEAD") file.inputStream() else null
                writeHeaders(
                    output = output,
                    statusCode = 200,
                    statusText = "OK",
                    contentType = mimeType,
                    contentLength = fileLen,
                    extraHeaders = mapOf("Accept-Ranges" to "bytes")
                )
                var sent = 0L
                if (input != null) {
                    input.use { stream ->
                        val buffer = ByteArray(STREAM_BUFFER_SIZE)
                        while (true) {
                            val read = stream.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            sent += read
                        }
                    }
                }
                output.flush()
                AppLogger.i(TAG, "HTTP -> 200 ${file.name} len=$fileLen sent=$sent")
                true
            }
        } catch (e: SocketException) {
            AppLogger.d(TAG, "Client disconnected while streaming ${file.name}: ${e.message}")
            true
        } catch (e: Exception) {
            AppLogger.w(TAG, "File streaming failed for ${file.absolutePath}: ${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    internal fun parseByteRange(rangeHeader: String?, totalLength: Long): Pair<Long, Long>? {
        if (rangeHeader == null || totalLength <= 0L) return null
        val trimmed = rangeHeader.trim()
        if (!trimmed.startsWith("bytes=", ignoreCase = true)) return null
        val rangeSpec = trimmed.substring(6).substringBefore(',').trim()
        val dashIndex = rangeSpec.indexOf('-')
        if (dashIndex < 0) return null

        val startStr = rangeSpec.substring(0, dashIndex).trim()
        val endStr = rangeSpec.substring(dashIndex + 1).trim()

        return if (startStr.isEmpty()) {
            // Suffix byte range: "-500"
            val suffixLen = endStr.toLongOrNull() ?: return null
            if (suffixLen <= 0L) return null
            val start = (totalLength - suffixLen).coerceAtLeast(0L)
            start to (totalLength - 1L)
        } else {
            val start = startStr.toLongOrNull() ?: return null
            if (start < 0L || start >= totalLength) return null
            val end = if (endStr.isEmpty()) {
                totalLength - 1L
            } else {
                (endStr.toLongOrNull() ?: return null).coerceAtMost(totalLength - 1L)
            }
            if (end < start) return null
            start to end
        }
    }

    private fun writeRangeNotSatisfiable(output: OutputStream, fileLen: Long) {
        writeHeaders(
            output = output,
            statusCode = 416,
            statusText = "Range Not Satisfiable",
            contentType = "text/plain",
            contentLength = 0L,
            extraHeaders = mapOf("Content-Range" to "bytes */$fileLen")
        )
        output.flush()
    }

    private fun serveArt(method: String, rawPath: String, output: OutputStream) {
        val albumIdStr = rawPath.removePrefix("/art/").substringBeforeLast('.')
        val albumId = albumIdStr.toLongOrNull()
        if (albumId == null || albumId <= 0L) {
            sendSimpleResponse(output, 404, "Not Found", "text/plain", ByteArray(0))
            return
        }
        val artUri = ContentUris.withAppendedId(Uri.parse("content://media/external/audio/albumart"), albumId)
        try {
            val bytes = context.contentResolver.openInputStream(artUri)?.use { it.readBytes() }
            if (bytes != null && bytes.isNotEmpty()) {
                writeHeaders(
                    output = output,
                    statusCode = 200,
                    statusText = "OK",
                    contentType = "image/jpeg",
                    contentLength = bytes.size.toLong()
                )
                if (method != "HEAD") {
                    output.write(bytes)
                }
                output.flush()
                return
            }
        } catch (_: Exception) {
        }
        sendSimpleResponse(output, 404, "Not Found", "text/plain", ByteArray(0))
    }

    private fun sendSimpleResponse(
        output: OutputStream,
        code: Int,
        statusText: String,
        contentType: String,
        body: ByteArray
    ) {
        writeHeaders(output, code, statusText, contentType, body.size.toLong())
        if (body.isNotEmpty()) {
            output.write(body)
        }
        output.flush()
    }

    private fun writeHeaders(
        output: OutputStream,
        statusCode: Int,
        statusText: String,
        contentType: String,
        contentLength: Long,
        extraHeaders: Map<String, String> = emptyMap()
    ) {
        val headerText = buildString {
            append("HTTP/1.1 $statusCode $statusText\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: $contentLength\r\n")
            append("Connection: close\r\n")
            for ((k, v) in extraHeaders) {
                append("$k: $v\r\n")
            }
            append("\r\n")
        }
        output.write(headerText.toByteArray(Charsets.US_ASCII))
    }

    private fun skipExact(stream: InputStream, bytesToSkip: Long) {
        var remaining = bytesToSkip
        val skipBuf = ByteArray(8192)
        while (remaining > 0) {
            val skipped = stream.skip(remaining)
            if (skipped > 0) {
                remaining -= skipped
            } else {
                val read = stream.read(skipBuf, 0, minOf(remaining, skipBuf.size.toLong()).toInt())
                if (read <= 0) break
                remaining -= read
            }
        }
    }

    private fun copyBounded(input: InputStream, output: OutputStream, length: Long): Long {
        val buffer = ByteArray(STREAM_BUFFER_SIZE)
        var remaining = length
        var totalSent = 0L
        while (remaining > 0) {
            val toRead = minOf(remaining, buffer.size.toLong()).toInt()
            val read = input.read(buffer, 0, toRead)
            if (read <= 0) break
            output.write(buffer, 0, read)
            remaining -= read
            totalSent += read
        }
        return totalSent
    }
}
