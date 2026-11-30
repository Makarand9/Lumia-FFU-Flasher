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

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.example.protocol.FfuFile
import com.example.protocol.WPinternalsException
import java.io.FileInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * Streaming sector-range reader over an open FFU [FileChannel].
 *
 * Ported from `FFU.GetChunk` / `FFU.GetSectors` / `FFU.GetPartition` (`Models/FFU.cs`) so that
 * Emergency Path A (`QualcommFlasher.flash`) can stream MBR, GPT, SBL1, SBL2, SBL3, UEFI, TZ,
 * RPM, and WINSECAPP directly from the FFU file holding at most ONE FFU chunk (`chunkSize`,
 * typically 128 KiB) in RAM rather than loading whole partitions or images into memory.
 */
class FfuSectorInputStream(
    private val channel: FileChannel,
    private val ffu: FfuFile,
    startSector: Int,
    private val totalBytes: Long
) : InputStream() {

    private val chunkSize: Int = ffu.chunkSize
    private val baseOffset: Long = ffu.headerSize.toLong()
    private val chunkBuffer: ByteArray = ByteArray(chunkSize)
    private var loadedChunkIndex: Int = -1
    private var virtualBytePosition: Long = startSector.toLong() * 0x200L
    private var bytesRemaining: Long = totalBytes

    private fun ensureChunkLoaded(chunkIndex: Int) {
        if (loadedChunkIndex == chunkIndex) return
        val mapped = if (chunkIndex in ffu.chunkIndexes.indices) ffu.chunkIndexes[chunkIndex] else null
        if (mapped == null) {
            chunkBuffer.fill(0)
        } else {
            val fileOffset = baseOffset + (mapped.toLong() * chunkSize.toLong())
            var totalRead = 0
            val bb = ByteBuffer.wrap(chunkBuffer)
            while (totalRead < chunkSize) {
                val n = channel.read(bb, fileOffset + totalRead)
                if (n <= 0) break
                totalRead += n
            }
            if (totalRead < chunkSize) {
                throw WPinternalsException(
                    "Bad FFU file",
                    "Unexpected EOF reading FFU chunk $chunkIndex at 0x${fileOffset.toString(16)}"
                )
            }
        }
        loadedChunkIndex = chunkIndex
    }

    override fun read(): Int {
        val single = ByteArray(1)
        val n = read(single, 0, 1)
        return if (n <= 0) -1 else (single[0].toInt() and 0xFF)
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (bytesRemaining <= 0L) return -1
        if (len <= 0) return 0

        val maxToCopy = len.toLong().coerceAtMost(bytesRemaining).toInt()
        var copied = 0

        while (copied < maxToCopy) {
            val chunkIndex = (virtualBytePosition / chunkSize.toLong()).toInt()
            val offsetInChunk = (virtualBytePosition % chunkSize.toLong()).toInt()
            ensureChunkLoaded(chunkIndex)

            val availInChunk = chunkSize - offsetInChunk
            val toCopy = (maxToCopy - copied).coerceAtMost(availInChunk)
            System.arraycopy(chunkBuffer, offsetInChunk, b, off + copied, toCopy)

            copied += toCopy
            virtualBytePosition += toCopy.toLong()
            bytesRemaining -= toCopy.toLong()
        }
        return copied
    }
}

/**
 * Helper for extracting small control structures (512-byte MBR, 0x4200-byte GPT) or streaming
 * full partition payloads from an SAF-picked `.ffu` file without loading whole images into RAM.
 */
object FfuEmergencyReader {

    /**
     * Reads exact raw bytes for [sectorCount] sectors starting at [startSector] from an FFU URI.
     * Intended ONLY for small metadata blocks such as MBR (1 sector = 0x200) and GPT (33 sectors = 0x4200).
     */
    fun readSmallSectors(
        contentResolver: ContentResolver,
        ffuUri: Uri,
        ffu: FfuFile,
        startSector: Int,
        sectorCount: Int
    ): ByteArray {
        val byteLen = sectorCount * 0x200
        val pfd: ParcelFileDescriptor = contentResolver.openFileDescriptor(ffuUri, "r")
            ?: throw WPinternalsException("FFU open error", "Could not open FFU URI: $ffuUri")
        pfd.use { descriptor ->
            FileInputStream(descriptor.fileDescriptor).use { fis ->
                val stream = FfuSectorInputStream(fis.channel, ffu, startSector, byteLen.toLong())
                val out = ByteArray(byteLen)
                var readTotal = 0
                while (readTotal < byteLen) {
                    val n = stream.read(out, readTotal, byteLen - readTotal)
                    if (n <= 0) break
                    readTotal += n
                }
                return out
            }
        }
    }

    /**
     * Extracts the 33-sector (`0x4200`-byte) GPT starting at sector `0x01` and parses it into [EmergencyGpt].
     * Original C#: `FFU.cs`: `byte[] GPTBuffer = GetSectors(0x01, 0x21); GPT = new GPT(GPTBuffer);`
     */
    fun readEmergencyGpt(
        contentResolver: ContentResolver,
        ffuUri: Uri,
        ffu: FfuFile
    ): EmergencyGpt {
        val gptBuffer = readSmallSectors(contentResolver, ffuUri, ffu, 0x01, 0x21)
        return EmergencyGpt(gptBuffer)
    }

    /**
     * Opens the FFU file descriptor and invokes [block] with a streaming [FfuSectorInputStream]
     * for `[startSector, startSector + byteLength)` so large partitions are streamed directly to USB.
     */
    fun <T> withPartitionStream(
        contentResolver: ContentResolver,
        ffuUri: Uri,
        ffu: FfuFile,
        startSector: Int,
        byteLength: Long,
        block: (InputStream) -> T
    ): T {
        val pfd: ParcelFileDescriptor = contentResolver.openFileDescriptor(ffuUri, "r")
            ?: throw WPinternalsException("FFU open error", "Could not open FFU URI: $ffuUri")
        return pfd.use { descriptor ->
            FileInputStream(descriptor.fileDescriptor).use { fis ->
                val stream = FfuSectorInputStream(fis.channel, ffu, startSector, byteLength)
                block(stream)
            }
        }
    }
}
