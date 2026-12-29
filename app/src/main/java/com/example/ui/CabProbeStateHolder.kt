package com.example.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import com.example.mtp.CabBuildOption
import com.example.mtp.CabDownloadFilter
import com.example.mtp.CabDownloadProgress
import com.example.mtp.CabDownloadResult
import com.example.mtp.CabPackDownloader
import com.example.mtp.CabPackageItem
import com.example.mtp.CabPackageSourceType
import com.example.mtp.CabPushProgress
import com.example.mtp.CabUpdateResult
import com.example.mtp.DownloadedCabPackInfo
import com.example.mtp.DuLogsResult
import com.example.mtp.LocalCabFilter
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

private val defaultBuildOptions: List<CabBuildOption> =
    CabPackDownloader.buildOptionsFromFileNames(CabPackDownloader.DEFAULT_KNOWN_BUILD_FILES)

data class CabProbeUiState(
    val isScanning: Boolean = false,
    val isCleaning: Boolean = false,
    val isPushing: Boolean = false,
    val isReadingDuLogs: Boolean = false,
    val isLoadingPackages: Boolean = false,
    val selectedPackages: List<CabPackageItem> = emptyList(),
    val unfilteredLocalPackages: List<CabPackageItem> = emptyList(),
    val localFilterApplied: Boolean = false,
    val localFilterExcludedCount: Int = 0,
    val isFilteringLocalPackages: Boolean = false,
    val packageSourceLabel: String? = null,
    val packageError: String? = null,
    val pushProgress: CabPushProgress? = null,
    val lastSummary: MtpScanSummary? = null,
    val lastUpdateResult: CabUpdateResult? = null,
    val lastDuLogsResult: DuLogsResult? = null,
    val duLogsTriggeredFromPriority2: Boolean = false,
    val logLines: List<String> = emptyList(),
    // Universal Online CAB Pack Downloader state (Priority 1 Auto-Match + Priority 3 Manual Fallback)
    val availableBuilds: List<CabBuildOption> = defaultBuildOptions,
    val isLoadingBuilds: Boolean = false,
    val buildsLoadedFromGithub: Boolean = false,
    val selectedBuild: CabBuildOption = defaultBuildOptions.first(),
    val selectedResolution: String = "All",
    val selectedSoc: String = "All",
    val selectedLanguages: Set<String> = setOf("en-us"),
    val isDownloadingPack: Boolean = false,
    val isAutoMatchDownload: Boolean = false,
    val downloadProgress: CabDownloadProgress? = null,
    val lastDownloadResult: CabDownloadResult? = null,
    val downloadedPacks: List<DownloadedCabPackInfo> = emptyList()
) {
    val isBusy: Boolean
        get() = isScanning || isCleaning || isPushing || isReadingDuLogs || isDownloadingPack || isFilteringLocalPackages

    val totalSelectedBytes: Long
        get() = selectedPackages.sumOf { it.sizeBytes.coerceAtLeast(0L) }

    val totalDownloadedPacksBytes: Long
        get() = downloadedPacks.sumOf { it.totalBytes }

    val fullLogText: String
        get() = logLines.joinToString(separator = "\n")
}

/**
 * State holder for the "Lumia CAB Updater (Android iutool)" screen, owned by [FlasherViewModel].
 * Supports:
 * 1. Read-Only MTP 1.1 Device Service Probe via [MtpDuScanner]
 * 2. Clean Staging (`0x9412`) via [MtpDuUpdater]
 * 3. Streaming `.cab`/`.spkg` push (`0x9413` with USB ZLP rule) + Start Update (`0x9411`)
 *    from SAF Folder, Multiple Files, `.zip` packages, or Universal Online CAB Packs.
 * 4. Universal Online CAB Pack Downloader via [CabPackDownloader] (`fadilfadz01/Universal_Updater`).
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

    private val packDownloader = CabPackDownloader()

    init {
        refreshDownloadedPacks()
        fetchOnlineBuilds(silent = true)
    }

    /**
     * Queries GitHub (`fadilfadz01/Universal_Updater`) for available W10M build lists,
     * falling back gracefully to built-in known builds if offline or rate-limited.
     */
    fun fetchOnlineBuilds(silent: Boolean = false) {
        if (_uiState.value.isLoadingBuilds || _uiState.value.isDownloadingPack) return
        _uiState.value = _uiState.value.copy(isLoadingBuilds = true)
        scope.launch {
            val (builds, fromGithub) = withContext(Dispatchers.IO) {
                packDownloader.fetchAvailableBuilds { msg ->
                    if (!silent) appendLogBlock(msg) else AppLogger.log("[CAB-DL] $msg")
                }
            }
            val currentBuildId = _uiState.value.selectedBuild.buildId
            val nextSelected = builds.firstOrNull { it.buildId == currentBuildId } ?: builds.first()
            _uiState.value = _uiState.value.copy(
                availableBuilds = builds,
                selectedBuild = nextSelected,
                isLoadingBuilds = false,
                buildsLoadedFromGithub = fromGithub
            )
        }
    }

    fun selectBuild(build: CabBuildOption) {
        if (_uiState.value.isDownloadingPack) return
        _uiState.value = _uiState.value.copy(selectedBuild = build)
    }

    fun selectResolution(resolutionId: String) {
        if (_uiState.value.isDownloadingPack) return
        _uiState.value = _uiState.value.copy(selectedResolution = resolutionId)
    }

    fun selectSoc(socId: String) {
        if (_uiState.value.isDownloadingPack) return
        _uiState.value = _uiState.value.copy(selectedSoc = socId)
    }

    fun toggleLanguage(langCode: String) {
        if (_uiState.value.isDownloadingPack) return
        val normalized = langCode.lowercase(Locale.US)
        val current = _uiState.value.selectedLanguages
        val updated = if (normalized in current) {
            // Keep at least one language selected so user doesn't accidentally clear all
            if (current.size > 1) current - normalized else current
        } else {
            current + normalized
        }
        _uiState.value = _uiState.value.copy(selectedLanguages = updated)
    }

    /**
     * Priority 1 (Recommended): Sends MTP `0x9410` (`getdulogs`, `param1=1`), saves `DeviceLog.cab`
     * to `cacheDir`, extracts `InstalledPackages.txt` (NONE or MSZIP), and stores the phone's
     * exact column-1 package names so the user can auto-match & download exact CABs.
     */
    fun readPhonePackagesViaGetDuLogs(preferredDeviceName: String? = null) {
        val current = _uiState.value
        if (current.isBusy) return

        _uiState.value = current.copy(
            isReadingDuLogs = true,
            lastDuLogsResult = null,
            duLogsTriggeredFromPriority2 = false,
            logLines = current.logLines + listOf(
                "[${nowStamp()}] Priority 1: Reading installed phone packages via getdulogs (0x9410)..."
            )
        )

        scope.launch {
            val result = withContext(Dispatchers.IO) {
                usbTransport.operationMutex.withLock {
                    usbTransport.refreshDevices()
                    updater.fetchDuLogs0x9410(
                        cacheDir = application.cacheDir,
                        preferredDeviceName = preferredDeviceName,
                        onLog = { msg -> appendLogBlock(msg) }
                    )
                }
            }
            _uiState.value = _uiState.value.copy(
                isReadingDuLogs = false,
                lastDuLogsResult = result
            )
        }
    }

    /**
     * Priority 1 (Recommended): Matches the phone's `InstalledPackages.txt` package list
     * against the selected build in `fadilfadz01/Universal_Updater`, downloads the exact
     * matched CABs (+ core manifests) with 3-retry resilience + HTTP 404 skipping, and
     * auto-loads them into the CAB push queue.
     */
    fun startAutoMatchedPackDownload() {
        val current = _uiState.value
        val installedPackages = current.lastDuLogsResult?.installedPackageNames.orEmpty()
        if (current.isBusy || installedPackages.isEmpty()) return

        val build = current.selectedBuild
        _uiState.value = current.copy(
            isDownloadingPack = true,
            isAutoMatchDownload = true,
            lastDownloadResult = null,
            packageError = null,
            downloadProgress = CabDownloadProgress(
                stageLabel = "Matching ${installedPackages.size} phone packages against build ${build.buildId}..."
            ),
            logLines = current.logLines + listOf(
                "[${nowStamp()}] Priority 1 Auto-Match Download: Build=${build.buildId}, " +
                    "${installedPackages.size} installed phone package(s)"
            )
        )

        scope.launch {
            val result = withContext(Dispatchers.IO) {
                packDownloader.downloadMatchedCabPack(
                    baseFilesDir = application.filesDir,
                    build = build,
                    installedPackageNames = installedPackages,
                    onLog = { msg -> appendLogBlock(msg) },
                    onProgress = { prog ->
                        _uiState.value = _uiState.value.copy(downloadProgress = prog)
                    }
                )
            }
            val packs = withContext(Dispatchers.IO) {
                CabPackDownloader.listDownloadedPacks(application.filesDir)
            }

            _uiState.value = if (result.succeeded && result.packages.isNotEmpty()) {
                _uiState.value.copy(
                    isDownloadingPack = false,
                    isAutoMatchDownload = false,
                    lastDownloadResult = result,
                    downloadedPacks = packs,
                    selectedPackages = result.packages,
                    unfilteredLocalPackages = emptyList(),
                    localFilterApplied = false,
                    localFilterExcludedCount = 0,
                    packageSourceLabel = "Auto-Matched (${build.buildId} • getdulogs 0x9410)",
                    packageError = null,
                    lastUpdateResult = null
                )
            } else {
                _uiState.value.copy(
                    isDownloadingPack = false,
                    isAutoMatchDownload = false,
                    lastDownloadResult = result,
                    downloadedPacks = packs
                )
            }
        }
    }

    /**
     * Priority 3 (Manual Filter Fallback): Downloads the filtered CAB pack from Windows Update CDN
     * into `filesDir/cab_packs/<build>_<res>_<soc>/`, skipping already-downloaded valid files,
     * and auto-loads the resulting folder directly into [CabProbeUiState.selectedPackages].
     */
    fun startOnlinePackDownload() {
        val current = _uiState.value
        if (current.isBusy) return

        val filter = CabDownloadFilter(
            build = current.selectedBuild,
            resolutionId = current.selectedResolution,
            socId = current.selectedSoc,
            languages = current.selectedLanguages
        )

        _uiState.value = current.copy(
            isDownloadingPack = true,
            isAutoMatchDownload = false,
            lastDownloadResult = null,
            packageError = null,
            downloadProgress = CabDownloadProgress(
                stageLabel = "Fetching ${filter.build.buildId} URL list from GitHub..."
            ),
            logLines = current.logLines + listOf(
                "[${nowStamp()}] Priority 3 Manual Online CAB Pack download: " +
                    "Build=${filter.build.buildId}, Res=${filter.resolutionId}, SoC=${filter.socId}, " +
                    "Langs=${filter.languages.sorted().joinToString(",")}"
            )
        )

        scope.launch {
            val result = withContext(Dispatchers.IO) {
                packDownloader.downloadCabPack(
                    baseFilesDir = application.filesDir,
                    filter = filter,
                    onLog = { msg -> appendLogBlock(msg) },
                    onProgress = { prog ->
                        _uiState.value = _uiState.value.copy(downloadProgress = prog)
                    }
                )
            }
            val packs = withContext(Dispatchers.IO) {
                CabPackDownloader.listDownloadedPacks(application.filesDir)
            }

            _uiState.value = if (result.succeeded && result.packages.isNotEmpty()) {
                _uiState.value.copy(
                    isDownloadingPack = false,
                    isAutoMatchDownload = false,
                    lastDownloadResult = result,
                    downloadedPacks = packs,
                    selectedPackages = result.packages,
                    unfilteredLocalPackages = emptyList(),
                    localFilterApplied = false,
                    localFilterExcludedCount = 0,
                    packageSourceLabel = "Online Pack (${filter.build.buildId} • ${filter.resolutionId} • ${filter.socId})",
                    packageError = null,
                    lastUpdateResult = null
                )
            } else {
                _uiState.value.copy(
                    isDownloadingPack = false,
                    isAutoMatchDownload = false,
                    lastDownloadResult = result,
                    downloadedPacks = packs
                )
            }
        }
    }

    fun cancelOnlinePackDownload() {
        if (_uiState.value.isDownloadingPack) {
            packDownloader.cancel()
            appendLogBlock("Download cancel requested — stopping cleanly...")
        }
    }

    fun loadExistingDownloadedPack(pack: DownloadedCabPackInfo) {
        if (_uiState.value.isBusy) return
        scope.launch {
            val items = withContext(Dispatchers.IO) {
                MtpDuUpdater.loadLocalDirectoryCabPackages(pack.directory)
            }
            if (items.isNotEmpty()) {
                appendLogBlock("Loaded saved CAB pack '${pack.folderName}': ${items.size} file(s) (${formatMb(pack.totalBytes)} MB)")
                _uiState.value = _uiState.value.copy(
                    selectedPackages = items,
                    unfilteredLocalPackages = emptyList(),
                    localFilterApplied = false,
                    localFilterExcludedCount = 0,
                    packageSourceLabel = "Saved Pack (${pack.folderName})",
                    packageError = null,
                    lastUpdateResult = null
                )
            }
        }
    }

    fun deleteAllDownloadedPacks() {
        if (_uiState.value.isBusy) return
        scope.launch {
            val deleted = withContext(Dispatchers.IO) {
                CabPackDownloader.deleteAllDownloadedPacks(application.filesDir)
            }
            appendLogBlock("Deleted $deleted downloaded CAB pack folder(s) from app storage.")
            val current = _uiState.value
            val clearSelection = current.selectedPackages.any { it.sourceType == CabPackageSourceType.LOCAL_FILE }
            _uiState.value = current.copy(
                downloadedPacks = emptyList(),
                lastDownloadResult = null,
                downloadProgress = null,
                selectedPackages = if (clearSelection) emptyList() else current.selectedPackages,
                packageSourceLabel = if (clearSelection) null else current.packageSourceLabel
            )
        }
    }

    private fun refreshDownloadedPacks() {
        scope.launch {
            val packs = withContext(Dispatchers.IO) {
                CabPackDownloader.listDownloadedPacks(application.filesDir)
            }
            _uiState.value = _uiState.value.copy(downloadedPacks = packs)
        }
    }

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
                        unfilteredLocalPackages = items,
                        localFilterApplied = false,
                        localFilterExcludedCount = 0,
                        packageSourceLabel = "Folder (${items.size} packages)",
                        packageError = null,
                        lastUpdateResult = null
                    )
                    if (_uiState.value.lastDuLogsResult?.succeeded == true && items.size > 1) {
                        appendLogBlock("Tip: Phone InstalledPackages already loaded — tap 'Apply WPCabFilter' to filter this folder for your Lumia.")
                    }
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
                        unfilteredLocalPackages = items,
                        localFilterApplied = false,
                        localFilterExcludedCount = 0,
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
                        unfilteredLocalPackages = items,
                        localFilterApplied = false,
                        localFilterExcludedCount = 0,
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

    /**
     * Built-in WPCabFilter (1-Tap): If phone packages are not yet loaded, reads `DeviceLog.cab`
     * via `getdulogs (0x9410)` first, then filters the loaded local folder / ZIP / file selection
     * against the phone's `InstalledPackages.csv` / `.txt`.
     */
    fun readPhonePackagesAndFilterLocalCabs(preferredDeviceName: String? = null) {
        val current = _uiState.value
        if (current.isBusy) return
        val source = current.unfilteredLocalPackages.ifEmpty { current.selectedPackages }
        if (source.isEmpty()) {
            appendLogBlock("WPCabFilter: Select a local CAB folder, files, or .zip first.")
            return
        }

        val existingDu = current.lastDuLogsResult
        if (existingDu?.succeeded == true && existingDu.installedPackageNames.isNotEmpty()) {
            applyLocalWpCabFilter()
            return
        }

        _uiState.value = current.copy(
            isReadingDuLogs = true,
            lastDuLogsResult = null,
            duLogsTriggeredFromPriority2 = true,
            packageError = null,
            logLines = current.logLines + listOf(
                "[${nowStamp()}] WPCabFilter: Reading installed phone packages via getdulogs (0x9410) before filtering ${source.size} local CAB(s)..."
            )
        )

        scope.launch {
            val duResult = withContext(Dispatchers.IO) {
                usbTransport.operationMutex.withLock {
                    usbTransport.refreshDevices()
                    updater.fetchDuLogs0x9410(
                        cacheDir = application.cacheDir,
                        preferredDeviceName = preferredDeviceName,
                        onLog = { msg -> appendLogBlock(msg) }
                    )
                }
            }
            _uiState.value = _uiState.value.copy(
                isReadingDuLogs = false,
                lastDuLogsResult = duResult
            )
            if (duResult.succeeded && duResult.installedPackageNames.isNotEmpty()) {
                applyLocalWpCabFilter()
            } else {
                appendLogBlock("WPCabFilter aborted: getdulogs (0x9410) did not return InstalledPackages (${duResult.errorMessage ?: "empty list"}). Local selection unchanged.")
            }
        }
    }

    /**
     * Runs on-device WPCabFilter against the already-loaded local packages using the last
     * `getdulogs (0x9410)` `InstalledPackages.csv` / `.txt` result.
     */
    fun applyLocalWpCabFilter() {
        val current = _uiState.value
        if (current.isBusy) return
        val source = current.unfilteredLocalPackages.ifEmpty { current.selectedPackages }
        val duRes = current.lastDuLogsResult
        if (source.isEmpty() || duRes == null || !duRes.succeeded || duRes.installedPackageNames.isEmpty()) {
            appendLogBlock("WPCabFilter: Need both local CABs and a successful getdulogs (0x9410) read.")
            return
        }

        _uiState.value = current.copy(isFilteringLocalPackages = true, packageError = null)
        scope.launch {
            val filterResult = try {
                withContext(Dispatchers.Default) {
                    LocalCabFilter.filterLocalPackages(
                        packages = source,
                        installedPackagesRawText = duRes.installedPackagesRawText,
                        installedPackageNames = duRes.installedPackageNames
                    )
                }
            } catch (ex: Exception) {
                AppLogger.logException(ex, "WPCabFilter failed")
                appendLogBlock("WPCabFilter error: ${ex.message ?: ex.javaClass.simpleName}")
                _uiState.value = _uiState.value.copy(
                    isFilteringLocalPackages = false,
                    packageError = "WPCabFilter error: ${ex.message ?: ex.javaClass.simpleName}"
                )
                return@launch
            }
            val matchedMb = formatMb(filterResult.matched.sumOf { it.sizeBytes })
            val inputMb = formatMb(source.sumOf { it.sizeBytes })
            val sampleMatched = filterResult.matched.take(8).joinToString(", ") { it.displayName }
            val sampleExcluded = filterResult.excluded.take(8).joinToString(", ") { it.displayName }

            appendLogBlock(
                buildString {
                    appendLine("=== WPCabFilter (Local CAB Auto-Filter) ===")
                    appendLine("Input: ${filterResult.totalInput} local CAB(s) ($inputMb MB) | Phone InstalledPackages: ${filterResult.installedPackageCount}")
                    appendLine("Matched: ${filterResult.matched.size} CAB(s) ($matchedMb MB) | Excluded: ${filterResult.excluded.size} CAB(s)")
                    if (sampleMatched.isNotBlank()) {
                        appendLine("Matched sample: $sampleMatched${if (filterResult.matched.size > 8) " …" else ""}")
                    }
                    if (sampleExcluded.isNotBlank()) {
                        append("Excluded sample: $sampleExcluded${if (filterResult.excluded.size > 8) " …" else ""}")
                    }
                }.trimEnd()
            )

            if (filterResult.matched.isEmpty()) {
                _uiState.value = _uiState.value.copy(
                    isFilteringLocalPackages = false,
                    unfilteredLocalPackages = source,
                    localFilterApplied = false,
                    localFilterExcludedCount = 0,
                    packageError = "WPCabFilter matched 0 of ${filterResult.totalInput} local CABs against ${filterResult.installedPackageCount} phone packages. Check the log or verify this CAB pack matches your device."
                )
            } else {
                _uiState.value = _uiState.value.copy(
                    isFilteringLocalPackages = false,
                    selectedPackages = filterResult.matched,
                    unfilteredLocalPackages = source,
                    localFilterApplied = true,
                    localFilterExcludedCount = filterResult.excluded.size,
                    packageSourceLabel = "WPCabFilter (${filterResult.matched.size}/${filterResult.totalInput} matched)",
                    packageError = null,
                    lastUpdateResult = null
                )
            }
        }
    }

    /**
     * Restores the full unfiltered local package list after running WPCabFilter.
     */
    fun restoreUnfilteredLocalPackages() {
        val current = _uiState.value
        if (current.isBusy || current.unfilteredLocalPackages.isEmpty()) return
        val restored = current.unfilteredLocalPackages
        appendLogBlock("WPCabFilter cleared: restored all ${restored.size} unfiltered local CAB(s) (${formatMb(restored.sumOf { it.sizeBytes })} MB).")
        _uiState.value = current.copy(
            selectedPackages = restored,
            localFilterApplied = false,
            localFilterExcludedCount = 0,
            packageSourceLabel = "Local Unfiltered (${restored.size} packages)",
            packageError = null,
            lastUpdateResult = null
        )
    }

    fun clearSelectedPackages() {
        if (_uiState.value.isBusy) return
        _uiState.value = _uiState.value.copy(
            selectedPackages = emptyList(),
            unfilteredLocalPackages = emptyList(),
            localFilterApplied = false,
            localFilterExcludedCount = 0,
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
