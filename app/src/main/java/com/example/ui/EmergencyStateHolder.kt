package com.example.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import com.example.emergency.EdlChipMode
import com.example.emergency.EmergencyDryRunTicket
import com.example.emergency.EmergencyOrchestrator
import com.example.emergency.EmergencyProbeResult
import com.example.emergency.EmergencyProtocolPath
import com.example.emergency.LoaderEvaluation
import com.example.emergency.LoaderMatchStatus
import com.example.emergency.PathAFlashMode
import com.example.emergency.PathBFlashMode
import com.example.emergency.PickedSafFile
import com.example.emergency.QualcommEdlManager
import com.example.emergency.QualcommRoleSelection
import com.example.emergency.TrackedQualcommRole
import com.example.protocol.FfuFile
import com.example.service.EmergencyFlashServiceTelemetry
import com.example.service.FfuFlashForegroundService
import com.example.usb.AndroidUsbTransport
import com.example.usb.UsbDeviceSummary
import com.example.util.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class EmergencySubScreen(val title: String) {
    PROBE("1. PROBE"),
    DRY_RUN("2. DRY RUN"),
    FLASH("3. FLASH")
}

data class EmergencyUiState(
    val activeSubScreen: EmergencySubScreen = EmergencySubScreen.PROBE,
    val edlChipMode: EdlChipMode = EdlChipMode.AUTO_DETECT,
    val protocolPath: EmergencyProtocolPath = EmergencyProtocolPath.PATH_A_DOWNLOAD_FLASHER,
    val roleSelection: QualcommRoleSelection = QualcommRoleSelection.AUTO_TRACKED,
    val pathAMode: PathAFlashMode = PathAFlashMode.RECOVER_GPT,
    val pathBMode: PathBFlashMode = PathBFlashMode.SEND_ED_PAYLOAD,
    val isProbing: Boolean = false,
    val probeResult: EmergencyProbeResult? = null,
    val isEvaluatingLoaders: Boolean = false,
    val loaderEvaluations: List<LoaderEvaluation> = emptyList(),
    val selectedLoaderUri: String? = null,
    val selectedGptFile: PickedSafFile? = null,
    val selectedFfuFile: FfuFile? = null,
    val selectedProgrammer: PickedSafFile? = null,
    val selectedPayload: PickedSafFile? = null,
    val fileError: String? = null,
    val isBuildingDryRun: Boolean = false,
    val dryRunTicket: EmergencyDryRunTicket? = null,
    val dryRunError: String? = null
)

/**
 * State holder for the EMERGENCY (Qualcomm 9008/9006) tab, owned by [FlasherViewModel].
 * Enforces strict unlock gating: PROBE -> DRY RUN -> FLASH (bound to exact files + RKH).
 */
class EmergencyStateHolder(
    private val application: Application,
    private val scope: CoroutineScope,
    private val usbTransport: AndroidUsbTransport
) {
    val orchestrator = EmergencyOrchestrator(application.applicationContext, usbTransport)

    private val _uiState = MutableStateFlow(EmergencyUiState())
    val uiState: StateFlow<EmergencyUiState> = _uiState.asStateFlow()

    val trackedRole: StateFlow<TrackedQualcommRole> = orchestrator.trackedRole
    val emergencyTelemetry: StateFlow<EmergencyFlashServiceTelemetry> = FfuFlashForegroundService.emergencyTelemetry

    fun selectSubScreen(screen: EmergencySubScreen) {
        _uiState.value = _uiState.value.copy(activeSubScreen = screen)
    }

    fun selectEdlChipMode(mode: EdlChipMode) {
        val current = _uiState.value
        val mappedPath = QualcommEdlManager.toProtocolPath(mode, fallback = current.protocolPath)
        _uiState.value = current.copy(
            edlChipMode = mode,
            protocolPath = mappedPath,
            dryRunTicket = null,
            dryRunError = null
        )
    }

    fun selectProtocolPath(path: EmergencyProtocolPath) {
        _uiState.value = _uiState.value.copy(
            protocolPath = path,
            dryRunTicket = null,
            dryRunError = null
        )
    }

    fun selectRoleOverride(selection: QualcommRoleSelection) {
        _uiState.value = _uiState.value.copy(
            roleSelection = selection,
            dryRunTicket = null,
            dryRunError = null
        )
    }

    fun selectPathAMode(mode: PathAFlashMode) {
        _uiState.value = _uiState.value.copy(
            pathAMode = mode,
            dryRunTicket = null,
            dryRunError = null
        )
    }

    fun selectPathBMode(mode: PathBFlashMode) {
        _uiState.value = _uiState.value.copy(
            pathBMode = mode,
            dryRunTicket = null,
            dryRunError = null
        )
    }

    fun selectLoader(uriString: String) {
        _uiState.value = _uiState.value.copy(
            selectedLoaderUri = uriString,
            dryRunTicket = null,
            dryRunError = null
        )
    }

    fun runEmergencyProbe(device: UsbDeviceSummary) {
        val current = _uiState.value
        if (current.isProbing) return
        if (!device.hasPermission) {
            scope.launch { usbTransport.requestPermission(device.deviceName) }
            return
        }

        _uiState.value = current.copy(isProbing = true, dryRunError = null)
        scope.launch {
            val result = orchestrator.probeReadOnly(
                device = device,
                protocolPath = current.protocolPath,
                roleSelection = current.roleSelection
            )

            // Re-evaluate any previously picked loaders against the newly probed RKH
            val updatedLoaders = if (result.rootKeyHash != null && _uiState.value.loaderEvaluations.isNotEmpty()) {
                val rkh = result.rootKeyHash
                withContext(Dispatchers.IO) {
                    _uiState.value.loaderEvaluations.map { existing ->
                        try {
                            orchestrator.evaluateLoaderUri(
                                uri = Uri.parse(existing.uriString),
                                phoneRkh = rkh,
                                requireV1Armprg = false
                            )
                        } catch (_: Exception) {
                            existing
                        }
                    }
                }
            } else {
                _uiState.value.loaderEvaluations
            }

            val autoSelectLoader = updatedLoaders.firstOrNull {
                it.matchStatus == LoaderMatchStatus.MATCH && it.isV1ArmprgLoader
            }?.uriString
                ?: updatedLoaders.firstOrNull { it.matchStatus == LoaderMatchStatus.MATCH }?.uriString
                ?: _uiState.value.selectedLoaderUri

            _uiState.value = _uiState.value.copy(
                isProbing = false,
                probeResult = result,
                loaderEvaluations = updatedLoaders,
                selectedLoaderUri = autoSelectLoader,
                dryRunTicket = null
            )
        }
    }

    fun onLoaderFilesPicked(uris: List<Uri>) {
        if (uris.isEmpty()) return
        takeReadPermission(uris)
        val rkh = _uiState.value.probeResult?.rootKeyHash
        _uiState.value = _uiState.value.copy(isEvaluatingLoaders = true, fileError = null)
        scope.launch {
            try {
                val evaluated = uris.map { uri ->
                    orchestrator.evaluateLoaderUri(uri, rkh, requireV1Armprg = false)
                }
                val merged = (_uiState.value.loaderEvaluations.filterNot { old ->
                    evaluated.any { it.uriString == old.uriString }
                } + evaluated).sortedBy {
                    when (it.matchStatus) {
                        LoaderMatchStatus.MATCH -> 0
                        LoaderMatchStatus.MATCH_ENGINEERING_BLANK_RKH -> 1
                        LoaderMatchStatus.NO_MATCH -> 2
                        LoaderMatchStatus.PARSE_ERROR -> 3
                    }
                }
                val best = merged.firstOrNull { it.matchStatus == LoaderMatchStatus.MATCH && it.isV1ArmprgLoader }?.uriString
                    ?: merged.firstOrNull { it.matchStatus == LoaderMatchStatus.MATCH }?.uriString
                    ?: merged.firstOrNull()?.uriString

                _uiState.value = _uiState.value.copy(
                    isEvaluatingLoaders = false,
                    loaderEvaluations = merged,
                    selectedLoaderUri = best,
                    dryRunTicket = null
                )
            } catch (ex: Exception) {
                AppLogger.logException(ex, "Failed evaluating picked loader files")
                _uiState.value = _uiState.value.copy(
                    isEvaluatingLoaders = false,
                    fileError = ex.message ?: "Failed to read loader file(s)."
                )
            }
        }
    }

    fun onLoaderFolderPicked(treeUri: Uri) {
        takeReadPermission(listOf(treeUri))
        val rkh = _uiState.value.probeResult?.rootKeyHash
        _uiState.value = _uiState.value.copy(isEvaluatingLoaders = true, fileError = null)
        scope.launch {
            try {
                val evaluated = orchestrator.evaluateLoaderFolderUri(treeUri, rkh, requireV1Armprg = false)
                val best = evaluated.firstOrNull { it.matchStatus == LoaderMatchStatus.MATCH && it.isV1ArmprgLoader }?.uriString
                    ?: evaluated.firstOrNull { it.matchStatus == LoaderMatchStatus.MATCH }?.uriString
                    ?: evaluated.firstOrNull()?.uriString

                _uiState.value = _uiState.value.copy(
                    isEvaluatingLoaders = false,
                    loaderEvaluations = evaluated,
                    selectedLoaderUri = best,
                    dryRunTicket = null,
                    fileError = if (evaluated.isEmpty()) "No candidate loader files (<= 512 KiB) found in folder." else null
                )
            } catch (ex: Exception) {
                AppLogger.logException(ex, "Failed scanning loader folder")
                _uiState.value = _uiState.value.copy(
                    isEvaluatingLoaders = false,
                    fileError = ex.message ?: "Failed to scan loader folder."
                )
            }
        }
    }

    fun onGptFilePicked(uri: Uri) {
        takeReadPermission(listOf(uri))
        scope.launch(Dispatchers.IO) {
            val file = orchestrator.inspectSafFile(uri)
            _uiState.value = _uiState.value.copy(
                selectedGptFile = file,
                dryRunTicket = null,
                dryRunError = null,
                fileError = null
            )
        }
    }

    fun onEmergencyFfuPicked(uri: Uri) {
        takeReadPermission(listOf(uri))
        scope.launch(Dispatchers.IO) {
            try {
                val meta = orchestrator.inspectSafFile(uri)
                val parsed = FfuFile.parseFromUri(application.contentResolver, uri, meta.displayName)
                _uiState.value = _uiState.value.copy(
                    selectedFfuFile = parsed,
                    dryRunTicket = null,
                    dryRunError = null,
                    fileError = null
                )
            } catch (ex: Exception) {
                AppLogger.logException(ex, "Emergency FFU parse failed")
                _uiState.value = _uiState.value.copy(
                    selectedFfuFile = null,
                    dryRunTicket = null,
                    fileError = "FFU parse error: ${ex.message}"
                )
            }
        }
    }

    fun onProgrammerPicked(uri: Uri) {
        takeReadPermission(listOf(uri))
        val rkh = _uiState.value.probeResult?.rootKeyHash
        scope.launch(Dispatchers.IO) {
            val meta = orchestrator.inspectSafFile(uri)
            val headerProbe = try {
                application.contentResolver.openInputStream(uri)?.use { stream ->
                    val b = ByteArray(16)
                    val n = stream.read(b)
                    if (n > 0) b.copyOf(n) else ByteArray(0)
                } ?: ByteArray(0)
            } catch (_: Exception) {
                ByteArray(0)
            }
            val current = _uiState.value
            val resolvedPath = if (current.edlChipMode == EdlChipMode.AUTO_DETECT) {
                val detectedMode = QualcommEdlManager.detectChipModeFromProgrammer(headerProbe, meta.displayName)
                AppLogger.log("Auto-Detected EDL Chip Mode from '${meta.displayName}': ${detectedMode.label}")
                QualcommEdlManager.toProtocolPath(detectedMode, fallback = current.protocolPath)
            } else {
                current.protocolPath
            }
            // Also evaluate RKH if <= 512 KiB so user sees MATCH/NO MATCH immediately
            val extraEval = if (meta.sizeBytes <= 0x80000L) {
                listOf(orchestrator.evaluateLoaderUri(uri, rkh, requireV1Armprg = false))
            } else {
                emptyList()
            }
            val merged = (_uiState.value.loaderEvaluations.filterNot { old ->
                extraEval.any { it.uriString == old.uriString }
            } + extraEval)
            _uiState.value = _uiState.value.copy(
                protocolPath = resolvedPath,
                selectedProgrammer = meta,
                loaderEvaluations = merged,
                dryRunTicket = null,
                dryRunError = null,
                fileError = null
            )
        }
    }

    fun onPayloadPicked(uri: Uri) {
        takeReadPermission(listOf(uri))
        scope.launch(Dispatchers.IO) {
            val meta = orchestrator.inspectSafFile(uri)
            _uiState.value = _uiState.value.copy(
                selectedPayload = meta,
                dryRunTicket = null,
                dryRunError = null,
                fileError = null
            )
        }
    }

    fun isDryRunUnlocked(state: EmergencyUiState): Boolean {
        val probe = state.probeResult ?: return false
        return probe.succeeded && probe.effectiveRole != TrackedQualcommRole.QUALCOMM_9006
    }

    fun currentSelectedLoader(state: EmergencyUiState): LoaderEvaluation? {
        val uri = state.selectedLoaderUri ?: return null
        return state.loaderEvaluations.firstOrNull { it.uriString == uri }
    }

    fun isFlashUnlocked(
        state: EmergencyUiState,
        device: UsbDeviceSummary?,
        telemetry: EmergencyFlashServiceTelemetry
    ): Boolean {
        if (telemetry.isFlashing) return false
        val ticket = state.dryRunTicket ?: return false
        val probe = state.probeResult ?: return false
        if (!probe.succeeded) return false
        val effectiveRole = orchestrator.resolveEffectiveRole(device, state.roleSelection)
        val currentFingerprint = orchestrator.computeBindingFingerprint(
            deviceName = device?.deviceName,
            protocolPath = state.protocolPath,
            effectiveRole = effectiveRole,
            pathAMode = state.pathAMode,
            pathBMode = state.pathBMode,
            probedRkhHex = probe.rootKeyHashHex,
            selectedLoader = currentSelectedLoader(state),
            selectedGptFile = state.selectedGptFile,
            selectedFfuFile = state.selectedFfuFile,
            selectedProgrammer = state.selectedProgrammer,
            selectedPayload = state.selectedPayload
        )
        return currentFingerprint == ticket.bindingFingerprint
    }

    fun runEmergencyDryRun(device: UsbDeviceSummary) {
        val state = _uiState.value
        val probe = state.probeResult ?: return
        if (state.isBuildingDryRun) return

        _uiState.value = state.copy(isBuildingDryRun = true, dryRunError = null, dryRunTicket = null)
        scope.launch {
            try {
                val ticket = orchestrator.buildDryRunTicket(
                    device = device,
                    protocolPath = state.protocolPath,
                    roleSelection = state.roleSelection,
                    pathAMode = state.pathAMode,
                    pathBMode = state.pathBMode,
                    probeResult = probe,
                    selectedLoader = currentSelectedLoader(state),
                    selectedGptFile = state.selectedGptFile,
                    selectedFfuFile = state.selectedFfuFile,
                    selectedProgrammer = state.selectedProgrammer,
                    selectedPayload = state.selectedPayload
                )
                _uiState.value = _uiState.value.copy(
                    isBuildingDryRun = false,
                    dryRunTicket = ticket,
                    dryRunError = null
                )
            } catch (ex: Exception) {
                AppLogger.logException(ex, "EMERGENCY DRY RUN failed")
                _uiState.value = _uiState.value.copy(
                    isBuildingDryRun = false,
                    dryRunTicket = null,
                    dryRunError = ex.message ?: "Emergency Dry Run validation failed."
                )
            }
        }
    }

    fun startEmergencyFlash(device: UsbDeviceSummary?, typedConfirmation: String) {
        val state = _uiState.value
        val ticket = state.dryRunTicket ?: return
        if (typedConfirmation != "EMERGENCY") {
            AppLogger.log("EMERGENCY FLASH blocked: Confirmation text must be exactly 'EMERGENCY'.")
            return
        }
        if (!isFlashUnlocked(state, device, emergencyTelemetry.value)) {
            AppLogger.log("EMERGENCY FLASH blocked: Dry Run ticket does not match current files and RKH.")
            return
        }
        FfuFlashForegroundService.startEmergencyFlashService(
            context = application.applicationContext,
            orchestrator = orchestrator,
            ticket = ticket
        )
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
}
