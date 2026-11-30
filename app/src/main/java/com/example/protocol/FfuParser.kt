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

package com.example.protocol

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * Represents a parsed GPT partition entry from the FFU GPT sectors (0x01..0x21).
 * Note: `GPT.cs` and `Partition.cs` were referenced in `FFU.cs` (`byte[] GPTBuffer = GetSectors(0x01, 0x21); GPT = new GPT(GPTBuffer);`)
 * and `LumiaFlashRomViewModel.cs`, but not included in the uploaded attachment set.
 * Standard EFI GPT header ("EFI PART") and 128-byte partition entry layout are used here and marked TODO(UNVERIFIED) for internal WPinternals GPT helper methods.
 */
data class GptPartition(
    val name: String,
    val firstSector: ULong,
    val lastSector: ULong
) {
    val sizeInSectors: ULong
        get() = if (lastSector >= firstSector) (lastSector - firstSector + 1uL) else 0uL
}

/**
 * TODO(UNVERIFIED): `GPT.cs` was not present in the uploaded C# files.
 * The caller in `FFU.cs` (`byte[] GPTBuffer = GetSectors(0x01, 0x21); GPT = new GPT(GPTBuffer);`)
 * and `LumiaFlashAppModel.cs` (`uint? HeaderOffset = ByteOperations.FindAscii(Buffer, "EFI PART");`)
 * confirms `GPTBuffer` starts at sector 1 with `"EFI PART"`.
 */
class GptTable(gptBuffer: ByteArray) {
    val partitions: List<GptPartition>

    init {
        val list = mutableListOf<GptPartition>()
        val headerOffset = ByteOperations.findAscii(gptBuffer, "EFI PART")
        if (headerOffset != null && headerOffset + 92 <= gptBuffer.size) {
            val numEntries = ByteOperations.readUInt32(gptBuffer, headerOffset + 80).toInt().coerceAtMost(256)
            val entrySize = ByteOperations.readUInt32(gptBuffer, headerOffset + 84).toInt().coerceAtLeast(128)
            // Sector 1 is the GPT Header (512 bytes); Sector 2 (offset 0x200 from Sector 1) is the Partition Entry Array
            val entriesStart = headerOffset + 0x200
            for (i in 0 until numEntries) {
                val entryOffset = entriesStart + (i * entrySize)
                if (entryOffset + 128 > gptBuffer.size) break
                // Check if PartitionTypeGUID is all zero
                var isZero = true
                for (b in 0 until 16) {
                    if (gptBuffer[entryOffset + b] != 0.toByte()) {
                        isZero = false
                        break
                    }
                }
                if (isZero) continue
                val firstLba = ByteOperations.readUInt64(gptBuffer, entryOffset + 32)
                val lastLba = ByteOperations.readUInt64(gptBuffer, entryOffset + 40)
                val rawName = ByteOperations.readUnicodeString(gptBuffer, entryOffset + 56, 72)
                    .trimEnd('\u0000', ' ')
                if (rawName.isNotEmpty()) {
                    list.add(GptPartition(rawName, firstLba, lastLba))
                }
            }
        }
        partitions = list
    }

    /**
     * Original C#: `GPT.GetPartition(string Name)` (referenced in `FFU.cs` line 322)
     */
    fun getPartition(name: String): GptPartition? {
        return partitions.find { it.name.equals(name, ignoreCase = true) }
    }
}

/**
 * Ported from `Models/FFU.cs`: `WPinternals.FFU`
 * Streams the `.ffu` file via Android `ParcelFileDescriptor` / `FileChannel` so the multi-GB payload is never loaded into RAM.
 */
class FfuFile(
    val uriString: String,
    val displayName: String,
    val fileLengthBytes: ULong,
    val chunkSize: Int,
    val securityHeader: ByteArray,
    val imageHeader: ByteArray,
    val storeHeader: ByteArray,
    val platformId: String,
    val writeDescriptorCount: Int,
    val writeDescriptorLength: UInt,
    val validateDescriptorLength: UInt,
    val chunkIndexes: Array<Int?>,
    val headerSize: ULong,
    val totalChunkCount: ULong,
    val payloadSize: ULong,
    val totalSize: ULong,
    val gpt: GptTable,
    val firmwareVersion: String?,
    val platformIds: List<String> = if (platformId.isNotBlank()) listOf(platformId) else emptyList()
) {
    /**
     * Returns the combined FFU headers (`SecurityHeader + ImageHeader + StoreHeader`) sent by `SendFfuHeaderV1`.
     * Original C#: `LumiaFlashAppModel.FlashFFU` reads `CombinedFFUHeaderSize = FFU.HeaderSize` from offset 0 of the FFU file.
     */
    fun getCombinedHeaderBytes(): ByteArray {
        val combined = ByteArray(securityHeader.size + imageHeader.size + storeHeader.size)
        System.arraycopy(securityHeader, 0, combined, 0, securityHeader.size)
        System.arraycopy(imageHeader, 0, combined, securityHeader.size, imageHeader.size)
        System.arraycopy(storeHeader, 0, combined, securityHeader.size + imageHeader.size, storeHeader.size)
        return combined
    }

    companion object {
        /**
         * Original C#: `FFU.RoundUpToChunks(UInt32 Size)` in `Models/FFU.cs`
         */
        fun roundUpToChunks(size: UInt, chunkSize: Int): Int {
            val chunkSizeU = chunkSize.toUInt()
            return if ((size % chunkSizeU) > 0u) {
                (((size / chunkSizeU) + 1u) * chunkSizeU).toInt()
            } else {
                size.toInt()
            }
        }

        /**
         * Original C#: `FFU.GetChunkIndexFromSectorIndex(int SectorIndex)` in `Models/FFU.cs`
         */
        fun getChunkIndexFromSectorIndex(sectorIndex: Int, chunkSize: Int): Int {
            val sectorsPerChunk = chunkSize / 0x200
            return sectorIndex / sectorsPerChunk
        }

        /**
         * Original C#: `FFU.GetSectorNumberInChunkFromSectorIndex(int SectorIndex)` in `Models/FFU.cs`
         */
        fun getSectorNumberInChunkFromSectorIndex(sectorIndex: Int, chunkSize: Int): Int {
            val sectorsPerChunk = chunkSize / 0x200
            return sectorIndex % sectorsPerChunk
        }

        private fun readFullyAt(channel: FileChannel, position: Long, dest: ByteArray) {
            var totalRead = 0
            val buf = ByteBuffer.wrap(dest)
            while (totalRead < dest.size) {
                val r = channel.read(buf, position + totalRead)
                if (r <= 0) break
                totalRead += r
            }
            if (totalRead < dest.size) {
                throw WPinternalsException(
                    "Bad FFU file",
                    "Unexpected EOF reading ${dest.size} bytes at offset 0x${position.toString(16)}"
                )
            }
        }

        /**
         * Original C#: `FFU.GetChunk(byte[] Chunk, int ChunkIndex)` in `Models/FFU.cs`
         */
        private fun getChunk(
            channel: FileChannel,
            baseOffset: Long,
            chunkSize: Int,
            chunkIndexes: Array<Int?>,
            chunkBuffer: ByteArray,
            chunkIndex: Int
        ) {
            val mapped = if (chunkIndex in chunkIndexes.indices) chunkIndexes[chunkIndex] else null
            if (mapped == null) {
                chunkBuffer.fill(0)
            } else {
                val offset = baseOffset + (mapped.toLong() * chunkSize.toLong())
                readFullyAt(channel, offset, chunkBuffer)
            }
        }

        /**
         * Original C#: `FFU.GetSectors(int StartSector, int SectorCount)` in `Models/FFU.cs`
         */
        private fun getSectors(
            channel: FileChannel,
            baseOffset: Long,
            chunkSize: Int,
            chunkIndexes: Array<Int?>,
            startSector: Int,
            sectorCount: Int
        ): ByteArray {
            val firstChunk = getChunkIndexFromSectorIndex(startSector, chunkSize)
            val lastChunk = getChunkIndexFromSectorIndex(startSector + sectorCount - 1, chunkSize)
            val buffer = ByteArray(chunkSize)
            val result = ByteArray(sectorCount * 0x200)
            var resultOffset = 0

            for (j in firstChunk..lastChunk) {
                getChunk(channel, baseOffset, chunkSize, chunkIndexes, buffer, j)
                var firstSector = 0
                var lastSector = (chunkSize / 0x200) - 1
                if (j == firstChunk) {
                    firstSector = getSectorNumberInChunkFromSectorIndex(startSector, chunkSize)
                }
                if (j == lastChunk) {
                    lastSector = getSectorNumberInChunkFromSectorIndex(startSector + sectorCount - 1, chunkSize)
                }
                val offset = firstSector * 0x200
                val size = (lastSector - firstSector + 1) * 0x200
                System.arraycopy(buffer, offset, result, resultOffset, size)
                resultOffset += size
            }
            return result
        }

        /**
         * Original C#: `FFU.GetFirmwareVersion()` in `Models/FFU.cs`
         */
        private fun getFirmwareVersion(
            channel: FileChannel,
            baseOffset: Long,
            chunkSize: Int,
            chunkIndexes: Array<Int?>,
            gpt: GptTable
        ): String? {
            val plat = gpt.getPartition("PLAT") ?: return null
            val sectorCount = (plat.lastSector - plat.firstSector + 1uL).toInt()
            if (sectorCount <= 0 || sectorCount > 32768) return null
            return try {
                val data = getSectors(
                    channel,
                    baseOffset,
                    chunkSize,
                    chunkIndexes,
                    plat.firstSector.toInt(),
                    sectorCount
                )
                val offset = ByteOperations.findAscii(data, "SWVERSION=")
                if (offset != null) {
                    val start = offset + 10
                    val zeroPos = ByteOperations.findPattern(data, start, 0x100, byteArrayOf(0x00)) ?: (start + 32)
                    var length = zeroPos - start
                    val offset0D = ByteOperations.findPattern(data, start, 0x100, byteArrayOf(0x0D))
                    if (offset0D != null && offset0D < (start + length)) {
                        length = offset0D - start
                    }
                    ByteOperations.readAsciiString(data, start, length)
                } else {
                    null
                }
            } catch (_: Exception) {
                null
            }
        }

        /**
         * Original C#: `FFU.FFU(string Path)` constructor in `Models/FFU.cs`
         * Parses SecurityHeader, ImageHeader, StoreHeader, WriteDescriptors, ChunkIndexes, GPT, and validates TotalSize == fileLength.
         */
        fun parseFromUri(
            contentResolver: ContentResolver,
            uri: Uri,
            displayName: String
        ): FfuFile {
            val pfd: ParcelFileDescriptor = contentResolver.openFileDescriptor(uri, "r")
                ?: throw WPinternalsException("Bad FFU file", "Unable to open file descriptor for $uri")
            pfd.use { descriptor ->
                FileInputStream(descriptor.fileDescriptor).use { fis ->
                    val channel = fis.channel
                    val fileSize = channel.size()
                    if (fileSize < 0x40) {
                        throw WPinternalsException("Bad FFU file", "File is too small ($fileSize bytes)")
                    }
                    return parseFromChannel(channel, fileSize.toULong(), uri.toString(), displayName)
                }
            }
        }

        /**
         * Original C#: `FFU.FFU(string Path)` in `Models/FFU.cs`
         */
        fun parseFromChannel(
            channel: FileChannel,
            actualFileLength: ULong,
            uriString: String,
            displayName: String
        ): FfuFile {
            // 1. Read Security Header (0x20 bytes)
            val shortSecurityHeader = ByteArray(0x20)
            readFullyAt(channel, 0L, shortSecurityHeader)
            val secMagic = ByteOperations.readAsciiString(shortSecurityHeader, 0x04, 0x0C)
            if (secMagic != "SignedImage ") {
                throw WPinternalsException("Bad FFU file", "Invalid SecurityHeader signature: '$secMagic' (expected 'SignedImage ')")
            }

            val chunkSize = ByteOperations.readInt32(shortSecurityHeader, 0x10) * 1024
            if (chunkSize <= 0 || chunkSize > 16 * 1024 * 1024) {
                throw WPinternalsException("Bad FFU file", "Invalid chunk size: $chunkSize bytes")
            }
            val securityHeaderSize = ByteOperations.readUInt32(shortSecurityHeader, 0x00)
            val catalogSize = ByteOperations.readUInt32(shortSecurityHeader, 0x18)
            val hashTableSize = ByteOperations.readUInt32(shortSecurityHeader, 0x1C)

            val securityHeaderTotalLen = roundUpToChunks(securityHeaderSize + catalogSize + hashTableSize, chunkSize)
            val securityHeader = ByteArray(securityHeaderTotalLen)
            readFullyAt(channel, 0L, securityHeader)

            // 2. Read Image Header (0x1C bytes at offset securityHeader.size)
            val shortImageHeader = ByteArray(0x1C)
            readFullyAt(channel, securityHeader.size.toLong(), shortImageHeader)
            val imgMagic = ByteOperations.readAsciiString(shortImageHeader, 0x04, 0x0C)
            if (imgMagic != "ImageFlash  ") {
                throw WPinternalsException("Bad FFU file", "Invalid ImageHeader signature: '$imgMagic' (expected 'ImageFlash  ')")
            }

            val imageHeaderSize = ByteOperations.readUInt32(shortImageHeader, 0x00)
            val manifestSize = ByteOperations.readUInt32(shortImageHeader, 0x10)
            val imageHeaderTotalLen = roundUpToChunks(imageHeaderSize + manifestSize, chunkSize)
            val imageHeader = ByteArray(imageHeaderTotalLen)
            readFullyAt(channel, securityHeader.size.toLong(), imageHeader)

            // 3. Read Store Header (248 bytes at offset securityHeader.size + imageHeader.size)
            val storeHeaderPos = (securityHeader.size + imageHeader.size).toLong()
            val shortStoreHeader = ByteArray(248)
            readFullyAt(channel, storeHeaderPos, shortStoreHeader)

            val platformIds = parsePlatformIdsFromStoreHeader(shortStoreHeader)
            val platformId = platformIds.firstOrNull() ?: ""
            val writeDescriptorCount = ByteOperations.readInt32(shortStoreHeader, 208)
            val writeDescriptorLength = ByteOperations.readUInt32(shortStoreHeader, 212)
            val validateDescriptorLength = ByteOperations.readUInt32(shortStoreHeader, 220)

            val storeHeaderTotalLen = roundUpToChunks(248u + writeDescriptorLength + validateDescriptorLength, chunkSize)
            val storeHeader = ByteArray(storeHeaderTotalLen)
            readFullyAt(channel, storeHeaderPos, storeHeader)

            // 4. Parse Chunk Indexes from WriteDescriptors in StoreHeader
            var highestChunkIndex = 0
            var writeDescriptorEntryOffset = (248u + validateDescriptorLength).toInt()
            var ffuChunkIndex = 0

            for (i in 0 until writeDescriptorCount) {
                val locationCount = ByteOperations.readUInt32(storeHeader, writeDescriptorEntryOffset).toInt()
                val chunkCount = ByteOperations.readInt32(storeHeader, writeDescriptorEntryOffset + 0x04)

                for (j in 0 until locationCount) {
                    val diskAccessMethod = ByteOperations.readInt32(storeHeader, writeDescriptorEntryOffset + 0x08 + (j * 0x08))
                    val chunkIndex = ByteOperations.readInt32(storeHeader, writeDescriptorEntryOffset + 0x0C + (j * 0x08))

                    // 0 = From begin, 2 = From end. Ignore chunks at end of disk (secondary GPT).
                    if (diskAccessMethod == 0 && (chunkIndex + chunkCount - 1) > highestChunkIndex) {
                        highestChunkIndex = chunkIndex + chunkCount - 1
                    }
                }
                writeDescriptorEntryOffset += 8 + (locationCount * 0x08)
                ffuChunkIndex += chunkCount
            }

            val chunkIndexes = arrayOfNulls<Int>(highestChunkIndex + 1)
            writeDescriptorEntryOffset = (248u + validateDescriptorLength).toInt()
            ffuChunkIndex = 0

            for (i in 0 until writeDescriptorCount) {
                val locationCount = ByteOperations.readUInt32(storeHeader, writeDescriptorEntryOffset).toInt()
                val chunkCount = ByteOperations.readInt32(storeHeader, writeDescriptorEntryOffset + 0x04)

                for (j in 0 until locationCount) {
                    val diskAccessMethod = ByteOperations.readInt32(storeHeader, writeDescriptorEntryOffset + 0x08 + (j * 0x08))
                    val chunkIndex = ByteOperations.readInt32(storeHeader, writeDescriptorEntryOffset + 0x0C + (j * 0x08))

                    if (diskAccessMethod == 0) {
                        for (k in 0 until chunkCount) {
                            val targetIdx = chunkIndex + k
                            if (targetIdx in chunkIndexes.indices) {
                                chunkIndexes[targetIdx] = ffuChunkIndex + k
                            }
                        }
                    }
                }
                writeDescriptorEntryOffset += 8 + (locationCount * 0x08)
                ffuChunkIndex += chunkCount
            }

            val headerSize = (securityHeader.size + imageHeader.size + storeHeader.size).toULong()
            val totalChunkCount = ffuChunkIndex.toULong()
            val payloadSize = totalChunkCount * chunkSize.toULong()
            val totalSize = headerSize + payloadSize

            if (totalSize != actualFileLength) {
                throw WPinternalsException(
                    "Bad FFU file",
                    "Bad FFU file: $displayName.\nExpected size: $totalSize. Actual size: $actualFileLength."
                )
            }

            // Read GPT from sectors 0x01..0x21 (33 sectors)
            val gptBuffer = getSectors(channel, headerSize.toLong(), chunkSize, chunkIndexes, 0x01, 0x21)
            val gpt = GptTable(gptBuffer)
            val fwVersion = getFirmwareVersion(channel, headerSize.toLong(), chunkSize, chunkIndexes, gpt)

            return FfuFile(
                uriString = uriString,
                displayName = displayName,
                fileLengthBytes = actualFileLength,
                chunkSize = chunkSize,
                securityHeader = securityHeader,
                imageHeader = imageHeader,
                storeHeader = storeHeader,
                platformId = platformId,
                writeDescriptorCount = writeDescriptorCount,
                writeDescriptorLength = writeDescriptorLength,
                validateDescriptorLength = validateDescriptorLength,
                chunkIndexes = chunkIndexes,
                headerSize = headerSize,
                totalChunkCount = totalChunkCount,
                payloadSize = payloadSize,
                totalSize = totalSize,
                gpt = gpt,
                firmwareVersion = fwVersion,
                platformIds = platformIds
            )
        }

        /**
         * Extracts all non-empty null-separated ASCII Platform ID strings from the 192-byte
         * `PlatformId` field in the FFU `StoreHeader` (offsets `0x0C..0xCB`).
         */
        fun parsePlatformIdsFromStoreHeader(shortStoreHeader: ByteArray): List<String> {
            if (shortStoreHeader.size < 0x0C + 192) return emptyList()
            val raw = String(shortStoreHeader, 0x0C, 192, Charsets.US_ASCII)
            return raw.split('\u0000')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
        }
    }
}
