// Copyright (c) 2018, Rene Lergner - @Heathcliff74xda
// Microsoft UEFI SimpleIO protocol port for Android USB Host API
// Based on WPinternals SimpleIOModel.cs and SioOpcode.cs
// Licensed under the MIT license.

package com.example.protocol

import com.example.usb.AndroidUsbConnection
import com.example.util.AppLogger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

/**
 * Port of `WPinternals.SioOpcode` (`SioOpcode.cs`) for Microsoft UEFI SimpleIO
 * (`VID=0x045E PID=0x062A`, `SimpleIOInterfaceGuid`).
 */
object SioOpcode {
    const val SIO_ID: Byte = 0x01
    const val SIO_FLASH: Byte = 0x02
    const val SIO_ACK: Byte = 0x03
    const val SIO_NACK: Byte = 0x04
    const val SIO_LOG: Byte = 0x05
    const val SIO_ERR: Byte = 0x06
    const val SIO_REBOOT: Byte = 0x0A
    const val SIO_MASS_STORAGE: Byte = 0x0B

    fun nameOf(opcode: Byte): String = when (opcode) {
        SIO_ID -> "SioId (0x01)"
        SIO_FLASH -> "SioFlash (0x02)"
        SIO_ACK -> "SioAck (0x03)"
        SIO_NACK -> "SioNack (0x04)"
        SIO_LOG -> "SioLog (0x05)"
        SIO_ERR -> "SioErr (0x06)"
        SIO_REBOOT -> "SioReboot (0x0A)"
        SIO_MASS_STORAGE -> "SioMassStorage (0x0B)"
        else -> "Unknown (0x${"%02X".format(opcode.toInt() and 0xFF)})"
    }
}

/**
 * Parsed identity response from SimpleIO `SioId (0x01)`.
 */
data class SimpleIoInfo(
    val curPosition: Long,
    val protocolGuidBytes: ByteArray,
    val protocolGuid: String,
    val fastFlash: Boolean,
    val clientVersion: Int,
    val deviceUniqueIdBytes: ByteArray,
    val deviceUniqueId: String,
    val deviceFriendlyName: String,
    val rawResponseHex: String = ""
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SimpleIoInfo) return false
        return curPosition == other.curPosition &&
            protocolGuidBytes.contentEquals(other.protocolGuidBytes) &&
            protocolGuid == other.protocolGuid &&
            fastFlash == other.fastFlash &&
            clientVersion == other.clientVersion &&
            deviceUniqueIdBytes.contentEquals(other.deviceUniqueIdBytes) &&
            deviceUniqueId == other.deviceUniqueId &&
            deviceFriendlyName == other.deviceFriendlyName
    }

    override fun hashCode(): Int {
        var result = curPosition.hashCode()
        result = 31 * result + protocolGuidBytes.contentHashCode()
        result = 31 * result + protocolGuid.hashCode()
        result = 31 * result + fastFlash.hashCode()
        result = 31 * result + clientVersion
        result = 31 * result + deviceUniqueIdBytes.contentHashCode()
        result = 31 * result + deviceUniqueId.hashCode()
        result = 31 * result + deviceFriendlyName.hashCode()
        return result
    }
}

/**
 * Execution summary returned by [SimpleIoModel.flashFfuStream].
 */
data class SimpleIoFlashStats(
    val bytesSent: Long,
    val packetsSent: Int,
    val retriesUsed: Int,
    val deviceLogs: List<String>
)

/**
 * Transport abstraction for [SimpleIoModel] so protocol framing, parsing, and retries can be
 * verified directly in unit tests as well as over [AndroidUsbConnection].
 */
interface SimpleIoTransport {
    fun write(data: ByteArray, length: Int = data.size, timeoutMs: Int = 15_000)
    fun read(buffer: ByteArray, offset: Int = 0, length: Int = buffer.size, timeoutMs: Int = 3_000): Int
}

/**
 * [SimpleIoTransport] backed by [AndroidUsbConnection], strictly routing all bulk OUT writes
 * through [AndroidUsbConnection.writeBulkChunked] (<= 16,384 bytes per USB bulkTransfer call).
 */
class AndroidSimpleIoTransport(
    private val connection: AndroidUsbConnection
) : SimpleIoTransport {
    override fun write(data: ByteArray, length: Int, timeoutMs: Int) {
        connection.writeBulkChunked(
            outEndpoint = connection.outputEndpoint,
            data = data,
            length = length,
            timeoutMs = timeoutMs,
            startOffset = 0
        )
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
        return connection.readPipe(
            buffer = buffer,
            offset = offset,
            length = length,
            timeoutMs = timeoutMs
        )
    }
}

/**
 * Port of `WPinternals.SimpleIOModel` (`SimpleIOModel.cs`) for Microsoft UEFI SimpleIO
 * (`VID=0x045E PID=0x062A`, `SimpleIOInterfaceGuid`).
 *
 * Wire protocol:
 * - `SioId (0x01)`: Sends `[0x01]` on OUT EP, reads `curPosition (Int64 LE)` + `protocolGuid (16B)` +
 *   `DeviceUniqueID (16B GUID)` + `DeviceFriendlyName (C# BinaryReader 7-bit length-prefixed UTF-8)`.
 * - `SioFlash (0x02)`: Sends `[0x02]`, then streams framed packets `[uint32 LE dataLength][raw FFU bytes]`
 *   (up to 16,384 bytes total per packet via `writeBulkChunked`), ending with `[00 00 00 00]` EOF marker,
 *   handling `SioAck (0x03)`, `SioNack (0x04)` retries, `SioLog (0x05)` logging, and `SioErr (0x06)` errors,
 *   followed by `SioReboot (0x0A)` after EOF `SioAck`.
 * - `SioReboot (0x0A)`: Sends `[0x0A]` to reboot cleanly.
 * - `SioMassStorage (0x0B)`: Sends `[0x0B]` to enter USB Mass Storage mode.
 */
class SimpleIoModel(
    private val transport: SimpleIoTransport
) {
    var lastCommandBytes: ByteArray? = null
        private set
    var lastResponseBytes: ByteArray? = null
        private set

    /**
     * Queries device identity via `SioId (0x01)`.
     */
    fun readId(timeoutMs: Int = 3_000): SimpleIoInfo {
        val cmd = byteArrayOf(SioOpcode.SIO_ID)
        lastCommandBytes = cmd
        val txHex = HexConverter.convertHexToString(cmd, " ")

        val rawResponse = try {
            transport.write(cmd, cmd.size, timeoutMs)
            readCompleteIdPayload(timeoutMs)
        } catch (e: Exception) {
            AppLogger.logHexExchange("SimpleIO SioId (0x01)", txHex, "<error: ${e.message}>", "ERR")
            throw e
        }

        lastResponseBytes = rawResponse
        val rxHex = HexConverter.convertHexToString(rawResponse, " ", maxBytes = 96)
        AppLogger.logHexExchange("SimpleIO SioId (0x01)", txHex, rxHex, "OK (${rawResponse.size}B)")

        val info = parseIdPayload(rawResponse)
        AppLogger.log(
            "SimpleIO SioId parsed: FriendlyName='${info.deviceFriendlyName}', " +
                "curPosition=${info.curPosition}, protocolGuid=${info.protocolGuid} " +
                "(fastFlash=${info.fastFlash}, clientVersion=${info.clientVersion}), " +
                "DeviceUniqueID=${info.deviceUniqueId}"
        )
        return info
    }

    /**
     * Sends `SioReboot (0x0A)` to reboot the Lumia cleanly.
     */
    fun reboot(timeoutMs: Int = 3_000) {
        val cmd = byteArrayOf(SioOpcode.SIO_REBOOT)
        lastCommandBytes = cmd
        val txHex = HexConverter.convertHexToString(cmd, " ")
        transport.write(cmd, cmd.size, timeoutMs)
        AppLogger.logHexExchange("SimpleIO SioReboot (0x0A)", txHex, "<reboot sent>", "SENT")
        AppLogger.log("SimpleIO: Sent SioReboot (0x0A)")
    }

    /**
     * Sends `SioMassStorage (0x0B)` to switch the Lumia into USB Mass Storage mode.
     */
    fun switchToMassStorage(timeoutMs: Int = 3_000) {
        val cmd = byteArrayOf(SioOpcode.SIO_MASS_STORAGE)
        lastCommandBytes = cmd
        val txHex = HexConverter.convertHexToString(cmd, " ")
        transport.write(cmd, cmd.size, timeoutMs)
        AppLogger.logHexExchange("SimpleIO SioMassStorage (0x0B)", txHex, "<mass storage sent>", "SENT")
        AppLogger.log("SimpleIO: Sent SioMassStorage (0x0B)")
    }

    /**
     * Streams a complete `.ffu` file over SimpleIO `SioFlash (0x02)`.
     *
     * Protocol flow:
     * 1. Send 1-byte `[0x02]` (`SioFlash`).
     * 2. Stream framed packets: `[4-byte LE uint32 dataLength][raw FFU bytes]` where `dataLength <= MAX_PACKET_PAYLOAD_BYTES`
     *    (so each framed packet is `<= 16,384` bytes and every USB `bulkTransfer` stays strictly `<= 16 KB`).
     * 3. After each packet, wait for `SioAck (0x03)` while:
     *    - logging any `SioLog (0x05)` device messages via [onLog],
     *    - retrying the exact packet up to [MAX_NACK_RETRIES] times on `SioNack (0x04)`,
     *    - decoding and throwing [WPinternalsException] immediately on `SioErr (0x06)`.
     * 4. At EOF, send 4-byte LE `0` (`00 00 00 00`) end-of-stream marker and wait for `SioAck (0x03)`.
     * 5. After EOF `SioAck`, send 1-byte `[0x0A]` (`SioReboot`) to reboot the Lumia cleanly.
     */
    fun flashFfuStream(
        totalSizeBytes: Long,
        readNextChunk: (dest: ByteArray, maxLen: Int) -> Int,
        isCancelled: () -> Boolean = { false },
        onLog: (String) -> Unit = { AppLogger.log(it) },
        onProgress: (bytesSent: Long, packetsSent: Int, retriesUsed: Int) -> Unit = { _, _, _ -> },
        packetTimeoutMs: Int = 15_000,
        ackTimeoutMs: Int = 30_000,
        rebootAfterSuccess: Boolean = true
    ): SimpleIoFlashStats {
        val deviceLogs = mutableListOf<String>()
        var bytesSent = 0L
        var packetsSent = 0
        var retriesUsed = 0

        // 1. Enter SioFlash (0x02) mode
        val startCmd = byteArrayOf(SioOpcode.SIO_FLASH)
        lastCommandBytes = startCmd
        transport.write(startCmd, startCmd.size, packetTimeoutMs)
        AppLogger.logHexExchange("SimpleIO SioFlash (0x02)", "02", "<entering flash stream>", "SENT")
        onLog("SimpleIO: Sent SioFlash (0x02); streaming $totalSizeBytes bytes in <= 16 KB framed packets...")

        val rawChunkBuf = ByteArray(MAX_PACKET_PAYLOAD_BYTES)
        val framedPacketBuf = ByteArray(4 + MAX_PACKET_PAYLOAD_BYTES)
        val rxScratch = ByteArray(4096)

        // 2. Stream FFU packets until EOF
        while (bytesSent < totalSizeBytes) {
            if (isCancelled()) {
                throw WPinternalsException(
                    "SimpleIO flash cancelled by user at offset 0x${"%X".format(bytesSent)} ($packetsSent packets sent). Phone was NOT rebooted.",
                    lastOffsetBytes = bytesSent
                )
            }

            val remaining = totalSizeBytes - bytesSent
            val toRead = min(MAX_PACKET_PAYLOAD_BYTES.toLong(), remaining).toInt()
            val readLen = readNextChunk(rawChunkBuf, toRead)
            if (readLen <= 0) {
                throw WPinternalsException(
                    "Unexpected EOF reading FFU stream at offset 0x${"%X".format(bytesSent)} (expected $totalSizeBytes bytes).",
                    lastOffsetBytes = bytesSent
                )
            }

            // Frame: 4-byte LE uint32 dataLength + raw FFU bytes
            writeUInt32LE(framedPacketBuf, 0, readLen)
            System.arraycopy(rawChunkBuf, 0, framedPacketBuf, 4, readLen)
            val totalFramedLen = 4 + readLen

            var attempt = 0
            var acknowledged = false
            while (!acknowledged) {
                lastCommandBytes = framedPacketBuf.copyOfRange(0, min(totalFramedLen, 32))
                transport.write(framedPacketBuf, totalFramedLen, packetTimeoutMs)

                when (val outcome = awaitAckOrOutcome(rxScratch, ackTimeoutMs, bytesSent, deviceLogs, onLog)) {
                    is SioPacketOutcome.Ack -> {
                        acknowledged = true
                    }
                    is SioPacketOutcome.Nack -> {
                        attempt++
                        retriesUsed++
                        val msg = "SimpleIO SioNack (0x04) at offset 0x${"%X".format(bytesSent)} " +
                            "(packet #$packetsSent, retry $attempt/$MAX_NACK_RETRIES)"
                        onLog(msg)
                        if (attempt > MAX_NACK_RETRIES) {
                            throw WPinternalsException(
                                "SimpleIO flash aborted: phone returned SioNack (0x04) $attempt times at offset 0x${"%X".format(bytesSent)}.",
                                lastCommandHex = HexConverter.convertHexToString(lastCommandBytes ?: ByteArray(0), " "),
                                lastResponseHex = "04",
                                lastOffsetBytes = bytesSent
                            )
                        }
                    }
                    is SioPacketOutcome.Error -> {
                        throw WPinternalsException(
                            "SimpleIO SioErr (0x06) at offset 0x${"%X".format(bytesSent)}: ${outcome.message}",
                            lastCommandHex = HexConverter.convertHexToString(lastCommandBytes ?: ByteArray(0), " "),
                            lastResponseHex = outcome.rawHex,
                            lastOffsetBytes = bytesSent
                        )
                    }
                }
            }

            bytesSent += readLen
            packetsSent++
            onProgress(bytesSent, packetsSent, retriesUsed)
        }

        if (isCancelled()) {
            throw WPinternalsException(
                "SimpleIO flash cancelled by user before EOF marker. Phone was NOT rebooted.",
                lastOffsetBytes = bytesSent
            )
        }

        // 3. Send 4-byte LE 0 end-of-stream marker and wait for SioAck (0x03)
        val eofMarker = byteArrayOf(0x00, 0x00, 0x00, 0x00)
        var eofAttempt = 0
        var eofAcked = false
        while (!eofAcked) {
            lastCommandBytes = eofMarker
            transport.write(eofMarker, eofMarker.size, packetTimeoutMs)
            AppLogger.logHexExchange("SimpleIO EOF (0x00000000)", "00 00 00 00", "<awaiting SioAck>", "SENT")
            onLog("SimpleIO: Sent 4-byte LE 0 EOF marker; waiting for final SioAck (0x03)...")

            when (val outcome = awaitAckOrOutcome(rxScratch, ackTimeoutMs, bytesSent, deviceLogs, onLog)) {
                is SioPacketOutcome.Ack -> {
                    eofAcked = true
                    AppLogger.logHexExchange("SimpleIO EOF Ack", "00 00 00 00", "03", "OK (SioAck)")
                    onLog("SimpleIO: Received final SioAck (0x03) for EOF.")
                }
                is SioPacketOutcome.Nack -> {
                    eofAttempt++
                    retriesUsed++
                    onLog("SimpleIO: SioNack (0x04) on EOF marker (retry $eofAttempt/$MAX_NACK_RETRIES)")
                    if (eofAttempt > MAX_NACK_RETRIES) {
                        throw WPinternalsException(
                            "SimpleIO flash failed: phone returned SioNack (0x04) on EOF marker.",
                            lastCommandHex = "00 00 00 00",
                            lastResponseHex = "04",
                            lastOffsetBytes = bytesSent
                        )
                    }
                }
                is SioPacketOutcome.Error -> {
                    throw WPinternalsException(
                        "SimpleIO SioErr (0x06) at EOF: ${outcome.message}",
                        lastCommandHex = "00 00 00 00",
                        lastResponseHex = outcome.rawHex,
                        lastOffsetBytes = bytesSent
                    )
                }
            }
        }

        // 4. After SioAck on EOF, send SioReboot (0x0A) to reboot the Lumia cleanly
        if (rebootAfterSuccess) {
            onLog("SimpleIO: Sending SioReboot (0x0A) to reboot Lumia cleanly...")
            reboot(timeoutMs = 5_000)
        }

        return SimpleIoFlashStats(
            bytesSent = bytesSent,
            packetsSent = packetsSent,
            retriesUsed = retriesUsed,
            deviceLogs = deviceLogs
        )
    }

    private sealed class SioPacketOutcome {
        data object Ack : SioPacketOutcome()
        data object Nack : SioPacketOutcome()
        data class Error(val message: String, val rawHex: String) : SioPacketOutcome()
    }

    /**
     * Reads responses from the SimpleIO IN endpoint until `SioAck (0x03)`, `SioNack (0x04)`,
     * or `SioErr (0x06)` is observed. Any interleaved `SioLog (0x05)` messages are decoded,
     * appended to [deviceLogs], and emitted via [onLog].
     */
    private fun awaitAckOrOutcome(
        rxScratch: ByteArray,
        timeoutMs: Int,
        currentOffset: Long,
        deviceLogs: MutableList<String>,
        onLog: (String) -> Unit
    ): SioPacketOutcome {
        var logPacketsSeen = 0
        while (logPacketsSeen < MAX_CONSECUTIVE_LOGS) {
            val bytesRead = transport.read(rxScratch, 0, rxScratch.size, timeoutMs)
            if (bytesRead <= 0) {
                throw WPinternalsException(
                    "SimpleIO timed out waiting for SioAck (0x03) at offset 0x${"%X".format(currentOffset)} (read=$bytesRead).",
                    lastCommandHex = HexConverter.convertHexToString(lastCommandBytes ?: ByteArray(0), " "),
                    lastResponseHex = "<timeout>",
                    lastOffsetBytes = currentOffset
                )
            }

            val packet = rxScratch.copyOf(bytesRead)
            lastResponseBytes = packet
            var cursor = 0
            while (cursor < packet.size) {
                when (val opcode = packet[cursor]) {
                    SioOpcode.SIO_ACK -> return SioPacketOutcome.Ack
                    SioOpcode.SIO_NACK -> return SioPacketOutcome.Nack
                    SioOpcode.SIO_LOG -> {
                        val (logMsg, nextCursor) = decodeStatusMessage(packet, cursor + 1)
                        val cleanMsg = logMsg.ifBlank { "(empty SioLog)" }
                        deviceLogs.add(cleanMsg)
                        onLog("SimpleIO SioLog (0x05): $cleanMsg")
                        cursor = nextCursor.coerceAtLeast(cursor + 1)
                        logPacketsSeen++
                    }
                    SioOpcode.SIO_ERR -> {
                        val (errMsg, _) = decodeErrorPayload(packet, cursor + 1)
                        val rawHex = HexConverter.convertHexToString(packet, " ", maxBytes = 64)
                        AppLogger.logHexExchange("SimpleIO SioErr (0x06)", "<stream>", rawHex, "ERR")
                        onLog("SimpleIO SioErr (0x06): $errMsg")
                        return SioPacketOutcome.Error(errMsg, rawHex)
                    }
                    else -> {
                        val rawHex = HexConverter.convertHexToString(packet, " ", maxBytes = 64)
                        throw WPinternalsException(
                            "Unexpected SimpleIO opcode 0x${"%02X".format(opcode.toInt() and 0xFF)} at offset 0x${"%X".format(currentOffset)} (RX: $rawHex).",
                            lastCommandHex = HexConverter.convertHexToString(lastCommandBytes ?: ByteArray(0), " "),
                            lastResponseHex = rawHex,
                            lastOffsetBytes = currentOffset
                        )
                    }
                }
            }
        }

        throw WPinternalsException(
            "SimpleIO exceeded maximum consecutive SioLog messages ($MAX_CONSECUTIVE_LOGS) without SioAck at offset 0x${"%X".format(currentOffset)}.",
            lastOffsetBytes = currentOffset
        )
    }

    /**
     * Reads the full `SioId (0x01)` payload, draining any leading `SioLog (0x05)` frames
     * and assembling split USB IN transfers if the FriendlyName spans a second packet.
     */
    private fun readCompleteIdPayload(timeoutMs: Int): ByteArray {
        val scratch = ByteArray(4096)
        var accumulated = ByteArray(0)
        var logDrains = 0

        while (true) {
            val readTimeout = if (accumulated.isEmpty()) timeoutMs else 400
            val n = transport.read(scratch, 0, scratch.size, readTimeout)
            if (n <= 0) {
                if (accumulated.size >= MIN_ID_PAYLOAD_BYTES) {
                    return accumulated
                }
                throw WPinternalsException(
                    "SimpleIO SioId (0x01) returned no response (read=$n) within ${timeoutMs}ms. " +
                        "Verify CDC SET_CONTROL_LINE_STATE (0x21, 0x22, val=1) succeeded and reconnect USB OTG."
                )
            }

            // If device emitted a standalone SioLog (0x05) or SioErr (0x06) before the ID struct
            if (accumulated.isEmpty() && n > 0 && scratch[0] == SioOpcode.SIO_LOG && n < MIN_ID_PAYLOAD_BYTES && logDrains < 8) {
                val (msg, _) = decodeStatusMessage(scratch.copyOf(n), 1)
                AppLogger.log("SimpleIO SioLog (0x05) before SioId: $msg")
                logDrains++
                continue
            }
            if (accumulated.isEmpty() && n > 0 && scratch[0] == SioOpcode.SIO_ERR && n < MIN_ID_PAYLOAD_BYTES) {
                val (errMsg, _) = decodeErrorPayload(scratch.copyOf(n), 1)
                throw WPinternalsException("SimpleIO SioId (0x01) failed with SioErr (0x06): $errMsg")
            }

            accumulated = accumulated + scratch.copyOf(n)

            // Check if we already have all 40 header bytes + complete 7-bit length-prefixed UTF-8 FriendlyName
            if (isCompleteIdPayload(accumulated)) {
                return accumulated
            }
        }
    }

    companion object {
        /**
         * Maximum raw FFU payload per SimpleIO framed packet so that
         * `4-byte LE uint32 length + payload <= 16,384 bytes` (fits in a single 16 KB USB bulkTransfer).
         */
        const val MAX_PACKET_PAYLOAD_BYTES = 16_380
        const val MAX_FRAMED_PACKET_BYTES = 16_384
        const val MAX_NACK_RETRIES = 3
        const val MIN_ID_PAYLOAD_BYTES = 41 // 8 (curPosition) + 16 (protocolGuid) + 16 (DeviceUniqueID) + >=1 (7-bit length)
        private const val MAX_CONSECUTIVE_LOGS = 256

        /**
         * Returns true if [bytes] holds the full 40-byte fixed SimpleIO ID prefix plus all bytes
         * declared by the C# 7-bit length-prefixed `DeviceFriendlyName` string.
         */
        internal fun isCompleteIdPayload(bytes: ByteArray): Boolean {
            if (bytes.size < MIN_ID_PAYLOAD_BYTES) return false
            val decoded = tryRead7BitEncodedInt(bytes, 40) ?: return false
            val (strLen, strStart) = decoded
            if (strLen < 0 || strLen > 4096) return true
            return bytes.size >= strStart + strLen
        }

        /**
         * Parses the binary payload returned by `SioId (0x01)`:
         * - Offset 0..7: `curPosition` (Int64 LE)
         * - Offset 8..23: `protocolGuid` (16 bytes; `fastFlash = guid[0] >= 1`, `clientVersion = guid[14] + 1`)
         * - Offset 24..39: `DeviceUniqueID` (16 bytes GUID)
         * - Offset 40..: `DeviceFriendlyName` (C# `BinaryReader` 7-bit length-prefixed UTF-8 string)
         */
        fun parseIdPayload(bytes: ByteArray): SimpleIoInfo {
            if (bytes.size < MIN_ID_PAYLOAD_BYTES) {
                throw WPinternalsException(
                    "SimpleIO SioId (0x01) response too short: expected >= $MIN_ID_PAYLOAD_BYTES bytes, got ${bytes.size} bytes " +
                        "(RX: ${HexConverter.convertHexToString(bytes, " ")})."
                )
            }

            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val curPosition = bb.getLong(0)

            val protocolGuidBytes = bytes.copyOfRange(8, 24)
            val fastFlash = (protocolGuidBytes[0].toInt() and 0xFF) >= 1
            val clientVersion = (protocolGuidBytes[14].toInt() and 0xFF) + 1
            val protocolGuid = formatMicrosoftGuid(protocolGuidBytes, 0)

            val deviceUniqueIdBytes = bytes.copyOfRange(24, 40)
            val deviceUniqueId = formatMicrosoftGuid(deviceUniqueIdBytes, 0)

            val (friendlyName, _) = readCSharpString(bytes, 40)

            return SimpleIoInfo(
                curPosition = curPosition,
                protocolGuidBytes = protocolGuidBytes,
                protocolGuid = protocolGuid,
                fastFlash = fastFlash,
                clientVersion = clientVersion,
                deviceUniqueIdBytes = deviceUniqueIdBytes,
                deviceUniqueId = deviceUniqueId,
                deviceFriendlyName = friendlyName,
                rawResponseHex = HexConverter.convertHexToString(bytes, " ", maxBytes = 96)
            )
        }

        /**
         * Reads a C# `BinaryReader.Read7BitEncodedInt()` unsigned LEB128 integer starting at [startOffset].
         * Returns `(value, nextOffset)`.
         */
        fun read7BitEncodedInt(buf: ByteArray, startOffset: Int): Pair<Int, Int> {
            return tryRead7BitEncodedInt(buf, startOffset)
                ?: throw WPinternalsException("Invalid or truncated C# 7-bit length prefix at offset $startOffset.")
        }

        private fun tryRead7BitEncodedInt(buf: ByteArray, startOffset: Int): Pair<Int, Int>? {
            var count = 0
            var shift = 0
            var offset = startOffset
            while (true) {
                if (shift >= 35 || offset >= buf.size) return null
                val b = buf[offset++].toInt() and 0xFF
                count = count or ((b and 0x7F) shl shift)
                shift += 7
                if ((b and 0x80) == 0) {
                    return count to offset
                }
            }
        }

        /**
         * Reads a C# `BinaryReader.ReadString()` (7-bit LEB128 byte length + UTF-8 bytes).
         * Returns `(decodedString, nextOffset)`.
         */
        fun readCSharpString(buf: ByteArray, startOffset: Int): Pair<String, Int> {
            val (byteLen, strStart) = read7BitEncodedInt(buf, startOffset)
            if (byteLen == 0) return "" to strStart
            val available = (buf.size - strStart).coerceAtLeast(0)
            val actualLen = min(byteLen, available)
            val text = String(buf, strStart, actualLen, Charsets.UTF_8).trimEnd('\u0000')
            return text to (strStart + actualLen)
        }

        /**
         * Decodes a `SioLog (0x05)` payload immediately following the opcode byte.
         * Supports standard C# `BinaryReader` 7-bit length-prefixed UTF-8 strings and gracefully
         * falls back to plain UTF-8/ASCII text if the payload is not length-prefixed.
         */
        internal fun decodeStatusMessage(buf: ByteArray, startOffset: Int): Pair<String, Int> {
            if (startOffset >= buf.size) return "" to buf.size
            val decodedLen = tryRead7BitEncodedInt(buf, startOffset)
            if (decodedLen != null) {
                val (len, strStart) = decodedLen
                if (len in 0..(buf.size - strStart)) {
                    val str = String(buf, strStart, len, Charsets.UTF_8).trimEnd('\u0000')
                    return str to (strStart + len)
                }
            }
            val fallback = String(buf, startOffset, buf.size - startOffset, Charsets.UTF_8).trimEnd('\u0000')
            return fallback to buf.size
        }

        /**
         * Decodes a `SioErr (0x06)` payload immediately following the opcode byte.
         * Supports:
         * 1. C# 7-bit length-prefixed UTF-8 error string (`[len][utf8]`),
         * 2. 4-byte LE error/HRESULT code + optional C# 7-bit string or UTF-8 message,
         * 3. Raw UTF-8/ASCII text or hex dump fallback.
         */
        internal fun decodeErrorPayload(buf: ByteArray, startOffset: Int): Pair<String, Int> {
            if (startOffset >= buf.size) return "Device reported SioErr (0x06) with no detail payload." to buf.size

            // Case 1: Clean C# 7-bit length-prefixed UTF-8 string whose bytes fit cleanly and look printable
            val directLen = tryRead7BitEncodedInt(buf, startOffset)
            if (directLen != null) {
                val (len, strStart) = directLen
                if (len in 1..(buf.size - strStart)) {
                    val candidate = String(buf, strStart, len, Charsets.UTF_8).trimEnd('\u0000')
                    if (isMostlyPrintable(candidate)) {
                        return candidate to (strStart + len)
                    }
                }
            }

            // Case 2: 4-byte LE uint32 error code, optionally followed by C# 7-bit string or UTF-8 text
            if (buf.size - startOffset >= 4) {
                val errCode = ByteBuffer.wrap(buf, startOffset, 4).order(ByteOrder.LITTLE_ENDIAN).int
                val codeHex = "0x${"%08X".format(errCode)}"
                if (buf.size - startOffset == 4) {
                    return "Error code $codeHex" to (startOffset + 4)
                }
                val (tailMsg, nextPos) = decodeStatusMessage(buf, startOffset + 4)
                if (tailMsg.isNotBlank() && isMostlyPrintable(tailMsg)) {
                    return "$codeHex: $tailMsg" to nextPos
                }
            }

            val rawText = String(buf, startOffset, buf.size - startOffset, Charsets.UTF_8).trimEnd('\u0000')
            return if (rawText.isNotBlank() && isMostlyPrintable(rawText)) {
                rawText to buf.size
            } else {
                "Error payload: ${HexConverter.convertHexToString(buf.copyOfRange(startOffset, buf.size), " ")}" to buf.size
            }
        }

        private fun isMostlyPrintable(text: String): Boolean {
            if (text.isEmpty()) return false
            val printableCount = text.count { it == '\n' || it == '\r' || it == '\t' || it.code in 0x20..0x7E }
            return printableCount * 100 / text.length >= 80
        }

        /**
         * Formats a 16-byte Microsoft mixed-endian GUID (`Data1` LE32, `Data2` LE16, `Data3` LE16,
         * `Data4` 8 bytes big-endian) as `{XXXXXXXX-XXXX-XXXX-XXXX-XXXXXXXXXXXX}`.
         */
        fun formatMicrosoftGuid(bytes: ByteArray, offset: Int = 0): String {
            require(bytes.size >= offset + 16) { "GUID requires 16 bytes" }
            val bb = ByteBuffer.wrap(bytes, offset, 16).order(ByteOrder.LITTLE_ENDIAN)
            val d1 = bb.int
            val d2 = bb.short.toInt() and 0xFFFF
            val d3 = bb.short.toInt() and 0xFFFF
            val d4a = ((bytes[offset + 8].toInt() and 0xFF) shl 8) or (bytes[offset + 9].toInt() and 0xFF)
            val d4b = StringBuilder(12)
            for (i in 10..15) {
                d4b.append("%02X".format(bytes[offset + i].toInt() and 0xFF))
            }
            return "{%08X-%04X-%04X-%04X-%s}".format(d1, d2, d3, d4a, d4b.toString())
        }

        /**
         * Writes a 32-bit little-endian unsigned integer into [dest] at [offset].
         */
        fun writeUInt32LE(dest: ByteArray, offset: Int, value: Int) {
            dest[offset] = (value and 0xFF).toByte()
            dest[offset + 1] = ((value ushr 8) and 0xFF).toByte()
            dest[offset + 2] = ((value ushr 16) and 0xFF).toByte()
            dest[offset + 3] = ((value ushr 24) and 0xFF).toByte()
        }
    }
}
