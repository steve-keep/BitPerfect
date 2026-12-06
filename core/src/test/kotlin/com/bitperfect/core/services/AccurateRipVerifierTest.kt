package com.bitperfect.core.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AccurateRipVerifierTest {

    private val verifier = AccurateRipVerifier()

    @Test
    fun `parseAccurateRipResponse - empty input returns empty map`() {
        val result = verifier.parseAccurateRipResponse(ByteArray(0))
        assertTrue(result.isEmpty())
    }

    @Test
    fun `parseAccurateRipResponse - single disc entry, two tracks, V2 format`() {
        // Correct dBAR format for V2: 13-byte header + 2 × 9-byte track entries = 31 bytes
        val buffer = ByteBuffer.allocate(13 + 2 * 9).order(ByteOrder.LITTLE_ENDIAN)

        // Header (13 bytes)
        buffer.put(2.toByte())            // trackCount = 2
        buffer.putInt(0x11111111)         // discId1
        buffer.putInt(0x22222222)         // discId2
        buffer.putInt(0x99999999.toInt()) // cddb ← previously absent, caused the bug

        // Track 1 (9 bytes)
        buffer.put(5.toByte())            // confidence
        buffer.putInt(0xBBBBBBBB.toInt()) // primary track CRC (V1 or V2)
        buffer.putInt(0xAAAAAAAA.toInt()) // frame-450 offsetFindCrc

        // Track 2 (9 bytes)
        buffer.put(10.toByte())           // confidence
        buffer.putInt(0xDDDDDDDD.toInt()) // primary track CRC (V1 or V2)
        buffer.putInt(0xCCCCCCCC.toInt()) // frame-450 offsetFindCrc

        val result = verifier.parseAccurateRipResponse(buffer.array())

        assertEquals(1, result.size)
        val pressing = result[0]
        assertEquals(2, pressing.tracks.size)

        assertEquals(0xBBBBBBBBL, pressing.tracks[1]?.crcV1)
        assertEquals(0xBBBBBBBBL, pressing.tracks[1]?.crcV2)
        assertEquals(0xAAAAAAAAL, pressing.tracks[1]?.offsetCrc)
        assertEquals(5, pressing.tracks[1]?.confidence)

        assertEquals(0xDDDDDDDDL, pressing.tracks[2]?.crcV1)
        assertEquals(0xDDDDDDDDL, pressing.tracks[2]?.crcV2)
        assertEquals(0xCCCCCCCCL, pressing.tracks[2]?.offsetCrc)
        assertEquals(10, pressing.tracks[2]?.confidence)
    }

    @Test
    fun `parseAccurateRipResponse - V1 length disguised as V2 multiple`() {
        // A byte buffer that is valid as V1 (1 track) = 13 bytes header + 5 bytes track = 18 bytes.
        // Total length is 18, which is a multiple of 9 (9 bytes per track for V2).
        val buffer = ByteBuffer.allocate(18).order(ByteOrder.LITTLE_ENDIAN)

        // Header (13 bytes)
        buffer.put(1.toByte())            // trackCount = 1
        buffer.putInt(0x11111111)         // discId1
        buffer.putInt(0x22222222)         // discId2
        buffer.putInt(0x99999999.toInt()) // cddb

        // Track 1 (5 bytes)
        buffer.put(5.toByte())            // confidence
        buffer.putInt(0xAAAAAAAA.toInt()) // crcV1

        val result = verifier.parseAccurateRipResponse(buffer.array())

        assertEquals(1, result.size)
        assertEquals(1, result[0].tracks.size)

        // Assert it is parsed as V1 (crcV2 == null)
        assertNull(result[0].tracks[1]?.crcV2)
        assertEquals(0xAAAAAAAAL, result[0].tracks[1]?.crcV1)
    }

    @Test
    fun `parseAccurateRipResponse - legacy V1 format (5 bytes per track)`() {
        // Correct dBAR format: 13-byte header + 2 × 5-byte track entries = 23 bytes
        val buffer = ByteBuffer.allocate(13 + 2 * 5).order(ByteOrder.LITTLE_ENDIAN)

        // Header (13 bytes)
        buffer.put(2.toByte())            // trackCount = 2
        buffer.putInt(0x11111111)         // discId1
        buffer.putInt(0x22222222)         // discId2
        buffer.putInt(0x99999999.toInt()) // cddb

        // Track 1 (5 bytes)
        buffer.put(5.toByte())            // confidence
        buffer.putInt(0xAAAAAAAA.toInt()) // crcV1

        // Track 2 (5 bytes)
        buffer.put(10.toByte())           // confidence
        buffer.putInt(0xCCCCCCCC.toInt()) // crcV1

        val result = verifier.parseAccurateRipResponse(buffer.array())

        assertEquals(1, result.size)
        val pressing = result[0]
        assertEquals(2, pressing.tracks.size)

        assertEquals(0xAAAAAAAAL, pressing.tracks[1]?.crcV1)
        assertEquals(null, pressing.tracks[1]?.crcV2)
        assertEquals(5, pressing.tracks[1]?.confidence)

        assertEquals(0xCCCCCCCCL, pressing.tracks[2]?.crcV1)
        assertEquals(null, pressing.tracks[2]?.crcV2)
        assertEquals(10, pressing.tracks[2]?.confidence)
    }

    @Test
    fun `parseAccurateRipResponse - multiple disc entries`() {
        // Correct dBAR format: 2 × (13-byte header + 1 × 9-byte track entry) = 44 bytes
        val buffer = ByteBuffer.allocate((13 + 1 * 9) * 2).order(ByteOrder.LITTLE_ENDIAN)

        // Entry 1 header (13 bytes)
        buffer.put(1.toByte())            // trackCount = 1
        buffer.putInt(0x11111111)         // discId1
        buffer.putInt(0x22222222)         // discId2
        buffer.putInt(0xAAAAAAAA.toInt()) // cddb

        // Entry 1, track 1 (9 bytes)
        buffer.put(3.toByte())            // confidence
        buffer.putInt(0x22222222)         // primary track CRC
        buffer.putInt(0x11111111)         // frame-450 offsetFindCrc

        // Entry 2 header (13 bytes)
        buffer.put(1.toByte())            // trackCount = 1
        buffer.putInt(0x33333333)         // discId1
        buffer.putInt(0x44444444)         // discId2
        buffer.putInt(0xBBBBBBBB.toInt()) // cddb

        // Entry 2, track 1 (9 bytes)
        buffer.put(7.toByte())            // confidence
        buffer.putInt(0x44444444)         // primary track CRC
        buffer.putInt(0x33333333)         // frame-450 offsetFindCrc

        val result = verifier.parseAccurateRipResponse(buffer.array())

        assertEquals(2, result.size)     // two pressings

        assertEquals(0x11111111L, result[0].discId1)
        assertEquals(1, result[0].tracks.size)
        assertEquals(0x22222222L, result[0].tracks[1]?.crcV1)
        assertEquals(0x22222222L, result[0].tracks[1]?.crcV2)
        assertEquals(0x11111111L, result[0].tracks[1]?.offsetCrc)
        assertEquals(3, result[0].tracks[1]?.confidence)

        assertEquals(0x33333333L, result[1].discId1)
        assertEquals(1, result[1].tracks.size)
        assertEquals(0x44444444L, result[1].tracks[1]?.crcV1)
        assertEquals(0x44444444L, result[1].tracks[1]?.crcV2)
        assertEquals(0x33333333L, result[1].tracks[1]?.offsetCrc)
        assertEquals(7, result[1].tracks[1]?.confidence)
    }

    @Test
    fun `parseAccurateRipResponse - mixed V1 and V2 pressings preserve track CRCs and separate offsetFindCrc`() {
        // Reproduces dBAR files with V1 pressing (0x2C99FA81, offsetCrc=0x00325A12)
        // and V2 pressing (0xE3AF7FBA, offsetCrc=0x57615B7F)
        val buffer = ByteBuffer.allocate((13 + 1 * 9) * 2).order(ByteOrder.LITTLE_ENDIAN)

        // Pressing 1 (V1 submission)
        buffer.put(1.toByte())
        buffer.putInt(0x00185052)
        buffer.putInt(0x00F62B32)
        buffer.putInt(0xAA0D120D.toInt())
        buffer.put(12.toByte())
        buffer.putInt(0x2C99FA81)
        buffer.putInt(0x00325A12)

        // Pressing 2 (V2 submission)
        buffer.put(1.toByte())
        buffer.putInt(0x00185052)
        buffer.putInt(0x00F62B32)
        buffer.putInt(0xAA0D120D.toInt())
        buffer.put(8.toByte())
        buffer.putInt(0xE3AF7FBA.toInt())
        buffer.putInt(0x57615B7F)

        val result = verifier.parseAccurateRipResponse(buffer.array())
        assertEquals(2, result.size)
        assertEquals(0x2C99FA81L, result[0].tracks[1]?.crcV1)
        assertEquals(0x00325A12L, result[0].tracks[1]?.offsetCrc)
        assertEquals(0xE3AF7FBAL, result[1].tracks[1]?.crcV2)
        assertEquals(0x57615B7FL, result[1].tracks[1]?.offsetCrc)
    }

    @Test
    fun `parseAccurateRipResponse - truncated entry`() {
        // Header promises 3 tracks, but we only supply 2 tracks
        val buffer = ByteBuffer.allocate(13 + 2 * 5).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put(3.toByte()) // trackCount = 3
        buffer.putInt(0x11111111) // discId1
        buffer.putInt(0x22222222) // discId2
        buffer.putInt(0xCDCDCDCD.toInt()) // cddb

        // Track 1
        buffer.put(5.toByte())
        buffer.putInt(0xAAAAAAAA.toInt())

        // Track 2
        buffer.put(10.toByte())
        buffer.putInt(0xCCCCCCCC.toInt())

        val result = verifier.parseAccurateRipResponse(buffer.array())

        // Should break and return empty map
        assertTrue(result.isEmpty())
    }

    @Test
    fun `parseAccurateRipResponse - discId1 and discId2 read without corrupting buffer offsets`() {
        val buffer = ByteBuffer.allocate(13 + 1 * 5).order(ByteOrder.LITTLE_ENDIAN)
        // Header
        buffer.put(1.toByte()) // trackCount = 1
        buffer.putInt(0x12345678) // discId1
        buffer.putInt(0x87654321.toInt()) // discId2
        buffer.putInt(0xCDCDCDCD.toInt()) // cddb

        // Track 1
        buffer.put(5.toByte()) // confidence
        buffer.putInt(0xABCDEF01.toInt()) // crc

        val result = verifier.parseAccurateRipResponse(buffer.array())

        // If discId1, discId2, and CDDB were not read correctly, the buffer offset would be wrong
        // and we wouldn't get the correct track checksum.
        assertEquals(1, result.size)
        assertEquals(0xABCDEF01L, result[0].tracks[1]?.crcV1)
        assertEquals(5, result[0].tracks[1]?.confidence)
    }

    @Test
    fun `parseAccurateRipResponse - CDDB bytes do not appear in parsed CRC`() {
        // This test exists to prevent regression of the missing-CDDB-field bug.
        // The CDDB value is chosen so that if it bleeds into the CRC (as it did
        // before the fix), the assertion will fail visibly.
        //
        // Buggy behaviour: confidence=0x10 (CDDB byte 0), crc=0x2ACA097E (CDDB bytes + real conf)
        // Correct behaviour: confidence=0x2A (42), crc=<actual CRC value>
        //
        // We use CDDB = 0xCA097E10 and confidence = 0x2A to match the White Blood Cells
        // disc that exposed this bug.

        val realCrc = 0xDEADBEEFL
        val realConfidence = 0x2A  // 42

        val buffer = ByteBuffer.allocate(13 + 1 * 5).order(ByteOrder.LITTLE_ENDIAN)

        // Header
        buffer.put(1.toByte())            // trackCount = 1
        buffer.putInt(0x0017275a)         // discId1 (White Blood Cells)
        buffer.putInt(0x0116b7d7)         // discId2
        buffer.putInt(0xca097e10.toInt()) // cddb = 0xCA097E10

        // Track 1
        buffer.put(realConfidence.toByte())
        buffer.putInt(realCrc.toInt())

        val result = verifier.parseAccurateRipResponse(buffer.array())

        assertEquals(1, result.size)
        val pressing = result[0]
        val track1 = pressing.tracks[1]
        assertNotNull(track1)

        // The key assertions: real values, not CDDB-contaminated ones
        assertEquals(
            "CRC must be the real stored value, not bytes assembled from CDDB + confidence",
            realCrc, track1!!.crcV1
        )
        assertEquals(
            "Confidence must be the real stored value, not CDDB byte 0 (0x10)",
            realConfidence, track1.confidence
        )

        // Belt-and-suspenders: confirm the buggy value (0x2ACA097E) does NOT appear
        assertNotEquals(
            "Parsed CRC must not contain CDDB bytes — indicates missing CDDB consumption",
            0x2ACA097EL, track1.crcV1
        )
    }

    @Test
    fun `computeChecksumChunk - single chunk, all excluded, returns 0L`() {
        val samples = 588
        val pcmData = ByteArray(samples * 4) // 1 sector, 2352 bytes
        // Initialize with some data, should not matter since it's excluded
        for (i in pcmData.indices) {
            pcmData[i] = 1
        }

        val result = verifier.computeChecksumChunk(
            pcmData, 1, samples.toLong(),
            isFirstTrack = true, isLastTrack = true
        )

        assertEquals(0L, result.partialChecksum)
        assertEquals(samples.toLong() + 1, result.nextSamplePosition)
    }

    @Test
    fun `computeChecksumChunk - exclusion boundary 15 sectors`() {
        val sectors = 15
        val samples = sectors * 588L // 8820 samples
        val pcmData = ByteArray((samples * 4).toInt())

        // Fill PCM with 0x00000001 (little endian)
        for (i in 0 until (samples * 4).toInt() step 4) {
            pcmData[i] = 1
            pcmData[i+1] = 0
            pcmData[i+2] = 0
            pcmData[i+3] = 0
        }

        val result = verifier.computeChecksumChunk(
            pcmData, 1, samples,
            isFirstTrack = true, isLastTrack = true
        )

        // Expected partial sum: sum of i for i in 2941..5880 (first 2940 samples 1..2940 excluded)
        var expectedSum = 0L
        for (i in 2941L..5880L) {
            expectedSum += i * 1L
        }

        assertEquals(expectedSum, result.partialChecksum)
        assertEquals(samples + 1, result.nextSamplePosition)
    }

    @Test
    fun `computeChecksumChunk - multi-chunk consistency`() {
        val sectors = 20
        val totalSamples = sectors * 588L // 11760 samples
        val pcmData = ByteArray((totalSamples * 4).toInt())

        // Fill with some data
        for (i in pcmData.indices) {
            pcmData[i] = (i % 256).toByte()
        }

        // Single chunk calculation
        val singleResult = verifier.computeChecksumChunk(
            pcmData, 1, totalSamples,
            isFirstTrack = true, isLastTrack = true
        )

        // Split into 3 chunks
        val chunk1SizeSamples = 3000
        val chunk2SizeSamples = 4000
        val chunk3SizeSamples = totalSamples.toInt() - chunk1SizeSamples - chunk2SizeSamples

        val chunk1 = pcmData.copyOfRange(0, chunk1SizeSamples * 4)
        val chunk2 = pcmData.copyOfRange(chunk1SizeSamples * 4, (chunk1SizeSamples + chunk2SizeSamples) * 4)
        val chunk3 = pcmData.copyOfRange((chunk1SizeSamples + chunk2SizeSamples) * 4, pcmData.size)

        val result1 = verifier.computeChecksumChunk(chunk1, 1, totalSamples, isFirstTrack = true, isLastTrack = true)
        val result2 = verifier.computeChecksumChunk(chunk2, result1.nextSamplePosition, totalSamples, isFirstTrack = true, isLastTrack = true)
        val result3 = verifier.computeChecksumChunk(chunk3, result2.nextSamplePosition, totalSamples, isFirstTrack = true, isLastTrack = true)

        val multiChunkTotal = (result1.partialChecksum + result2.partialChecksum + result3.partialChecksum) and 0xFFFFFFFFL

        assertEquals(singleResult.partialChecksum, multiChunkTotal)
        assertEquals(singleResult.nextSamplePosition, result3.nextSamplePosition)
        assertEquals(totalSamples + 1, result3.nextSamplePosition)
    }

    @Test
    fun `finaliseChecksum - masks correctly`() {
        val input = 0x1_FFFF_FFFFL
        val expected = 0xFFFFFFFFL

        assertEquals(expected, verifier.finaliseChecksum(input))

        val input2 = -1L // All bits set
        val expected2 = 0xFFFFFFFFL
        assertEquals(expected2, verifier.finaliseChecksum(input2))
    }

    @Test
    fun `computeChecksumChunk - no overflow on full-length track`() {
        // Track 1 of White Blood Cells: 13901 sectors = 8,173,788 samples
        // Overflow would occur at ~157 sectors with a 64-bit Long accumulator.
        // Use 300 sectors (176,400 samples) — well past the overflow point.
        val sectors = 300
        val totalSamples = sectors * 588L
        // Fill PCM with 0xFFFFFFFF (max value) to maximise accumulator growth
        val pcmData = ByteArray(sectors * 2352) { 0xFF.toByte() }

        val result = verifier.computeChecksumChunk(
            pcmData, 1L, totalSamples,
            isFirstTrack = false, isLastTrack = false
        )

        // Key assertion: partialChecksum must be in 0..0xFFFFFFFF (32-bit range)
        // A Long overflow would produce a value outside this range or a negative value
        assertTrue(
            "partialChecksum overflowed 32 bits: ${result.partialChecksum}",
            result.partialChecksum in 0L..0xFFFFFFFFL
        )

        // Verify against Python reference for the same input:
        // sum((0xFFFFFFFF * i) & 0xFFFFFFFF for i in range(1, 176401)) & 0xFFFFFFFF
        // = 0x60a316f8  (pre-computed — include this assertion)
        assertEquals(0x60A316F8L, result.partialChecksum)
    }

    @Test
    fun `computeChecksumChunk - chunked and single-pass agree at overflow-triggering size`() {
        val sectors = 300
        val totalSamples = sectors * 588L
        val pcmData = ByteArray(sectors * 2352)
        // Fill with a non-trivial pattern
        for (i in pcmData.indices) pcmData[i] = (i * 31 + 7).toByte()

        // Single pass
        val single = verifier.computeChecksumChunk(pcmData, 1L, totalSamples)

        // Chunked (8 sectors per chunk, matching RipManager default)
        var accumulated = 0L
        var pos = 1L
        var offset = 0
        while (offset < pcmData.size) {
            val chunkBytes = minOf(8 * 2352, pcmData.size - offset)
            val chunk = pcmData.copyOfRange(offset, offset + chunkBytes)
            val r = verifier.computeChecksumChunk(chunk, pos, totalSamples)
            accumulated = (accumulated + r.partialChecksum) and 0xFFFFFFFFL
            pos = r.nextSamplePosition
            offset += chunkBytes
        }

        assertEquals(
            verifier.finaliseChecksum(single.partialChecksum),
            verifier.finaliseChecksum(accumulated)
        )
    }
}
