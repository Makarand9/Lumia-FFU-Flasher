package com.example.mtp

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests verifying Full Universal CAB Updater (Android iutool / MTP 1.1) behavior in [MtpDuUpdater]:
 * - Transaction IDs start at 0 for OpenSession and increment by 1 per operation
 * - MtpDuDeviceService GUID `{7CCD96AE-D8B9-4A96-BB1F-2EC3B8247EC9}` verification
 * - Clean Staging (`0x9412`) command framing and response verification
 * - CAB transfer (`0x9413`) Command + Data streaming and strict USB ZLP rule `(12 + size) % maxPacketSize == 0`
 * - Start Update (`0x9411`) and graceful USB disconnect handling right after `0x9411` returns OK
 */
class MtpDuUpdaterTest {

    private class MockUpdaterTransport(
        override val maxInPacketSize: Int = 512,
        override val maxOutPacketSize: Int = 512
    ) : MtpBulkTransport {
        val outTransfers = mutableListOf<ByteArray>()
        private val inQueue = ArrayDeque<ByteArray>()
        var failNextOutAfterCount: Int? = null
        var closed = false

        fun enqueueIn(bytes: ByteArray) {
            inQueue.addLast(bytes)
        }

        override fun bulkOut(buffer: ByteArray, length: Int, timeoutMs: Int): Int {
            val failAt = failNextOutAfterCount
            if (failAt != null && outTransfers.size >= failAt) {
                return -1
            }
            outTransfers.add(buffer.copyOf(length))
            return length
        }

        override fun bulkIn(buffer: ByteArray, length: Int, timeoutMs: Int): Int {
            if (inQueue.isEmpty()) return -1
            val next = inQueue.removeFirst()
            if (next.isEmpty()) return 0
            val copyLen = next.size.coerceAtMost(length)
            System.arraycopy(next, 0, buffer, 0, copyLen)
            if (copyLen < next.size) {
                inQueue.addFirst(next.copyOfRange(copyLen, next.size))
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

    /**
     * Windows GUID `{7CCD96AE-D8B9-4A96-BB1F-2EC3B8247EC9}` in mixed-endian 16-byte wire format:
     * Data1 (LE 32): 7CCD96AE -> AE 96 CD 7C
     * Data2 (LE 16): D8B9 -> B9 D8
     * Data3 (LE 16): 4A96 -> 96 4A
     * Data4 (BE 8):  BB 1F 2E C3 B8 24 7E C9
     */
    private val mtpDuGuidBytes = byteArrayOf(
        0xAE.toByte(), 0x96.toByte(), 0xCD.toByte(), 0x7C.toByte(),
        0xB9.toByte(), 0xD8.toByte(),
        0x96.toByte(), 0x4A.toByte(),
        0xBB.toByte(), 0x1F.toByte(), 0x2E.toByte(), 0xC3.toByte(),
        0xB8.toByte(), 0x24.toByte(), 0x7E.toByte(), 0xC9.toByte()
    )

    private fun buildDeviceInfoPayload(): ByteArray = ByteArrayOutputStream().apply {
        writeUInt16LE(this, 100)
        writeUInt32LE(this, 6)
        writeUInt16LE(this, 100)
        writeMtpString(this, "microsoft.com: 1.0;")
        writeUInt16LE(this, 0)
        repeat(5) { writeUInt32LE(this, 0) }
        writeMtpString(this, "Microsoft")
        writeMtpString(this, "Lumia 950")
        writeMtpString(this, "10.0.15254.603")
        writeMtpString(this, "SN950")
    }.toByteArray()

    private fun buildServiceInfoPayload(serviceId: Int, serviceGuid: ByteArray, name: String): ByteArray =
        ByteArrayOutputStream().apply {
            writeUInt32LE(this, serviceId)
            writeUInt32LE(this, 0x00010002)
            write(ByteArray(16) { 0x11 })
            writeUInt32LE(this, 100)
            write(serviceGuid)
            writeMtpString(this, name)
        }.toByteArray()

    private fun enqueueSessionSetup(transport: MockUpdaterTransport, includeMtpDuGuid: Boolean = true) {
        // tx 0: OpenSession -> 0x201E (SessionAlreadyOpen)
        transport.enqueueIn(buildContainer(MtpDuScanner.CONTAINER_TYPE_RESPONSE, 0x201E, txId = 0))
        // tx 1: GetDeviceInfo
        transport.enqueueIn(buildContainer(MtpDuScanner.CONTAINER_TYPE_DATA, 0x1001, txId = 1, payload = buildDeviceInfoPayload()))
        transport.enqueueIn(buildContainer(MtpDuScanner.CONTAINER_TYPE_RESPONSE, 0x2001, txId = 1))
        // tx 2: GetServiceIDs -> [0x3C]
        val ids = ByteArrayOutputStream().apply {
            writeUInt32LE(this, 1)
            writeUInt32LE(this, 0x0000003C)
        }.toByteArray()
        transport.enqueueIn(buildContainer(MtpDuScanner.CONTAINER_TYPE_DATA, 0x9301, txId = 2, payload = ids))
        transport.enqueueIn(buildContainer(MtpDuScanner.CONTAINER_TYPE_RESPONSE, 0x2001, txId = 2))
        // tx 3: GetServiceInfo(0x3C)
        val guid = if (includeMtpDuGuid) mtpDuGuidBytes else ByteArray(16) { 0x42 }
        val info = buildServiceInfoPayload(0x0000003C, guid, if (includeMtpDuGuid) "MtpDuDeviceService" else "OtherService")
        transport.enqueueIn(buildContainer(MtpDuScanner.CONTAINER_TYPE_DATA, 0x9302, txId = 3, payload = info))
        transport.enqueueIn(buildContainer(MtpDuScanner.CONTAINER_TYPE_RESPONSE, 0x2001, txId = 3))
    }

    @Test
    fun cleanStaging_verifiesGuid_startsTxAtZero_andSends0x9412() {
        val transport = MockUpdaterTransport()
        enqueueSessionSetup(transport, includeMtpDuGuid = true)
        // tx 4: 0x9412 Clean Staging -> OK
        transport.enqueueIn(buildContainer(MtpDuScanner.CONTAINER_TYPE_RESPONSE, 0x2001, txId = 4))
        // tx 5: CloseSession -> OK
        transport.enqueueIn(buildContainer(MtpDuScanner.CONTAINER_TYPE_RESPONSE, 0x2001, txId = 5))

        val logs = mutableListOf<String>()
        val updater = MtpDuUpdater()
        val result = updater.executeCleanStagingOnTransport(transport) { logs.add(it) }

        assertTrue(result.succeeded)
        assertFalse(result.updateStarted)
        assertTrue(transport.closed)
        assertEquals(6, transport.outTransfers.size)

        // Verify transaction IDs start at 0 and increment by 1
        for (i in 0 until 6) {
            assertEquals("txId mismatch at index $i", i, MtpDuScanner.readUInt32LE(transport.outTransfers[i], 8))
        }
        // Verify exact 0x9412 Clean Staging command container (12 bytes, 0 params)
        val cleanCmd = transport.outTransfers[4]
        assertEquals(12, cleanCmd.size)
        assertEquals(12, MtpDuScanner.readUInt32LE(cleanCmd, 0))
        assertEquals(0x0001, MtpDuScanner.readUInt16LE(cleanCmd, 4))
        assertEquals(0x9412, MtpDuScanner.readUInt16LE(cleanCmd, 6))
        assertEquals(4, MtpDuScanner.readUInt32LE(cleanCmd, 8))
    }

    @Test
    fun cleanStaging_failsWhenMtpDuDeviceServiceGuidMissing() {
        val transport = MockUpdaterTransport()
        enqueueSessionSetup(transport, includeMtpDuGuid = false)
        // CloseSession response (won't be called since sessionOpened = false, but harmless)
        transport.enqueueIn(buildContainer(MtpDuScanner.CONTAINER_TYPE_RESPONSE, 0x2001, txId = 4))

        val updater = MtpDuUpdater()
        val result = updater.executeCleanStagingOnTransport(transport) {}

        assertFalse(result.succeeded)
        assertTrue(result.errorMessage.orEmpty().contains("MtpDuDeviceService"))
        assertTrue(transport.closed)
    }

    @Test
    fun pushCabsAndStartUpdate_appliesStrictZlpRule_andHandlesDisconnectAfter0x9411() {
        val transport = MockUpdaterTransport(maxInPacketSize = 512, maxOutPacketSize = 512)
        enqueueSessionSetup(transport, includeMtpDuGuid = true)

        // tx 4: Clean Staging (0x9412) -> OK
        transport.enqueueIn(buildContainer(MtpDuScanner.CONTAINER_TYPE_RESPONSE, 0x2001, txId = 4))
        // tx 5: File 1 (500 bytes => 12 + 500 = 512 == exact multiple of 512 -> MUST send ZLP!)
        transport.enqueueIn(buildContainer(MtpDuScanner.CONTAINER_TYPE_RESPONSE, 0x2001, txId = 5))
        // tx 6: File 2 (501 bytes => 12 + 501 = 513 != multiple of 512 -> MUST NOT send ZLP!)
        transport.enqueueIn(buildContainer(MtpDuScanner.CONTAINER_TYPE_RESPONSE, 0x2001, txId = 6))
        // tx 7: Start Update (0x9411) -> OK
        transport.enqueueIn(buildContainer(MtpDuScanner.CONTAINER_TYPE_RESPONSE, 0x2001, txId = 7))
        // No response enqueued for tx 8 CloseSession -> simulates USB disconnect right after 0x9411 OK!

        val cab1Bytes = ByteArray(500) { (it and 0xFF).toByte() }
        val cab2Bytes = ByteArray(501) { ((it * 3) and 0xFF).toByte() }
        val packages = listOf(
            CabPackageItem("exact_zlp.cab", cab1Bytes.size.toLong(), CabPackageSourceType.DOCUMENT_URI, "content://cab1"),
            CabPackageItem("no_zlp.cab", cab2Bytes.size.toLong(), CabPackageSourceType.DOCUMENT_URI, "content://cab2")
        )

        val logs = mutableListOf<String>()
        val updater = MtpDuUpdater()
        val result = updater.executePushOnTransport(
            transport = transport,
            packages = packages,
            openPackageStream = { pkg ->
                val data = if (pkg.displayName == "exact_zlp.cab") cab1Bytes else cab2Bytes
                MtpDuUpdater.OpenedCabStream(
                    inputStream = ByteArrayInputStream(data),
                    exactSizeBytes = data.size.toLong(),
                    cleanup = {}
                )
            },
            onLog = { logs.add(it) },
            onProgress = {}
        )

        assertTrue(result.succeeded)
        assertTrue(result.updateStarted)
        assertTrue("USB disconnect after 0x9411 OK must set disconnectedAfterStart=true", result.disconnectedAfterStart)
        assertEquals(2, result.filesPushed)
        assertEquals(1001L, result.bytesTransferred)
        assertTrue(transport.closed)
        assertTrue(logs.any { it.contains("phone is likely rebooting to gears") })

        // Inspect Bulk-OUT packet sequence:
        // [0] OpenSession (tx=0)
        // [1] GetDeviceInfo (tx=1)
        // [2] GetServiceIDs (tx=2)
        // [3] GetServiceInfo (tx=3)
        // [4] CleanStaging 0x9412 (tx=4)
        // [5] 0x9413 Command for cab1 (tx=5, param1=500)
        // [6] 0x9413 Data for cab1 (12 + 500 = 512 bytes, tx=5)
        // [7] ZLP (0 bytes!) because 512 % 512 == 0
        // [8] 0x9413 Command for cab2 (tx=6, param1=501)
        // [9] 0x9413 Data for cab2 (12 + 501 = 513 bytes, tx=6)
        // [10] StartUpdate 0x9411 (tx=7) — NO ZLP before this!
        // [11] CloseSession 0x1003 (tx=8)
        assertEquals(12, transport.outTransfers.size)

        // File 1: 0x9413 Command
        val cab1Cmd = transport.outTransfers[5]
        assertEquals(16, cab1Cmd.size)
        assertEquals(0x9413, MtpDuScanner.readUInt16LE(cab1Cmd, 6))
        assertEquals(5, MtpDuScanner.readUInt32LE(cab1Cmd, 8))
        assertEquals(500, MtpDuScanner.readUInt32LE(cab1Cmd, 12))

        // File 1: Data Container (512B) + ZLP (0B)
        val cab1Data = transport.outTransfers[6]
        assertEquals(512, cab1Data.size)
        assertEquals(512, MtpDuScanner.readUInt32LE(cab1Data, 0))
        assertEquals(MtpDuScanner.CONTAINER_TYPE_DATA, MtpDuScanner.readUInt16LE(cab1Data, 4))
        assertEquals(0x9413, MtpDuScanner.readUInt16LE(cab1Data, 6))
        assertEquals(5, MtpDuScanner.readUInt32LE(cab1Data, 8))
        assertArrayEquals(cab1Bytes, cab1Data.copyOfRange(12, 512))
        assertEquals("Expected 0-byte USB ZLP after 512-byte Data container", 0, transport.outTransfers[7].size)

        // File 2: 0x9413 Command + Data Container (513B) with NO ZLP
        val cab2Cmd = transport.outTransfers[8]
        assertEquals(0x9413, MtpDuScanner.readUInt16LE(cab2Cmd, 6))
        assertEquals(6, MtpDuScanner.readUInt32LE(cab2Cmd, 8))
        assertEquals(501, MtpDuScanner.readUInt32LE(cab2Cmd, 12))

        val cab2Data = transport.outTransfers[9]
        assertEquals(513, cab2Data.size)
        assertEquals(513, MtpDuScanner.readUInt32LE(cab2Data, 0))
        assertArrayEquals(cab2Bytes, cab2Data.copyOfRange(12, 513))

        // Immediately followed by Start Update (0x9411), proving no ZLP was emitted for 513B
        val startCmd = transport.outTransfers[10]
        assertEquals(12, startCmd.size)
        assertEquals(0x9411, MtpDuScanner.readUInt16LE(startCmd, 6))
        assertEquals(7, MtpDuScanner.readUInt32LE(startCmd, 8))
    }
}
