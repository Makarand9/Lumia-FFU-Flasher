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

import com.example.protocol.HexConverter
import com.example.usb.AndroidUsbConnection
import com.example.util.AppLogger

/**
 * Ported from `QualcommSerial.cs` (`WPinternals.IncompleteMessageException`)
 */
class IncompleteMessageException(
    message: String = "Incomplete Qualcomm HDLC frame",
    cause: Throwable? = null
) : Exception(message, cause)

/**
 * Ported from `QualcommSerial.cs` (`WPinternals.BadMessageException`)
 */
class BadMessageException(
    message: String = "Bad Qualcomm message",
    val lastCommandHex: String? = null,
    val lastResponseHex: String? = null,
    val lastOffsetBytes: Long? = null,
    cause: Throwable? = null
) : Exception(message, cause)

/**
 * Ported from `QualcommSerial.cs` (`WPinternals.BadConnectionException`)
 */
class BadConnectionException(
    message: String = "Bad Qualcomm USB connection",
    val lastCommandHex: String? = null,
    val lastResponseHex: String? = null,
    val lastOffsetBytes: Long? = null,
    cause: Throwable? = null
) : Exception(message, cause)

/**
 * Ported from `QualcommSerial.cs` (`WPinternals.CRC16`).
 * Exact 256-entry Qualcomm HDLC CRC-16 lookup table (polynomial 0x1189, seed 0xFFFF, finalXor 0xFFFF).
 */
class CRC16(
    @Suppress("UNUSED_PARAMETER") polynomial: UShort,
    private val seed: UShort,
    private val finalXor: UShort
) {
    private val checksumTable: IntArray = intArrayOf(
        0x0000, 0x1189, 0x2312, 0x329b, 0x4624, 0x57ad, 0x6536, 0x74bf,
        0x8c48, 0x9dc1, 0xaf5a, 0xbed3, 0xca6c, 0xdbe5, 0xe97e, 0xf8f7,
        0x1081, 0x0108, 0x3393, 0x221a, 0x56a5, 0x472c, 0x75b7, 0x643e,
        0x9cc9, 0x8d40, 0xbfdb, 0xae52, 0xdaed, 0xcb64, 0xf9ff, 0xe876,
        0x2102, 0x308b, 0x0210, 0x1399, 0x6726, 0x76af, 0x4434, 0x55bd,
        0xad4a, 0xbcc3, 0x8e58, 0x9fd1, 0xeb6e, 0xfae7, 0xc87c, 0xd9f5,
        0x3183, 0x200a, 0x1291, 0x0318, 0x77a7, 0x662e, 0x54b5, 0x453c,
        0xbdcb, 0xac42, 0x9ed9, 0x8f50, 0xfbef, 0xea66, 0xd8fd, 0xc974,
        0x4204, 0x538d, 0x6116, 0x709f, 0x0420, 0x15a9, 0x2732, 0x36bb,
        0xce4c, 0xdfc5, 0xed5e, 0xfcd7, 0x8868, 0x99e1, 0xab7a, 0xbaf3,
        0x5285, 0x430c, 0x7197, 0x601e, 0x14a1, 0x0528, 0x37b3, 0x263a,
        0xdecd, 0xcf44, 0xfddf, 0xec56, 0x98e9, 0x8960, 0xbbfb, 0xaa72,
        0x6306, 0x728f, 0x4014, 0x519d, 0x2522, 0x34ab, 0x0630, 0x17b9,
        0xef4e, 0xfec7, 0xcc5c, 0xddd5, 0xa96a, 0xb8e3, 0x8a78, 0x9bf1,
        0x7387, 0x620e, 0x5095, 0x411c, 0x35a3, 0x242a, 0x16b1, 0x0738,
        0xffcf, 0xee46, 0xdcdd, 0xcd54, 0xb9eb, 0xa862, 0x9af9, 0x8b70,
        0x8408, 0x9581, 0xa71a, 0xb693, 0xc22c, 0xd3a5, 0xe13e, 0xf0b7,
        0x0840, 0x19c9, 0x2b52, 0x3adb, 0x4e64, 0x5fed, 0x6d76, 0x7cff,
        0x9489, 0x8500, 0xb79b, 0xa612, 0xd2ad, 0xc324, 0xf1bf, 0xe036,
        0x18c1, 0x0948, 0x3bd3, 0x2a5a, 0x5ee5, 0x4f6c, 0x7df7, 0x6c7e,
        0xa50a, 0xb483, 0x8618, 0x9791, 0xe32e, 0xf2a7, 0xc03c, 0xd1b5,
        0x2942, 0x38cb, 0x0a50, 0x1bd9, 0x6f66, 0x7eef, 0x4c74, 0x5dfd,
        0xb58b, 0xa402, 0x9699, 0x8710, 0xf3af, 0xe226, 0xd0bd, 0xc134,
        0x39c3, 0x284a, 0x1ad1, 0x0b58, 0x7fe7, 0x6e6e, 0x5cf5, 0x4d7c,
        0xc60c, 0xd785, 0xe51e, 0xf497, 0x8028, 0x91a1, 0xa33a, 0xb2b3,
        0x4a44, 0x5bcd, 0x6956, 0x78df, 0x0c60, 0x1de9, 0x2f72, 0x3efb,
        0xd68d, 0xc704, 0xf59f, 0xe416, 0x90a9, 0x8120, 0xb3bb, 0xa232,
        0x5ac5, 0x4b4c, 0x79d7, 0x685e, 0x1ce1, 0x0d68, 0x3ff3, 0x2e7a,
        0xe70e, 0xf687, 0xc41c, 0xd595, 0xa12a, 0xb0a3, 0x8238, 0x93b1,
        0x6b46, 0x7acf, 0x4854, 0x59dd, 0x2d62, 0x3ceb, 0x0e70, 0x1ff9,
        0xf78f, 0xe606, 0xd49d, 0xc514, 0xb1ab, 0xa022, 0x92b9, 0x8330,
        0x7bc7, 0x6a4e, 0x58d5, 0x495c, 0x3de3, 0x2c6a, 0x1ef1, 0x0f78
    )

    /**
     * Original C#: `CRC16.CalculateChecksum(byte[] Bytes)` in `QualcommSerial.cs`
     */
    fun calculateChecksum(bytes: ByteArray): UShort {
        var crc = seed.toInt() and 0xFFFF
        for (i in bytes.indices) {
            val tableIndex = (crc xor (bytes[i].toInt() and 0xFF)) and 0xFF
            crc = ((crc ushr 8) xor checksumTable[tableIndex]) and 0xFFFF
        }
        return ((crc xor (finalXor.toInt() and 0xFFFF)) and 0xFFFF).toUShort()
    }
}

/**
 * Abstraction for raw bulk I/O used by [QualcommSerial], enabling both real Android USB OTG
 * bulk transfers (`AndroidUsbConnection`) and deterministic JVM unit testing without hardware.
 */
interface QualcommBulkPipe : AutoCloseable {
    fun write(data: ByteArray, offset: Int = 0, length: Int = data.size, timeoutMs: Int)
    fun read(buffer: ByteArray, offset: Int = 0, length: Int = buffer.size, timeoutMs: Int): Int
    override fun close()
}

/**
 * Wraps [AndroidUsbConnection] bulk OUT/IN endpoints for Qualcomm 9008/9006 (`VID 0x05C6`).
 *
 * TODO(UNVERIFIED): Original C# `QualcommSerial(string DevicePath)` selects between Windows
 * `SerialPort` (GUID `{86E0D1E0-8089-11D0-9CE4-08003E301F73}`, 115200 baud) and WinUSB
 * `USBDevice`. Android has no Windows COM port driver for 0x05C6:0x9008/0x9006; this transport
 * uses Android USB Host bulk OUT/IN transfers directly on the claimed interface.
 */
class AndroidQualcommBulkPipe(
    private val usbConnection: AndroidUsbConnection
) : QualcommBulkPipe {
    override fun write(data: ByteArray, offset: Int, length: Int, timeoutMs: Int) {
        usbConnection.writePipe(data, offset, length, timeoutMs)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
        return usbConnection.readPipe(buffer, offset, length, timeoutMs)
    }

    override fun close() {
        usbConnection.close()
    }
}

/**
 * Ported from `QualcommSerial.cs` (`WPinternals.QualcommSerial`).
 *
 * Preserves HDLC framing (`0x7E` frame delimiters, `0x7D` escape + `XOR 0x20`) and Qualcomm
 * `CRC16(0x1189, 0xFFFF, 0xFFFF)` verbatim while replacing Windows `SerialPort`/`USBDevice`
 * I/O with Android USB bulk IN/OUT via [QualcommBulkPipe].
 */
class QualcommSerial(
    private val pipe: QualcommBulkPipe,
    private val logPackets: Boolean = true
) : AutoCloseable {

    private var disposed: Boolean = false
    private val crc16: CRC16 = CRC16(0x1189u, 0xFFFFu, 0xFFFFu)

    /** Original C#: `QualcommSerial.EncodeCommands` (default `true`) */
    var encodeCommands: Boolean = true

    /** Original C#: `QualcommSerial.DecodeResponses` (default `true`) */
    var decodeResponses: Boolean = true

    /** Timeout in ms applied to bulk OUT/IN transfers (default 1000ms matching C# `SerialPort`). */
    var timeoutMs: Int = 1000
        private set

    /** Last outgoing wire packet hex preview for error reporting. */
    var lastCommandHex: String = ""
        private set

    /** Last incoming wire/decoded packet hex preview for error reporting. */
    var lastResponseHex: String = ""
        private set

    /** Last byte offset being written (updated by flash/download callers for error reporting). */
    var lastOffsetBytes: Long? = null

    /**
     * Original C#: `QualcommSerial.SendData(byte[] Data)` in `QualcommSerial.cs`
     */
    fun sendData(data: ByteArray, label: String = "QC TX") {
        val formattedData = if (encodeCommands) formatCommand(data) else data
        lastCommandHex = HexConverter.convertHexToString(formattedData, " ", maxBytes = 64)
        if (logPackets) {
            AppLogger.logHexExchange(label, lastCommandHex, "(no RX expected)", "TX ${formattedData.size}B")
        }
        try {
            pipe.write(formattedData, 0, formattedData.size, timeoutMs)
        } catch (ex: Exception) {
            AppLogger.logException(ex, "QualcommSerial.sendData failed")
            throw BadConnectionException(
                message = "Qualcomm USB write failed: ${ex.message}",
                lastCommandHex = lastCommandHex,
                lastResponseHex = lastResponseHex,
                lastOffsetBytes = lastOffsetBytes,
                cause = ex
            )
        }
    }

    /**
     * Original C#: `QualcommSerial.SendCommand(byte[] Command, byte[] ResponsePattern)` in `QualcommSerial.cs`
     */
    fun sendCommand(command: ByteArray, responsePattern: ByteArray?, label: String = "QC CMD"): ByteArray {
        val formattedCommand = if (encodeCommands) formatCommand(command) else command
        lastCommandHex = HexConverter.convertHexToString(formattedCommand, " ", maxBytes = 64)
        try {
            pipe.write(formattedCommand, 0, formattedCommand.size, timeoutMs)
        } catch (ex: Exception) {
            AppLogger.logException(ex, "QualcommSerial.sendCommand write failed")
            throw BadConnectionException(
                message = "Qualcomm USB command write failed: ${ex.message}",
                lastCommandHex = lastCommandHex,
                lastResponseHex = lastResponseHex,
                lastOffsetBytes = lastOffsetBytes,
                cause = ex
            )
        }

        val response = getResponse(responsePattern, label = label)
        if (logPackets) {
            AppLogger.logHexExchange(
                label,
                lastCommandHex,
                HexConverter.convertHexToString(response, " ", maxBytes = 64),
                "OK (${response.size}B)"
            )
        }
        return response
    }

    /**
     * Original C#: `QualcommSerial.GetResponse(byte[] ResponsePattern, int Length = 0x2000)` in `QualcommSerial.cs`
     */
    fun getResponse(responsePattern: ByteArray?, length: Int = 0x2000, label: String = "QC RX"): ByteArray {
        val responseBuffer = ByteArray(length)
        var totalLength = 0
        var isIncomplete: Boolean

        do {
            isIncomplete = false
            try {
                val remaining = responseBuffer.size - totalLength
                if (remaining <= 0) {
                    throw BadMessageException(
                        message = "Qualcomm response exceeded buffer size (${responseBuffer.size} bytes) without closing 0x7E delimiter.",
                        lastCommandHex = lastCommandHex,
                        lastResponseHex = HexConverter.convertHexToString(responseBuffer, " ", maxBytes = 64),
                        lastOffsetBytes = lastOffsetBytes
                    )
                }

                // TODO(UNVERIFIED): Original C# WinUSBNet `USBDevice.InputPipe.Read(ResponseBuffer)` read at offset 0
                // whereas `SerialPort.Read(ResponseBuffer, Length, ResponseBuffer.Length - Length)` appended at Length.
                // Appending at totalLength ensures multi-packet HDLC responses over USB bulk IN do not overwrite prior bytes.
                val bytesRead = pipe.read(responseBuffer, totalLength, remaining, timeoutMs)

                if (bytesRead == 0) {
                    AppLogger.log("Emergency mode of phone is ignoring us")
                    throw BadMessageException(
                        message = "Emergency mode of phone is ignoring us (0 bytes read).",
                        lastCommandHex = lastCommandHex,
                        lastResponseHex = "(0 bytes)",
                        lastOffsetBytes = lastOffsetBytes
                    )
                }

                totalLength += bytesRead
                lastResponseHex = HexConverter.convertHexToString(
                    responseBuffer.copyOf(totalLength),
                    " ",
                    maxBytes = 64
                )

                val decodedResponse: ByteArray = if (decodeResponses) {
                    decodeResponse(responseBuffer, totalLength)
                } else {
                    responseBuffer.copyOf(totalLength)
                }

                if (responsePattern != null) {
                    if (decodedResponse.size < responsePattern.size) {
                        val expectedHex = HexConverter.convertHexToString(responsePattern, " ")
                        AppLogger.log("Qualcomm serial response too short: $lastResponseHex")
                        AppLogger.log("Expected: $expectedHex")
                        if (logPackets) {
                            AppLogger.logHexExchange(label, lastCommandHex, lastResponseHex, "SHORT_RESPONSE")
                        }
                        throw BadMessageException(
                            message = "Qualcomm response shorter than expected pattern ($expectedHex).",
                            lastCommandHex = lastCommandHex,
                            lastResponseHex = lastResponseHex,
                            lastOffsetBytes = lastOffsetBytes
                        )
                    }
                    for (i in responsePattern.indices) {
                        if (decodedResponse[i] != responsePattern[i]) {
                            val logLen = decodedResponse.size.coerceAtMost(0x10)
                            val logResponse = decodedResponse.copyOf(logLen)
                            val rxPreview = HexConverter.convertHexToString(logResponse, "")
                            val expectedPreview = HexConverter.convertHexToString(responsePattern, "")
                            AppLogger.log("Qualcomm serial response: $rxPreview")
                            AppLogger.log("Expected: $expectedPreview")
                            if (logPackets) {
                                AppLogger.logHexExchange(label, lastCommandHex, lastResponseHex, "MISMATCH (expected $expectedPreview)")
                            }
                            throw BadMessageException(
                                message = "Unexpected Qualcomm response $rxPreview (expected $expectedPreview).",
                                lastCommandHex = lastCommandHex,
                                lastResponseHex = lastResponseHex,
                                lastOffsetBytes = lastOffsetBytes
                            )
                        }
                    }
                }

                if (logPackets && label == "QC RX") {
                    AppLogger.logHexExchange(
                        label,
                        "(read)",
                        HexConverter.convertHexToString(decodedResponse, " ", maxBytes = 64),
                        "OK (${decodedResponse.size}B)"
                    )
                }

                return decodedResponse
            } catch (_: IncompleteMessageException) {
                isIncomplete = true
            } catch (ex: BadMessageException) {
                AppLogger.logException(ex, "QualcommSerial.getResponse bad message")
                throw BadConnectionException(
                    message = ex.message ?: "Bad Qualcomm message",
                    lastCommandHex = lastCommandHex,
                    lastResponseHex = lastResponseHex,
                    lastOffsetBytes = lastOffsetBytes,
                    cause = ex
                )
            } catch (ex: Exception) {
                AppLogger.logException(ex, "QualcommSerial.getResponse exception")
                throw BadConnectionException(
                    message = "Qualcomm USB read failed: ${ex.message}",
                    lastCommandHex = lastCommandHex,
                    lastResponseHex = lastResponseHex,
                    lastOffsetBytes = lastOffsetBytes,
                    cause = ex
                )
            }
        } while (isIncomplete)

        throw BadConnectionException(
            message = "Qualcomm response failed",
            lastCommandHex = lastCommandHex,
            lastResponseHex = lastResponseHex,
            lastOffsetBytes = lastOffsetBytes
        )
    }

    /**
     * Original C#: `QualcommSerial.FormatCommand(byte[] Command)` in `QualcommSerial.cs`
     * Wraps [command] in HDLC `0x7E ... CRC16_LE ... 0x7E` with `0x7D` / `XOR 0x20` escaping.
     */
    internal fun formatCommand(command: ByteArray): ByteArray {
        if (command.isEmpty()) {
            throw BadMessageException("Cannot format empty Qualcomm command")
        }

        // Worst-case escaped payload (2 * command.size) + worst-case escaped 2-byte CRC (4) + 2 framing 0x7E bytes.
        // Note: C# allocated (Command.Length * 2) + 4, which could overflow if both CRC bytes needed escaping
        // AND every payload byte needed escaping; + 6 prevents IndexOutOfBounds while producing identical output bytes.
        val decoded = ByteArray((command.size * 2) + 6)
        var outLen = 0

        decoded[outLen++] = 0x7E

        for (i in command.indices) {
            val b = command[i]
            if (b == 0x7D.toByte() || b == 0x7E.toByte()) {
                decoded[outLen++] = 0x7D
                decoded[outLen++] = (b.toInt() xor 0x20).toByte()
            } else {
                decoded[outLen++] = b
            }
        }

        val checksum = crc16.calculateChecksum(command).toInt()
        val crcLo = (checksum and 0xFF).toByte()
        if (crcLo == 0x7D.toByte() || crcLo == 0x7E.toByte()) {
            decoded[outLen++] = 0x7D
            decoded[outLen++] = (crcLo.toInt() xor 0x20).toByte()
        } else {
            decoded[outLen++] = crcLo
        }

        val crcHi = ((checksum ushr 8) and 0xFF).toByte()
        if (crcHi == 0x7D.toByte() || crcHi == 0x7E.toByte()) {
            decoded[outLen++] = 0x7D
            decoded[outLen++] = (crcHi.toInt() xor 0x20).toByte()
        } else {
            decoded[outLen++] = crcHi
        }

        decoded[outLen++] = 0x7E

        return decoded.copyOf(outLen)
    }

    /**
     * Original C#: `QualcommSerial.DecodeResponse(byte[] Response, UInt32 Length)` in `QualcommSerial.cs`
     * Unframes HDLC `0x7E ... CRC16_LE ... 0x7E`, unescapes `0x7D`, and verifies CRC16.
     */
    internal fun decodeResponse(response: ByteArray, length: Int): ByteArray {
        if (response.isEmpty() || length <= 0 || response[0] != 0x7E.toByte()) {
            throw BadMessageException(
                message = "Qualcomm HDLC response does not start with 0x7E.",
                lastCommandHex = lastCommandHex,
                lastResponseHex = lastResponseHex,
                lastOffsetBytes = lastOffsetBytes
            )
        }

        val sourceLength = length
        var outLength = 0
        var sourcePos = 1

        val message = ByteArray(sourceLength)

        while (sourcePos < sourceLength) {
            if (response[sourcePos] == 0x7E.toByte()) {
                break
            }

            if (response[sourcePos] == 0x7D.toByte()) {
                sourcePos++
                if (sourcePos >= sourceLength) {
                    throw IncompleteMessageException("Truncated escape sequence at end of HDLC frame")
                }
                message[outLength++] = (response[sourcePos].toInt() xor 0x20).toByte()
            } else {
                message[outLength++] = response[sourcePos]
            }

            sourcePos++
        }

        if (sourcePos == sourceLength) {
            throw IncompleteMessageException()
        }

        if (outLength < 3) {
            throw BadMessageException(
                message = "Decoded Qualcomm HDLC frame shorter than 3 bytes ($outLength).",
                lastCommandHex = lastCommandHex,
                lastResponseHex = lastResponseHex,
                lastOffsetBytes = lastOffsetBytes
            )
        }

        val trimmedMessage = message.copyOf(outLength - 2)
        val checksum = crc16.calculateChecksum(trimmedMessage).toInt()
        val expectedLo = (checksum and 0xFF).toByte()
        val expectedHi = ((checksum ushr 8) and 0xFF).toByte()

        if (expectedLo != message[outLength - 2] || expectedHi != message[outLength - 1]) {
            throw BadMessageException(
                message = "Qualcomm HDLC CRC16 mismatch.",
                lastCommandHex = lastCommandHex,
                lastResponseHex = lastResponseHex,
                lastOffsetBytes = lastOffsetBytes
            )
        }

        return trimmedMessage
    }

    /**
     * Original C#: `QualcommSerial.SetTimeOut(int v)` in `QualcommSerial.cs`
     */
    fun setTimeOut(ms: Int) {
        timeoutMs = ms.coerceAtLeast(1)
    }

    /**
     * Original C#: `QualcommSerial.Close()` / `Dispose()` in `QualcommSerial.cs`
     */
    override fun close() {
        if (disposed) return
        disposed = true
        try {
            pipe.close()
        } catch (_: Exception) {
        }
    }
}
