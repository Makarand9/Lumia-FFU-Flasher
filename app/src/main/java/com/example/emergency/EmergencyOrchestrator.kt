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

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import com.example.protocol.FfuFile
import com.example.protocol.HexConverter
import com.example.protocol.WPinternalsException
import com.example.usb.AndroidUsbTransport
import com.example.usb.UsbDeviceSummary
import com.example.util.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.FileInputStream
import java.io.InputStream
import java.security.MessageDigest

/**
 * Selects between the two WPinternals emergency recovery paths.
 *
 * TODO(UNVERIFIED): VID `0x05C6` / PID `0x9008` is shared by both Path A (Download + Flasher)
 * and Path B (Sahara + Firehose). Which path a specific Lumia uses cannot be determined solely
 * from USB VID/PID descriptors, so the user selects the path explicitly.
 */
enum class EmergencyProtocolPath(val label: String) {
    PATH_A_DOWNLOAD_FLASHER("Path A: Download + Flasher (DLOAD / ARMPRG)"),
    PATH_B_SAHARA_FIREHOSE("Path B: Sahara + Firehose (.ede + .edp)")
}

/**
 * Tracks whether a connected `0x05C6:0x9008` device is currently in `Qualcomm_Download`
 * (waiting for loader) or `Qualcomm_Flash` (loader already running).
 *
 * TODO(UNVERIFIED): Original WPinternals distinguishes `Qualcomm_Download` from `Qualcomm_Flash`
 * via the Windows driver bus name (`QHSUSB_DLOAD` vs `QHSUSB_ARMPRG`), which Android USB Host API
 * does not expose. State is tracked automatically after `StartBootloader(0x2A000000)` + re-enumeration,
 * and the user can override the choice if unsure.
 */
enum class QualcommRoleSelection(val label: String) {
    AUTO_TRACKED("Auto (track state)"),
    FORCE_DOWNLOAD("Force Qualcomm_Download (pre-loader)"),
    FORCE_FLASH("Force Qualcomm_Flash (loader running)")
}

enum class TrackedQualcommRole(val label: String) {
    UNKNOWN("Unknown / Disconnected"),
    QUALCOMM_DOWNLOAD("Qualcomm_Download (9008 DLOAD)"),
    QUALCOMM_FLASH("Qualcomm_Flash (9008 ARMPRG)"),
    QUALCOMM_9006("Qualcomm 9006 (BadMassStorage)")
}

enum class PathAFlashMode(val label: String) {
    RECOVER_GPT("Recover Bad GPT (.bin/.mbn -> 0x200)"),
    FLASH_BOOTLOADER_FROM_FFU("Restore Bootloader from FFU (MBR+GPT+SBL+UEFI+TZ+RPM+WINSECAPP)")
}

enum class PathBFlashMode(val label: String) {
    SEND_ED_PAYLOAD("Load Programmer + Send .edp Payload (Lumia VIP)"),
    FIREHOSE_XML_CONFIGURE_PROGRAM_RESET("Sahara Load Programmer + Firehose XML (<configure>/<nop>/<program>/<power reset>)"),
    TEST_PROGRAMMER_RESET("Load Programmer + Firehose Reset (Test)")
}

data class PickedSafFile(
    val uriString: String,
    val displayName: String,
    val sizeBytes: Long
)

data class EmergencyProbeResult(
    val deviceSummary: UsbDeviceSummary?,
    val protocolPath: EmergencyProtocolPath,
    val effectiveRole: TrackedQualcommRole,
    val isAlive: Boolean?,
    val rootKeyHash: ByteArray?,
    val rootKeyHashHex: String?,
    val isBlankEngineeringRkh: Boolean,
    val notes: List<String>,
    val errorMessage: String? = null
) {
    val succeeded: Boolean get() = errorMessage == null
}

data class EmergencyDryRunStep(
    val stepNumber: Int,
    val phase: String,
    val commandDescription: String,
    val targetOffsetHex: String?,
    val lengthBytes: Long?,
    val notes: String? = null
)

/**
 * Immutable ticket generated ONLY by read-only DRY RUN.
 * EMERGENCY FLASH is enabled ONLY when this ticket's [bindingFingerprint] matches the current
 * user-selected files, protocol path, mode, and probed RKH.
 */
data class EmergencyDryRunTicket(
    val bindingFingerprint: String,
    val deviceName: String,
    val vidPid: String,
    val protocolPath: EmergencyProtocolPath,
    val effectiveRole: TrackedQualcommRole,
    val pathAMode: PathAFlashMode,
    val pathBMode: PathBFlashMode,
    val probedRkhHex: String?,
    val selectedLoader: LoaderEvaluation?,
    val selectedGptFile: PickedSafFile?,
    val selectedFfuFile: FfuFile?,
    val selectedProgrammer: PickedSafFile?,
    val selectedPayload: PickedSafFile?,
    val edPayloadSummary: EdPayloadSummary?,
    val ffuWriteEntries: List<PathAFfuWriteEntry>,
    val steps: List<EmergencyDryRunStep>,
    val totalTransferBytes: Long,
    val warnings: List<String>,
    val createdAtMs: Long
)

data class PathAFfuWriteEntry(
    val name: String,
    val sourceStartSector: Int,
    val targetOffsetBytes: UInt,
    val lengthBytes: UInt,
    val note: String? = null
)

data class EmergencyFlashResult(
    val succeeded: Boolean,
    val protocolPath: EmergencyProtocolPath,
    val summaryMessage: String,
    val failedStep: String? = null,
    val lastCommandHex: String? = null,
    val lastResponseHex: String? = null,
    val lastOffsetBytes: Long? = null,
    val bytesWritten: Long = 0L,
    val totalBytes: Long = 0L,
    val averageSpeedMbps: Double = 0.0,
    val elapsedMs: Long = 0L
)

/**
 * Coordinates Qualcomm 9008/9006 Emergency Mode:
 * - Screen 1: Read-only EMERGENCY PROBE (`0x05C6:0x9008` / `0x9006` detection, RKH read, loader RKH matching)
 * - Screen 2: Read-only DRY RUN (complete step & offset plan with zero USB writes)
 * - Screen 3: Gated EMERGENCY FLASH (Path A Download+Flasher and Path B Sahara+Firehose,
 *   streaming from SAF without loading whole images into RAM, zero retries/resends, fail-fast reporting).
 *
 * All protocol flows are ported directly from WPinternals:
 * - `TestCode.RecoverBadGPT` (`TestCode_RecoverBadGPT_example.cs`)
 * - `TestCode.TestProgrammer` (`TestCode_RecoverBadGPT_example.cs`)
 * - `LumiaUnlockBootloaderViewModel` (`Emergency_flow_excerpts.txt` lines 205-260, 565-600, 680-710, 770-830)
 * - `LumiaV2UnlockBootViewModel` (`Emergency_flow_excerpts.txt` lines 765-800)
 */
class EmergencyOrchestrator(
    private val context: Context,
    private val usbTransport: AndroidUsbTransport
) {
    private val _trackedRole = MutableStateFlow(TrackedQualcommRole.UNKNOWN)
    val trackedRole: StateFlow<TrackedQualcommRole> = _trackedRole.asStateFlow()

    /**
     * Returns all currently connected Qualcomm Emergency (`VID 0x05C6`, `PID 0x9008` or `0x9006`) devices.
     */
    fun findEmergencyDevices(devices: List<UsbDeviceSummary>): List<UsbDeviceSummary> {
        return devices.filter { dev ->
            dev.vendorId == QUALCOMM_VID && (dev.productId == PID_9008 || dev.productId == PID_9006)
        }
    }

    /**
     * Resolves the effective Qualcomm role from tracked state + user override.
     */
    fun resolveEffectiveRole(
        device: UsbDeviceSummary?,
        selection: QualcommRoleSelection
    ): TrackedQualcommRole {
        if (device == null) return TrackedQualcommRole.UNKNOWN
        if (device.vendorId == QUALCOMM_VID && device.productId == PID_9006) {
            return TrackedQualcommRole.QUALCOMM_9006
        }
        return when (selection) {
            QualcommRoleSelection.FORCE_DOWNLOAD -> TrackedQualcommRole.QUALCOMM_DOWNLOAD
            QualcommRoleSelection.FORCE_FLASH -> TrackedQualcommRole.QUALCOMM_FLASH
            QualcommRoleSelection.AUTO_TRACKED -> {
                val tracked = _trackedRole.value
                if (tracked == TrackedQualcommRole.QUALCOMM_FLASH) {
                    TrackedQualcommRole.QUALCOMM_FLASH
                } else {
                    TrackedQualcommRole.QUALCOMM_DOWNLOAD
                }
            }
        }
    }

    fun resetTrackedRoleForDevice(device: UsbDeviceSummary?) {
        _trackedRole.value = when {
            device == null -> TrackedQualcommRole.UNKNOWN
            device.vendorId == QUALCOMM_VID && device.productId == PID_9006 -> TrackedQualcommRole.QUALCOMM_9006
            device.vendorId == QUALCOMM_VID && device.productId == PID_9008 -> TrackedQualcommRole.QUALCOMM_DOWNLOAD
            else -> TrackedQualcommRole.UNKNOWN
        }
    }

    /**
     * Resolves display name and byte size for a single SAF document URI without loading it into RAM.
     */
    fun inspectSafFile(uri: Uri): PickedSafFile {
        var name = uri.lastPathSegment ?: "unknown"
        var size = -1L
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) {
                        val n = cursor.getString(nameIdx)
                        if (!n.isNullOrBlank()) name = n
                    }
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        size = cursor.getLong(sizeIdx)
                    }
                }
            }
        if (size < 0L) {
            try {
                context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                    size = pfd.statSize
                }
            } catch (_: Exception) {
            }
        }
        return PickedSafFile(uri.toString(), name, size.coerceAtLeast(0L))
    }

    /**
     * Evaluates a single SAF-picked loader/programmer file (`<= 0x80000` bytes) against [phoneRkh].
     * Original C#: `QualcommLoaders.GetPossibleLoadersForRootKeyHash` (`QualcommLoader.cs`).
     */
    suspend fun evaluateLoaderUri(
        uri: Uri,
        phoneRkh: ByteArray?,
        requireV1Armprg: Boolean = false
    ): LoaderEvaluation = withContext(Dispatchers.IO) {
        val meta = inspectSafFile(uri)
        if (meta.sizeBytes > QualcommLoaders.MAX_LOADER_FILE_SIZE) {
            return@withContext LoaderEvaluation(
                displayName = meta.displayName,
                uriString = meta.uriString,
                fileSizeBytes = meta.sizeBytes,
                parsedFromHex = false,
                extractedRkhHex = null,
                isV1ArmprgLoader = false,
                isV2BulkLoader = false,
                matchStatus = LoaderMatchStatus.PARSE_ERROR,
                detail = "Exceeds 0x80000 (512 KiB) loader limit (${meta.sizeBytes} bytes)."
            )
        }
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: return@withContext LoaderEvaluation(
                displayName = meta.displayName,
                uriString = meta.uriString,
                fileSizeBytes = meta.sizeBytes,
                parsedFromHex = false,
                extractedRkhHex = null,
                isV1ArmprgLoader = false,
                isV2BulkLoader = false,
                matchStatus = LoaderMatchStatus.PARSE_ERROR,
                detail = "Unable to open SAF input stream."
            )

        QualcommLoaders.evaluateLoaderBytes(
            displayName = meta.displayName,
            uriString = meta.uriString,
            rawFileBytes = bytes,
            phoneRootKeyHash = phoneRkh,
            requireV1Armprg = requireV1Armprg
        )
    }

    /**
     * Scans a SAF folder (`OpenDocumentTree`) for candidate loader files (`<= 0x80000` bytes) and
     * evaluates each file's RKH against [phoneRkh]. Zero hard-coded phone models.
     * Original C#: `QualcommLoaders.GetPossibleLoadersForRootKeyHash(string Path, byte[] RootKeyHash)`.
     */
    suspend fun evaluateLoaderFolderUri(
        treeUri: Uri,
        phoneRkh: ByteArray?,
        requireV1Armprg: Boolean = false
    ): List<LoaderEvaluation> = withContext(Dispatchers.IO) {
        val results = mutableListOf<LoaderEvaluation>()
        val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE
        )

        context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            val idCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val sizeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)

            while (cursor.moveToNext()) {
                val docId = if (idCol >= 0) cursor.getString(idCol) else continue
                val mime = if (mimeCol >= 0) cursor.getString(mimeCol) else ""
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) continue
                val size = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else 0L
                val name = if (nameCol >= 0) cursor.getString(nameCol) ?: docId else docId

                // Match C# `if (Info.Length <= 0x80000)` filter
                if (size > QualcommLoaders.MAX_LOADER_FILE_SIZE) continue

                val childUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                try {
                    val bytes = context.contentResolver.openInputStream(childUri)?.use { it.readBytes() }
                    if (bytes != null && bytes.size.toLong() <= QualcommLoaders.MAX_LOADER_FILE_SIZE) {
                        results.add(
                            QualcommLoaders.evaluateLoaderBytes(
                                displayName = name,
                                uriString = childUri.toString(),
                                rawFileBytes = bytes,
                                phoneRootKeyHash = phoneRkh,
                                requireV1Armprg = requireV1Armprg
                            )
                        )
                    }
                } catch (ex: Exception) {
                    AppLogger.logException(ex, "Skipping unreadable folder entry: $name")
                }
            }
        }
        results.sortedWith(
            compareBy<LoaderEvaluation> {
                when (it.matchStatus) {
                    LoaderMatchStatus.MATCH -> 0
                    LoaderMatchStatus.MATCH_ENGINEERING_BLANK_RKH -> 1
                    LoaderMatchStatus.NO_MATCH -> 2
                    LoaderMatchStatus.PARSE_ERROR -> 3
                }
            }.thenBy { it.displayName }
        )
    }

    /**
     * Screen 1: **EMERGENCY PROBE (READ-ONLY)**.
     *
     * Sends ONLY the source's read-only identification calls:
     * - Path A (`Qualcomm_Download`): `QualcommDownload.isAlive()` (0x06) + `QualcommDownload.getRkh()` (0x18)
     * - Path B (`Sahara`): `QualcommSahara.getRkh()` (HelloResponse(Command) + ExecuteRequest(3) + ExecuteData(3))
     * - `Qualcomm_Flash` / `9006`: sends NOTHING (reports state only).
     */
    suspend fun probeReadOnly(
        device: UsbDeviceSummary,
        protocolPath: EmergencyProtocolPath,
        roleSelection: QualcommRoleSelection
    ): EmergencyProbeResult = withContext(Dispatchers.IO) {
        val notes = mutableListOf<String>()
        val effectiveRole = resolveEffectiveRole(device, roleSelection)

        if (device.vendorId != QUALCOMM_VID || (device.productId != PID_9008 && device.productId != PID_9006)) {
            return@withContext EmergencyProbeResult(
                deviceSummary = device,
                protocolPath = protocolPath,
                effectiveRole = TrackedQualcommRole.UNKNOWN,
                isAlive = null,
                rootKeyHash = null,
                rootKeyHashHex = null,
                isBlankEngineeringRkh = false,
                notes = listOf("Selected USB device (${device.vidHex}:${device.pidHex}) is not a Qualcomm 9008/9006 device."),
                errorMessage = "Device is not Qualcomm 0x05C6:0x9008 or 0x05C6:0x9006."
            )
        }

        if (!device.hasPermission) {
            return@withContext EmergencyProbeResult(
                deviceSummary = device,
                protocolPath = protocolPath,
                effectiveRole = effectiveRole,
                isAlive = null,
                rootKeyHash = null,
                rootKeyHashHex = null,
                isBlankEngineeringRkh = false,
                notes = listOf("USB Host permission not granted yet."),
                errorMessage = "Grant USB permission for ${device.deviceName} first."
            )
        }

        if (effectiveRole == TrackedQualcommRole.QUALCOMM_9006) {
            notes.add("Detected Qualcomm 0x05C6:0x9006 (BadMassStorage / QHSUSB_BULK).")
            notes.add("Read-only probe sent 0 commands; 9006 does not support 9008 GetRKH.")
            AppLogger.log("EMERGENCY PROBE: Qualcomm 9006 detected (read-only, 0 commands sent).")
            return@withContext EmergencyProbeResult(
                deviceSummary = device,
                protocolPath = protocolPath,
                effectiveRole = TrackedQualcommRole.QUALCOMM_9006,
                isAlive = null,
                rootKeyHash = null,
                rootKeyHashHex = null,
                isBlankEngineeringRkh = false,
                notes = notes
            )
        }

        if (protocolPath == EmergencyProtocolPath.PATH_A_DOWNLOAD_FLASHER &&
            effectiveRole == TrackedQualcommRole.QUALCOMM_FLASH
        ) {
            notes.add("Role is set to Qualcomm_Flash (ARMPRG loader assumed already running).")
            notes.add("Read-only probe sent 0 commands (DLOAD GetRKH only works before loader launch).")
            AppLogger.log("EMERGENCY PROBE: Qualcomm_Flash role selected (read-only, 0 commands sent).")
            return@withContext EmergencyProbeResult(
                deviceSummary = device,
                protocolPath = protocolPath,
                effectiveRole = TrackedQualcommRole.QUALCOMM_FLASH,
                isAlive = null,
                rootKeyHash = null,
                rootKeyHashHex = null,
                isBlankEngineeringRkh = false,
                notes = notes
            )
        }

        val locked = usbTransport.operationMutex.tryLock()
        if (!locked) {
            return@withContext EmergencyProbeResult(
                deviceSummary = device,
                protocolPath = protocolPath,
                effectiveRole = effectiveRole,
                isAlive = null,
                rootKeyHash = null,
                rootKeyHashHex = null,
                isBlankEngineeringRkh = false,
                notes = notes,
                errorMessage = "Another USB operation is already in progress."
            )
        }

        try {
            val usbConn = usbTransport.openConnection(device.deviceName)
            QualcommSerial(AndroidQualcommBulkPipe(usbConn), logPackets = true).use { serial ->
                when (protocolPath) {
                    EmergencyProtocolPath.PATH_A_DOWNLOAD_FLASHER -> {
                        AppLogger.log("EMERGENCY PROBE (Path A DLOAD, read-only): IsAlive + GetRKH")
                        val download = QualcommDownload(serial)
                        val alive = download.isAlive()
                        if (!alive) {
                            notes.add("DLOAD IsAlive (0x06 -> 0x02) failed.")
                            notes.add("If this is a newer Sahara phone, switch path to Path B (Sahara + Firehose) and re-probe. If loader is already running, choose Force Qualcomm_Flash.")
                            return@withContext EmergencyProbeResult(
                                deviceSummary = device,
                                protocolPath = protocolPath,
                                effectiveRole = effectiveRole,
                                isAlive = false,
                                rootKeyHash = null,
                                rootKeyHashHex = null,
                                isBlankEngineeringRkh = false,
                                notes = notes,
                                errorMessage = "DLOAD IsAlive (0x06) failed. Last TX=${serial.lastCommandHex}, RX=${serial.lastResponseHex}"
                            )
                        }
                        notes.add("DLOAD IsAlive (0x06 -> 0x02): OK")
                        val rkh = download.getRkh()
                        val rkhHex = HexConverter.convertHexToString(rkh, "")
                        val isBlank = rkh.all { it == 0.toByte() }
                        _trackedRole.value = TrackedQualcommRole.QUALCOMM_DOWNLOAD
                        notes.add("DLOAD GetRKH (0x18): $rkhHex")
                        if (isBlank) {
                            notes.add("RKH is all-zero (engineering device — accepts any signed loader).")
                        }
                        AppLogger.log("EMERGENCY PROBE Path A RKH: $rkhHex")
                        return@withContext EmergencyProbeResult(
                            deviceSummary = device,
                            protocolPath = protocolPath,
                            effectiveRole = TrackedQualcommRole.QUALCOMM_DOWNLOAD,
                            isAlive = true,
                            rootKeyHash = rkh,
                            rootKeyHashHex = rkhHex,
                            isBlankEngineeringRkh = isBlank,
                            notes = notes
                        )
                    }

                    EmergencyProtocolPath.PATH_B_SAHARA_FIREHOSE -> {
                        AppLogger.log("EMERGENCY PROBE (Path B Sahara, read-only): GetRKH")
                        val sahara = QualcommSahara(serial)
                        val rkh = sahara.getRkh()
                        if (rkh == null) {
                            notes.add("Sahara GetRKH returned empty RKH list.")
                            return@withContext EmergencyProbeResult(
                                deviceSummary = device,
                                protocolPath = protocolPath,
                                effectiveRole = effectiveRole,
                                isAlive = false,
                                rootKeyHash = null,
                                rootKeyHashHex = null,
                                isBlankEngineeringRkh = false,
                                notes = notes,
                                errorMessage = "Sahara GetRKH returned no RKH bytes."
                            )
                        }
                        val rkhHex = HexConverter.convertHexToString(rkh, "")
                        val isBlank = rkh.all { it == 0.toByte() }
                        _trackedRole.value = TrackedQualcommRole.QUALCOMM_DOWNLOAD
                        notes.add("Sahara GetRKH (Command 0x03 -> ExecuteRequest/Data 0x03): $rkhHex")
                        notes.add("TODO(UNVERIFIED): Sahara GetRKH enters Command mode (0x03). Reconnect/reset the phone into fresh 9008 Hello state if SendImage fails later.")
                        if (isBlank) {
                            notes.add("RKH is all-zero (engineering device).")
                        }
                        AppLogger.log("EMERGENCY PROBE Path B Sahara RKH: $rkhHex")
                        return@withContext EmergencyProbeResult(
                            deviceSummary = device,
                            protocolPath = protocolPath,
                            effectiveRole = TrackedQualcommRole.QUALCOMM_DOWNLOAD,
                            isAlive = true,
                            rootKeyHash = rkh,
                            rootKeyHashHex = rkhHex,
                            isBlankEngineeringRkh = isBlank,
                            notes = notes
                        )
                    }
                }
            }
        } catch (ex: Exception) {
            val detail = when (ex) {
                is BadConnectionException -> "${ex.message} (TX=${ex.lastCommandHex}, RX=${ex.lastResponseHex})"
                is BadMessageException -> "${ex.message} (TX=${ex.lastCommandHex}, RX=${ex.lastResponseHex})"
                else -> ex.message ?: ex.javaClass.simpleName
            }
            AppLogger.logException(ex, "EMERGENCY PROBE failed")
            return@withContext EmergencyProbeResult(
                deviceSummary = device,
                protocolPath = protocolPath,
                effectiveRole = effectiveRole,
                isAlive = false,
                rootKeyHash = null,
                rootKeyHashHex = null,
                isBlankEngineeringRkh = false,
                notes = notes,
                errorMessage = detail
            )
        } finally {
            usbTransport.operationMutex.unlock()
        }
    }

    /**
     * Computes a deterministic binding fingerprint for the exact currently selected files,
     * protocol path, mode, role, and probed RKH so DRY RUN unlocks FLASH ONLY for the exact
     * same inputs.
     */
    fun computeBindingFingerprint(
        deviceName: String?,
        protocolPath: EmergencyProtocolPath,
        effectiveRole: TrackedQualcommRole,
        pathAMode: PathAFlashMode,
        pathBMode: PathBFlashMode,
        probedRkhHex: String?,
        selectedLoader: LoaderEvaluation?,
        selectedGptFile: PickedSafFile?,
        selectedFfuFile: FfuFile?,
        selectedProgrammer: PickedSafFile?,
        selectedPayload: PickedSafFile?
    ): String {
        val raw = buildString {
            append("dev=").append(deviceName ?: "none").append('|')
            append("path=").append(protocolPath.name).append('|')
            append("role=").append(effectiveRole.name).append('|')
            append("modeA=").append(pathAMode.name).append('|')
            append("modeB=").append(pathBMode.name).append('|')
            append("rkh=").append(probedRkhHex ?: "none").append('|')
            append("loader=").append(selectedLoader?.uriString ?: "none").append(':').append(selectedLoader?.fileSizeBytes ?: 0L).append('|')
            append("gpt=").append(selectedGptFile?.uriString ?: "none").append(':').append(selectedGptFile?.sizeBytes ?: 0L).append('|')
            append("ffu=").append(selectedFfuFile?.uriString ?: "none").append(':').append(selectedFfuFile?.fileLengthBytes ?: 0uL).append('|')
            append("prog=").append(selectedProgrammer?.uriString ?: "none").append(':').append(selectedProgrammer?.sizeBytes ?: 0L).append('|')
            append("payload=").append(selectedPayload?.uriString ?: "none").append(':').append(selectedPayload?.sizeBytes ?: 0L)
        }
        val hash = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return HexConverter.convertHexToString(hash, "").take(24)
    }

    /**
     * Screen 2: **DRY RUN (READ-ONLY — SENDS ZERO USB BYTES)**.
     *
     * Inspects user-picked SAF files, validates headers/GPT/RKH matching, and prints every single
     * step, command, byte offset, and transfer size that EMERGENCY FLASH would execute.
     */
    suspend fun buildDryRunTicket(
        device: UsbDeviceSummary,
        protocolPath: EmergencyProtocolPath,
        roleSelection: QualcommRoleSelection,
        pathAMode: PathAFlashMode,
        pathBMode: PathBFlashMode,
        probeResult: EmergencyProbeResult,
        selectedLoader: LoaderEvaluation?,
        selectedGptFile: PickedSafFile?,
        selectedFfuFile: FfuFile?,
        selectedProgrammer: PickedSafFile?,
        selectedPayload: PickedSafFile?
    ): EmergencyDryRunTicket = withContext(Dispatchers.IO) {
        val effectiveRole = resolveEffectiveRole(device, roleSelection)
        val steps = mutableListOf<EmergencyDryRunStep>()
        val warnings = mutableListOf<String>()
        var stepNum = 1
        var totalTransferBytes = 0L
        var edPayloadSummary: EdPayloadSummary? = null
        val ffuWriteEntries = mutableListOf<PathAFfuWriteEntry>()

        if (effectiveRole == TrackedQualcommRole.QUALCOMM_9006) {
            throw WPinternalsException(
                "Unsupported 9006 device for Emergency Flash",
                "Qualcomm 9006 (BadMassStorage) cannot be flashed via 9008 DLOAD/Sahara."
            )
        }

        when (protocolPath) {
            EmergencyProtocolPath.PATH_A_DOWNLOAD_FLASHER -> {
                if (effectiveRole == TrackedQualcommRole.QUALCOMM_DOWNLOAD) {
                    val loader = selectedLoader
                        ?: throw WPinternalsException(
                            "Missing V1 Loader",
                            "Pick a matching V1 QHSUSB_ARMPRG loader (.hex/.mbn/.bin) on EMERGENCY PROBE first."
                        )
                    val part = loader.partition
                        ?: throw WPinternalsException("Invalid Loader", "Selected loader could not be parsed.")
                    if (!part.isV1ArmprgLoader) {
                        throw WPinternalsException(
                            "Not a V1 Loader",
                            "Selected loader '${loader.displayName}' does not contain UTF-16LE \"QHSUSB_ARMPRG\"."
                        )
                    }
                    if (!probeResult.isBlankEngineeringRkh && loader.matchStatus != LoaderMatchStatus.MATCH) {
                        throw WPinternalsException(
                            "Loader RKH Mismatch",
                            "Loader '${loader.displayName}' RKH does NOT match phone RKH ${probeResult.rootKeyHashHex}. Refusing to unlock Emergency Flash."
                        )
                    }

                    val loaderSize = part.binary.size.toLong()
                    steps.add(
                        EmergencyDryRunStep(
                            stepNumber = stepNum++,
                            phase = "Path A — QualcommDownload (9008 DLOAD)",
                            commandDescription = "QualcommDownload.IsAlive() [TX 0x06 -> RX 0x02]",
                            targetOffsetHex = null,
                            lengthBytes = 1L,
                            notes = "HDLC framed + CRC16(0x1189)"
                        )
                    )
                    steps.add(
                        EmergencyDryRunStep(
                            stepNumber = stepNum++,
                            phase = "Path A — QualcommDownload (9008 DLOAD)",
                            commandDescription = "QualcommDownload.SendToPhoneMemory(0x2A000000, '${loader.displayName}') [TX 0x0F + BE32(addr) + BE16(len<=0x100) -> RX 0x02]",
                            targetOffsetHex = "0x2A000000",
                            lengthBytes = loaderSize,
                            notes = "${(loaderSize + 0xFF) / 0x100} chunks of <= 0x100 bytes; single attempt (no retries)"
                        )
                    )
                    totalTransferBytes += loaderSize
                    steps.add(
                        EmergencyDryRunStep(
                            stepNumber = stepNum++,
                            phase = "Path A — QualcommDownload (9008 DLOAD)",
                            commandDescription = "QualcommDownload.StartBootloader(0x2A000000) [TX 0x05 2A 00 00 00 -> RX 0x02]",
                            targetOffsetHex = "0x2A000000",
                            lengthBytes = 5L,
                            notes = "Close USB serial, transition tracked state -> Qualcomm_Flash, wait for USB re-enumeration"
                        )
                    )
                } else {
                    warnings.add("Role is Qualcomm_Flash: skipping DLOAD SendToPhoneMemory / StartBootloader and starting directly at QualcommFlasher.Hello().")
                }

                // QualcommFlasher handshake steps (verbatim from TestCode.RecoverBadGPT & LumiaUnlockBootloaderViewModel)
                warnings.add("TODO(UNVERIFIED): Per TestCode.RecoverBadGPT line 128 & LumiaUnlockBootloaderViewModel line 771, Serial.encodeCommands is set to false while decodeResponses remains true in QualcommFlasher mode.")
                steps.add(
                    EmergencyDryRunStep(
                        stepNumber = stepNum++,
                        phase = "Path A — QualcommFlasher (ARMPRG)",
                        commandDescription = "QualcommFlasher.Hello() [TX 0x01 + \"QCOM fast download protocol host\" + 02 02 01 -> RX 0x02]",
                        targetOffsetHex = null,
                        lengthBytes = 36L
                    )
                )
                steps.add(
                    EmergencyDryRunStep(
                        stepNumber = stepNum++,
                        phase = "Path A — QualcommFlasher (ARMPRG)",
                        commandDescription = "QualcommFlasher.SetSecurityMode(0) [TX 0x17 0x00 -> RX 0x18]",
                        targetOffsetHex = null,
                        lengthBytes = 2L
                    )
                )
                steps.add(
                    EmergencyDryRunStep(
                        stepNumber = stepNum++,
                        phase = "Path A — QualcommFlasher (ARMPRG)",
                        commandDescription = "QualcommFlasher.OpenPartition(0x21) [TX 0x1B 0x21 -> RX 0x1C]",
                        targetOffsetHex = null,
                        lengthBytes = 2L
                    )
                )

                when (pathAMode) {
                    PathAFlashMode.RECOVER_GPT -> {
                        val gptFile = selectedGptFile
                            ?: throw WPinternalsException("Missing GPT File", "Select a GPT binary file (e.g. CorrectGPT.bin / .mbn) first.")
                        if (gptFile.sizeBytes < 0x41FFL) {
                            throw WPinternalsException(
                                "GPT File Too Small",
                                "GPT file '${gptFile.displayName}' is ${gptFile.sizeBytes} bytes; expected at least 0x41FF (16895) bytes."
                            )
                        }
                        // Read-only header verification ("EFI PART")
                        val gptUri = Uri.parse(gptFile.uriString)
                        val gptPreview = context.contentResolver.openInputStream(gptUri)?.use { stream ->
                            val buf = ByteArray(0x4200.coerceAtMost(gptFile.sizeBytes.toInt()))
                            var read = 0
                            while (read < buf.size) {
                                val n = stream.read(buf, read, buf.size - read)
                                if (n <= 0) break
                                read += n
                            }
                            buf.copyOf(read)
                        } ?: throw WPinternalsException("GPT Read Error", "Could not open '${gptFile.displayName}'.")

                        val parsedGpt = EmergencyGpt(gptPreview) // Throws if "EFI PART" is missing
                        steps.add(
                            EmergencyDryRunStep(
                                stepNumber = stepNum++,
                                phase = "Path A — QualcommFlasher (ARMPRG)",
                                commandDescription = "QualcommFlasher.Flash(0x00000200, '${gptFile.displayName}', len=0x41FF) [TX 0x07 + LE32(pos) + <=0x400B -> RX 0x08 + LE32(pos)]",
                                targetOffsetHex = "0x00000200",
                                lengthBytes = 0x41FFL,
                                notes = "Exact TestCode.RecoverBadGPT line 139 workaround (0x41FF avoids flash-loader bounds bug). Parsed ${parsedGpt.partitions.size} GPT partitions."
                            )
                        )
                        totalTransferBytes += 0x41FFL
                    }

                    PathAFlashMode.FLASH_BOOTLOADER_FROM_FFU -> {
                        val ffu = selectedFfuFile
                            ?: throw WPinternalsException("Missing FFU File", "Select a Lumia .ffu file first.")
                        val ffuUri = Uri.parse(ffu.uriString)
                        val gpt = FfuEmergencyReader.readEmergencyGpt(context.contentResolver, ffuUri, ffu)
                        gpt.restoreBackupPartitions()
                        if (gpt.hasChanged) {
                            warnings.add("GPT.RestoreBackupPartitions() swapped primary/BACKUP bootloader entries to keep lastSector < 0xF400.")
                        }

                        // Exact partition list & workarounds from LumiaUnlockBootloaderViewModel.cs lines 770-830
                        ffuWriteEntries.add(
                            PathAFfuWriteEntry("MBR", 0, 0x00000000u, 0x200u, "Sector 0 (512 bytes)")
                        )
                        ffuWriteEntries.add(
                            PathAFfuWriteEntry("GPT", 1, 0x00000200u, 0x41FFu, "0x41FF flash-loader bounds-check workaround")
                        )

                        val requiredParts = listOf("SBL2", "SBL3", "UEFI", "SBL1", "TZ", "RPM", "WINSECAPP")
                        for (partName in requiredParts) {
                            val p = gpt.getPartition(partName)
                                ?: throw WPinternalsException(
                                    "Missing FFU Partition",
                                    "Partition '$partName' was not found in FFU '${ffu.displayName}' GPT."
                                )
                            val startBytes = (p.firstSector * 0x200uL).toUInt()
                            var lenBytes = (p.sizeInSectors * 0x200uL).toUInt()
                            var note: String? = "Sectors ${p.firstSector}..${p.lastSector} (${p.sizeInSectors} sectors)"

                            if (partName == "SBL1") {
                                if (p.sizeInSectors <= 1uL) {
                                    throw WPinternalsException("Invalid SBL1 Size", "SBL1 has only ${p.sizeInSectors} sector(s).")
                                }
                                lenBytes = ((p.sizeInSectors - 1uL) * 0x200uL).toUInt()
                                note = "Exact WPinternals line 811: (SizeInSectors - 1) * 0x200 = $lenBytes bytes"
                            } else if (partName == "WINSECAPP") {
                                val startLong = startBytes.toLong() and 0xFFFFFFFFL
                                val lenLong = lenBytes.toLong() and 0xFFFFFFFFL
                                if (startLong + lenLong > 0x1E7FE00L) {
                                    val capped = (0x1E7FE00L - startLong).coerceAtLeast(0L)
                                    lenBytes = capped.toUInt()
                                    note = "Exact WPinternals line 820 workaround: capped at 0x1E7FE00 - Start = 0x${lenBytes.toString(16).uppercase()}"
                                }
                            }

                            ffuWriteEntries.add(
                                PathAFfuWriteEntry(
                                    name = partName,
                                    sourceStartSector = p.firstSector.toInt(),
                                    targetOffsetBytes = startBytes,
                                    lengthBytes = lenBytes,
                                    note = note
                                )
                            )
                        }

                        for (entry in ffuWriteEntries) {
                            val offHex = "0x${entry.targetOffsetBytes.toString(16).uppercase().padStart(8, '0')}"
                            steps.add(
                                EmergencyDryRunStep(
                                    stepNumber = stepNum++,
                                    phase = "Path A — QualcommFlasher (FFU Stream)",
                                    commandDescription = "QualcommFlasher.Flash($offHex, FFU:${entry.name}, len=0x${entry.lengthBytes.toString(16).uppercase()})",
                                    targetOffsetHex = offHex,
                                    lengthBytes = entry.lengthBytes.toLong() and 0xFFFFFFFFL,
                                    notes = entry.note
                                )
                            )
                            totalTransferBytes += entry.lengthBytes.toLong() and 0xFFFFFFFFL
                        }
                    }
                }

                steps.add(
                    EmergencyDryRunStep(
                        stepNumber = stepNum++,
                        phase = "Path A — QualcommFlasher (ARMPRG)",
                        commandDescription = "QualcommFlasher.ClosePartition() [TX 0x15 -> RX 0x16]",
                        targetOffsetHex = null,
                        lengthBytes = 1L
                    )
                )
                steps.add(
                    EmergencyDryRunStep(
                        stepNumber = stepNum++,
                        phase = "Path A — QualcommFlasher (ARMPRG)",
                        commandDescription = "QualcommFlasher.Reboot() [TX 0x0B -> RX 0x0C]",
                        targetOffsetHex = null,
                        lengthBytes = 1L
                    )
                )
            }

            EmergencyProtocolPath.PATH_B_SAHARA_FIREHOSE -> {
                val prog = selectedProgrammer
                    ?: throw WPinternalsException(
                        "Missing Sahara Programmer",
                        "Select a programmer file (.ede / .mbn / .hex) first."
                    )
                if (prog.sizeBytes <= 0L) {
                    throw WPinternalsException("Empty Programmer File", "Selected programmer '${prog.displayName}' is empty.")
                }

                // Check programmer RKH match if small enough to parse
                if (prog.sizeBytes <= QualcommLoaders.MAX_LOADER_FILE_SIZE) {
                    val eval = evaluateLoaderUri(Uri.parse(prog.uriString), probeResult.rootKeyHash, requireV1Armprg = false)
                    if (!probeResult.isBlankEngineeringRkh && probeResult.rootKeyHash != null) {
                        if (eval.matchStatus == LoaderMatchStatus.NO_MATCH) {
                            throw WPinternalsException(
                                "Programmer RKH Mismatch",
                                "Programmer '${prog.displayName}' RKH (${eval.extractedRkhHex ?: "none"}) does NOT match phone RKH ${probeResult.rootKeyHashHex}. Refusing to unlock Emergency Flash."
                            )
                        }
                    }
                }

                steps.add(
                    EmergencyDryRunStep(
                        stepNumber = stepNum++,
                        phase = "Path B — QualcommSahara",
                        commandDescription = "QualcommSahara.SendImage('${prog.displayName}') [RX Hello 0x01 -> TX HelloResponse(ImageTransferPending 0x00) -> stream ReadData 0x03 ranges -> RX EndTransfer 0x04]",
                        targetOffsetHex = "0x00000000",
                        lengthBytes = prog.sizeBytes,
                        notes = "Streamed via FileChannel seeks (never loads whole image into RAM)"
                    )
                )
                totalTransferBytes += prog.sizeBytes

                steps.add(
                    EmergencyDryRunStep(
                        stepNumber = stepNum++,
                        phase = "Path B — QualcommSahara",
                        commandDescription = "QualcommSahara.StartProgrammer() [TX DoneRequest 0x05 -> RX DoneResponse 0x06]",
                        targetOffsetHex = null,
                        lengthBytes = 8L,
                        notes = "Single attempt only (no retries)"
                    )
                )

                when (pathBMode) {
                    PathBFlashMode.SEND_ED_PAYLOAD -> {
                        val payload = selectedPayload
                            ?: throw WPinternalsException("Missing .edp Payload", "Select an Emergency Download Payload (.edp) file first.")
                        val payloadUri = Uri.parse(payload.uriString)
                        val pfd = context.contentResolver.openFileDescriptor(payloadUri, "r")
                            ?: throw WPinternalsException("Payload Open Error", "Unable to open '${payload.displayName}'.")
                        val summary = pfd.use { descriptor ->
                            FileInputStream(descriptor.fileDescriptor).use { fis ->
                                QualcommFirehose.inspectEdPayload(fis.channel, fis.channel.size())
                            }
                        }
                        if (!summary.isValidHeader) {
                            throw WPinternalsException(
                                "Invalid .edp Payload",
                                "File '${payload.displayName}' does not start with the 17-byte ASCII header \"Emergency Payload\"."
                            )
                        }
                        edPayloadSummary = summary
                        steps.add(
                            EmergencyDryRunStep(
                                stepNumber = stepNum++,
                                phase = "Path B — QualcommFirehose (.edp)",
                                commandDescription = "Verify 'Emergency Payload' header + wait 2000ms",
                                targetOffsetHex = "0x00000000",
                                lengthBytes = 0x800L,
                                notes = "Version=${summary.version}, Date=${summary.buildDate} ${summary.buildTime}, Info=${summary.info}"
                            )
                        )
                        for (cmd in summary.commands) {
                            val offHex = "0x${cmd.dataOffset.toString(16).uppercase().padStart(8, '0')}"
                            val preview = cmd.xmlPreview?.take(120)
                            steps.add(
                                EmergencyDryRunStep(
                                    stepNumber = stepNum++,
                                    phase = "Path B — QualcommFirehose (.edp)",
                                    commandDescription = "MSG[${cmd.index}]: ${cmd.commandName} (${cmd.dataLengthBytes} B)",
                                    targetOffsetHex = offHex,
                                    lengthBytes = cmd.dataLengthBytes,
                                    notes = preview ?: if (cmd.isRawData) "Streamed RAW_DATA block (<=64 KiB bulk chunks)" else "VIP/Control packet"
                                )
                            )
                            totalTransferBytes += cmd.dataLengthBytes
                        }
                    }

                    PathBFlashMode.FIREHOSE_XML_CONFIGURE_PROGRAM_RESET -> {
                        steps.add(
                            EmergencyDryRunStep(
                                stepNumber = stepNum++,
                                phase = "Path B — QualcommFirehose (XML)",
                                commandDescription = "Firehose <configure MemoryName=\"eMMC\" MaxPayloadSizeToTargetInBytes=\"1048576\" ZlpAwareHost=\"1\" />",
                                targetOffsetHex = null,
                                lengthBytes = 190L,
                                notes = "Negotiates eMMC/UFS storage and payload size; expects ACK"
                            )
                        )
                        steps.add(
                            EmergencyDryRunStep(
                                stepNumber = stepNum++,
                                phase = "Path B — QualcommFirehose (XML)",
                                commandDescription = "Firehose <nop />",
                                targetOffsetHex = null,
                                lengthBytes = 56L,
                                notes = "Verifies programmer XML shell is responsive"
                            )
                        )
                        if (selectedPayload != null && selectedPayload.sizeBytes > 0L) {
                            val sectors = (selectedPayload.sizeBytes + 511L) / 512L
                            steps.add(
                                EmergencyDryRunStep(
                                    stepNumber = stepNum++,
                                    phase = "Path B — QualcommFirehose (XML)",
                                    commandDescription = "Firehose <program SECTOR_SIZE_IN_BYTES=\"512\" num_partition_sectors=\"$sectors\" start_sector=\"0\" /> ('${selectedPayload.displayName}')",
                                    targetOffsetHex = "0x00000000",
                                    lengthBytes = selectedPayload.sizeBytes,
                                    notes = "Streams raw payload in 64 KiB chunks after rawmode=\"true\" ACK"
                                )
                            )
                            totalTransferBytes += selectedPayload.sizeBytes
                        }
                        steps.add(
                            EmergencyDryRunStep(
                                stepNumber = stepNum++,
                                phase = "Path B — QualcommFirehose (XML)",
                                commandDescription = "Firehose <power value=\"reset\" />",
                                targetOffsetHex = null,
                                lengthBytes = 72L,
                                notes = "Reboots phone into UEFI Flash Mode"
                            )
                        )
                    }

                    PathBFlashMode.TEST_PROGRAMMER_RESET -> {
                        steps.add(
                            EmergencyDryRunStep(
                                stepNumber = stepNum++,
                                phase = "Path B — QualcommFirehose (Test/Reset)",
                                commandDescription = "QualcommFirehose.ConnectToProgrammerInTestMode() [0x20C Hello packet: 0x57503730 @ 0x00/0x28/0x208, 0x4445 @ 0x48]",
                                targetOffsetHex = null,
                                lengthBytes = 0x20CL,
                                notes = "Single attempt only (no retries)"
                            )
                        )
                        steps.add(
                            EmergencyDryRunStep(
                                stepNumber = stepNum++,
                                phase = "Path B — QualcommFirehose (Test/Reset)",
                                commandDescription = "QualcommFirehose.Reset() [TX <?xml version=\"1.0\" ?><data><power value=\"reset\"/></data> -> RX response value]",
                                targetOffsetHex = null,
                                lengthBytes = 55L
                            )
                        )
                    }
                }
            }
        }

        val bindingFingerprint = computeBindingFingerprint(
            deviceName = device.deviceName,
            protocolPath = protocolPath,
            effectiveRole = effectiveRole,
            pathAMode = pathAMode,
            pathBMode = pathBMode,
            probedRkhHex = probeResult.rootKeyHashHex,
            selectedLoader = selectedLoader,
            selectedGptFile = selectedGptFile,
            selectedFfuFile = selectedFfuFile,
            selectedProgrammer = selectedProgrammer,
            selectedPayload = selectedPayload
        )

        AppLogger.log("EMERGENCY DRY RUN COMPLETE (0 USB bytes sent): ${steps.size} steps, $totalTransferBytes bytes planned, fingerprint=$bindingFingerprint")

        EmergencyDryRunTicket(
            bindingFingerprint = bindingFingerprint,
            deviceName = device.deviceName,
            vidPid = "${device.vidHex}:${device.pidHex}",
            protocolPath = protocolPath,
            effectiveRole = effectiveRole,
            pathAMode = pathAMode,
            pathBMode = pathBMode,
            probedRkhHex = probeResult.rootKeyHashHex,
            selectedLoader = selectedLoader,
            selectedGptFile = selectedGptFile,
            selectedFfuFile = selectedFfuFile,
            selectedProgrammer = selectedProgrammer,
            selectedPayload = selectedPayload,
            edPayloadSummary = edPayloadSummary,
            ffuWriteEntries = ffuWriteEntries,
            steps = steps,
            totalTransferBytes = totalTransferBytes,
            warnings = warnings,
            createdAtMs = System.currentTimeMillis()
        )
    }

    /**
     * Screen 3: **EMERGENCY FLASH** (invoked inside [com.example.service.FfuFlashForegroundService]
     * with a `PARTIAL_WAKE_LOCK` and `connectedDevice` foreground notification).
     *
     * Rules strictly enforced:
     * - Streams files via SAF `FileChannel` / `InputStream`; never loads whole images into RAM.
     * - ZERO retries and ZERO resends.
     * - Stops immediately on the first error and returns last command hex, last response hex, and byte offset.
     */
    suspend fun executeEmergencyFlash(
        ticket: EmergencyDryRunTicket,
        onProgress: (stage: String, pct: Int, bytesWritten: Long, totalBytes: Long, speedMbps: Double, etaSec: Long?) -> Unit
    ): EmergencyFlashResult = withContext(Dispatchers.IO) {
        val startMs = SystemClock.elapsedRealtime()
        var currentStep = "Initializing Emergency USB session"
        var bytesWritten = 0L
        val totalBytes = ticket.totalTransferBytes.coerceAtLeast(1L)
        var activeSerial: QualcommSerial? = null

        fun emitProgress(stage: String, written: Long) {
            bytesWritten = written
            val elapsedSec = ((SystemClock.elapsedRealtime() - startMs).coerceAtLeast(1L)) / 1000.0
            val speedMbps = (written / (1024.0 * 1024.0)) / elapsedSec
            val pct = ((written * 100L) / totalBytes).toInt().coerceIn(0, 100)
            val remaining = (totalBytes - written).coerceAtLeast(0L)
            val eta = if (speedMbps > 0.001) {
                ((remaining / (1024.0 * 1024.0)) / speedMbps).toLong()
            } else null
            onProgress(stage, pct, written, totalBytes, speedMbps, eta)
        }

        val locked = usbTransport.operationMutex.tryLock()
        if (!locked) {
            return@withContext EmergencyFlashResult(
                succeeded = false,
                protocolPath = ticket.protocolPath,
                summaryMessage = "USB bus is busy with another operation.",
                failedStep = currentStep
            )
        }

        try {
            when (ticket.protocolPath) {
                EmergencyProtocolPath.PATH_A_DOWNLOAD_FLASHER -> {
                    var targetDeviceName = ticket.deviceName

                    // Phase 1: Send V1 loader in Qualcomm_Download mode (unless already in Qualcomm_Flash)
                    if (ticket.effectiveRole == TrackedQualcommRole.QUALCOMM_DOWNLOAD) {
                        val loaderEval = ticket.selectedLoader
                            ?: throw WPinternalsException("Missing loader", "No loader bound to Dry Run ticket.")
                        val loaderPart = loaderEval.partition
                            ?: throw WPinternalsException("Invalid loader", "Loader partition missing from Dry Run ticket.")

                        currentStep = "Path A: Open Qualcomm_Download USB connection"
                        emitProgress(currentStep, 0L)
                        val dloadConn = usbTransport.openConnection(targetDeviceName)
                        val dloadSerial = QualcommSerial(AndroidQualcommBulkPipe(dloadConn), logPackets = true)
                        activeSerial = dloadSerial
                        try {
                            val download = QualcommDownload(dloadSerial)

                            currentStep = "Path A: QualcommDownload.IsAlive()"
                            emitProgress(currentStep, 0L)
                            if (!download.isAlive()) {
                                throw BadConnectionException(
                                    message = "Failed to communicate to Qualcomm Emergency Download mode (IsAlive failed).",
                                    lastCommandHex = dloadSerial.lastCommandHex,
                                    lastResponseHex = dloadSerial.lastResponseHex,
                                    lastOffsetBytes = dloadSerial.lastOffsetBytes
                                )
                            }

                            currentStep = "Path A: QualcommDownload.SendToPhoneMemory(0x2A000000, ${loaderEval.displayName})"
                            emitProgress(currentStep, 0L)
                            // Stream loader bytes via ByteArrayInputStream (loader <= 512 KiB max)
                            download.sendToPhoneMemory(
                                address = 0x2A000000u,
                                data = ByteArrayInputStream(loaderPart.binary),
                                streamAvailableLength = loaderPart.binary.size.toLong()
                            ) { sent, _ ->
                                emitProgress("Sending loader ${loaderEval.displayName}...", sent)
                            }

                            currentStep = "Path A: QualcommDownload.StartBootloader(0x2A000000)"
                            emitProgress(currentStep, loaderPart.binary.size.toLong())
                            download.startBootloader(0x2A000000u)
                            AppLogger.log("Loader sent and started at 0x2A000000")
                        } finally {
                            dloadSerial.close()
                        }

                        // Transition tracked state -> Qualcomm_Flash & wait for phone re-enumeration
                        _trackedRole.value = TrackedQualcommRole.QUALCOMM_FLASH
                        currentStep = "Path A: Waiting for phone to re-enumerate in Qualcomm_Flash mode"
                        emitProgress(currentStep, loaderPart.binary.size.toLong())
                        val arrived = usbTransport.waitForArrival(
                            timeoutMs = 25000L,
                            previousDeviceName = targetDeviceName,
                            previousProductId = PID_9008
                        ) ?: throw BadConnectionException(
                            message = "Phone did not reappear in Qualcomm_Flash mode within 25s after StartBootloader(0x2A000000).",
                            lastCommandHex = activeSerial.lastCommandHex,
                            lastResponseHex = activeSerial.lastResponseHex,
                            lastOffsetBytes = 0x2A000000L
                        )
                        targetDeviceName = arrived.deviceName
                        AppLogger.log("Phone reappeared for Qualcomm_Flash: ${arrived.deviceName} (${arrived.vidHex}:${arrived.pidHex})")
                    }

                    // Phase 2: QualcommFlasher (ARMPRG)
                    currentStep = "Path A: Open Qualcomm_Flash USB connection"
                    val baseBytes = bytesWritten
                    val flashConn = usbTransport.openConnection(targetDeviceName)
                    val flashSerial = QualcommSerial(AndroidQualcommBulkPipe(flashConn), logPackets = true)
                    // Verbatim from TestCode.RecoverBadGPT line 128 & LumiaUnlockBootloaderViewModel line 771
                    // TODO(UNVERIFIED): C# sets EncodeCommands = false while leaving DecodeResponses = true.
                    flashSerial.encodeCommands = false
                    activeSerial = flashSerial

                    flashSerial.use { serial ->
                        val flasher = QualcommFlasher(serial)

                        currentStep = "Path A: QualcommFlasher.Hello()"
                        emitProgress(currentStep, bytesWritten)
                        flasher.hello()

                        currentStep = "Path A: QualcommFlasher.SetSecurityMode(0)"
                        emitProgress(currentStep, bytesWritten)
                        flasher.setSecurityMode(0)

                        currentStep = "Path A: QualcommFlasher.OpenPartition(0x21)"
                        emitProgress(currentStep, bytesWritten)
                        flasher.openPartition(0x21)
                        AppLogger.log("Partition 0x21 opened.")

                        var writtenInFlasher = 0L
                        when (ticket.pathAMode) {
                            PathAFlashMode.RECOVER_GPT -> {
                                val gptFile = ticket.selectedGptFile
                                    ?: throw WPinternalsException("Missing GPT", "No GPT file bound to ticket.")
                                currentStep = "Path A: QualcommFlasher.Flash(0x00000200, ${gptFile.displayName}, 0x41FF)"
                                AppLogger.log("Flash GPT at 0x00000200 (length 0x41FF)")
                                val gptStream: InputStream = context.contentResolver.openInputStream(Uri.parse(gptFile.uriString))
                                    ?: throw WPinternalsException("GPT Open Error", "Could not open ${gptFile.displayName}")
                                gptStream.use { stream ->
                                    flasher.flash(
                                        startInBytes = 0x200u,
                                        data = stream,
                                        streamAvailableLength = gptFile.sizeBytes,
                                        lengthInBytes = 0x41FFu
                                    ) { _, deltaBytes, offset ->
                                        writtenInFlasher += deltaBytes
                                        emitProgress("Flashing GPT @ 0x${offset.toString(16).uppercase()}", baseBytes + writtenInFlasher)
                                    }
                                }
                            }

                            PathAFlashMode.FLASH_BOOTLOADER_FROM_FFU -> {
                                val ffu = ticket.selectedFfuFile
                                    ?: throw WPinternalsException("Missing FFU", "No FFU file bound to ticket.")
                                val ffuUri = Uri.parse(ffu.uriString)
                                for (entry in ticket.ffuWriteEntries) {
                                    val offHex = "0x${entry.targetOffsetBytes.toString(16).uppercase().padStart(8, '0')}"
                                    currentStep = "Path A: Flash ${entry.name} @ $offHex (${entry.lengthBytes} B)"
                                    AppLogger.log("Flash ${entry.name} at $offHex (${entry.lengthBytes} bytes)")
                                    FfuEmergencyReader.withPartitionStream(
                                        contentResolver = context.contentResolver,
                                        ffuUri = ffuUri,
                                        ffu = ffu,
                                        startSector = entry.sourceStartSector,
                                        byteLength = entry.lengthBytes.toLong() and 0xFFFFFFFFL
                                    ) { partStream ->
                                        flasher.flash(
                                            startInBytes = entry.targetOffsetBytes,
                                            data = partStream,
                                            streamAvailableLength = entry.lengthBytes.toLong() and 0xFFFFFFFFL,
                                            lengthInBytes = entry.lengthBytes
                                        ) { _, deltaBytes, offset ->
                                            writtenInFlasher += deltaBytes
                                            emitProgress("Flashing ${entry.name} @ 0x${offset.toString(16).uppercase()}", baseBytes + writtenInFlasher)
                                        }
                                    }
                                }
                            }
                        }

                        currentStep = "Path A: QualcommFlasher.ClosePartition()"
                        emitProgress(currentStep, totalBytes)
                        flasher.closePartition()
                        AppLogger.log("Partition closed. Flashing ready. Rebooting.")

                        currentStep = "Path A: QualcommFlasher.Reboot()"
                        emitProgress(currentStep, totalBytes)
                        flasher.reboot()
                        _trackedRole.value = TrackedQualcommRole.UNKNOWN
                    }
                }

                EmergencyProtocolPath.PATH_B_SAHARA_FIREHOSE -> {
                    val prog = ticket.selectedProgrammer
                        ?: throw WPinternalsException("Missing Programmer", "No Sahara programmer bound to ticket.")

                    currentStep = "Path B: Open Qualcomm 9008 USB connection"
                    emitProgress(currentStep, 0L)
                    val conn = usbTransport.openConnection(ticket.deviceName)
                    val serial = QualcommSerial(AndroidQualcommBulkPipe(conn), logPackets = true)
                    activeSerial = serial

                    serial.use { s ->
                        val sahara = QualcommSahara(s)
                        val firehose = QualcommFirehose(s)

                        currentStep = "Path B: QualcommSahara.LoadProgrammer(${prog.displayName})"
                        emitProgress(currentStep, 0L)
                        val progUri = Uri.parse(prog.uriString)
                        val progPfd: ParcelFileDescriptor = context.contentResolver.openFileDescriptor(progUri, "r")
                            ?: throw WPinternalsException("Programmer Open Error", "Unable to open ${prog.displayName}")
                        val loaded = progPfd.use { descriptor ->
                            FileInputStream(descriptor.fileDescriptor).use { fis ->
                                sahara.loadProgrammer(
                                    programmerName = prog.displayName,
                                    programmerChannel = fis.channel,
                                    programmerSizeBytes = fis.channel.size()
                                ) { sent, _ ->
                                    emitProgress("Sahara loading ${prog.displayName}...", sent)
                                }
                            }
                        }
                        if (!loaded) {
                            throw BadConnectionException(
                                message = "Sahara LoadProgrammer failed.",
                                lastCommandHex = s.lastCommandHex,
                                lastResponseHex = s.lastResponseHex,
                                lastOffsetBytes = s.lastOffsetBytes
                            )
                        }

                        val afterProgBytes = bytesWritten
                        when (ticket.pathBMode) {
                            PathBFlashMode.SEND_ED_PAYLOAD -> {
                                val payload = ticket.selectedPayload
                                    ?: throw WPinternalsException("Missing Payload", "No .edp payload bound to ticket.")
                                currentStep = "Path B: QualcommFirehose.SendEdPayload(${payload.displayName})"
                                emitProgress(currentStep, afterProgBytes)
                                val payloadPfd = context.contentResolver.openFileDescriptor(Uri.parse(payload.uriString), "r")
                                    ?: throw WPinternalsException("Payload Open Error", "Unable to open ${payload.displayName}")
                                val ok = payloadPfd.use { descriptor ->
                                    FileInputStream(descriptor.fileDescriptor).use { fis ->
                                        firehose.sendEdPayload(
                                            payloadChannel = fis.channel,
                                            payloadSize = fis.channel.size()
                                        ) { sent, _, cmdName ->
                                            currentStep = "Path B: Firehose $cmdName"
                                            emitProgress("Firehose: $cmdName", (afterProgBytes + sent).coerceAtMost(totalBytes))
                                        }
                                    }
                                }
                                if (!ok) {
                                    throw BadConnectionException(
                                        message = "Firehose SendEdPayload failed at $currentStep.",
                                        lastCommandHex = s.lastCommandHex,
                                        lastResponseHex = s.lastResponseHex,
                                        lastOffsetBytes = s.lastOffsetBytes
                                    )
                                }
                            }

                            PathBFlashMode.FIREHOSE_XML_CONFIGURE_PROGRAM_RESET -> {
                                Thread.sleep(600L)
                                currentStep = "Path B: Firehose <configure>"
                                emitProgress(currentStep, afterProgBytes)
                                val cfgResp = firehose.sendConfigure(memoryName = "eMMC")
                                if (!cfgResp.ack) {
                                    throw BadConnectionException(
                                        message = "Firehose <configure> returned NAK.",
                                        lastCommandHex = s.lastCommandHex,
                                        lastResponseHex = s.lastResponseHex,
                                        lastOffsetBytes = s.lastOffsetBytes
                                    )
                                }

                                currentStep = "Path B: Firehose <nop />"
                                emitProgress(currentStep, afterProgBytes)
                                val nopResp = firehose.sendNop()
                                if (!nopResp.ack) {
                                    throw BadConnectionException(
                                        message = "Firehose <nop /> returned NAK.",
                                        lastCommandHex = s.lastCommandHex,
                                        lastResponseHex = s.lastResponseHex,
                                        lastOffsetBytes = s.lastOffsetBytes
                                    )
                                }

                                val payload = ticket.selectedPayload
                                if (payload != null && payload.sizeBytes > 0L) {
                                    val sectors = (payload.sizeBytes + 511L) / 512L
                                    currentStep = "Path B: Firehose <program> ${payload.displayName}"
                                    emitProgress(currentStep, afterProgBytes)
                                    val payloadStream = context.contentResolver.openInputStream(Uri.parse(payload.uriString))
                                        ?: throw WPinternalsException("Payload Open Error", "Unable to open ${payload.displayName}")
                                    payloadStream.use { stream ->
                                        val progResp = firehose.sendProgram(
                                            sectorSizeInBytes = 512,
                                            numPartitionSectors = sectors,
                                            startSector = "0",
                                            physicalPartitionNumber = 0,
                                            dataStream = stream,
                                            dataLengthBytes = payload.sizeBytes
                                        ) { sent, _ ->
                                            emitProgress(
                                                "Firehose <program> ${payload.displayName}...",
                                                (afterProgBytes + sent).coerceAtMost(totalBytes)
                                            )
                                        }
                                        if (!progResp.ack) {
                                            throw BadConnectionException(
                                                message = "Firehose <program> returned NAK for ${payload.displayName}.",
                                                lastCommandHex = s.lastCommandHex,
                                                lastResponseHex = s.lastResponseHex,
                                                lastOffsetBytes = s.lastOffsetBytes
                                            )
                                        }
                                    }
                                }

                                currentStep = "Path B: Firehose <power value=\"reset\" />"
                                emitProgress(currentStep, totalBytes)
                                firehose.sendPowerReset()
                            }

                            PathBFlashMode.TEST_PROGRAMMER_RESET -> {
                                currentStep = "Path B: QualcommFirehose.Reset()"
                                emitProgress(currentStep, afterProgBytes)
                                val resetOk = firehose.reset()
                                if (!resetOk) {
                                    throw BadConnectionException(
                                        message = "Firehose Reset (ConnectToProgrammerInTestMode / power reset) failed.",
                                        lastCommandHex = s.lastCommandHex,
                                        lastResponseHex = s.lastResponseHex,
                                        lastOffsetBytes = s.lastOffsetBytes
                                    )
                                }
                            }
                        }
                        _trackedRole.value = TrackedQualcommRole.UNKNOWN
                    }
                }
            }

            val elapsedMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(1L)
            val avgMbps = (bytesWritten / (1024.0 * 1024.0)) / (elapsedMs / 1000.0)
            emitProgress("Emergency Flash Complete", totalBytes)
            EmergencyFlashResult(
                succeeded = true,
                protocolPath = ticket.protocolPath,
                summaryMessage = "Emergency flash completed cleanly (${"%.2f".format(avgMbps)} MB/s).",
                bytesWritten = bytesWritten,
                totalBytes = totalBytes,
                averageSpeedMbps = avgMbps,
                elapsedMs = elapsedMs
            )
        } catch (ex: Exception) {
            val elapsedMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(1L)
            val avgMbps = (bytesWritten / (1024.0 * 1024.0)) / (elapsedMs / 1000.0)
            val lastCmd = when (ex) {
                is BadConnectionException -> ex.lastCommandHex
                is BadMessageException -> ex.lastCommandHex
                is WPinternalsException -> ex.lastCommandHex
                else -> null
            } ?: activeSerial?.lastCommandHex
            val lastRx = when (ex) {
                is BadConnectionException -> ex.lastResponseHex
                is BadMessageException -> ex.lastResponseHex
                is WPinternalsException -> ex.lastResponseHex
                else -> null
            } ?: activeSerial?.lastResponseHex
            val lastOff = when (ex) {
                is BadConnectionException -> ex.lastOffsetBytes
                is BadMessageException -> ex.lastOffsetBytes
                else -> null
            } ?: activeSerial?.lastOffsetBytes

            AppLogger.log("EMERGENCY FLASH STOPPED AT FIRST ERROR ($currentStep): ${ex.message}")
            AppLogger.log("  Last TX: ${lastCmd ?: "n/a"}")
            AppLogger.log("  Last RX: ${lastRx ?: "n/a"}")
            AppLogger.log("  Offset : ${lastOff?.let { "0x${it.toString(16).uppercase()}" } ?: "n/a"}")

            EmergencyFlashResult(
                succeeded = false,
                protocolPath = ticket.protocolPath,
                summaryMessage = ex.message ?: ex.javaClass.simpleName,
                failedStep = currentStep,
                lastCommandHex = lastCmd,
                lastResponseHex = lastRx,
                lastOffsetBytes = lastOff,
                bytesWritten = bytesWritten,
                totalBytes = totalBytes,
                averageSpeedMbps = avgMbps,
                elapsedMs = elapsedMs
            )
        } finally {
            usbTransport.operationMutex.unlock()
        }
    }

    companion object {
        const val QUALCOMM_VID = 0x05C6
        const val PID_9008 = 0x9008
        const val PID_9006 = 0x9006
    }
}
