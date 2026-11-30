// Copyright (c) 2018, Rene Lergner - @Heathcliff74xda
//
// Permission is hereby granted, free of charge, to any person obtaining a
// copy of this software and associated documentation files (the "Software"),
// to deal in the Software without restriction, including without limitation
// the rights to use, copy, modify, merge, publish, distribute, sublicense,
// and/or sell copies of the Software, and to permit persons to whom the
// Software is furnished to do so, subject to the following conditions:
//
// The above copyright notice and this permission notice shall be included in
// all copies or substantial portions of the Software.
//
// THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
// IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
// FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
// AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
// LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING
// FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER
// DEALINGS IN THE SOFTWARE.

package com.example.emergency

import com.example.protocol.BigEndian
import com.example.protocol.ByteOperations
import com.example.protocol.HexConverter
import com.example.protocol.WPinternalsException
import java.io.ByteArrayInputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * JVM unit tests verifying byte-exact parity with WPinternals Emergency C# sources:
 * - `CRC16` and `QualcommSerial` HDLC framing/unescaping/multi-read reassembly
 * - Path A `QualcommDownload` (`IsAlive`, `GetRKH`, `SendToPhoneMemory`, `StartBootloader`)
 * - Path A `QualcommFlasher` (`Hello`, `SetSecurityMode`, `OpenPartition`, `Flash`, `ClosePartition`, `Reboot`, fail-fast)
 * - Path B `QualcommSahara` (`GetRKH`, `SendImage` seek streaming, zero-retry `StartProgrammer`)
 * - Path B `QualcommFirehose` (`ConnectToProgrammerInTestMode`, `Reset`, zero-retry auth fail, `.edp` inspect & stream)
 * - `QualcommLoaders.parseAsHexFile`, `QualcommPartition` DER cert RKH + `QHSUSB_ARMPRG` detection, `MATCH`/`NO_MATCH`
 * - `EmergencyGpt` parsing, `rebuild()` CRC32 recomputation, `restoreBackupPartitions()` swap & `0xF400` limit
 */
class EmergencyProtocolTest {

    private class MockQualcommBulkPipe(
        private val rxQueue: ArrayDeque<ByteArray> = ArrayDeque()
    ) : QualcommBulkPipe {
        val txLog = mutableListOf<ByteArray>()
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

    private fun hdlcFrame(payload: ByteArray): ByteArray {
        val helper = QualcommSerial(MockQualcommBulkPipe(), logPackets = false)
        return helper.formatCommand(payload)
    }

    @Test
    fun crc16_and_hdlcFraming_escapeAndMultiReadReassembly() {
        val crc = CRC16(0x1189u, 0xFFFFu, 0xFFFFu)
        // Verify deterministic CCITT-reflected CRC16 on known DLOAD IsAlive `[0x06]`
        // Table lookup: seed=0xFFFF, idx=(0xFFFF xor 0x06)&0xFF = 0xF9 -> table[0xF9]=0x6A4E
        // crc = (0x00FF xor 0x6A4E) = 0x6AB1, finalXor 0xFFFF -> 0x954E (wire: 7E 06 4E 95 7E)
        assertEquals(0x954Eu.toUShort(), crc.calculateChecksum(byteArrayOf(0x06)))
        assertArrayEquals(
            byteArrayOf(0x7E, 0x06, 0x4E, 0x95.toByte(), 0x7E),
            hdlcFrame(byteArrayOf(0x06))
        )

        val pipe = MockQualcommBulkPipe()
        val serial = QualcommSerial(pipe, logPackets = false)

        // Payload containing both 0x7D and 0x7E escape characters
        val payload = byteArrayOf(0x0F, 0x7E, 0x7D, 0x00, 0x7E, 0x7D, 0x55)
        val framed = serial.formatCommand(payload)
        assertEquals(0x7E.toByte(), framed.first())
        assertEquals(0x7E.toByte(), framed.last())
        // Interior bytes must never contain raw 0x7E
        for (i in 1 until framed.size - 1) {
            assertTrue("Interior HDLC byte must not be raw 0x7E", framed[i] != 0x7E.toByte())
        }

        val decoded = serial.decodeResponse(framed, framed.size)
        assertArrayEquals(payload, decoded)

        // Corrupt a payload byte -> must fail CRC check
        val corrupted = framed.copyOf()
        corrupted[1] = (corrupted[1].toInt() xor 0x01).toByte()
        try {
            serial.decodeResponse(corrupted, corrupted.size)
            fail("Expected BadMessageException on corrupted CRC")
        } catch (_: BadMessageException) {
            // Expected
        }

        // Fragmented multi-read reassembly over bulk IN
        val split1 = framed.copyOfRange(0, 4)
        val split2 = framed.copyOfRange(4, framed.size)
        pipe.enqueueRx(split1)
        pipe.enqueueRx(split2)
        val reassembled = serial.getResponse(byteArrayOf(0x0F), label = "test_reassembly")
        assertArrayEquals(payload, reassembled)
    }

    @Test
    fun pathA_qualcommDownload_commandsAndChunkFraming() {
        val pipe = MockQualcommBulkPipe()
        val serial = QualcommSerial(pipe, logPackets = false)
        val download = QualcommDownload(serial)

        // 1. IsAlive: TX [0x06], RX [0x02]
        pipe.enqueueRx(hdlcFrame(byteArrayOf(0x02)))
        assertTrue(download.isAlive())
        assertArrayEquals(byteArrayOf(0x06), serial.decodeResponse(pipe.txLog[0], pipe.txLog[0].size))

        // 2. GetRKH: TX [0x18], RX [0x18, 0x01, 0x00] + 32-byte RKH
        val expectedRkh = ByteArray(0x20) { (0xA0 + it).toByte() }
        val rkhResp = ByteArray(3 + 0x20)
        rkhResp[0] = 0x18
        rkhResp[1] = 0x01
        rkhResp[2] = 0x00
        System.arraycopy(expectedRkh, 0, rkhResp, 3, 0x20)
        pipe.enqueueRx(hdlcFrame(rkhResp))

        val actualRkh = download.getRkh()
        assertArrayEquals(expectedRkh, actualRkh)
        assertArrayEquals(byteArrayOf(0x18), serial.decodeResponse(pipe.txLog[1], pipe.txLog[1].size))

        // 3. SendToPhoneMemory(0x2A000000) with 0x110 bytes -> 2 chunks: 0x100 + 0x10
        val loaderData = ByteArray(0x110) { (it and 0xFF).toByte() }
        pipe.enqueueRx(hdlcFrame(byteArrayOf(0x02)))
        pipe.enqueueRx(hdlcFrame(byteArrayOf(0x02)))

        var lastProgressBytes = 0L
        download.sendToPhoneMemory(
            address = 0x2A000000u,
            data = ByteArrayInputStream(loaderData),
            streamAvailableLength = loaderData.size.toLong()
        ) { sent, _ -> lastProgressBytes = sent }
        assertEquals(0x110L, lastProgressBytes)

        val chunk1 = serial.decodeResponse(pipe.txLog[2], pipe.txLog[2].size)
        assertEquals(0x107, chunk1.size)
        assertEquals(0x0F.toByte(), chunk1[0])
        assertEquals(0x2A000000u, BigEndian.toUInt32(chunk1, 1))
        assertEquals(0x0100u.toUShort(), BigEndian.toUInt16(chunk1, 5))

        val chunk2 = serial.decodeResponse(pipe.txLog[3], pipe.txLog[3].size)
        assertEquals(0x10 + 7, chunk2.size)
        assertEquals(0x0F.toByte(), chunk2[0])
        assertEquals(0x2A000100u, BigEndian.toUInt32(chunk2, 1))
        assertEquals(0x0010u.toUShort(), BigEndian.toUInt16(chunk2, 5))

        // 4. StartBootloader(0x2A000000): TX [0x05, 0x2A, 0x00, 0x00, 0x00], RX [0x02]
        pipe.enqueueRx(hdlcFrame(byteArrayOf(0x02)))
        download.startBootloader(0x2A000000u)
        val startCmd = serial.decodeResponse(pipe.txLog[4], pipe.txLog[4].size)
        assertArrayEquals(byteArrayOf(0x05, 0x2A, 0x00, 0x00, 0x00), startCmd)
    }

    @Test
    fun pathA_qualcommFlasher_sequenceAndFailFastDiagnostics() {
        val pipe = MockQualcommBulkPipe()
        val serial = QualcommSerial(pipe, logPackets = false)
        val flasher = QualcommFlasher(serial)

        // Hello, SetSecurityMode(0), OpenPartition(0x21), Flash 0x500 bytes (0x400 + 0x100), ClosePartition, Reboot
        pipe.enqueueRx(hdlcFrame(byteArrayOf(0x02)))
        pipe.enqueueRx(hdlcFrame(byteArrayOf(0x18)))
        pipe.enqueueRx(hdlcFrame(byteArrayOf(0x1C)))

        val ackChunk1 = ByteArray(5).apply {
            this[0] = 0x08
            ByteOperations.writeUInt32(this, 1, 0x200u)
        }
        val ackChunk2 = ByteArray(5).apply {
            this[0] = 0x08
            ByteOperations.writeUInt32(this, 1, 0x600u)
        }
        pipe.enqueueRx(hdlcFrame(ackChunk1))
        pipe.enqueueRx(hdlcFrame(ackChunk2))
        pipe.enqueueRx(hdlcFrame(byteArrayOf(0x16)))
        pipe.enqueueRx(hdlcFrame(byteArrayOf(0x0C)))

        flasher.hello()
        flasher.setSecurityMode(0)
        flasher.openPartition(0x21)

        val payload = ByteArray(0x500) { (it % 251).toByte() }
        flasher.flash(0x200u, ByteArrayInputStream(payload), payload.size.toLong())
        flasher.closePartition()
        flasher.reboot()

        val helloTx = serial.decodeResponse(pipe.txLog[0], pipe.txLog[0].size)
        assertEquals(0x01.toByte(), helloTx[0])
        assertEquals("QCOM fast download protocol host", ByteOperations.readAsciiString(helloTx, 1, 32))
        assertEquals(0x02.toByte(), helloTx[33])
        assertEquals(0x02.toByte(), helloTx[34])
        assertEquals(0x01.toByte(), helloTx[35])

        val flashTx1 = serial.decodeResponse(pipe.txLog[3], pipe.txLog[3].size)
        assertEquals(0x405, flashTx1.size)
        assertEquals(0x07.toByte(), flashTx1[0])
        assertEquals(0x200u, ByteOperations.readUInt32(flashTx1, 1))

        val flashTx2 = serial.decodeResponse(pipe.txLog[4], pipe.txLog[4].size)
        assertEquals(0x105, flashTx2.size)
        assertEquals(0x07.toByte(), flashTx2[0])
        assertEquals(0x600u, ByteOperations.readUInt32(flashTx2, 1))

        // Verify fail-fast on mismatched flash offset with zero retries
        val badPipe = MockQualcommBulkPipe()
        val badSerial = QualcommSerial(badPipe, logPackets = false)
        val badFlasher = QualcommFlasher(badSerial)
        val wrongAck = ByteArray(5).apply {
            this[0] = 0x08
            ByteOperations.writeUInt32(this, 1, 0x9999u)
        }
        badPipe.enqueueRx(hdlcFrame(wrongAck))

        try {
            badFlasher.flash(0x1000u, ByteArray(0x400))
            fail("Expected BadConnectionException on mismatched flash ACK")
        } catch (ex: BadConnectionException) {
            assertEquals(1, badPipe.txLog.size) // Zero retries
            assertEquals(0x1000L, ex.lastOffsetBytes)
            assertTrue(!ex.lastCommandHex.isNullOrBlank())
            assertTrue(!ex.lastResponseHex.isNullOrBlank())
        }
    }

    @Test
    fun pathB_qualcommSahara_getRkh_sendImage_and_zeroRetryStartProgrammer() {
        // 1. GetRKH sequence
        val rkhPipe = MockQualcommBulkPipe()
        val rkhSerial = QualcommSerial(rkhPipe, logPackets = false)
        val sahara = QualcommSahara(rkhSerial)
        assertFalse(rkhSerial.encodeCommands)
        assertFalse(rkhSerial.decodeResponses)

        val helloReq = ByteArray(0x30).apply {
            ByteOperations.writeUInt32(this, 0x00, 0x01u)
            ByteOperations.writeUInt32(this, 0x04, 0x30u)
            ByteOperations.writeUInt32(this, 0x08, 0x02u)
            ByteOperations.writeUInt32(this, 0x0C, 0x01u)
        }
        val cmdReady = ByteArray(0x08).apply {
            ByteOperations.writeUInt32(this, 0x00, 0x0Bu)
            ByteOperations.writeUInt32(this, 0x04, 0x08u)
        }
        val execResp = ByteArray(0x10).apply {
            ByteOperations.writeUInt32(this, 0x00, 0x0Eu)
            ByteOperations.writeUInt32(this, 0x04, 0x10u)
            ByteOperations.writeUInt32(this, 0x08, 0x03u)
            ByteOperations.writeUInt32(this, 0x0C, 0x20u)
        }
        val expectedRkh = ByteArray(0x20) { (0x10 + it).toByte() }

        rkhPipe.enqueueRx(helloReq)
        rkhPipe.enqueueRx(cmdReady)
        rkhPipe.enqueueRx(execResp)
        rkhPipe.enqueueRx(expectedRkh)

        val readRkh = sahara.getRkh()
        assertArrayEquals(expectedRkh, readRkh)
        // Verify HelloResponse requested Mode = Command (0x03) at offset 0x14
        assertEquals(0x02u, ByteOperations.readUInt32(rkhPipe.txLog[0], 0x00))
        assertEquals(0x03u, ByteOperations.readUInt32(rkhPipe.txLog[0], 0x14))
        // ExecuteRequest(3) and ExecuteData(3)
        assertEquals(0x0Du, ByteOperations.readUInt32(rkhPipe.txLog[1], 0x00))
        assertEquals(0x03u, ByteOperations.readUInt32(rkhPipe.txLog[1], 0x08))
        assertEquals(0x0Fu, ByteOperations.readUInt32(rkhPipe.txLog[2], 0x00))
        assertEquals(0x03u, ByteOperations.readUInt32(rkhPipe.txLog[2], 0x08))

        // 2. SendImage seek-based streaming + LoadProgrammer + zero-retry StartProgrammer failure
        val tempProg = File.createTempFile("sahara_prog", ".ede")
        try {
            val progBytes = ByteArray(256) { (it xor 0x5A).toByte() }
            tempProg.writeBytes(progBytes)

            val imgPipe = MockQualcommBulkPipe()
            val imgSerial = QualcommSerial(imgPipe, logPackets = false)
            val imgSahara = QualcommSahara(imgSerial)

            val readDataReq1 = ByteArray(0x14).apply {
                ByteOperations.writeUInt32(this, 0x00, 0x03u)
                ByteOperations.writeUInt32(this, 0x04, 0x14u)
                ByteOperations.writeUInt32(this, 0x08, 0x0Du) // ImageId
                ByteOperations.writeUInt32(this, 0x0C, 0x40u) // Offset 64
                ByteOperations.writeUInt32(this, 0x10, 0x20u) // Length 32
            }
            val endTransfer = ByteArray(0x10).apply {
                ByteOperations.writeUInt32(this, 0x00, 0x04u)
                ByteOperations.writeUInt32(this, 0x04, 0x10u)
            }
            val doneResp = ByteArray(0x0C).apply {
                ByteOperations.writeUInt32(this, 0x00, 0x06u)
                ByteOperations.writeUInt32(this, 0x04, 0x0Cu)
            }
            imgPipe.enqueueRx(helloReq)
            imgPipe.enqueueRx(readDataReq1)
            imgPipe.enqueueRx(endTransfer)
            imgPipe.enqueueRx(doneResp)

            RandomAccessFile(tempProg, "r").channel.use { ch ->
                assertTrue(imgSahara.loadProgrammer(tempProg.name, ch, tempProg.length()))
            }
            // txLog[0] = HelloResponse(ImageTransferPending), txLog[1] = bytes 0x40..0x60, txLog[2] = DoneRequest
            assertArrayEquals(progBytes.copyOfRange(0x40, 0x60), imgPipe.txLog[1])
            assertEquals(0x05u, ByteOperations.readUInt32(imgPipe.txLog[2], 0x00))

            // Zero-retry StartProgrammer test: bad response -> fails after exactly 1 write
            val failPipe = MockQualcommBulkPipe()
            val failSerial = QualcommSerial(failPipe, logPackets = false)
            val failSahara = QualcommSahara(failSerial)
            failPipe.enqueueRx(byteArrayOf(0x07, 0x00, 0x00, 0x00))
            try {
                failSahara.startProgrammer()
                fail("Expected BadConnectionException when DoneResponse is not 0x06")
            } catch (_: BadConnectionException) {
                assertEquals(1, failPipe.txLog.size) // Strictly no retries
            }
        } finally {
            tempProg.delete()
        }
    }

    @Test
    fun pathB_qualcommFirehose_testModeMagic_reset_zeroRetry_and_edPayload() {
        // 1. ConnectToProgrammerInTestMode + Reset XML
        val pipe = MockQualcommBulkPipe()
        val serial = QualcommSerial(pipe, logPackets = false).apply {
            encodeCommands = false
            decodeResponses = false
        }
        val firehose = QualcommFirehose(serial)

        pipe.enqueueRx("<data><log value=\"Chip serial num: 1234\"/></data>".toByteArray(StandardCharsets.US_ASCII))
        pipe.enqueueRx("<data><response value=\"ACK\"/></data>".toByteArray(StandardCharsets.US_ASCII))
        pipe.enqueueRx("<data><response value=\"ACK\"/></data>".toByteArray(StandardCharsets.US_ASCII))

        assertTrue(firehose.reset())
        assertTrue(pipe.closed)

        val helloTx = pipe.txLog[0]
        assertEquals(0x20C, helloTx.size)
        assertEquals(0x57503730u, ByteOperations.readUInt32(helloTx, 0x00))
        assertEquals(0x57503730u, ByteOperations.readUInt32(helloTx, 0x28))
        assertEquals(0x4445u.toUShort(), ByteOperations.readUInt16(helloTx, 0x48))
        assertEquals(0x57503730u, ByteOperations.readUInt32(helloTx, 0x208))

        val resetXml = String(pipe.txLog[1], StandardCharsets.US_ASCII)
        assertEquals("<?xml version=\"1.0\" ?><data><power value=\"reset\"/></data>", resetXml)

        // 2. Signature authentication failure must NOT retry
        val authFailPipe = MockQualcommBulkPipe()
        val authFailSerial = QualcommSerial(authFailPipe, logPackets = false).apply {
            encodeCommands = false
            decodeResponses = false
        }
        val authFailFirehose = QualcommFirehose(authFailSerial)
        authFailPipe.enqueueRx(
            "<data><response value=\"NAK\" rawmode=\"false\" />Failed to authenticate Digital Signature.</data>"
                .toByteArray(StandardCharsets.US_ASCII)
        )
        assertFalse(authFailFirehose.connectToProgrammerInTestMode())
        assertEquals(1, authFailPipe.txLog.size)

        // 3. Synthetic .edp file inspection (read-only) + streaming execution
        val edpFile = File.createTempFile("synthetic_payload", ".edp")
        try {
            val header = ByteArray(0x800)
            System.arraycopy(QualcommFirehose.VALID_REFERENCE_PAYLOAD_HEADER, 0, header, 0, 17)
            ByteOperations.writeAsciiString(header, 0x64, "12:00:00")
            ByteOperations.writeAsciiString(header, 0xC8, "2026-01-01")
            ByteOperations.writeAsciiString(header, 0x12C, "1.0")
            ByteOperations.writeAsciiString(header, 0x190, "SyntheticTest")

            fun makeMsgBlock(name: String): ByteArray {
                val block = ByteArray(0x200)
                ByteOperations.writeAsciiString(block, 0x0C, name)
                return block
            }

            // Command 0: VIP Hello (non-RAW_DATA, non-XML)
            val cmd0Hdr = makeMsgBlock("MSG_VIP_HELLO")
            val cmd0Data = ByteArray(0x200) { 0x11 }
            // Command 1: XML configure -> rawmode="true"
            val cmd1Hdr = makeMsgBlock("MSG_XML_PROGRAM")
            val cmd1Data = ByteArray(0x200)
            ByteOperations.writeAsciiString(cmd1Data, 0, "<?xml version=\"1.0\" ?><data><program/></data>")
            // Command 2: RAW_DATA_ALL
            val cmd2Hdr = makeMsgBlock("MSG_RAW_DATA_ALL")
            val cmd2Data = ByteArray(0x200) { 0x77 }

            RandomAccessFile(edpFile, "rw").use { raf ->
                raf.write(header)
                raf.write(cmd0Hdr); raf.write(cmd0Data)
                raf.write(cmd1Hdr); raf.write(cmd1Data)
                raf.write(cmd2Hdr); raf.write(cmd2Data)
            }

            // Read-only DRY RUN inspection
            RandomAccessFile(edpFile, "r").channel.use { ch ->
                val summary = QualcommFirehose.inspectEdPayload(ch, edpFile.length())
                assertTrue(summary.isValidHeader)
                assertEquals("1.0", summary.version)
                assertEquals(3, summary.commands.size)
                assertEquals("MSG_VIP_HELLO", summary.commands[0].commandName)
                assertTrue(summary.commands[1].isXml)
                assertTrue(summary.commands[2].isRawData)
            }

            // Streaming execution
            val edpPipe = MockQualcommBulkPipe()
            val edpSerial = QualcommSerial(edpPipe, logPackets = false).apply {
                encodeCommands = false
                decodeResponses = false
            }
            val edpFirehose = QualcommFirehose(edpSerial)
            edpPipe.enqueueRx("<data><response value=\"ACK\"/></data>".toByteArray(StandardCharsets.US_ASCII))
            edpPipe.enqueueRx("<data><response value=\"ACK\" rawmode=\"true\"/></data>".toByteArray(StandardCharsets.US_ASCII))
            edpPipe.enqueueRx("<data><response value=\"ACK\" rawmode=\"false\"/></data>".toByteArray(StandardCharsets.US_ASCII))

            RandomAccessFile(edpFile, "r").channel.use { ch ->
                assertTrue(edpFirehose.sendEdPayload(ch, edpFile.length()))
            }
            assertEquals(3, edpPipe.txLog.size)
            assertArrayEquals(cmd0Data, edpPipe.txLog[0])
            assertEquals("<?xml version=\"1.0\" ?><data><program/></data>", String(edpPipe.txLog[1], StandardCharsets.US_ASCII))
            assertArrayEquals(cmd2Data, edpPipe.txLog[2])
        } finally {
            edpFile.delete()
        }
    }

    @Test
    fun qualcommLoaders_hexParser_derCertRkh_and_matchEvaluation() {
        // Build a synthetic Short-header Qualcomm loader containing UTF-16LE "QHSUSB_ARMPRG"
        // and a 2-certificate contiguous DER chain (`0x30 0x82 <len_be> 0x30 0x82 ...`).
        val cert1BodyLen = 16
        val cert1 = ByteArray(cert1BodyLen + 4).apply {
            this[0] = 0x30; this[1] = 0x82.toByte()
            this[2] = 0x00; this[3] = cert1BodyLen.toByte()
            this[4] = 0x30; this[5] = 0x82.toByte()
            for (i in 6 until size) this[i] = 0x22
        }
        val cert2BodyLen = 20
        val cert2 = ByteArray(cert2BodyLen + 4).apply {
            this[0] = 0x30; this[1] = 0x82.toByte()
            this[2] = 0x00; this[3] = cert2BodyLen.toByte()
            this[4] = 0x30; this[5] = 0x82.toByte()
            for (i in 6 until size) this[i] = 0x33
        }
        val expectedRkh = MessageDigest.getInstance("SHA-256").digest(cert2)

        val binary = ByteArray(256)
        ByteOperations.writeUInt32(binary, 0x08 + 0x04, 0x2A000000u) // imageAddress
        ByteOperations.writeUnicodeString(binary, 0x40, "QHSUSB_ARMPRG")
        System.arraycopy(cert1, 0, binary, 0x80, cert1.size)
        System.arraycopy(cert2, 0, binary, 0x80 + cert1.size, cert2.size)

        // Encode synthetic binary as Intel HEX records (`:10...`)
        val hexBuilder = StringBuilder()
        var pos = 0
        while (pos < binary.size) {
            val len = (binary.size - pos).coerceAtMost(16)
            val rec = ByteArray(len + 5)
            rec[0] = len.toByte()
            rec[1] = ((pos ushr 8) and 0xFF).toByte()
            rec[2] = (pos and 0xFF).toByte()
            rec[3] = 0x00 // Data record
            System.arraycopy(binary, pos, rec, 4, len)
            var sum = 0
            for (i in 0 until len + 4) sum += (rec[i].toInt() and 0xFF)
            rec[len + 4] = ((-sum) and 0xFF).toByte()
            hexBuilder.append(':').append(HexConverter.convertHexToString(rec, "")).append('\n')
            pos += len
        }
        hexBuilder.append(":00000001FF\n")
        val hexBytes = hexBuilder.toString().toByteArray(StandardCharsets.US_ASCII)

        // Evaluate MATCH
        val matchEval = QualcommLoaders.evaluateLoaderBytes(
            displayName = "test_loader.hex",
            uriString = "content://test/loader.hex",
            rawFileBytes = hexBytes,
            phoneRootKeyHash = expectedRkh,
            requireV1Armprg = true
        )
        assertTrue(matchEval.parsedFromHex)
        assertTrue(matchEval.isV1ArmprgLoader)
        assertEquals(LoaderMatchStatus.MATCH, matchEval.matchStatus)
        assertEquals(HexConverter.convertHexToString(expectedRkh, ""), matchEval.extractedRkhHex)

        // Evaluate NO_MATCH with a different RKH
        val wrongRkh = expectedRkh.copyOf().apply { this[0] = (this[0].toInt() xor 0xFF).toByte() }
        val noMatchEval = QualcommLoaders.evaluateLoaderBytes(
            displayName = "test_loader.hex",
            uriString = "content://test/loader.hex",
            rawFileBytes = hexBytes,
            phoneRootKeyHash = wrongRkh,
            requireV1Armprg = true
        )
        assertEquals(LoaderMatchStatus.NO_MATCH, noMatchEval.matchStatus)
    }

    @Test
    fun emergencyGpt_parse_rebuildCrc_and_restoreBackupPartitions() {
        val gptBuf = ByteArray(0x4400) // MBR (0x200) + GPT Header (0x200) + 128 * 128B table (0x4000)
        val hdrOff = 0x200
        ByteOperations.writeAsciiString(gptBuf, hdrOff, "EFI PART")
        ByteOperations.writeUInt32(gptBuf, hdrOff + 0x0C, 0x5Cu) // HeaderSize = 92
        ByteOperations.writeUInt64(gptBuf, hdrOff + 0x28, 0x22uL) // FirstUsableSector
        ByteOperations.writeUInt64(gptBuf, hdrOff + 0x30, 0x10000uL) // LastUsableSector
        ByteOperations.writeUInt32(gptBuf, hdrOff + 0x50, 128u) // MaxPartitions
        ByteOperations.writeUInt32(gptBuf, hdrOff + 0x54, 128u) // EntrySize

        // Entry 0: SBL1 at higher sector (0x2000..0x20FF)
        val e0 = 0x400
        ByteOperations.writeUInt64(gptBuf, e0 + 0x20, 0x2000uL)
        ByteOperations.writeUInt64(gptBuf, e0 + 0x28, 0x20FFuL)
        ByteOperations.writeUnicodeString(gptBuf, e0 + 0x38, "SBL1", 0x48)

        // Entry 1: BACKUP_SBL1 at lower sector (0x1000..0x10FF)
        val e1 = 0x400 + 128
        ByteOperations.writeUInt64(gptBuf, e1 + 0x20, 0x1000uL)
        ByteOperations.writeUInt64(gptBuf, e1 + 0x28, 0x10FFuL)
        ByteOperations.writeUnicodeString(gptBuf, e1 + 0x38, "BACKUP_SBL1", 0x48)

        val gpt = EmergencyGpt(gptBuf)
        assertEquals(2, gpt.partitions.size)
        assertNotNull(gpt.getPartition("SBL1"))

        // restoreBackupPartitions should swap SBL1 and BACKUP_SBL1
        gpt.restoreBackupPartitions()
        assertTrue(gpt.hasChanged)
        assertEquals(0x1000uL, gpt.getPartition("SBL1")!!.firstSector)
        assertEquals(0x2000uL, gpt.getPartition("BACKUP_SBL1")!!.firstSector)

        // rebuild() must compute valid table CRC at +0x58 and header CRC at +0x10
        val rebuilt = gpt.rebuild()
        val expectedTableCrc = ByteOperations.crc32(rebuilt, 0x400, 128 * 128)
        assertEquals(expectedTableCrc, ByteOperations.readUInt32(rebuilt, hdrOff + 0x58))

        val savedHeaderCrc = ByteOperations.readUInt32(rebuilt, hdrOff + 0x10)
        val headerForVerify = rebuilt.copyOf()
        ByteOperations.writeUInt32(headerForVerify, hdrOff + 0x10, 0u)
        assertEquals(ByteOperations.crc32(headerForVerify, hdrOff, 0x5C), savedHeaderCrc)

        // Exceeding 0xF400 threshold must throw WPinternalsException
        gpt.getPartition("SBL1")!!.lastSector = 0xF400uL
        try {
            gpt.restoreBackupPartitions()
            fail("Expected WPinternalsException when lastSector >= 0xF400")
        } catch (_: WPinternalsException) {
            // Expected
        }
    }
}
