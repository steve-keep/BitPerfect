package com.bitperfect.app.ui.calibration

import com.bitperfect.app.ripping.paranoia.MultiPassComparator
import com.bitperfect.app.ripping.paranoia.OverlapVerifier
import com.bitperfect.app.ripping.paranoia.RereadEngine
import com.bitperfect.app.ripping.paranoia.RereadExecutionResult
import com.bitperfect.app.ripping.paranoia.VerifiedChunk
import com.bitperfect.app.ripping.paranoia.strategy.FullChunkRecoveryStrategy
import com.bitperfect.app.ripping.paranoia.strategy.RecoveryContext
import com.bitperfect.app.usb.DriveSpeed
import com.bitperfect.core.utils.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

internal const val CALIBRATION_SECTOR_BYTES = 2352
internal const val CALIBRATION_SAMPLES_PER_SECTOR = 588
internal const val CALIBRATION_CHUNK_SIZE_SECTORS = 16
internal const val CALIBRATION_OVERLAP_SIZE_SECTORS = 6

data class CalibrationReadResult(
    val pcm: ByteArray,
    val overlapVerifications: Int,
    val overlapFailures: Int,
    val speedReducedTo2x: Boolean
)

internal data class CalibrationOffsetScanResult(
    val matchingOffsets: Set<Int>,
    val sampledChecksums: List<String>
)

/**
 * Reads a contiguous window of raw CDDA audio sectors using paranoia overlap verification,
 * full-chunk multi-pass reread recovery, and speed control so transient drive jitter or
 * chunk-boundary slips cannot silently corrupt any part of the calibration buffer.
 */
internal suspend fun readCalibrationPcmWithParanoia(
    readStartLba: Int,
    sectorsToRead: Int,
    chunkSize: Int = CALIBRATION_CHUNK_SIZE_SECTORS,
    overlapSize: Int = CALIBRATION_OVERLAP_SIZE_SECTORS,
    initialSpeed: DriveSpeed = DriveSpeed.SPEED_4X,
    trailingSilenceSectors: Int = 0,
    setDriveSpeed: (DriveSpeed) -> Boolean = { true },
    readSectors: (lba: Int, sectorCount: Int) -> ByteArray?,
    isCancelled: () -> Boolean = { false },
    onProgress: (Float) -> Unit = {}
): CalibrationReadResult {
    require(sectorsToRead >= 0) { "sectorsToRead must be non-negative" }
    require(trailingSilenceSectors in 0..sectorsToRead) { "trailingSilenceSectors must be within 0..sectorsToRead" }
    require(chunkSize > overlapSize) { "chunkSize must exceed overlapSize" }

    val fullPcm = ByteArray(sectorsToRead * CALIBRATION_SECTOR_BYTES)
    if (sectorsToRead == 0) {
        return CalibrationReadResult(fullPcm, 0, 0, false)
    }

    // Never issue SCSI READ CD at physical LBA <= 0 (e.g. Track 1 fallback on a 0-based drive);
    // pad leading LBA <= 0 headroom with digital silence just like RipManager.
    val readableWindowSectors = sectorsToRead - trailingSilenceSectors
    val silenceSectors = if (readStartLba < 1) minOf(1 - readStartLba, readableWindowSectors) else 0
    val physicalStartLba = readStartLba + silenceSectors
    val physicalSectorsToRead = readableWindowSectors - silenceSectors
    var writeOffsetBytes = silenceSectors * CALIBRATION_SECTOR_BYTES

    var currentSpeed = initialSpeed
    val initialSpeedOk = setDriveSpeed(currentSpeed)
    AppLogger.i("OffsetCalibration", "Calibration drive speed set to ${currentSpeed.name}: success=$initialSpeedOk")

    if (physicalSectorsToRead == 0) {
        onProgress(1f)
        return CalibrationReadResult(fullPcm, 0, 0, false)
    }

    val overlapVerifier = OverlapVerifier(overlapSizeSectors = overlapSize)
    val rereadEngine = RereadEngine(verifier = overlapVerifier, maxRereads = 6)
    val multiPassComparator = MultiPassComparator()
    val fullChunkStrategy = FullChunkRecoveryStrategy()

    var sectorsRead = 0
    var pendingChunk: VerifiedChunk? = null
    var lastProgressMs = 0L
    var overlapVerifications = 0
    var overlapFailures = 0
    var speedReducedTo2x = false

    while (sectorsRead < physicalSectorsToRead && !isCancelled()) {
        val sectorsToRequest = minOf(chunkSize, physicalSectorsToRead - sectorsRead)
        val currentLba = physicalStartLba + sectorsRead
        val pcmData = readSectors(currentLba, sectorsToRequest)
            ?: throw IOException("Failed to read audio data at LBA $currentLba")

        val sectorsActuallyRead = pcmData.size / CALIBRATION_SECTOR_BYTES
        if (sectorsActuallyRead < sectorsToRequest || pcmData.size % CALIBRATION_SECTOR_BYTES != 0) {
            throw IOException("Short or invalid read at LBA $currentLba: got ${pcmData.size} bytes for $sectorsToRequest sectors")
        }

        var currentChunk = VerifiedChunk(
            startLba = currentLba,
            endLba = currentLba + sectorsActuallyRead,
            pcm = pcmData,
            overlapHead = overlapVerifier.extractOverlapHead(pcmData),
            overlapTail = overlapVerifier.extractOverlapTail(pcmData),
            rereadCount = 0
        )

        if (pendingChunk != null) {
            val pChunk = pendingChunk!!
            val match = overlapVerifier.verifyOverlap(pChunk.overlapTail, currentChunk.overlapHead)
            overlapVerifications++

            if (!match) {
                overlapFailures++
                AppLogger.w(
                    "OffsetCalibration",
                    "overlap_mismatch lba=${currentChunk.startLba} overlapStartLba=${pChunk.endLba - overlapSize}"
                )

                val candidateOverlaps = mutableListOf(currentChunk.overlapHead)
                val readChunkLambda: suspend (Int, Int) -> VerifiedChunk? = { lba, count ->
                    val rereadPcm = readSectors(lba, count)
                    if (rereadPcm != null && rereadPcm.size == count * CALIBRATION_SECTOR_BYTES) {
                        VerifiedChunk(
                            startLba = lba,
                            endLba = lba + count,
                            pcm = rereadPcm,
                            overlapHead = overlapVerifier.extractOverlapHead(rereadPcm),
                            overlapTail = overlapVerifier.extractOverlapTail(rereadPcm),
                            rereadCount = 0
                        )
                    } else {
                        null
                    }
                }

                var recoveryResult = rereadEngine.executeAttempts(
                    context = RecoveryContext(
                        trackNumber = 0,
                        chunkStartLba = currentChunk.startLba,
                        chunkEndLba = currentChunk.endLba,
                        rereadAttempt = 0,
                        candidateHistory = multiPassComparator.analyze(candidateOverlaps),
                        driftEvent = null,
                        previousConfidence = com.bitperfect.app.ripping.paranoia.RipConfidence.HIGH
                    ),
                    strategy = fullChunkStrategy,
                    previousVerifiedChunk = pChunk,
                    failedChunk = currentChunk,
                    candidateOverlaps = candidateOverlaps,
                    readChunk = readChunkLambda
                )

                if (recoveryResult is RereadExecutionResult.Failed && currentSpeed != DriveSpeed.SPEED_2X) {
                    val ok = setDriveSpeed(DriveSpeed.SPEED_2X)
                    AppLogger.w(
                        "OffsetCalibration",
                        "Persistent overlap mismatch at lba=${currentChunk.startLba}; reduced speed to 2x (success=$ok)"
                    )
                    currentSpeed = DriveSpeed.SPEED_2X
                    speedReducedTo2x = true

                    recoveryResult = rereadEngine.executeAttempts(
                        context = RecoveryContext(
                            trackNumber = 0,
                            chunkStartLba = currentChunk.startLba,
                            chunkEndLba = currentChunk.endLba,
                            rereadAttempt = 0,
                            candidateHistory = multiPassComparator.analyze(candidateOverlaps),
                            driftEvent = null,
                            previousConfidence = com.bitperfect.app.ripping.paranoia.RipConfidence.MEDIUM
                        ),
                        strategy = fullChunkStrategy,
                        previousVerifiedChunk = pChunk,
                        failedChunk = recoveryResult.chunk,
                        candidateOverlaps = candidateOverlaps,
                        readChunk = readChunkLambda
                    )
                }

                currentChunk = when (recoveryResult) {
                    is RereadExecutionResult.Recovered -> recoveryResult.chunk
                    is RereadExecutionResult.Failed -> recoveryResult.chunk
                }
            }

            val committed = overlapVerifier.commitVerifiedAudio(pChunk, isFinal = false)
            if (committed.isNotEmpty()) {
                val copyLen = minOf(committed.size, readableWindowSectors * CALIBRATION_SECTOR_BYTES - writeOffsetBytes)
                System.arraycopy(committed, 0, fullPcm, writeOffsetBytes, copyLen)
                writeOffsetBytes += copyLen
            }
        }

        pendingChunk = currentChunk

        val chunkSectors = currentChunk.pcm.size / CALIBRATION_SECTOR_BYTES
        val dynamicAdvance = maxOf(0, chunkSectors - overlapSize)
        val reachedEnd = (currentChunk.endLba - physicalStartLba) >= physicalSectorsToRead
        val isFinalChunk = reachedEnd ||
            (sectorsRead + dynamicAdvance) >= physicalSectorsToRead ||
            dynamicAdvance == 0

        if (isFinalChunk) {
            val finalCommitted = overlapVerifier.commitVerifiedAudio(pendingChunk!!, isFinal = true)
            if (finalCommitted.isNotEmpty()) {
                val copyLen = minOf(finalCommitted.size, readableWindowSectors * CALIBRATION_SECTOR_BYTES - writeOffsetBytes)
                System.arraycopy(finalCommitted, 0, fullPcm, writeOffsetBytes, copyLen)
                writeOffsetBytes += copyLen
            }
            pendingChunk = null
            sectorsRead += sectorsActuallyRead
        } else {
            sectorsRead += dynamicAdvance
        }

        val now = System.currentTimeMillis()
        if (now - lastProgressMs >= 100L || sectorsRead >= physicalSectorsToRead) {
            lastProgressMs = now
            onProgress(((sectorsRead + silenceSectors).toFloat() / physicalSectorsToRead.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f))
        }
    }

    if (isCancelled()) {
        throw CancellationException("Calibration read cancelled")
    }

    val expectedBytesWritten = readableWindowSectors * CALIBRATION_SECTOR_BYTES
    if (writeOffsetBytes != expectedBytesWritten) {
        throw IOException("Incomplete calibration read: got $writeOffsetBytes of $expectedBytesWritten bytes")
    }

    return CalibrationReadResult(
        pcm = fullPcm,
        overlapVerifications = overlapVerifications,
        overlapFailures = overlapFailures,
        speedReducedTo2x = speedReducedTo2x
    )
}

/**
 * Exact O(N + R) sliding-window AccurateRip v1 checksum scan across
 * `[-maxOffsetSamples .. +maxOffsetSamples]` without per-offset array copies.
 *
 * Produces the bit-exact checksum that [com.bitperfect.core.services.AccurateRipVerifier]
 * computes for every valid offset.
 */
internal fun scanAccurateRipV1Offsets(
    fullPcm: ByteArray,
    totalSectors: Int,
    actualPreSectors: Int,
    expectedV1Checksums: Set<Long>,
    isFirstTrack: Boolean,
    isLastTrack: Boolean,
    maxOffsetSamples: Int = 3000,
    isActive: () -> Boolean = { true },
    onProgress: (offset: Int, fraction: Float) -> Unit = { _, _ -> }
): CalibrationOffsetScanResult {
    val totalSamples = totalSectors.toLong() * CALIBRATION_SAMPLES_PER_SECTOR.toLong()
    val totalBufferSamples = (fullPcm.size / 4).toLong()
    val skipStart = if (isFirstTrack) 2940L else 0L
    val skipEnd = if (isLastTrack) 2940L else 0L
    val a = skipStart + 1L
    val b = totalSamples - skipEnd

    val matchingOffsets = mutableSetOf<Int>()
    val sampledChecksums = mutableListOf<String>()

    var initialized = false
    var prevStartSample = -1L
    var c = 0u
    var w = 0u
    var lastUpdateMs = System.currentTimeMillis()

    for (offset in -maxOffsetSamples..maxOffsetSamples) {
        if (!isActive()) break

        val requiredPreSectors = (-offset + 587) / 588
        if (offset < 0 && requiredPreSectors > actualPreSectors) continue

        val startSample = actualPreSectors.toLong() * CALIBRATION_SAMPLES_PER_SECTOR.toLong() + offset.toLong()
        if (startSample < 0L || startSample + totalSamples > totalBufferSamples) continue

        val now = System.currentTimeMillis()
        if (now - lastUpdateMs > 100L) {
            onProgress(offset, (offset + maxOffsetSamples) / (2f * maxOffsetSamples))
            lastUpdateMs = now
        }

        val checksum: Long = if (b < a) {
            0L
        } else if (!initialized || prevStartSample + 1L != startSample) {
            var newC = 0u
            var newW = 0u
            var p = a
            while (p <= b) {
                val sampleIdx = (startSample + p - 1L).toInt()
                val sVal = readUInt32LE(fullPcm, sampleIdx)
                newC += p.toUInt() * sVal
                newW += sVal
                p++
            }
            c = newC
            w = newW
            initialized = true
            c.toLong() and 0xFFFFFFFFL
        } else {
            val sOut = readUInt32LE(fullPcm, (prevStartSample + a - 1L).toInt())
            val sIn = readUInt32LE(fullPcm, (prevStartSample + b).toInt())
            c = c - w - ((a - 1L).toUInt() * sOut) + (b.toUInt() * sIn)
            w = w - sOut + sIn
            c.toLong() and 0xFFFFFFFFL
        }

        prevStartSample = startSample

        if (offset % 100 == 0) {
            val sign = if (offset >= 0) "+" else ""
            sampledChecksums.add("offset $sign$offset → 0x${checksum.toString(16).uppercase().padStart(8, '0')}")
        }

        if (checksum in expectedV1Checksums) {
            matchingOffsets.add(offset)
        }
    }

    return CalibrationOffsetScanResult(
        matchingOffsets = matchingOffsets,
        sampledChecksums = sampledChecksums
    )
}

internal fun isOffsetInBufferBounds(
    offset: Int,
    actualPreSectors: Int,
    totalSamples: Long,
    totalBufferSamples: Long
): Boolean {
    val requiredPreSectors = (-offset + 587) / 588
    if (offset < 0 && requiredPreSectors > actualPreSectors) return false
    val startSample = actualPreSectors.toLong() * CALIBRATION_SAMPLES_PER_SECTOR.toLong() + offset.toLong()
    return startSample >= 0L && startSample + totalSamples <= totalBufferSamples
}

/**
 * Computes AccurateRip V2 checksums for a contiguous range of valid offsets `[minOffset..maxOffset]`
 * using L1-cache-sized pre-decoded Long tiles so every sample byte-decode is shared across
 * the whole batch. Returns a map of `offset -> v2Checksum`.
 */
internal fun computeAccurateRipV2Batch(
    fullPcm: ByteArray,
    totalSectors: Int,
    actualPreSectors: Int,
    minOffset: Int,
    maxOffset: Int,
    isFirstTrack: Boolean,
    isLastTrack: Boolean,
    isActive: () -> Boolean = { true }
): Map<Int, Long> {
    if (minOffset > maxOffset) return emptyMap()

    val totalSamples = totalSectors.toLong() * CALIBRATION_SAMPLES_PER_SECTOR.toLong()
    val totalBufferSamples = (fullPcm.size / 4).toLong()
    val validOffsets = (minOffset..maxOffset).filter {
        isOffsetInBufferBounds(it, actualPreSectors, totalSamples, totalBufferSamples)
    }
    if (validOffsets.isEmpty()) return emptyMap()

    val skipStart = if (isFirstTrack) 2940L else 0L
    val skipEnd = if (isLastTrack) 2940L else 0L
    val a = skipStart + 1L
    val b = totalSamples - skipEnd

    val count = validOffsets.size
    val sums = LongArray(count)
    if (b >= a) {
        val batchMin = validOffsets.first()
        val batchMax = validOffsets.last()
        val span = batchMax - batchMin
        val tileSamples = 4096
        val tile = LongArray(tileSamples + span)
        val baseSample = actualPreSectors.toLong() * CALIBRATION_SAMPLES_PER_SECTOR.toLong()

        var pStart = a
        while (pStart <= b) {
            if (!isActive()) break
            val pEnd = minOf(b, pStart + tileSamples - 1L)
            val tileLen = (pEnd - pStart + 1L).toInt()
            val decodeLen = tileLen + span
            val tileBaseSampleIdx = (baseSample + batchMin.toLong() + pStart - 1L).toInt()

            var byteIdx = tileBaseSampleIdx shl 2
            var d = 0
            while (d < decodeLen) {
                val v = ((fullPcm[byteIdx].toLong() and 0xFFL) or
                    ((fullPcm[byteIdx + 1].toLong() and 0xFFL) shl 8) or
                    ((fullPcm[byteIdx + 2].toLong() and 0xFFL) shl 16) or
                    ((fullPcm[byteIdx + 3].toLong() and 0xFFL) shl 24))
                tile[d] = v
                byteIdx += 4
                d++
            }

            for (k in 0 until count) {
                val shift = validOffsets[k] - batchMin
                var acc = sums[k]
                var i = 0
                while (i < tileLen) {
                    val prod = tile[i + shift] * (pStart + i.toLong())
                    acc = (acc + (prod and 0xFFFFFFFFL) + ((prod ushr 32) and 0xFFFFFFFFL)) and 0xFFFFFFFFL
                    i++
                }
                sums[k] = acc
            }

            pStart = pEnd + 1L
        }
    }

    val result = LinkedHashMap<Int, Long>(count)
    for (k in 0 until count) {
        result[validOffsets[k]] = sums[k] and 0xFFFFFFFFL
    }
    return result
}

/**
 * Exhaustive tiled AccurateRip v2 offset scanner across `[-maxOffsetSamples..+maxOffsetSamples]`.
 */
internal fun scanAccurateRipV2Offsets(
    fullPcm: ByteArray,
    totalSectors: Int,
    actualPreSectors: Int,
    expectedV2Checksums: Set<Long>,
    isFirstTrack: Boolean,
    isLastTrack: Boolean,
    maxOffsetSamples: Int = 3000,
    isActive: () -> Boolean = { true },
    onProgress: (offset: Int, fraction: Float) -> Unit = { _, _ -> }
): CalibrationOffsetScanResult {
    val matchingOffsets = mutableSetOf<Int>()
    val sampledChecksums = mutableListOf<String>()
    var lastUpdateMs = System.currentTimeMillis()
    val batchWidth = 32
    val totalRange = (2 * maxOffsetSamples).coerceAtLeast(1)

    var start = -maxOffsetSamples
    while (start <= maxOffsetSamples && isActive()) {
        val end = minOf(maxOffsetSamples, start + batchWidth - 1)
        val batchResults = computeAccurateRipV2Batch(
            fullPcm = fullPcm,
            totalSectors = totalSectors,
            actualPreSectors = actualPreSectors,
            minOffset = start,
            maxOffset = end,
            isFirstTrack = isFirstTrack,
            isLastTrack = isLastTrack,
            isActive = isActive
        )

        val now = System.currentTimeMillis()
        if (now - lastUpdateMs > 100L) {
            onProgress(start, (start + maxOffsetSamples).toFloat() / totalRange.toFloat())
            lastUpdateMs = now
        }

        for ((offset, checksum) in batchResults) {
            if (offset % 100 == 0) {
                val sign = if (offset >= 0) "+" else ""
                sampledChecksums.add("offset $sign$offset → 0x${checksum.toString(16).uppercase().padStart(8, '0')} [V2]")
            }
            if (checksum in expectedV2Checksums) {
                matchingOffsets.add(offset)
            }
        }

        start = end + 1
    }

    return CalibrationOffsetScanResult(
        matchingOffsets = matchingOffsets,
        sampledChecksums = sampledChecksums
    )
}

/**
 * High-speed concurrent AccurateRip v2 offset scanner for production calibration.
 *
 * Checks [priorityOffsets] (e.g. candidate offsets from earlier calibration steps) first,
 * then searches outward from `0` in concentric bands (`±150`, `±1500`, `±maxOffsetSamples`)
 * across worker coroutines. Stops as soon as a band finds at least one match so typical
 * drives (e.g. +6, +48, +102, +667) resolve in ~0.1–5s instead of scanning all 6,001 offsets.
 */
internal suspend fun scanAccurateRipV2OffsetsConcurrent(
    fullPcm: ByteArray,
    totalSectors: Int,
    actualPreSectors: Int,
    expectedV2Checksums: Set<Long>,
    isFirstTrack: Boolean,
    isLastTrack: Boolean,
    maxOffsetSamples: Int = 3000,
    priorityOffsets: Collection<Int> = emptyList(),
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    isActive: () -> Boolean = { true },
    onProgress: (offset: Int, fraction: Float) -> Unit = { _, _ -> }
): CalibrationOffsetScanResult = withContext(dispatcher) {
    val totalSamples = totalSectors.toLong() * CALIBRATION_SAMPLES_PER_SECTOR.toLong()
    val totalBufferSamples = (fullPcm.size / 4).toLong()
    val matchingOffsets = java.util.Collections.synchronizedSet(mutableSetOf<Int>())
    val sampledMap = java.util.concurrent.ConcurrentHashMap<Int, Long>()
    val checkedOffsets = java.util.Collections.synchronizedSet(mutableSetOf<Int>())

    suspend fun scanContiguousRangeList(ranges: List<IntRange>, progressBase: Float, progressSpan: Float) {
        val batchWidth = 24
        val batches = mutableListOf<IntRange>()
        for (r in ranges) {
            val clampedStart = maxOf(-maxOffsetSamples, r.first)
            val clampedEnd = minOf(maxOffsetSamples, r.last)
            if (clampedStart > clampedEnd) continue
            var s = clampedStart
            while (s <= clampedEnd) {
                val e = minOf(clampedEnd, s + batchWidth - 1)
                batches.add(s..e)
                s = e + 1
            }
        }
        if (batches.isEmpty()) return

        val workers = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
        val nextBatchIdx = java.util.concurrent.atomic.AtomicInteger(0)
        val completedBatches = java.util.concurrent.atomic.AtomicInteger(0)
        val lastProgressMs = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())

        coroutineScope {
            val jobs = List(workers) {
                launch {
                    while (isActive()) {
                        val idx = nextBatchIdx.getAndIncrement()
                        if (idx >= batches.size) break
                        val batch = batches[idx]
                        val res = computeAccurateRipV2Batch(
                            fullPcm = fullPcm,
                            totalSectors = totalSectors,
                            actualPreSectors = actualPreSectors,
                            minOffset = batch.first,
                            maxOffset = batch.last,
                            isFirstTrack = isFirstTrack,
                            isLastTrack = isLastTrack,
                            isActive = isActive
                        )
                        for ((offset, crc) in res) {
                            checkedOffsets.add(offset)
                            if (offset % 100 == 0) sampledMap[offset] = crc
                            if (crc in expectedV2Checksums) {
                                matchingOffsets.add(offset)
                            }
                        }
                        val done = completedBatches.incrementAndGet()
                        val now = System.currentTimeMillis()
                        val prev = lastProgressMs.get()
                        if (now - prev > 120L && lastProgressMs.compareAndSet(prev, now)) {
                            onProgress(batch.first, progressBase + progressSpan * (done.toFloat() / batches.size.toFloat()))
                        }
                    }
                }
            }
            jobs.forEach { it.join() }
        }
    }

    // 1. Check priority offsets from previous steps first (nearly instant)
    val validPrior = priorityOffsets
        .filter { it in -maxOffsetSamples..maxOffsetSamples }
        .filter { isOffsetInBufferBounds(it, actualPreSectors, totalSamples, totalBufferSamples) }
        .distinct()
    if (validPrior.isNotEmpty() && isActive()) {
        for (off in validPrior) {
            if (!isActive()) break
            val res = computeAccurateRipV2Batch(
                fullPcm = fullPcm,
                totalSectors = totalSectors,
                actualPreSectors = actualPreSectors,
                minOffset = off,
                maxOffset = off,
                isFirstTrack = isFirstTrack,
                isLastTrack = isLastTrack,
                isActive = isActive
            )
            res[off]?.let { crc ->
                checkedOffsets.add(off)
                if (off % 100 == 0) sampledMap[off] = crc
                if (crc in expectedV2Checksums) matchingOffsets.add(off)
            }
        }
        if (matchingOffsets.isNotEmpty()) {
            onProgress(matchingOffsets.first(), 1f)
            val sampled = sampledMap.entries.sortedBy { it.key }.map { (o, c) ->
                val sign = if (o >= 0) "+" else ""
                "offset $sign$o → 0x${c.toString(16).uppercase().padStart(8, '0')} [V2]"
            }
            return@withContext CalibrationOffsetScanResult(matchingOffsets.toSet(), sampled)
        }
    }

    // 2. Concentric bands around 0
    val band1Limit = minOf(150, maxOffsetSamples)
    scanContiguousRangeList(listOf(-band1Limit..band1Limit), 0.0f, 0.2f)

    if (matchingOffsets.isEmpty() && maxOffsetSamples > band1Limit && isActive()) {
        val band2Limit = minOf(1500, maxOffsetSamples)
        scanContiguousRangeList(
            listOf(-band2Limit..-(band1Limit + 1), (band1Limit + 1)..band2Limit),
            0.2f,
            0.4f
        )
    }

    if (matchingOffsets.isEmpty() && maxOffsetSamples > 1500 && isActive()) {
        scanContiguousRangeList(
            listOf(-maxOffsetSamples..-1501, 1501..maxOffsetSamples),
            0.6f,
            0.4f
        )
    }

    val sampled = sampledMap.entries.sortedBy { it.key }.map { (o, c) ->
        val sign = if (o >= 0) "+" else ""
        "offset $sign$o → 0x${c.toString(16).uppercase().padStart(8, '0')} [V2]"
    }
    CalibrationOffsetScanResult(matchingOffsets.toSet(), sampled)
}

private fun readUInt32LE(pcm: ByteArray, sampleIndex: Int): UInt {
    val b = sampleIndex shl 2
    val v = (pcm[b].toInt() and 0xFF) or
        ((pcm[b + 1].toInt() and 0xFF) shl 8) or
        ((pcm[b + 2].toInt() and 0xFF) shl 16) or
        ((pcm[b + 3].toInt() and 0xFF) shl 24)
    return v.toUInt()
}
