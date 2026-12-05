package com.bitperfect.app.usb

import android.media.MediaCodec
import android.media.MediaFormat
import com.bitperfect.core.utils.AppLogger
import java.io.OutputStream
import java.nio.ByteBuffer

internal fun isFLACHeader(buffer: ByteArray, offset: Int, size: Int): Boolean =
    size >= 4 &&
    buffer[offset] == 0x66.toByte() &&   // 'f'
    buffer[offset + 1] == 0x4C.toByte() && // 'L'
    buffer[offset + 2] == 0x61.toByte() && // 'a'
    buffer[offset + 3] == 0x43.toByte()    // 'C'

class FlacEncoder(
    private val outputStream: OutputStream,
    private val sampleRate: Int = 44100,
    private val channelCount: Int = 2,
    private val writeHeader: Boolean = true
) {
    private var mediaCodec: MediaCodec? = null
    private var isConfigured = false
    internal var hasWrittenHeader = !writeHeader
    private var presentationTimeUs = 0L
    private val bufferInfo = MediaCodec.BufferInfo()

    fun start() {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_FLAC, sampleRate, channelCount)
        format.setInteger(MediaFormat.KEY_FLAC_COMPRESSION_LEVEL, 5)

        mediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_FLAC)
        mediaCodec?.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        mediaCodec?.start()
        isConfigured = true
    }

    fun encode(pcmData: ByteArray, isEndOfStream: Boolean = false) {
        if (!isConfigured) start()
        val codec = mediaCodec ?: return

        var offset = 0
        var eosSubmitted = false

        while (offset < pcmData.size || (isEndOfStream && !eosSubmitted)) {
            var inputBufferIndex = codec.dequeueInputBuffer(0L)
            if (inputBufferIndex < 0) {
                drainEncoder(codec, waitForEos = false)
                inputBufferIndex = codec.dequeueInputBuffer(2_000L)
            }
            if (inputBufferIndex >= 0) {
                val inputBuffer = codec.getInputBuffer(inputBufferIndex)
                inputBuffer?.clear()

                val remaining = pcmData.size - offset
                val length = minOf(remaining, inputBuffer?.capacity() ?: 0)
                if (length > 0) {
                    inputBuffer?.put(pcmData, offset, length)
                }
                offset += length

                val atEnd = isEndOfStream && offset >= pcmData.size
                val flags = if (atEnd) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0

                codec.queueInputBuffer(inputBufferIndex, 0, length, presentationTimeUs, flags)

                val samplesInBuffer = length / (channelCount * 2) // 16-bit PCM: 2 bytes per sample per channel
                presentationTimeUs += (samplesInBuffer * 1_000_000L) / sampleRate

                if (atEnd) eosSubmitted = true
            }

            drainEncoder(codec, waitForEos = eosSubmitted)
        }
    }

    private fun drainEncoder(codec: MediaCodec, waitForEos: Boolean) {
        val timeoutUs = if (waitForEos) 10_000L else 0L
        var eosTryAgainCount = 0
        while (true) {
            val outputBufferIndex = codec.dequeueOutputBuffer(bufferInfo, timeoutUs)
            if (outputBufferIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!waitForEos || ++eosTryAgainCount >= MAX_EOS_POLL_RETRIES) {
                    break
                }
            } else if (outputBufferIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                // Ignore
            } else if (outputBufferIndex >= 0) {
                eosTryAgainCount = 0
                val outputBuffer = codec.getOutputBuffer(outputBufferIndex)
                if (outputBuffer != null && bufferInfo.size > 0) {
                    // BUFFER_FLAG_CODEC_CONFIG carries the FLAC STREAMINFO block on most devices.
                    // We write it as normal output unless writeHeader is false.
                    val chunk = ByteArray(bufferInfo.size)
                    outputBuffer.position(bufferInfo.offset)
                    outputBuffer.limit(bufferInfo.offset + bufferInfo.size)
                    outputBuffer.get(chunk)

                    if (!writeHeader && (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        codec.releaseOutputBuffer(outputBufferIndex, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            break
                        }
                        continue
                    }

                    processAndWriteChunk(chunk)
                }

                codec.releaseOutputBuffer(outputBufferIndex, false)

                if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    break
                }
            }
        }
    }

    companion object {
        private const val MAX_EOS_POLL_RETRIES = 10
    }

    internal fun processAndWriteChunk(chunk: ByteArray) {
        if (isFLACHeader(chunk, 0, chunk.size)) {
            if (!hasWrittenHeader) {
                outputStream.write(chunk)
                hasWrittenHeader = true
            } else {
                AppLogger.w("FlacEncoder", "Duplicate FLAC header detected, skipping")
            }
        } else {
            outputStream.write(chunk)
        }
    }

    fun stop() {
        val codec = mediaCodec ?: return
        encode(ByteArray(0), isEndOfStream = true)

        codec.stop()
        codec.release()
        mediaCodec = null
        isConfigured = false
        presentationTimeUs = 0L
    }
}
