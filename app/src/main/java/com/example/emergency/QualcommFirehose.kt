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
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets

data class FirehoseXmlResponse(
    val ack: Boolean,
    val rawMode: Boolean?,
    val responses: List<String>
)

/**
 * Metadata and command plan parsed read-only from a Lumia `.edp` Emergency Download Payload
 * (`QualcommFirehose.SendEdPayload` format). Used for DRY RUN inspection without sending any USB bytes.
 */
data class EdPayloadSummary(
    val isValidHeader: Boolean,
    val buildTime: String,
    val buildDate: String,
    val version: String,
    val info: String,
    val totalSizeBytes: Long,
    val commands: List<EdPayloadCommandStep>
)

data class EdPayloadCommandStep(
    val index: Int,
    val commandName: String,
    val headerOffset: Long,
    val dataOffset: Long,
    val dataLengthBytes: Long,
    val isXml: Boolean,
    val isRawData: Boolean,
    val xmlPreview: String? = null
)

/**
 * Ported from `QualcommFirehose.cs` (`WPinternals.QualcommFirehose`).
 *
 * Implements Firehose programmer handshake (`ConnectToProgrammer`, `ConnectToProgrammerInTestMode`),
 * XML `Reset`, and streaming `.edp` Emergency Download Payload execution (`SendEdPayload`).
 */
class QualcommFirehose(
    private val serial: QualcommSerial
) {
    companion object {
        /**
         * Exact 17-byte ASCII header verified in `QualcommFirehose.SendEdPayload`:
         * `"Emergency Payload"`
         */
        val VALID_REFERENCE_PAYLOAD_HEADER: ByteArray = byteArrayOf(
            0x45, 0x6D, 0x65, 0x72, 0x67, 0x65, 0x6E, 0x63, 0x79,
            0x20, 0x50, 0x61, 0x79, 0x6C, 0x6F, 0x61, 0x64
        )

        private const val STREAM_CHUNK_BYTES = 0x4000 // 16 KiB streaming cap aligned with Android usbfs 16 KB bulkTransfer limit
        private const val MAX_FIREHOSE_RESPONSE_READS = 64

        /**
         * Read-only inspection of an `.edp` payload file via [FileChannel] (zero USB writes,
         * never loads full `.edp` into RAM). Used by the DRY RUN screen to list every command & write.
         */
        fun inspectEdPayload(payloadChannel: FileChannel, payloadSize: Long): EdPayloadSummary {
            payloadChannel.position(0L)
            val header = readExactOrLess(payloadChannel, 17)
            if (!header.contentEquals(VALID_REFERENCE_PAYLOAD_HEADER)) {
                return EdPayloadSummary(
                    isValidHeader = false,
                    buildTime = "",
                    buildDate = "",
                    version = "",
                    info = "",
                    totalSizeBytes = payloadSize,
                    commands = emptyList()
                )
            }

            payloadChannel.position(0x64L)
            val buildTime = String(readExactOrLess(payloadChannel, 0x64), StandardCharsets.US_ASCII).trim('\u0000')
            val buildDate = String(readExactOrLess(payloadChannel, 0x64), StandardCharsets.US_ASCII).trim('\u0000')
            val version = String(readExactOrLess(payloadChannel, 0x64), StandardCharsets.US_ASCII).trim('\u0000')
            val info = String(readExactOrLess(payloadChannel, 0x670), StandardCharsets.US_ASCII).trim('\u0000')

            val commands = mutableListOf<EdPayloadCommandStep>()
            val headerBuf = ByteArray(0x200)
            val probeBuf = ByteArray(0x200)
            var index = 0

            while (payloadChannel.position() < payloadSize) {
                val cmdHeaderOffset = payloadChannel.position()
                val headerRead = readFullyInto(payloadChannel, headerBuf, 0x200)
                if (headerRead < 0x10) break

                val commandName = String(headerBuf, 0x0C, headerRead - 0x0C, StandardCharsets.US_ASCII)
                    .trim('\u0000')
                val dataStart = payloadChannel.position()
                var dataEnd = dataStart

                while (payloadChannel.position() < payloadSize) {
                    val blockStart = payloadChannel.position()
                    val n = readFullyInto(payloadChannel, probeBuf, 0x200)
                    if (n <= 0) break
                    if (n >= 16 &&
                        probeBuf[12] == 77.toByte() && // 'M'
                        probeBuf[13] == 83.toByte() && // 'S'
                        probeBuf[14] == 71.toByte() && // 'G'
                        probeBuf[15] == 95.toByte()    // '_'
                    ) {
                        payloadChannel.position(blockStart)
                        break
                    }
                    dataEnd = payloadChannel.position()
                }

                val dataLen = dataEnd - dataStart
                val isXml = commandName.contains("XML")
                val isRaw = commandName.contains("RAW_DATA")
                var xmlPreview: String? = null
                if (isXml && dataLen > 0 && dataLen <= 0x4000) {
                    val savedPos = payloadChannel.position()
                    payloadChannel.position(dataStart)
                    val xmlBytes = readExactOrLess(payloadChannel, dataLen.toInt())
                    xmlPreview = String(xmlBytes, StandardCharsets.US_ASCII).trim('\u0000')
                    payloadChannel.position(savedPos)
                }

                commands.add(
                    EdPayloadCommandStep(
                        index = index++,
                        commandName = commandName,
                        headerOffset = cmdHeaderOffset,
                        dataOffset = dataStart,
                        dataLengthBytes = dataLen,
                        isXml = isXml,
                        isRawData = isRaw,
                        xmlPreview = xmlPreview
                    )
                )
            }

            return EdPayloadSummary(
                isValidHeader = true,
                buildTime = buildTime,
                buildDate = buildDate,
                version = version,
                info = info,
                totalSizeBytes = payloadSize,
                commands = commands
            )
        }

        private fun readExactOrLess(channel: FileChannel, count: Int): ByteArray {
            val out = ByteArray(count)
            val n = readFullyInto(channel, out, count)
            return if (n == count) out else out.copyOf(n.coerceAtLeast(0))
        }

        private fun readFullyInto(channel: FileChannel, dest: ByteArray, count: Int): Int {
            val bb = ByteBuffer.wrap(dest, 0, count)
            var total = 0
            while (bb.hasRemaining()) {
                val n = channel.read(bb)
                if (n < 0) break
                total += n
            }
            return total
        }
    }

    /**
     * Original C#: `QualcommFirehose.ConnectToProgrammer(byte[] PacketFromPcToProgrammer)`
     * in `QualcommFirehose.cs`.
     *
     * TODO(UNVERIFIED): Original C# looped up to 6 times (`HelloSendCount < 6`) resending the
     * Hello packet on timeout or failure. Per Android Emergency safety rules ("No retries or
     * resends. Stop at the first error"), this port sends the Hello packet ONCE and fails
     * immediately on error or signature authentication failure.
     */
    fun connectToProgrammer(packetFromPcToProgrammer: ByteArray): Boolean {
        serial.setTimeOut(200)
        AppLogger.log("Send Hello to programmer (single attempt; no retries)")
        serial.sendData(packetFromPcToProgrammer, label = "Firehose Hello")
        AppLogger.log("Hello packet accepted")

        serial.setTimeOut(500)
        var incoming = String(serial.getResponse(null, label = "Firehose Hello RX"), StandardCharsets.US_ASCII)
        AppLogger.log("In: $incoming")
        serial.setTimeOut(200)

        if (incoming.contains("Chip serial num")) {
            incoming = String(serial.getResponse(null, label = "Firehose Hello RX 2"), StandardCharsets.US_ASCII)
            AppLogger.log("In: $incoming")
            AppLogger.log("Incoming Hello-packets received")
        }

        var reads = 0
        while (!incoming.contains("response value")) {
            if (++reads > MAX_FIREHOSE_RESPONSE_READS) {
                throw BadConnectionException(
                    message = "Firehose programmer did not send 'response value' after $MAX_FIREHOSE_RESPONSE_READS reads.",
                    lastCommandHex = serial.lastCommandHex,
                    lastResponseHex = serial.lastResponseHex,
                    lastOffsetBytes = serial.lastOffsetBytes
                )
            }
            incoming = String(serial.getResponse(null, label = "Firehose RX"), StandardCharsets.US_ASCII)
            AppLogger.log("In: $incoming")
        }

        AppLogger.log("Incoming Hello-response received")

        return if (!incoming.contains("Failed to authenticate Digital Signature.")) {
            true
        } else {
            AppLogger.log("Programmer failed to authenticate Digital Signature")
            false
        }
    }

    /**
     * Original C#: `QualcommFirehose.ConnectToProgrammerInTestMode()` in `QualcommFirehose.cs`
     * Exact 0x20C-byte packet:
     * - offset 0x000: LE uint32 `0x57503730`
     * - offset 0x028: LE uint32 `0x57503730`
     * - offset 0x048: LE uint16 `0x4445`
     * - offset 0x208: LE uint32 `0x57503730`
     */
    fun connectToProgrammerInTestMode(): Boolean {
        val helloPacketFromPcToProgrammer = ByteArray(0x20C)
        ByteOperations.writeUInt32(helloPacketFromPcToProgrammer, 0x00, 0x57503730u)
        ByteOperations.writeUInt32(helloPacketFromPcToProgrammer, 0x28, 0x57503730u)
        ByteOperations.writeUInt32(helloPacketFromPcToProgrammer, 0x208, 0x57503730u)
        ByteOperations.writeUInt16(helloPacketFromPcToProgrammer, 0x48, 0x4445u)

        val handshakeCompleted = connectToProgrammer(helloPacketFromPcToProgrammer)
        if (handshakeCompleted) {
            AppLogger.log("Handshake completed with programmer in testmode")
        } else {
            AppLogger.log("Handshake with programmer failed")
        }
        return handshakeCompleted
    }

    /**
     * Original C#: `QualcommFirehose.Reset()` in `QualcommFirehose.cs`
     */
    fun reset(): Boolean {
        val connected = connectToProgrammerInTestMode()
        if (!connected) {
            return false
        }

        AppLogger.log("Rebooting phone")
        val command03 = "<?xml version=\"1.0\" ?><data><power value=\"reset\"/></data>"
        AppLogger.log("Out: $command03")
        serial.sendData(command03.toByteArray(StandardCharsets.US_ASCII), label = "Firehose Reset XML")

        var incoming: String
        var reads = 0
        do {
            if (++reads > MAX_FIREHOSE_RESPONSE_READS) {
                throw BadConnectionException(
                    message = "Firehose reset did not receive 'response value'.",
                    lastCommandHex = serial.lastCommandHex,
                    lastResponseHex = serial.lastResponseHex
                )
            }
            incoming = String(serial.getResponse(null, label = "Firehose Reset RX"), StandardCharsets.US_ASCII)
            AppLogger.log("In: $incoming")
        } while (!incoming.contains("response value"))

        serial.close()
        return true
    }

    /**
     * Original C#: `QualcommFirehose.SendEdPayload(string ProgrammerPath, string PayloadPath)`
     * in `QualcommFirehose.cs`.
     *
     * Streams `.edp` command payloads directly from [payloadChannel] without loading the whole
     * payload file into RAM. Preserves exact header checks, metadata parsing, 2000ms wait,
     * `MSG_` boundary detection, `ProgrammerRawMode` state machine, and `ACK` verification.
     *
     * TODO(UNVERIFIED): For a single `RAW_DATA` command span larger than 64 KiB, data is streamed
     * in 64 KiB USB bulk OUT transfers rather than concatenating the entire span into one byte array
     * (matching Firehose rawmode byte-stream semantics while avoiding Android OOM).
     */
    fun sendEdPayload(
        payloadChannel: FileChannel,
        payloadSize: Long,
        onProgress: ((bytesSent: Long, totalBytes: Long, currentCommand: String) -> Unit)? = null
    ): Boolean {
        payloadChannel.position(0L)
        val payloadHeader = readExactOrLess(payloadChannel, 17)
        if (!payloadHeader.contentEquals(VALID_REFERENCE_PAYLOAD_HEADER)) {
            AppLogger.log("Invalid Emergency Payload header")
            return false
        }

        payloadChannel.position(0x64L)
        val buildTime = String(readExactOrLess(payloadChannel, 0x64), StandardCharsets.US_ASCII).trim('\u0000')
        val buildDate = String(readExactOrLess(payloadChannel, 0x64), StandardCharsets.US_ASCII).trim('\u0000')
        val version = String(readExactOrLess(payloadChannel, 0x64), StandardCharsets.US_ASCII).trim('\u0000')
        val info = String(readExactOrLess(payloadChannel, 0x670), StandardCharsets.US_ASCII).trim('\u0000')

        AppLogger.log("Emergency flasher version 0.1")
        AppLogger.log("Programmer information:")
        AppLogger.log("Build time: $buildTime")
        AppLogger.log("Build date: $buildDate")
        AppLogger.log("Version: $version")
        AppLogger.log("Info: $info")

        AppLogger.log("Waiting...")
        Thread.sleep(2000L)
        AppLogger.log("Waiting...OK")

        var terminated = false
        var connected = false
        var programmerRawMode = false

        val headerBlock = ByteArray(0x200)
        val probeBlock = ByteArray(0x200)
        val streamBuf = ByteArray(STREAM_CHUNK_BYTES)

        while (!terminated) {
            val headerOffset = payloadChannel.position()
            if (headerOffset >= payloadSize) break

            val headerRead = readFullyInto(payloadChannel, headerBlock, 0x200)
            if (headerRead < 0x10) break

            val programmerCommand = String(headerBlock, 0x0C, headerRead - 0x0C, StandardCharsets.US_ASCII)
                .trim('\u0000')
            AppLogger.log(programmerCommand)
            serial.lastOffsetBytes = headerOffset

            // Locate span of data blocks belonging to this command until next `MSG_` block or EOF
            val dataStart = payloadChannel.position()
            var dataEnd = dataStart

            while (true) {
                if (payloadChannel.position() >= payloadSize) {
                    terminated = true
                    break
                }
                val blockPos = payloadChannel.position()
                val n = readFullyInto(payloadChannel, probeBlock, 0x200)
                if (n <= 0) {
                    terminated = true
                    break
                }
                if (n >= 16 &&
                    probeBlock[12] == 77.toByte() && // 'M'
                    probeBlock[13] == 83.toByte() && // 'S'
                    probeBlock[14] == 71.toByte() && // 'G'
                    probeBlock[15] == 95.toByte()    // '_'
                ) {
                    payloadChannel.position(blockPos)
                    break
                }
                dataEnd = payloadChannel.position()
            }

            val nextCommandPos = payloadChannel.position()
            val dataLength = dataEnd - dataStart

            var expectingReplyFromProgrammer = false
            if (!programmerCommand.contains("RAW_DATA") && !programmerRawMode) {
                expectingReplyFromProgrammer = true
            }
            if (programmerCommand.contains("LAST") && programmerRawMode) {
                expectingReplyFromProgrammer = true
            }
            if (programmerCommand.contains("DATA_ALL") && programmerRawMode) {
                expectingReplyFromProgrammer = true
            }

            if (programmerCommand.contains("RAW_DATA") && !programmerRawMode) {
                AppLogger.log("Phone is not in raw mode ON, leaving...")
                serial.close()
                AppLogger.log("Phone has been emergency flashed unsuccessfully!")
                return false
            }

            if (!programmerCommand.contains("RAW_DATA") && programmerRawMode) {
                AppLogger.log("Phone is not in raw mode ON, leaving...")
                serial.close()
                AppLogger.log("Phone has been emergency flashed unsuccessfully!")
                return false
            }

            // Prepare small packet if XML or not yet connected (VIP Hello); stream directly if large RAW_DATA
            var smallPacket: ByteArray? = null
            if (programmerCommand.contains("XML") || !connected || dataLength <= STREAM_CHUNK_BYTES.toLong()) {
                payloadChannel.position(dataStart)
                var raw = readExactOrLess(payloadChannel, dataLength.toInt())
                if (programmerCommand.contains("XML")) {
                    val outgoing = String(raw, StandardCharsets.US_ASCII).trim('\u0000')
                    raw = outgoing.toByteArray(StandardCharsets.US_ASCII)
                    AppLogger.log("Out: $outgoing")
                }
                smallPacket = raw
            }

            if (connected) {
                if (smallPacket != null) {
                    serial.lastOffsetBytes = dataStart
                    serial.sendData(smallPacket, label = "Firehose $programmerCommand")
                    onProgress?.invoke(dataEnd, payloadSize, programmerCommand)
                } else {
                    payloadChannel.position(dataStart)
                    var remaining = dataLength
                    var currentPos = dataStart
                    while (remaining > 0L) {
                        val toRead = remaining.coerceAtMost(STREAM_CHUNK_BYTES.toLong()).toInt()
                        val n = readFullyInto(payloadChannel, streamBuf, toRead)
                        if (n <= 0) break
                        val chunk = if (n == streamBuf.size) streamBuf else streamBuf.copyOf(n)
                        serial.lastOffsetBytes = currentPos
                        serial.sendData(chunk, label = "Firehose RAW @0x${currentPos.toString(16).uppercase()}")
                        currentPos += n
                        remaining -= n
                        onProgress?.invoke(currentPos, payloadSize, programmerCommand)
                    }
                }
            }

            payloadChannel.position(nextCommandPos)

            if (expectingReplyFromProgrammer) {
                if (!connected) {
                    val helloPacket = smallPacket ?: ByteArray(0)
                    connected = connectToProgrammer(helloPacket)
                    if (connected) {
                        AppLogger.log("Handshake completed with programmer in validated image programming (VIP) mode")
                        onProgress?.invoke(dataEnd, payloadSize, programmerCommand)
                    } else {
                        AppLogger.log("Handshake with programmer failed")
                        AppLogger.log("Phone programmer is now ignoring us, leaving...")
                        serial.close()
                        AppLogger.log("Phone has been emergency flashed unsuccessfully!")
                        return false
                    }
                } else {
                    var incoming: String
                    var reads = 0
                    do {
                        if (++reads > MAX_FIREHOSE_RESPONSE_READS) {
                            serial.close()
                            throw BadConnectionException(
                                message = "Firehose did not return 'response value' for $programmerCommand.",
                                lastCommandHex = serial.lastCommandHex,
                                lastResponseHex = serial.lastResponseHex,
                                lastOffsetBytes = headerOffset
                            )
                        }
                        serial.setTimeOut(500)
                        incoming = String(serial.getResponse(null, label = "Firehose RX"), StandardCharsets.US_ASCII)
                        serial.setTimeOut(200)
                        AppLogger.log("In: $incoming")
                    } while (!incoming.contains("response value"))

                    if (incoming.contains("rawmode=\"false\"")) {
                        programmerRawMode = false
                        AppLogger.log("Raw mode: OFF")
                    }
                    if (incoming.contains("rawmode=\"true\"")) {
                        programmerRawMode = true
                        AppLogger.log("Raw mode: ON")
                    }
                    if (!incoming.contains("ACK")) {
                        AppLogger.log("Phone programmer is now ignoring us, leaving...")
                        serial.close()
                        AppLogger.log("Phone has been emergency flashed unsuccessfully!")
                        return false
                    }
                }
            }
        }

        serial.close()
        AppLogger.log("Phone has been emergency flashed successfully!")
        return true
    }

    /**
     * Sends a standard Firehose XML command and reads XML log/response packets until
     * `<response value="ACK" .../>` or `<response value="NAK" .../>` is received.
     */
    fun sendXmlCommandAndWaitAck(xml: String, label: String): FirehoseXmlResponse {
        AppLogger.log("Firehose Out ($label): $xml")
        serial.sendData(xml.toByteArray(StandardCharsets.US_ASCII), label = label)
        return waitForFirehoseResponse(label)
    }

    private fun waitForFirehoseResponse(label: String): FirehoseXmlResponse {
        val collected = mutableListOf<String>()
        var reads = 0
        var rawMode: Boolean? = null
        while (reads < MAX_FIREHOSE_RESPONSE_READS) {
            reads++
            serial.setTimeOut(500)
            val incoming = String(serial.getResponse(null, label = "$label RX"), StandardCharsets.US_ASCII)
            serial.setTimeOut(200)
            AppLogger.log("Firehose In ($label): $incoming")
            collected.add(incoming)

            if (incoming.contains("rawmode=\"true\"")) rawMode = true
            if (incoming.contains("rawmode=\"false\"")) rawMode = false

            if (incoming.contains("response value")) {
                val ack = incoming.contains("value=\"ACK\"") || incoming.contains("ACK")
                return FirehoseXmlResponse(ack = ack, rawMode = rawMode, responses = collected)
            }
        }
        throw BadConnectionException(
            message = "Firehose did not return 'response value' for $label after $MAX_FIREHOSE_RESPONSE_READS reads.",
            lastCommandHex = serial.lastCommandHex,
            lastResponseHex = serial.lastResponseHex,
            lastOffsetBytes = serial.lastOffsetBytes
        )
    }

    /**
     * Standard Firehose `<configure>` XML command (negotiates eMMC/UFS storage and max payload size).
     */
    fun sendConfigure(
        memoryName: String = "eMMC",
        maxPayloadSizeToTargetInBytes: Int = 1048576,
        zlpAwareHost: Int = 1,
        skipStorageInit: Int = 0
    ): FirehoseXmlResponse {
        val xml = "<?xml version=\"1.0\" encoding=\"UTF-8\" ?>" +
            "<data><configure MemoryName=\"$memoryName\" Verbose=\"0\" AlwaysValidate=\"0\" " +
            "MaxDigestTableSizeInBytes=\"8192\" MaxPayloadSizeToTargetInBytes=\"$maxPayloadSizeToTargetInBytes\" " +
            "ZlpAwareHost=\"$zlpAwareHost\" SkipStorageInit=\"$skipStorageInit\" /></data>"
        return sendXmlCommandAndWaitAck(xml, label = "Firehose <configure>")
    }

    /**
     * Standard Firehose `<nop />` ping command to confirm the programmer XML shell is responsive.
     */
    fun sendNop(): FirehoseXmlResponse {
        val xml = "<?xml version=\"1.0\" encoding=\"UTF-8\" ?><data><nop /></data>"
        return sendXmlCommandAndWaitAck(xml, label = "Firehose <nop>")
    }

    /**
     * Standard Firehose `<program>` XML command + streaming sector-aligned raw payload transfer.
     */
    fun sendProgram(
        sectorSizeInBytes: Int = 512,
        numPartitionSectors: Long,
        startSector: String = "0",
        physicalPartitionNumber: Int = 0,
        dataStream: InputStream,
        dataLengthBytes: Long,
        onProgress: ((bytesSent: Long, totalBytes: Long) -> Unit)? = null
    ): FirehoseXmlResponse {
        val xml = "<?xml version=\"1.0\" encoding=\"UTF-8\" ?>" +
            "<data><program SECTOR_SIZE_IN_BYTES=\"$sectorSizeInBytes\" " +
            "num_partition_sectors=\"$numPartitionSectors\" " +
            "physical_partition_number=\"$physicalPartitionNumber\" " +
            "start_sector=\"$startSector\" /></data>"
        val initResp = sendXmlCommandAndWaitAck(xml, label = "Firehose <program>")
        if (!initResp.ack) {
            return initResp
        }

        val totalSectorBytes = numPartitionSectors * sectorSizeInBytes.toLong()
        val buf = ByteArray(STREAM_CHUNK_BYTES)
        var sent = 0L
        while (sent < totalSectorBytes) {
            val toSend = (totalSectorBytes - sent).coerceAtMost(buf.size.toLong()).toInt()
            var filled = 0
            while (filled < toSend) {
                val n = dataStream.read(buf, filled, toSend - filled)
                if (n < 0) {
                    // Pad trailing bytes of the final sector with 0x00 if source stream ended mid-sector
                    buf.fill(0, filled, toSend)
                    filled = toSend
                    break
                }
                filled += n
            }
            val slice = if (toSend == buf.size) buf else buf.copyOf(toSend)
            serial.lastOffsetBytes = sent
            serial.sendData(slice, label = "Firehose <program> RAW @0x${sent.toString(16).uppercase()}")
            sent += toSend
            onProgress?.invoke(sent.coerceAtMost(dataLengthBytes.coerceAtLeast(sent)), totalSectorBytes)
        }

        return waitForFirehoseResponse("Firehose <program> finalize")
    }

    /**
     * Standard Firehose `<power value="reset" />` reboot command.
     */
    fun sendPowerReset(): FirehoseXmlResponse {
        val xml = "<?xml version=\"1.0\" encoding=\"UTF-8\" ?><data><power value=\"reset\" /></data>"
        return sendXmlCommandAndWaitAck(xml, label = "Firehose <power reset>")
    }
}
