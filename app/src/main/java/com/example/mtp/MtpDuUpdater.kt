package com.example.mtp

import android.content.Context
import android.database.Cursor
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream
import com.example.usb.UsbDeviceSummary

enum class CabPackageSourceType {
    DOCUMENT_URI,
    ZIP_ENTRY,
    LOCAL_FILE
}

/**
 * One `.cab` or `.spkg` update package selected via Folder, Multi-File, or `.zip` picker.
 */
data class CabPackageItem(
    val displayName: String,
    val sizeBytes: Long,
    val sourceType: CabPackageSourceType,
    val uriString: String,
    val zipEntryName: String? = null
)

data class CabPushProgress(
    val fileIndex: Int = 0,
    val totalFiles: Int = 0,
    val currentFileName: String = "",
    val fileBytesSent: Long = 0L,
    val fileTotalBytes: Long = 0L,
    val overallBytesSent: Long = 0L,
    val overallTotalBytes: Long = 0L,
    val speedMbps: Double = 0.0,
    val stageLabel: String = "Idle"
) {
    val overallPercent: Int
        get() = if (overallTotalBytes > 0L) {
            ((overallBytesSent.toDouble() / overallTotalBytes.toDouble()) * 100.0).toInt().coerceIn(0, 100)
        } else 0
}

data class CabUpdateResult(
    val succeeded: Boolean,
    val filesPushed: Int,
    val totalFiles: Int,
    val bytesTransferred: Long,
    val elapsedMs: Long,
    val updateStarted: Boolean,
    val disconnectedAfterStart: Boolean = false,
    val errorMessage: String? = null
)

/**
 * Result of reading the phone's installed package list via MTP vendor opcode `0x9410` (`getdulogs`).
 */
data class DuLogsResult(
    val succeeded: Boolean,
    val deviceLogCabFile: File? = null,
    val cabSizeBytes: Long = 0L,
    val extractedFilesInCab: List<String> = emptyList(),
    val installedPackagesRawText: String? = null,
    val installedPackageNames: List<String> = emptyList(),
    val errorMessage: String? = null
)

/**
 * Full Universal Lumia CAB Updater (Android iutool) over MTP 1.1 (`MtpDuDeviceService`).
 *
 * Implements standard little-endian MTP/PTP 12-byte container framing (transactionId starting at 0
 * for OpenSession and incrementing by 1 per operation) and the 3 verified Lumia Device Update
 * vendor opcodes:
 * - `0x9412` Clean Staging
 * - `0x9413` Transfer Single CAB File (with strict USB ZLP rule)
 * - `0x9411` Start Update
 */
class MtpDuUpdater(
    private val context: Context? = null,
    private val usbManager: UsbManager? = context?.applicationContext?.getSystemService(Context.USB_SERVICE) as? UsbManager,
    private val requestUsbPermission: (suspend (UsbDevice) -> Boolean)? = null
) {
    private var activeTransport: MtpBulkTransport? = null
    private var transactionId: Int = 0
    private val cancelled = AtomicBoolean(false)

    fun cancel() {
        cancelled.set(true)
    }

    /**
     * Standalone "2. Clean Staging (0x9412)" action:
     * OpenSession -> GetDeviceInfo -> verify MtpDuDeviceService -> Clean Staging (0x9412) -> CloseSession.
     */
    suspend fun runCleanStaging(
        preferredDeviceName: String? = null,
        onLog: (String) -> Unit
    ): CabUpdateResult {
        cancelled.set(false)
        val startMs = SystemClock.elapsedRealtime()
        onLog("=== Lumia CAB Updater — Clean Staging (0x9412) ===")

        val transport = openMtpTransport(preferredDeviceName, onLog)
            ?: return CabUpdateResult(
                succeeded = false,
                filesPushed = 0,
                totalFiles = 0,
                bytesTransferred = 0L,
                elapsedMs = SystemClock.elapsedRealtime() - startMs,
                updateStarted = false,
                errorMessage = "Could not open Lumia MTP USB interface."
            )

        return executeCleanStagingOnTransport(transport, onLog)
    }

    internal fun executeCleanStagingOnTransport(
        transport: MtpBulkTransport,
        onLog: (String) -> Unit
    ): CabUpdateResult {
        val startMs = System.currentTimeMillis()
        activeTransport = transport
        transactionId = 0
        var sessionOpened = false

        try {
            setupAndVerifyMtpDuSession(onLog)
            sessionOpened = true

            onLog("")
            onLog("--- Clean Staging (0x9412) ---")
            val (cleanResp, _) = sendSimpleCommand(OP_DU_CLEAN_STAGING, intArrayOf(), RESPONSE_TIMEOUT_MS)
            onLog("Clean Staging (0x9412) response: ${MtpDuScanner.formatResponseCode(cleanResp)}")
            if (cleanResp != MtpDuScanner.RESP_OK) {
                val msg = "Clean Staging (0x9412) failed with ${MtpDuScanner.formatResponseCode(cleanResp)}"
                onLog("[ERROR] $msg")
                return CabUpdateResult(
                    succeeded = false,
                    filesPushed = 0,
                    totalFiles = 0,
                    bytesTransferred = 0L,
                    elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L),
                    updateStarted = false,
                    errorMessage = msg
                )
            }

            onLog("Staging folder cleaned successfully on phone.")
            return CabUpdateResult(
                succeeded = true,
                filesPushed = 0,
                totalFiles = 0,
                bytesTransferred = 0L,
                elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L),
                updateStarted = false
            )
        } catch (ex: Exception) {
            val msg = ex.message ?: ex.javaClass.simpleName
            onLog("[ERROR] Clean Staging aborted: $msg")
            return CabUpdateResult(
                succeeded = false,
                filesPushed = 0,
                totalFiles = 0,
                bytesTransferred = 0L,
                elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L),
                updateStarted = false,
                errorMessage = msg
            )
        } finally {
            closeSessionSafely(sessionOpened, updateAlreadyStarted = false, onLog = onLog)
            activeTransport = null
            try {
                transport.close()
                onLog("USB interface released and connection closed.")
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Priority 1 (Recommended): Reads `DeviceLog.cab` from the connected phone via MTP opcode
     * `0x9410` (`getdulogs`, `param1 = 1`), saves it to `[cacheDir]/DeviceLog.cab` in 16 KB chunks,
     * decodes `InstalledPackages.txt` (uncompressed or MSZIP) via [CabReader], and returns the
     * phone's exact column-1 installed package names.
     */
    suspend fun fetchDuLogs0x9410(
        cacheDir: File,
        preferredDeviceName: String? = null,
        onLog: (String) -> Unit
    ): DuLogsResult {
        cancelled.set(false)
        onLog("=== Lumia CAB Updater — Read Phone Packages (getdulogs 0x9410) ===")

        val transport = openMtpTransport(preferredDeviceName, onLog)
            ?: return DuLogsResult(
                succeeded = false,
                errorMessage = "Could not open Lumia MTP 1.1 interface. Ensure the phone is in Normal OS Mode (NOT UEFI Flash Mode)."
            )

        return executeGetDuLogsOnTransport(transport, cacheDir, onLog)
    }

    internal fun executeGetDuLogsOnTransport(
        transport: MtpBulkTransport,
        cacheDir: File,
        onLog: (String) -> Unit
    ): DuLogsResult {
        activeTransport = transport
        transactionId = 0
        var sessionOpened = false

        try {
            setupAndVerifyMtpDuSession(onLog)
            sessionOpened = true

            onLog("")
            onLog("--- Requesting Device Update Logs (getdulogs 0x9410, param1=1) ---")
            val txId = transactionId++
            val cmd = MtpDuScanner.buildCommandContainer(
                opCode = OP_DU_GET_DU_LOGS,
                transactionId = txId,
                params = intArrayOf(1)
            )
            val written = transport.bulkOut(cmd, cmd.size, CHUNK_OUT_TIMEOUT_MS)
            if (written != cmd.size) {
                throw IOException("MTP Bulk-OUT failed for getdulogs (0x9410): wrote $written/${cmd.size}B.")
            }

            if (!cacheDir.exists()) {
                cacheDir.mkdirs()
            }
            val cabFile = File(cacheDir, "DeviceLog.cab")
            if (cabFile.exists()) {
                cabFile.delete()
            }

            // Stream Data-IN container (type=2) directly to DeviceLog.cab in <= 16 KB chunks
            val (dataBytesWritten, respPacket) = readDataContainerToFileAndResponse(
                transport = transport,
                destFile = cabFile,
                readTimeoutMs = RESPONSE_TIMEOUT_MS,
                onLog = onLog
            )

            onLog("getdulogs (0x9410) response: ${MtpDuScanner.formatResponseCode(respPacket.code)} ($dataBytesWritten bytes received)")
            if (respPacket.code != MtpDuScanner.RESP_OK) {
                val msg = "getdulogs (0x9410) failed with ${MtpDuScanner.formatResponseCode(respPacket.code)}"
                onLog("[ERROR] $msg")
                return DuLogsResult(
                    succeeded = false,
                    deviceLogCabFile = cabFile.takeIf { it.exists() },
                    cabSizeBytes = dataBytesWritten,
                    errorMessage = msg
                )
            }

            if (!CabPackDownloader.isValidCabFile(cabFile)) {
                val msg = "Received DeviceLog.cab ($dataBytesWritten bytes) does not start with valid MSCF header."
                onLog("[ERROR] $msg")
                return DuLogsResult(
                    succeeded = false,
                    deviceLogCabFile = cabFile,
                    cabSizeBytes = dataBytesWritten,
                    errorMessage = msg
                )
            }

            onLog("Saved valid MSCF archive to ${cabFile.name} (${dataBytesWritten / 1024L} KB). Inspecting contents...")
            val cabEntries = CabReader.listFiles(cabFile)
            onLog("DeviceLog.cab contains ${cabEntries.size} file(s): ${cabEntries.take(8).joinToString(", ")}${if (cabEntries.size > 8) ", ..." else ""}")

            val extractedPair = CabReader.extractInstalledPackagesFile(cabFile)

            if (extractedPair == null) {
                val csvTxtFiles = cabEntries.filter { entry ->
                    val base = CabReader.baseFileName(entry).lowercase()
                    base.endsWith(".csv") || base.endsWith(".txt")
                }
                val inspectedList = if (csvTxtFiles.isNotEmpty()) {
                    "Decoded .csv/.txt files (${csvTxtFiles.size}): " +
                        csvTxtFiles.take(10).joinToString(", ") +
                        if (csvTxtFiles.size > 10) ", ..." else ""
                } else {
                    "No .csv/.txt files found; entries: " +
                        cabEntries.take(10).joinToString(", ") +
                        if (cabEntries.size > 10) ", ..." else ""
                }
                val msg = "DeviceLog.cab decoded cleanly (${cabEntries.size} files), but InstalledPackages.csv / InstalledPackages.txt was not found. $inspectedList"
                onLog("[ERROR] $msg")
                return DuLogsResult(
                    succeeded = false,
                    deviceLogCabFile = cabFile,
                    cabSizeBytes = dataBytesWritten,
                    extractedFilesInCab = cabEntries,
                    errorMessage = msg
                )
            }

            val (matchedEntryName, rawInstalledBytes) = extractedPair
            val decodedText = CabReader.decodeTextSmart(rawInstalledBytes)
            val packageNames = CabReader.parseInstalledPackages(decodedText, matchedEntryName)
            onLog("Extracted $matchedEntryName (${rawInstalledBytes.size} bytes) -> parsed ${packageNames.size} unique installed package(s).")
            if (packageNames.isNotEmpty()) {
                onLog("Sample packages: ${packageNames.take(5).joinToString(", ")}")
            }

            return DuLogsResult(
                succeeded = packageNames.isNotEmpty(),
                deviceLogCabFile = cabFile,
                cabSizeBytes = dataBytesWritten,
                extractedFilesInCab = cabEntries,
                installedPackagesRawText = decodedText,
                installedPackageNames = packageNames,
                errorMessage = if (packageNames.isEmpty()) "$matchedEntryName was empty or contained no recognizable package names." else null
            )
        } catch (ex: Exception) {
            val msg = ex.message ?: ex.javaClass.simpleName
            onLog("[ERROR] getdulogs (0x9410) failed: $msg")
            return DuLogsResult(
                succeeded = false,
                errorMessage = msg
            )
        } finally {
            closeSessionSafely(sessionOpened, updateAlreadyStarted = false, onLog = onLog)
            activeTransport = null
            try {
                transport.close()
                onLog("USB interface released and connection closed.")
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Streams a potentially large MTP Data-IN container (e.g. `DeviceLog.cab` from `0x9410`)
     * directly to [destFile] in <= 16 KB Bulk-IN reads, then reads and returns the trailing
     * MTP Response container (`type = 3`).
     */
    private fun readDataContainerToFileAndResponse(
        transport: MtpBulkTransport,
        destFile: File,
        readTimeoutMs: Int,
        onLog: (String) -> Unit
    ): Pair<Long, ContainerPacket> {
        val maxPkt = transport.maxInPacketSize.coerceAtLeast(64)
        val bufSize = ((MAX_USBFS_BULK_BYTES / maxPkt).coerceAtLeast(1) * maxPkt).coerceAtMost(MAX_USBFS_BULK_BYTES)
        val buf = ByteArray(bufSize)
        val hdrAcc = ByteArrayOutputStream(64)

        var zlpCount = 0
        while (hdrAcc.size() < MTP_HEADER_SIZE) {
            val n = transport.bulkIn(buf, buf.size, readTimeoutMs)
            if (n < 0) throw IOException("MTP Bulk-IN read failed waiting for 0x9410 Data container (returned $n).")
            if (n == 0) {
                zlpCount++
                if (zlpCount > 2) throw IOException("MTP Bulk-IN returned consecutive empty packets waiting for 0x9410.")
                continue
            }
            zlpCount = 0
            hdrAcc.write(buf, 0, n)
        }

        val initial = hdrAcc.toByteArray()
        val totalLen = MtpDuScanner.readUInt32LE(initial, 0).toLong() and 0xFFFFFFFFL
        val type = MtpDuScanner.readUInt16LE(initial, 4)
        val code = MtpDuScanner.readUInt16LE(initial, 6)

        // Device returned an immediate Response container (e.g., error code without Data phase)
        if (type == MtpDuScanner.CONTAINER_TYPE_RESPONSE) {
            val respPayload = if (initial.size > MTP_HEADER_SIZE) {
                initial.copyOfRange(MTP_HEADER_SIZE, initial.size)
            } else ByteArray(0)
            return 0L to ContainerPacket(type, code, respPayload, null)
        }

        if (type != MtpDuScanner.CONTAINER_TYPE_DATA) {
            throw IOException("Expected MTP Data (0x0002) for 0x9410, got type ${MtpDuScanner.hex16(type)}.")
        }

        val indeterminateLength = totalLen == 0xFFFFFFFFL
        if (!indeterminateLength && totalLen < MTP_HEADER_SIZE.toLong()) {
            throw IOException("Invalid MTP Data container length $totalLen for 0x9410.")
        }

        var bytesWrittenToFile = 0L
        var leftover: ByteArray? = null

        FileOutputStream(destFile).use { fos ->
            if (!indeterminateLength) {
                val expectedPayloadBytes = totalLen - MTP_HEADER_SIZE.toLong()
                val initialPayloadAvail = (initial.size - MTP_HEADER_SIZE).coerceAtLeast(0)
                if (initialPayloadAvail > 0) {
                    val toWrite = minOf(initialPayloadAvail.toLong(), expectedPayloadBytes).toInt()
                    fos.write(initial, MTP_HEADER_SIZE, toWrite)
                    bytesWrittenToFile += toWrite
                    if (initialPayloadAvail > toWrite) {
                        leftover = initial.copyOfRange(MTP_HEADER_SIZE + toWrite, initial.size)
                    }
                }

                var stalled = 0
                while (bytesWrittenToFile < expectedPayloadBytes) {
                    val rem = expectedPayloadBytes - bytesWrittenToFile
                    val req = if (rem >= buf.size.toLong()) {
                        buf.size
                    } else {
                        (((rem.toInt() + maxPkt - 1) / maxPkt) * maxPkt).coerceAtMost(buf.size)
                    }
                    val n = transport.bulkIn(buf, req, readTimeoutMs)
                    if (n < 0) {
                        throw IOException("MTP Bulk-IN failed streaming DeviceLog.cab at $bytesWrittenToFile/$expectedPayloadBytes B (res=$n).")
                    }
                    if (n == 0) {
                        stalled++
                        if (stalled > 2) {
                            throw IOException("MTP Bulk-IN stalled streaming DeviceLog.cab at $bytesWrittenToFile/$expectedPayloadBytes B.")
                        }
                        continue
                    }
                    stalled = 0
                    if (n.toLong() > rem) {
                        fos.write(buf, 0, rem.toInt())
                        bytesWrittenToFile += rem
                        leftover = buf.copyOfRange(rem.toInt(), n)
                    } else {
                        fos.write(buf, 0, n)
                        bytesWrittenToFile += n
                    }
                }
            } else {
                // Indeterminate length (0xFFFFFFFF): read until a short packet (< maxPkt) or ZLP terminates Data phase
                onLog("0x9410 Data container uses indeterminate length (0xFFFFFFFF); streaming until short packet/ZLP...")
                if (initial.size > MTP_HEADER_SIZE) {
                    val firstChunkLen = initial.size - MTP_HEADER_SIZE
                    fos.write(initial, MTP_HEADER_SIZE, firstChunkLen)
                    bytesWrittenToFile += firstChunkLen
                }
                var finished = initial.size % maxPkt != 0
                while (!finished) {
                    val n = transport.bulkIn(buf, buf.size, readTimeoutMs)
                    if (n < 0) {
                        throw IOException("MTP Bulk-IN failed streaming indeterminate DeviceLog.cab (res=$n).")
                    }
                    if (n == 0) {
                        finished = true
                    } else {
                        fos.write(buf, 0, n)
                        bytesWrittenToFile += n
                        if (n < buf.size && (n % maxPkt != 0)) {
                            finished = true
                        }
                    }
                }
            }
            fos.flush()
        }

        val response = readContainer(transport, readTimeoutMs, leftover)
        if (response.type != MtpDuScanner.CONTAINER_TYPE_RESPONSE) {
            throw IOException(
                "Expected MTP Response (0x0003) after 0x9410 DeviceLog.cab Data, got type ${MtpDuScanner.hex16(response.type)}"
            )
        }
        return bytesWrittenToFile to response
    }

    /**
     * Full "3. Push CABs & Start Update" workflow:
     * OpenSession -> GetDeviceInfo -> Verify MtpDuDeviceService -> Clean Staging (0x9412)
     * -> Stream each .cab/.spkg via 0x9413 (with ZLP rule) -> Start Update (0x9411) -> CloseSession.
     */
    suspend fun pushCabsAndStartUpdate(
        packages: List<CabPackageItem>,
        preferredDeviceName: String? = null,
        onLog: (String) -> Unit,
        onProgress: (CabPushProgress) -> Unit
    ): CabUpdateResult {
        cancelled.set(false)
        val appContext = context?.applicationContext
            ?: return CabUpdateResult(
                succeeded = false,
                filesPushed = 0,
                totalFiles = packages.size,
                bytesTransferred = 0L,
                elapsedMs = 0L,
                updateStarted = false,
                errorMessage = "Android Context is unavailable."
            )

        if (packages.isEmpty()) {
            return CabUpdateResult(
                succeeded = false,
                filesPushed = 0,
                totalFiles = 0,
                bytesTransferred = 0L,
                elapsedMs = 0L,
                updateStarted = false,
                errorMessage = "No .cab or .spkg files selected."
            )
        }

        val startMs = SystemClock.elapsedRealtime()
        onLog("=== Lumia CAB Updater (Android iutool) — Push ${packages.size} Package(s) ===")

        val transport = openMtpTransport(preferredDeviceName, onLog)
            ?: return CabUpdateResult(
                succeeded = false,
                filesPushed = 0,
                totalFiles = packages.size,
                bytesTransferred = 0L,
                elapsedMs = SystemClock.elapsedRealtime() - startMs,
                updateStarted = false,
                errorMessage = "Could not open Lumia MTP USB interface."
            )

        return executePushOnTransport(
            transport = transport,
            packages = packages,
            openPackageStream = { item ->
                openPackageAsStreamAndSize(appContext, item, onLog)
            },
            onLog = onLog,
            onProgress = onProgress
        )
    }

    internal data class OpenedCabStream(
        val inputStream: InputStream,
        val exactSizeBytes: Long,
        val cleanup: () -> Unit
    ) : AutoCloseable {
        override fun close() {
            try {
                inputStream.close()
            } catch (_: Exception) {
            }
            try {
                cleanup()
            } catch (_: Exception) {
            }
        }
    }

    internal fun executePushOnTransport(
        transport: MtpBulkTransport,
        packages: List<CabPackageItem>,
        openPackageStream: (CabPackageItem) -> OpenedCabStream,
        onLog: (String) -> Unit,
        onProgress: (CabPushProgress) -> Unit
    ): CabUpdateResult {
        val startMs = System.currentTimeMillis()
        activeTransport = transport
        transactionId = 0
        var sessionOpened = false
        var filesPushed = 0
        var overallBytesSent = 0L
        var updateStarted = false
        var disconnectedAfterStart = false
        val totalPlannedBytes = packages.sumOf { it.sizeBytes.coerceAtLeast(0L) }

        try {
            onProgress(
                CabPushProgress(
                    fileIndex = 0,
                    totalFiles = packages.size,
                    overallTotalBytes = totalPlannedBytes,
                    stageLabel = "Opening MTP 1.1 session & verifying MtpDuDeviceService..."
                )
            )
            setupAndVerifyMtpDuSession(onLog)
            sessionOpened = true

            if (cancelled.get()) {
                throw IOException("Cancelled by user before Clean Staging.")
            }

            // a) Clean Staging (0x9412)
            onLog("")
            onLog("--- Step 1: Clean Staging (0x9412) ---")
            onProgress(
                CabPushProgress(
                    fileIndex = 0,
                    totalFiles = packages.size,
                    overallTotalBytes = totalPlannedBytes,
                    stageLabel = "Cleaning staging folder (0x9412)..."
                )
            )
            val (cleanCode, _) = sendSimpleCommand(OP_DU_CLEAN_STAGING, intArrayOf(), RESPONSE_TIMEOUT_MS)
            onLog("Clean Staging (0x9412) response: ${MtpDuScanner.formatResponseCode(cleanCode)}")
            if (cleanCode != MtpDuScanner.RESP_OK) {
                throw IOException("Clean Staging (0x9412) failed: ${MtpDuScanner.formatResponseCode(cleanCode)}")
            }

            // b) Transfer each CAB file (0x9413)
            onLog("")
            onLog("--- Step 2: Transferring ${packages.size} CAB file(s) via 0x9413 ---")
            val transferStartMs = System.currentTimeMillis()

            for ((idx, pkg) in packages.withIndex()) {
                if (cancelled.get()) {
                    throw IOException("Cancelled by user before file ${idx + 1}/${packages.size} (${pkg.displayName}).")
                }

                onLog("[${idx + 1}/${packages.size}] Preparing ${pkg.displayName}...")
                openPackageStream(pkg).use { opened ->
                    val fileSize = opened.exactSizeBytes
                    if (fileSize <= 0L) {
                        throw IOException("File ${pkg.displayName} is empty ($fileSize bytes).")
                    }
                    if (fileSize > 0xFFFFFFFFL - MTP_HEADER_SIZE) {
                        throw IOException("File ${pkg.displayName} exceeds 4 GiB MTP container limit ($fileSize bytes).")
                    }

                    val mbStr = "%.2f".format(fileSize / (1024.0 * 1024.0))
                    onLog("[${idx + 1}/${packages.size}] Pushing ${pkg.displayName} ($fileSize bytes / $mbStr MB)...")

                    val respCode = sendCabFile0x9413(
                        transport = transport,
                        fileName = pkg.displayName,
                        fileSizeBytes = fileSize,
                        inputStream = opened.inputStream,
                        onLog = onLog
                    ) { fileSent ->
                        val elapsedSec = ((System.currentTimeMillis() - transferStartMs).coerceAtLeast(1L)) / 1000.0
                        val liveOverall = overallBytesSent + fileSent
                        val speedMbps = (liveOverall / (1024.0 * 1024.0)) / elapsedSec
                        onProgress(
                            CabPushProgress(
                                fileIndex = idx + 1,
                                totalFiles = packages.size,
                                currentFileName = pkg.displayName,
                                fileBytesSent = fileSent,
                                fileTotalBytes = fileSize,
                                overallBytesSent = liveOverall,
                                overallTotalBytes = totalPlannedBytes.coerceAtLeast(liveOverall),
                                speedMbps = speedMbps,
                                stageLabel = "Pushing [${idx + 1}/${packages.size}] ${pkg.displayName}"
                            )
                        )
                    }

                    onLog("[${idx + 1}/${packages.size}] ${pkg.displayName} -> ${MtpDuScanner.formatResponseCode(respCode)}")
                    if (respCode != MtpDuScanner.RESP_OK) {
                        throw IOException(
                            "Phone rejected ${pkg.displayName} on 0x9413 with ${MtpDuScanner.formatResponseCode(respCode)}"
                        )
                    }

                    overallBytesSent += fileSize
                    filesPushed++
                }
            }

            if (cancelled.get()) {
                throw IOException("Cancelled by user before Start Update (0x9411). No update was triggered.")
            }

            // c) Start Update (0x9411)
            onLog("")
            onLog("--- Step 3: Start Update (0x9411) ---")
            onProgress(
                CabPushProgress(
                    fileIndex = packages.size,
                    totalFiles = packages.size,
                    currentFileName = "Triggering Update (0x9411)",
                    overallBytesSent = overallBytesSent,
                    overallTotalBytes = totalPlannedBytes.coerceAtLeast(overallBytesSent),
                    stageLabel = "Sending Start Update (0x9411)..."
                )
            )
            val (startCode, _) = sendSimpleCommand(OP_DU_START_UPDATE, intArrayOf(), RESPONSE_TIMEOUT_MS)
            onLog("Start Update (0x9411) response: ${MtpDuScanner.formatResponseCode(startCode)}")
            if (startCode != MtpDuScanner.RESP_OK) {
                throw IOException("Start Update (0x9411) failed: ${MtpDuScanner.formatResponseCode(startCode)}")
            }

            updateStarted = true
            onLog("Update started! Phone is verifying signatures and preparing installation. Keep screen unlocked and check Settings -> Phone update.")

            val elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
            val avgSpeed = (overallBytesSent / (1024.0 * 1024.0)) / (elapsedMs / 1000.0)
            onProgress(
                CabPushProgress(
                    fileIndex = packages.size,
                    totalFiles = packages.size,
                    currentFileName = "Update Triggered",
                    overallBytesSent = overallBytesSent,
                    overallTotalBytes = totalPlannedBytes.coerceAtLeast(overallBytesSent),
                    speedMbps = avgSpeed,
                    stageLabel = "Update started! Check Settings -> Phone update."
                )
            )

            val disconnectDuringClose = closeSessionSafely(
                sessionOpened = sessionOpened,
                updateAlreadyStarted = true,
                onLog = onLog
            )
            sessionOpened = false
            if (disconnectDuringClose) {
                disconnectedAfterStart = true
            }

            return CabUpdateResult(
                succeeded = true,
                filesPushed = filesPushed,
                totalFiles = packages.size,
                bytesTransferred = overallBytesSent,
                elapsedMs = elapsedMs,
                updateStarted = true,
                disconnectedAfterStart = disconnectedAfterStart
            )
        } catch (ex: Exception) {
            if (updateStarted) {
                disconnectedAfterStart = true
                onLog("USB disconnected — phone is likely rebooting to gears to install updates!")
                return CabUpdateResult(
                    succeeded = true,
                    filesPushed = filesPushed,
                    totalFiles = packages.size,
                    bytesTransferred = overallBytesSent,
                    elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L),
                    updateStarted = true,
                    disconnectedAfterStart = true
                )
            }
            val msg = ex.message ?: ex.javaClass.simpleName
            onLog("[ERROR] CAB Update stopped: $msg")
            return CabUpdateResult(
                succeeded = false,
                filesPushed = filesPushed,
                totalFiles = packages.size,
                bytesTransferred = overallBytesSent,
                elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L),
                updateStarted = false,
                errorMessage = msg
            )
        } finally {
            closeSessionSafely(
                sessionOpened = sessionOpened,
                updateAlreadyStarted = updateStarted,
                onLog = onLog
            )
            activeTransport = null
            try {
                transport.close()
                onLog("USB interface released and connection closed.")
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Session setup per specification:
     * 1. `OpenSession` (`0x1002`, param1 = `1`, txId = `0`). Accepts `0x2001` or `0x201E`.
     * 2. `GetDeviceInfo` (`0x1001`) -> logs Manufacturer, Model, DeviceVersion.
     * 3. `GetServiceIDs` (`0x9301`) + `GetServiceInfo` (`0x9302`) -> verifies `MtpDuDeviceService`
     *    (`ServiceGUID {7CCD96AE-D8B9-4A96-BB1F-2EC3B8247EC9}`).
     */
    private fun setupAndVerifyMtpDuSession(onLog: (String) -> Unit) {
        onLog("--- Session Setup: OpenSession (0x1002, sessionId=1, txId=$transactionId) ---")
        val (openCode, _) = sendSimpleCommand(MtpDuScanner.OP_OPEN_SESSION, intArrayOf(1), DEFAULT_TIMEOUT_MS)
        onLog("OpenSession response: ${MtpDuScanner.formatResponseCode(openCode)}")
        if (openCode != MtpDuScanner.RESP_OK && openCode != MtpDuScanner.RESP_SESSION_ALREADY_OPEN) {
            throw IOException("OpenSession rejected: ${MtpDuScanner.formatResponseCode(openCode)}")
        }

        onLog("--- GetDeviceInfo (0x1001) ---")
        val (infoCode, infoPayload) = sendSimpleCommand(MtpDuScanner.OP_GET_DEVICE_INFO, intArrayOf(), DEFAULT_TIMEOUT_MS)
        onLog("GetDeviceInfo response: ${MtpDuScanner.formatResponseCode(infoCode)} (${infoPayload.size} bytes)")
        if (infoPayload.isNotEmpty()) {
            val info = MtpDuScanner.parseDeviceInfo(infoPayload)
            onLog("  Manufacturer  : ${info.manufacturer ?: "N/A"}")
            onLog("  Model         : ${info.model ?: "N/A"}")
            onLog("  DeviceVersion : ${info.deviceVersion ?: "N/A"}")
        }

        onLog("--- Verifying MtpDuDeviceService ({7CCD96AE-D8B9-4A96-BB1F-2EC3B8247EC9}) ---")
        val (svcIdsCode, svcIdsPayload) = sendSimpleCommand(MtpDuScanner.OP_GET_SERVICE_IDS, intArrayOf(), DEFAULT_TIMEOUT_MS)
        onLog("GetServiceIDs (0x9301) response: ${MtpDuScanner.formatResponseCode(svcIdsCode)}")
        if (svcIdsCode != MtpDuScanner.RESP_OK) {
            throw IOException("GetServiceIDs failed: ${MtpDuScanner.formatResponseCode(svcIdsCode)}")
        }
        val serviceIds = MtpDuScanner.parseUInt32Array(svcIdsPayload)
        onLog("Enumerated ${serviceIds.size} MTP Device Service(s)...")

        var foundMtpDu = false
        for (svcId in serviceIds) {
            val (svcInfoCode, svcInfoPayload) = sendSimpleCommand(
                MtpDuScanner.OP_GET_SERVICE_INFO,
                intArrayOf(svcId),
                DEFAULT_TIMEOUT_MS
            )
            if (svcInfoCode != MtpDuScanner.RESP_OK || svcInfoPayload.isEmpty()) continue
            val parsed = MtpDuScanner.parseServiceInfo(svcId, svcInfoPayload)
            val guidMatches = parsed.serviceGuidFormatted.equals(MTP_DU_SERVICE_GUID, ignoreCase = true) ||
                parsed.servicePGuidFormatted.equals(MTP_DU_SERVICE_GUID, ignoreCase = true)
            if (guidMatches) {
                foundMtpDu = true
                onLog(
                    "Verified MtpDuDeviceService: ID=${MtpDuScanner.hex32(svcId)}, " +
                        "Name=\"${parsed.serviceName}\", ServiceGUID=${parsed.serviceGuidFormatted}"
                )
                break
            }
        }

        if (!foundMtpDu) {
            throw IOException(
                "MtpDuDeviceService ($MTP_DU_SERVICE_GUID) was NOT found on this device. " +
                    "Ensure the Lumia is booted normally into WP8.1/W10M with screen unlocked."
            )
        }
    }

    /**
     * Streams a single CAB file over MTP `0x9413`:
     * - Command Container: type=1, code=0x9413, txId, param1=fileSizeBytes.toInt()
     * - Data Container: type=2, code=0x9413, SAME txId, containerLength = 12 + fileSizeBytes
     * - Stream 12-byte header + raw bytes in 256 KB chunks (30s timeout per chunk)
     * - CRITICAL USB ZLP RULE: if (12 + fileSizeBytes) % maxOutPacketSize == 0, send 0-byte ZLP
     * - Read Response Container (type=3) with 60s timeout
     */
    internal fun sendCabFile0x9413(
        transport: MtpBulkTransport,
        fileName: String,
        fileSizeBytes: Long,
        inputStream: InputStream,
        onLog: (String) -> Unit,
        onFileProgress: (bytesSent: Long) -> Unit
    ): Int {
        val txId = transactionId++

        // 1. Send Command Container (0x9413, param1 = fileSizeBytes.toInt())
        val cmdPacket = MtpDuScanner.buildCommandContainer(
            opCode = OP_DU_TRANSFER_CAB,
            transactionId = txId,
            params = intArrayOf(fileSizeBytes.toInt())
        )
        val cmdWritten = transport.bulkOut(cmdPacket, cmdPacket.size, CHUNK_OUT_TIMEOUT_MS)
        if (cmdWritten != cmdPacket.size) {
            throw IOException("Bulk-OUT failed sending 0x9413 Command for $fileName ($cmdWritten/${cmdPacket.size}B).")
        }

        // 2. Stream Data Container (12-byte header + fileSizeBytes raw CAB payload) in 256 KB chunks
        val totalContainerLen = MTP_HEADER_SIZE.toLong() + fileSizeBytes
        val dataHeader = ByteArray(MTP_HEADER_SIZE)
        MtpDuScanner.writeUInt32LE(dataHeader, 0, totalContainerLen.toInt())
        MtpDuScanner.writeUInt16LE(dataHeader, 4, MtpDuScanner.CONTAINER_TYPE_DATA)
        MtpDuScanner.writeUInt16LE(dataHeader, 6, OP_DU_TRANSFER_CAB)
        MtpDuScanner.writeUInt32LE(dataHeader, 8, txId)

        val chunkBuf = ByteArray(STREAM_CHUNK_BYTES)
        System.arraycopy(dataHeader, 0, chunkBuf, 0, MTP_HEADER_SIZE)

        var fileBytesSent = 0L
        var isFirstChunk = true

        while (fileBytesSent < fileSizeBytes) {
            val startOff = if (isFirstChunk) MTP_HEADER_SIZE else 0
            val maxRead = (chunkBuf.size - startOff).toLong().coerceAtMost(fileSizeBytes - fileBytesSent).toInt()
            var readInChunk = 0
            while (readInChunk < maxRead) {
                val n = inputStream.read(chunkBuf, startOff + readInChunk, maxRead - readInChunk)
                if (n < 0) break
                readInChunk += n
            }
            if (readInChunk <= 0) {
                throw IOException("Unexpected EOF streaming $fileName at $fileBytesSent / $fileSizeBytes bytes.")
            }

            val toWrite = startOff + readInChunk
            val transferred = transport.bulkOut(chunkBuf, toWrite, CHUNK_OUT_TIMEOUT_MS)
            if (transferred != toWrite) {
                throw IOException(
                    "Bulk-OUT failed streaming $fileName at offset $fileBytesSent ($transferred/$toWrite bytes)."
                )
            }

            isFirstChunk = false
            fileBytesSent += readInChunk
            onFileProgress(fileBytesSent)
        }

        // 3. CRITICAL USB ZLP RULE: if (12 + fileSizeBytes) % maxPacketSize == 0, send ZLP!
        val maxOutPkt = transport.maxOutPacketSize.coerceAtLeast(64)
        if (totalContainerLen % maxOutPkt.toLong() == 0L) {
            onLog("  Sending USB ZLP for $fileName (containerLength=$totalContainerLen is multiple of maxPacketSize=$maxOutPkt)")
            val zlpRes = transport.bulkOut(ByteArray(0), 0, CHUNK_OUT_TIMEOUT_MS)
            if (zlpRes < 0) {
                throw IOException("Failed sending USB ZLP after $fileName (bulkTransfer returned $zlpRes).")
            }
        }

        // 4. Read Response Container (type = 3) with 60-second timeout
        val response = readContainer(transport, RESPONSE_TIMEOUT_MS)
        if (response.type != MtpDuScanner.CONTAINER_TYPE_RESPONSE) {
            throw IOException(
                "Expected MTP Response (0x0003) after 0x9413 Data for $fileName, got type ${MtpDuScanner.hex16(response.type)}"
            )
        }
        return response.code
    }

    private fun sendSimpleCommand(opCode: Int, params: IntArray, readTimeoutMs: Int): Pair<Int, ByteArray> {
        val transport = activeTransport ?: throw IllegalStateException("MTP transport is not open.")
        val txId = transactionId++
        val cmd = MtpDuScanner.buildCommandContainer(opCode, txId, params)
        val written = transport.bulkOut(cmd, cmd.size, CHUNK_OUT_TIMEOUT_MS)
        if (written != cmd.size) {
            throw IOException("MTP Bulk-OUT failed for ${MtpDuScanner.hex16(opCode)} ($written/${cmd.size}B).")
        }

        val first = readContainer(transport, readTimeoutMs)
        return when (first.type) {
            MtpDuScanner.CONTAINER_TYPE_RESPONSE -> Pair(first.code, ByteArray(0))
            MtpDuScanner.CONTAINER_TYPE_DATA -> {
                val resp = readContainer(transport, readTimeoutMs, first.leftover)
                if (resp.type != MtpDuScanner.CONTAINER_TYPE_RESPONSE) {
                    throw IOException(
                        "Expected Response (0x0003) after Data for ${MtpDuScanner.hex16(opCode)}, got ${MtpDuScanner.hex16(resp.type)}"
                    )
                }
                Pair(resp.code, first.payload)
            }
            else -> throw IOException(
                "Unexpected MTP container type ${MtpDuScanner.hex16(first.type)} for ${MtpDuScanner.hex16(opCode)}"
            )
        }
    }

    private data class ContainerPacket(
        val type: Int,
        val code: Int,
        val payload: ByteArray,
        val leftover: ByteArray?
    )

    private fun readContainer(
        transport: MtpBulkTransport,
        readTimeoutMs: Int,
        carryOver: ByteArray? = null
    ): ContainerPacket {
        val maxPkt = transport.maxInPacketSize.coerceAtLeast(64)
        val bufSize = ((MAX_USBFS_BULK_BYTES / maxPkt).coerceAtLeast(1) * maxPkt).coerceAtMost(MAX_USBFS_BULK_BYTES)
        val buf = ByteArray(bufSize)
        val acc = ByteArrayOutputStream(64)
        if (carryOver != null && carryOver.isNotEmpty()) {
            acc.write(carryOver)
        }

        var zlpCount = 0
        while (acc.size() < MTP_HEADER_SIZE) {
            val n = transport.bulkIn(buf, buf.size, readTimeoutMs)
            if (n < 0) throw IOException("MTP Bulk-IN read failed (returned $n).")
            if (n == 0) {
                zlpCount++
                if (zlpCount > 2) throw IOException("MTP Bulk-IN returned consecutive empty packets.")
                continue
            }
            zlpCount = 0
            acc.write(buf, 0, n)
        }

        val initial = acc.toByteArray()
        val totalLen = MtpDuScanner.readUInt32LE(initial, 0).toLong() and 0xFFFFFFFFL
        val type = MtpDuScanner.readUInt16LE(initial, 4)
        val code = MtpDuScanner.readUInt16LE(initial, 6)
        if (totalLen < MTP_HEADER_SIZE.toLong()) {
            throw IOException("Invalid MTP container length $totalLen.")
        }

        val payloadOut = ByteArrayOutputStream((totalLen - MTP_HEADER_SIZE).toInt().coerceAtLeast(0))
        var accounted = initial.size.toLong()
        var leftover: ByteArray? = null

        if (accounted > totalLen) {
            val take = (totalLen - MTP_HEADER_SIZE).toInt().coerceAtLeast(0)
            if (take > 0) payloadOut.write(initial, MTP_HEADER_SIZE, take)
            leftover = initial.copyOfRange(totalLen.toInt(), initial.size)
            accounted = totalLen
        } else if (initial.size > MTP_HEADER_SIZE) {
            payloadOut.write(initial, MTP_HEADER_SIZE, initial.size - MTP_HEADER_SIZE)
        }

        var stalled = 0
        while (accounted < totalLen) {
            val rem = (totalLen - accounted).toInt()
            val req = (((rem + maxPkt - 1) / maxPkt) * maxPkt).coerceAtMost(buf.size)
            val n = transport.bulkIn(buf, req, readTimeoutMs)
            if (n < 0) throw IOException("MTP Bulk-IN failed (returned $n) at $accounted/$totalLen bytes.")
            if (n == 0) {
                stalled++
                if (stalled > 2) throw IOException("MTP Bulk-IN stalled at $accounted/$totalLen bytes.")
                continue
            }
            stalled = 0
            if (n > rem) {
                payloadOut.write(buf, 0, rem)
                leftover = buf.copyOfRange(rem, n)
                accounted = totalLen
            } else {
                payloadOut.write(buf, 0, n)
                accounted += n
            }
        }

        return ContainerPacket(type, code, payloadOut.toByteArray(), leftover)
    }

    private fun closeSessionSafely(
        sessionOpened: Boolean,
        updateAlreadyStarted: Boolean,
        onLog: (String) -> Unit
    ): Boolean {
        if (!sessionOpened) return false
        return try {
            val (closeCode, _) = sendSimpleCommand(MtpDuScanner.OP_CLOSE_SESSION, intArrayOf(), DEFAULT_TIMEOUT_MS)
            onLog("CloseSession (0x1003) response: ${MtpDuScanner.formatResponseCode(closeCode)}")
            false
        } catch (ex: Exception) {
            if (updateAlreadyStarted) {
                onLog("USB disconnected — phone is likely rebooting to gears to install updates!")
                true
            } else {
                onLog("[WARN] CloseSession skipped/failed: ${ex.message}")
                false
            }
        }
    }

    private suspend fun openMtpTransport(
        preferredDeviceName: String?,
        onLog: (String) -> Unit
    ): MtpBulkTransport? {
        val manager = usbManager
        if (manager == null) {
            onLog("[ERROR] Android UsbManager service unavailable.")
            return null
        }
        val device = MtpDuScanner.findTargetUsbDevice(manager, preferredDeviceName)
        if (device == null) {
            onLog("[ERROR] No USB OTG device detected. Connect a normally booted Lumia in MTP mode.")
            return null
        }

        onLog("Target USB device: ${device.deviceName} (VID=${MtpDuScanner.hex16(device.vendorId)} PID=${MtpDuScanner.hex16(device.productId)})")

        if (isAndroidUsbDeviceInFlashModeNotMtp(device)) {
            onLog(
                "[MODE GUARD] Connected phone (${MtpDuScanner.hex16(device.vendorId)}:${MtpDuScanner.hex16(device.productId)}) " +
                    "is in UEFI Flash / SimpleIO Mode (0xFF/0xFF/0xFF, no MTP Class 6/1/1 interface). " +
                    "MTP CAB operations require Normal OS Mode (booted into WP8.1/W10M with screen unlocked) — aborting before sending 0x1002."
            )
            return null
        }

        if (!manager.hasPermission(device)) {
            onLog("Requesting USB permission...")
            val granted = requestUsbPermission?.invoke(device) == true
            if (!granted || !manager.hasPermission(device)) {
                onLog("[ERROR] USB permission denied.")
                return null
            }
        }

        val selection = findStrictMtpInterface(device)
        if (selection == null) {
            onLog("[ERROR] No MTP Bulk-IN + Bulk-OUT interface found on device.")
            return null
        }

        onLog(
            "Claiming IF #${selection.usbInterface.id} (class=${selection.usbInterface.interfaceClass}, " +
                "sub=${selection.usbInterface.interfaceSubclass}, proto=${selection.usbInterface.interfaceProtocol}) — " +
                "${selection.matchReason}; OUT=0x${"%02X".format(selection.bulkOut.address)} (${selection.bulkOut.maxPacketSize}B), " +
                "IN=0x${"%02X".format(selection.bulkIn.address)} (${selection.bulkIn.maxPacketSize}B)"
        )

        val conn = manager.openDevice(device)
        if (conn == null) {
            onLog("[ERROR] UsbManager.openDevice() returned null.")
            return null
        }
        if (!conn.claimInterface(selection.usbInterface, true)) {
            conn.close()
            onLog("[ERROR] Failed to claim MTP interface #${selection.usbInterface.id}.")
            return null
        }
        if (selection.usbInterface.alternateSetting != 0) {
            try {
                conn.setInterface(selection.usbInterface)
            } catch (_: Exception) {
            }
        }

        return AndroidMtpBulkTransport(conn, selection.usbInterface, selection.bulkOut, selection.bulkIn)
    }

    private fun openPackageAsStreamAndSize(
        appContext: Context,
        item: CabPackageItem,
        onLog: (String) -> Unit
    ): OpenedCabStream {
        return when (item.sourceType) {
            CabPackageSourceType.LOCAL_FILE -> {
                val localFile = File(item.uriString)
                if (!localFile.exists() || !localFile.isFile) {
                    throw IOException("Downloaded CAB file not found: ${item.displayName}")
                }
                val exactSize = localFile.length()
                val fis = FileInputStream(localFile)
                OpenedCabStream(
                    inputStream = fis,
                    exactSizeBytes = exactSize,
                    cleanup = {}
                )
            }

            CabPackageSourceType.DOCUMENT_URI -> {
                val uri = Uri.parse(item.uriString)
                val pfd = appContext.contentResolver.openFileDescriptor(uri, "r")
                    ?: throw IOException("Could not open SAF document ${item.displayName}")
                val statSize = pfd.statSize
                val exactSize = if (statSize > 0L) statSize else item.sizeBytes
                val fis = FileInputStream(pfd.fileDescriptor)
                OpenedCabStream(
                    inputStream = fis,
                    exactSizeBytes = exactSize,
                    cleanup = {
                        try {
                            pfd.close()
                        } catch (_: Exception) {
                        }
                    }
                )
            }

            CabPackageSourceType.ZIP_ENTRY -> {
                val uri = Uri.parse(item.uriString)
                val targetEntry = item.zipEntryName
                    ?: throw IOException("Missing ZIP entry name for ${item.displayName}")
                val tempFile = File.createTempFile("lumia_cab_", ".tmp", appContext.cacheDir)
                try {
                    var extractedBytes = -1L
                    appContext.contentResolver.openInputStream(uri)?.use { rawIn ->
                        ZipInputStream(rawIn).use { zis ->
                            val copyBuf = ByteArray(65536)
                            while (true) {
                                val entry = zis.nextEntry ?: break
                                if (!entry.isDirectory && entry.name == targetEntry) {
                                    var written = 0L
                                    FileOutputStream(tempFile).use { fos ->
                                        while (true) {
                                            val n = zis.read(copyBuf)
                                            if (n <= 0) break
                                            fos.write(copyBuf, 0, n)
                                            written += n
                                        }
                                    }
                                    extractedBytes = written
                                    break
                                }
                                zis.closeEntry()
                            }
                        }
                    } ?: throw IOException("Could not open ZIP URI for ${item.displayName}")

                    if (extractedBytes < 0L) {
                        throw IOException("ZIP entry '$targetEntry' not found in package.")
                    }
                    onLog("  Extracted ZIP entry to cacheDir (${tempFile.name}, $extractedBytes bytes) — will delete immediately after push.")
                    val fis = FileInputStream(tempFile)
                    OpenedCabStream(
                        inputStream = fis,
                        exactSizeBytes = extractedBytes,
                        cleanup = {
                            if (tempFile.exists()) {
                                tempFile.delete()
                            }
                        }
                    )
                } catch (ex: Exception) {
                    if (tempFile.exists()) tempFile.delete()
                    throw ex
                }
            }
        }
    }

    companion object {
        const val MTP_HEADER_SIZE = 12
        const val MAX_USBFS_BULK_BYTES = 16_384 // Android usbfs 16 KB per bulkTransfer() limit
        const val STREAM_CHUNK_BYTES = MAX_USBFS_BULK_BYTES // Strictly <= 16,384 bytes per bulkTransfer() call
        const val DEFAULT_TIMEOUT_MS = 10_000
        const val CHUNK_OUT_TIMEOUT_MS = 30_000
        const val RESPONSE_TIMEOUT_MS = 60_000

        // Verified Lumia MtpDuDeviceService GUID & Vendor Opcodes
        const val MTP_DU_SERVICE_GUID = "{7CCD96AE-D8B9-4A96-BB1F-2EC3B8247EC9}"
        const val OP_DU_GET_DU_LOGS = 0x9410
        const val OP_DU_START_UPDATE = 0x9411
        const val OP_DU_CLEAN_STAGING = 0x9412
        const val OP_DU_TRANSFER_CAB = 0x9413

        private val UEFI_FLASH_PIDS = setOf(0x066E, 0x0A02, 0x062A, 0x0714, 0x05EE, 0x0658)

        /**
         * Mode Guard helper for UI & USB checks: returns `true` when the connected phone has NO
         * MTP Class 6 (Still Image / MTP 1.1) interface and appears to be in UEFI Flash / SimpleIO
         * Mode (`0xFF/0xFF/0xFF`, e.g. `0x045E:0x062A`, `0x0421:0x066E`, `0x045E:0x0A02`) or EDL 9008.
         */
        fun isDeviceInFlashModeNotMtp(device: UsbDeviceSummary?): Boolean {
            if (device == null) return false
            val hasMtpClass6 = device.interfaces.any { it.interfaceClass == 6 }
            if (hasMtpClass6) return false
            val isKnownFlashVidPid = ((device.vendorId == 0x0421 || device.vendorId == 0x045E) &&
                device.productId in UEFI_FLASH_PIDS) ||
                (device.vendorId == 0x05C6 && device.productId == 0x9008)
            val allVendorSpecific = device.interfaces.isNotEmpty() &&
                device.interfaces.all {
                    it.interfaceClass == 0xFF && it.interfaceSubclass == 0xFF && it.interfaceProtocol == 0xFF
                }
            return isKnownFlashVidPid || allVendorSpecific
        }

        internal fun isAndroidUsbDeviceInFlashModeNotMtp(device: UsbDevice): Boolean {
            var hasMtpClass6 = false
            var allVendorFf = device.interfaceCount > 0
            for (i in 0 until device.interfaceCount) {
                val iface = device.getInterface(i)
                if (iface.interfaceClass == UsbConstants.USB_CLASS_STILL_IMAGE) {
                    hasMtpClass6 = true
                }
                if (!(iface.interfaceClass == 0xFF && iface.interfaceSubclass == 0xFF && iface.interfaceProtocol == 0xFF)) {
                    allVendorFf = false
                }
            }
            if (hasMtpClass6) return false
            val isKnownFlashVidPid = ((device.vendorId == 0x0421 || device.vendorId == 0x045E) &&
                device.productId in UEFI_FLASH_PIDS) ||
                (device.vendorId == 0x05C6 && device.productId == 0x9008)
            return isKnownFlashVidPid || allVendorFf
        }

        /**
         * Prefers Interface with class=6, sub=1, proto=1 (MTP/PTP Interface 0 on Lumia),
         * then falls back to `MtpDuScanner.findMtpInterface(device)`.
         */
        fun findStrictMtpInterface(device: UsbDevice): MtpInterfaceSelection? {
            for (i in 0 until device.interfaceCount) {
                val iface = device.getInterface(i)
                if (iface.interfaceClass == UsbConstants.USB_CLASS_STILL_IMAGE &&
                    iface.interfaceSubclass == 1 &&
                    iface.interfaceProtocol == 1
                ) {
                    var bulkIn: UsbEndpoint? = null
                    var bulkOut: UsbEndpoint? = null
                    for (k in 0 until iface.endpointCount) {
                        val ep = iface.getEndpoint(k)
                        if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                            if (ep.direction == UsbConstants.USB_DIR_IN && bulkIn == null) bulkIn = ep
                            if (ep.direction == UsbConstants.USB_DIR_OUT && bulkOut == null) bulkOut = ep
                        }
                    }
                    if (bulkIn != null && bulkOut != null) {
                        return MtpInterfaceSelection(
                            usbInterface = iface,
                            bulkOut = bulkOut,
                            bulkIn = bulkIn,
                            matchReason = "Matched MTP 1.1 Interface (class=6, sub=1, proto=1)"
                        )
                    }
                }
            }
            return MtpDuScanner.findMtpInterface(device)
        }

        /**
         * Resolves all `.cab` and `.spkg` files inside an `ACTION_OPEN_DOCUMENT_TREE` folder
         * (recursively visiting subfolders) sorted alphabetically by display name.
         */
        fun scanFolderForCabPackages(context: Context, treeUri: Uri): List<CabPackageItem> {
            val resolver = context.contentResolver
            val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val results = mutableListOf<CabPackageItem>()

            fun visitDirectory(parentDocId: String) {
                val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
                val projection = arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                    DocumentsContract.Document.COLUMN_SIZE
                )
                resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                    val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                    val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)

                    while (cursor.moveToNext()) {
                        val docId = if (idIdx >= 0) cursor.getString(idIdx) else continue
                        val name = if (nameIdx >= 0) cursor.getString(nameIdx) ?: "" else ""
                        val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx) ?: "" else ""
                        val size = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else 0L

                        if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                            visitDirectory(docId)
                        } else if (isSupportedCabFilename(name)) {
                            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                            results.add(
                                CabPackageItem(
                                    displayName = name,
                                    sizeBytes = size,
                                    sourceType = CabPackageSourceType.DOCUMENT_URI,
                                    uriString = docUri.toString()
                                )
                            )
                        }
                    }
                }
            }

            visitDirectory(rootDocId)
            return results.sortedBy { it.displayName.lowercase() }
        }

        /**
         * Resolves multiple SAF document URIs picked with `OpenMultipleDocuments`.
         */
        fun resolvePickedCabUris(context: Context, uris: List<Uri>): List<CabPackageItem> {
            val resolver = context.contentResolver
            val out = mutableListOf<CabPackageItem>()
            for (uri in uris) {
                var name = uri.lastPathSegment ?: "package.cab"
                var size = 0L
                var cursor: Cursor? = null
                try {
                    cursor = resolver.query(
                        uri,
                        arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                        null,
                        null,
                        null
                    )
                    if (cursor != null && cursor.moveToFirst()) {
                        val nIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val sIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (nIdx >= 0 && !cursor.isNull(nIdx)) name = cursor.getString(nIdx)
                        if (sIdx >= 0 && !cursor.isNull(sIdx)) size = cursor.getLong(sIdx)
                    }
                } finally {
                    cursor?.close()
                }
                if (size <= 0L) {
                    size = try {
                        resolver.openFileDescriptor(uri, "r")?.use { it.statSize.coerceAtLeast(0L) } ?: 0L
                    } catch (_: Exception) {
                        0L
                    }
                }
                if (isSupportedCabFilename(name)) {
                    out.add(
                        CabPackageItem(
                            displayName = name,
                            sizeBytes = size,
                            sourceType = CabPackageSourceType.DOCUMENT_URI,
                            uriString = uri.toString()
                        )
                    )
                }
            }
            return out.sortedBy { it.displayName.lowercase() }
        }

        /**
         * Indexes `.cab` and `.spkg` entries inside a `.zip` package without extracting them
         * (entries are extracted one by one to `cacheDir` during push and deleted immediately).
         */
        fun indexZipForCabPackages(context: Context, zipUri: Uri): List<CabPackageItem> {
            val results = mutableListOf<CabPackageItem>()
            context.contentResolver.openInputStream(zipUri)?.use { rawIn ->
                ZipInputStream(rawIn).use { zis ->
                    while (true) {
                        val entry = zis.nextEntry ?: break
                        if (!entry.isDirectory) {
                            val baseName = entry.name.substringAfterLast('/')
                            if (isSupportedCabFilename(baseName)) {
                                // Note: entry.size may be -1 if ZIP uses data descriptors; compute exact size on extraction
                                val knownSize = entry.size.coerceAtLeast(0L)
                                results.add(
                                    CabPackageItem(
                                        displayName = baseName,
                                        sizeBytes = knownSize,
                                        sourceType = CabPackageSourceType.ZIP_ENTRY,
                                        uriString = zipUri.toString(),
                                        zipEntryName = entry.name
                                    )
                                )
                            }
                        }
                        zis.closeEntry()
                    }
                }
            } ?: throw IOException("Could not open selected ZIP package.")
            return results.sortedBy { it.displayName.lowercase() }
        }

        /**
         * Scans a local app-private directory (e.g. `filesDir/cab_packs/<pack>/`) for downloaded
         * `.cab` / `.spkg` packages and returns them sorted alphabetically for direct MTP pushing.
         */
        fun loadLocalDirectoryCabPackages(directory: File): List<CabPackageItem> {
            if (!directory.exists() || !directory.isDirectory) return emptyList()
            val files = directory.listFiles() ?: return emptyList()
            return files
                .filter { it.isFile && it.length() > 0L && isSupportedCabFilename(it.name) }
                .sortedBy { it.name.lowercase() }
                .map { file ->
                    CabPackageItem(
                        displayName = file.name,
                        sizeBytes = file.length(),
                        sourceType = CabPackageSourceType.LOCAL_FILE,
                        uriString = file.absolutePath
                    )
                }
        }

        fun isSupportedCabFilename(name: String): Boolean {
            val lower = name.lowercase()
            return lower.endsWith(".cab") || lower.endsWith(".spkg")
        }
    }
}
