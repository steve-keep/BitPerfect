package com.bitperfect.app.ui.calibration

import com.bitperfect.app.usb.DriveSpeed
import com.bitperfect.core.services.AccurateRipVerifier
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class CalibrationAudioReaderTest {

    private fun buildDeterministicDiscPcm(totalSectors: Int, startLba: Int): ByteArray {
        val pcm = ByteArray(totalSectors * CALIBRATION_SECTOR_BYTES)
        for (s in 0 until totalSectors) {
            val lba = startLba + s
            if (lba <= 0) continue
            val sectorOffset = s * CALIBRATION_SECTOR_BYTES
            for (sample in 0 until CALIBRATION_SAMPLES_PER_SECTOR) {
                val g = lba * CALIBRATION_SAMPLES_PER_SECTOR + sample
                val left = ((g * 173 + 19) and 0xFFFF).toShort()
                val right = ((g * 311 + 7) and 0xFFFF).toShort()
                val idx = sectorOffset + sample * 4
                pcm[idx] = (left.toInt() and 0xFF).toByte()
                pcm[idx + 1] = ((left.toInt() ushr 8) and 0xFF).toByte()
                pcm[idx + 2] = (right.toInt() and 0xFF).toByte()
                pcm[idx + 3] = ((right.toInt() ushr 8) and 0xFF).toByte()
            }
        }
        return pcm
    }

    private fun sliceSectors(disc: ByteArray, discStartLba: Int, lba: Int, count: Int): ByteArray {
        val sectorOffset = lba - discStartLba
        val byteStart = sectorOffset * CALIBRATION_SECTOR_BYTES
        return disc.copyOfRange(byteStart, byteStart + count * CALIBRATION_SECTOR_BYTES)
    }

    @Test
    fun `readCalibrationPcmWithParanoia stitches chunks cleanly and sets 4x speed`() = runBlocking {
        val startLba = 15749
        val sectorsToRead = 42
        val expectedPcm = buildDeterministicDiscPcm(sectorsToRead, startLba)
        val speedsRequested = mutableListOf<DriveSpeed>()

        val result = readCalibrationPcmWithParanoia(
            readStartLba = startLba,
            sectorsToRead = sectorsToRead,
            setDriveSpeed = { speed ->
                speedsRequested.add(speed)
                true
            },
            readSectors = { lba, count -> sliceSectors(expectedPcm, startLba, lba, count) }
        )

        assertEquals(listOf(DriveSpeed.SPEED_4X), speedsRequested)
        assertArrayEquals(expectedPcm, result.pcm)
        assertTrue(result.overlapVerifications > 0)
        assertEquals(0, result.overlapFailures)
        assertFalse(result.speedReducedTo2x)
    }

    @Test
    fun `readCalibrationPcmWithParanoia recovers from transient chunk jitter`() = runBlocking {
        val startLba = 15749
        val sectorsToRead = 42
        val truePcm = buildDeterministicDiscPcm(sectorsToRead, startLba)
        val corruptedChunkCalls = mutableSetOf<Int>()

        val result = readCalibrationPcmWithParanoia(
            readStartLba = startLba,
            sectorsToRead = sectorsToRead,
            readSectors = { lba, count ->
                val clean = sliceSectors(truePcm, startLba, lba, count)
                // Inject 1-sample slip on the very first read at the second chunk boundary
                if (lba == startLba + 10 && corruptedChunkCalls.add(lba)) {
                    val shifted = clean.copyOf()
                    System.arraycopy(clean, 4, shifted, 0, clean.size - 4)
                    shifted
                } else {
                    clean
                }
            }
        )

        assertEquals(1, result.overlapFailures)
        assertFalse(result.speedReducedTo2x)
        assertArrayEquals(truePcm, result.pcm)
    }

    @Test
    fun `readCalibrationPcmWithParanoia drops speed to 2x on persistent overlap failure`() = runBlocking {
        val startLba = 500
        val sectorsToRead = 30
        val truePcm = buildDeterministicDiscPcm(sectorsToRead, startLba)
        val speeds = mutableListOf<DriveSpeed>()
        var readCallCount = 0

        val result = readCalibrationPcmWithParanoia(
            readStartLba = startLba,
            sectorsToRead = sectorsToRead,
            setDriveSpeed = { speed ->
                speeds.add(speed)
                true
            },
            readSectors = { lba, count ->
                readCallCount++
                val buf = sliceSectors(truePcm, startLba, lba, count)
                if (lba >= startLba + 10 && lba < startLba + 16) {
                    // Vary every reread byte so overlap/stability never converge -> persistent failure
                    buf[0] = (buf[0].toInt() xor (readCallCount and 0xFF)).toByte()
                    buf[1] = (buf[1].toInt() xor ((readCallCount + 17) and 0xFF)).toByte()
                }
                buf
            }
        )

        assertTrue(result.overlapFailures > 0)
        assertTrue(result.speedReducedTo2x)
        assertEquals(listOf(DriveSpeed.SPEED_4X, DriveSpeed.SPEED_2X), speeds)
    }

    @Test
    fun `readCalibrationPcmWithParanoia pads leading negative or zero LBAs with silence`() = runBlocking {
        val readStartLba = -3
        val sectorsToRead = 24
        val seenLbas = mutableListOf<Int>()
        val physicalDiscFromLba1 = buildDeterministicDiscPcm(sectorsToRead - 4, 1)

        val result = readCalibrationPcmWithParanoia(
            readStartLba = readStartLba,
            sectorsToRead = sectorsToRead,
            readSectors = { lba, count ->
                seenLbas.add(lba)
                sliceSectors(physicalDiscFromLba1, 1, lba, count)
            }
        )

        assertTrue("All physical reads must have LBA >= 1, saw $seenLbas", seenLbas.all { it >= 1 })
        // First 4 sectors (-3, -2, -1, 0) must be silence
        val leadingSilence = result.pcm.copyOfRange(0, 4 * CALIBRATION_SECTOR_BYTES)
        assertTrue(leadingSilence.all { it == 0.toByte() })
        // Remaining 20 sectors match physical sectors starting at LBA 1
        val tail = result.pcm.copyOfRange(4 * CALIBRATION_SECTOR_BYTES, result.pcm.size)
        assertArrayEquals(physicalDiscFromLba1, tail)
    }

    @Test(expected = IOException::class)
    fun `readCalibrationPcmWithParanoia throws IOException when readSectors returns null`() {
        runBlocking {
            readCalibrationPcmWithParanoia(
                readStartLba = 100,
                sectorsToRead = 20,
                readSectors = { _, _ -> null }
            )
        }
    }

    @Test(expected = IOException::class)
    fun `readCalibrationPcmWithParanoia throws IOException on incomplete short read`() {
        runBlocking {
            val full = buildDeterministicDiscPcm(20, 100)
            readCalibrationPcmWithParanoia(
                readStartLba = 100,
                sectorsToRead = 20,
                readSectors = { lba, _ ->
                    // Return only 2 sectors when 16 are requested
                    sliceSectors(full, 100, lba, 2)
                }
            )
        }
    }

    @Test
    fun `scanAccurateRipV1Offsets matches AccurateRipVerifier bit-for-bit across middle first and last tracks`() {
        val verifier = AccurateRipVerifier()
        val totalSectors = 25
        val actualPreSectors = 6
        val totalReadSectors = actualPreSectors + totalSectors + 6
        val fullPcm = buildDeterministicDiscPcm(totalReadSectors, startLba = 1000)

        data class TrackFlags(val isFirst: Boolean, val isLast: Boolean)
        val cases = listOf(
            TrackFlags(isFirst = false, isLast = false),
            TrackFlags(isFirst = true, isLast = false),
            TrackFlags(isFirst = false, isLast = true)
        )

        val testOffsets = listOf(-3000, -1500, -667, -1, 0, 1, 6, 48, 667, 1500, 3000)

        for ((isFirst, isLast) in cases) {
            for (targetOffset in testOffsets) {
                val startByte = actualPreSectors * CALIBRATION_SECTOR_BYTES + targetOffset * 4
                val slice = fullPcm.copyOfRange(startByte, startByte + totalSectors * CALIBRATION_SECTOR_BYTES)
                val expectedCrc = verifier.finaliseChecksum(
                    verifier.computeChecksumChunk(
                        pcmData = slice,
                        samplePosition = 1L,
                        totalSamples = totalSectors.toLong() * CALIBRATION_SAMPLES_PER_SECTOR,
                        isFirstTrack = isFirst,
                        isLastTrack = isLast
                    ).partialChecksum
                )

                val scan = scanAccurateRipV1Offsets(
                    fullPcm = fullPcm,
                    totalSectors = totalSectors,
                    actualPreSectors = actualPreSectors,
                    expectedV1Checksums = setOf(expectedCrc),
                    isFirstTrack = isFirst,
                    isLastTrack = isLast,
                    maxOffsetSamples = 3000
                )

                assertTrue(
                    "Expected targetOffset=$targetOffset (first=$isFirst, last=$isLast) in ${scan.matchingOffsets}",
                    targetOffset in scan.matchingOffsets
                )
            }
        }
    }

    @Test
    fun `scanAccurateRipV1Offsets recovers planted offset on pregap-limited Track 1`() {
        val verifier = AccurateRipVerifier()
        val totalSectors = 18
        val actualPreSectors = 2
        val totalReadSectors = actualPreSectors + totalSectors + 6
        val fullPcm = buildDeterministicDiscPcm(totalReadSectors, startLba = 148)

        val plantedOffset = -588 // 1 sector earlier
        val startByte = actualPreSectors * CALIBRATION_SECTOR_BYTES + plantedOffset * 4
        val slice = fullPcm.copyOfRange(startByte, startByte + totalSectors * CALIBRATION_SECTOR_BYTES)
        val expectedCrc = verifier.finaliseChecksum(
            verifier.computeChecksumChunk(
                pcmData = slice,
                samplePosition = 1L,
                totalSamples = totalSectors.toLong() * CALIBRATION_SAMPLES_PER_SECTOR,
                isFirstTrack = true,
                isLastTrack = false
            ).partialChecksum
        )

        val scan = scanAccurateRipV1Offsets(
            fullPcm = fullPcm,
            totalSectors = totalSectors,
            actualPreSectors = actualPreSectors,
            expectedV1Checksums = setOf(expectedCrc),
            isFirstTrack = true,
            isLastTrack = false,
            maxOffsetSamples = 3000
        )

        assertEquals(setOf(plantedOffset), scan.matchingOffsets)
    }

    @Test
    fun `readCalibrationPcmWithParanoia pads trailingSilenceSectors without reading past lead-out`() = runBlocking {
        val readStartLba = 100
        val totalPhysicalSectors = 26
        val trailingSilenceSectors = 6
        val totalRequestedBufferSectors = totalPhysicalSectors + trailingSilenceSectors
        val truePhysicalPcm = buildDeterministicDiscPcm(totalPhysicalSectors, readStartLba)
        val seenRanges = mutableListOf<Pair<Int, Int>>()

        val result = readCalibrationPcmWithParanoia(
            readStartLba = readStartLba,
            sectorsToRead = totalRequestedBufferSectors,
            trailingSilenceSectors = trailingSilenceSectors,
            readSectors = { lba, count ->
                seenRanges.add(lba to count)
                assertTrue(
                    "Read past physical end: lba=$lba count=$count",
                    lba + count <= readStartLba + totalPhysicalSectors
                )
                sliceSectors(truePhysicalPcm, readStartLba, lba, count)
            }
        )

        assertTrue(seenRanges.isNotEmpty())
        assertEquals(totalRequestedBufferSectors * CALIBRATION_SECTOR_BYTES, result.pcm.size)
        val readPart = result.pcm.copyOfRange(0, totalPhysicalSectors * CALIBRATION_SECTOR_BYTES)
        assertArrayEquals(truePhysicalPcm, readPart)
        val trailingPart = result.pcm.copyOfRange(totalPhysicalSectors * CALIBRATION_SECTOR_BYTES, result.pcm.size)
        assertTrue(trailingPart.all { it == 0.toByte() })
    }

    @Test
    fun `scanAccurateRipV2Offsets and concurrent scanner match ChecksumAccumulator across track flags and bands`() = runBlocking {
        val totalSectors = 22
        val actualPreSectors = 6
        val fullPcm = buildDeterministicDiscPcm(actualPreSectors + totalSectors + 6, startLba = 2000)

        fun expectedV2WithAccumulator(
            offsetSamples: Int,
            isFirst: Boolean,
            isLast: Boolean
        ): Long {
            val startByte = actualPreSectors * CALIBRATION_SECTOR_BYTES + offsetSamples * 4
            val slice = fullPcm.copyOfRange(startByte, startByte + totalSectors * CALIBRATION_SECTOR_BYTES)
            val acc = com.bitperfect.app.usb.ChecksumAccumulator(
                totalSamples = totalSectors.toLong() * CALIBRATION_SAMPLES_PER_SECTOR,
                isFirstTrack = isFirst,
                isLastTrack = isLast
            )
            acc.accumulate(slice)
            return acc.finalise().second
        }

        // Check middle, first, and last tracks with exhaustive V2 scanner + concurrent band 1/2/3 scanner
        val testCases = listOf(
            Triple(6, false, false),
            Triple(-6, true, false),
            Triple(48, false, true),
            Triple(667, false, false),
            Triple(-1800, false, false),
            Triple(1800, false, false)
        )

        for ((plantedOffset, isFirst, isLast) in testCases) {
            val expectedV2 = expectedV2WithAccumulator(plantedOffset, isFirst, isLast)

            val concurrentResult = scanAccurateRipV2OffsetsConcurrent(
                fullPcm = fullPcm,
                totalSectors = totalSectors,
                actualPreSectors = actualPreSectors,
                expectedV2Checksums = setOf(expectedV2),
                isFirstTrack = isFirst,
                isLastTrack = isLast,
                maxOffsetSamples = 2000
            )
            assertTrue(
                "Concurrent V2 scanner missed offset=$plantedOffset (first=$isFirst, last=$isLast): ${concurrentResult.matchingOffsets}",
                plantedOffset in concurrentResult.matchingOffsets
            )

            if (kotlin.math.abs(plantedOffset) <= 700) {
                val exhaustiveResult = scanAccurateRipV2Offsets(
                    fullPcm = fullPcm,
                    totalSectors = totalSectors,
                    actualPreSectors = actualPreSectors,
                    expectedV2Checksums = setOf(expectedV2),
                    isFirstTrack = isFirst,
                    isLastTrack = isLast,
                    maxOffsetSamples = 700
                )
                assertTrue(
                    "Exhaustive V2 scanner missed offset=$plantedOffset",
                    plantedOffset in exhaustiveResult.matchingOffsets
                )
            }
        }

        // Priority offset fast-path test (including > band1 range resolved cleanly)
        val priorityTarget = 1850
        val priorityExpected = expectedV2WithAccumulator(priorityTarget, false, false)
        val priorityResult = scanAccurateRipV2OffsetsConcurrent(
            fullPcm = fullPcm,
            totalSectors = totalSectors,
            actualPreSectors = actualPreSectors,
            expectedV2Checksums = setOf(priorityExpected),
            isFirstTrack = false,
            isLastTrack = false,
            maxOffsetSamples = 2000,
            priorityOffsets = listOf(priorityTarget, 6)
        )
        assertEquals(setOf(priorityTarget), priorityResult.matchingOffsets)
    }

    @Test
    fun `scanAccurateRipV2Offsets recovers planted offset when only V2 checksum exists`() {
        val totalSectors = 10
        val actualPreSectors = 6
        val fullPcm = buildDeterministicDiscPcm(actualPreSectors + totalSectors + 6, startLba = 2000)

        val plantedOffset = 48
        val startByte = actualPreSectors * CALIBRATION_SECTOR_BYTES + plantedOffset * 4
        val slice = fullPcm.copyOfRange(startByte, startByte + totalSectors * CALIBRATION_SECTOR_BYTES)

        // Compute V2 reference checksum
        var v2 = 0L
        val totalSamples = totalSectors.toLong() * CALIBRATION_SAMPLES_PER_SECTOR
        for (p in 1L..totalSamples) {
            val b = ((p - 1L) * 4L).toInt()
            val sVal = ((slice[b].toLong() and 0xFF) or
                ((slice[b + 1].toLong() and 0xFF) shl 8) or
                ((slice[b + 2].toLong() and 0xFF) shl 16) or
                ((slice[b + 3].toLong() and 0xFF) shl 24)) and 0xFFFFFFFFL
            val prod = sVal * p
            v2 = (v2 + (prod and 0xFFFFFFFFL) + ((prod ushr 32) and 0xFFFFFFFFL)) and 0xFFFFFFFFL
        }

        val scan = scanAccurateRipV2Offsets(
            fullPcm = fullPcm,
            totalSectors = totalSectors,
            actualPreSectors = actualPreSectors,
            expectedV2Checksums = setOf(v2),
            isFirstTrack = false,
            isLastTrack = false,
            maxOffsetSamples = 1200
        )

        assertEquals(setOf(plantedOffset), scan.matchingOffsets)
        assertTrue(scan.sampledChecksums.any { it.contains("[V2]") })
    }

    @Test
    fun `calibration debug report includes overlap and speed telemetry`() {
        val info = CalibrationDebugInfo(
            discId = "http://www.accuraterip.com/accuraterip/f/b/c/dBAR-008.bin",
            trackUsed = 2,
            arTrackNumber = 2,
            nativeTrackStart = 15905,
            normalisedReadStart = 15899,
            physicalReadStartLba = 15749,
            actualPreSectors = 6,
            sectorsToRead = 40029,
            totalSectors = 40017,
            expectedChecksums = listOf("0x2D1FDE08 (conf 200)"),
            sampledComputedChecksums = listOf("offset +0 → 0x2D1FDE08"),
            overlapVerifications = 4001,
            overlapFailures = 2,
            speedReducedTo2x = true
        )
        val report = CalibrationStepReport(
            stepNumber = 1,
            discId = info.discId,
            matchingOffsets = setOf(667),
            debugInfo = info
        )

        val shareText = info.toShareableText()
        assertTrue(shareText.contains("overlapVerifications: 4001"))
        assertTrue(shareText.contains("overlapFailures: 2"))
        assertTrue(shareText.contains("speedReducedTo2x: true"))

        val stepText = report.toShareableText()
        assertTrue(stepText.contains("overlapVerifications: 4001"))
        assertTrue(stepText.contains("overlapFailures:      2"))
        assertTrue(stepText.contains("speedReducedTo2x:     true"))
        assertTrue(stepText.contains("+667"))
    }
}
