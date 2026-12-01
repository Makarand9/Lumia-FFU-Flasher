package com.example.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Warning
import androidx.compose.foundation.clickable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.protocol.DryRunTicket
import com.example.protocol.FfuFlasher
import com.example.protocol.FfuProtocol
import com.example.protocol.FlashAppType
import com.example.protocol.HexConverter
import com.example.protocol.PhoneInterfaces
import com.example.protocol.PlannedFlashWrite
import com.example.protocol.ProbeResult
import com.example.service.FlashServiceTelemetry
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.ui.theme.LumiaBorder
import com.example.ui.theme.LumiaCyan
import com.example.ui.theme.LumiaSurface
import com.example.ui.theme.LumiaSurfaceElevated
import com.example.ui.theme.TelemetryAmber
import com.example.ui.theme.TelemetryGreen
import com.example.ui.theme.TelemetryRed
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextSecondary
import com.example.usb.UsbDeviceSummary
import com.example.usb.UsbOtgChargeMode
import com.example.usb.UsbOtgPowerState
import com.example.util.AppLogger
import com.example.util.HexExchangeEntry

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    viewModel: FlasherViewModel,
    onPickFfuFile: () -> Unit,
    onPickEmergencyLoaderFiles: () -> Unit,
    onPickEmergencyLoaderFolder: () -> Unit,
    onPickEmergencyGptFile: () -> Unit,
    onPickEmergencyFfuFile: () -> Unit,
    onPickEmergencyProgrammerFile: () -> Unit,
    onPickEmergencyPayloadFile: () -> Unit,
    onPickCabFolder: () -> Unit,
    onPickCabFiles: () -> Unit,
    onPickCabZip: () -> Unit,
    onShareLogFile: () -> Unit
) {
    val selectedTab by viewModel.selectedTab.collectAsStateWithLifecycle()
    val connectedDevices by viewModel.connectedDevices.collectAsStateWithLifecycle()
    val probeResult by viewModel.latestProbeResult.collectAsStateWithLifecycle()
    val isProbing by viewModel.isProbing.collectAsStateWithLifecycle()
    val usbHexLog by viewModel.usbHexLog.collectAsStateWithLifecycle()
    val appLogLines by viewModel.appLogLines.collectAsStateWithLifecycle()
    val selectedFfuUri by viewModel.selectedFfuUri.collectAsStateWithLifecycle()
    val selectedFfuName by viewModel.selectedFfuName.collectAsStateWithLifecycle()
    val isRunningDryRun by viewModel.isRunningDryRun.collectAsStateWithLifecycle()
    val dryRunTicket by viewModel.dryRunTicket.collectAsStateWithLifecycle()
    val dryRunError by viewModel.dryRunError.collectAsStateWithLifecycle()
    val flashConfirmText by viewModel.flashConfirmText.collectAsStateWithLifecycle()
    val flashTelemetry by viewModel.flashTelemetry.collectAsStateWithLifecycle()
    val selectedInterfaceByDevice by viewModel.selectedInterfaceByDevice.collectAsStateWithLifecycle()
    val usbOtgPowerState by viewModel.usbOtgPowerState.collectAsStateWithLifecycle()

    val isFlashUnlocked = viewModel.isFlashUnlocked(
        ticket = dryRunTicket,
        probe = probeResult,
        currentFfuUri = selectedFfuUri,
        telemetry = flashTelemetry
    )

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val isExpandedScreen = maxWidth >= 700.dp

        Scaffold(
            topBar = {
                TopAppBar(
                    title = {
                        Column {
                            Text(
                                text = stringResource(R.string.app_name),
                                style = MaterialTheme.typography.titleLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = stringResource(R.string.app_subtitle),
                                style = MaterialTheme.typography.labelSmall,
                                color = TextSecondary,
                                maxLines = 1
                            )
                        }
                    },
                    actions = {
                        ConnectionBadge(connectedDevices = connectedDevices, probeResult = probeResult)
                        Spacer(modifier = Modifier.width(6.dp))
                        IconButton(
                            onClick = onShareLogFile,
                            modifier = Modifier.testTag("share_logs_button")
                        ) {
                            Icon(
                                imageVector = Icons.Default.Share,
                                contentDescription = stringResource(R.string.cd_share_log),
                                tint = LumiaCyan
                            )
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = LumiaSurface
                    )
                )
            },
            bottomBar = {
                if (!isExpandedScreen) {
                    NavigationBar(
                        containerColor = LumiaSurface,
                        tonalElevation = 4.dp
                    ) {
                        NavigationBarItem(
                            selected = selectedTab == FlasherTab.PROBE,
                            onClick = { viewModel.selectTab(FlasherTab.PROBE) },
                            icon = { Icon(Icons.Default.Build, contentDescription = stringResource(R.string.nav_probe)) },
                            label = { Text(stringResource(R.string.nav_probe)) },
                            modifier = Modifier.testTag("nav_probe_tab")
                        )
                        NavigationBarItem(
                            selected = selectedTab == FlasherTab.DRY_RUN,
                            onClick = { viewModel.selectTab(FlasherTab.DRY_RUN) },
                            icon = { Icon(Icons.Default.CheckCircle, contentDescription = stringResource(R.string.nav_dry_run)) },
                            label = { Text(stringResource(R.string.nav_dry_run)) },
                            modifier = Modifier.testTag("nav_dry_run_tab")
                        )
                        NavigationBarItem(
                            selected = selectedTab == FlasherTab.FLASH,
                            onClick = { viewModel.selectTab(FlasherTab.FLASH) },
                            icon = {
                                Icon(
                                    Icons.Default.PlayArrow,
                                    contentDescription = stringResource(R.string.nav_flash),
                                    tint = if (isFlashUnlocked) TelemetryGreen else TextMuted
                                )
                            },
                            label = { Text(stringResource(R.string.nav_flash)) },
                            modifier = Modifier.testTag("nav_flash_tab")
                        )
                        NavigationBarItem(
                            selected = selectedTab == FlasherTab.EMERGENCY,
                            onClick = { viewModel.selectTab(FlasherTab.EMERGENCY) },
                            icon = {
                                Icon(
                                    Icons.Default.Warning,
                                    contentDescription = stringResource(R.string.nav_emergency),
                                    tint = if (selectedTab == FlasherTab.EMERGENCY) TelemetryAmber else TextMuted
                                )
                            },
                            label = { Text(stringResource(R.string.nav_emergency), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            modifier = Modifier.testTag("nav_emergency_tab")
                        )
                        NavigationBarItem(
                            selected = selectedTab == FlasherTab.CAB_PROBE,
                            onClick = { viewModel.selectTab(FlasherTab.CAB_PROBE) },
                            icon = {
                                Icon(
                                    Icons.Default.SystemUpdate,
                                    contentDescription = stringResource(R.string.cab_probe_title),
                                    tint = if (selectedTab == FlasherTab.CAB_PROBE) LumiaCyan else TextMuted
                                )
                            },
                            label = { Text(stringResource(R.string.nav_cab_probe), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            modifier = Modifier.testTag("nav_cab_probe_tab")
                        )
                        NavigationBarItem(
                            selected = selectedTab == FlasherTab.ABOUT,
                            onClick = { viewModel.selectTab(FlasherTab.ABOUT) },
                            icon = { Icon(Icons.Default.Info, contentDescription = stringResource(R.string.nav_about)) },
                            label = { Text(stringResource(R.string.nav_about), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            modifier = Modifier.testTag("nav_about_tab")
                        )
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (isExpandedScreen) {
                    NavigationRail(
                        containerColor = LumiaSurface,
                        modifier = Modifier.fillMaxHeight()
                    ) {
                        NavigationRailItem(
                            selected = selectedTab == FlasherTab.PROBE,
                            onClick = { viewModel.selectTab(FlasherTab.PROBE) },
                            icon = { Icon(Icons.Default.Build, contentDescription = stringResource(R.string.nav_probe)) },
                            label = { Text(stringResource(R.string.nav_probe)) },
                            modifier = Modifier.testTag("nav_probe_rail")
                        )
                        NavigationRailItem(
                            selected = selectedTab == FlasherTab.DRY_RUN,
                            onClick = { viewModel.selectTab(FlasherTab.DRY_RUN) },
                            icon = { Icon(Icons.Default.CheckCircle, contentDescription = stringResource(R.string.nav_dry_run)) },
                            label = { Text(stringResource(R.string.nav_dry_run)) },
                            modifier = Modifier.testTag("nav_dry_run_rail")
                        )
                        NavigationRailItem(
                            selected = selectedTab == FlasherTab.FLASH,
                            onClick = { viewModel.selectTab(FlasherTab.FLASH) },
                            icon = { Icon(Icons.Default.PlayArrow, contentDescription = stringResource(R.string.nav_flash)) },
                            label = { Text(stringResource(R.string.nav_flash)) },
                            modifier = Modifier.testTag("nav_flash_rail")
                        )
                        NavigationRailItem(
                            selected = selectedTab == FlasherTab.EMERGENCY,
                            onClick = { viewModel.selectTab(FlasherTab.EMERGENCY) },
                            icon = { Icon(Icons.Default.Warning, contentDescription = stringResource(R.string.nav_emergency)) },
                            label = { Text(stringResource(R.string.nav_emergency)) },
                            modifier = Modifier.testTag("nav_emergency_rail")
                        )
                        NavigationRailItem(
                            selected = selectedTab == FlasherTab.CAB_PROBE,
                            onClick = { viewModel.selectTab(FlasherTab.CAB_PROBE) },
                            icon = { Icon(Icons.Default.SystemUpdate, contentDescription = stringResource(R.string.cab_probe_title)) },
                            label = { Text(stringResource(R.string.nav_cab_probe)) },
                            modifier = Modifier.testTag("nav_cab_probe_rail")
                        )
                        NavigationRailItem(
                            selected = selectedTab == FlasherTab.ABOUT,
                            onClick = { viewModel.selectTab(FlasherTab.ABOUT) },
                            icon = { Icon(Icons.Default.Info, contentDescription = stringResource(R.string.nav_about)) },
                            label = { Text(stringResource(R.string.nav_about)) },
                            modifier = Modifier.testTag("nav_about_rail")
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 16.dp),
                    contentAlignment = Alignment.TopCenter
                ) {
                    when (selectedTab) {
                        FlasherTab.PROBE -> ProbeScreen(
                            connectedDevices = connectedDevices,
                            selectedInterfaceByDevice = selectedInterfaceByDevice,
                            probeResult = probeResult,
                            isProbing = isProbing,
                            usbOtgPowerState = usbOtgPowerState,
                            usbHexLog = usbHexLog,
                            appLogLines = appLogLines,
                            onScanUsb = { viewModel.scanUsbDevices() },
                            onToggleUsbCharging = { viewModel.setUsbChargingEnabled(it) },
                            onSelectUsbChargeMode = { viewModel.selectUsbChargeMode(it) },
                            onRefreshUsbPower = { viewModel.refreshUsbPowerStatus() },
                            onSelectInterface = { deviceName, interfaceId ->
                                viewModel.selectUsbInterface(deviceName, interfaceId)
                            },
                            onRequestPermission = { viewModel.requestUsbPermission(it) },
                            onRunProbe = { viewModel.runReadOnlyProbe(it) },
                            onSwitchRunningPhoneToFlash = { viewModel.switchRunningPhoneToFlashMode(it) },
                            onBootToNormalMode = { viewModel.bootToNormalMode(it) },
                            onSwitchToFlashApp = { viewModel.switchToFlashModeAndProbe() },
                            onSimpleIoReboot = { viewModel.simpleIoReboot(it) },
                            onSimpleIoMassStorage = { viewModel.simpleIoMassStorage(it) },
                            onClearHexLog = { viewModel.clearHexLog() }
                        )

                        FlasherTab.DRY_RUN -> DryRunScreen(
                            selectedFfuName = selectedFfuName,
                            isRunningDryRun = isRunningDryRun,
                            dryRunTicket = dryRunTicket,
                            dryRunError = dryRunError,
                            appLogLines = appLogLines,
                            onClearLog = { viewModel.clearHexLog() },
                            onPickFfu = onPickFfuFile,
                            onReRunDryRun = { viewModel.runDryRunForSelectedFile() },
                            onProceedToFlash = { viewModel.selectTab(FlasherTab.FLASH) }
                        )

                        FlasherTab.FLASH -> FlashScreen(
                            dryRunTicket = dryRunTicket,
                            isFlashUnlocked = isFlashUnlocked,
                            confirmText = flashConfirmText,
                            onConfirmTextChange = { viewModel.updateFlashConfirmText(it) },
                            telemetry = flashTelemetry,
                            appLogLines = appLogLines,
                            onClearLog = { viewModel.clearHexLog() },
                            onExecuteFlash = { viewModel.startFlashOperation() },
                            onCancelFlash = { viewModel.cancelFlashOperation() },
                            onShareLogs = onShareLogFile
                        )

                        FlasherTab.EMERGENCY -> EmergencyScreen(
                            emergencyHolder = viewModel.emergencyHolder,
                            connectedDevices = connectedDevices,
                            usbHexLog = usbHexLog,
                            appLogLines = appLogLines,
                            onScanUsb = { viewModel.scanUsbDevices() },
                            onRequestPermission = { viewModel.requestUsbPermission(it) },
                            onClearHexLog = { viewModel.clearHexLog() },
                            onPickLoaderFiles = onPickEmergencyLoaderFiles,
                            onPickLoaderFolder = onPickEmergencyLoaderFolder,
                            onPickGptFile = onPickEmergencyGptFile,
                            onPickEmergencyFfu = onPickEmergencyFfuFile,
                            onPickProgrammerFile = onPickEmergencyProgrammerFile,
                            onPickPayloadFile = onPickEmergencyPayloadFile,
                            onShareLogs = onShareLogFile
                        )

                        FlasherTab.CAB_PROBE -> CabProbeScreen(
                            cabProbeHolder = viewModel.cabProbeHolder,
                            connectedDevices = connectedDevices,
                            usbOtgPowerState = usbOtgPowerState,
                            onToggleUsbCharging = { viewModel.setUsbChargingEnabled(it) },
                            onSelectUsbChargeMode = { viewModel.selectUsbChargeMode(it) },
                            onRefreshUsbPower = { viewModel.refreshUsbPowerStatus() },
                            onScanUsb = { viewModel.scanUsbDevices() },
                            onPickCabFolder = onPickCabFolder,
                            onPickCabFiles = onPickCabFiles,
                            onPickCabZip = onPickCabZip
                        )

                        FlasherTab.ABOUT -> AboutScreen(
                            logFilePath = AppLogger.getCurrentLogFile()?.absolutePath ?: "N/A",
                            appLogLines = appLogLines,
                            onClearLog = { viewModel.clearHexLog() },
                            onShareLogs = onShareLogFile
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ConnectionBadge(
    connectedDevices: List<UsbDeviceSummary>,
    probeResult: ProbeResult?
) {
    val lumia = connectedDevices.firstOrNull { it.detectedPhoneInterface != null }
    val badgeColor = when {
        probeResult?.detectedAppType == FlashAppType.FlashApp || probeResult?.simpleIoInfo != null -> TelemetryGreen
        lumia != null -> LumiaCyan
        connectedDevices.isNotEmpty() -> TelemetryAmber
        else -> TextMuted
    }
    val badgeText = when {
        probeResult?.simpleIoInfo != null -> "SimpleIO"
        probeResult?.detectedAppType != null -> "${probeResult.detectedAppType}"
        lumia != null -> "${lumia.vidHex}:${lumia.pidHex}"
        connectedDevices.isNotEmpty() -> "${connectedDevices.size} USB"
        else -> "NO OTG"
    }

    Surface(
        color = badgeColor.copy(alpha = 0.14f),
        shape = RoundedCornerShape(50),
        border = BorderStroke(1.dp, badgeColor.copy(alpha = 0.6f))
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(badgeColor)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = badgeText,
                style = MaterialTheme.typography.labelMedium,
                color = badgeColor
            )
        }
    }
}

@Composable
private fun ProbeScreen(
    connectedDevices: List<UsbDeviceSummary>,
    selectedInterfaceByDevice: Map<String, Int?>,
    probeResult: ProbeResult?,
    isProbing: Boolean,
    usbOtgPowerState: UsbOtgPowerState,
    usbHexLog: List<HexExchangeEntry>,
    appLogLines: List<String>,
    onScanUsb: () -> Unit,
    onToggleUsbCharging: (Boolean) -> Unit,
    onSelectUsbChargeMode: (UsbOtgChargeMode) -> Unit,
    onRefreshUsbPower: () -> Unit,
    onSelectInterface: (String, Int?) -> Unit,
    onRequestPermission: (UsbDeviceSummary) -> Unit,
    onRunProbe: (UsbDeviceSummary) -> Unit,
    onSwitchRunningPhoneToFlash: (UsbDeviceSummary) -> Unit,
    onBootToNormalMode: (UsbDeviceSummary) -> Unit,
    onSwitchToFlashApp: () -> Unit,
    onSimpleIoReboot: (UsbDeviceSummary) -> Unit,
    onSimpleIoMassStorage: (UsbDeviceSummary) -> Unit,
    onClearHexLog: () -> Unit
) {
    var pendingRebootDevice by remember { mutableStateOf<UsbDeviceSummary?>(null) }
    var pendingBootToNormalDevice by remember { mutableStateOf<UsbDeviceSummary?>(null) }

    pendingRebootDevice?.let { targetDevice ->
        AlertDialog(
            onDismissRequest = { pendingRebootDevice = null },
            title = { Text("Switch running phone to Flash mode") },
            text = { Text("The phone will reboot into Flash mode. Continue?") },
            confirmButton = {
                Button(
                    onClick = {
                        val dev = targetDevice
                        pendingRebootDevice = null
                        onSwitchRunningPhoneToFlash(dev)
                    },
                    modifier = Modifier.testTag("confirm_switch_to_flash_dialog_button")
                ) {
                    Text("Continue")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingRebootDevice = null },
                    modifier = Modifier.testTag("cancel_switch_to_flash_dialog_button")
                ) {
                    Text("Cancel")
                }
            }
        )
    }

    pendingBootToNormalDevice?.let { targetDevice ->
        AlertDialog(
            onDismissRequest = { pendingBootToNormalDevice = null },
            title = { Text("Boot to Normal mode") },
            text = { Text("The phone will reboot into Normal mode. Nothing will be flashed. Continue?") },
            confirmButton = {
                Button(
                    onClick = {
                        val dev = targetDevice
                        pendingBootToNormalDevice = null
                        onBootToNormalMode(dev)
                    },
                    modifier = Modifier.testTag("confirm_boot_to_normal_dialog_button")
                ) {
                    Text("Continue")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingBootToNormalDevice = null },
                    modifier = Modifier.testTag("cancel_boot_to_normal_dialog_button")
                ) {
                    Text("Cancel")
                }
            }
        )
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .widthIn(max = 840.dp)
            .testTag("probe_screen_list"),
        contentPadding = PaddingValues(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = LumiaSurface),
                border = BorderStroke(1.dp, LumiaBorder)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.probe_title),
                                style = MaterialTheme.typography.titleMedium,
                                color = LumiaCyan
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = stringResource(R.string.probe_subtitle),
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSecondary
                            )
                        }
                        OutlinedButton(
                            onClick = onScanUsb,
                            modifier = Modifier.testTag("scan_usb_button")
                        ) {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = stringResource(R.string.cd_usb_refresh),
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.probe_scan_btn))
                        }
                    }
                }
            }
        }

        item {
            UsbOtgPowerControlCard(
                powerState = usbOtgPowerState,
                onToggleChargingEnabled = onToggleUsbCharging,
                onSelectChargeMode = onSelectUsbChargeMode,
                onRefreshStatus = onRefreshUsbPower,
                testTagPrefix = "probe_usb_power"
            )
        }

        if (connectedDevices.isEmpty()) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = LumiaSurfaceElevated),
                    border = BorderStroke(1.dp, LumiaBorder)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = stringResource(R.string.probe_no_devices),
                            style = MaterialTheme.typography.bodyMedium,
                            color = TextSecondary
                        )
                    }
                }
            }
        } else {
            items(connectedDevices, key = { it.deviceName }) { device ->
                val probedAppType = probeResult
                    ?.takeIf { it.usbDevice.deviceName == device.deviceName }
                    ?.detectedAppType
                val showBootToNormal = probedAppType == FlashAppType.FlashApp ||
                    probedAppType == FlashAppType.PhoneInfoApp ||
                    (probedAppType == null && (
                        device.detectedPhoneInterface == PhoneInterfaces.Lumia_Flash ||
                            device.detectedPhoneInterface == PhoneInterfaces.Lumia_PhoneInfo
                        ))

                UsbDeviceCard(
                    device = device,
                    selectedInterfaceId = selectedInterfaceByDevice[device.deviceName],
                    isProbing = isProbing,
                    showBootToNormalButton = showBootToNormal,
                    onSelectInterface = { interfaceId -> onSelectInterface(device.deviceName, interfaceId) },
                    onRequestPermission = { onRequestPermission(device) },
                    onRunProbe = { onRunProbe(device) },
                    onPromptSwitchRunningPhoneToFlash = { pendingRebootDevice = device },
                    onPromptBootToNormal = { pendingBootToNormalDevice = device },
                    onSimpleIoReboot = { onSimpleIoReboot(device) },
                    onSimpleIoMassStorage = { onSimpleIoMassStorage(device) }
                )
            }
        }

        if (probeResult != null) {
            item {
                ProbeTelemetryCard(
                    probeResult = probeResult,
                    isProbing = isProbing,
                    onSwitchToFlashApp = onSwitchToFlashApp,
                    onPromptBootToNormal = { pendingBootToNormalDevice = probeResult.usbDevice },
                    onSimpleIoReboot = { onSimpleIoReboot(probeResult.usbDevice) },
                    onSimpleIoMassStorage = { onSimpleIoMassStorage(probeResult.usbDevice) }
                )
            }
        }

        item {
            HexWireLogCard(
                entries = usbHexLog,
                onClear = onClearHexLog
            )
        }

        item {
            LiveMonospaceLogCard(
                title = "Live Session Log",
                logLines = appLogLines,
                placeholderText = "USB enumeration, mode switching, and NOKI/NOKV telemetry logs appear here.",
                clipboardLabel = "Lumia Probe Session Log",
                onClear = onClearHexLog,
                testTagPrefix = "probe_live_log"
            )
        }
    }
}

@Composable
private fun UsbDeviceCard(
    device: UsbDeviceSummary,
    selectedInterfaceId: Int?,
    isProbing: Boolean,
    showBootToNormalButton: Boolean,
    onSelectInterface: (Int?) -> Unit,
    onRequestPermission: () -> Unit,
    onRunProbe: () -> Unit,
    onPromptSwitchRunningPhoneToFlash: () -> Unit,
    onPromptBootToNormal: () -> Unit,
    onSimpleIoReboot: () -> Unit,
    onSimpleIoMassStorage: () -> Unit
) {
    val isLumia = device.detectedPhoneInterface != null
    val isSimpleIo062A = device.vendorId == FfuFlasher.VID_MICROSOFT &&
        device.productId == FfuFlasher.PID_MICROSOFT_SIMPLE_IO
    Card(
        colors = CardDefaults.cardColors(containerColor = LumiaSurface),
        border = BorderStroke(1.dp, if (isLumia) LumiaCyan.copy(alpha = 0.6f) else LumiaBorder),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "${device.manufacturerName ?: "USB"} ${device.productName ?: "Device"}",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        text = "VID: ${device.vidHex} • PID: ${device.pidHex} • Path: ${device.deviceName}",
                        style = MaterialTheme.typography.labelMedium,
                        color = LumiaCyan
                    )
                    Text(
                        text = "Mode: ${device.detectedPhoneInterface?.displayName ?: "Unrecognized USB Interface"}",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (isLumia) TelemetryGreen else TelemetryAmber
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = "USB Interface Chooser (Auto matches WPinternals MS OS GUIDs like NewCombiInterfaceGuid or skips MTP Class 0x06 to pick Vendor-Specific 0xFF; tap any interface below to override):",
                style = MaterialTheme.typography.labelSmall,
                color = LumiaCyan
            )
            Spacer(modifier = Modifier.height(4.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(6.dp))
                    .clickable { onSelectInterface(null) }
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                RadioButton(
                    selected = selectedInterfaceId == null,
                    onClick = { onSelectInterface(null) },
                    modifier = Modifier.testTag("interface_chooser_auto")
                )
                Text(
                    text = "Auto (MS OS GUID match -> Label MI_04 -> Normal Vendor-Specific 0xFF skipping MTP)",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (selectedInterfaceId == null) TelemetryGreen else TextSecondary
                )
            }

            device.interfaces.forEach { intf ->
                val isSelected = selectedInterfaceId == intf.id
                val classHint = when (intf.interfaceClass) {
                    0x06 -> "MTP/Still Image"
                    0x08 -> "Mass Storage"
                    0xFF -> "Vendor-Specific"
                    0x02, 0x0A -> "CDC/Serial"
                    0x03 -> "HID"
                    else -> "Class 0x${"%02X".format(intf.interfaceClass)}"
                }
                val nameSuffix = intf.name?.takeIf { it.isNotBlank() }?.let { " • \"$it\"" } ?: ""
                val altSuffix = if (intf.alternateSetting != 0) " alt=${intf.alternateSetting}" else ""
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(6.dp))
                        .background(if (isSelected) LumiaSurfaceElevated else Color.Transparent)
                        .clickable { onSelectInterface(intf.id) }
                        .padding(vertical = 4.dp, horizontal = 4.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(
                            selected = isSelected,
                            onClick = { onSelectInterface(intf.id) },
                            modifier = Modifier.testTag("interface_chooser_${intf.id}")
                        )
                        Column {
                            Text(
                                text = "IF #${intf.id}$altSuffix [$classHint]$nameSuffix (0x${"%02X".format(intf.interfaceClass)}/0x${"%02X".format(intf.interfaceSubclass)}/0x${"%02X".format(intf.interfaceProtocol)})",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (isSelected) LumiaCyan else if (intf.interfaceClass == 0xFF) TelemetryGreen else TextSecondary
                            )
                            if (intf.matchedWPinternalsGuidLabel != null || intf.msOsInterfaceGuid != null) {
                                Text(
                                    text = "GUID: ${intf.matchedWPinternalsGuidLabel ?: intf.msOsInterfaceGuid}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = LumiaCyan
                                )
                            }
                        }
                    }
                    intf.endpoints.forEach { ep ->
                        Text(
                            text = "      └─ EP 0x${"%02X".format(ep.address)} [${ep.direction} ${ep.type}] MaxPacket=${ep.maxPacketSize}B",
                            style = MaterialTheme.typography.labelSmall,
                            color = TextMuted
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (!device.hasPermission) {
                    Button(
                        onClick = onRequestPermission,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("request_usb_permission_button")
                    ) {
                        Text(stringResource(R.string.probe_request_perm_btn))
                    }
                } else {
                    Button(
                        onClick = onRunProbe,
                        enabled = !isProbing,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("run_probe_button")
                    ) {
                        if (isProbing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                        }
                        Text(stringResource(R.string.probe_identify_btn))
                    }
                }

                OutlinedButton(
                    onClick = onPromptSwitchRunningPhoneToFlash,
                    enabled = !isProbing,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("switch_running_phone_to_flash_button")
                ) {
                    Text("Switch running phone to Flash mode")
                }

                if (isSimpleIo062A) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = onSimpleIoReboot,
                            enabled = !isProbing && device.hasPermission,
                            border = BorderStroke(1.dp, LumiaCyan),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("simpleio_reboot_button")
                        ) {
                            Text("SimpleIO Reboot (0x0A)", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        OutlinedButton(
                            onClick = onSimpleIoMassStorage,
                            enabled = !isProbing && device.hasPermission,
                            border = BorderStroke(1.dp, TelemetryAmber),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("simpleio_mass_storage_button")
                        ) {
                            Text("SimpleIO Mass Storage (0x0B)", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }

                if (showBootToNormalButton) {
                    OutlinedButton(
                        onClick = onPromptBootToNormal,
                        enabled = !isProbing,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("boot_to_normal_mode_button")
                    ) {
                        Text("Boot to Normal mode")
                    }
                }
            }
        }
    }
}

@Composable
private fun ProbeTelemetryCard(
    probeResult: ProbeResult,
    isProbing: Boolean,
    onSwitchToFlashApp: () -> Unit,
    onPromptBootToNormal: () -> Unit,
    onSimpleIoReboot: () -> Unit,
    onSimpleIoMassStorage: () -> Unit
) {
    val isSimpleIoDevice = probeResult.simpleIoInfo != null ||
        (probeResult.usbDevice.vendorId == FfuFlasher.VID_MICROSOFT &&
            probeResult.usbDevice.productId == FfuFlasher.PID_MICROSOFT_SIMPLE_IO)

    Card(
        colors = CardDefaults.cardColors(containerColor = LumiaSurfaceElevated),
        border = BorderStroke(1.dp, LumiaCyan.copy(alpha = 0.5f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("probe_telemetry_card")
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (isSimpleIoDevice) {
                        "Microsoft UEFI SimpleIO Telemetry (0x045E:0x062A)"
                    } else {
                        "WPinternals Read-Only Identify Telemetry"
                    },
                    style = MaterialTheme.typography.titleMedium,
                    color = LumiaCyan,
                    modifier = Modifier.weight(1f)
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (probeResult.detectedAppType == FlashAppType.FlashApp ||
                        probeResult.detectedAppType == FlashAppType.PhoneInfoApp
                    ) {
                        OutlinedButton(
                            onClick = onPromptBootToNormal,
                            enabled = !isProbing,
                            modifier = Modifier.testTag("telemetry_boot_to_normal_mode_button")
                        ) {
                            Text("Boot to Normal mode")
                        }
                    }
                    if (probeResult.detectedAppType != null && probeResult.detectedAppType != FlashAppType.FlashApp) {
                        OutlinedButton(
                            onClick = onSwitchToFlashApp,
                            enabled = !isProbing,
                            modifier = Modifier.testTag("switch_to_flash_mode_button")
                        ) {
                            Text(stringResource(R.string.probe_switch_to_flash_btn))
                        }
                    }
                }
            }

            if (probeResult.errorMessage != null) {
                Text(
                    text = probeResult.errorMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = TelemetryRed
                )
            }

            if (isSimpleIoDevice) {
                val sio = probeResult.simpleIoInfo
                TelemetryKeyValue(
                    "SimpleIO SioId (0x01)",
                    if (sio != null) "VERIFIED (CDC DTR=1)" else "NO RESPONSE"
                )
                if (sio != null) {
                    HorizontalDivider(color = LumiaBorder, modifier = Modifier.padding(vertical = 4.dp))
                    TelemetryKeyValue("DeviceFriendlyName", sio.deviceFriendlyName.ifBlank { "(empty)" })
                    TelemetryKeyValue("curPosition (Int64 LE)", "${sio.curPosition} (0x${"%016X".format(sio.curPosition)})")
                    TelemetryKeyValue(
                        "protocolGuid",
                        "${sio.protocolGuid} (fastFlash=${sio.fastFlash}, clientVersion=${sio.clientVersion})"
                    )
                    TelemetryKeyValue("DeviceUniqueID", sio.deviceUniqueId)
                }
                HorizontalDivider(color = LumiaBorder, modifier = Modifier.padding(vertical = 4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = onSimpleIoReboot,
                        enabled = !isProbing,
                        border = BorderStroke(1.dp, LumiaCyan),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("telemetry_simpleio_reboot_button")
                    ) {
                        Text("SimpleIO Reboot (0x0A)", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    OutlinedButton(
                        onClick = onSimpleIoMassStorage,
                        enabled = !isProbing,
                        border = BorderStroke(1.dp, TelemetryAmber),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("telemetry_simpleio_mass_storage_button")
                    ) {
                        Text("SimpleIO Mass Storage (0x0B)", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            } else {
                TelemetryKeyValue("NOKI Hello Handshake", if (probeResult.uefiHelloSucceeded) "VERIFIED (NOKI)" else "NO RESPONSE")
                TelemetryKeyValue("NOKV FlashAppType", probeResult.detectedAppType?.name ?: "N/A")
            }

            probeResult.flashAppInfo?.let { info ->
                val maskInt = info.secureFfuSupportedProtocolMask.toInt()
                val syncV1 = (maskInt and FfuProtocol.ProtocolSyncV1.mask) != 0
                val syncV2 = (maskInt and FfuProtocol.ProtocolSyncV2.mask) != 0
                HorizontalDivider(color = LumiaBorder, modifier = Modifier.padding(vertical = 4.dp))
                TelemetryKeyValue("Platform ID (NOKV)", info.platformId ?: "N/A")
                TelemetryKeyValue("FlashApp Version", "${info.flashAppVersionMajor}.${info.flashAppVersionMinor} (Proto ${info.flashAppProtocolVersionMajor}.${info.flashAppProtocolVersionMinor})")
                TelemetryKeyValue("Firmware (NOKXFR FVER)", info.firmware ?: "N/A")
                TelemetryKeyValue("Root Key Hash (RRKH)", info.rkh?.let { HexConverter.convertHexToString(it, "") } ?: "N/A")
                TelemetryKeyValue("WriteBufferSize", "${info.writeBufferSize} bytes (0x${"%X".format(info.writeBufferSize.toInt())})")
                TelemetryKeyValue("eMMC / SD Sectors", "${info.emmcSizeInSectors} / ${info.sdCardSizeInSectors} sectors")
                TelemetryKeyValue(
                    "Sync Protocol Mask",
                    "0x${"%04X".format(maskInt)} (SyncV1=$syncV1, SyncV2=$syncV2)"
                )
                TelemetryKeyValue(
                    "Charge Level (NOKXFR CS)",
                    info.chargeLevelPercent?.let { "$it% (${info.chargeCurrentMa ?: 0} mA)" } ?: "N/A"
                )
                TelemetryKeyValue(
                    "UEFI SecureBoot / Flash",
                    "Authenticated=${info.uefiSecureBootEnabled} • SecureFfu=${info.secureFfuEnabled} • BootloaderSecure=${info.isBootloaderSecure}"
                )
            }

            probeResult.bootManagerInfo?.let { info ->
                HorizontalDivider(color = LumiaBorder, modifier = Modifier.padding(vertical = 4.dp))
                TelemetryKeyValue(
                    "BootManager Version",
                    "${info.bootManagerVersionMajor}.${info.bootManagerVersionMinor} (Proto ${info.bootManagerProtocolVersionMajor}.${info.bootManagerProtocolVersionMinor})"
                )
                TelemetryKeyValue(
                    "TransferSize",
                    "${info.transferSize} bytes"
                )
            }

            probeResult.phoneInfoAppInfo?.let { info ->
                HorizontalDivider(color = LumiaBorder, modifier = Modifier.padding(vertical = 4.dp))
                TelemetryKeyValue("Type Designator", info.type ?: "N/A")
                TelemetryKeyValue("Product Code (CTR)", info.productCode ?: "N/A")
                TelemetryKeyValue("IMEI", info.imei ?: "N/A")
            }

            probeResult.deviceTargetingInfo?.let { dti ->
                HorizontalDivider(color = LumiaBorder, modifier = Modifier.padding(vertical = 4.dp))
                TelemetryKeyValue(
                    "DeviceTargetingInfo (DTI)",
                    "${dti.manufacturer} • ${dti.family} • ${dti.productName} (${dti.productVersion}) • SKU=${dti.skuNumber}"
                )
            }

            if (probeResult.gptPartitions.isNotEmpty()) {
                HorizontalDivider(color = LumiaBorder, modifier = Modifier.padding(vertical = 4.dp))
                Text(
                    text = "On-Device GPT Partitions (${probeResult.gptPartitions.size} partitions via NOKT):",
                    style = MaterialTheme.typography.labelLarge,
                    color = LumiaCyan
                )
                probeResult.gptPartitions.take(12).forEach { part ->
                    Text(
                        text = "• ${part.name.padEnd(14)} [LBA 0x${"%08X".format(part.firstSector.toLong())}..0x${"%08X".format(part.lastSector.toLong())}] (${part.sizeInSectors.toLong() * 512L / 1024L} KB)",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = JetBrainsMonoFamily,
                        color = TextSecondary
                    )
                }
            }
        }
    }
}

@Composable
private fun HexWireLogCard(
    entries: List<HexExchangeEntry>,
    onClear: () -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = LumiaSurface),
        border = BorderStroke(1.dp, LumiaBorder),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "${stringResource(R.string.probe_hex_log_title)} (${entries.size})",
                    style = MaterialTheme.typography.titleSmall,
                    color = LumiaCyan
                )
                OutlinedButton(
                    onClick = onClear,
                    modifier = Modifier.testTag("clear_hex_log_button")
                ) {
                    Text(stringResource(R.string.probe_clear_log_btn))
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            if (entries.isEmpty()) {
                Text(
                    text = "No USB packets transmitted yet. Connect a Lumia and tap Run Read-Only Identify Queries.",
                    style = MaterialTheme.typography.labelMedium,
                    color = TextMuted
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    entries.takeLast(50).reversed().forEach { item ->
                        val statusColor = if (item.status.startsWith("ERR")) TelemetryRed else TelemetryGreen
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(6.dp))
                                .background(LumiaSurfaceElevated)
                                .padding(8.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "${item.timestamp}  ${item.label}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = LumiaCyan
                                )
                                Text(
                                    text = item.status,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = statusColor
                                )
                            }
                            Text(
                                text = "TX -> ${item.txHex}",
                                style = MaterialTheme.typography.labelSmall,
                                color = TextSecondary
                            )
                            Text(
                                text = "<- RX ${item.rxHex}",
                                style = MaterialTheme.typography.labelSmall,
                                color = TextMuted
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DryRunScreen(
    selectedFfuName: String?,
    isRunningDryRun: Boolean,
    dryRunTicket: DryRunTicket?,
    dryRunError: String?,
    appLogLines: List<String>,
    onClearLog: () -> Unit,
    onPickFfu: () -> Unit,
    onReRunDryRun: () -> Unit,
    onProceedToFlash: () -> Unit
) {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .widthIn(max = 840.dp)
            .testTag("dry_run_screen_list"),
        contentPadding = PaddingValues(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = LumiaSurface),
                border = BorderStroke(1.dp, LumiaBorder)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = stringResource(R.string.dry_run_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = LumiaCyan
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.dry_run_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Button(
                            onClick = onPickFfu,
                            modifier = Modifier.testTag("pick_ffu_button")
                        ) {
                            Text(stringResource(R.string.dry_run_pick_ffu_btn))
                        }
                        if (selectedFfuName != null) {
                            OutlinedButton(
                                onClick = onReRunDryRun,
                                enabled = !isRunningDryRun,
                                modifier = Modifier.testTag("rerun_dry_run_button")
                            ) {
                                Text("Re-Verify Against Phone")
                            }
                        }
                    }
                    if (selectedFfuName != null) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = "Selected FFU: $selectedFfuName",
                            style = MaterialTheme.typography.labelMedium,
                            color = LumiaCyan
                        )
                    }
                }
            }
        }

        if (isRunningDryRun) {
            item {
                Card(colors = CardDefaults.cardColors(containerColor = LumiaSurfaceElevated)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
                        Spacer(modifier = Modifier.width(12.dp))
                        Text("Streaming & parsing FFU headers + computing USB write sequence...")
                    }
                }
            }
        }

        if (dryRunError != null) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = TelemetryRed.copy(alpha = 0.12f)),
                    border = BorderStroke(1.dp, TelemetryRed)
                ) {
                    Text(
                        text = "DRY RUN Parse Error: $dryRunError",
                        style = MaterialTheme.typography.bodyMedium,
                        color = TelemetryRed,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            }
        }

        if (dryRunTicket != null) {
            item {
                DryRunSummaryCard(
                    ticket = dryRunTicket,
                    onProceedToFlash = onProceedToFlash
                )
            }

            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = LumiaSurface),
                    border = BorderStroke(1.dp, LumiaBorder)
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = "${stringResource(R.string.dry_run_write_plan_title)} (${dryRunTicket.totalPlannedWritesCount} total USB transfers)",
                            style = MaterialTheme.typography.titleSmall,
                            color = LumiaCyan
                        )
                        Text(
                            text = "0 bytes were sent to the phone. Below is every exact packet header and offset FLASH will transmit:",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        dryRunTicket.plannedWritesPreview.forEach { write ->
                            PlannedWriteRow(write = write)
                            Spacer(modifier = Modifier.height(6.dp))
                        }
                    }
                }
            }
        }
        item {
            LiveMonospaceLogCard(
                title = "Dry Run Session Log",
                logLines = appLogLines,
                placeholderText = "Pick a .ffu file to stream-parse headers and inspect Platform ID compatibility.",
                clipboardLabel = "Lumia Dry Run Log",
                onClear = onClearLog,
                testTagPrefix = "dry_run_live_log"
            )
        }
    }
}

@Composable
private fun DryRunSummaryCard(
    ticket: DryRunTicket,
    onProceedToFlash: () -> Unit
) {
    val isPlatformMismatch = !ticket.isPlatformMatched && ticket.phoneUsbDeviceName != "NONE" && ticket.phonePlatformId.isNotBlank() && !ticket.phonePlatformId.startsWith("UNKNOWN")
    val statusColor = when {
        ticket.isReadyToFlash -> TelemetryGreen
        isPlatformMismatch -> TelemetryRed
        else -> TelemetryAmber
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = LumiaSurfaceElevated),
        border = BorderStroke(if (isPlatformMismatch) 2.dp else 1.dp, statusColor),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("dry_run_summary_card")
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = when {
                        ticket.isReadyToFlash -> "DRY RUN VERIFIED: FFU MATCHES PHONE"
                        isPlatformMismatch -> "PLATFORM ID MISMATCH — FLASH BLOCKED"
                        else -> "DRY RUN PARSED (FLASH LOCKED UNTIL MATCHED)"
                    },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = statusColor,
                    modifier = Modifier.weight(1f)
                )
                if (ticket.isReadyToFlash) {
                    Button(
                        onClick = onProceedToFlash,
                        colors = ButtonDefaults.buttonColors(containerColor = TelemetryGreen, contentColor = Color.Black),
                        modifier = Modifier.testTag("proceed_to_flash_button")
                    ) {
                        Text("Open FLASH Screen")
                    }
                }
            }

            if (ticket.mismatchOrBlockerReason != null) {
                val warnColor = if (isPlatformMismatch) TelemetryRed else TelemetryAmber
                Surface(
                    color = warnColor.copy(alpha = 0.16f),
                    shape = RoundedCornerShape(6.dp),
                    border = BorderStroke(1.5.dp, warnColor),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("dry_run_blocker_banner")
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        Icon(
                            imageVector = Icons.Default.Warning,
                            contentDescription = "Warning",
                            tint = warnColor,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = ticket.mismatchOrBlockerReason,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = if (isPlatformMismatch) FontWeight.Bold else FontWeight.Normal,
                            color = warnColor
                        )
                    }
                }
            }

            if (ticket.hasBatteryWarning) {
                Surface(
                    color = TelemetryRed.copy(alpha = 0.15f),
                    shape = RoundedCornerShape(6.dp),
                    border = BorderStroke(1.dp, TelemetryRed)
                ) {
                    Text(
                        text = "LOW BATTERY WARNING: Phone charge level is ${ticket.phoneChargePercent}%. Charge the Lumia battery above 50% before flashing.",
                        style = MaterialTheme.typography.bodySmall,
                        color = TelemetryRed,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }

            TelemetryKeyValue("FFU Platform ID(s)", ticket.ffuPlatformId)
            TelemetryKeyValue("Phone Platform ID", ticket.phonePlatformId)
            TelemetryKeyValue("FFU Firmware Version", ticket.ffuFirmwareVersion ?: "N/A")
            TelemetryKeyValue("FFU Total Size", "${ticket.ffuTotalSize} B (${"%.2f".format(ticket.ffuTotalSize / (1024.0 * 1024.0))} MB)")
            TelemetryKeyValue("Combined Header Size", "0x${"%X".format(ticket.ffuHeaderSize)} (${ticket.ffuHeaderSize} B)")
            TelemetryKeyValue("Payload Size", "0x${"%X".format(ticket.ffuPayloadSize)} (${ticket.ffuPayloadSize} B)")
            TelemetryKeyValue("FFU ChunkSize", "0x${"%X".format(ticket.ffuChunkSize)} (${ticket.ffuChunkSize / 1024} KB)")
            TelemetryKeyValue(
                "Selected Flash Protocol",
                when {
                    ticket.useSimpleIoProtocol -> "Microsoft UEFI SimpleIO (SioFlash 0x02 -> 16KB Framed -> SioReboot 0x0A)"
                    ticket.useProtocolSyncV2 -> "ProtocolSyncV2 (NOKXFS 0x0004 / Subblock 0x1B)"
                    else -> "ProtocolSyncV1 (NOKXFS 0x0001 / Subblock 0x0C)"
                }
            )
            TelemetryKeyValue("Streaming Transfer Size", "${ticket.transferSize} B (${ticket.transferSize / 1024} KB per packet)")
            TelemetryKeyValue("FlashOptions Byte", "0x${"%02X".format(ticket.flashOptionsByte)} (BootloaderSecure=${ticket.phoneBootloaderSecure})")
            TelemetryKeyValue(
                "Total Planned USB Writes",
                if (ticket.useSimpleIoProtocol) {
                    "${ticket.totalPlannedWritesCount} (1 SioFlash + ${ticket.totalPayloadChunks} Framed Packets + 1 EOF + 1 SioReboot)"
                } else {
                    "${ticket.totalPlannedWritesCount} (1 Header + ${ticket.totalPayloadChunks} Payload Chunks + 1 NOKR Reset)"
                }
            )
            TelemetryKeyValue("FFU GPT Partitions", "${ticket.gptPartitions.size} partitions parsed from Image")
        }
    }
}

@Composable
private fun PlannedWriteRow(write: PlannedFlashWrite) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .background(LumiaSurfaceElevated)
            .padding(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "WRITE #${write.index} • ${write.commandName}",
                style = MaterialTheme.typography.labelMedium,
                color = LumiaCyan
            )
            Text(
                text = "${write.progressByte}%",
                style = MaterialTheme.typography.labelMedium,
                color = TelemetryGreen
            )
        }
        Text(
            text = "C# Port: ${write.cSharpMethod} • FileOffset=0x${"%08X".format(write.ffuFileOffset)} • Payload=${write.payloadBytes}B • Packet=${write.totalUsbPacketBytes}B",
            style = MaterialTheme.typography.labelSmall,
            color = TextSecondary
        )
        Text(
            text = "HDR HEX: ${write.packetHeaderHex}",
            style = MaterialTheme.typography.labelSmall,
            color = TextMuted
        )
    }
}

@Composable
private fun FlashScreen(
    dryRunTicket: DryRunTicket?,
    isFlashUnlocked: Boolean,
    confirmText: String,
    onConfirmTextChange: (String) -> Unit,
    telemetry: FlashServiceTelemetry,
    appLogLines: List<String>,
    onClearLog: () -> Unit,
    onExecuteFlash: () -> Unit,
    onCancelFlash: () -> Unit,
    onShareLogs: () -> Unit
) {
    val isTypedConfirmed = confirmText == "FLASH"
    var showFlashConfirmDialog by remember { mutableStateOf(false) }

    if (showFlashConfirmDialog && dryRunTicket != null) {
        AlertDialog(
            onDismissRequest = { showFlashConfirmDialog = false },
            icon = {
                Icon(
                    imageVector = Icons.Default.Warning,
                    contentDescription = "FFU Flash Warning",
                    tint = TelemetryRed
                )
            },
            title = { Text("Confirm UEFI FFU Flash", color = TelemetryRed) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Flashing '${dryRunTicket.ffuDisplayName}' will ERASE and OVERWRITE the Lumia OS partitions on your phone.",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = TelemetryRed
                    )
                    Text(
                        text = "• Verified Platform ID: ${dryRunTicket.phonePlatformId}\n" +
                            "• Ensure Lumia battery is above 50% (reported: ${dryRunTicket.phoneChargePercent?.let { "$it%" } ?: "Unknown"})\n" +
                            "• Do NOT unplug USB OTG during transfer. Keep screen on.",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        showFlashConfirmDialog = false
                        onExecuteFlash()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = TelemetryRed),
                    modifier = Modifier.testTag("confirm_ffu_flash_dialog_button")
                ) {
                    Text("START FLASH", color = Color.White, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showFlashConfirmDialog = false },
                    modifier = Modifier.testTag("cancel_ffu_flash_dialog_button")
                ) {
                    Text("Cancel")
                }
            }
        )
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .widthIn(max = 840.dp)
            .testTag("flash_screen_list"),
        contentPadding = PaddingValues(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = LumiaSurface),
                border = BorderStroke(1.dp, if (isFlashUnlocked) TelemetryGreen else LumiaBorder)
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = stringResource(R.string.flash_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = LumiaCyan
                    )

                    if (!isFlashUnlocked && !telemetry.isFlashing) {
                        Surface(
                            color = TelemetryAmber.copy(alpha = 0.14f),
                            shape = RoundedCornerShape(8.dp),
                            border = BorderStroke(1.dp, TelemetryAmber)
                        ) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                Text(
                                    text = stringResource(R.string.flash_locked_hint),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = TelemetryAmber,
                                    fontWeight = FontWeight.SemiBold
                                )
                                if (dryRunTicket?.mismatchOrBlockerReason != null) {
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(
                                        text = "Reason: ${dryRunTicket.mismatchOrBlockerReason}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (!dryRunTicket.isPlatformMatched) TelemetryRed else TextSecondary
                                    )
                                }
                            }
                        }
                    }

                    if (dryRunTicket != null) {
                        TelemetryKeyValue("Verified FFU File", dryRunTicket.ffuDisplayName)
                        TelemetryKeyValue("Target Platform ID", "${dryRunTicket.ffuPlatformId} -> ${dryRunTicket.phonePlatformId}")
                        TelemetryKeyValue(
                            "Flash Transport",
                            if (dryRunTicket.useSimpleIoProtocol) "SimpleIO SioFlash (0x02) [0x045E:0x062A]" else "Nokia UEFI NOKXFS"
                        )
                        TelemetryKeyValue("Transfer Chunk Size", "${dryRunTicket.transferSize / 1024} KB (${dryRunTicket.totalPlannedWritesCount} writes)")
                        TelemetryKeyValue("Phone Battery", dryRunTicket.phoneChargePercent?.let { "$it%" } ?: "Unknown")
                    }

                    OutlinedTextField(
                        value = confirmText,
                        onValueChange = onConfirmTextChange,
                        enabled = isFlashUnlocked && !telemetry.isFlashing,
                        label = { Text(stringResource(R.string.flash_confirm_label)) },
                        placeholder = { Text(stringResource(R.string.flash_confirm_placeholder)) },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("flash_confirm_input")
                    )

                    Button(
                        onClick = { showFlashConfirmDialog = true },
                        enabled = isFlashUnlocked && isTypedConfirmed && !telemetry.isFlashing,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = TelemetryGreen,
                            contentColor = Color.Black
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(50.dp)
                            .testTag("execute_flash_button")
                    ) {
                        Text(
                            text = stringResource(R.string.flash_execute_btn),
                            style = MaterialTheme.typography.labelLarge
                        )
                    }

                    if (telemetry.isFlashing) {
                        OutlinedButton(
                            onClick = onCancelFlash,
                            border = BorderStroke(1.5.dp, TelemetryRed),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("cancel_flash_between_blocks_button")
                        ) {
                            Icon(Icons.Default.Cancel, contentDescription = null, tint = TelemetryRed, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Cancel Flash (Between Blocks)", color = TelemetryRed, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }

        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = LumiaSurfaceElevated),
                border = BorderStroke(1.dp, LumiaBorder)
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Foreground Service Telemetry (Android 14 connectedDevice + WakeLock)",
                        style = MaterialTheme.typography.titleSmall,
                        color = LumiaCyan
                    )
                    Text(
                        text = telemetry.stageText,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (telemetry.lastResult?.succeeded == false) TelemetryRed else TextSecondary
                    )
                    LinearProgressIndicator(
                        progress = { (telemetry.percentage / 100f).coerceIn(0f, 1f) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(10.dp)
                            .clip(RoundedCornerShape(5.dp))
                            .testTag("flash_progress_bar"),
                        color = LumiaCyan
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "${telemetry.percentage}% • ${telemetry.bytesWritten / (1024 * 1024)} / ${telemetry.totalBytes / (1024 * 1024)} MB",
                            style = MaterialTheme.typography.labelMedium
                        )
                        Text(
                            text = "${"%.2f".format(telemetry.speedMbps)} MB/s • Retries: ${telemetry.retriesUsed}" +
                                (telemetry.etaSeconds?.let { " • ETA: ${it}s" } ?: ""),
                            style = MaterialTheme.typography.labelMedium,
                            color = LumiaCyan
                        )
                    }

                    telemetry.lastResult?.let { res ->
                        HorizontalDivider(color = LumiaBorder, modifier = Modifier.padding(vertical = 6.dp))
                        if (res.succeeded) {
                            Text(
                                text = "FLASH COMPLETED SUCCESSFULLY: ${res.bytesFlashed} bytes written in ${res.elapsedMs / 1000.0}s (${"%.2f".format(res.averageSpeedMbps)} MB/s).",
                                style = MaterialTheme.typography.bodyMedium,
                                color = TelemetryGreen
                            )
                        } else {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(TelemetryRed.copy(alpha = 0.14f))
                                    .padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    text = "FLASH STOPPED: ${res.errorMessage}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = TelemetryRed,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = "Failed Offset: 0x${"%08X".format(res.lastOffsetBytes ?: 0L)} (${res.lastOffsetBytes ?: 0L} bytes)",
                                    style = MaterialTheme.typography.labelMedium
                                )
                                Text(
                                    text = "Last Command Sent: ${res.lastCommandHex ?: "N/A"}",
                                    style = MaterialTheme.typography.labelSmall
                                )
                                Text(
                                    text = "Last Response Received: ${res.lastResponseHex ?: "N/A"}",
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                        }

                        OutlinedButton(
                            onClick = onShareLogs,
                            modifier = Modifier.testTag("flash_share_log_button")
                        ) {
                            Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.share_log_btn))
                        }
                    }
                }
            }
        }

        item {
            LiveMonospaceLogCard(
                title = "UEFI FFU Flash Live Log",
                logLines = appLogLines,
                placeholderText = "Live NOKXFS / NOKF / NOKR streaming telemetry appears here.",
                clipboardLabel = "Lumia FFU Flash Log",
                onClear = if (!telemetry.isFlashing) onClearLog else null,
                testTagPrefix = "flash_live_log"
            )
        }
    }
}

@Composable
private fun AboutScreen(
    logFilePath: String,
    appLogLines: List<String>,
    onClearLog: () -> Unit,
    onShareLogs: () -> Unit
) {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .widthIn(max = 840.dp)
            .testTag("about_screen_list"),
        contentPadding = PaddingValues(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = LumiaSurface),
                border = BorderStroke(1.dp, LumiaCyan.copy(alpha = 0.5f))
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = stringResource(R.string.about_title),
                        style = MaterialTheme.typography.titleLarge,
                        color = LumiaCyan
                    )
                    Text(
                        text = stringResource(R.string.about_credit_lead),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        text = stringResource(R.string.about_winusbnet_credit),
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary
                    )
                    Text(
                        text = stringResource(R.string.about_ufp_credit),
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary
                    )
                    HorizontalDivider(color = LumiaBorder)
                    Text(
                        text = stringResource(R.string.about_mit_license),
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = JetBrainsMonoFamily,
                        color = TextSecondary
                    )
                }
            }
        }

        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = LumiaSurfaceElevated),
                border = BorderStroke(1.dp, LumiaBorder)
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Timestamped Session Log File",
                        style = MaterialTheme.typography.titleSmall,
                        color = LumiaCyan
                    )
                    Text(
                        text = logFilePath,
                        style = MaterialTheme.typography.labelSmall,
                        color = TextSecondary
                    )
                    Button(
                        onClick = onShareLogs,
                        modifier = Modifier.testTag("about_share_log_button")
                    ) {
                        Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.share_log_btn))
                    }
                }
            }
        }

        item {
            LiveMonospaceLogCard(
                title = "Full Session Log",
                logLines = appLogLines,
                placeholderText = "Session log lines appear here.",
                clipboardLabel = "Lumia FFU Flasher Session Log",
                onClear = onClearLog,
                testTagPrefix = "about_live_log"
            )
        }
    }
}

@Composable
private fun TelemetryKeyValue(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = TextSecondary,
            modifier = Modifier.weight(0.38f)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(0.62f)
        )
    }
}
