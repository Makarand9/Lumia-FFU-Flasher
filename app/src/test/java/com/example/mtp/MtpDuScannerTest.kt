package com.example.mtp

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests verifying MTP 1.1 container framing, multi-packet Data reassembly,
 * ZLP handling, and the complete read-only Steps A-E scan sequence in [MtpDuScanner].
 */
class MtpDuScannerTest {

    private class MockMtpBulkTransport(
        override val maxInPacketSize: Int = 64,
        override val maxOutPacketSize: Int = 512
    ) : MtpBulkTransport {
        val sentPackets = mutableListOf<ByteArray>()
        private val rxChunks = ArrayDeque<ByteArray>()
        var closed = false

        fun enqueueIn(chunk: ByteArray) {
            rxChunks.addLast(chunk)
        }

        override fun bulkOut(buffer: ByteArray, length: Int, timeoutMs: Int): Int {
            sentPackets.add(buffer.copyOf(length))
            return length
        }

        override fun bulkIn(buffer: ByteArray, length: Int, timeoutMs: Int): Int {
            if (rxChunks.isEmpty()) return -1
            val next = rxChunks.removeFirst()
            if (next.isEmpty()) return 0 // Simulate USB Zero-Length Packet (ZLP)
            val copyLen = next.size.coerceAtMost(length)
            System.arraycopy(next, 0, buffer, 0, copyLen)
            if (copyLen < next.size) {
                rxChunks.addFirst(next.copyOfRange(copyLen, next.size))
            }
            return copyLen
        }

        override fun close() {
            closed = true
        }
    }

    private fun buildContainer(type: Int, code: Int, txId: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        val total = 12 + payload.size
        val out = ByteArray(total)
        MtpDuScanner.writeUInt32LE(out, 0, total)
        MtpDuScanner.writeUInt16LE(out, 4, type)
        MtpDuScanner.writeUInt16LE(out, 6, code)
        MtpDuScanner.writeUInt32LE(out, 8, txId)
        if (payload.isNotEmpty()) {
            System.arraycopy(payload, 0, out, 12, payload.size)
        }
        return out
    }

    private fun writeMtpString(out: ByteArrayOutputStream, text: String) {
        if (text.isEmpty()) {
            out.write(0)
            return
        }
        val withNull = text + "\u0000"
        out.write(withNull.length and 0xFF)
        out.write(withNull.toByteArray(StandardCharsets.UTF_16LE))
    }

    private fun writeUInt16LE(out: ByteArrayOutputStream, v: Int) {
        out.write(v and 0xFF)
        out.write((v ushr 8) and 0xFF)
    }

    private fun writeUInt32LE(out: ByteArrayOutputStream, v: Int) {
        out.write(v and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 24) and 0xFF)
    }

    @Test
    fun commandContainerFormat_and_multiPacketDataReassembly_withZlp() {
        val cmd = MtpDuScanner.buildCommandContainer(
            opCode = 0x9302,
            transactionId = 7,
            params = intArrayOf(0x0000003C, 0x12345678)
        )
        assertEquals(20, cmd.size)
        assertEquals(20, MtpDuScanner.readUInt32LE(cmd, 0))
        assertEquals(0x0001, MtpDuScanner.readUInt16LE(cmd, 4))
        assertEquals(0x9302, MtpDuScanner.readUInt16LE(cmd, 6))
        assertEquals(7, MtpDuScanner.readUInt32LE(cmd, 8))
        assertEquals(0x0000003C, MtpDuScanner.readUInt32LE(cmd, 12))
        assertEquals(0x12345678, MtpDuScanner.readUInt32LE(cmd, 16))

        // Build a 128-byte Data container (total=140 bytes) split across 3 bulk-IN chunks + a ZLP + Response
        val transport = MockMtpBulkTransport(maxInPacketSize = 64)
        val payload = ByteArray(116) { (it xor 0x3A).toByte() } // 12 + 116 = 128 bytes (exact multiple of 64!)
        val dataContainer = buildContainer(MtpDuScanner.CONTAINER_TYPE_DATA, 0x1001, txId = 1, payload = payload)
        val respContainer = buildContainer(MtpDuScanner.CONTAINER_TYPE_RESPONSE, 0x2001, txId = 1)

        transport.enqueueIn(dataContainer.copyOfRange(0, 64))
        transport.enqueueIn(dataContainer.copyOfRange(64, 128))
        transport.enqueueIn(ByteArray(0)) // ZLP after exact 64B boundary
        transport.enqueueIn(respContainer)

        val scanner = MtpDuScanner()
        // Use executeScanOnTransport helper or test via single-step OpenSession -> verify ZLP path directly
        // Enqueue OpenSession (0x201E), GetDeviceInfo (multi-packet + ZLP), GetServiceIDs (0), CloseSession (0x2001)
        val scanTransport = MockMtpBulkTransport(maxInPacketSize = 64)
        scanTransport.enqueueIn(buildContainer(MtpDuScanner.CONTAINER_TYPE_RESPONSE, 0x201E, txId = 1))
        scanTransport.enqueueIn(dataContainer.copyOfRange(0, 64))
        scanTransport.enqueueIn(dataContainer.copyOfRange(64, 128))
        scanTransport.enqueueIn(ByteArray(0)) // ZLP
        scanTransport.enqueueIn(buildContainer(MtpDuScanner.CONTAINER_TYPE_RESPONSE, 0x2001, txId = 2))
        // Empty GetServiceIDs (count=0)
        scanTransport.enqueueIn(buildContainer(MtpDuScanner.CONTAINER_TYPE_DATA, 0x9301, txId = 3, payload = ByteArray(4)))
        scanTransport.enqueueIn(buildContainer(MtpDuScanner.CONTAINER_TYPE_RESPONSE, 0x2001, txId = 3))
        // CloseSession
        scanTransport.enqueueIn(buildContainer(MtpDuScanner.CONTAINER_TYPE_RESPONSE, 0x2001, txId = 4))

        val logs = mutableListOf<String>()
        val summary = scanner.executeScanOnTransport(scanTransport, "Lumia 1020") { logs.add(it) }
        assertTrue(summary.succeeded)
        assertTrue(scanTransport.closed)
        assertTrue(logs.any { it.contains("0x201E (SessionAlreadyOpen)") })
        assertTrue(logs.any { it.contains("payload=116 bytes") })
        // Transaction IDs must start at 1 and increment strictly
        assertEquals(4, scanTransport.sentPackets.size)
        for (i in 0 until 4) {
            assertEquals(i + 1, MtpDuScanner.readUInt32LE(scanTransport.sentPackets[i], 8))
        }
    }

    @Test
    fun fullReadOnlyScanSequence_parsesServicesAndDumpsMtpDuCapabilitiesAndStorages() {
        val transport = MockMtpBulkTransport(maxInPacketSize = 512)

        // Step A: OpenSession (0x1002, [1]) -> 0x2001 OK
        transport.enqueueIn(buildContainer(MtpDuScanner.CONTAINER_TYPE_RESPONSE, 0x2001, txId = 1))

        // Step B: GetDeviceInfo (0x1001)
        val devInfo = ByteArrayOutputStream().apply {
            writeUInt16LE(this, 100) // StandardVersion
            writeUInt32LE(this, 6) // VendorExtID
            writeUInt16LE(this, 100) // MTPVersion
            writeMtpString(this, "microsoft.com: 1.0;")
            writeUInt16LE(this, 0) // FunctionalMode
            // OperationsSupported: 0x1001, 0x9301, 0x9302, 0x9303
            writeUInt32LE(this, 4)
            writeUInt16LE(this, 0x1001)
            writeUInt16LE(this, 0x9301)
            writeUInt16LE(this, 0x9302)
            writeUInt16LE(this, 0x9303)
            // Events, DevProps, CaptureFormats, PlaybackFormats (all empty)
            repeat(4) { writeUInt32LE(this, 0) }
            writeMtpString(this, "Nokia")
            writeMtpString(this, "Lumia 1020")
            writeMtpString(this, "8.10.14219.341")
            writeMtpString(this, "SN12345678")
        }.toByteArray()
        transport.enqueueIn(buildContainer(MtpDuScanner.CONTAINER_TYPE_DATA, 0x1001, txId = 2, payload = devInfo))
        transport.enqueueIn(buildContainer(MtpDuScanner.CONTAINER_TYPE_RESPONSE, 0x2001, txId = 2))

        // Step C: GetServiceIDs (0x9301) -> 2 services: 0x0000003B (Status), 0x0000003C (MtpDu)
        val svcIds = ByteArrayOutputStream().apply {
            writeUInt32LE(this, 2)
            writeUInt32LE(this, 0x0000003B)
            writeUInt32LE(this, 0x0000003C)
        }.toByteArray()
        transport.enqueueIn(buildContainer(MtpDuScanner.CONTAINER_TYPE_DATA, 0x9301, txId = 3, payload = svcIds))
        transport.enqueueIn(buildContainer(MtpDuScanner.CONTAINER_TYPE_RESPONSE, 0x2001, txId = 3))

        // Step D1: GetServiceInfo (0x9302, 0x3B) -> "Status" (non-DU)
        val statusSvcInfo = buildServiceInfoPayload(
            serviceId = 0x0000003B,
            storageId = 0x00010001,
            pGuidSeed = 0x10,
            version = 100,
            guidSeed = 0x20,
            name = "Status"
        )
        transport.enqueueIn(buildContainer(MtpDuScanner.CONTAINER_TYPE_DATA, 0x9302, txId = 4, payload = statusSvcInfo))
        transport.enqueueIn(buildContainer(MtpDuScanner.CONTAINER_TYPE_RESPONSE, 0x2001, txId = 4))

        // Step D2: GetServiceInfo (0x9302, 0x3C) -> "MtpDuService" (MATCH!)
        val duSvcInfo = buildServiceInfoPayload(
            serviceId = 0x0000003C,
            storageId = 0x00010002,
            pGuidSeed = 0x30,
            version = 200,
            guidSeed = 0x40,
            name = "MtpDuService"
        )
        transport.enqueueIn(buildContainer(MtpDuScanner.CONTAINER_TYPE_DATA, 0x9302, txId = 5, payload = duSvcInfo))
        transport.enqueueIn(buildContainer(MtpDuScanner.CONTAINER_TYPE_RESPONSE, 0x2001, txId = 5))

        // Step D2b: GetServiceCapabilities (0x9303, 0x3C)
        val capsPayload = byteArrayOf(0x01, 0x00, 0x00, 0x00, 0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte())
        transport.enqueueIn(buildContainer(MtpDuScanner.CONTAINER_TYPE_DATA, 0x9303, txId = 6, payload = capsPayload))
        transport.enqueueIn(buildContainer(MtpDuScanner.CONTAINER_TYPE_RESPONSE, 0x2001, txId = 6))

        // Step D2c: GetStorageIDs (0x1004) -> [0x00010001, 0x00020001]
        val storageIds = ByteArrayOutputStream().apply {
            writeUInt32LE(this, 2)
            writeUInt32LE(this, 0x00010001)
            writeUInt32LE(this, 0x00020001)
        }.toByteArray()
        transport.enqueueIn(buildContainer(MtpDuScanner.CONTAINER_TYPE_DATA, 0x1004, txId = 7, payload = storageIds))
        transport.enqueueIn(buildContainer(MtpDuScanner.CONTAINER_TYPE_RESPONSE, 0x2001, txId = 7))

        // Step E: CloseSession (0x1003)
        transport.enqueueIn(buildContainer(MtpDuScanner.CONTAINER_TYPE_RESPONSE, 0x2001, txId = 8))

        val logs = mutableListOf<String>()
        val scanner = MtpDuScanner()
        val summary = scanner.executeScanOnTransport(transport, "Nokia Lumia 1020") { logs.add(it) }
        val joined = logs.joinToString("\n")

        assertTrue(summary.succeeded)
        assertEquals("Lumia 1020", summary.deviceModel)
        assertEquals(2, summary.serviceCount)
        assertEquals(listOf("0x0000003C (MtpDuService)"), summary.matchedUpdateServices)
        assertEquals(listOf(0x00010001, 0x00020001), summary.storageIds)
        assertTrue(transport.closed)

        // Verify exact opcode sequence and strictly read-only opcodes
        val sentOpCodes = transport.sentPackets.map { MtpDuScanner.readUInt16LE(it, 6) }
        assertEquals(
            listOf(0x1002, 0x1001, 0x9301, 0x9302, 0x9302, 0x9303, 0x1004, 0x1003),
            sentOpCodes
        )
        // Verify OpenSession param = 1
        assertEquals(1, MtpDuScanner.readUInt32LE(transport.sentPackets[0], 12))
        // Verify GetServiceCapabilities param = 0x3C
        assertEquals(0x0000003C, MtpDuScanner.readUInt32LE(transport.sentPackets[5], 12))

        // Verify full hex dump of capabilities & storage IDs appeared in log
        assertTrue(joined.contains("DE AD BE EF"))
        assertTrue(joined.contains("0x00010001"))
        assertTrue(joined.contains("0x00020001"))
        assertTrue(joined.contains("MtpDuService"))
        assertTrue(joined.contains("CloseSession response: 0x2001 (OK)"))
    }

    private fun buildServiceInfoPayload(
        serviceId: Int,
        storageId: Int,
        pGuidSeed: Int,
        version: Int,
        guidSeed: Int,
        name: String
    ): ByteArray {
        return ByteArrayOutputStream().apply {
            writeUInt32LE(this, serviceId)
            writeUInt32LE(this, storageId)
            write(ByteArray(16) { (pGuidSeed + it).toByte() })
            writeUInt32LE(this, version)
            write(ByteArray(16) { (guidSeed + it).toByte() })
            writeMtpString(this, name)
        }.toByteArray()
    }
}
