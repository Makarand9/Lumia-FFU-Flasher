package com.example.emergency

import com.example.protocol.ByteOperations
import com.example.protocol.FfuFile
import com.example.protocol.FfuFlasher
import java.io.ByteArrayInputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests verifying:
 * 1. Qualcomm Sahara 64-bit `READ_DATA` (`0x12`) alongside 32-bit `READ_DATA` (`0x03`) + `DONE` (`0x05` -> `0x06`)
 * 2. Firehose XML `<configure>`, `<nop>`, `<program>` (sector-aligned streaming), and `<power value="reset"/>`
 * 3. [QualcommEdlManager.detectChipModeFromProgrammer] for Firehose ELF/EDE vs Legacy S4 HEX/ARMPRG
 * 4. [FfuFile.parsePlatformIdsFromStoreHeader] multi-Platform-ID extraction and [FfuFlasher.verifyPlatformIdCompatibility]
 */
class QualcommEdlAndFfuTest {

    private class MockPipe : QualcommBulkPipe {
        val txLog = mutableListOf<ByteArray>()
        private val rxQueue = ArrayDeque<ByteArray>()
        var closed = false

        fun enqueueRx(bytes: ByteArray) {
            rxQueue.addLast(bytes)
        }

        override fun write(data: ByteArray, offset: Int, length: Int, timeoutMs: Int) {
            txLog.add(data.copyOfRange(offset, offset + length))
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
            if (rxQueue.isEmpty()) return 0
            val next = rxQueue.removeFirst()
            val copyLen = next.size.coerceAtMost(length)
            System.arraycopy(next, 0, buffer, offset, copyLen)
            if (copyLen < next.size) {
                rxQueue.addFirst(next.copyOfRange(copyLen, next.size))
            }
            return copyLen
        }

        override fun close() {
            closed = true
        }
    }

    @Test
    fun saharaLoadProgrammer_handlesBoth64Bit0x12And32Bit0x03ReadData() {
        val progBytes = ByteArray(1024) { (it * 7 and 0xFF).toByte() }
        val tmp = File.createTempFile("sahara_64bit_prog_", ".mbn")
        try {
            tmp.writeBytes(progBytes)
            val pipe = MockPipe()

            // 1. Incoming Sahara HELLO (48 bytes, cmd=0x01)
            val hello = ByteArray(48)
            ByteOperations.writeUInt32(hello, 0x00, 0x01u)
            ByteOperations.writeUInt32(hello, 0x04, 48u)
            ByteOperations.writeUInt32(hello, 0x08, 2u)
            ByteOperations.writeUInt32(hello, 0x0C, 1u)
            pipe.enqueueRx(hello)

            // 2. Incoming 64-bit READ_DATA (0x12, 32 bytes): offset=0x100 @0x10, length=0x80 @0x18
            val read64 = ByteArray(32)
            ByteOperations.writeUInt32(read64, 0x00, 0x12u)
            ByteOperations.writeUInt32(read64, 0x04, 32u)
            ByteOperations.writeUInt64(read64, 0x08, 0x0DuL) // imageId
            ByteOperations.writeUInt64(read64, 0x10, 0x100uL)
            ByteOperations.writeUInt64(read64, 0x18, 0x80uL)
            pipe.enqueueRx(read64)

            // 3. Incoming 32-bit READ_DATA (0x03, 20 bytes): offset=0x200 @0x0C, length=0x40 @0x10
            val read32 = ByteArray(20)
            ByteOperations.writeUInt32(read32, 0x00, 0x03u)
            ByteOperations.writeUInt32(read32, 0x04, 20u)
            ByteOperations.writeUInt32(read32, 0x08, 0x0Du)
            ByteOperations.writeUInt32(read32, 0x0C, 0x200u)
            ByteOperations.writeUInt32(read32, 0x10, 0x40u)
            pipe.enqueueRx(read32)

            // 4. Incoming END_IMAGE_TX (0x04, 16 bytes, status=0)
            val endTx = ByteArray(16)
            ByteOperations.writeUInt32(endTx, 0x00, 0x04u)
            ByteOperations.writeUInt32(endTx, 0x04, 16u)
            pipe.enqueueRx(endTx)

            // 5. Incoming DONE_RESP (0x06, 12 bytes)
            val doneResp = ByteArray(12)
            ByteOperations.writeUInt32(doneResp, 0x00, 0x06u)
            ByteOperations.writeUInt32(doneResp, 0x04, 12u)
            pipe.enqueueRx(doneResp)

            val serial = QualcommSerial(pipe, logPackets = false)
            val sahara = QualcommSahara(serial)
            val loaded = RandomAccessFile(tmp, "r").use { raf ->
                sahara.loadProgrammer(tmp.name, raf.channel, progBytes.size.toLong())
            }

            assertTrue(loaded)
            // TX sequence: [0] HelloResponse, [1] 0x80B @ 0x100, [2] 0x40B @ 0x200, [3] DoneRequest (0x05)
            assertEquals(4, pipe.txLog.size)
            assertEquals(0x02u, ByteOperations.readUInt32(pipe.txLog[0], 0))
            assertArrayEquals(progBytes.copyOfRange(0x100, 0x180), pipe.txLog[1])
            assertArrayEquals(progBytes.copyOfRange(0x200, 0x240), pipe.txLog[2])
            assertEquals(0x05u, ByteOperations.readUInt32(pipe.txLog[3], 0))
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun firehoseXml_configureNopProgramAndPowerReset_succeedAndPadPartialSector() {
        val pipe = MockPipe()
        // <configure> -> log + ACK
        pipe.enqueueRx("<?xml version=\"1.0\" ?><data><log value=\"INFO: eMMC ready\"/></data>".toByteArray(StandardCharsets.US_ASCII))
        pipe.enqueueRx("<?xml version=\"1.0\" ?><data><response value=\"ACK\" /></data>".toByteArray(StandardCharsets.US_ASCII))
        // <nop /> -> ACK
        pipe.enqueueRx("<?xml version=\"1.0\" ?><data><response value=\"ACK\" /></data>".toByteArray(StandardCharsets.US_ASCII))
        // <program ... /> -> rawmode=true ACK, then finalize rawmode=false ACK
        pipe.enqueueRx("<?xml version=\"1.0\" ?><data><response value=\"ACK\" rawmode=\"true\" /></data>".toByteArray(StandardCharsets.US_ASCII))
        pipe.enqueueRx("<?xml version=\"1.0\" ?><data><response value=\"ACK\" rawmode=\"false\" /></data>".toByteArray(StandardCharsets.US_ASCII))
        // <power value="reset" /> -> ACK
        pipe.enqueueRx("<?xml version=\"1.0\" ?><data><response value=\"ACK\" /></data>".toByteArray(StandardCharsets.US_ASCII))

        val serial = QualcommSerial(pipe, logPackets = false).apply {
            encodeCommands = false
            decodeResponses = false
        }
        val firehose = QualcommFirehose(serial)

        val cfg = firehose.sendConfigure(memoryName = "eMMC")
        assertTrue(cfg.ack)
        assertEquals(2, cfg.responses.size)

        val nop = firehose.sendNop()
        assertTrue(nop.ack)

        // 600 bytes -> 2 sectors of 512 bytes (1024 bytes transmitted, trailing 424 bytes zero-padded)
        val rawPayload = ByteArray(600) { ((it + 1) and 0xFF).toByte() }
        val prog = firehose.sendProgram(
            sectorSizeInBytes = 512,
            numPartitionSectors = 2L,
            startSector = "0",
            physicalPartitionNumber = 0,
            dataStream = ByteArrayInputStream(rawPayload),
            dataLengthBytes = rawPayload.size.toLong()
        )
        assertTrue(prog.ack)
        assertEquals(false, prog.rawMode)

        val reset = firehose.sendPowerReset()
        assertTrue(reset.ack)

        // Verify TX XML + padded 1024-byte raw transfer
        assertEquals(5, pipe.txLog.size)
        assertTrue(String(pipe.txLog[0], StandardCharsets.US_ASCII).contains("<configure MemoryName=\"eMMC\""))
        assertTrue(String(pipe.txLog[1], StandardCharsets.US_ASCII).contains("<nop />"))
        assertTrue(String(pipe.txLog[2], StandardCharsets.US_ASCII).contains("<program SECTOR_SIZE_IN_BYTES=\"512\" num_partition_sectors=\"2\""))
        assertEquals(1024, pipe.txLog[3].size)
        assertArrayEquals(rawPayload, pipe.txLog[3].copyOfRange(0, 600))
        assertTrue("Trailing sector padding must be 0x00", pipe.txLog[3].copyOfRange(600, 1024).all { it == 0.toByte() })
        assertTrue(String(pipe.txLog[4], StandardCharsets.US_ASCII).contains("<power value=\"reset\" />"))
    }

    @Test
    fun detectChipModeFromProgrammer_distinguishesFirehoseAndLegacyS4() {
        val elfHeader = byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 0x02)
        assertEquals(
            EdlChipMode.FIREHOSE_MSM8974_X50,
            QualcommEdlManager.detectChipModeFromProgrammer(elfHeader, "prog_emmc_firehose_8992.mbn")
        )
        assertEquals(
            EdlChipMode.FIREHOSE_MSM8974_X50,
            QualcommEdlManager.detectChipModeFromProgrammer(ByteArray(4), "RM1085_01.ede")
        )
        assertEquals(
            EdlChipMode.LEGACY_S4_MSM8960,
            QualcommEdlManager.detectChipModeFromProgrammer(":020000042A00D0".toByteArray(StandardCharsets.US_ASCII), "MPRG8960.hex")
        )
        assertEquals(
            EdlChipMode.LEGACY_S4_MSM8960,
            QualcommEdlManager.detectChipModeFromProgrammer(ByteArray(4), "FAST8960_ARMPRG.bin")
        )
    }

    @Test
    fun ffuPlatformIds_parsesMultipleEntriesAndRejectsMismatchWithBothIds() {
        val storeHeader = ByteArray(248)
        val combined = "Nokia.MSM8960.P6036.1.2\u0000Nokia.MSM8960.P6036.1.3\u0000".toByteArray(StandardCharsets.US_ASCII)
        System.arraycopy(combined, 0, storeHeader, 0x0C, combined.size)

        val parsed = FfuFile.parsePlatformIdsFromStoreHeader(storeHeader)
        assertEquals(listOf("Nokia.MSM8960.P6036.1.2", "Nokia.MSM8960.P6036.1.3"), parsed)

        // Matching second entry succeeds
        val ok = FfuFlasher.verifyPlatformIdCompatibility(parsed, "Nokia.MSM8960.P6036.1.3")
        assertTrue(ok.isMatched)
        assertEquals("Nokia.MSM8960.P6036.1.3", ok.matchedPlatformId)

        // Prefix match succeeds (e.g., phone reports shorter platform prefix)
        val prefixOk = FfuFlasher.verifyPlatformIdCompatibility(parsed, "Nokia.MSM8960.P6036")
        assertTrue(prefixOk.isMatched)

        // Wrong Lumia model MUST fail with explicit error containing BOTH FFU and phone Platform IDs
        val mismatch = FfuFlasher.verifyPlatformIdCompatibility(parsed, "Microsoft.MSM8992.P6211.1.0")
        assertFalse(mismatch.isMatched)
        assertNotNull(mismatch.errorMessage)
        assertTrue(mismatch.errorMessage!!.contains("Nokia.MSM8960.P6036.1.2"))
        assertTrue(mismatch.errorMessage!!.contains("Microsoft.MSM8992.P6211.1.0"))

        // Verify Spec A & Spec B VID/PID matching
        assertTrue(FfuFlasher.isSupportedLumiaFlashVidPid(0x0421, 0x066E))
        assertTrue(FfuFlasher.isSupportedLumiaFlashVidPid(0x045E, 0x0A00))
        assertTrue(FfuFlasher.isSupportedLumiaFlashVidPid(0x045E, 0x0A02))
        assertFalse(FfuFlasher.isSupportedLumiaFlashVidPid(0x05C6, 0x9008))
    }
}
