package com.bitperfect.app.usb

import androidx.test.core.app.ApplicationProvider
import com.bitperfect.core.services.AccurateRipDiscPressing
import com.bitperfect.core.services.AccurateRipTrackMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VerifyTrackTest {

    private fun mockRipManager() = RipManager(
        context = ApplicationProvider.getApplicationContext(),
        outputFolderUriString = "",
        toc = com.bitperfect.core.models.DiscToc(emptyList(), 0, 0),
        metadata = com.bitperfect.core.models.DiscMetadata("", "", emptyList(), mbReleaseId = ""),
        expectedChecksums = emptyList(),
        artworkBytes = null,
        driveVendor = "",
        driveProduct = "",
        initialTracks = emptyList()
    )

    private fun makePressing(crcV1: Long?, crcV2: Long?, confidence: Int): AccurateRipDiscPressing {
        return AccurateRipDiscPressing(
            discId1 = 1L,
            discId2 = 2L,
            tracks = mapOf(1 to AccurateRipTrackMetadata(crcV1 ?: 0L, crcV2, confidence))
        )
    }

    @Test
    fun verifyTrack_v1Match_returnsSuccess() {
        val pressing = makePressing(crcV1 = 0xABCD1234L, crcV2 = null, confidence = 5)
        val expectedChecksums = listOf(pressing)
        val candidates = expectedChecksums.toMutableSet()

        val ripManager = mockRipManager()
        val result = ripManager.verifyTrack(
            trackNumber = 1,
            checksumV1 = 0xABCD1234L,
            checksumV2 = 0L,
            activePressingCandidates = candidates,
            expectedChecksums = expectedChecksums
        )

        assertEquals(RipStatus.SUCCESS, result.finalStatus)
        assertEquals(1, result.matchedVersion)
        assertEquals(5, result.matchedConfidence)
    }

    @Test
    fun verifyTrack_v2Match_returnsSuccessV2() {
        val pressing = makePressing(crcV1 = null, crcV2 = 0xDEADBEEFL, confidence = 10)
        val expectedChecksums = listOf(pressing)
        val candidates = expectedChecksums.toMutableSet()

        val ripManager = mockRipManager()
        val result = ripManager.verifyTrack(
            trackNumber = 1,
            checksumV1 = 0L,
            checksumV2 = 0xDEADBEEFL,
            activePressingCandidates = candidates,
            expectedChecksums = expectedChecksums
        )

        assertEquals(RipStatus.SUCCESS, result.finalStatus)
        assertEquals(2, result.matchedVersion)
    }

    @Test
    fun verifyTrack_mismatch_returnsWarning() {
        val pressing = makePressing(crcV1 = 0x11111111L, crcV2 = null, confidence = 5)
        val expectedChecksums = listOf(pressing)
        val candidates = expectedChecksums.toMutableSet()

        val ripManager = mockRipManager()
        val result = ripManager.verifyTrack(
            trackNumber = 1,
            checksumV1 = 0x22222222L,
            checksumV2 = 0L,
            activePressingCandidates = candidates,
            expectedChecksums = expectedChecksums
        )

        assertEquals(RipStatus.WARNING, result.finalStatus)
        assertNull(result.matchedVersion)
        assertEquals(listOf(0x11111111L), result.allExpectedV1)
    }

    @Test
    fun verifyTrack_noExpectedChecksums_returnsUnverified() {
        val expectedChecksums = emptyList<AccurateRipDiscPressing>()
        val candidates = expectedChecksums.toMutableSet()

        val ripManager = mockRipManager()
        val result = ripManager.verifyTrack(
            trackNumber = 1,
            checksumV1 = 0L,
            checksumV2 = 0L,
            activePressingCandidates = candidates,
            expectedChecksums = expectedChecksums
        )

        assertEquals(RipStatus.UNVERIFIED, result.finalStatus)
    }

    @Test
    fun verifyTrack_candidateElimination_mutatesSet() {
        val pressingA = makePressing(crcV1 = 0xABCD1234L, crcV2 = null, confidence = 5)
        val pressingB = makePressing(crcV1 = 0x11111111L, crcV2 = null, confidence = 10)
        val expectedChecksums = listOf(pressingA, pressingB)
        val candidates = expectedChecksums.toMutableSet()

        val ripManager = mockRipManager()
        val result = ripManager.verifyTrack(
            trackNumber = 1,
            checksumV1 = 0xABCD1234L,
            checksumV2 = 0L,
            activePressingCandidates = candidates,
            expectedChecksums = expectedChecksums
        )

        assertEquals(1, candidates.size)
        assertTrue(candidates.contains(pressingA))
    }

    @Test
    fun verifyTrack_multiplePressings_picksHighestConfidence() {
        val pressingA = makePressing(crcV1 = 0xABCD1234L, crcV2 = null, confidence = 12)
        val pressingB = makePressing(crcV1 = 0xABCD1234L, crcV2 = null, confidence = 35)
        val expectedChecksums = listOf(pressingA, pressingB)
        val candidates = expectedChecksums.toMutableSet()

        val ripManager = mockRipManager()
        val result = ripManager.verifyTrack(
            trackNumber = 1,
            checksumV1 = 0xABCD1234L,
            checksumV2 = 0L,
            activePressingCandidates = candidates,
            expectedChecksums = expectedChecksums
        )

        assertEquals(35, result.matchedConfidence)
    }

    @Test
    fun verifyTrack_mixedV1AndV2PressingsAcrossTracks_verifiesTrack1AndTrack2() {
        // Parse a real 2-track, 3-pressing 9-byte dBAR response where:
        // Pressing 0 holds V1 CRCs (0x2C99FA81 on T1, 0xAB8464C7 on T2) + offsetCrc
        // Pressing 1 holds V2 CRCs on T1 (0xE3AF7FBA) and different T2
        // Pressing 2 holds another V2 pressing (0xE4E031EE on T1)
        val buffer = java.nio.ByteBuffer.allocate((13 + 2 * 9) * 3)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN)

        fun writePressing(t1Crc: Int, t1Offset: Int, t2Crc: Int, t2Offset: Int, conf: Int) {
            buffer.put(2.toByte())
            buffer.putInt(0x00185052)
            buffer.putInt(0x00F62B32)
            buffer.putInt(0xAA0D120D.toInt())
            buffer.put(conf.toByte()); buffer.putInt(t1Crc); buffer.putInt(t1Offset)
            buffer.put(conf.toByte()); buffer.putInt(t2Crc); buffer.putInt(t2Offset)
        }

        writePressing(0x2C99FA81, 0x00325A12, 0xAB8464C7.toInt(), 0xD23FB15C.toInt(), 5)
        writePressing(0xE3AF7FBA.toInt(), 0x57615B7F, 0x11223344, 0x002245A8, 8)
        writePressing(0xE4E031EE.toInt(), 0x00000000, 0x55667788, 0x00000000, 3)

        val expectedChecksums = com.bitperfect.core.services.AccurateRipVerifier()
            .parseAccurateRipResponse(buffer.array())
        val candidates = expectedChecksums.toMutableSet()
        val ripManager = mockRipManager()

        val track1Result = ripManager.verifyTrack(
            trackNumber = 1,
            checksumV1 = 0x2C99FA81L,
            checksumV2 = 0xE3AF7FBAL,
            activePressingCandidates = candidates,
            expectedChecksums = expectedChecksums
        )
        assertEquals(RipStatus.SUCCESS, track1Result.finalStatus)
        assertTrue(candidates.contains(expectedChecksums[0]))
        assertTrue(candidates.contains(expectedChecksums[1]))

        val track2Result = ripManager.verifyTrack(
            trackNumber = 2,
            checksumV1 = 0xAB8464C7L,
            checksumV2 = 0x99999999L,
            activePressingCandidates = candidates,
            expectedChecksums = expectedChecksums
        )
        assertEquals(RipStatus.SUCCESS, track2Result.finalStatus)
        assertEquals(1, track2Result.matchedVersion)
        assertEquals(5, track2Result.matchedConfidence)
        assertEquals(listOf(0x2C99FA81L, 0xE3AF7FBAL, 0xE4E031EEL), track1Result.allExpectedV1)
        assertEquals(listOf(0xAB8464C7L, 0x11223344L, 0x55667788L), track2Result.allExpectedV1)
    }

    @Test
    fun verifyTrack_earlierTrackFailure_reSeedsCandidatesForSubsequentTrack() {
        val pressing = AccurateRipDiscPressing(
            discId1 = 1L,
            discId2 = 2L,
            tracks = mapOf(
                1 to AccurateRipTrackMetadata(0x11111111L, 0x11111111L, 4),
                2 to AccurateRipTrackMetadata(0x22222222L, 0x22222222L, 4)
            )
        )
        val expectedChecksums = listOf(pressing)
        val candidates = expectedChecksums.toMutableSet()
        val ripManager = mockRipManager()

        // Track 1 mismatches and empties the candidate pool
        val track1Result = ripManager.verifyTrack(
            trackNumber = 1,
            checksumV1 = 0xDEAD0001L,
            checksumV2 = 0xDEAD0002L,
            activePressingCandidates = candidates,
            expectedChecksums = expectedChecksums
        )
        assertEquals(RipStatus.WARNING, track1Result.finalStatus)
        assertTrue(candidates.isEmpty())

        // Track 2 should re-seed from expectedChecksums and verify cleanly
        val track2Result = ripManager.verifyTrack(
            trackNumber = 2,
            checksumV1 = 0x22222222L,
            checksumV2 = 0x99999999L,
            activePressingCandidates = candidates,
            expectedChecksums = expectedChecksums
        )
        assertEquals(RipStatus.SUCCESS, track2Result.finalStatus)
        assertEquals(1, track2Result.matchedVersion)
    }

    @Test
    fun verifyTrack_zeroV2SentinelFallsBackToV1AndAllZeroEntriesAreUnverified() {
        val v1WithZeroV2 = makePressing(crcV1 = 0xABCDEF01L, crcV2 = 0L, confidence = 6)
        val zeroPlaceholder = makePressing(crcV1 = 0L, crcV2 = 0L, confidence = 0)
        val ripManager = mockRipManager()

        val result1 = ripManager.verifyTrack(
            trackNumber = 1,
            checksumV1 = 0xABCDEF01L,
            checksumV2 = 0x12345678L,
            activePressingCandidates = mutableSetOf(v1WithZeroV2),
            expectedChecksums = listOf(v1WithZeroV2)
        )
        assertEquals(RipStatus.SUCCESS, result1.finalStatus)
        assertEquals(1, result1.matchedVersion)

        val result2 = ripManager.verifyTrack(
            trackNumber = 1,
            checksumV1 = 0L,
            checksumV2 = 0L,
            activePressingCandidates = mutableSetOf(zeroPlaceholder),
            expectedChecksums = listOf(zeroPlaceholder)
        )
        assertEquals(RipStatus.UNVERIFIED, result2.finalStatus)
    }
}
