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
import com.example.util.AppLogger
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * Ported from `QualcommSaharaCommand.cs` (`WPinternals.QualcommSaharaCommand`)
 */
enum class QualcommSaharaCommand(val id: UInt) {
    HelloRequest(0x01u),
    HelloResponse(0x02u),
    ReadData(0x03u),
    EndTransfer(0x04u),
    DoneRequest(0x05u),
    DoneResponse(0x06u),
    ResetRequest(0x07u),
    ResetResponse(0x08u),
    MemoryDebug(0x09u),
    MemoryRead(0x0Au),
    CommandReady(0x0Bu),
    SwitchMode(0x0Cu),
    ExecuteRequest(0x0Du),
    ExecuteResponse(0x0Eu),
    ExecuteData(0x0Fu),
    MemoryDebug64(0x10u),
    MemoryRead64(0x11u),
    MemoryReadData64(0x12u),
    ResetStateMachineIdentifier(0x13u)
}

/**
 * Ported from `QualcommSaharaMode.cs` (`WPinternals.QualcommSaharaMode`)
 */
enum class QualcommSaharaMode(val id: UInt) {
    ImageTransferPending(0x00u),
    ImageTransferComplete(0x01u),
    MemoryDebug(0x02u),
    Command(0x03u)
}

/**
 * Ported from `QualcommSahara.cs` (`WPinternals.QualcommSahara`).
 *
 * Implements Qualcomm Sahara (Path B) handshake, Root Key Hash read, programmer image streaming
 * via seekable `FileChannel`, mode switch, reset, and programmer launch.
 */
class QualcommSahara(
    private val serial: QualcommSerial
) {
    init {
        // Original C#: `QualcommSahara(QualcommSerial Serial)` sets both framing flags to false.
        serial.encodeCommands = false
        serial.decodeResponses = false
    }

    companion object {
        /**
         * Original C#: `QualcommSahara.BuildCommandPacket(QualcommSaharaCommand, byte[])`
         */
        internal fun buildCommandPacket(
            saharaCommand: QualcommSaharaCommand,
            commandBuffer: ByteArray? = null
        ): ByteArray {
            val commandId = saharaCommand.id
            val commandBufferLength = commandBuffer?.size?.toUInt() ?: 0u
            val length = 0x8u + commandBufferLength

            val packet = ByteArray(length.toInt())
            ByteOperations.writeUInt32(packet, 0x00, commandId)
            ByteOperations.writeUInt32(packet, 0x04, length)

            if (commandBuffer != null && commandBuffer.isNotEmpty()) {
                System.arraycopy(commandBuffer, 0, packet, 0x08, commandBuffer.size)
            }
            return packet
        }

        /**
         * Original C#: `QualcommSahara.BuildHelloResponsePacket(QualcommSaharaMode, UInt32, UInt32, UInt32)`
         */
        internal fun buildHelloResponsePacket(
            saharaMode: QualcommSaharaMode,
            protocolVersion: UInt = 2u,
            supportedVersion: UInt = 1u,
            maxPacketLength: UInt = 0u // 0: Status OK
        ): ByteArray {
            val hello = ByteArray(0x28)
            ByteOperations.writeUInt32(hello, 0x00, protocolVersion)
            ByteOperations.writeUInt32(hello, 0x04, supportedVersion)
            ByteOperations.writeUInt32(hello, 0x08, maxPacketLength)
            ByteOperations.writeUInt32(hello, 0x0C, saharaMode.id)
            ByteOperations.writeUInt32(hello, 0x10, 0u)
            ByteOperations.writeUInt32(hello, 0x14, 0u)
            ByteOperations.writeUInt32(hello, 0x18, 0u)
            ByteOperations.writeUInt32(hello, 0x1C, 0u)
            ByteOperations.writeUInt32(hello, 0x20, 0u)
            ByteOperations.writeUInt32(hello, 0x24, 0u)

            return buildCommandPacket(QualcommSaharaCommand.HelloResponse, hello)
        }

        /**
         * Original C#: `QualcommSahara.BuildExecuteRequestPacket(UInt32 RequestID)`
         */
        internal fun buildExecuteRequestPacket(requestId: UInt): ByteArray {
            val execute = ByteArray(0x04)
            ByteOperations.writeUInt32(execute, 0x00, requestId)
            return buildCommandPacket(QualcommSaharaCommand.ExecuteRequest, execute)
        }

        /**
         * Original C#: `QualcommSahara.BuildExecuteDataPacket(UInt32 RequestID)`
         */
        internal fun buildExecuteDataPacket(requestId: UInt): ByteArray {
            val execute = ByteArray(0x04)
            ByteOperations.writeUInt32(execute, 0x00, requestId)
            return buildCommandPacket(QualcommSaharaCommand.ExecuteData, execute)
        }
    }

    /**
     * Original C#: `QualcommSahara.GetRKHs()` in `QualcommSahara.cs`
     */
    fun getRkhs(): List<ByteArray> {
        serial.sendData(buildExecuteRequestPacket(0x3u), label = "Sahara ExecuteRequest(0x3)")

        val readDataRequest = serial.getResponse(null, label = "Sahara ExecuteResponse")
        if (readDataRequest.size < 0x10) {
            throw BadConnectionException(
                message = "Sahara ExecuteResponse too short (${readDataRequest.size} bytes).",
                lastCommandHex = serial.lastCommandHex,
                lastResponseHex = serial.lastResponseHex
            )
        }
        val responseId = ByteOperations.readUInt32(readDataRequest, 0)
        if (responseId != 0xEu) {
            throw BadConnectionException(
                message = "Unexpected Sahara ExecuteResponse ID 0x${responseId.toString(16)} (expected 0x0E).",
                lastCommandHex = serial.lastCommandHex,
                lastResponseHex = serial.lastResponseHex
            )
        }

        val rkhLength = ByteOperations.readUInt32(readDataRequest, 0x0C).toInt()
        if (rkhLength <= 0 || rkhLength > 0x4000) {
            throw BadConnectionException(
                message = "Invalid Sahara RKH length: $rkhLength bytes.",
                lastCommandHex = serial.lastCommandHex,
                lastResponseHex = serial.lastResponseHex
            )
        }

        serial.sendData(buildExecuteDataPacket(0x3u), label = "Sahara ExecuteData(0x3)")

        val response = serial.getResponse(null, length = rkhLength, label = "Sahara RKH Data")
        val rootKeyHashes = mutableListOf<ByteArray>()
        val count = (response.size.coerceAtMost(rkhLength)) / 0x20
        for (i in 0 until count) {
            rootKeyHashes.add(response.copyOfRange(i * 0x20, (i + 1) * 0x20))
        }
        return rootKeyHashes
    }

    /**
     * Original C#: `QualcommSahara.GetRKH()` in `QualcommSahara.cs`
     *
     * TODO(UNVERIFIED): In WPinternals, `GetRKH()` transitions the phone into `QualcommSaharaMode.Command`
     * (`0x03`) without calling `SwitchMode(ImageTransferPending)` or `ResetSahara()` afterwards.
     * If a subsequent `SendImage()` expects an incoming `HelloRequest` (`0x01`), the device may need
     * a mode switch or reconnect unless reset first.
     */
    fun getRkh(): ByteArray? {
        var step = 0
        val offset = 0u
        val length = 0u
        try {
            step = 1
            val hello = serial.getResponse(byteArrayOf(0x01, 0x00, 0x00, 0x00), label = "Sahara Hello")
            logHelloPacket(hello)

            step = 2
            val helloResponse = buildHelloResponsePacket(QualcommSaharaMode.Command)
            serial.sendData(helloResponse, label = "Sahara HelloResponse(Command)")

            step = 3
            val readDataRequest = serial.getResponse(null, label = "Sahara CommandReady")
            val responseId = ByteOperations.readUInt32(readDataRequest, 0)
            if (responseId != 0xBu) {
                throw BadConnectionException(
                    message = "Expected Sahara CommandReady (0x0B), received 0x${responseId.toString(16)}.",
                    lastCommandHex = serial.lastCommandHex,
                    lastResponseHex = serial.lastResponseHex
                )
            }

            step = 4
            val rkhs = getRkhs()
            return rkhs.firstOrNull()
        } catch (ex: Exception) {
            AppLogger.logException(
                ex,
                "Sahara.getRkh step=$step offset=0x${offset.toString(16).uppercase()} len=0x${length.toString(16).uppercase()}"
            )
            throw ex
        }
    }

    /**
     * Original C#: `QualcommSahara.SendImage(string Path)` in `QualcommSahara.cs`
     *
     * Streams requested byte ranges directly from [programmerChannel] via seek without loading the
     * entire programmer file into RAM.
     */
    fun sendImage(
        programmerName: String,
        programmerChannel: FileChannel,
        programmerSizeBytes: Long,
        onProgress: ((bytesSent: Long, totalBytes: Long) -> Unit)? = null
    ): Boolean {
        AppLogger.log("Sending programmer: $programmerName ($programmerSizeBytes bytes)")

        var step = 0
        var offset = 0L
        var length = 0L
        var totalSent = 0L
        var imageBuffer: ByteArray? = null

        try {
            step = 1
            val hello = serial.getResponse(byteArrayOf(0x01, 0x00, 0x00, 0x00), label = "Sahara Hello")
            logHelloPacket(hello)

            step = 2
            val helloResponse = buildHelloResponsePacket(QualcommSaharaMode.ImageTransferPending)
            serial.sendData(helloResponse, label = "Sahara HelloResponse(ImageTransferPending)")

            step = 3
            while (true) {
                step = 4
                val readDataRequest = serial.getResponse(null, label = "Sahara ReadData/EndTransfer")
                if (readDataRequest.size < 8) {
                    throw BadConnectionException(
                        message = "Sahara packet too short (${readDataRequest.size} bytes).",
                        lastCommandHex = serial.lastCommandHex,
                        lastResponseHex = serial.lastResponseHex,
                        lastOffsetBytes = offset
                    )
                }
                val responseId = ByteOperations.readUInt32(readDataRequest, 0)
                if (responseId == QualcommSaharaCommand.EndTransfer.id) {
                    break
                }

                when (responseId) {
                    QualcommSaharaCommand.ReadData.id -> {
                        if (readDataRequest.size < 0x14) {
                            throw BadConnectionException(
                                message = "Sahara READ_DATA (0x03) packet too short (${readDataRequest.size} bytes).",
                                lastCommandHex = serial.lastCommandHex,
                                lastResponseHex = serial.lastResponseHex,
                                lastOffsetBytes = offset
                            )
                        }
                        offset = ByteOperations.readUInt32(readDataRequest, 0x0C).toLong() and 0xFFFFFFFFL
                        length = ByteOperations.readUInt32(readDataRequest, 0x10).toLong() and 0xFFFFFFFFL
                    }

                    QualcommSaharaCommand.MemoryReadData64.id -> {
                        if (readDataRequest.size < 0x20) {
                            throw BadConnectionException(
                                message = "Sahara 64BIT_READ_DATA (0x12) packet too short (${readDataRequest.size} bytes).",
                                lastCommandHex = serial.lastCommandHex,
                                lastResponseHex = serial.lastResponseHex,
                                lastOffsetBytes = offset
                            )
                        }
                        offset = ByteOperations.readUInt64(readDataRequest, 0x10).toLong()
                        length = ByteOperations.readUInt64(readDataRequest, 0x18).toLong()
                    }

                    else -> {
                        step = 5
                        throw BadConnectionException(
                            message = "Unexpected Sahara packet ID 0x${responseId.toString(16)} during SendImage (expected 0x03, 0x12, or 0x04).",
                            lastCommandHex = serial.lastCommandHex,
                            lastResponseHex = serial.lastResponseHex,
                            lastOffsetBytes = offset
                        )
                    }
                }
                serial.lastOffsetBytes = offset

                if (length <= 0L || length > 16L * 1024L * 1024L) {
                    throw BadMessageException(
                        message = "Invalid Sahara ReadData length $length at offset 0x${offset.toString(16)}",
                        lastCommandHex = serial.lastCommandHex,
                        lastResponseHex = serial.lastResponseHex,
                        lastOffsetBytes = offset
                    )
                }
                val lenInt = length.toInt()
                if (imageBuffer == null || imageBuffer.size != lenInt) {
                    imageBuffer = ByteArray(lenInt)
                }

                if (programmerChannel.position() != offset) {
                    programmerChannel.position(offset)
                }

                step = 6
                val bb = ByteBuffer.wrap(imageBuffer, 0, lenInt)
                while (bb.hasRemaining()) {
                    val n = programmerChannel.read(bb)
                    if (n < 0) {
                        throw BadMessageException(
                            message = "Unexpected EOF reading programmer at offset 0x${offset.toString(16)} (len=0x${length.toString(16)})",
                            lastCommandHex = serial.lastCommandHex,
                            lastResponseHex = serial.lastResponseHex,
                            lastOffsetBytes = offset
                        )
                    }
                }

                step = 7
                val pktTag = if (responseId == QualcommSaharaCommand.MemoryReadData64.id) "64bit" else "32bit"
                serial.sendData(imageBuffer, label = "Sahara Image($pktTag) @0x${offset.toString(16).uppercase()}")
                totalSent += lenInt
                onProgress?.invoke(totalSent, programmerSizeBytes.coerceAtLeast(totalSent))
            }

            AppLogger.log("Programmer loaded into phone memory ($totalSent bytes)")
            return true
        } catch (ex: Exception) {
            AppLogger.logException(
                ex,
                "Sahara.sendImage step=$step offset=0x${offset.toString(16).uppercase()} len=0x${length.toString(16).uppercase()}"
            )
            throw ex
        }
    }

    /**
     * Original C#: `QualcommSahara.Handshake()` in `QualcommSahara.cs`
     * Reads `HelloRequest` (0x01), sends `HelloResponse(ImageTransferPending)`, expects `ReadData` (0x03).
     */
    fun handshake(): Boolean {
        return try {
            val hello = serial.getResponse(byteArrayOf(0x01, 0x00, 0x00, 0x00), label = "Sahara Hello")
            logHelloPacket(hello)

            val helloResponse = buildHelloResponsePacket(QualcommSaharaMode.ImageTransferPending)
            serial.sendData(helloResponse, label = "Sahara Handshake")
            val resp = serial.getResponse(null, label = "Sahara Handshake RX")
            if (resp.size < 4) return false
            val cmdId = ByteOperations.readUInt32(resp, 0)
            cmdId == QualcommSaharaCommand.ReadData.id || cmdId == QualcommSaharaCommand.MemoryReadData64.id
        } catch (ex: Exception) {
            AppLogger.log("An unexpected error happened")
            AppLogger.logException(ex, "QualcommSahara.handshake")
            false
        }
    }

    /**
     * Original C#: `QualcommSahara.ResetSahara()` in `QualcommSahara.cs`
     */
    fun resetSahara() {
        serial.sendCommand(
            buildCommandPacket(QualcommSaharaCommand.ResetRequest),
            byteArrayOf(0x08, 0x00, 0x00, 0x00),
            label = "Sahara Reset"
        )
    }

    /**
     * Original C#: `QualcommSahara.SwitchMode(QualcommSaharaMode Mode)` in `QualcommSahara.cs`
     */
    fun switchMode(mode: QualcommSaharaMode) {
        val payload = ByteArray(0x04)
        ByteOperations.writeUInt32(payload, 0x00, mode.id)
        val switchModeCommand = buildCommandPacket(QualcommSaharaCommand.SwitchMode, payload)

        val responsePattern: ByteArray? = when (mode) {
            QualcommSaharaMode.ImageTransferPending -> byteArrayOf(0x04, 0x00, 0x00, 0x00)
            QualcommSaharaMode.MemoryDebug -> byteArrayOf(0x09, 0x00, 0x00, 0x00)
            QualcommSaharaMode.Command -> byteArrayOf(0x0B, 0x00, 0x00, 0x00)
            QualcommSaharaMode.ImageTransferComplete -> null
        }
        serial.sendCommand(switchModeCommand, responsePattern, label = "Sahara SwitchMode($mode)")
    }

    /**
     * Original C#: `QualcommSahara.StartProgrammer()` in `QualcommSahara.cs`
     *
     * Sends `DoneRequest` (0x05) and expects `DoneResponse` (0x06).
     *
     * TODO(UNVERIFIED): Original C# retried `DoneRequest` up to 3 times on `BadConnectionException`.
     * Per Android Emergency safety rules ("No retries or resends. Stop at the first error"), this
     * port sends `DoneRequest` exactly ONCE and immediately fails if `DoneResponse` is not received.
     */
    fun startProgrammer() {
        AppLogger.log("Starting programmer")
        val doneCommand = buildCommandPacket(QualcommSaharaCommand.DoneRequest)
        serial.sendCommand(
            doneCommand,
            byteArrayOf(0x06, 0x00, 0x00, 0x00),
            label = "Sahara StartProgrammer"
        )
        AppLogger.log("Programmer being launched on phone")
    }

    /**
     * Original C#: `QualcommSahara.LoadProgrammer(string ProgrammerPath)` in `QualcommSahara.cs`
     */
    fun loadProgrammer(
        programmerName: String,
        programmerChannel: FileChannel,
        programmerSizeBytes: Long,
        onProgress: ((bytesSent: Long, totalBytes: Long) -> Unit)? = null
    ): Boolean {
        val sendImageResult = sendImage(programmerName, programmerChannel, programmerSizeBytes, onProgress)
        if (!sendImageResult) {
            return false
        }
        startProgrammer()
        return true
    }

    private fun logHelloPacket(hello: ByteArray) {
        if (hello.size >= 0x18) {
            AppLogger.log("Sahara Protocol: 0x${ByteOperations.readUInt32(hello, 0x08).toString(16).uppercase().padStart(8, '0')}")
            AppLogger.log("Sahara Supported: 0x${ByteOperations.readUInt32(hello, 0x0C).toString(16).uppercase().padStart(8, '0')}")
            AppLogger.log("Sahara MaxLength: 0x${ByteOperations.readUInt32(hello, 0x10).toString(16).uppercase().padStart(8, '0')}")
            AppLogger.log("Sahara Mode: 0x${ByteOperations.readUInt32(hello, 0x14).toString(16).uppercase().padStart(8, '0')}")
        }
    }
}
