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
import com.example.util.AppLogger
import java.io.InputStream

/**
 * Ported from `QualcommDownload.cs` (`WPinternals.QualcommDownload`).
 *
 * Implements Qualcomm Emergency Download (Path A — DLOAD 9008) protocol commands:
 * `IsAlive` (0x06), `GetRKH` (0x18), `SendToPhoneMemory` (0x0F), `StartBootloader` (0x05),
 * `Reset` (0x0A), and `Shutdown` (0x0E).
 */
class QualcommDownload(
    private val serial: QualcommSerial
) {
    /**
     * Original C#: `QualcommDownload.IsAlive()` in `QualcommDownload.cs`
     * TX: `[0x06]`, expect `[0x02]`.
     */
    fun isAlive(): Boolean {
        return try {
            serial.sendCommand(byteArrayOf(0x06), byteArrayOf(0x02), label = "DLOAD IsAlive")
            true
        } catch (ex: Exception) {
            AppLogger.log("An unexpected error happened")
            AppLogger.logException(ex, "QualcommDownload.isAlive")
            false
        }
    }

    /**
     * Original C#: `QualcommDownload.SendToPhoneMemory(UInt32 Address, Stream Data, UInt32 Length = UInt32.MaxValue)`
     * in `QualcommDownload.cs`.
     *
     * Streams up to [length] bytes in 0x100-byte chunks without loading the full image into RAM.
     * Packet layout: `[0x0F] + BE_UInt32(CurrentAddress) + BE_UInt16(CurrentLength) + Payload`, expect `[0x02]`.
     *
     * Note: Original C# `SendToPhoneMemory(Stream)` allocated a fixed `0x107` buffer and did not shrink
     * the final partial chunk or update bytes 5..6 on the tail chunk, unlike `SendToPhoneMemory(byte[])`.
     * This port matches the `byte[]` overload's exact framing (`currentLength + 7` bytes with BE `currentLength`)
     * while streaming from [data].
     */
    fun sendToPhoneMemory(
        address: UInt,
        data: InputStream,
        streamAvailableLength: Long,
        length: UInt = UInt.MAX_VALUE,
        onProgress: ((bytesSent: Long, totalBytes: Long) -> Unit)? = null
    ) {
        val totalBytes = if (length == UInt.MAX_VALUE || length.toLong() > streamAvailableLength) {
            streamAvailableLength
        } else {
            length.toLong()
        }
        var remaining = totalBytes
        val fullBuffer = ByteArray(0x107)
        var currentAddress = address
        var bytesSent = 0L

        while (remaining > 0L) {
            val requested = if (remaining >= 0x100L) 0x100 else remaining.toInt()
            val targetBuffer = if (requested == 0x100) fullBuffer else ByteArray(requested + 7)

            var readTotal = 0
            while (readTotal < requested) {
                val n = data.read(targetBuffer, 7 + readTotal, requested - readTotal)
                if (n <= 0) break
                readTotal += n
            }
            if (readTotal <= 0) break

            val packet = if (readTotal == requested) {
                targetBuffer
            } else {
                targetBuffer.copyOf(readTotal + 7)
            }

            packet[0] = 0x0F
            val addrBe = BigEndian.getBytes(currentAddress, 4)
            System.arraycopy(addrBe, 0, packet, 1, 4)
            val lenBe = BigEndian.getBytes(readTotal, 2)
            System.arraycopy(lenBe, 0, packet, 5, 2)

            serial.lastOffsetBytes = currentAddress.toLong() and 0xFFFFFFFFL
            serial.sendCommand(packet, byteArrayOf(0x02), label = "DLOAD Write 0x${currentAddress.toString(16).uppercase()}")

            currentAddress += readTotal.toUInt()
            remaining -= readTotal
            bytesSent += readTotal
            onProgress?.invoke(bytesSent, totalBytes)
        }
    }

    /**
     * Original C#: `QualcommDownload.SendToPhoneMemory(UInt32 Address, byte[] Data, UInt32 Offset = 0, UInt32 Length = UInt32.MaxValue)`
     * in `QualcommDownload.cs`.
     */
    fun sendToPhoneMemory(
        address: UInt,
        data: ByteArray,
        offset: UInt = 0u,
        length: UInt = UInt.MAX_VALUE,
        onProgress: ((bytesSent: Long, totalBytes: Long) -> Unit)? = null
    ) {
        if (data.isEmpty() || offset.toLong() > (data.size - 1).toLong()) {
            throw IllegalArgumentException("Wrong offset")
        }

        val maxAvail = data.size.toLong() - offset.toLong()
        val totalBytes = if (length == UInt.MAX_VALUE || length.toLong() > maxAvail) maxAvail else length.toLong()
        var remaining = totalBytes
        var currentOffset = offset.toInt()
        val fullBuffer = ByteArray(0x107)
        var currentAddress = address
        var bytesSent = 0L

        while (remaining > 0L) {
            val currentLength: Int
            val currentBytes: ByteArray
            if (remaining >= 0x100L) {
                currentLength = 0x100
                currentBytes = fullBuffer
            } else {
                currentLength = remaining.toInt()
                currentBytes = ByteArray(currentLength + 7)
            }

            currentBytes[0] = 0x0F
            val addrBe = BigEndian.getBytes(currentAddress, 4)
            System.arraycopy(addrBe, 0, currentBytes, 1, 4)
            val lenBe = BigEndian.getBytes(currentLength, 2)
            System.arraycopy(lenBe, 0, currentBytes, 5, 2)
            System.arraycopy(data, currentOffset, currentBytes, 7, currentLength)

            serial.lastOffsetBytes = currentAddress.toLong() and 0xFFFFFFFFL
            serial.sendCommand(currentBytes, byteArrayOf(0x02), label = "DLOAD Write 0x${currentAddress.toString(16).uppercase()}")

            currentAddress += currentLength.toUInt()
            currentOffset += currentLength
            remaining -= currentLength
            bytesSent += currentLength
            onProgress?.invoke(bytesSent, totalBytes)
        }
    }

    /**
     * Original C#: `QualcommDownload.StartBootloader(UInt32 Address)` in `QualcommDownload.cs`
     * TX: `[0x05] + BE_UInt32(Address)`, expect `[0x02]`.
     */
    fun startBootloader(address: UInt) {
        val buffer = ByteArray(5)
        buffer[0] = 0x05
        val addrBe = BigEndian.getBytes(address, 4)
        System.arraycopy(addrBe, 0, buffer, 1, 4)
        serial.lastOffsetBytes = address.toLong() and 0xFFFFFFFFL
        serial.sendCommand(buffer, byteArrayOf(0x02), label = "DLOAD StartBootloader 0x${address.toString(16).uppercase()}")
    }

    /**
     * Original C#: `QualcommDownload.Reset()` in `QualcommDownload.cs`
     * Reset interface. Interface becomes unresponsive.
     * TX: `[0x0A]`, expect `[0x02]`.
     */
    fun reset() {
        serial.sendCommand(byteArrayOf(0x0A), byteArrayOf(0x02), label = "DLOAD Reset")
    }

    /**
     * Original C#: `QualcommDownload.Shutdown()` in `QualcommDownload.cs`
     * This also resets interface. Does not actually reboot the phone; interface becomes unresponsive.
     * TX: `[0x0E]`, expect `[0x02]`.
     */
    fun shutdown() {
        serial.sendCommand(byteArrayOf(0x0E), byteArrayOf(0x02), label = "DLOAD Shutdown")
    }

    /**
     * Original C#: `QualcommDownload.GetRKH()` in `QualcommDownload.cs`
     * Read-only command; only works on 9008 interface.
     * TX: `[0x18]`, expect `[0x18, 0x01, 0x00]`, returns 32 (0x20) bytes starting at offset 3.
     */
    fun getRkh(): ByteArray {
        val response = serial.sendCommand(
            byteArrayOf(0x18),
            byteArrayOf(0x18, 0x01, 0x00),
            label = "DLOAD GetRKH"
        )
        if (response.size < 3 + 0x20) {
            throw BadMessageException(
                message = "DLOAD GetRKH response too short (${response.size} bytes; expected >= 35).",
                lastCommandHex = serial.lastCommandHex,
                lastResponseHex = serial.lastResponseHex
            )
        }
        val result = ByteArray(0x20)
        System.arraycopy(response, 3, result, 0, 0x20)
        return result
    }

    /**
     * Original C#: `QualcommDownload.CloseSerial()` in `QualcommDownload.cs`
     */
    fun closeSerial() {
        serial.close()
    }
}
