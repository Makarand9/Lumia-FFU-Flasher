package com.example.emergency

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.example.protocol.WPinternalsException
import com.example.usb.AndroidUsbTransport
import com.example.usb.UsbDeviceSummary
import com.example.util.AppLogger
import java.io.ByteArrayInputStream
import java.io.FileInputStream
import java.io.InputStream
import java.nio.channels.FileChannel

/**
 * Chipset generation / EDL recovery mode selector for Qualcomm Emergency Download (`0x05C6:0x9008`).
 */
enum class EdlChipMode(val label: String, val subtitle: String) {
    AUTO_DETECT(
        "Auto-Detect",
        "Inspects picked .hex/.ede/.mbn programmer to pick Legacy S4 DLOAD or Firehose"
    ),
    LEGACY_S4_MSM8960(
        "Legacy S4 (Lumia 1020 / MSM8960)",
        "DLOAD / Streaming Dload upload of .hex/.ede flasher + .mbn/.bin image -> reboot to UEFI Flash"
    ),
    FIREHOSE_MSM8974_X50(
        "Firehose (Lumia 930 / MSM8974 & x50)",
        "Sahara (0x03/0x12) upload of .ede/.mbn programmer -> Firehose XML (<configure>/<nop>/<program>/<power reset>)"
    )
}

/**
 * Universal Qualcomm Emergency Recovery (`VID 0x05C6`, `PID 0x9008`) manager.
 *
 * Unifies:
 * 1. Qualcomm Sahara handshake (`HELLO` 48B -> `HELLO_RESP` mode `0x00` Image Transfer ->
 *    both 32-bit `READ_DATA` `0x03` and 64-bit `64BIT_READ_DATA` `0x12` -> `DONE` `0x05` -> `DONE_RESP` `0x06`).
 * 2. Legacy S4 (e.g., Lumia 1020 `MSM8960`) DLOAD / Streaming Dload upload of `.hex`/`.ede` + `.mbn`/`.bin`.
 * 3. Firehose (e.g., Lumia 930 `MSM8974`, x50 series) Sahara programmer upload + Firehose XML
 *    (`<configure>`, `<nop>`, `<program>` or `.edp`, `<power value="reset"/>`).
 */
class QualcommEdlManager(
    private val context: Context,
    private val usbTransport: AndroidUsbTransport
) {
    /**
     * Executes Firehose XML recovery over an active [QualcommSerial]:
     * 1. Sahara `loadProgrammer` (supports both 32-bit `0x03` and 64-bit `0x12` `READ_DATA`).
     * 2. Firehose `<configure MemoryName="eMMC" .../>`.
     * 3. Firehose `<nop />` connectivity check.
     * 4. Optional payload transfer:
     *    - If [payloadChannel] starts with `"Emergency Payload"` (Lumia `.edp`), runs `sendEdPayload`.
     *    - Otherwise if [payloadStream] & [payloadSizeBytes] > 0, runs Firehose `<program>` at sector 0.
     * 5. Firehose `<power value="reset" />` to reboot the Lumia into UEFI Flash Mode.
     */
    fun executeFirehoseXmlSession(
        serial: QualcommSerial,
        programmerName: String,
        programmerChannel: FileChannel,
        programmerSizeBytes: Long,
        payloadName: String? = null,
        payloadStream: InputStream? = null,
        payloadSizeBytes: Long = 0L,
        sectorSizeInBytes: Int = 512,
        startSector: String = "0",
        onStatus: (stage: String, bytesSent: Long, totalBytes: Long) -> Unit
    ): Boolean {
        val totalBytes = (programmerSizeBytes + payloadSizeBytes).coerceAtLeast(1L)
        val sahara = QualcommSahara(serial)
        val firehose = QualcommFirehose(serial)

        onStatus("Sahara handshake & loading $programmerName...", 0L, totalBytes)
        val loaded = sahara.loadProgrammer(
            programmerName = programmerName,
            programmerChannel = programmerChannel,
            programmerSizeBytes = programmerSizeBytes
        ) { sent, _ ->
            onStatus("Sahara streaming $programmerName...", sent, totalBytes)
        }
        if (!loaded) {
            throw BadConnectionException(
                message = "Sahara LoadProgrammer failed for $programmerName.",
                lastCommandHex = serial.lastCommandHex,
                lastResponseHex = serial.lastResponseHex,
                lastOffsetBytes = serial.lastOffsetBytes
            )
        }

        // Brief pause while programmer initializes USB Firehose shell
        Thread.sleep(600L)

        onStatus("Firehose XML: <configure MemoryName=\"eMMC\" />", programmerSizeBytes, totalBytes)
        val cfgResp = firehose.sendConfigure(memoryName = "eMMC")
        if (!cfgResp.ack) {
            throw BadConnectionException(
                message = "Firehose <configure> returned NAK.",
                lastCommandHex = serial.lastCommandHex,
                lastResponseHex = serial.lastResponseHex
            )
        }

        onStatus("Firehose XML: <nop />", programmerSizeBytes, totalBytes)
        val nopResp = firehose.sendNop()
        if (!nopResp.ack) {
            throw BadConnectionException(
                message = "Firehose <nop /> returned NAK.",
                lastCommandHex = serial.lastCommandHex,
                lastResponseHex = serial.lastResponseHex
            )
        }

        if (payloadStream != null && payloadSizeBytes > 0L) {
            val sectors = (payloadSizeBytes + sectorSizeInBytes - 1L) / sectorSizeInBytes.toLong()
            onStatus("Firehose XML: <program> ${payloadName ?: "payload"} ($sectors sectors)...", programmerSizeBytes, totalBytes)
            val progResp = firehose.sendProgram(
                sectorSizeInBytes = sectorSizeInBytes,
                numPartitionSectors = sectors,
                startSector = startSector,
                physicalPartitionNumber = 0,
                dataStream = payloadStream,
                dataLengthBytes = payloadSizeBytes
            ) { sent, _ ->
                onStatus(
                    "Firehose <program> ${payloadName ?: "payload"}...",
                    (programmerSizeBytes + sent).coerceAtMost(totalBytes),
                    totalBytes
                )
            }
            if (!progResp.ack) {
                throw BadConnectionException(
                    message = "Firehose <program> failed for ${payloadName ?: "payload"}.",
                    lastCommandHex = serial.lastCommandHex,
                    lastResponseHex = serial.lastResponseHex,
                    lastOffsetBytes = serial.lastOffsetBytes
                )
            }
        }

        onStatus("Firehose XML: <power value=\"reset\" />", totalBytes, totalBytes)
        val resetResp = firehose.sendPowerReset()
        if (!resetResp.ack) {
            AppLogger.log("Firehose <power value=\"reset\"/> did not return ACK (phone may already be rebooting).")
        }
        return true
    }

    /**
     * Convenience wrapper opening SAF URIs for programmer and optional `.mbn`/`.bin` payload and
     * executing [executeFirehoseXmlSession] on a connected `0x05C6:0x9008` device.
     */
    fun runFirehoseXmlOnDevice(
        device: UsbDeviceSummary,
        programmerUri: Uri,
        programmerName: String,
        payloadUri: Uri?,
        payloadName: String?,
        payloadSizeBytes: Long,
        onStatus: (stage: String, bytesSent: Long, totalBytes: Long) -> Unit
    ): Boolean {
        val conn = usbTransport.openConnection(device.deviceName)
        return QualcommSerial(AndroidQualcommBulkPipe(conn), logPackets = true).use { serial ->
            val progPfd: ParcelFileDescriptor = context.contentResolver.openFileDescriptor(programmerUri, "r")
                ?: throw WPinternalsException("Programmer Open Error", "Unable to open $programmerName")
            progPfd.use { descriptor ->
                FileInputStream(descriptor.fileDescriptor).use { fis ->
                    val payloadStream = payloadUri?.let { context.contentResolver.openInputStream(it) }
                    try {
                        executeFirehoseXmlSession(
                            serial = serial,
                            programmerName = programmerName,
                            programmerChannel = fis.channel,
                            programmerSizeBytes = fis.channel.size(),
                            payloadName = payloadName,
                            payloadStream = payloadStream,
                            payloadSizeBytes = payloadSizeBytes,
                            onStatus = onStatus
                        )
                    } finally {
                        try {
                            payloadStream?.close()
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        }
    }

    companion object {
        const val QUALCOMM_VID = 0x05C6
        const val QUALCOMM_EDL_PID = 0x9008

        /**
         * Inspects a picked emergency programmer file header to recommend the right chipset mode:
         * - ELF magic (`0x7F 'E' 'L' 'F'`) or `.ede` / `firehose` filename -> [EdlChipMode.FIREHOSE_MSM8974_X50]
         * - Intel HEX (`:`) or UTF-16LE `"QHSUSB_ARMPRG"` -> [EdlChipMode.LEGACY_S4_MSM8960]
         */
        fun detectChipModeFromProgrammer(headerBytes: ByteArray, fileName: String): EdlChipMode {
            val lower = fileName.lowercase()
            if (headerBytes.size >= 4 &&
                headerBytes[0] == 0x7F.toByte() &&
                headerBytes[1] == 'E'.code.toByte() &&
                headerBytes[2] == 'L'.code.toByte() &&
                headerBytes[3] == 'F'.code.toByte()
            ) {
                return EdlChipMode.FIREHOSE_MSM8974_X50
            }
            if (lower.endsWith(".ede") || lower.contains("firehose")) {
                return EdlChipMode.FIREHOSE_MSM8974_X50
            }
            if (headerBytes.isNotEmpty() && headerBytes[0] == ':'.code.toByte()) {
                return EdlChipMode.LEGACY_S4_MSM8960
            }
            if (lower.endsWith(".hex") || lower.contains("armprg") || lower.contains("8960")) {
                return EdlChipMode.LEGACY_S4_MSM8960
            }
            return EdlChipMode.FIREHOSE_MSM8974_X50
        }

        /**
         * Maps an [EdlChipMode] choice to the corresponding [EmergencyProtocolPath].
         */
        fun toProtocolPath(mode: EdlChipMode, fallback: EmergencyProtocolPath): EmergencyProtocolPath {
            return when (mode) {
                EdlChipMode.LEGACY_S4_MSM8960 -> EmergencyProtocolPath.PATH_A_DOWNLOAD_FLASHER
                EdlChipMode.FIREHOSE_MSM8974_X50 -> EmergencyProtocolPath.PATH_B_SAHARA_FIREHOSE
                EdlChipMode.AUTO_DETECT -> fallback
            }
        }
    }
}
