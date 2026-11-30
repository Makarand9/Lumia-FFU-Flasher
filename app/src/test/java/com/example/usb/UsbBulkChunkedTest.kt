package com.example.usb

import com.example.mtp.MtpBulkTransport
import com.example.mtp.MtpDuScanner
import com.example.mtp.MtpDuUpdater
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * JVM unit tests verifying Android's 16,384-byte (`MAX_USBFS_BUFFER_SIZE`) `bulkTransfer`
 * chunking and retry rules for both the FFU Flasher and the MTP CAB Updater.
 */
class UsbBulkChunkedTest {

    @Test
    fun writeBulkChunked_ffuCombinedHeader917536Bytes_neverExceeds16384AndPreservesAllBytes() {
        val totalLen = 917_536
        val payload = ByteArray(totalLen) { ((it * 31) and 0xFF).toByte() }
        val received = ByteArrayOutputStream(totalLen)
        val sliceSizes = mutableListOf<Int>()

        val written = AndroidUsbConnection.writeBulkChunkedInternal(
            data = payload,
            startOffset = 0,
            length = totalLen,
            onError = { off, len, res, _ ->
                fail("Unexpected error at offset=$off len=$len res=$res")
                throw AssertionError()
            }
        ) { buf, off, sliceLen ->
            assertTrue("Slice exceeded 16,384 bytes: $sliceLen", sliceLen <= 16_384)
            sliceSizes.add(sliceLen)
            received.write(buf, off, sliceLen)
            sliceLen
        }

        assertEquals(totalLen, written)
        assertEquals(57, sliceSizes.size) // 56 * 16384 = 917,504 + 1 * 32 = 917,536
        assertEquals(32, sliceSizes.last())
        assertArrayEquals(payload, received.toByteArray())
    }

    @Test
    fun writeBulkChunked_nokxPayloadChunk2359296Bytes_neverExceeds16384() {
        val totalLen = 2_359_296
        val payload = ByteArray(totalLen) { ((it * 13) and 0xFF).toByte() }
        var sliceCount = 0
        var maxSliceSeen = 0

        val written = AndroidUsbConnection.writeBulkChunkedInternal(
            data = payload,
            startOffset = 0,
            length = totalLen,
            onError = { off, len, res, _ ->
                fail("Unexpected error at offset=$off len=$len res=$res")
                throw AssertionError()
            }
        ) { _, _, sliceLen ->
            sliceCount++
            if (sliceLen > maxSliceSeen) maxSliceSeen = sliceLen
            sliceLen
        }

        assertEquals(totalLen, written)
        assertEquals(16_384, maxSliceSeen)
        assertEquals(144, sliceCount) // 144 * 16384 = 2,359,296
    }

    @Test
    fun writeBulkChunked_retriesFailedSliceUpTo3TimesThenSucceedsOrThrows() {
        val data = ByteArray(32_768) { (it and 0xFF).toByte() }
        var failCountOnSecondSlice = 0

        // Succeeds on 3rd retry (4th attempt) for slice #2
        val written = AndroidUsbConnection.writeBulkChunkedInternal(
            data = data,
            startOffset = 0,
            length = data.size,
            onError = { _, _, _, _ ->
                fail("Should have recovered within 3 retries")
                throw AssertionError()
            }
        ) { _, off, sliceLen ->
            if (off == 16_384 && failCountOnSecondSlice < 3) {
                failCountOnSecondSlice++
                -1
            } else {
                sliceLen
            }
        }
        assertEquals(32_768, written)
        assertEquals(3, failCountOnSecondSlice)

        // Fails after 3 retries (4 total attempts) when slice continuously returns -1
        var persistentAttempts = 0
        var errorCalled = false
        try {
            AndroidUsbConnection.writeBulkChunkedInternal(
                data = data,
                startOffset = 0,
                length = data.size,
                onError = { off, len, res, totalWritten ->
                    errorCalled = true
                    assertEquals(16_384, off)
                    assertEquals(16_384, len)
                    assertEquals(-1, res)
                    assertEquals(16_384, totalWritten)
                    throw IllegalStateException("Expected failure")
                }
            ) { _, off, sliceLen ->
                if (off == 16_384) {
                    persistentAttempts++
                    -1
                } else {
                    sliceLen
                }
            }
            fail("Expected IllegalStateException after retries exhausted")
        } catch (_: IllegalStateException) {
            // Expected
        }
        assertTrue(errorCalled)
        assertEquals(4, persistentAttempts) // 1 initial attempt + 3 retries
    }

    @Test
    fun mtpDuUpdater_streamsCabInChunksAtMost16384Bytes() {
        assertTrue(
            "MtpDuUpdater.STREAM_CHUNK_BYTES must be <= 16,384",
            MtpDuUpdater.STREAM_CHUNK_BYTES <= 16_384
        )

        val cabBytes = ByteArray(40_000) { ((it * 7) and 0xFF).toByte() }
        val outLengths = mutableListOf<Int>()

        val transport = object : MtpBulkTransport {
            override val maxInPacketSize: Int = 512
            override val maxOutPacketSize: Int = 512
            private var respSent = false

            override fun bulkOut(buffer: ByteArray, length: Int, timeoutMs: Int): Int {
                assertTrue("MTP bulkOut exceeded 16,384 bytes: $length", length <= 16_384)
                outLengths.add(length)
                return length
            }

            override fun bulkIn(buffer: ByteArray, length: Int, timeoutMs: Int): Int {
                if (respSent) return -1
                respSent = true
                val resp = ByteArray(12)
                MtpDuScanner.writeUInt32LE(resp, 0, 12)
                MtpDuScanner.writeUInt16LE(resp, 4, MtpDuScanner.CONTAINER_TYPE_RESPONSE)
                MtpDuScanner.writeUInt16LE(resp, 6, MtpDuScanner.RESP_OK)
                MtpDuScanner.writeUInt32LE(resp, 8, 0)
                System.arraycopy(resp, 0, buffer, 0, resp.size)
                return resp.size
            }

            override fun close() {}
        }

        val updater = MtpDuUpdater()
        val code = updater.sendCabFile0x9413(
            transport = transport,
            fileName = "test.cab",
            fileSizeBytes = cabBytes.size.toLong(),
            inputStream = ByteArrayInputStream(cabBytes),
            onLog = {},
            onFileProgress = {}
        )

        assertEquals(MtpDuScanner.RESP_OK, code)
        assertTrue(outLengths.all { it <= 16_384 })
        // 16B command + 16384B + 16384B + 7244B = 40012B data container
        assertEquals(listOf(16, 16_384, 16_384, 7_244), outLengths)
    }
}
