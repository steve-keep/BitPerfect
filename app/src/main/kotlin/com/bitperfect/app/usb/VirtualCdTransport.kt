package com.bitperfect.app.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbEndpoint
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.sin

enum class VirtualDiscPreset(
    val displayName: String,
    val description: String,
    val audioTracks: List<Int>,
    val leadOutLba: Int,
    val dataTrackLba: Int? = null,
    val audioSessionLeadOutLba: Int? = null
) {
    KYUSS_BLUES_FOR_THE_RED_SUN(
        displayName = "Kyuss — Blues for the Red Sun",
        description = "10 tracks · Live MusicBrainz & AccurateRip",
        audioTracks = listOf(150, 31198, 52868, 80115, 91290, 122980, 146928, 166415, 176298, 193385),
        leadOutLba = 233745
    ),
    NIRVANA_NEVERMIND(
        displayName = "Nirvana — Nevermind",
        description = "12 tracks · Live MusicBrainz & AccurateRip",
        audioTracks = listOf(150, 22794, 41925, 58344, 72147, 91426, 104705, 115426, 132217, 143984, 159920, 174651),
        leadOutLba = 267269
    ),
    BEN_HOWARD_EVERY_KINGDOM(
        displayName = "Ben Howard — Every Kingdom (CD-Extra)",
        description = "10 audio + data track · Full TOC 0xA2",
        audioTracks = listOf(150, 24788, 43296, 66497, 87910, 106598, 126125, 145966, 174579, 196867),
        leadOutLba = 247632,
        dataTrackLba = 237073,
        audioSessionLeadOutLba = 225673
    ),
    QUICK_TEST_DISC(
        displayName = "Quick Test CD (18s)",
        description = "3 short tracks (6s each) · Fast end-to-end rip",
        audioTracks = listOf(150, 600, 1050),
        leadOutLba = 1500
    )
}

/**
 * Software USB Mass Storage (BOT) + SCSI MMC optical drive emulator for testing
 * drive detection, MusicBrainz/AccurateRip metadata lookup, ripping, paranoia recovery,
 * FLAC encoding, and eject end-to-end without physical USB hardware.
 */
class VirtualCdTransport(
    initialPreset: VirtualDiscPreset = VirtualDiscPreset.KYUSS_BLUES_FOR_THE_RED_SUN,
    simulateSpinUp: Boolean = false,
    simulateTransientJitter: Boolean = false
) : VirtualEndpointlessTransport {

    private val lock = Any()
    private val tagCounter = AtomicInteger(1)

    @Volatile
    var preset: VirtualDiscPreset = initialPreset
        private set

    @Volatile
    var trayOpen: Boolean = false
        private set

    @Volatile
    var simulateTransientJitter: Boolean = simulateTransientJitter

    @Volatile
    var requestedSpeedKbps: Int = DriveSpeed.SPEED_4X.kbps
        private set

    private var spinUpPollsRemaining: Int = if (simulateSpinUp) 2 else 0
    private var lastSenseKey: Int = 0
    private var lastAsc: Int = 0
    private var lastAscq: Int = 0

    private var pendingResponse: ByteArray = ByteArray(0)
    private var pendingOffset: Int = 0
    private var pendingCsw: ByteArray = ByteArray(0)
    private var jitterCounter: Int = 0

    @Volatile
    var emitUnitAttentionAfterReset: Boolean = true

    @Volatile
    var outEndpointHalted: Boolean = false
        private set

    @Volatile
    var inEndpointHalted: Boolean = false
        private set

    @Volatile
    var unitAttentionPending: Boolean = false
        private set

    @Volatile
    var clearOutHaltCount: Int = 0
        private set

    @Volatile
    var clearInHaltCount: Int = 0
        private set

    @Volatile
    var resetRecoveryCount: Int = 0
        private set

    @Volatile
    var turCommandCount: Int = 0
        private set

    @Volatile
    var requestSenseCommandCount: Int = 0
        private set

    @Volatile
    var readCdCommandCount: Int = 0
        private set

    enum class C2SimulationMode {
        NORMAL,
        UNSUPPORTED,
        ERRATIC,
        ZEROED_ON_ERROR
    }

    @Volatile
    var c2SimulationMode: C2SimulationMode = C2SimulationMode.NORMAL

    @Volatile
    var modeSenseReportsC2: Boolean = true

    private val injectedC2ErrorLbas = mutableSetOf<Int>()
    private val injectedSenseErrors = mutableMapOf<Int, MutableList<Triple<Int, Int, Int>>>()

    private var pendingOutStalls: Int = 0
    private var persistentOutStall: Boolean = false
    private var pendingDataInStalls: Int = 0
    private var persistentDataInStall: Boolean = false
    private var dataInStallCswStatus: Byte = 0x01
    private var pendingCswInStalls: Int = 0
    private var persistentCswInStall: Boolean = false
    private var pendingPhaseErrors: Int = 0
    private var corruptNextCswTag: Int? = null
    private var corruptNextCswSignature: Int? = null

    fun injectC2ErrorAtLba(lba: Int) = synchronized(lock) {
        injectedC2ErrorLbas.add(lba)
    }

    fun injectSenseErrorAtLba(
        lba: Int,
        senseKey: Int = 0x03,
        asc: Int = 0x11,
        ascq: Int = 0x05,
        count: Int = 1
    ) = synchronized(lock) {
        val list = injectedSenseErrors.getOrPut(lba) { mutableListOf() }
        repeat(count) { list.add(Triple(senseKey, asc, ascq)) }
    }

    fun injectBulkOutStall(count: Int = 1, persistent: Boolean = false) = synchronized(lock) {
        pendingOutStalls = count
        persistentOutStall = persistent
    }

    fun injectDataInStall(
        count: Int = 1,
        persistent: Boolean = false,
        cswStatusAfterClear: Byte = 0x01
    ) = synchronized(lock) {
        pendingDataInStalls = count
        persistentDataInStall = persistent
        dataInStallCswStatus = cswStatusAfterClear
    }

    fun injectCswInStall(count: Int = 1, persistent: Boolean = false) = synchronized(lock) {
        pendingCswInStalls = count
        persistentCswInStall = persistent
    }

    fun injectCswPhaseError(count: Int = 1) = synchronized(lock) {
        pendingPhaseErrors = count
    }

    fun injectCswTagMismatch(badTag: Int = -999) = synchronized(lock) {
        corruptNextCswTag = badTag
    }

    fun injectCswSignatureMismatch(badSignature: Int = 0x12345678) = synchronized(lock) {
        corruptNextCswSignature = badSignature
    }

    fun loadDisc(newPreset: VirtualDiscPreset, withSpinUp: Boolean = true) {
        synchronized(lock) {
            preset = newPreset
            trayOpen = false
            spinUpPollsRemaining = if (withSpinUp) 2 else 0
            unitAttentionPending = false
            lastSenseKey = 0
            lastAsc = 0
            lastAscq = 0
            pendingResponse = ByteArray(0)
            pendingOffset = 0
            pendingCsw = ByteArray(0)
            outEndpointHalted = false
            inEndpointHalted = false
        }
    }

    fun closeTrayAndReload(withSpinUp: Boolean = true) {
        loadDisc(preset, withSpinUp = withSpinUp)
    }

    fun openTray() {
        synchronized(lock) {
            trayOpen = true
            spinUpPollsRemaining = 0
            unitAttentionPending = false
            lastSenseKey = 0x02
            lastAsc = 0x3A
            lastAscq = 0x02
        }
    }

    override fun nextTag(): Int = tagCounter.getAndIncrement()

    override fun clearEndpointHalt(endpoint: UsbEndpoint?): Boolean {
        val isIn = endpoint == null ||
            endpoint.direction == UsbConstants.USB_DIR_IN ||
            (endpoint.address and UsbConstants.USB_ENDPOINT_DIR_MASK) == UsbConstants.USB_DIR_IN
        return clearBulkHalt(isIn)
    }

    override fun clearStallAfterTransferFailure(endpoint: UsbEndpoint?, isIn: Boolean): Boolean =
        clearBulkHalt(isIn)

    private fun clearBulkHalt(isIn: Boolean): Boolean = synchronized(lock) {
        if (isIn) {
            clearInHaltCount++
            if (persistentDataInStall || persistentCswInStall) {
                false
            } else {
                inEndpointHalted = false
                true
            }
        } else {
            clearOutHaltCount++
            if (persistentOutStall) {
                false
            } else {
                outEndpointHalted = false
                true
            }
        }
    }

    override fun resetRecovery(): Boolean {
        synchronized(lock) {
            resetRecoveryCount++
            outEndpointHalted = false
            inEndpointHalted = false
            pendingOutStalls = 0
            persistentOutStall = false
            pendingDataInStalls = 0
            persistentDataInStall = false
            pendingCswInStalls = 0
            persistentCswInStall = false
            pendingPhaseErrors = 0
            corruptNextCswTag = null
            corruptNextCswSignature = null
            pendingResponse = ByteArray(0)
            pendingOffset = 0
            pendingCsw = ByteArray(0)
            if (emitUnitAttentionAfterReset) {
                unitAttentionPending = true
                lastSenseKey = 0x06
                lastAsc = 0x29
                lastAscq = 0x00
            }
        }
        return true
    }

    override fun bulkTransfer(endpoint: UsbEndpoint, buffer: ByteArray, length: Int, timeout: Int): Int {
        return if (endpoint.direction == UsbConstants.USB_DIR_OUT) {
            bulkTransferOut(buffer, length, timeout)
        } else {
            bulkTransferIn(buffer, length, timeout)
        }
    }

    override fun bulkTransfer(endpoint: UsbEndpoint, buffer: ByteArray, offset: Int, length: Int, timeout: Int): Int {
        return if (endpoint.direction == UsbConstants.USB_DIR_OUT) {
            if (offset == 0) bulkTransferOut(buffer, length, timeout) else -1
        } else {
            bulkTransferIn(buffer, offset, length, timeout)
        }
    }

    override fun bulkTransferOut(buffer: ByteArray, length: Int, timeout: Int): Int {
        if (length < 31 || buffer.size < 31) return -1
        val bb = ByteBuffer.wrap(buffer, 0, length).order(ByteOrder.LITTLE_ENDIAN)
        if (bb.getInt(0) != CBW_SIGNATURE) return -1

        val tag = bb.getInt(4)
        val expectedTransferLength = bb.getInt(8)
        val opcode = buffer[15].toInt() and 0xFF

        synchronized(lock) {
            if (outEndpointHalted || pendingOutStalls > 0) {
                if (pendingOutStalls > 0) pendingOutStalls--
                outEndpointHalted = true
                return -1
            }

            pendingOffset = 0
            when (opcode) {
                0x12 -> { // INQUIRY
                    pendingResponse = buildInquiryData()
                    pendingCsw = buildCsw(tag, 0, 0x00)
                }
                0x00 -> { // TEST UNIT READY
                    turCommandCount++
                    pendingResponse = ByteArray(0)
                    when {
                        trayOpen -> {
                            lastSenseKey = 0x02
                            lastAsc = 0x3A
                            lastAscq = 0x02
                            pendingCsw = buildCsw(tag, 0, 0x01)
                        }
                        spinUpPollsRemaining > 0 -> {
                            spinUpPollsRemaining--
                            lastSenseKey = 0x02
                            lastAsc = 0x04
                            lastAscq = 0x01
                            pendingCsw = buildCsw(tag, 0, 0x01)
                        }
                        unitAttentionPending -> {
                            lastSenseKey = 0x06
                            lastAsc = 0x29
                            lastAscq = 0x00
                            pendingCsw = buildCsw(tag, 0, 0x01)
                        }
                        else -> {
                            lastSenseKey = 0x00
                            lastAsc = 0x00
                            lastAscq = 0x00
                            pendingCsw = buildCsw(tag, 0, 0x00)
                        }
                    }
                }
                0x03 -> { // REQUEST SENSE
                    requestSenseCommandCount++
                    val sense = ByteArray(18)
                    sense[0] = 0x70.toByte()
                    sense[2] = (lastSenseKey and 0x0F).toByte()
                    sense[7] = 10
                    sense[12] = (lastAsc and 0xFF).toByte()
                    sense[13] = (lastAscq and 0xFF).toByte()
                    pendingResponse = sense
                    pendingCsw = buildCsw(tag, 0, 0x00)
                    if (unitAttentionPending) {
                        unitAttentionPending = false
                        lastSenseKey = 0x00
                        lastAsc = 0x00
                        lastAscq = 0x00
                    }
                }
                0x43 -> { // READ TOC
                    if (trayOpen || spinUpPollsRemaining > 0 || unitAttentionPending) {
                        pendingResponse = ByteArray(0)
                        pendingCsw = buildCsw(tag, expectedTransferLength, 0x01)
                    } else {
                        val msf = (buffer[16].toInt() and 0x02) != 0
                        val format = buffer[17].toInt() and 0x0F
                        val session = buffer[21].toInt() and 0xFF
                        val allocLen = ((buffer[22].toInt() and 0xFF) shl 8) or (buffer[23].toInt() and 0xFF)
                        val data = buildTocResponse(msf, format, session, allocLen)
                        pendingResponse = data
                        val residue = maxOf(0, expectedTransferLength - data.size)
                        pendingCsw = buildCsw(tag, residue, 0x00)
                    }
                }
                0x5A -> { // MODE SENSE (10)
                    val pageCode = buffer[17].toInt() and 0x3F
                    val allocLen = ((buffer[22].toInt() and 0xFF) shl 8) or (buffer[23].toInt() and 0xFF)
                    if (pageCode == 0x2A || pageCode == 0x3F) {
                        val page = ByteArray(32)
                        val modeDataLen = page.size - 2
                        page[0] = (modeDataLen shr 8).toByte()
                        page[1] = (modeDataLen and 0xFF).toByte()
                        // Page 0x2A starts at offset 8 (0 block descriptor length)
                        page[8] = 0x2A.toByte()
                        page[9] = 22
                        page[8 + 5] = if (modeSenseReportsC2) 0x10.toByte() else 0x00.toByte()
                        val resp = if (page.size > allocLen) page.copyOf(allocLen) else page
                        pendingResponse = resp
                        pendingCsw = buildCsw(tag, maxOf(0, expectedTransferLength - resp.size), 0x00)
                    } else {
                        lastSenseKey = 0x05
                        lastAsc = 0x24
                        lastAscq = 0x00
                        pendingResponse = ByteArray(0)
                        pendingCsw = buildCsw(tag, expectedTransferLength, 0x01)
                    }
                }
                0xBE -> { // READ CD
                    readCdCommandCount++
                    val flagsByte = buffer[24].toInt() and 0xFF
                    val includeC2 = (flagsByte and 0x06) != 0
                    val startLba = ((buffer[17].toInt() and 0xFF) shl 24) or
                        ((buffer[18].toInt() and 0xFF) shl 16) or
                        ((buffer[19].toInt() and 0xFF) shl 8) or
                        (buffer[20].toInt() and 0xFF)
                    val sectorCount = ((buffer[21].toInt() and 0xFF) shl 16) or
                        ((buffer[22].toInt() and 0xFF) shl 8) or
                        (buffer[23].toInt() and 0xFF)

                    val queuedSense = (startLba until (startLba + sectorCount)).firstNotNullOfOrNull { targetLba ->
                        val q = injectedSenseErrors[targetLba]
                        if (q != null && q.isNotEmpty()) q.removeAt(0) else null
                    }

                    if (trayOpen || spinUpPollsRemaining > 0 || unitAttentionPending) {
                        pendingResponse = ByteArray(0)
                        pendingCsw = buildCsw(tag, expectedTransferLength, 0x01)
                    } else if (queuedSense != null) {
                        lastSenseKey = queuedSense.first
                        lastAsc = queuedSense.second
                        lastAscq = queuedSense.third
                        pendingResponse = ByteArray(0)
                        pendingCsw = buildCsw(tag, expectedTransferLength, 0x01)
                    } else if (includeC2 && c2SimulationMode == C2SimulationMode.UNSUPPORTED) {
                        lastSenseKey = 0x05
                        lastAsc = 0x24
                        lastAscq = 0x00
                        pendingResponse = ByteArray(0)
                        pendingCsw = buildCsw(tag, expectedTransferLength, 0x01)
                    } else if (includeC2) {
                        pendingResponse = synthesizeSectorsWithC2(startLba, sectorCount)
                        pendingCsw = buildCsw(tag, 0, 0x00)
                    } else {
                        val data = synthesizeSectors(startLba, sectorCount)
                        pendingResponse = data
                        pendingCsw = buildCsw(tag, 0, 0x00)
                    }
                }
                0xBB -> { // SET CD SPEED
                    val speedKbps = ((buffer[17].toInt() and 0xFF) shl 8) or (buffer[18].toInt() and 0xFF)
                    requestedSpeedKbps = speedKbps
                    pendingResponse = ByteArray(0)
                    pendingCsw = buildCsw(tag, 0, 0x00)
                }
                0x1B -> { // START STOP UNIT
                    val loEjStart = buffer[19].toInt() and 0x03
                    if (loEjStart == 0x02) {
                        trayOpen = true
                        spinUpPollsRemaining = 0
                        lastSenseKey = 0x02
                        lastAsc = 0x3A
                        lastAscq = 0x02
                    } else if (loEjStart == 0x03 || loEjStart == 0x01) {
                        trayOpen = false
                        spinUpPollsRemaining = 0
                        lastSenseKey = 0x00
                        lastAsc = 0x00
                        lastAscq = 0x00
                    }
                    pendingResponse = ByteArray(0)
                    pendingCsw = buildCsw(tag, 0, 0x00)
                }
                else -> {
                    lastSenseKey = 0x05 // ILLEGAL REQUEST
                    lastAsc = 0x20
                    lastAscq = 0x00
                    pendingResponse = ByteArray(0)
                    pendingCsw = buildCsw(tag, expectedTransferLength, 0x01)
                }
            }
        }
        return length
    }

    override fun bulkTransferFully(endpoint: UsbEndpoint, buffer: ByteArray, maxLength: Int, timeout: Int): Int {
        return bulkTransferFullyVirtual(buffer, maxLength, timeout)
    }

    override fun bulkTransferFullyVirtual(buffer: ByteArray, maxLength: Int, timeout: Int): Int {
        if (maxLength <= 0 || maxLength > buffer.size) return -1
        synchronized(lock) {
            if (inEndpointHalted) return -1
            if (pendingOffset < pendingResponse.size && pendingDataInStalls > 0) {
                pendingDataInStalls--
                inEndpointHalted = true
                pendingResponse = ByteArray(0)
                pendingOffset = 0
                if (pendingCsw.size >= 13) {
                    pendingCsw[12] = dataInStallCswStatus
                }
                return -1
            }
            val available = pendingResponse.size - pendingOffset
            if (available <= 0) return 0
            val toCopy = minOf(maxLength, available)
            System.arraycopy(pendingResponse, pendingOffset, buffer, 0, toCopy)
            pendingOffset += toCopy
            return toCopy
        }
    }

    override fun bulkTransferIn(buffer: ByteArray, length: Int, timeout: Int): Int =
        bulkTransferIn(buffer, 0, length, timeout)

    override fun bulkTransferIn(buffer: ByteArray, offset: Int, length: Int, timeout: Int): Int {
        if (length <= 0 || offset + length > buffer.size) return -1
        synchronized(lock) {
            if (inEndpointHalted) return -1
            return if (pendingOffset < pendingResponse.size) {
                if (pendingDataInStalls > 0) {
                    pendingDataInStalls--
                    inEndpointHalted = true
                    pendingResponse = ByteArray(0)
                    pendingOffset = 0
                    if (pendingCsw.size >= 13) {
                        pendingCsw[12] = dataInStallCswStatus
                    }
                    return -1
                }
                val available = pendingResponse.size - pendingOffset
                val toCopy = minOf(length, available)
                System.arraycopy(pendingResponse, pendingOffset, buffer, offset, toCopy)
                pendingOffset += toCopy
                toCopy
            } else if (pendingCsw.isNotEmpty()) {
                if (pendingCswInStalls > 0) {
                    pendingCswInStalls--
                    inEndpointHalted = true
                    return -1
                }
                val toCopy = minOf(length, pendingCsw.size)
                System.arraycopy(pendingCsw, 0, buffer, offset, toCopy)
                pendingCsw = ByteArray(0)
                toCopy
            } else {
                0
            }
        }
    }

    private fun buildCsw(tag: Int, residue: Int, status: Byte): ByteArray {
        val effectiveSignature = corruptNextCswSignature ?: CSW_SIGNATURE
        corruptNextCswSignature = null
        val effectiveTag = corruptNextCswTag ?: tag
        corruptNextCswTag = null
        val effectiveStatus = if (pendingPhaseErrors > 0) {
            pendingPhaseErrors--
            0x02.toByte()
        } else {
            status
        }
        val csw = ByteArray(13)
        ByteBuffer.wrap(csw).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(effectiveSignature)
            putInt(effectiveTag)
            putInt(residue)
            put(effectiveStatus)
        }
        return csw
    }

    private fun buildInquiryData(): ByteArray {
        val data = ByteArray(36) { 0x20 }
        data[0] = 0x05 // Optical CD/DVD drive (type 5)
        data[1] = 0x80.toByte() // Removable media
        data[2] = 0x05
        data[3] = 0x32
        data[4] = 31
        val vendor = "VIRTUAL ".toByteArray(Charsets.US_ASCII)
        val model = "CD-ROM SIMULATOR".toByteArray(Charsets.US_ASCII)
        val firmware = "1.00".toByteArray(Charsets.US_ASCII)
        System.arraycopy(vendor, 0, data, 8, 8)
        System.arraycopy(model, 0, data, 16, 16)
        System.arraycopy(firmware, 0, data, 32, 4)
        return data
    }

    private fun buildTocResponse(msf: Boolean, format: Int, session: Int, allocLen: Int): ByteArray {
        val p = preset
        return if (format == 0x02) {
            // Full TOC (11-byte descriptors) for CD-Extra session-1 A2 leadout detection
            val descriptors = mutableListOf<ByteArray>()
            val totalAudio = p.audioTracks.size
            p.audioTracks.forEachIndexed { idx, lba ->
                val (m, s, f) = lbaToMsf(lba)
                descriptors.add(fullTocDescriptor(session = 1, ctrl = 0x10, point = idx + 1, pMin = m, pSec = s, pFrame = f))
            }
            val audioLeadOut = p.audioSessionLeadOutLba ?: p.leadOutLba
            val (a2m, a2s, a2f) = lbaToMsf(audioLeadOut)
            descriptors.add(fullTocDescriptor(session = 1, ctrl = 0x10, point = 0xA2, pMin = a2m, pSec = a2s, pFrame = a2f))

            if (p.dataTrackLba != null) {
                val (dm, ds, df) = lbaToMsf(p.dataTrackLba)
                descriptors.add(fullTocDescriptor(session = 2, ctrl = 0x14, point = totalAudio + 1, pMin = dm, pSec = ds, pFrame = df))
                val (pm, ps, pf) = lbaToMsf(p.leadOutLba)
                descriptors.add(fullTocDescriptor(session = 2, ctrl = 0x14, point = 0xA2, pMin = pm, pSec = ps, pFrame = pf))
            }

            val tocDataLen = 2 + descriptors.size * 11
            val payload = ByteArray(2 + tocDataLen)
            payload[0] = (tocDataLen shr 8).toByte()
            payload[1] = (tocDataLen and 0xFF).toByte()
            payload[2] = 1
            payload[3] = if (p.dataTrackLba != null) 2 else 1
            descriptors.forEachIndexed { i, desc ->
                System.arraycopy(desc, 0, payload, 4 + i * 11, 11)
            }
            if (payload.size > allocLen) payload.copyOf(allocLen) else payload
        } else {
            // Standard Format 0x00 TOC (8-byte descriptors)
            val entries = mutableListOf<Triple<Int, Int, Int>>() // (trackNumber, ctrl, lba)
            p.audioTracks.forEachIndexed { idx, lba ->
                entries.add(Triple(idx + 1, 0x10, lba))
            }
            if (session != 1 && p.dataTrackLba != null) {
                entries.add(Triple(p.audioTracks.size + 1, 0x14, p.dataTrackLba))
            }
            val leadOut = if (session == 1 && p.audioSessionLeadOutLba != null) p.audioSessionLeadOutLba else p.leadOutLba
            entries.add(Triple(0xAA, 0x10, leadOut))

            val tocDataLen = 2 + entries.size * 8
            val payload = ByteArray(2 + tocDataLen)
            payload[0] = (tocDataLen shr 8).toByte()
            payload[1] = (tocDataLen and 0xFF).toByte()
            payload[2] = 1
            payload[3] = if (session == 1 || p.dataTrackLba == null) p.audioTracks.size.toByte() else (p.audioTracks.size + 1).toByte()

            entries.forEachIndexed { i, (trackNum, ctrl, lba) ->
                val off = 4 + i * 8
                payload[off + 1] = ctrl.toByte()
                payload[off + 2] = trackNum.toByte()
                if (msf) {
                    val (m, s, f) = lbaToMsf(lba)
                    payload[off + 4] = m.toByte()
                    payload[off + 5] = s.toByte()
                    payload[off + 6] = f.toByte()
                } else {
                    payload[off + 4] = (lba shr 24).toByte()
                    payload[off + 5] = (lba shr 16).toByte()
                    payload[off + 6] = (lba shr 8).toByte()
                    payload[off + 7] = lba.toByte()
                }
            }
            if (payload.size > allocLen) payload.copyOf(allocLen) else payload
        }
    }

    private fun fullTocDescriptor(session: Int, ctrl: Int, point: Int, pMin: Int, pSec: Int, pFrame: Int): ByteArray {
        return byteArrayOf(
            session.toByte(),
            ctrl.toByte(),
            0x00,
            point.toByte(),
            0x00, 0x00, 0x00, 0x00,
            pMin.toByte(),
            pSec.toByte(),
            pFrame.toByte()
        )
    }

    private fun lbaToMsf(lba: Int): Triple<Int, Int, Int> {
        val totalSeconds = lba / 75
        val minutes = totalSeconds / 60
        val seconds = totalSeconds % 60
        val frames = lba % 75
        return Triple(minutes, seconds, frames)
    }

    /**
     * Synthesizes deterministic, sector-addressable 16-bit LE stereo PCM so consecutive reads
     * across overlapping sector boundaries are bit-identical and produce clean musical tones
     * when encoded to FLAC and played back.
     */
    internal fun synthesizeSectors(startLba: Int, sectorCount: Int): ByteArray {
        val pcm = ByteArray(sectorCount * 2352)
        val p = preset
        val trackStarts = p.audioTracks

        // Optional transient jitter fault injection on the very first read of every ~20th read
        // when enabled, so OverlapVerifier detects an overlap mismatch and RecoveryCoordinator
        // deterministically recovers on subsequent rereads.
        val injectJitterNow = if (simulateTransientJitter && startLba > 200) {
            jitterCounter++
            jitterCounter % 20 == 1
        } else {
            false
        }

        for (s in 0 until sectorCount) {
            val lba = startLba + s
            // Sector 0 or negative LBAs / pregap stay silent (matching lead-in/pregap)
            if (lba <= 0) continue

            // Pick a distinct musical root frequency per track so tracks sound distinct
            val trackIndex = trackStarts.indexOfLast { it - 150 <= lba }.coerceAtLeast(0)
            val freqStep = TRACK_FREQUENCIES_HZ[trackIndex % TRACK_FREQUENCIES_HZ.size]
            val lbaSeed = if (injectJitterNow && s < 2) lba + 7 else lba
            val baseSampleIndex = lbaSeed.toLong() * SAMPLES_PER_SECTOR
            val sectorByteOffset = s * 2352

            for (sample in 0 until SAMPLES_PER_SECTOR) {
                val globalSample = baseSampleIndex + sample
                val phase = ((globalSample * freqStep) % 44100L).toInt()
                val rawSample = SINE_LUT[phase]
                val left = rawSample.toInt()
                val right = (left * 7) / 8

                val outIdx = sectorByteOffset + sample * 4
                pcm[outIdx] = (left and 0xFF).toByte()
                pcm[outIdx + 1] = ((left ushr 8) and 0xFF).toByte()
                pcm[outIdx + 2] = (right and 0xFF).toByte()
                pcm[outIdx + 3] = ((right ushr 8) and 0xFF).toByte()
            }
        }
        return pcm
    }

    internal fun synthesizeSectorsWithC2(startLba: Int, sectorCount: Int): ByteArray {
        val pcm = synthesizeSectors(startLba, sectorCount)
        val combined = ByteArray(sectorCount * ReadCdCommand.BYTES_PER_SECTOR_WITH_C2)
        for (s in 0 until sectorCount) {
            val dstOffset = s * ReadCdCommand.BYTES_PER_SECTOR_WITH_C2
            System.arraycopy(pcm, s * 2352, combined, dstOffset, 2352)
            val lba = startLba + s
            val c2Offset = dstOffset + 2352
            when (c2SimulationMode) {
                C2SimulationMode.ERRATIC -> {
                    // Flood C2 bitfields with bogus 0xFF noise on every sector
                    for (b in 0 until ReadCdCommand.C2_BYTES_PER_SECTOR) {
                        combined[c2Offset + b] = 0xFF.toByte()
                    }
                }
                C2SimulationMode.ZEROED_ON_ERROR -> {
                    // Always zeroes even if LBA was injected
                }
                C2SimulationMode.NORMAL, C2SimulationMode.UNSUPPORTED -> {
                    if (injectedC2ErrorLbas.remove(lba)) {
                        combined[c2Offset] = 0x01.toByte()
                    }
                }
            }
        }
        return combined
    }

    companion object {
        const val VIRTUAL_DEVICE_PATH = "virtual://cd-rom-simulator"
        private const val CBW_SIGNATURE = 0x43425355
        private const val CSW_SIGNATURE = 0x53425355
        private const val SAMPLES_PER_SECTOR = 588
        private val TRACK_FREQUENCIES_HZ = intArrayOf(220, 261, 293, 329, 349, 392, 440, 493, 523, 587, 659, 698)
        private val SINE_LUT = ShortArray(44100) { i ->
            (sin(2.0 * PI * i / 44100.0) * 14000.0).toInt().toShort()
        }
    }
}
