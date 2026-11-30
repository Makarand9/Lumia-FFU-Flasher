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

import com.example.protocol.ByteOperations
import java.io.InputStream

/**
 * Ported from `QualcommFlasher.cs` (`WPinternals.FlashUnit`)
 */
enum class FlashUnit {
    Bytes,
    Sectors
}

/**
 * Ported from `QualcommFlasher.cs` (`WPinternals.QualcommFlasher`).
 *
 * Implements Qualcomm Emergency Flasher (Path A — after `QHSUSB_ARMPRG` loader is booted):
 * `Hello` (0x01 -> 0x02), `SetSecurityMode` (0x17 -> 0x18), `OpenPartition` (0x1B -> 0x1C),
 * `Flash` (0x07 + LE_UInt32(pos) + data -> 0x08 + LE_UInt32(pos)),
 * `ClosePartition` (0x15 -> 0x16), and `Reboot` (0x0B -> 0x0C).
 */
class QualcommFlasher(
    private val serial: QualcommSerial
) {
    /**
     * Original C#: `QualcommFlasher.CloseSerial()` in `QualcommFlasher.cs`
     */
    fun closeSerial() {
        serial.close()
    }

    /**
     * Original C#: `QualcommFlasher.Hello()` in `QualcommFlasher.cs`
     * TX: `[0x01, "QCOM fast download protocol host", 0x02, 0x02, 0x01]`, expect `[0x02]`.
     */
    fun hello() {
        val command = byteArrayOf(
            0x01, // Hello command
            0x51, 0x43, 0x4F, 0x4D, 0x20, 0x66, 0x61, 0x73, 0x74, 0x20, 0x64, 0x6F, 0x77, 0x6E, 0x6C, 0x6F, // "QCOM fast download protocol host"
            0x61, 0x64, 0x20, 0x70, 0x72, 0x6F, 0x74, 0x6F, 0x63, 0x6F, 0x6C, 0x20, 0x68, 0x6F, 0x73, 0x74,
            0x02,
            0x02, // Protocol version - Must be at least 0x02
            0x01
        )
        serial.sendCommand(command, byteArrayOf(0x02), label = "QFlash Hello")
    }

    /**
     * Original C#: `QualcommFlasher.SetSecurityMode(byte Mode)` in `QualcommFlasher.cs`
     * TX: `[0x17, mode]`, expect `[0x18]`.
     */
    fun setSecurityMode(mode: Byte) {
        val command = byteArrayOf(0x17, mode)
        serial.sendCommand(command, byteArrayOf(0x18), label = "QFlash SetSecurityMode($mode)")
    }

    /**
     * Original C#: `QualcommFlasher.OpenPartition(byte PartitionID)` in `QualcommFlasher.cs`
     * Use PartitionID `0x21`.
     * TX: `[0x1B, partitionId]`, expect `[0x1C]`.
     */
    fun openPartition(partitionId: Byte) {
        val command = byteArrayOf(0x1B, partitionId)
        serial.sendCommand(
            command,
            byteArrayOf(0x1C),
            label = "QFlash OpenPartition(0x${String.format("%02X", partitionId.toInt() and 0xFF)})"
        )
    }

    /**
     * Original C#: `QualcommFlasher.ClosePartition()` in `QualcommFlasher.cs`
     * TX: `[0x15]`, expect `[0x16]`.
     */
    fun closePartition() {
        serial.sendCommand(byteArrayOf(0x15), byteArrayOf(0x16), label = "QFlash ClosePartition")
    }

    /**
     * Original C#: `QualcommFlasher.Flash(UInt32 StartInBytes, Stream Data, ..., UInt32 LengthInBytes = UInt32.MaxValue)`
     * in `QualcommFlasher.cs`.
     *
     * Streams data in up to `0x400`-byte chunks without loading whole images into RAM.
     * TX: `[0x07] + LE_UInt32(CurrentPosition) + chunk`, expect `[0x08] + LE_UInt32(CurrentPosition)`.
     */
    fun flash(
        startInBytes: UInt,
        data: InputStream,
        streamAvailableLength: Long,
        lengthInBytes: UInt = UInt.MAX_VALUE,
        onSectorsWritten: ((sectorsDelta: Long, bytesWrittenDelta: Long, currentOffsetBytes: Long) -> Unit)? = null
    ) {
        var remaining = if (lengthInBytes == UInt.MAX_VALUE || lengthInBytes.toLong() > streamAvailableLength) {
            streamAvailableLength
        } else {
            lengthInBytes.toLong()
        }

        val buffer = ByteArray(0x405)
        val responsePattern = ByteArray(5)
        buffer[0] = 0x07
        responsePattern[0] = 0x08
        var currentPosition = startInBytes

        while (remaining > 0L) {
            ByteOperations.writeUInt32(buffer, 1, currentPosition)
            ByteOperations.writeUInt32(responsePattern, 1, currentPosition)

            val requested = if (remaining >= 0x400L) 0x400 else remaining.toInt()
            var readTotal = 0
            while (readTotal < requested) {
                val n = data.read(buffer, 5 + readTotal, requested - readTotal)
                if (n <= 0) break
                readTotal += n
            }
            if (readTotal <= 0) break

            val finalCommand = if (readTotal < 0x400) {
                buffer.copyOf(readTotal + 5)
            } else {
                buffer
            }

            serial.lastOffsetBytes = currentPosition.toLong() and 0xFFFFFFFFL
            serial.sendCommand(
                finalCommand,
                responsePattern,
                label = "QFlash 0x${currentPosition.toString(16).uppercase()}"
            )

            currentPosition += readTotal.toUInt()
            remaining -= readTotal
            onSectorsWritten?.invoke(
                getSectorCount(readTotal.toULong()).toLong(),
                readTotal.toLong(),
                currentPosition.toLong() and 0xFFFFFFFFL
            )
        }
    }

    /**
     * Original C#: `QualcommFlasher.Flash(UInt32 StartInBytes, byte[] Data, ..., UInt32 OffsetInBytes = 0, UInt32 LengthInBytes = UInt32.MaxValue)`
     * in `QualcommFlasher.cs`.
     */
    fun flash(
        startInBytes: UInt,
        data: ByteArray,
        offsetInBytes: UInt = 0u,
        lengthInBytes: UInt = UInt.MAX_VALUE,
        onSectorsWritten: ((sectorsDelta: Long, bytesWrittenDelta: Long, currentOffsetBytes: Long) -> Unit)? = null
    ) {
        if (data.isEmpty() || offsetInBytes.toLong() > (data.size - 1).toLong()) {
            throw IllegalArgumentException("Wrong offset")
        }

        val maxAvail = data.size.toLong() - offsetInBytes.toLong()
        var remainingBytes = if (lengthInBytes == UInt.MAX_VALUE || lengthInBytes.toLong() > maxAvail) {
            maxAvail
        } else {
            lengthInBytes.toLong()
        }

        var currentOffset = offsetInBytes.toInt()
        val buffer = ByteArray(0x405)
        val responsePattern = ByteArray(5)
        buffer[0] = 0x07
        responsePattern[0] = 0x08
        var currentPosition = startInBytes

        while (remainingBytes > 0L) {
            ByteOperations.writeUInt32(buffer, 1, currentPosition)
            ByteOperations.writeUInt32(responsePattern, 1, currentPosition)

            val currentLength = if (remainingBytes >= 0x400L) 0x400 else remainingBytes.toInt()
            System.arraycopy(data, currentOffset, buffer, 5, currentLength)

            val finalCommand = if (currentLength < 0x400) {
                buffer.copyOf(currentLength + 5)
            } else {
                buffer
            }

            serial.lastOffsetBytes = currentPosition.toLong() and 0xFFFFFFFFL
            serial.sendCommand(
                finalCommand,
                responsePattern,
                label = "QFlash 0x${currentPosition.toString(16).uppercase()}"
            )

            currentPosition += currentLength.toUInt()
            currentOffset += currentLength
            remainingBytes -= currentLength
            onSectorsWritten?.invoke(
                getSectorCount(currentLength.toULong()).toLong(),
                currentLength.toLong(),
                currentPosition.toLong() and 0xFFFFFFFFL
            )
        }
    }

    /**
     * Original C#: `QualcommFlasher.GetSectorCount(UInt64 ByteCount)` in `QualcommFlasher.cs`
     */
    fun getSectorCount(byteCount: ULong): ULong {
        return (byteCount / 0x200uL) + if ((byteCount % 0x200uL) > 0uL) 1uL else 0uL
    }

    /**
     * Original C#: `QualcommFlasher.Reboot()` in `QualcommFlasher.cs`
     * TX: `[0x0B]`, expect `[0x0C]`.
     */
    fun reboot() {
        serial.sendCommand(byteArrayOf(0x0B), byteArrayOf(0x0C), label = "QFlash Reboot")
    }
}
