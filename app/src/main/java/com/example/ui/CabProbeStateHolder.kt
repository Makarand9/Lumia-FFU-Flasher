package com.example.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import com.example.mtp.CabPackageItem
import com.example.mtp.CabPushProgress
import com.example.mtp.CabUpdateResult
import com.example.mtp.MtpDuScanner
import com.example.mtp.MtpDuUpdater
import com.example.mtp.MtpScanSummary
import com.example.usb.AndroidUsbTransport
import com.example.util.AppLogger
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class CabProbeUiState(
    val isScanning: Boolean = false,
    val isCleaning: Boolean = false,
    val isPushing: Boolean = false,
    val isLoadingPackages: Boolean = false,
    val selectedPackages: List<CabPackageItem> = emptyList(),
    val packageSourceLabel: String? = null,
    val packageError: String? = null,
    val pushProgress: CabPushProgress? = null,
    val lastSummary: MtpScanSummary? = null,
    val lastUpdateResult: CabUpdateResult? = null,
    val logLines: List<String> = emptyList()
) {
    val isBusy: Boolean
        get() = isScanning || isCleaning || isPushing

    val totalSelectedBytes: Long
        get() = selectedPackages.sumOf { it.sizeBytes.coerceAtLeast(0L) }

    val fullLogText: String
        get() = logLines.joinToString(separator = "\n")
}

/**
 * State holder for the "Lumia CAB Updater (Android iutool)" screen, owned by [FlasherViewModel].
 * Supports:
 * 1. Read-Only MTP 1.1 Device Service Probe via [MtpDuScanner]
 * 2. Clean Staging (`0x9412`) via [MtpDuUpdater]
 * 3. Streaming `.cab`/`.spkg` push (`0x9413` with USB ZLP rule) + Start Update (`0x9411`)
 *    from SAF Folder, Multiple Files, or `.zip` packages.
 */
class CabProbeStateHolder(
    private val application: Application,
    private val scope: CoroutineScope,
    private val usbTransport: AndroidUsbTransport
) {
    private val _uiState = MutableStateFlow(CabProbeUiState())
    val uiState: StateFlow<CabProbeUiState> = _uiState.asStateFlow()

    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private val scanner = MtpDuScanner(
        context = application.applicationContext,
        requestUsbPermission = { device ->
            usbTransport.requestPermission(device.deviceName)
        }
    )

    private val updater = MtpDuUpdater(
        context = application.applicationContext,
        requestUsbPermission = { device ->
            usbTransport.requestPermission(device.deviceName)
        }
    )

    /**
     * Step 1: Read-Only MTP 1.1 Device Service Probe (intact original scanner flow).
     */
    fun scanLumiaMtpServices(preferredDeviceName: String? = null) {
        if (_uiState.value.isBusy) return

        _uiState.value = _uiState.value.copy(
            isScanning = true,
            lastSummary = null,
            lastUpdateResult = null,
            logLines = _uiState.value.logLines + listOf("[${nowStamp()}] Starting read-only MTP 1.1 Device Service probe...")
        )

        scope.launch {
            val summary = withContext(Dispatchers.IO) {
                usbTransport.operationMutex.withLock {
                    usbTransport.refreshDevices()
                    scanner.scanLumiaMtpServices(preferredDeviceName = preferredDeviceName) { rawMessage ->
                        appendLogBlock(rawMessage)
                    }
                }
            }
            _uiState.value = _uiState.value.copy(
                isScanning = false,
                lastSummary = summary
            )
        }
    }

    /**
     * Step 2: Clean Staging (`0x9412`).
     */
    fun runCleanStaging(preferredDeviceName: String? = null) {
        if (_uiState.value.isBusy) return

        _uiState.value = _uiState.value.copy(
            isCleaning = true,
            lastUpdateResult = null,
            logLines = _uiState.value.logLines + listOf("[${nowStamp()}] Starting Clean Staging (0x9412)...")
        )

        scope.launch {
            val result = withContext(Dispatchers.IO) {
                usbTransport.operationMutex.withLock {
                    usbTransport.refreshDevices()
                    updater.runCleanStaging(preferredDeviceName = preferredDeviceName) { msg ->
                        appendLogBlock(msg)
                    }
                }
            }
            _uiState.value = _uiState.value.copy(
                isCleaning = false,
                lastUpdateResult = result
            )
        }
    }

    /**
     * Step 3: Push selected `.cab`/`.spkg` packages (`0x9413` with ZLP rule) & Start Update (`0x9411`).
     */
    fun pushCabsAndStartUpdate(preferredDeviceName: String? = null) {
        val current = _uiState.value
        if (current.isBusy || current.selectedPackages.isEmpty()) return

        val packages = current.selectedPackages
        _uiState.value = current.copy(
            isPushing = true,
            lastUpdateResult = null,
            pushProgress = CabPushProgress(
                fileIndex = 0,
                totalFiles = packages.size,
                overallTotalBytes = current.totalSelectedBytes,
                stageLabel = "Connecting to Lumia MTP 1.1 interface..."
            ),
            logLines = current.logLines + listOf(
                "[${nowStamp()}] Starting CAB Update: ${packages.size} file(s), " +
                    "${"%.2f".format(current.totalSelectedBytes / (1024.0 * 1024.0))} MB total"
            )
        )

        scope.launch {
            val result = withContext(Dispatchers.IO) {
                usbTransport.operationMutex.withLock {
                    usbTransport.refreshDevices()
                    updater.pushCabsAndStartUpdate(
                        packages = packages,
                        preferredDeviceName = preferredDeviceName,
                        onLog = { msg -> appendLogBlock(msg) },
                        onProgress = { progress ->
                            _uiState.value = _uiState.value.copy(pushProgress = progress)
                        }
                    )
                }
            }
            _uiState.value = _uiState.value.copy(
                isPushing = false,
                lastUpdateResult = result
            )
        }
    }

    fun cancelActivePush() {
        if (_uiState.value.isPushing) {
            updater.cancel()
            appendLogBlock("Cancel requested — stopping cleanly after current transfer chunk.")
        }
    }

    fun onCabFolderPicked(treeUri: Uri) {
        takeReadPermission(listOf(treeUri))
        _uiState.value = _uiState.value.copy(isLoadingPackages = true, packageError = null)
        scope.launch {
            try {
                val items = withContext(Dispatchers.IO) {
                    MtpDuUpdater.scanFolderForCabPackages(application.applicationContext, treeUri)
                }
                if (items.isEmpty()) {
                    _uiState.value = _uiState.value.copy(
                        isLoadingPackages = false,
                        packageError = "No .cab or .spkg files found in the selected folder."
                    )
                } else {
                    appendLogBlock("Selected folder: ${items.size} .cab/.spkg package(s) (${formatMb(items.sumOf { it.sizeBytes })} MB)")
                    _uiState.value = _uiState.value.copy(
                        isLoadingPackages = false,
                        selectedPackages = items,
                        packageSourceLabel = "Folder (${items.size} packages)",
                        packageError = null,
                        lastUpdateResult = null
                    )
                }
            } catch (ex: Exception) {
                AppLogger.logException(ex, "Failed scanning CAB folder")
                _uiState.value = _uiState.value.copy(
                    isLoadingPackages = false,
                    packageError = "Folder scan failed: ${ex.message}"
                )
            }
        }
    }

    fun onCabFilesPicked(uris: List<Uri>) {
        if (uris.isEmpty()) return
        takeReadPermission(uris)
        _uiState.value = _uiState.value.copy(isLoadingPackages = true, packageError = null)
        scope.launch {
            try {
                val items = withContext(Dispatchers.IO) {
                    MtpDuUpdater.resolvePickedCabUris(application.applicationContext, uris)
                }
                if (items.isEmpty()) {
                    _uiState.value = _uiState.value.copy(
                        isLoadingPackages = false,
                        packageError = "None of the selected files were .cab or .spkg packages."
                    )
                } else {
                    appendLogBlock("Selected ${items.size} file(s) (${formatMb(items.sumOf { it.sizeBytes })} MB)")
                    _uiState.value = _uiState.value.copy(
                        isLoadingPackages = false,
                        selectedPackages = items,
                        packageSourceLabel = "Picked Files (${items.size} packages)",
                        packageError = null,
                        lastUpdateResult = null
                    )
                }
            } catch (ex: Exception) {
                AppLogger.logException(ex, "Failed inspecting picked CAB files")
                _uiState.value = _uiState.value.copy(
                    isLoadingPackages = false,
                    packageError = "File selection failed: ${ex.message}"
                )
            }
        }
    }

    fun onCabZipPicked(zipUri: Uri) {
        takeReadPermission(listOf(zipUri))
        _uiState.value = _uiState.value.copy(isLoadingPackages = true, packageError = null)
        scope.launch {
            try {
                val items = withContext(Dispatchers.IO) {
                    MtpDuUpdater.indexZipForCabPackages(application.applicationContext, zipUri)
                }
                if (items.isEmpty()) {
                    _uiState.value = _uiState.value.copy(
                        isLoadingPackages = false,
                        packageError = "No .cab or .spkg entries found inside the selected .zip archive."
                    )
                } else {
                    appendLogBlock("Indexed ZIP archive: ${items.size} .cab/.spkg entry(ies) (${formatMb(items.sumOf { it.sizeBytes })} MB) — streams 1 file at a time via cacheDir")
                    _uiState.value = _uiState.value.copy(
                        isLoadingPackages = false,
                        selectedPackages = items,
                        packageSourceLabel = "ZIP Package (${items.size} entries)",
                        packageError = null,
                        lastUpdateResult = null
                    )
                }
            } catch (ex: Exception) {
                AppLogger.logException(ex, "Failed indexing CAB ZIP")
                _uiState.value = _uiState.value.copy(
                    isLoadingPackages = false,
                    packageError = "ZIP read failed: ${ex.message}"
                )
            }
        }
    }

    fun clearSelectedPackages() {
        if (_uiState.value.isBusy) return
        _uiState.value = _uiState.value.copy(
            selectedPackages = emptyList(),
            packageSourceLabel = null,
            packageError = null,
            pushProgress = null
        )
    }

    fun clearLog() {
        if (_uiState.value.isBusy) return
        _uiState.value = _uiState.value.copy(logLines = emptyList())
    }

    private fun takeReadPermission(uris: List<Uri>) {
        uris.forEach { uri ->
            try {
                application.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: SecurityException) {
            }
        }
    }

    private fun appendLogBlock(message: String) {
        val stamp = nowStamp()
        val splitLines = message.split('\n')
        val formatted = if (splitLines.size == 1 && message.isEmpty()) {
            listOf("")
        } else {
            splitLines.mapIndexed { idx, line ->
                if (idx == 0) "[$stamp] $line" else "               $line"
            }
        }
        AppLogger.log("[MTP-CAB] $message")
        synchronized(this) {
            val updated = (_uiState.value.logLines + formatted).takeLast(2000)
            _uiState.value = _uiState.value.copy(logLines = updated)
        }
    }

    private fun nowStamp(): String = synchronized(timeFormat) { timeFormat.format(Date()) }

    private fun formatMb(bytes: Long): String = "%.2f".format(bytes / (1024.0 * 1024.0))
}
