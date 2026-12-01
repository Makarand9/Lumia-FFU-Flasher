package com.example.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class SimpleIoModelTest {

    private class FakeSimpleIoTransport(
        private val rxQueue: ArrayDeque<ByteArray> = ArrayDeque()
    ) : SimpleIoTransport {
        val writes = mutableListOf<ByteArray>()

        override fun write(data: ByteArray, length: Int, timeoutMs: Int) {
            assertTrue("Single SimpleIO write must never exceed 16,384 bytes (was $length)", length <= 16_384)
            writes.add(data.copyOf(length))
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
            val next = rxQueue.removeFirstOrNull() ?: return -1
            val copyLen = minOf(next.size, length)
            System.arraycopy(next, 0, buffer, offset, copyLen)
            return copyLen
        }
    }

    private fun encode7BitLengthString(text: String): ByteArray {
        val utf8 = text.toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream()
        var v = utf8.size
        while (v >= 0x80) {
            out.write((v and 0x7F) or 0x80)
            v = v ushr 7
        }
        out.write(v)
        out.write(utf8)
        return out.toByteArray()
    }

    private fun buildIdResponse(
        curPosition: Long,
        protocolGuid: ByteArray,
        deviceUniqueId: ByteArray,
        friendlyName: String
    ): ByteArray {
        val out = ByteArrayOutputStream()
        val posBytes = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(curPosition).array()
        out.write(posBytes)
        out.write(protocolGuid)
        out.write(deviceUniqueId)
        out.write(encode7BitLengthString(friendlyName))
        return out.toByteArray()
    }

    @Test
    fun readId_sends0x01AndParsesAllFieldsIncludingFastFlashAndClientVersion() {
        val protoGuid = ByteArray(16) { i -> (i + 1).toByte() }
        protoGuid[0] = 0x02 // fastFlash = true (>= 1)
        protoGuid[14] = 0x04 // clientVersion = 4 + 1 = 5
        val uniqueGuid = ByteArray(16) { i -> (0xA0 + i).toByte() }
        val response = buildIdResponse(
            curPosition = 0x0000_0001_0002_0003L,
            protocolGuid = protoGuid,
            deviceUniqueId = uniqueGuid,
            friendlyName = "Nokia.MSM8960.P6036.1.2"
        )

        val transport = FakeSimpleIoTransport(ArrayDeque(listOf(response)))
        val model = SimpleIoModel(transport)

        val info = model.readId()

        assertEquals(1, transport.writes.size)
        assertArrayEquals(byteArrayOf(SioOpcode.SIO_ID), transport.writes[0])
        assertEquals(0x0000_0001_0002_0003L, info.curPosition)
        assertTrue(info.fastFlash)
        assertEquals(5, info.clientVersion)
        assertEquals("Nokia.MSM8960.P6036.1.2", info.deviceFriendlyName)
        assertTrue(info.protocolGuid.startsWith("{"))
        assertTrue(info.deviceUniqueId.startsWith("{"))
    }

    @Test
    fun parseIdPayload_handlesMultiByte7BitStringLengthAndFastFlashFalse() {
        val protoGuid = ByteArray(16) { 0x00 }
        protoGuid[0] = 0x00 // fastFlash = false
        protoGuid[14] = 0x00 // clientVersion = 1
        val uniqueGuid = ByteArray(16) { 0x11 }
        val longName = "Microsoft.Lumia." + "X".repeat(140)
        val response = buildIdResponse(0L, protoGuid, uniqueGuid, longName)

        val info = SimpleIoModel.parseIdPayload(response)

        assertFalse(info.fastFlash)
        assertEquals(1, info.clientVersion)
        assertEquals(longName, info.deviceFriendlyName)
    }

    @Test
    fun flashFfuStream_streamsFramed16KbPacketsHandlesLogAndNackAndSendsEofThenReboot() {
        // Total FFU size = 16,380 + 500 = 16,880 bytes -> 2 framed packets
        val ffuData = ByteArray(16_880) { i -> (i and 0xFF).toByte() }
        val logPacket = byteArrayOf(SioOpcode.SIO_LOG) + encode7BitLengthString("Writing GPT header")

        val transport = FakeSimpleIoTransport(
            ArrayDeque(
                listOf(
                    // Packet 0: first receives SioLog, then SioNack (retry!), then SioAck
                    logPacket,
                    byteArrayOf(SioOpcode.SIO_NACK),
                    byteArrayOf(SioOpcode.SIO_ACK),
                    // Packet 1: SioAck immediately
                    byteArrayOf(SioOpcode.SIO_ACK),
                    // EOF 4-byte LE 0 marker: SioAck
                    byteArrayOf(SioOpcode.SIO_ACK)
                )
            )
        )

        val model = SimpleIoModel(transport)
        var readOffset = 0
        val capturedLogs = mutableListOf<String>()
        val stats = model.flashFfuStream(
            totalSizeBytes = ffuData.size.toLong(),
            readNextChunk = { dest, maxLen ->
                val remaining = ffuData.size - readOffset
                if (remaining <= 0) 0 else {
                    val n = minOf(maxLen, remaining)
                    System.arraycopy(ffuData, readOffset, dest, 0, n)
                    readOffset += n
                    n
                }
            },
            onLog = { capturedLogs.add(it) }
        )

        assertEquals(ffuData.size.toLong(), stats.bytesSent)
        assertEquals(2, stats.packetsSent)
        assertEquals(1, stats.retriesUsed)
        assertTrue(stats.deviceLogs.any { it.contains("Writing GPT header") })

        // Writes: [0]=0x02, [1]=pkt0, [2]=pkt0 retry, [3]=pkt1, [4]=EOF 00 00 00 00, [5]=0x0A reboot
        assertEquals(6, transport.writes.size)
        assertArrayEquals(byteArrayOf(SioOpcode.SIO_FLASH), transport.writes[0])
        assertEquals(16_384, transport.writes[1].size)
        assertArrayEquals(transport.writes[1], transport.writes[2]) // exact retry
        assertEquals(4 + 500, transport.writes[3].size)
        assertEquals(
            500,
            ByteBuffer.wrap(transport.writes[3], 0, 4).order(ByteOrder.LITTLE_ENDIAN).int
        )
        assertArrayEquals(byteArrayOf(0x00, 0x00, 0x00, 0x00), transport.writes[4])
        assertArrayEquals(byteArrayOf(SioOpcode.SIO_REBOOT), transport.writes[5])
    }

    @Test
    fun flashFfuStream_surfacesSioErrMessageCleanlyWithoutReboot() {
        val ffuData = ByteArray(1024) { 0x5A }
        val errPacket = byteArrayOf(SioOpcode.SIO_ERR) + encode7BitLengthString("FFU signature verification failed")
        val transport = FakeSimpleIoTransport(ArrayDeque(listOf(errPacket)))
        val model = SimpleIoModel(transport)
        var cursor = 0

        try {
            model.flashFfuStream(
                totalSizeBytes = ffuData.size.toLong(),
                readNextChunk = { dest, maxLen ->
                    val n = minOf(maxLen, ffuData.size - cursor)
                    System.arraycopy(ffuData, cursor, dest, 0, n)
                    cursor += n
                    n
                }
            )
            fail("Expected WPinternalsException on SioErr (0x06)")
        } catch (ex: WPinternalsException) {
            assertTrue(ex.message!!.contains("FFU signature verification failed"))
        }

        // Must NOT send SioReboot (0x0A) after SioErr
        assertFalse(transport.writes.any { it.size == 1 && it[0] == SioOpcode.SIO_REBOOT })
    }

    @Test
    fun rebootAndMassStorage_sendExactSingleByteOpcodes() {
        val transport = FakeSimpleIoTransport()
        val model = SimpleIoModel(transport)

        model.reboot()
        model.switchToMassStorage()

        assertEquals(2, transport.writes.size)
        assertArrayEquals(byteArrayOf(0x0A), transport.writes[0])
        assertArrayEquals(byteArrayOf(0x0B), transport.writes[1])
    }
}
