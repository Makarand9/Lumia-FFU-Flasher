package com.example.ui

import android.app.Application
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.protocol.DryRunTicket
import com.example.protocol.LumiaFlashOrchestrator
import com.example.protocol.ProbeResult
import com.example.service.FfuFlashForegroundService
import com.example.service.FlashServiceTelemetry
import com.example.usb.AndroidUsbTransport
import com.example.usb.UsbDeviceSummary
import com.example.usb.UsbOtgChargeMode
import com.example.usb.UsbOtgPowerController
import com.example.usb.UsbOtgPowerState
import com.example.util.AppLogger
import com.example.util.HexExchangeEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class FlasherTab {
    PROBE,
    DRY_RUN,
    FLASH,
    EMERGENCY,
    CAB_PROBE,
    ABOUT
}

class FlasherViewModel(application: Application) : AndroidViewModel(application) {

    val usbTransport = AndroidUsbTransport(application.applicationContext)
    val usbOtgPowerController = UsbOtgPowerController(application.applicationContext)
    val orchestrator = LumiaFlashOrchestrator(application.applicationContext, usbTransport)
    val emergencyHolder = EmergencyStateHolder(application, viewModelScope, usbTransport)
    val cabProbeHolder = CabProbeStateHolder(application, viewModelScope, usbTransport)

    private val _usbOtgPowerState = MutableStateFlow(UsbOtgPowerState())
    val usbOtgPowerState: StateFlow<UsbOtgPowerState> = _usbOtgPowerState.asStateFlow()

    init {
        AppLogger.init(application.applicationContext)
        refreshUsbPowerStatus()
    }

    private val _selectedTab = MutableStateFlow(FlasherTab.PROBE)
    val selectedTab: StateFlow<FlasherTab> = _selectedTab.asStateFlow()

    val connectedDevices: StateFlow<List<UsbDeviceSummary>> = usbTransport.devices
    val activeUsbDevice: StateFlow<UsbDeviceSummary?> = usbTransport.selectedDevice
    val usbHexLog: StateFlow<List<HexExchangeEntry>> = AppLogger.hexExchanges
    val appLogLines: StateFlow<List<String>> = AppLogger.logLines
    val flashTelemetry: StateFlow<FlashServiceTelemetry> = FfuFlashForegroundService.telemetry

    private val _isProbing = MutableStateFlow(false)
    val isProbing: StateFlow<Boolean> = _isProbing.asStateFlow()

    private val _latestProbeResult = MutableStateFlow<ProbeResult?>(null)
    val latestProbeResult: StateFlow<ProbeResult?> = _latestProbeResult.asStateFlow()

    private val _isRunningDryRun = MutableStateFlow(false)
    val isRunningDryRun: StateFlow<Boolean> = _isRunningDryRun.asStateFlow()

    private val _dryRunTicket = MutableStateFlow<DryRunTicket?>(null)
    val dryRunTicket: StateFlow<DryRunTicket?> = _dryRunTicket.asStateFlow()

    private val _dryRunError = MutableStateFlow<String?>(null)
    val dryRunError: StateFlow<String?> = _dryRunError.asStateFlow()

    private val _selectedFfuUri = MutableStateFlow<Uri?>(null)
    val selectedFfuUri: StateFlow<Uri?> = _selectedFfuUri.asStateFlow()

    private val _selectedFfuName = MutableStateFlow<String?>(null)
    val selectedFfuName: StateFlow<String?> = _selectedFfuName.asStateFlow()

    private val _flashConfirmText = MutableStateFlow("")
    val flashConfirmText: StateFlow<String> = _flashConfirmText.asStateFlow()

    private val _selectedInterfaceByDevice = MutableStateFlow<Map<String, Int?>>(emptyMap())
    val selectedInterfaceByDevice: StateFlow<Map<String, Int?>> = _selectedInterfaceByDevice.asStateFlow()

    /**
     * Emits true whenever ANY USB OTG probe, CAB transfer, FFU flash, or Emergency 9008 flash
     * is actively running so [com.example.MainActivity] keeps `FLAG_KEEP_SCREEN_ON` enabled.
     */
    val isAnyUsbTransferActive: StateFlow<Boolean> = combine(
        _isProbing,
        flashTelemetry.map { it.isFlashing },
        emergencyHolder.uiState.map { it.isProbing },
        emergencyHolder.emergencyTelemetry.map { it.isFlashing },
        cabProbeHolder.uiState.map { it.isBusy }
    ) { probing, ffuFlashing, edlProbing, edlFlashing, cabBusy ->
        probing || ffuFlashing || edlProbing || edlFlashing || cabBusy
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    fun selectTab(tab: FlasherTab) {
        _selectedTab.value = tab
    }

    fun updateFlashConfirmText(value: String) {
        _flashConfirmText.value = value
    }

    fun selectUsbInterface(deviceName: String, interfaceId: Int?) {
        _selectedInterfaceByDevice.value = _selectedInterfaceByDevice.value.toMutableMap().apply {
            put(deviceName, interfaceId)
        }
    }

    fun scanUsbDevices() {
        usbTransport.refreshDevices()
        refreshUsbPowerStatus()
    }

    fun refreshUsbPowerStatus() {
        viewModelScope.launch {
            val (caps, battery) = withContext(Dispatchers.IO) {
                Pair(
                    usbOtgPowerController.probeCapabilities(),
                    usbOtgPowerController.readHostBatteryTelemetry()
                )
            }
            _usbOtgPowerState.value = _usbOtgPowerState.value.copy(
                capabilities = caps,
                hostBattery = battery
            )
        }
    }

    fun setUsbChargingEnabled(enabled: Boolean) {
        val targetMode = if (enabled) {
            // Re-enable at default speed (or trickle if user selects Trickle chip directly)
            UsbOtgChargeMode.DEFAULT
        } else {
            UsbOtgChargeMode.DISABLED
        }
        selectUsbChargeMode(targetMode)
    }

    fun selectUsbChargeMode(mode: UsbOtgChargeMode) {
        if (_usbOtgPowerState.value.isApplying) return
        _usbOtgPowerState.value = _usbOtgPowerState.value.copy(isApplying = true)
        viewModelScope.launch {
            val next = withContext(Dispatchers.IO) {
                usbOtgPowerController.applyChargeMode(mode, _usbOtgPowerState.value)
            }
            _usbOtgPowerState.value = next
        }
    }

    fun onUsbDeviceAttached(device: android.hardware.usb.UsbDevice?) {
        usbTransport.onUsbDeviceAttached(device)
    }

    fun requestUsbPermission(device: UsbDeviceSummary) {
        viewModelScope.launch {
            usbTransport.requestPermission(device.deviceName)
        }
    }

    fun clearHexLog() {
        AppLogger.clearLogs()
    }

    fun runReadOnlyProbe(device: UsbDeviceSummary) {
        if (_isProbing.value) return
        if (!device.hasPermission) {
            requestUsbPermission(device)
            return
        }
        val chosenInterfaceId = _selectedInterfaceByDevice.value[device.deviceName]
        _isProbing.value = true
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                orchestrator.probeDevice(device, chosenInterfaceId = chosenInterfaceId)
            }
            _latestProbeResult.value = result
            _isProbing.value = false

            // If user already picked an FFU file, invalidate any stale DryRunTicket if phone changed
            val existingTicket = _dryRunTicket.value
            if (existingTicket != null && existingTicket.phoneUsbDeviceName != device.deviceName) {
                _dryRunTicket.value = null
            }
        }
    }

    fun switchRunningPhoneToFlashMode(device: UsbDeviceSummary) {
        if (_isProbing.value) return
        val chosenInterfaceId = _selectedInterfaceByDevice.value[device.deviceName]
        _isProbing.value = true
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    orchestrator.switchRunningPhoneToFlashMode(
                        deviceSummary = device,
                        chosenInterfaceId = chosenInterfaceId,
                        onStatusUpdate = { status -> AppLogger.log(status) }
                    )
                }
                _latestProbeResult.value = result
            } catch (e: Exception) {
                AppLogger.logException(e, "Switch running phone to Flash mode failed")
                _latestProbeResult.value = ProbeResult(
                    usbDevice = device,
                    detectedAppType = null,
                    uefiHelloSucceeded = false,
                    errorMessage = "Switch to Flash mode failed: ${e.message}"
                )
            } finally {
                _isProbing.value = false
            }
        }
    }

    fun bootToNormalMode(device: UsbDeviceSummary) {
        if (_isProbing.value) return
        val chosenInterfaceId = _selectedInterfaceByDevice.value[device.deviceName]
        val knownAppType = _latestProbeResult.value
            ?.takeIf { it.usbDevice.deviceName == device.deviceName }
            ?.detectedAppType
        _isProbing.value = true
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    orchestrator.bootToNormalMode(
                        deviceSummary = device,
                        knownAppType = knownAppType,
                        chosenInterfaceId = chosenInterfaceId,
                        onStatusUpdate = { status -> AppLogger.log(status) }
                    )
                }
                _latestProbeResult.value = result
            } catch (e: Exception) {
                AppLogger.logException(e, "Boot to Normal mode failed")
                _latestProbeResult.value = ProbeResult(
                    usbDevice = device,
                    detectedAppType = null,
                    uefiHelloSucceeded = false,
                    errorMessage = "Boot to Normal mode failed: ${e.message}"
                )
            } finally {
                _isProbing.value = false
            }
        }
    }

    fun switchToFlashModeAndProbe() {
        if (_isProbing.value) return
        _isProbing.value = true
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val activeBefore = usbTransport.selectedDevice.value
                    val chosenInterfaceId = activeBefore?.let { _selectedInterfaceByDevice.value[it.deviceName] }
                    val (conn, _) = orchestrator.ensureFlashAppMode(chosenInterfaceId = chosenInterfaceId) { status ->
                        AppLogger.log(status)
                    }
                    conn.close()
                    val active = usbTransport.selectedDevice.value
                        ?: usbTransport.refreshDevices().firstOrNull { it.detectedPhoneInterface != null }
                    if (active != null) {
                        _latestProbeResult.value = orchestrator.probeDevice(active)
                    }
                }
            } catch (e: Exception) {
                AppLogger.logException(e, "Mode switch to FlashApp failed")
            } finally {
                _isProbing.value = false
            }
        }
    }

    fun simpleIoReboot(device: UsbDeviceSummary) {
        if (_isProbing.value) return
        val chosenInterfaceId = _selectedInterfaceByDevice.value[device.deviceName]
        _isProbing.value = true
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    orchestrator.sendSimpleIoReboot(device, chosenInterfaceId = chosenInterfaceId)
                }
                AppLogger.log("SimpleIO Reboot (0x0A) command sent to ${device.vidHex}:${device.pidHex}.")
            } catch (e: Exception) {
                AppLogger.logException(e, "SimpleIO Reboot (0x0A) failed")
                _latestProbeResult.value = ProbeResult(
                    usbDevice = device,
                    detectedAppType = null,
                    uefiHelloSucceeded = false,
                    simpleIoInfo = _latestProbeResult.value?.simpleIoInfo,
                    errorMessage = "SimpleIO Reboot (0x0A) failed: ${e.message}"
                )
            } finally {
                _isProbing.value = false
            }
        }
    }

    fun simpleIoMassStorage(device: UsbDeviceSummary) {
        if (_isProbing.value) return
        val chosenInterfaceId = _selectedInterfaceByDevice.value[device.deviceName]
        _isProbing.value = true
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    orchestrator.sendSimpleIoMassStorage(device, chosenInterfaceId = chosenInterfaceId)
                }
                AppLogger.log("SimpleIO Mass Storage (0x0B) command sent to ${device.vidHex}:${device.pidHex}.")
            } catch (e: Exception) {
                AppLogger.logException(e, "SimpleIO Mass Storage (0x0B) failed")
                _latestProbeResult.value = ProbeResult(
                    usbDevice = device,
                    detectedAppType = null,
                    uefiHelloSucceeded = false,
                    simpleIoInfo = _latestProbeResult.value?.simpleIoInfo,
                    errorMessage = "SimpleIO Mass Storage (0x0B) failed: ${e.message}"
                )
            } finally {
                _isProbing.value = false
            }
        }
    }

    fun onFfuFilePicked(uri: Uri) {
        val context = getApplication<Application>().applicationContext
        try {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (_: SecurityException) {
        }

        val displayName = resolveDisplayName(uri)
        _selectedFfuUri.value = uri
        _selectedFfuName.value = displayName
        _dryRunTicket.value = null
        _dryRunError.value = null
        _flashConfirmText.value = ""
        runDryRunForSelectedFile()
    }

    fun runDryRunForSelectedFile() {
        val uri = _selectedFfuUri.value ?: return
        val name = _selectedFfuName.value ?: uri.lastPathSegment ?: "selected.ffu"
        if (_isRunningDryRun.value) return

        _isRunningDryRun.value = true
        _dryRunError.value = null

        viewModelScope.launch {
            try {
                val ticket = withContext(Dispatchers.IO) {
                    orchestrator.runDryRun(
                        ffuUri = uri,
                        ffuDisplayName = name,
                        latestProbeResult = _latestProbeResult.value
                    )
                }
                _dryRunTicket.value = ticket
            } catch (e: Exception) {
                AppLogger.logException(e, "DRY RUN failed")
                _dryRunError.value = e.message ?: "Failed to parse .ffu file"
                _dryRunTicket.value = null
            } finally {
                _isRunningDryRun.value = false
            }
        }
    }

    /**
     * Checks whether the current DRY RUN ticket is valid for the currently connected phone and selected file.
     */
    fun isFlashUnlocked(
        ticket: DryRunTicket?,
        probe: ProbeResult?,
        currentFfuUri: Uri?,
        telemetry: FlashServiceTelemetry
    ): Boolean {
        if (telemetry.isFlashing) return false
        if (ticket == null || !ticket.isReadyToFlash) return false
        if (currentFfuUri == null || ticket.ffuUriString != currentFfuUri.toString()) return false
        if (probe == null || probe.usbDevice.deviceName != ticket.phoneUsbDeviceName) return false
        return true
    }

    fun startFlashOperation() {
        val ticket = _dryRunTicket.value ?: return
        val probe = _latestProbeResult.value ?: return
        val currentUri = _selectedFfuUri.value ?: return

        if (!isFlashUnlocked(ticket, probe, currentUri, flashTelemetry.value)) {
            AppLogger.log("FLASH blocked: DRY RUN ticket does not match current file and phone.")
            return
        }
        if (_flashConfirmText.value != "FLASH") {
            AppLogger.log("FLASH blocked: Confirmation text must be exactly 'FLASH'.")
            return
        }

        _flashConfirmText.value = ""
        FfuFlashForegroundService.startFlashService(
            context = getApplication<Application>().applicationContext,
            orchestrator = orchestrator,
            ticket = ticket
        )
    }

    fun cancelFlashOperation() {
        FfuFlashForegroundService.requestCancelFlash()
    }

    fun createShareLogIntent(): Intent? {
        return AppLogger.createShareLogIntent(getApplication<Application>().applicationContext)
    }

    private fun resolveDisplayName(uri: Uri): String {
        val resolver = getApplication<Application>().contentResolver
        var cursor: Cursor? = null
        return try {
            cursor = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            if (cursor != null && cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) cursor.getString(idx) else (uri.lastPathSegment ?: "image.ffu")
            } else {
                uri.lastPathSegment ?: "image.ffu"
            }
        } catch (_: Exception) {
            uri.lastPathSegment ?: "image.ffu"
        } finally {
            cursor?.close()
        }
    }
}
