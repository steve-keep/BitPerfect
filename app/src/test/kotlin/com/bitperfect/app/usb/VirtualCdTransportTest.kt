package com.bitperfect.app.usb

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bitperfect.core.models.AudioLeadOutSource
import com.bitperfect.core.utils.computeAccurateRipDiscId
import com.bitperfect.core.utils.computeMusicBrainzDiscId
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.delay
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VirtualCdTransportTest {

    @After
    fun tearDown() {
        DeviceStateManager.setVirtualDriveEnabled(false)
    }

    @Test
    fun inquiryReturnsOpticalDriveInfo() {
        val transport = VirtualCdTransport()
        val info = ScsiInquiryCommand(transport, null, null).execute()
        assertNotNull(info)
        assertEquals("VIRTUAL", info!!.vendor)
        assertEquals("CD-ROM SIMULATOR", info.model)
        assertEquals("1.00", info.firmware)
        assertTrue(info.isOptical)
    }

    @Test
    fun readTocMatchesKnownMusicBrainzAndAccurateRipDiscIds() {
        val transport = VirtualCdTransport(VirtualDiscPreset.KYUSS_BLUES_FOR_THE_RED_SUN)
        val tocPair = ReadTocCommand(transport, null, null).execute()
        assertNotNull(tocPair)
        val (kyussToc, _) = tocPair!!
        assertEquals(10, kyussToc.trackCount)
        assertEquals(233745, kyussToc.leadOutLba)
        assertEquals("mW3Rj1CEhQgkx5LnlEpLZlnmEeQ-", computeMusicBrainzDiscId(kyussToc))
        val kyussArId = computeAccurateRipDiscId(kyussToc)
        assertNotNull(kyussArId)
        assertEquals(1293722L, kyussArId!!.id1)
        assertEquals(10177584L, kyussArId.id2)
        assertEquals(2299275786L, kyussArId.id3)

        transport.loadDisc(VirtualDiscPreset.NIRVANA_NEVERMIND, withSpinUp = false)
        val nirvanaPair = ReadTocCommand(transport, null, null).execute()
        assertNotNull(nirvanaPair)
        val (nirvanaToc, _) = nirvanaPair!!
        assertEquals(12, nirvanaToc.trackCount)
        assertEquals(267269, nirvanaToc.leadOutLba)
        assertTrue(computeMusicBrainzDiscId(nirvanaToc).isNotBlank())

        transport.loadDisc(VirtualDiscPreset.BEN_HOWARD_EVERY_KINGDOM, withSpinUp = false)
        val benPair = ReadTocCommand(transport, null, null).execute()
        assertNotNull(benPair)
        val (benToc, _) = benPair!!
        assertEquals(10, benToc.trackCount)
        assertEquals(247632, benToc.leadOutLba)
        assertEquals(225673, benToc.audioLeadOutLba)
        assertEquals(AudioLeadOutSource.FULL_TOC_A2, benToc.audioLeadOutSource)
        assertEquals("Cr1Rf7_SmFh.v1QEjuASxozukf0-", computeMusicBrainzDiscId(benToc))

        transport.loadDisc(VirtualDiscPreset.QUICK_TEST_DISC, withSpinUp = false)
        val quickPair = ReadTocCommand(transport, null, null).execute()
        assertNotNull(quickPair)
        val (quickToc, _) = quickPair!!
        assertEquals(3, quickToc.trackCount)
        assertEquals(1500, quickToc.leadOutLba)
    }

    @Test
    fun readCdProducesDeterministicBitIdenticalOverlapAcrossReads() {
        val transport = VirtualCdTransport(VirtualDiscPreset.QUICK_TEST_DISC)
        val readCmd = ReadCdCommand(transport, null, null)

        val chunk1 = readCmd.execute(150, 16)
        val chunk2 = readCmd.execute(160, 16)
        assertNotNull(chunk1)
        assertNotNull(chunk2)
        assertEquals(16 * 2352, chunk1!!.size)
        assertEquals(16 * 2352, chunk2!!.size)

        val overlapBytes = 6 * 2352
        val tail1 = chunk1.copyOfRange(chunk1.size - overlapBytes, chunk1.size)
        val head2 = chunk2.copyOfRange(0, overlapBytes)
        assertArrayEquals("Overlapping 6 sectors must be bit-identical", tail1, head2)
    }

    @Test
    fun transientJitterInjectsMismatchOnceThenRecoversDeterministically() {
        val transport = VirtualCdTransport(
            initialPreset = VirtualDiscPreset.QUICK_TEST_DISC,
            simulateTransientJitter = true
        )
        val readCmd = ReadCdCommand(transport, null, null)

        val cleanFirstChunk = readCmd.execute(210, 16)!!
        val cleanSecondChunk = readCmd.execute(220, 16)!!
        val cleanSecondAgain = readCmd.execute(220, 16)!!

        // 1st read > 200 triggers jitter (jitterCounter == 1), corrupting first 2 sectors.
        // 2nd & 3rd reads (> 200) are clean, so cleanFirstChunk != cleanSecondAgain while cleanSecondChunk == cleanSecondAgain.
        assertFalse(cleanFirstChunk.copyOfRange(0, 2 * 2352).contentEquals(readCmd.execute(210, 2)!!))
        assertArrayEquals(cleanSecondChunk, cleanSecondAgain)
    }

    @Test
    fun setSpeedAndEjectAndTrayReloadWorkWithSpinUpAndSense() {
        val transport = VirtualCdTransport(
            initialPreset = VirtualDiscPreset.QUICK_TEST_DISC,
            simulateSpinUp = true
        )

        // Initially spinning up -> TUR fails with NOT READY / SPINNING UP (02/04/01)
        assertEquals(0x01.toByte(), sendTur(transport))
        val spinSense = requestSense(transport)
        assertEquals(0x02, spinSense.first)
        assertEquals(0x04, spinSense.second)
        assertEquals(0x01, spinSense.third)

        // Second TUR poll decrements spinUpPollsRemaining to 0, third poll is ready
        assertEquals(0x01.toByte(), sendTur(transport))
        assertEquals(0x00.toByte(), sendTur(transport))

        assertTrue(SetCdSpeedCommand(transport, null, null).execute(DriveSpeed.SPEED_2X))
        assertEquals(DriveSpeed.SPEED_2X.kbps, transport.requestedSpeedKbps)

        assertTrue(EjectCommand(transport, null, null).execute())
        assertTrue(transport.trayOpen)
        assertEquals(0x01.toByte(), sendTur(transport))
        val traySense = requestSense(transport)
        assertEquals(0x02, traySense.first)
        assertEquals(0x3A, traySense.second)
        assertEquals(0x02, traySense.third)

        transport.closeTrayAndReload(withSpinUp = false)
        assertFalse(transport.trayOpen)
        assertEquals(0x00.toByte(), sendTur(transport))
        assertNotNull(ReadTocCommand(transport, null, null).execute())
    }

    @Test
    fun setSpeedAndEjectRejectMismatchedCswTag() {
        val mismatchedTagTransport = object : VirtualEndpointlessTransport {
            override fun nextTag(): Int = 42
            override fun bulkTransfer(endpoint: android.hardware.usb.UsbEndpoint, buffer: ByteArray, length: Int, timeout: Int) = length
            override fun bulkTransfer(endpoint: android.hardware.usb.UsbEndpoint, buffer: ByteArray, offset: Int, length: Int, timeout: Int) = length
            override fun bulkTransferOut(buffer: ByteArray, length: Int, timeout: Int): Int = length
            override fun bulkTransferIn(buffer: ByteArray, length: Int, timeout: Int): Int {
                val csw = ByteBuffer.allocate(13).order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(0x53425355)
                    .putInt(999) // wrong tag
                    .putInt(0)
                    .put(0.toByte())
                    .array()
                System.arraycopy(csw, 0, buffer, 0, 13)
                return 13
            }
            override fun bulkTransferIn(buffer: ByteArray, offset: Int, length: Int, timeout: Int): Int =
                bulkTransferIn(buffer, length, timeout)
        }

        assertFalse(SetCdSpeedCommand(mismatchedTagTransport, null, null).execute(DriveSpeed.SPEED_4X))
        assertFalse(EjectCommand(mismatchedTagTransport, null, null).execute())
    }

    @Test
    fun detectorAttachSwapReloadAndDetachVirtualDriveTransitionsStatus() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val detector = UsbDriveDetector(context)

        detector.attachVirtualDrive(
            preset = VirtualDiscPreset.QUICK_TEST_DISC,
            simulateSpinUp = false,
            simulateTransientJitter = false
        )

        withTimeout(5000) {
            while (detector.driveStatus.value !is DriveStatus.DiscReady) {
                delay(25)
            }
        }
        val ready = detector.driveStatus.value as DriveStatus.DiscReady
        assertEquals(VirtualCdTransport.VIRTUAL_DEVICE_PATH, ready.info.devicePath)
        assertNotNull(ready.toc)
        assertEquals(3, ready.toc!!.trackCount)

        detector.swapVirtualDisc(VirtualDiscPreset.KYUSS_BLUES_FOR_THE_RED_SUN)
        withTimeout(5000) {
            while ((detector.driveStatus.value as? DriveStatus.DiscReady)?.toc?.trackCount != 10) {
                delay(25)
            }
        }
        val kyussReady = detector.driveStatus.value as DriveStatus.DiscReady
        assertNotNull(kyussReady.toc)
        assertEquals("mW3Rj1CEhQgkx5LnlEpLZlnmEeQ-", computeMusicBrainzDiscId(kyussReady.toc!!))

        detector.detachVirtualDrive()
        assertTrue(detector.driveStatus.value is DriveStatus.NoDrive)
        assertFalse(detector.isVirtualDriveActive)
    }

    @Test
    fun deviceStateManagerControlsVirtualDriveState() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        DeviceStateManager.initialize(context)

        DeviceStateManager.setVirtualDriveEnabled(true)
        assertTrue(DeviceStateManager.virtualDriveState.value.enabled)
        withTimeout(5000) {
            while (DeviceStateManager.getTransport() !is VirtualCdTransport ||
                DeviceStateManager.driveStatus.value !is DriveStatus.DiscReady
            ) {
                delay(25)
            }
        }

        DeviceStateManager.selectVirtualDiscPreset(VirtualDiscPreset.NIRVANA_NEVERMIND)
        assertEquals(VirtualDiscPreset.NIRVANA_NEVERMIND, DeviceStateManager.virtualDriveState.value.selectedPreset)

        DeviceStateManager.setVirtualJitterEnabled(true)
        assertTrue(DeviceStateManager.virtualDriveState.value.simulateTransientJitter)

        DeviceStateManager.setVirtualDriveEnabled(false)
        assertFalse(DeviceStateManager.virtualDriveState.value.enabled)
        assertEquals(null, DeviceStateManager.getTransport())
        assertTrue(DeviceStateManager.driveStatus.value is DriveStatus.NoDrive)
    }

    @Test
    fun resetRecoveryArmsUnitAttentionClearedByRequestSense() {
        val transport = VirtualCdTransport(VirtualDiscPreset.QUICK_TEST_DISC)
        val readCmd = ReadCdCommand(transport, null, null)

        assertNotNull(readCmd.execute(lba = 150, sectorCount = 1))

        assertTrue(transport.resetRecovery())
        assertTrue(transport.unitAttentionPending)
        assertEquals(1, transport.resetRecoveryCount)

        // READ CD must fail with UNIT ATTENTION until REQUEST SENSE consumes it
        assertNull(readCmd.execute(lba = 150, sectorCount = 1))

        assertEquals(0x01.toByte(), sendTur(transport))
        assertEquals(Triple(0x06, 0x29, 0x00), requestSense(transport))
        assertFalse(transport.unitAttentionPending)

        assertEquals(0x00.toByte(), sendTur(transport))
        assertNotNull(readCmd.execute(lba = 150, sectorCount = 1))
    }

    private fun sendTur(transport: VirtualEndpointlessTransport): Byte {
        val tag = transport.nextTag()
        val cbw = ByteArray(31)
        ByteBuffer.wrap(cbw).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x43425355)
            putInt(tag)
            putInt(0)
            put(0x00.toByte())
            put(0)
            put(6)
            put(0x00)
        }
        assertEquals(31, transport.bulkTransferOut(cbw, cbw.size, 1000))
        val csw = ByteArray(13)
        assertEquals(13, transport.bulkTransferIn(csw, csw.size, 1000))
        return csw[12]
    }

    private fun requestSense(transport: VirtualEndpointlessTransport): Triple<Int, Int, Int> {
        val tag = transport.nextTag()
        val cbw = ByteArray(31)
        ByteBuffer.wrap(cbw).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x43425355)
            putInt(tag)
            putInt(18)
            put(0x80.toByte())
            put(0)
            put(6)
            put(0x03)
            put(0)
            put(0)
            put(0)
            put(18)
        }
        assertEquals(31, transport.bulkTransferOut(cbw, cbw.size, 1000))
        val sense = ByteArray(18)
        assertEquals(18, transport.bulkTransferIn(sense, sense.size, 1000))
        val csw = ByteArray(13)
        assertEquals(13, transport.bulkTransferIn(csw, csw.size, 1000))
        return Triple(sense[2].toInt() and 0x0F, sense[12].toInt() and 0xFF, sense[13].toInt() and 0xFF)
    }
}
