package com.example

import com.example.protocol.BigEndian
import com.example.protocol.ByteOperations
import com.example.protocol.FfuFile
import com.example.protocol.FlashOptions
import com.example.protocol.HexConverter
import com.example.protocol.LumiaFlashAppModel
import java.io.File
import java.io.RandomAccessFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Unit tests verifying exact byte-level parity with WPinternals C# methods:
 * - `ByteOperations` & `BigEndian`
 * - `Converter` (`HexConverter`)
 * - `FFU` (`FfuFile.parseFromChannel`)
 * - `LumiaFlashAppModel` packet framing (`SendFfuHeaderV1`, `SendFfuPayloadV1`, `SendFfuPayloadV2`)
 */
class ExampleUnitTest {

    @Test
    fun byteOperations_and_bigEndian_matchCSharpImplementation() {
        val buf = ByteArray(16)
        ByteOperations.writeUInt32(buf, 0, 0x12345678u)
        assertEquals(0x78.toByte(), buf[0])
        assertEquals(0x56.toByte(), buf[1])
        assertEquals(0x34.toByte(), buf[2])
        assertEquals(0x12.toByte(), buf[3])
        assertEquals(0x12345678u, ByteOperations.readUInt32(buf, 0))

        val beBytes = BigEndian.getBytes(0x12345678, 4)
        System.arraycopy(beBytes, 0, buf, 4, 4)
        assertEquals(0x12.toByte(), buf[4])
        assertEquals(0x34.toByte(), buf[5])
        assertEquals(0x56.toByte(), buf[6])
        assertEquals(0x78.toByte(), buf[7])
        assertEquals(0x12345678u, BigEndian.toUInt32(buf, 4))

        ByteOperations.writeAsciiString(buf, 8, "NOKXFR")
        assertEquals("NOKXFR", ByteOperations.readAsciiString(buf, 8, 6))
        assertEquals(8, ByteOperations.findAscii(buf, "NOKXFR"))
    }

    @Test
    fun hexConverter_roundTripsBytes() {
        val original = byteArrayOf(0x4E, 0x4F, 0x4B, 0x58, 0x46, 0x53, 0x00, 0x01)
        val hex = HexConverter.convertHexToString(original, " ")
        assertEquals("4E 4F 4B 58 46 53 00 01", hex)
        val parsed = HexConverter.convertStringToHex("4E4F4B5846530001")
        assertArrayEquals(original, parsed)
    }

    @Test
    fun ffuParser_streamsSyntheticSignedFfuHeaderAndGpt() {
        val chunkSize = 0x20000 // 128 KB
        val tempFile = File.createTempFile("synthetic_lumia1020", ".ffu")
        try {
            RandomAccessFile(tempFile, "rw").use { raf ->
                // 1. Security Header at 0x00000
                val secHeader = ByteArray(chunkSize)
                ByteOperations.writeUInt32(secHeader, 0x00, 0x20u) // SecHeaderSize = 32
                ByteOperations.writeAsciiString(secHeader, 0x04, "SignedImage ")
                ByteOperations.writeUInt32(secHeader, 0x10, (chunkSize / 1024).toUInt()) // 128 KB
                ByteOperations.writeUInt32(secHeader, 0x14, 1u) // HashAlgo
                ByteOperations.writeUInt32(secHeader, 0x18, 0x40u) // CatalogSize
                ByteOperations.writeUInt32(secHeader, 0x1C, 0x20u) // HashTableSize

                // 2. Image Header at 0x20000 (1 chunk after security header)
                val imgHeader = ByteArray(chunkSize)
                ByteOperations.writeUInt32(imgHeader, 0x00, 0x18u) // ImgHeaderSize = 24
                ByteOperations.writeAsciiString(imgHeader, 0x04, "ImageFlash  ")
                ByteOperations.writeUInt32(imgHeader, 0x10, 0x20u) // ManifestLength
                ByteOperations.writeUInt32(imgHeader, 0x14, 1u) // ImgChunkSize

                // 3. Store Header at 0x40000 (1 chunk after image header)
                val storeHeader = ByteArray(chunkSize)
                ByteOperations.writeAsciiString(storeHeader, 0x0C, "Nokia.MSM8960.P6036.1.2")
                ByteOperations.writeUInt32(storeHeader, 0xD0, 1u) // WriteDescriptorCount = 1
                ByteOperations.writeUInt32(storeHeader, 0xD4, 16u) // WriteDescriptorLength = 16
                ByteOperations.writeUInt32(storeHeader, 0xD8, 0u) // ValidateDescriptorCount = 0
                ByteOperations.writeUInt32(storeHeader, 0xDC, 0u) // ValidateDescriptorLength = 0
                // WriteDescriptor #0 at 0xF8: LocationCount=1, ChunkCount=1, DiskAccessMethod=0 (Begin), ChunkIndex=0
                ByteOperations.writeUInt32(storeHeader, 0xF8, 1u)
                ByteOperations.writeUInt32(storeHeader, 0xFC, 1u)
                ByteOperations.writeUInt32(storeHeader, 0x100, 0u)
                ByteOperations.writeUInt32(storeHeader, 0x104, 0u)

                // 4. Payload Chunk #0 at 0x60000 containing EFI PART at sector 1 (offset 0x200)
                val payloadChunk0 = ByteArray(chunkSize)
                ByteOperations.writeAsciiString(payloadChunk0, 0x200, "EFI PART")
                ByteOperations.writeUInt32(payloadChunk0, 0x200 + 72, 2u) // PartitionEntryLBA = 2
                ByteOperations.writeUInt32(payloadChunk0, 0x200 + 80, 1u) // NumberOfPartitionEntries = 1
                ByteOperations.writeUInt32(payloadChunk0, 0x200 + 84, 128u) // SizeOfPartitionEntry = 128
                // Non-zero PartitionTypeGUID at LBA 2 (offset 0x400)
                payloadChunk0[0x400] = 0x01
                ByteOperations.writeUInt32(payloadChunk0, 0x400 + 32, 0x22u) // FirstLBA
                ByteOperations.writeUInt32(payloadChunk0, 0x400 + 40, 0x100u) // LastLBA
                ByteOperations.writeUnicodeString(payloadChunk0, 0x400 + 56, "DPP")

                raf.write(secHeader)
                raf.write(imgHeader)
                raf.write(storeHeader)
                raf.write(payloadChunk0)
            }

            RandomAccessFile(tempFile, "r").channel.use { ch ->
                val ffu = FfuFile.parseFromChannel(
                    channel = ch,
                    actualFileLength = tempFile.length().toULong(),
                    uriString = tempFile.toURI().toString(),
                    displayName = tempFile.name
                )
                assertEquals("Nokia.MSM8960.P6036.1.2", ffu.platformId)
                assertEquals(chunkSize, ffu.chunkSize)
                assertEquals((3 * chunkSize).toULong(), ffu.headerSize)
                assertEquals(chunkSize.toULong(), ffu.payloadSize)
                assertEquals(1, ffu.gpt.partitions.size)
                assertEquals("DPP", ffu.gpt.partitions.first().name)
            }
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun nokxfsPacketFraming_matchesCSharpSendFfuHeaderAndPayload() {
        val dummyHeader = ByteArray(64) { 0xAA.toByte() }
        val options = FlashOptions.SkipSignatureCheck
        val request = LumiaFlashAppModel.buildFfuHeaderV1Packet(dummyHeader, options)

        assertEquals(64 + 0x20, request.size)
        assertEquals("NOKXFS", ByteOperations.readAsciiString(request, 0, 6))
        assertEquals(0x0001u.toUShort(), BigEndian.toUInt16(request, 0x06))
        assertEquals(0x0Bu, BigEndian.toUInt32(request, 0x0C))
        assertEquals((64 + 12).toUInt(), BigEndian.toUInt32(request, 0x10))
        assertEquals(64u, BigEndian.toUInt32(request, 0x18))
        assertEquals(FlashOptions.SkipSignatureCheck, request[0x1C])

        val dummyChunk = ByteArray(128) { 0x55.toByte() }
        val v1Packet = LumiaFlashAppModel.buildFfuPayloadV1Packet(dummyChunk, progress = 42, options = 0)
        assertEquals(128 + 0x1C, v1Packet.size)
        assertEquals("NOKXFS", ByteOperations.readAsciiString(v1Packet, 0, 6))
        assertEquals(0x0001u.toUShort(), BigEndian.toUInt16(v1Packet, 0x06))
        assertEquals(42.toByte(), v1Packet[0x08])
        assertEquals(0x0Cu, BigEndian.toUInt32(v1Packet, 0x0C))

        val v2Packet = LumiaFlashAppModel.buildFfuPayloadV2Packet(dummyChunk, progress = 88, options = 0)
        assertEquals(128 + 0x20, v2Packet.size)
        assertEquals("NOKXFS", ByteOperations.readAsciiString(v2Packet, 0, 6))
        assertEquals(0x0004u.toUShort(), BigEndian.toUInt16(v2Packet, 0x06))
        assertEquals(88.toByte(), v2Packet[0x08])
        assertEquals(0x1Bu, BigEndian.toUInt32(v2Packet, 0x0C))
    }

    @Test
    fun nokiaCareSuiteModel_setDeviceModeJson_matchesCSharpImplementation() {
        val params = linkedMapOf<String, Any>(
            "DeviceMode" to "Flash",
            "ResetMethod" to "HwReset"
        )
        val json = com.example.protocol.NokiaCareSuiteModel.buildJsonRpcRequest(
            id = 0,
            jsonMethod = "SetDeviceMode",
            params = params
        )
        assertEquals(
            "{\"jsonrpc\":\"2.0\",\"id\":0,\"method\":\"SetDeviceMode\",\"params\":{\"DeviceMode\":\"Flash\",\"ResetMethod\":\"HwReset\",\"MessageVersion\":0}}",
            json
        )
        assertEquals("NOKR", LumiaFlashAppModel.RebootSignature)
        assertEquals("NOKA", com.example.protocol.LumiaPhoneInfoAppModel.ContinueBootSignature)
    }
}
