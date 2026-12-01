package com.example.mtp

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets

/**
 * Low-level bulk USB transport abstraction for MTP 1.1 container I/O.
 * Production uses [AndroidMtpBulkTransport] backed by [UsbDeviceConnection.bulkTransfer];
 * JVM unit tests can inject a deterministic mock pipe.
 */
interface MtpBulkTransport : AutoCloseable {
    val maxInPacketSize: Int
    val maxOutPacketSize: Int get() = 512
    fun bulkOut(buffer: ByteArray, length: Int, timeoutMs: Int): Int
    fun bulkIn(buffer: ByteArray, length: Int, timeoutMs: Int): Int
    override fun close()
}

/**
 * Android USB Host bulk transport for MTP 1.1 using [UsbDeviceConnection.bulkTransfer].
 */
class AndroidMtpBulkTransport(
    private val connection: UsbDeviceConnection,
    private val claimedInterface: UsbInterface,
    private val bulkOutEndpoint: UsbEndpoint,
    private val bulkInEndpoint: UsbEndpoint
) : MtpBulkTransport {

    override val maxInPacketSize: Int
        get() = bulkInEndpoint.maxPacketSize.coerceAtLeast(64)

    override val maxOutPacketSize: Int
        get() = bulkOutEndpoint.maxPacketSize.coerceAtLeast(64)

    override fun bulkOut(buffer: ByteArray, length: Int, timeoutMs: Int): Int {
        if (length == 0) {
            return connection.bulkTransfer(bulkOutEndpoint, buffer, 0, 0, timeoutMs)
        }
        var written = 0
        while (written < length) {
            val sliceLen = minOf(MAX_USBFS_BULK_BYTES, length - written)
            var attempts = 0
            var transferred = -1
            while (attempts <= MAX_SLICE_RETRIES) {
                transferred = connection.bulkTransfer(bulkOutEndpoint, buffer, written, sliceLen, timeoutMs)
                if (transferred > 0) break
                attempts++
            }
            if (transferred <= 0) {
                return if (written > 0) written else transferred
            }
            written += transferred
        }
        return written
    }

    override fun bulkIn(buffer: ByteArray, length: Int, timeoutMs: Int): Int {
        val cappedLen = minOf(MAX_USBFS_BULK_BYTES, length)
        return connection.bulkTransfer(bulkInEndpoint, buffer, 0, cappedLen, timeoutMs)
    }

    companion object {
        private const val MAX_USBFS_BULK_BYTES = 16_384
        private const val MAX_SLICE_RETRIES = 3
    }

    override fun close() {
        try {
            connection.releaseInterface(claimedInterface)
        } catch (_: Exception) {
        }
        try {
            connection.close()
        } catch (_: Exception) {
        }
    }
}

data class MtpInterfaceSelection(
    val usbInterface: UsbInterface,
    val bulkOut: UsbEndpoint,
    val bulkIn: UsbEndpoint,
    val matchReason: String
)

data class ParsedMtpServiceInfo(
    val serviceId: Int,
    val serviceStorageId: Int,
    val servicePGuidBytes: ByteArray,
    val servicePGuidFormatted: String,
    val serviceVersion: Int,
    val serviceGuidBytes: ByteArray,
    val serviceGuidFormatted: String,
    val serviceName: String,
    val usedFallbackNameScan: Boolean
)

data class DeviceInfoSummary(
    val standardVersion: Int?,
    val mtpVersion: Int?,
    val mtpExtensions: String?,
    val manufacturer: String?,
    val model: String?,
    val deviceVersion: String?,
    val serialNumber: String?,
    val supportsServiceOps: Boolean,
    val extractedUtf16Strings: List<String>
)

data class MtpScanSummary(
    val succeeded: Boolean,
    val deviceLabel: String,
    val deviceModel: String?,
    val serviceCount: Int,
    val matchedUpdateServices: List<String>,
    val storageIds: List<Int>,
    val errorMessage: String? = null
)

/**
 * Safe, strictly read-only USB OTG MTP 1.1 Device Service scanner for normally booted
 * Windows Phone 8.1 / Windows 10 Mobile (Lumia) devices.
 *
 * Only sends read-only MTP 1.1 inspection opcodes:
 * - `0x1002` OpenSession
 * - `0x1001` GetDeviceInfo
 * - `0x9301` GetServiceIDs
 * - `0x9302` GetServiceInfo
 * - `0x9303` GetServiceCapabilities
 * - `0x1004` GetStorageIDs
 * - `0x1003` CloseSession
 *
 * Never sends any write, delete, send-object, or service-method modification commands.
 */
class MtpDuScanner(
    private val context: Context? = null,
    private val usbManager: UsbManager? = context?.applicationContext?.getSystemService(Context.USB_SERVICE) as? UsbManager,
    private val requestUsbPermission: (suspend (UsbDevice) -> Boolean)? = null,
    private val timeoutMs: Int = DEFAULT_TIMEOUT_MS
) {
    private var activeTransport: MtpBulkTransport? = null
    private var transactionId: Int = 1

    /**
     * Sends an MTP 1.1 Command container (Little-Endian, 12-byte header + 0..5 UInt32 params)
     * over Bulk-OUT, then reads from Bulk-IN in a loop, reassembling any multi-packet Data
     * container (`type == 0x0002`) based on its 4-byte total length header followed by the
     * Response container (`type == 0x0003`).
     *
     * @return `Pair(responseCode, dataPayloadBytes)`
     */
    fun sendMtpCommand(opCode: Int, params: IntArray = intArrayOf()): Pair<Int, ByteArray> {
        val transport = activeTransport
            ?: throw IllegalStateException("MTP USB transport is not open.")
        require(params.size <= 5) {
            "MTP 1.1 Command container supports at most 5 parameters (got ${params.size})."
        }

        val txId = transactionId++
        val cmdPacket = buildCommandContainer(opCode, txId, params)

        val written = transport.bulkOut(cmdPacket, cmdPacket.size, timeoutMs)
        if (written != cmdPacket.size) {
            throw IOException(
                "MTP Bulk-OUT failed for opCode ${hex16(opCode)} (txId=$txId): transferred $written of ${cmdPacket.size} bytes."
            )
        }

        // Read first container (either Data 0x0002 or Response 0x0003)
        val firstContainer = readMtpContainer(transport, initialCarryOver = null)

        return when (firstContainer.type) {
            CONTAINER_TYPE_RESPONSE -> {
                Pair(firstContainer.code, ByteArray(0))
            }

            CONTAINER_TYPE_DATA -> {
                val dataPayload = firstContainer.payload
                val responseContainer = readMtpContainer(
                    transport = transport,
                    initialCarryOver = firstContainer.leftoverBytes
                )
                if (responseContainer.type != CONTAINER_TYPE_RESPONSE) {
                    throw IOException(
                        "Expected MTP Response container (0x0003) after Data container for ${hex16(opCode)}, " +
                            "got type ${hex16(responseContainer.type)} code ${hex16(responseContainer.code)}."
                    )
                }
                Pair(responseContainer.code, dataPayload)
            }

            else -> {
                throw IOException(
                    "Unexpected MTP container type ${hex16(firstContainer.type)} (code=${hex16(firstContainer.code)}) " +
                        "in reply to opCode ${hex16(opCode)}."
                )
            }
        }
    }

    /**
     * Full end-to-end Android USB OTG scan: locates the connected Lumia device, requests USB
     * permission if needed, finds and claims the MTP interface, runs Steps A–E read-only,
     * and always closes the MTP session and USB connection cleanly.
     */
    suspend fun scanLumiaMtpServices(
        preferredDeviceName: String? = null,
        onLog: (String) -> Unit
    ): MtpScanSummary {
        val manager = usbManager
            ?: return MtpScanSummary(
                succeeded = false,
                deviceLabel = "Unavailable",
                deviceModel = null,
                serviceCount = 0,
                matchedUpdateServices = emptyList(),
                storageIds = emptyList(),
                errorMessage = "Android UsbManager service is unavailable on this device."
            ).also { onLog("[ERROR] Android UsbManager service is unavailable.") }

        onLog("=== Lumia CAB Updater (Probe) — Read-Only MTP 1.1 Scan ===")
        onLog("Mode: Strictly READ-ONLY (no writes, no deletions, no modifications)")

        val device = findTargetUsbDevice(manager, preferredDeviceName)
        if (device == null) {
            onLog("[ERROR] No USB OTG device detected. Connect a normally booted Windows Phone (WP8.1/W10M) via OTG and retry.")
            return MtpScanSummary(
                succeeded = false,
                deviceLabel = "None",
                deviceModel = null,
                serviceCount = 0,
                matchedUpdateServices = emptyList(),
                storageIds = emptyList(),
                errorMessage = "No USB OTG device detected."
            )
        }

        val vidPidLabel = "VID=${hex16(device.vendorId)} PID=${hex16(device.productId)} (${device.deviceName})"
        val productLabel = listOfNotNull(
            runCatching { device.manufacturerName }.getOrNull()?.takeIf { it.isNotBlank() },
            runCatching { device.productName }.getOrNull()?.takeIf { it.isNotBlank() }
        ).joinToString(" ").ifBlank { "USB Device" }
        onLog("Target USB device: $productLabel — $vidPidLabel")

        if (MtpDuUpdater.isAndroidUsbDeviceInFlashModeNotMtp(device)) {
            val modeGuardMsg = "Connected phone ($vidPidLabel) is in UEFI Flash / SimpleIO Mode " +
                "(0xFF/0xFF/0xFF, no MTP 1.1 Class 6/1/1 interface). MTP Probe & CAB updates require Normal OS Mode — " +
                "aborting before sending 0x1002."
            onLog("[MODE GUARD] $modeGuardMsg")
            return MtpScanSummary(
                succeeded = false,
                deviceLabel = "$productLabel ($vidPidLabel)",
                deviceModel = null,
                serviceCount = 0,
                matchedUpdateServices = emptyList(),
                storageIds = emptyList(),
                errorMessage = modeGuardMsg
            )
        }

        if (MtpDuUpdater.isAndroidUsbDeviceInFlashModeNotMtp(device)) {
            val modeGuardMsg = "Connected phone ($vidPidLabel) is in UEFI Flash / SimpleIO Mode " +
                "(0xFF/0xFF/0xFF, no MTP 1.1 Class 6/1/1 interface). MTP Probe & CAB updates require Normal OS Mode — " +
                "aborting before sending 0x1002."
            onLog("[MODE GUARD] $modeGuardMsg")
            return MtpScanSummary(
                succeeded = false,
                deviceLabel = "$productLabel ($vidPidLabel)",
                deviceModel = null,
                serviceCount = 0,
                matchedUpdateServices = emptyList(),
                storageIds = emptyList(),
                errorMessage = modeGuardMsg
            )
        }

        // 1. Ensure USB permission
        if (!manager.hasPermission(device)) {
            onLog("USB permission not yet granted. Requesting permission...")
            val requester = requestUsbPermission
            val granted = if (requester != null) {
                requester(device)
            } else {
                false
            }
            if (!granted || !manager.hasPermission(device)) {
                onLog("[ERROR] USB permission was denied or not granted for $vidPidLabel.")
                return MtpScanSummary(
                    succeeded = false,
                    deviceLabel = "$productLabel ($vidPidLabel)",
                    deviceModel = null,
                    serviceCount = 0,
                    matchedUpdateServices = emptyList(),
                    storageIds = emptyList(),
                    errorMessage = "USB permission denied."
                )
            }
            onLog("USB permission granted.")
        } else {
            onLog("USB permission already granted.")
        }

        // Enumerate interfaces for diagnostic clarity
        onLog("Enumerating ${device.interfaceCount} USB interface(s):")
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            val eps = (0 until iface.endpointCount).joinToString(", ") { k ->
                val ep = iface.getEndpoint(k)
                val dir = if (ep.direction == UsbConstants.USB_DIR_IN) "IN" else "OUT"
                val type = when (ep.type) {
                    UsbConstants.USB_ENDPOINT_XFER_BULK -> "BULK"
                    UsbConstants.USB_ENDPOINT_XFER_INT -> "INT"
                    UsbConstants.USB_ENDPOINT_XFER_ISOC -> "ISOC"
                    else -> "CTRL"
                }
                "EP 0x${"%02X".format(ep.address)}($dir $type ${ep.maxPacketSize}B)"
            }
            val ifName = runCatching { iface.name }.getOrNull()?.takeIf { it.isNotBlank() }?.let { " \"$it\"" } ?: ""
            onLog(
                "  - IF #${iface.id} (alt=${iface.alternateSetting})$ifName: " +
                    "class=${iface.interfaceClass} (0x${"%02X".format(iface.interfaceClass)}), " +
                    "sub=0x${"%02X".format(iface.interfaceSubclass)}, proto=0x${"%02X".format(iface.interfaceProtocol)} [$eps]"
            )
        }

        val selection = findMtpInterface(device)
        if (selection == null) {
            onLog("[ERROR] No USB interface with both Bulk-IN and Bulk-OUT endpoints found.")
            return MtpScanSummary(
                succeeded = false,
                deviceLabel = "$productLabel ($vidPidLabel)",
                deviceModel = null,
                serviceCount = 0,
                matchedUpdateServices = emptyList(),
                storageIds = emptyList(),
                errorMessage = "No Bulk-IN + Bulk-OUT MTP interface found."
            )
        }

        onLog(
            "Selected MTP interface: IF #${selection.usbInterface.id} (alt=${selection.usbInterface.alternateSetting}, " +
                "class=${selection.usbInterface.interfaceClass}) — ${selection.matchReason}"
        )
        onLog(
            "Endpoints: Bulk-OUT=0x${"%02X".format(selection.bulkOut.address)} (${selection.bulkOut.maxPacketSize}B), " +
                "Bulk-IN=0x${"%02X".format(selection.bulkIn.address)} (${selection.bulkIn.maxPacketSize}B)"
        )

        val connection = manager.openDevice(device)
        if (connection == null) {
            onLog("[ERROR] UsbManager.openDevice() returned null.")
            return MtpScanSummary(
                succeeded = false,
                deviceLabel = "$productLabel ($vidPidLabel)",
                deviceModel = null,
                serviceCount = 0,
                matchedUpdateServices = emptyList(),
                storageIds = emptyList(),
                errorMessage = "Failed to open UsbDeviceConnection."
            )
        }

        if (!connection.claimInterface(selection.usbInterface, true)) {
            connection.close()
            onLog("[ERROR] Failed to claim USB interface #${selection.usbInterface.id}.")
            return MtpScanSummary(
                succeeded = false,
                deviceLabel = "$productLabel ($vidPidLabel)",
                deviceModel = null,
                serviceCount = 0,
                matchedUpdateServices = emptyList(),
                storageIds = emptyList(),
                errorMessage = "Could not claim MTP USB interface."
            )
        }

        if (selection.usbInterface.alternateSetting != 0) {
            try {
                connection.setInterface(selection.usbInterface)
            } catch (e: Exception) {
                onLog("[WARN] setInterface(alt=${selection.usbInterface.alternateSetting}) failed: ${e.message}")
            }
        }

        val transport = AndroidMtpBulkTransport(
            connection = connection,
            claimedInterface = selection.usbInterface,
            bulkOutEndpoint = selection.bulkOut,
            bulkInEndpoint = selection.bulkIn
        )

        return executeScanOnTransport(
            transport = transport,
            deviceLabel = "$productLabel ($vidPidLabel)",
            onLog = onLog
        )
    }

    /**
     * Executes Steps A–E on an opened [MtpBulkTransport] and guarantees closing the MTP session
     * and transport before returning. Internal visibility allows full JVM unit testing.
     */
    internal fun executeScanOnTransport(
        transport: MtpBulkTransport,
        deviceLabel: String = "MTP Device",
        onLog: (String) -> Unit
    ): MtpScanSummary {
        activeTransport = transport
        transactionId = 1

        var sessionOpened = false
        var deviceModel: String? = null
        var serviceCount = 0
        val matchedUpdateServices = mutableListOf<String>()
        val collectedStorageIds = mutableListOf<Int>()

        try {
            // ── Step A: OpenSession (0x1002, params = [1]) ─────────────────────────
            onLog("")
            onLog("--- Step A: OpenSession (0x1002, sessionId=1) ---")
            val (openCode, _) = sendMtpCommand(OP_OPEN_SESSION, intArrayOf(1))
            onLog("OpenSession response: ${formatResponseCode(openCode)}")
            if (openCode != RESP_OK && openCode != RESP_SESSION_ALREADY_OPEN) {
                val msg = "OpenSession rejected with ${formatResponseCode(openCode)}"
                onLog("[ERROR] $msg")
                return MtpScanSummary(
                    succeeded = false,
                    deviceLabel = deviceLabel,
                    deviceModel = null,
                    serviceCount = 0,
                    matchedUpdateServices = emptyList(),
                    storageIds = emptyList(),
                    errorMessage = msg
                )
            }
            sessionOpened = true

            // ── Step B: GetDeviceInfo (0x1001, no params) ──────────────────────────
            onLog("")
            onLog("--- Step B: GetDeviceInfo (0x1001) ---")
            val (devInfoCode, devInfoPayload) = sendMtpCommand(OP_GET_DEVICE_INFO, intArrayOf())
            onLog("GetDeviceInfo response: ${formatResponseCode(devInfoCode)} | payload=${devInfoPayload.size} bytes")
            if (devInfoPayload.isNotEmpty()) {
                val info = parseDeviceInfo(devInfoPayload)
                deviceModel = info.model
                if (info.standardVersion != null) {
                    onLog("  StandardVersion: ${info.standardVersion} | MTPVersion: ${info.mtpVersion ?: "n/a"}")
                }
                if (!info.mtpExtensions.isNullOrBlank()) onLog("  MTPExtensions: ${info.mtpExtensions}")
                if (!info.manufacturer.isNullOrBlank()) onLog("  Manufacturer: ${info.manufacturer}")
                if (!info.model.isNullOrBlank()) onLog("  Model: ${info.model}")
                if (!info.deviceVersion.isNullOrBlank()) onLog("  DeviceVersion: ${info.deviceVersion}")
                if (!info.serialNumber.isNullOrBlank()) onLog("  SerialNumber: ${info.serialNumber}")
                onLog("  DeviceInfo lists MTP 1.1 Service Ops (0x9301/0x9302/0x9303): ${info.supportsServiceOps}")
                if (info.extractedUtf16Strings.isNotEmpty()) {
                    onLog("  Readable UTF-16LE strings (${info.extractedUtf16Strings.size}):")
                    info.extractedUtf16Strings.forEach { s ->
                        onLog("    • \"$s\"")
                    }
                } else {
                    onLog("  No readable UTF-16LE strings found in GetDeviceInfo payload.")
                }
            }

            // ── Step C: GetServiceIDs (0x9301, no params) ──────────────────────────
            onLog("")
            onLog("--- Step C: GetServiceIDs (0x9301) ---")
            val (svcIdsCode, svcIdsPayload) = sendMtpCommand(OP_GET_SERVICE_IDS, intArrayOf())
            onLog("GetServiceIDs response: ${formatResponseCode(svcIdsCode)} | payload=${svcIdsPayload.size} bytes")

            val serviceIds = if (svcIdsCode == RESP_OK && svcIdsPayload.size >= 4) {
                parseUInt32Array(svcIdsPayload)
            } else {
                emptyList()
            }
            serviceCount = serviceIds.size
            if (serviceIds.isEmpty()) {
                onLog("No MTP Device Service IDs returned (count=0 or unsupported).")
                if (svcIdsPayload.isNotEmpty()) {
                    onLog("Raw GetServiceIDs payload:\n${formatHexDump(svcIdsPayload)}")
                }
            } else {
                onLog("Found ${serviceIds.size} Service ID(s):")
                serviceIds.forEachIndexed { idx, id ->
                    onLog("  [$idx] ${hex32(id)}")
                }
            }

            // ── Step D: GetServiceInfo (0x9302) for EACH ServiceID ─────────────────
            if (serviceIds.isNotEmpty()) {
                onLog("")
                onLog("--- Step D: Enumerating GetServiceInfo (0x9302) for ${serviceIds.size} service(s) ---")
            }

            for ((idx, serviceId) in serviceIds.withIndex()) {
                onLog("")
                onLog(">> Service [$idx/${serviceIds.size - 1}] ID=${hex32(serviceId)}")
                val (svcInfoCode, svcInfoPayload) = sendMtpCommand(OP_GET_SERVICE_INFO, intArrayOf(serviceId))
                onLog("GetServiceInfo(${hex32(serviceId)}) response: ${formatResponseCode(svcInfoCode)} | payload=${svcInfoPayload.size} bytes")

                if (svcInfoCode != RESP_OK || svcInfoPayload.isEmpty()) {
                    if (svcInfoPayload.isNotEmpty()) {
                        onLog("Raw GetServiceInfo payload:\n${formatHexDump(svcInfoPayload)}")
                    }
                    continue
                }

                val parsed = parseServiceInfo(serviceId, svcInfoPayload)
                onLog("  ServiceID        : ${hex32(parsed.serviceId)}")
                onLog("  ServiceStorageID : ${hex32(parsed.serviceStorageId)}")
                onLog("  ServiceVersion   : ${parsed.serviceVersion} (${hex32(parsed.serviceVersion)})")
                onLog("  ServicePGUID     : ${parsed.servicePGuidFormatted} [raw=${bytesToHex(parsed.servicePGuidBytes)}]")
                onLog("  ServiceGUID      : ${parsed.serviceGuidFormatted} [raw=${bytesToHex(parsed.serviceGuidBytes)}]")
                val nameNote = if (parsed.usedFallbackNameScan) " (via UTF-16LE fallback scan)" else ""
                onLog("  ServiceName      : \"${parsed.serviceName}\"$nameNote")

                val isDuOrUpdate = matchesDuOrUpdateService(parsed.serviceName)
                if (isDuOrUpdate) {
                    matchedUpdateServices.add("${hex32(serviceId)} (${parsed.serviceName})")
                    onLog("  *** MATCHED DU / UPDATE SERVICE: \"${parsed.serviceName}\" (${hex32(serviceId)}) ***")

                    // 1. Log FULL hex dump of GetServiceInfo payload
                    onLog("  --- FULL Hex Dump: GetServiceInfo(${hex32(serviceId)}) (${svcInfoPayload.size} bytes) ---")
                    onLog(formatHexDump(svcInfoPayload))

                    // 2. Send GetServiceCapabilities (0x9303, params = [serviceId]) & log FULL hex dump
                    onLog("  --- GetServiceCapabilities (0x9303, serviceId=${hex32(serviceId)}) ---")
                    try {
                        val (capCode, capPayload) = sendMtpCommand(OP_GET_SERVICE_CAPABILITIES, intArrayOf(serviceId))
                        onLog("  GetServiceCapabilities response: ${formatResponseCode(capCode)} | payload=${capPayload.size} bytes")
                        if (capPayload.isNotEmpty()) {
                            onLog("  --- FULL Hex Dump: GetServiceCapabilities(${hex32(serviceId)}) (${capPayload.size} bytes) ---")
                            onLog(formatHexDump(capPayload))
                        } else {
                            onLog("  (Empty GetServiceCapabilities payload)")
                        }
                    } catch (capEx: Exception) {
                        onLog("  [WARN] GetServiceCapabilities(${hex32(serviceId)}) failed: ${capEx.message}")
                    }

                    // 3. Also try GetStorageIDs (0x1004, no params) and log all Storage IDs in hex
                    onLog("  --- GetStorageIDs (0x1004) ---")
                    try {
                        val (storageCode, storagePayload) = sendMtpCommand(OP_GET_STORAGE_IDS, intArrayOf())
                        onLog("  GetStorageIDs response: ${formatResponseCode(storageCode)} | payload=${storagePayload.size} bytes")
                        if (storageCode == RESP_OK && storagePayload.size >= 4) {
                            val storageIds = parseUInt32Array(storagePayload)
                            if (collectedStorageIds.isEmpty()) {
                                collectedStorageIds.addAll(storageIds)
                            }
                            if (storageIds.isEmpty()) {
                                onLog("  No Storage IDs returned (count=0).")
                            } else {
                                onLog("  Storage IDs (${storageIds.size}):")
                                storageIds.forEachIndexed { sIdx, sId ->
                                    onLog("    [$sIdx] ${hex32(sId)}")
                                }
                            }
                        } else if (storagePayload.isNotEmpty()) {
                            onLog("  Raw GetStorageIDs payload:\n${formatHexDump(storagePayload)}")
                        }
                    } catch (stEx: Exception) {
                        onLog("  [WARN] GetStorageIDs failed: ${stEx.message}")
                    }
                }
            }

            onLog("")
            onLog("=== Scan Complete (Read-Only) ===")
            return MtpScanSummary(
                succeeded = true,
                deviceLabel = deviceLabel,
                deviceModel = deviceModel,
                serviceCount = serviceCount,
                matchedUpdateServices = matchedUpdateServices,
                storageIds = collectedStorageIds
            )
        } catch (ex: Exception) {
            val err = ex.message ?: ex.javaClass.simpleName
            onLog("[ERROR] MTP scan aborted: $err")
            return MtpScanSummary(
                succeeded = false,
                deviceLabel = deviceLabel,
                deviceModel = deviceModel,
                serviceCount = serviceCount,
                matchedUpdateServices = matchedUpdateServices,
                storageIds = collectedStorageIds,
                errorMessage = err
            )
        } finally {
            // ── Step E: CloseSession (0x1003, no params) ───────────────────────────
            if (sessionOpened) {
                try {
                    onLog("")
                    onLog("--- Step E: CloseSession (0x1003) ---")
                    val (closeCode, _) = sendMtpCommand(OP_CLOSE_SESSION, intArrayOf())
                    onLog("CloseSession response: ${formatResponseCode(closeCode)}")
                } catch (closeEx: Exception) {
                    onLog("[WARN] CloseSession failed: ${closeEx.message}")
                }
            }
            activeTransport = null
            try {
                transport.close()
                onLog("USB interface released and connection closed.")
            } catch (_: Exception) {
            }
        }
    }

    private data class RawMtpContainer(
        val totalLength: Long,
        val type: Int,
        val code: Int,
        val transactionId: Int,
        val payload: ByteArray,
        val leftoverBytes: ByteArray?
    )

    private fun readMtpContainer(
        transport: MtpBulkTransport,
        initialCarryOver: ByteArray?
    ): RawMtpContainer {
        val maxPkt = transport.maxInPacketSize.coerceAtLeast(64)
        // Multiple of maxPacketSize (16 KiB) for safe USB bulk reads
        val chunkBufSize = ((16384 + maxPkt - 1) / maxPkt) * maxPkt
        val readBuf = ByteArray(chunkBufSize)

        val headerAcc = ByteArrayOutputStream(64)
        if (initialCarryOver != null && initialCarryOver.isNotEmpty()) {
            headerAcc.write(initialCarryOver)
        }

        // Read until we have at least the 12-byte MTP container header, tolerating up to 2 ZLPs
        var emptyReads = 0
        while (headerAcc.size() < MTP_HEADER_SIZE) {
            val n = transport.bulkIn(readBuf, readBuf.size, timeoutMs)
            if (n < 0) {
                throw IOException("MTP Bulk-IN read failed (returned $n) while waiting for container header.")
            }
            if (n == 0) {
                emptyReads++
                if (emptyReads > 2) {
                    throw IOException("MTP Bulk-IN returned consecutive zero-length packets while reading container header.")
                }
                continue
            }
            emptyReads = 0
            headerAcc.write(readBuf, 0, n)
        }

        val initialBytes = headerAcc.toByteArray()
        val totalLenUnsigned = readUInt32LE(initialBytes, 0).toLong() and 0xFFFFFFFFL
        val containerType = readUInt16LE(initialBytes, 4)
        val containerCode = readUInt16LE(initialBytes, 6)
        val containerTxId = readUInt32LE(initialBytes, 8)

        val isIndefiniteLength = totalLenUnsigned == 0xFFFFFFFFL
        if (!isIndefiniteLength && totalLenUnsigned < MTP_HEADER_SIZE.toLong()) {
            throw IOException(
                "Invalid MTP container length $totalLenUnsigned (< 12 bytes). Header=${bytesToHex(initialBytes.copyOf(MTP_HEADER_SIZE))}"
            )
        }
        if (!isIndefiniteLength && totalLenUnsigned > MAX_CONTAINER_BYTES) {
            throw IOException("MTP container length $totalLenUnsigned exceeds safety cap ($MAX_CONTAINER_BYTES bytes).")
        }

        val payloadOut = ByteArrayOutputStream(
            if (isIndefiniteLength) 4096 else (totalLenUnsigned - MTP_HEADER_SIZE).toInt().coerceAtLeast(0)
        )

        var bytesAccounted = initialBytes.size.toLong()
        var leftover: ByteArray? = null

        if (!isIndefiniteLength && bytesAccounted > totalLenUnsigned) {
            val payloadTake = (totalLenUnsigned - MTP_HEADER_SIZE).toInt().coerceAtLeast(0)
            if (payloadTake > 0) {
                payloadOut.write(initialBytes, MTP_HEADER_SIZE, payloadTake)
            }
            leftover = initialBytes.copyOfRange(totalLenUnsigned.toInt(), initialBytes.size)
            bytesAccounted = totalLenUnsigned
        } else if (initialBytes.size > MTP_HEADER_SIZE) {
            payloadOut.write(initialBytes, MTP_HEADER_SIZE, initialBytes.size - MTP_HEADER_SIZE)
        }

        if (isIndefiniteLength) {
            // Read until short packet or ZLP terminates the indefinite-length data phase
            var lastChunkLen = initialBytes.size
            while (lastChunkLen > 0 && lastChunkLen % maxPkt == 0) {
                val n = transport.bulkIn(readBuf, readBuf.size, timeoutMs)
                if (n < 0) {
                    throw IOException("MTP Bulk-IN read failed (returned $n) during indefinite-length container.")
                }
                if (n == 0) break
                payloadOut.write(readBuf, 0, n)
                lastChunkLen = n
                if (payloadOut.size() > MAX_CONTAINER_BYTES) {
                    throw IOException("MTP indefinite-length container exceeded safety cap ($MAX_CONTAINER_BYTES bytes).")
                }
            }
        } else {
            var stalledReads = 0
            while (bytesAccounted < totalLenUnsigned) {
                val remaining = (totalLenUnsigned - bytesAccounted).toInt()
                // Always read at least a multiple of maxPkt to avoid USB babble, capped at chunkBufSize
                val requestLen = (((remaining + maxPkt - 1) / maxPkt) * maxPkt).coerceAtMost(readBuf.size)
                val n = transport.bulkIn(readBuf, requestLen, timeoutMs)
                if (n < 0) {
                    throw IOException(
                        "MTP Bulk-IN failed (returned $n) at $bytesAccounted / $totalLenUnsigned bytes for container type ${hex16(containerType)}."
                    )
                }
                if (n == 0) {
                    stalledReads++
                    if (stalledReads > 2) {
                        throw IOException(
                            "MTP Bulk-IN stalled with 0-byte reads at $bytesAccounted / $totalLenUnsigned bytes."
                        )
                    }
                    continue
                }
                stalledReads = 0
                if (n > remaining) {
                    payloadOut.write(readBuf, 0, remaining)
                    leftover = readBuf.copyOfRange(remaining, n)
                    bytesAccounted = totalLenUnsigned
                } else {
                    payloadOut.write(readBuf, 0, n)
                    bytesAccounted += n
                }
            }
        }

        return RawMtpContainer(
            totalLength = totalLenUnsigned,
            type = containerType,
            code = containerCode,
            transactionId = containerTxId,
            payload = payloadOut.toByteArray(),
            leftoverBytes = leftover
        )
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 5000
        const val MTP_HEADER_SIZE = 12
        private const val MAX_CONTAINER_BYTES = 16L * 1024L * 1024L // 16 MiB safety cap

        // MTP 1.1 Container Types
        const val CONTAINER_TYPE_COMMAND = 0x0001
        const val CONTAINER_TYPE_DATA = 0x0002
        const val CONTAINER_TYPE_RESPONSE = 0x0003
        const val CONTAINER_TYPE_EVENT = 0x0004

        // Strictly Read-Only MTP 1.1 Operation Codes
        const val OP_GET_DEVICE_INFO = 0x1001
        const val OP_OPEN_SESSION = 0x1002
        const val OP_CLOSE_SESSION = 0x1003
        const val OP_GET_STORAGE_IDS = 0x1004
        const val OP_GET_SERVICE_IDS = 0x9301
        const val OP_GET_SERVICE_INFO = 0x9302
        const val OP_GET_SERVICE_CAPABILITIES = 0x9303

        // Standard MTP 1.1 Response Codes
        const val RESP_OK = 0x2001
        const val RESP_SESSION_ALREADY_OPEN = 0x201E

        private const val VID_NOKIA = 0x0421
        private const val VID_MICROSOFT = 0x045E

        /**
         * Builds an MTP 1.1 Command container (Little-Endian, 12-byte header + 0..5 UInt32 params).
         */
        fun buildCommandContainer(opCode: Int, transactionId: Int, params: IntArray = intArrayOf()): ByteArray {
            require(params.size <= 5) { "MTP Command supports at most 5 parameters." }
            val totalLength = MTP_HEADER_SIZE + params.size * 4
            val out = ByteArray(totalLength)
            writeUInt32LE(out, 0, totalLength)
            writeUInt16LE(out, 4, CONTAINER_TYPE_COMMAND)
            writeUInt16LE(out, 6, opCode and 0xFFFF)
            writeUInt32LE(out, 8, transactionId)
            for (i in params.indices) {
                writeUInt32LE(out, MTP_HEADER_SIZE + i * 4, params[i])
            }
            return out
        }

        /**
         * Selects the connected Lumia device (preferring explicit deviceName, then Nokia/Microsoft VIDs,
         * then any connected USB device).
         */
        fun findTargetUsbDevice(usbManager: UsbManager, preferredDeviceName: String? = null): UsbDevice? {
            val devices = try {
                usbManager.deviceList?.values?.toList().orEmpty()
            } catch (_: Throwable) {
                emptyList()
            }
            if (devices.isEmpty()) return null

            if (!preferredDeviceName.isNullOrBlank()) {
                devices.firstOrNull { it.deviceName == preferredDeviceName }?.let { return it }
            }

            // Prefer normally booted Nokia / Microsoft Lumia devices first
            return devices.firstOrNull { it.vendorId == VID_NOKIA || it.vendorId == VID_MICROSOFT }
                ?: devices.firstOrNull()
        }

        /**
         * Locates the MTP USB interface on [device]:
         * 1. Prefer `interfaceClass == 6` (`UsbConstants.USB_CLASS_STILL_IMAGE`) with Bulk-IN + Bulk-OUT.
         * 2. Fallback to any interface whose descriptor name contains `"MTP"` with Bulk-IN + Bulk-OUT.
         * 3. Fallback to any interface with both Bulk-IN and Bulk-OUT endpoints.
         */
        fun findMtpInterface(device: UsbDevice): MtpInterfaceSelection? {
            val allBulkCandidates = mutableListOf<Triple<UsbInterface, UsbEndpoint, UsbEndpoint>>()
            for (i in 0 until device.interfaceCount) {
                val iface = device.getInterface(i)
                var bulkIn: UsbEndpoint? = null
                var bulkOut: UsbEndpoint? = null
                for (k in 0 until iface.endpointCount) {
                    val ep = iface.getEndpoint(k)
                    if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                        if (ep.direction == UsbConstants.USB_DIR_IN && bulkIn == null) {
                            bulkIn = ep
                        } else if (ep.direction == UsbConstants.USB_DIR_OUT && bulkOut == null) {
                            bulkOut = ep
                        }
                    }
                }
                if (bulkIn != null && bulkOut != null) {
                    allBulkCandidates.add(Triple(iface, bulkOut, bulkIn))
                }
            }

            if (allBulkCandidates.isEmpty()) return null

            // Priority 1: USB_CLASS_STILL_IMAGE (6)
            allBulkCandidates.firstOrNull { (iface, _, _) ->
                iface.interfaceClass == UsbConstants.USB_CLASS_STILL_IMAGE
            }?.let { (iface, outEp, inEp) ->
                return MtpInterfaceSelection(
                    usbInterface = iface,
                    bulkOut = outEp,
                    bulkIn = inEp,
                    matchReason = "Matched USB_CLASS_STILL_IMAGE (class 6)"
                )
            }

            // Priority 2: Interface name hints "MTP"
            allBulkCandidates.firstOrNull { (iface, _, _) ->
                runCatching { iface.name }.getOrNull()?.contains("MTP", ignoreCase = true) == true
            }?.let { (iface, outEp, inEp) ->
                return MtpInterfaceSelection(
                    usbInterface = iface,
                    bulkOut = outEp,
                    bulkIn = inEp,
                    matchReason = "Fallback matched interface name containing MTP"
                )
            }

            // Priority 3: Any interface with both Bulk-IN and Bulk-OUT
            val (iface, outEp, inEp) = allBulkCandidates.first()
            return MtpInterfaceSelection(
                usbInterface = iface,
                bulkOut = outEp,
                bulkIn = inEp,
                matchReason = "Fallback first Bulk-IN + Bulk-OUT interface (class ${iface.interfaceClass})"
            )
        }

        /**
         * Parses an MTP UInt32 array (`AUINT32`): 4-byte LE count followed by `count` 4-byte LE values.
         */
        fun parseUInt32Array(payload: ByteArray, offset: Int = 0): List<Int> {
            if (payload.size - offset < 4) return emptyList()
            val rawCount = readUInt32LE(payload, offset).toLong() and 0xFFFFFFFFL
            val maxPossible = ((payload.size - offset - 4) / 4).coerceAtLeast(0).toLong()
            val count = rawCount.coerceAtMost(maxPossible).toInt()
            val result = ArrayList<Int>(count)
            for (i in 0 until count) {
                result.add(readUInt32LE(payload, offset + 4 + i * 4))
            }
            return result
        }

        /**
         * Parses MTP 1.1 `ServiceInfo` dataset (Spec Section 5.4.1):
         * - 0x00 (4B): ServiceID
         * - 0x04 (4B): ServiceStorageID
         * - 0x08 (16B): ServicePGUID
         * - 0x18 (4B): ServiceVersion
         * - 0x1C (16B): ServiceGUID
         * - 0x2C (var): ServiceName (MTP String: 1-byte char count incl. NUL + UTF-16LE chars)
         */
        fun parseServiceInfo(requestedServiceId: Int, payload: ByteArray): ParsedMtpServiceInfo {
            val svcId = if (payload.size >= 4) readUInt32LE(payload, 0) else requestedServiceId
            val storageId = if (payload.size >= 8) readUInt32LE(payload, 4) else 0
            val pGuidBytes = if (payload.size >= 24) payload.copyOfRange(8, 24) else ByteArray(16)
            val svcVersion = if (payload.size >= 28) readUInt32LE(payload, 24) else 0
            val guidBytes = if (payload.size >= 44) payload.copyOfRange(28, 44) else ByteArray(16)

            var serviceName = ""
            var usedFallback = false
            if (payload.size > 44) {
                val parsedStr = readMtpString(payload, 44)
                if (parsedStr != null && parsedStr.first.isNotBlank()) {
                    serviceName = parsedStr.first
                } else {
                    val scanned = extractReadableUtf16LeStrings(payload, startOffset = 44)
                    if (scanned.isNotEmpty()) {
                        serviceName = scanned.first()
                        usedFallback = true
                    }
                }
            }

            return ParsedMtpServiceInfo(
                serviceId = svcId,
                serviceStorageId = storageId,
                servicePGuidBytes = pGuidBytes,
                servicePGuidFormatted = formatGuidLe(pGuidBytes, 0),
                serviceVersion = svcVersion,
                serviceGuidBytes = guidBytes,
                serviceGuidFormatted = formatGuidLe(guidBytes, 0),
                serviceName = serviceName,
                usedFallbackNameScan = usedFallback
            )
        }

        /**
         * Parses structured MTP `DeviceInfo` fields and also extracts all readable UTF-16LE strings.
         */
        fun parseDeviceInfo(payload: ByteArray): DeviceInfoSummary {
            val allStrings = extractReadableUtf16LeStrings(payload)
            var pos = 0
            var stdVersion: Int? = null
            var mtpVersion: Int? = null
            var mtpExtensions: String? = null
            var manufacturer: String? = null
            var model: String? = null
            var deviceVersion: String? = null
            var serialNumber: String? = null
            var supportsServiceOps = false

            try {
                if (payload.size >= 8) {
                    stdVersion = readUInt16LE(payload, pos); pos += 2
                    pos += 4 // MTPVendorExtensionID
                    mtpVersion = readUInt16LE(payload, pos); pos += 2
                    val ext = readMtpString(payload, pos)
                    if (ext != null) {
                        mtpExtensions = ext.first
                        pos = ext.second
                        if (pos + 2 <= payload.size) {
                            pos += 2 // FunctionalMode
                            // 1. OperationsSupported (AUInt16)
                            val ops = readUInt16ArrayAndAdvance(payload, pos)
                            if (ops != null) {
                                supportsServiceOps = ops.first.contains(OP_GET_SERVICE_IDS) ||
                                    ops.first.contains(OP_GET_SERVICE_INFO) ||
                                    ops.first.contains(OP_GET_SERVICE_CAPABILITIES)
                                pos = ops.second
                                // 2. EventsSupported, 3. DeviceProps, 4. CaptureFormats, 5. PlaybackFormats
                                var ok = true
                                repeat(4) {
                                    val arr = readUInt16ArrayAndAdvance(payload, pos)
                                    if (arr == null) {
                                        ok = false
                                    } else {
                                        pos = arr.second
                                    }
                                }
                                if (ok) {
                                    readMtpString(payload, pos)?.let { manufacturer = it.first; pos = it.second }
                                    readMtpString(payload, pos)?.let { model = it.first; pos = it.second }
                                    readMtpString(payload, pos)?.let { deviceVersion = it.first; pos = it.second }
                                    readMtpString(payload, pos)?.let { serialNumber = it.first }
                                }
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                // Keep partial fields + extractedUtf16Strings fallback
            }

            return DeviceInfoSummary(
                standardVersion = stdVersion,
                mtpVersion = mtpVersion,
                mtpExtensions = mtpExtensions,
                manufacturer = manufacturer,
                model = model,
                deviceVersion = deviceVersion,
                serialNumber = serialNumber,
                supportsServiceOps = supportsServiceOps,
                extractedUtf16Strings = allStrings
            )
        }

        /**
         * Reads a standard MTP string (`1-byte charCount` including null terminator + `charCount * 2` UTF-16LE bytes).
         * Returns `Pair(stringValue, nextOffset)` or `null` if out of bounds.
         */
        fun readMtpString(data: ByteArray, offset: Int): Pair<String, Int>? {
            if (offset < 0 || offset >= data.size) return null
            val numChars = data[offset].toInt() and 0xFF
            if (numChars == 0) return Pair("", offset + 1)
            val byteLen = numChars * 2
            val start = offset + 1
            if (start + byteLen > data.size) return null
            val str = String(data, start, byteLen, StandardCharsets.UTF_16LE).trimEnd('\u0000')
            return Pair(str, start + byteLen)
        }

        /**
         * Scans a raw binary payload for readable UTF-16LE strings (printable ASCII sequences >= 3 chars).
         * Checks both even and odd alignments so strings after 1-byte MTP string length prefixes are captured cleanly.
         */
        fun extractReadableUtf16LeStrings(data: ByteArray, startOffset: Int = 0, minChars: Int = 3): List<String> {
            val found = LinkedHashSet<String>()
            for (parity in 0..1) {
                val sb = StringBuilder()
                var i = startOffset + parity
                while (i + 1 < data.size) {
                    val lo = data[i].toInt() and 0xFF
                    val hi = data[i + 1].toInt() and 0xFF
                    if (hi == 0 && lo in 0x20..0x7E) {
                        sb.append(lo.toChar())
                    } else {
                        if (sb.length >= minChars) {
                            val candidate = sb.toString().trim()
                            if (candidate.length >= minChars) {
                                found.add(candidate)
                            }
                        }
                        sb.setLength(0)
                    }
                    i += 2
                }
                if (sb.length >= minChars) {
                    val candidate = sb.toString().trim()
                    if (candidate.length >= minChars) {
                        found.add(candidate)
                    }
                }
            }
            return found.toList()
        }

        fun matchesDuOrUpdateService(serviceName: String): Boolean {
            return serviceName.contains("Du", ignoreCase = true) ||
                serviceName.contains("MtpDu", ignoreCase = true) ||
                serviceName.contains("Update", ignoreCase = true)
        }

        fun formatGuidLe(bytes: ByteArray, offset: Int): String {
            if (bytes.size - offset < 16) return "{INVALID-GUID}"
            val d1 = readUInt32LE(bytes, offset)
            val d2 = readUInt16LE(bytes, offset + 4)
            val d3 = readUInt16LE(bytes, offset + 6)
            val b8 = bytes[offset + 8].toInt() and 0xFF
            val b9 = bytes[offset + 9].toInt() and 0xFF
            val b10 = bytes[offset + 10].toInt() and 0xFF
            val b11 = bytes[offset + 11].toInt() and 0xFF
            val b12 = bytes[offset + 12].toInt() and 0xFF
            val b13 = bytes[offset + 13].toInt() and 0xFF
            val b14 = bytes[offset + 14].toInt() and 0xFF
            val b15 = bytes[offset + 15].toInt() and 0xFF
            return String.format(
                "{%08X-%04X-%04X-%02X%02X-%02X%02X%02X%02X%02X%02X}",
                d1, d2, d3, b8, b9, b10, b11, b12, b13, b14, b15
            )
        }

        /**
         * Formats a complete, non-truncated 16-byte-per-row hex + ASCII dump.
         */
        fun formatHexDump(data: ByteArray): String {
            if (data.isEmpty()) return "(0 bytes)"
            val sb = StringBuilder(data.size * 5)
            var offset = 0
            while (offset < data.size) {
                val lineLen = (data.size - offset).coerceAtMost(16)
                sb.append(String.format("%04X: ", offset))
                for (i in 0 until 16) {
                    if (i < lineLen) {
                        sb.append(String.format("%02X ", data[offset + i].toInt() and 0xFF))
                    } else {
                        sb.append("   ")
                    }
                    if (i == 7) sb.append(' ')
                }
                sb.append("| ")
                for (i in 0 until lineLen) {
                    val b = data[offset + i].toInt() and 0xFF
                    sb.append(if (b in 0x20..0x7E) b.toChar() else '.')
                }
                offset += lineLen
                if (offset < data.size) sb.append('\n')
            }
            return sb.toString()
        }

        fun formatResponseCode(code: Int): String {
            val masked = code and 0xFFFF
            val label = when (masked) {
                0x2001 -> "OK"
                0x2002 -> "GeneralError"
                0x2003 -> "SessionNotOpen"
                0x2004 -> "InvalidTransactionID"
                0x2005 -> "OperationNotSupported"
                0x2006 -> "ParameterNotSupported"
                0x2007 -> "IncompleteTransfer"
                0x2008 -> "InvalidStorageID"
                0x2009 -> "InvalidObjectHandle"
                0x2019 -> "DeviceBusy"
                0x201C -> "InvalidParameter"
                0x201E -> "SessionAlreadyOpen"
                0xA301 -> "InvalidServiceID"
                0xA302 -> "InvalidServicePropCode"
                else -> "Code"
            }
            return "${hex16(masked)} ($label)"
        }

        fun hex16(value: Int): String = String.format("0x%04X", value and 0xFFFF)
        fun hex32(value: Int): String = String.format("0x%08X", value)

        private fun bytesToHex(bytes: ByteArray): String =
            bytes.joinToString("") { String.format("%02X", it.toInt() and 0xFF) }

        private fun readUInt16ArrayAndAdvance(data: ByteArray, offset: Int): Pair<List<Int>, Int>? {
            if (offset + 4 > data.size) return null
            val count = readUInt32LE(data, offset).toLong() and 0xFFFFFFFFL
            val byteLen = count * 2L
            if (offset + 4L + byteLen > data.size.toLong()) return null
            val out = ArrayList<Int>(count.toInt())
            var pos = offset + 4
            for (i in 0 until count.toInt()) {
                out.add(readUInt16LE(data, pos))
                pos += 2
            }
            return Pair(out, pos)
        }

        internal fun readUInt16LE(buf: ByteArray, offset: Int): Int {
            return (buf[offset].toInt() and 0xFF) or
                ((buf[offset + 1].toInt() and 0xFF) shl 8)
        }

        internal fun readUInt32LE(buf: ByteArray, offset: Int): Int {
            return (buf[offset].toInt() and 0xFF) or
                ((buf[offset + 1].toInt() and 0xFF) shl 8) or
                ((buf[offset + 2].toInt() and 0xFF) shl 16) or
                ((buf[offset + 3].toInt() and 0xFF) shl 24)
        }

        internal fun writeUInt16LE(buf: ByteArray, offset: Int, value: Int) {
            buf[offset] = (value and 0xFF).toByte()
            buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        }

        internal fun writeUInt32LE(buf: ByteArray, offset: Int, value: Int) {
            buf[offset] = (value and 0xFF).toByte()
            buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
            buf[offset + 2] = ((value ushr 16) and 0xFF).toByte()
            buf[offset + 3] = ((value ushr 24) and 0xFF).toByte()
        }
    }
}
