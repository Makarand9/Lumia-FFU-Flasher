package com.example.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.emergency.EdlChipMode
import com.example.emergency.EmergencyDryRunTicket
import com.example.emergency.EmergencyProtocolPath
import com.example.emergency.LoaderEvaluation
import com.example.emergency.LoaderMatchStatus
import com.example.emergency.PathAFlashMode
import com.example.emergency.PathBFlashMode
import com.example.emergency.QualcommRoleSelection
import com.example.emergency.TrackedQualcommRole
import com.example.service.EmergencyFlashServiceTelemetry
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
import com.example.util.HexExchangeEntry

/**
 * Container for the new EMERGENCY (Qualcomm 9008 / 9006) tab with strictly gated progression:
 * 1. EMERGENCY PROBE (read-only) -> 2. DRY RUN (0 USB bytes) -> 3. EMERGENCY FLASH (dialog + "EMERGENCY").
 */
@Composable
fun EmergencyScreen(
    emergencyHolder: EmergencyStateHolder,
    connectedDevices: List<UsbDeviceSummary>,
    usbHexLog: List<HexExchangeEntry>,
    appLogLines: List<String>,
    onScanUsb: () -> Unit,
    onRequestPermission: (UsbDeviceSummary) -> Unit,
    onClearHexLog: () -> Unit,
    onPickLoaderFiles: () -> Unit,
    onPickLoaderFolder: () -> Unit,
    onPickGptFile: () -> Unit,
    onPickEmergencyFfu: () -> Unit,
    onPickProgrammerFile: () -> Unit,
    onPickPayloadFile: () -> Unit,
    onShareLogs: () -> Unit
) {
    val state by emergencyHolder.uiState.collectAsStateWithLifecycle()
    val trackedRole by emergencyHolder.trackedRole.collectAsStateWithLifecycle()
    val telemetry by emergencyHolder.emergencyTelemetry.collectAsStateWithLifecycle()

    val emergencyDevices = remember(connectedDevices) {
        emergencyHolder.orchestrator.findEmergencyDevices(connectedDevices)
    }
    val activeDevice = emergencyDevices.firstOrNull()
    val isDryRunUnlocked = emergencyHolder.isDryRunUnlocked(state)
    val isFlashUnlocked = emergencyHolder.isFlashUnlocked(state, activeDevice, telemetry)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .widthIn(max = 840.dp)
            .testTag("emergency_tab_root")
    ) {
        // 3-step unlock bar: PROBE -> DRY RUN -> FLASH
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 10.dp, bottom = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            EmergencyStepPill(
                label = EmergencySubScreen.PROBE.title,
                selected = state.activeSubScreen == EmergencySubScreen.PROBE,
                unlocked = true,
                completed = isDryRunUnlocked,
                modifier = Modifier
                    .weight(1f)
                    .testTag("emergency_step_probe"),
                onClick = { emergencyHolder.selectSubScreen(EmergencySubScreen.PROBE) }
            )
            EmergencyStepPill(
                label = EmergencySubScreen.DRY_RUN.title,
                selected = state.activeSubScreen == EmergencySubScreen.DRY_RUN,
                unlocked = isDryRunUnlocked,
                completed = isFlashUnlocked,
                modifier = Modifier
                    .weight(1f)
                    .testTag("emergency_step_dry_run"),
                onClick = {
                    if (isDryRunUnlocked) {
                        emergencyHolder.selectSubScreen(EmergencySubScreen.DRY_RUN)
                    }
                }
            )
            EmergencyStepPill(
                label = EmergencySubScreen.FLASH.title,
                selected = state.activeSubScreen == EmergencySubScreen.FLASH,
                unlocked = isFlashUnlocked || telemetry.isFlashing || telemetry.lastResult != null,
                completed = telemetry.lastResult?.succeeded == true,
                modifier = Modifier
                    .weight(1f)
                    .testTag("emergency_step_flash"),
                onClick = {
                    if (isFlashUnlocked || telemetry.isFlashing || telemetry.lastResult != null) {
                        emergencyHolder.selectSubScreen(EmergencySubScreen.FLASH)
                    }
                }
            )
        }

        when (state.activeSubScreen) {
            EmergencySubScreen.PROBE -> EmergencyProbeSubScreen(
                state = state,
                trackedRole = trackedRole,
                emergencyDevices = emergencyDevices,
                usbHexLog = usbHexLog,
                appLogLines = appLogLines,
                isDryRunUnlocked = isDryRunUnlocked,
                onScanUsb = onScanUsb,
                onRequestPermission = onRequestPermission,
                onSelectEdlChipMode = { emergencyHolder.selectEdlChipMode(it) },
                onSelectProtocolPath = { emergencyHolder.selectProtocolPath(it) },
                onSelectRoleOverride = { emergencyHolder.selectRoleOverride(it) },
                onRunProbe = { emergencyHolder.runEmergencyProbe(it) },
                onPickLoaderFiles = onPickLoaderFiles,
                onPickLoaderFolder = onPickLoaderFolder,
                onSelectLoader = { emergencyHolder.selectLoader(it) },
                onClearHexLog = onClearHexLog,
                onProceedToDryRun = { emergencyHolder.selectSubScreen(EmergencySubScreen.DRY_RUN) }
            )

            EmergencySubScreen.DRY_RUN -> EmergencyDryRunSubScreen(
                state = state,
                activeDevice = activeDevice,
                selectedLoader = emergencyHolder.currentSelectedLoader(state),
                isFlashUnlocked = isFlashUnlocked,
                appLogLines = appLogLines,
                onClearLog = onClearHexLog,
                onSelectPathAMode = { emergencyHolder.selectPathAMode(it) },
                onSelectPathBMode = { emergencyHolder.selectPathBMode(it) },
                onPickGptFile = onPickGptFile,
                onPickEmergencyFfu = onPickEmergencyFfu,
                onPickProgrammerFile = onPickProgrammerFile,
                onPickPayloadFile = onPickPayloadFile,
                onRunDryRun = { dev -> emergencyHolder.runEmergencyDryRun(dev) },
                onProceedToFlash = { emergencyHolder.selectSubScreen(EmergencySubScreen.FLASH) }
            )

            EmergencySubScreen.FLASH -> EmergencyFlashSubScreen(
                ticket = state.dryRunTicket,
                isFlashUnlocked = isFlashUnlocked,
                telemetry = telemetry,
                appLogLines = appLogLines,
                onClearLog = onClearHexLog,
                onConfirmEmergencyFlash = { typed ->
                    emergencyHolder.startEmergencyFlash(activeDevice, typed)
                },
                onShareLogs = onShareLogs
            )
        }
    }
}

@Composable
private fun EmergencyStepPill(
    label: String,
    selected: Boolean,
    unlocked: Boolean,
    completed: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val borderColor = when {
        selected -> LumiaCyan
        completed -> TelemetryGreen.copy(alpha = 0.7f)
        unlocked -> LumiaBorder
        else -> LumiaBorder.copy(alpha = 0.4f)
    }
    val bgColor = when {
        selected -> LumiaCyan.copy(alpha = 0.16f)
        unlocked -> LumiaSurface
        else -> LumiaSurface.copy(alpha = 0.5f)
    }
    val contentColor = when {
        selected -> LumiaCyan
        completed -> TelemetryGreen
        unlocked -> TextSecondary
        else -> TextMuted
    }
    Surface(
        color = bgColor,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, borderColor),
        modifier = modifier
            .height(48.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(enabled = unlocked, onClick = onClick)
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            if (!unlocked) {
                Icon(
                    imageVector = Icons.Default.Lock,
                    contentDescription = "Locked",
                    tint = TextMuted,
                    modifier = Modifier.size(14.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
            } else if (completed) {
                Icon(
                    imageVector = Icons.Default.CheckCircle,
                    contentDescription = "Unlocked",
                    tint = TelemetryGreen,
                    modifier = Modifier.size(14.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                color = contentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun EmergencyProbeSubScreen(
    state: EmergencyUiState,
    trackedRole: TrackedQualcommRole,
    emergencyDevices: List<UsbDeviceSummary>,
    usbHexLog: List<HexExchangeEntry>,
    appLogLines: List<String>,
    isDryRunUnlocked: Boolean,
    onScanUsb: () -> Unit,
    onRequestPermission: (UsbDeviceSummary) -> Unit,
    onSelectEdlChipMode: (EdlChipMode) -> Unit,
    onSelectProtocolPath: (EmergencyProtocolPath) -> Unit,
    onSelectRoleOverride: (QualcommRoleSelection) -> Unit,
    onRunProbe: (UsbDeviceSummary) -> Unit,
    onPickLoaderFiles: () -> Unit,
    onPickLoaderFolder: () -> Unit,
    onSelectLoader: (String) -> Unit,
    onClearHexLog: () -> Unit,
    onProceedToDryRun: () -> Unit
) {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .testTag("emergency_probe_list"),
        contentPadding = PaddingValues(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = LumiaSurface),
                border = BorderStroke(1.dp, TelemetryAmber.copy(alpha = 0.6f))
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "1. EMERGENCY PROBE (Qualcomm 9008 / 9006)",
                                style = MaterialTheme.typography.titleMedium,
                                color = TelemetryAmber
                            )
                            Text(
                                text = "Read-only: detects 0x05C6:0x9008 / 0x9006, reads Root Key Hash via WPinternals read-only calls, and matches loader files by RKH. Sends nothing else.",
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSecondary
                            )
                        }
                        OutlinedButton(
                            onClick = onScanUsb,
                            modifier = Modifier.testTag("emergency_scan_usb_button")
                        ) {
                            Icon(Icons.Default.Refresh, contentDescription = "Scan USB", modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Scan")
                        }
                    }

                    HorizontalDivider(color = LumiaBorder)

                    Text(
                        text = "Chipset Generation / EDL Mode:",
                        style = MaterialTheme.typography.labelMedium,
                        color = LumiaCyan
                    )
                    EdlChipMode.entries.forEach { mode ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(6.dp))
                                .clickable { onSelectEdlChipMode(mode) }
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = state.edlChipMode == mode,
                                onClick = { onSelectEdlChipMode(mode) },
                                modifier = Modifier.testTag("emergency_chip_mode_${mode.name.lowercase()}")
                            )
                            Column {
                                Text(
                                    text = mode.label,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = if (state.edlChipMode == mode) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (state.edlChipMode == mode) TelemetryGreen else TextSecondary
                                )
                                Text(
                                    text = mode.subtitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TextMuted
                                )
                            }
                        }
                    }

                    HorizontalDivider(color = LumiaBorder)

                    Text(
                        text = "Protocol Path (0x05C6:0x9008 is shared by both paths):",
                        style = MaterialTheme.typography.labelMedium,
                        color = LumiaCyan
                    )
                    EmergencyProtocolPath.entries.forEach { path ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(6.dp))
                                .clickable { onSelectProtocolPath(path) }
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = state.protocolPath == path,
                                onClick = { onSelectProtocolPath(path) },
                                modifier = Modifier.testTag("emergency_path_${path.name.lowercase()}")
                            )
                            Text(
                                text = path.label,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (state.protocolPath == path) LumiaCyan else TextSecondary
                            )
                        }
                    }

                    HorizontalDivider(color = LumiaBorder)

                    Text(
                        text = "Download vs Flash Role (Tracked: ${trackedRole.label})",
                        style = MaterialTheme.typography.labelMedium,
                        color = LumiaCyan
                    )
                    Text(
                        text = "Android lacks Windows driver bus names (QHSUSB_DLOAD vs QHSUSB_ARMPRG). Auto tracks loader launch -> re-enumeration; override below if unsure.",
                        style = MaterialTheme.typography.labelSmall,
                        color = TextMuted
                    )
                    QualcommRoleSelection.entries.forEach { sel ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(6.dp))
                                .clickable { onSelectRoleOverride(sel) }
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = state.roleSelection == sel,
                                onClick = { onSelectRoleOverride(sel) },
                                modifier = Modifier.testTag("emergency_role_${sel.name.lowercase()}")
                            )
                            Text(
                                text = sel.label,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (state.roleSelection == sel) TelemetryGreen else TextSecondary
                            )
                        }
                    }
                }
            }
        }

        if (emergencyDevices.isEmpty()) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = LumiaSurfaceElevated),
                    border = BorderStroke(1.dp, LumiaBorder)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = "No Qualcomm 9008 / 9006 device detected.",
                            style = MaterialTheme.typography.titleSmall,
                            color = TelemetryAmber
                        )
                        Text(
                            text = "Connect a Qualcomm Emergency device (VID 0x05C6, PID 0x9008 or 0x9006) via USB OTG and tap Scan.",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary
                        )
                    }
                }
            }
        } else {
            items(emergencyDevices, key = { it.deviceName }) { dev ->
                Card(
                    colors = CardDefaults.cardColors(containerColor = LumiaSurface),
                    border = BorderStroke(1.dp, TelemetryAmber.copy(alpha = 0.7f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "${dev.manufacturerName ?: "Qualcomm"} ${dev.productName ?: "Emergency 9008/9006"}",
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            text = "VID: ${dev.vidHex} • PID: ${dev.pidHex} • ${dev.deviceName}",
                            style = MaterialTheme.typography.labelMedium,
                            fontFamily = JetBrainsMonoFamily,
                            color = LumiaCyan
                        )
                        if (!dev.hasPermission) {
                            Button(
                                onClick = { onRequestPermission(dev) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("emergency_request_perm_button")
                            ) {
                                Text("Grant USB Permission (0x05C6)")
                            }
                        } else {
                            Button(
                                onClick = { onRunProbe(dev) },
                                enabled = !state.isProbing,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("emergency_run_probe_button")
                            ) {
                                if (state.isProbing) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                    Spacer(modifier = Modifier.width(8.dp))
                                }
                                Text("Read Root Key Hash (Read-Only Probe)")
                            }
                        }
                    }
                }
            }
        }

        state.probeResult?.let { probe ->
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = LumiaSurfaceElevated),
                    border = BorderStroke(1.dp, if (probe.succeeded) TelemetryGreen else TelemetryRed),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("emergency_probe_result_card")
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = if (probe.succeeded) "Emergency Probe Result" else "Emergency Probe Failed",
                            style = MaterialTheme.typography.titleSmall,
                            color = if (probe.succeeded) TelemetryGreen else TelemetryRed
                        )
                        Text(
                            text = "Role: ${probe.effectiveRole.label}",
                            style = MaterialTheme.typography.labelMedium,
                            color = LumiaCyan
                        )
                        if (probe.rootKeyHashHex != null) {
                            Text(
                                text = "Device RKH (SHA-256):",
                                style = MaterialTheme.typography.labelSmall,
                                color = TextMuted
                            )
                            Text(
                                text = probe.rootKeyHashHex,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = JetBrainsMonoFamily,
                                color = TelemetryGreen
                            )
                        }
                        if (probe.errorMessage != null) {
                            Text(
                                text = probe.errorMessage,
                                style = MaterialTheme.typography.bodySmall,
                                color = TelemetryRed
                            )
                        }
                        probe.notes.forEach { note ->
                            Text(
                                text = "• $note",
                                style = MaterialTheme.typography.labelSmall,
                                color = TextSecondary
                            )
                        }
                        if (isDryRunUnlocked) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Button(
                                onClick = onProceedToDryRun,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("emergency_proceed_to_dry_run_button")
                            ) {
                                Text("Continue to 2. DRY RUN")
                            }
                        }
                    }
                }
            }
        }

        // Loader RKH Matching Card
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = LumiaSurface),
                border = BorderStroke(1.dp, LumiaBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Loader / Programmer RKH Matcher (SAF)",
                        style = MaterialTheme.typography.titleSmall,
                        color = LumiaCyan
                    )
                    Text(
                        text = "Pick .hex / .ede / .mbn loader files or a loader folder via Storage Access Framework to verify RKH MATCH / NO MATCH against the phone.",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = onPickLoaderFiles,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("emergency_pick_loader_files_button")
                        ) {
                            Text("Pick File(s)")
                        }
                        OutlinedButton(
                            onClick = onPickLoaderFolder,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("emergency_pick_loader_folder_button")
                        ) {
                            Text("Pick Folder")
                        }
                    }

                    if (state.isEvaluatingLoaders) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    state.fileError?.let { err ->
                        Text(text = err, style = MaterialTheme.typography.bodySmall, color = TelemetryRed)
                    }

                    state.loaderEvaluations.forEach { eval ->
                        LoaderEvaluationRow(
                            eval = eval,
                            selected = state.selectedLoaderUri == eval.uriString,
                            onSelect = { onSelectLoader(eval.uriString) }
                        )
                    }
                }
            }
        }

        // Hex Log Card
        item {
            EmergencyHexLogCard(
                entries = usbHexLog,
                onClear = onClearHexLog
            )
        }

        item {
            LiveMonospaceLogCard(
                title = "Emergency 9008 Live Session Log",
                logLines = appLogLines,
                placeholderText = "Connect a Qualcomm 9008 device and run Read-Only Probe.",
                clipboardLabel = "Lumia Emergency 9008 Log",
                onClear = onClearHexLog,
                testTagPrefix = "emergency_probe_live_log"
            )
        }
    }
}

@Composable
private fun LoaderEvaluationRow(
    eval: LoaderEvaluation,
    selected: Boolean,
    onSelect: () -> Unit
) {
    val badgeColor = when (eval.matchStatus) {
        LoaderMatchStatus.MATCH -> TelemetryGreen
        LoaderMatchStatus.MATCH_ENGINEERING_BLANK_RKH -> TelemetryAmber
        LoaderMatchStatus.NO_MATCH -> TelemetryRed
        LoaderMatchStatus.PARSE_ERROR -> TextMuted
    }
    val badgeLabel = when (eval.matchStatus) {
        LoaderMatchStatus.MATCH -> "MATCH"
        LoaderMatchStatus.MATCH_ENGINEERING_BLANK_RKH -> "BLANK RKH"
        LoaderMatchStatus.NO_MATCH -> "NO MATCH"
        LoaderMatchStatus.PARSE_ERROR -> "ERROR"
    }

    Surface(
        color = if (selected) LumiaSurfaceElevated else Color.Transparent,
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(1.dp, if (selected) LumiaCyan else LumiaBorder),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onSelect)
    ) {
        Row(
            modifier = Modifier.padding(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            RadioButton(
                selected = selected,
                onClick = onSelect,
                modifier = Modifier.testTag("emergency_loader_radio_${eval.displayName}")
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = eval.displayName,
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Surface(
                        color = badgeColor.copy(alpha = 0.16f),
                        shape = RoundedCornerShape(4.dp),
                        border = BorderStroke(1.dp, badgeColor)
                    ) {
                        Text(
                            text = badgeLabel,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = badgeColor,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
                Text(
                    text = eval.detail,
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary
                )
                if (eval.extractedRkhHex != null) {
                    Text(
                        text = "RKH: ${eval.extractedRkhHex}",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = JetBrainsMonoFamily,
                        color = TextMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun EmergencyDryRunSubScreen(
    state: EmergencyUiState,
    activeDevice: UsbDeviceSummary?,
    selectedLoader: LoaderEvaluation?,
    isFlashUnlocked: Boolean,
    appLogLines: List<String>,
    onClearLog: () -> Unit,
    onSelectPathAMode: (PathAFlashMode) -> Unit,
    onSelectPathBMode: (PathBFlashMode) -> Unit,
    onPickGptFile: () -> Unit,
    onPickEmergencyFfu: () -> Unit,
    onPickProgrammerFile: () -> Unit,
    onPickPayloadFile: () -> Unit,
    onRunDryRun: (UsbDeviceSummary) -> Unit,
    onProceedToFlash: () -> Unit
) {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .testTag("emergency_dry_run_list"),
        contentPadding = PaddingValues(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = LumiaSurface),
                border = BorderStroke(1.dp, LumiaBorder)
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "2. EMERGENCY DRY RUN (Sends 0 USB Bytes)",
                        style = MaterialTheme.typography.titleMedium,
                        color = LumiaCyan
                    )
                    Text(
                        text = "Active path: ${state.protocolPath.label}. Select model files via SAF, then generate a complete write plan. Nothing is transmitted to the phone.",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary
                    )

                    HorizontalDivider(color = LumiaBorder)

                    when (state.protocolPath) {
                        EmergencyProtocolPath.PATH_A_DOWNLOAD_FLASHER -> {
                            Text(
                                text = "Selected V1 Loader: ${selectedLoader?.displayName ?: "None (pick in PROBE)"}",
                                style = MaterialTheme.typography.labelMedium,
                                color = if (selectedLoader?.matchStatus == LoaderMatchStatus.MATCH) TelemetryGreen else TelemetryAmber
                            )
                            PathAFlashMode.entries.forEach { mode ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(6.dp))
                                        .clickable { onSelectPathAMode(mode) },
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    RadioButton(
                                        selected = state.pathAMode == mode,
                                        onClick = { onSelectPathAMode(mode) },
                                        modifier = Modifier.testTag("emergency_mode_a_${mode.name.lowercase()}")
                                    )
                                    Text(text = mode.label, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                            when (state.pathAMode) {
                                PathAFlashMode.RECOVER_GPT -> {
                                    OutlinedButton(
                                        onClick = onPickGptFile,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .testTag("emergency_pick_gpt_button")
                                    ) {
                                        Text(
                                            state.selectedGptFile?.let { "GPT: ${it.displayName} (${it.sizeBytes} B)" }
                                                ?: "Pick GPT Binary (.bin / .mbn)"
                                        )
                                    }
                                }
                                PathAFlashMode.FLASH_BOOTLOADER_FROM_FFU -> {
                                    OutlinedButton(
                                        onClick = onPickEmergencyFfu,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .testTag("emergency_pick_ffu_button")
                                    ) {
                                        Text(
                                            state.selectedFfuFile?.let { "FFU: ${it.displayName} (${it.platformId})" }
                                                ?: "Pick Lumia Firmware (.ffu)"
                                        )
                                    }
                                }
                            }
                        }

                        EmergencyProtocolPath.PATH_B_SAHARA_FIREHOSE -> {
                            PathBFlashMode.entries.forEach { mode ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(6.dp))
                                        .clickable { onSelectPathBMode(mode) },
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    RadioButton(
                                        selected = state.pathBMode == mode,
                                        onClick = { onSelectPathBMode(mode) },
                                        modifier = Modifier.testTag("emergency_mode_b_${mode.name.lowercase()}")
                                    )
                                    Text(text = mode.label, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                            OutlinedButton(
                                onClick = onPickProgrammerFile,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("emergency_pick_programmer_button")
                            ) {
                                Text(
                                    state.selectedProgrammer?.let { "Programmer: ${it.displayName} (${it.sizeBytes} B)" }
                                        ?: "Pick Programmer (.ede / .mbn / .hex)"
                                )
                            }
                            if (state.pathBMode == PathBFlashMode.SEND_ED_PAYLOAD ||
                                state.pathBMode == PathBFlashMode.FIREHOSE_XML_CONFIGURE_PROGRAM_RESET
                            ) {
                                OutlinedButton(
                                    onClick = onPickPayloadFile,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("emergency_pick_payload_button")
                                ) {
                                    Text(
                                        state.selectedPayload?.let { "Payload: ${it.displayName} (${it.sizeBytes} B)" }
                                            ?: if (state.pathBMode == PathBFlashMode.SEND_ED_PAYLOAD) {
                                                "Pick Emergency Payload (.edp)"
                                            } else {
                                                "Pick Optional Image to <program> (.mbn / .bin)"
                                            }
                                    )
                                }
                            }
                        }
                    }

                    state.fileError?.let { err ->
                        Text(text = err, style = MaterialTheme.typography.bodySmall, color = TelemetryRed)
                    }
                    state.dryRunError?.let { err ->
                        Text(text = err, style = MaterialTheme.typography.bodySmall, color = TelemetryRed)
                    }

                    Button(
                        onClick = { activeDevice?.let(onRunDryRun) },
                        enabled = activeDevice != null && !state.isBuildingDryRun,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("emergency_run_dry_run_button")
                    ) {
                        if (state.isBuildingDryRun) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            Spacer(modifier = Modifier.width(8.dp))
                        }
                        Text("Run Dry Run Plan (Read-Only)")
                    }
                }
            }
        }

        state.dryRunTicket?.let { ticket ->
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = LumiaSurfaceElevated),
                    border = BorderStroke(1.dp, TelemetryGreen),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("emergency_dry_run_plan_card")
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "Dry Run Ready — ${ticket.steps.size} Planned Steps (${ticket.totalTransferBytes} B total)",
                            style = MaterialTheme.typography.titleSmall,
                            color = TelemetryGreen
                        )
                        Text(
                            text = "Binding Fingerprint: ${ticket.bindingFingerprint} • RKH: ${ticket.probedRkhHex ?: "N/A"}",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = JetBrainsMonoFamily,
                            color = LumiaCyan
                        )
                        ticket.warnings.forEach { warn ->
                            Text(
                                text = "⚠ $warn",
                                style = MaterialTheme.typography.labelSmall,
                                color = TelemetryAmber
                            )
                        }
                        if (isFlashUnlocked) {
                            Button(
                                onClick = onProceedToFlash,
                                colors = ButtonDefaults.buttonColors(containerColor = TelemetryAmber),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("emergency_proceed_to_flash_button")
                            ) {
                                Text("Proceed to 3. EMERGENCY FLASH", color = Color.Black)
                            }
                        }
                    }
                }
            }

            items(ticket.steps, key = { it.stepNumber }) { step ->
                Card(
                    colors = CardDefaults.cardColors(containerColor = LumiaSurface),
                    border = BorderStroke(1.dp, LumiaBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "#${step.stepNumber}  ${step.phase}",
                                style = MaterialTheme.typography.labelMedium,
                                color = LumiaCyan
                            )
                            if (step.targetOffsetHex != null) {
                                Text(
                                    text = "@ ${step.targetOffsetHex}",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = JetBrainsMonoFamily,
                                    color = TelemetryAmber
                                )
                            }
                        }
                        Text(
                            text = step.commandDescription,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = JetBrainsMonoFamily
                        )
                        if (step.notes != null) {
                            Text(
                                text = step.notes,
                                style = MaterialTheme.typography.labelSmall,
                                color = TextMuted
                            )
                        }
                    }
                }
            }
        }
        item {
            LiveMonospaceLogCard(
                title = "Emergency Dry Run Session Log",
                logLines = appLogLines,
                placeholderText = "Select programmer / payload files and tap Run Dry Run Plan.",
                clipboardLabel = "Lumia Emergency Dry Run Log",
                onClear = onClearLog,
                testTagPrefix = "emergency_dry_run_live_log"
            )
        }
    }
}

@Composable
private fun EmergencyFlashSubScreen(
    ticket: EmergencyDryRunTicket?,
    isFlashUnlocked: Boolean,
    telemetry: EmergencyFlashServiceTelemetry,
    appLogLines: List<String>,
    onClearLog: () -> Unit,
    onConfirmEmergencyFlash: (String) -> Unit,
    onShareLogs: () -> Unit
) {
    var showConfirmDialog by remember { mutableStateOf(false) }
    var typedConfirmation by remember { mutableStateOf("") }

    if (showConfirmDialog) {
        AlertDialog(
            onDismissRequest = {
                showConfirmDialog = false
                typedConfirmation = ""
            },
            icon = {
                Icon(
                    imageVector = Icons.Default.Warning,
                    contentDescription = "Danger warning",
                    tint = TelemetryRed
                )
            },
            title = { Text("Emergency Flash Warning", color = TelemetryRed) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "Wrong files can permanently damage the phone",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = TelemetryRed
                    )
                    Text(
                        text = "Qualcomm PBL strictly requires the exact digitally signed emergency file (.hex/.ede/.mbn/.edp) built for your specific Lumia chipset. No retries or resends will occur — flashing stops immediately on the first error. Type EMERGENCY in all caps to continue.",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary
                    )
                    OutlinedTextField(
                        value = typedConfirmation,
                        onValueChange = { typedConfirmation = it },
                        singleLine = true,
                        label = { Text("Type EMERGENCY") },
                        placeholder = { Text("EMERGENCY") },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("emergency_confirm_text_field")
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val confirm = typedConfirmation
                        showConfirmDialog = false
                        typedConfirmation = ""
                        onConfirmEmergencyFlash(confirm)
                    },
                    enabled = typedConfirmation == "EMERGENCY",
                    colors = ButtonDefaults.buttonColors(containerColor = TelemetryRed),
                    modifier = Modifier.testTag("emergency_confirm_dialog_start_button")
                ) {
                    Text("START FLASH", color = Color.White)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        showConfirmDialog = false
                        typedConfirmation = ""
                    },
                    modifier = Modifier.testTag("emergency_confirm_dialog_cancel_button")
                ) {
                    Text("Cancel")
                }
            }
        )
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .testTag("emergency_flash_list"),
        contentPadding = PaddingValues(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = LumiaSurface),
                border = BorderStroke(1.dp, if (isFlashUnlocked) TelemetryRed else LumiaBorder)
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "3. EMERGENCY FLASH (Foreground Service + WakeLock)",
                        style = MaterialTheme.typography.titleMedium,
                        color = TelemetryRed
                    )
                    if (!isFlashUnlocked && !telemetry.isFlashing) {
                        Text(
                            text = "Locked: Emergency Flash is enabled ONLY after a DRY RUN succeeds for the exact same files, path, and probed RKH.",
                            style = MaterialTheme.typography.bodySmall,
                            color = TelemetryAmber
                        )
                    } else if (ticket != null) {
                        Text(
                            text = "Bound Plan: ${ticket.protocolPath.label}\nDevice: ${ticket.vidPid} (${ticket.deviceName})\nRKH: ${ticket.probedRkhHex ?: "N/A"}\nTotal Transfer: ${ticket.totalTransferBytes} bytes • Zero retries / fail-fast",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = JetBrainsMonoFamily,
                            color = TextSecondary
                        )
                    }

                    Button(
                        onClick = { showConfirmDialog = true },
                        enabled = isFlashUnlocked && !telemetry.isFlashing,
                        colors = ButtonDefaults.buttonColors(containerColor = TelemetryRed),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp)
                            .testTag("emergency_start_flash_button")
                    ) {
                        Text("START EMERGENCY FLASH", color = Color.White, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        // Live progress & speed telemetry card
        if (telemetry.isFlashing || telemetry.lastResult != null) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = LumiaSurfaceElevated),
                    border = BorderStroke(
                        1.dp,
                        when {
                            telemetry.isFlashing -> LumiaCyan
                            telemetry.lastResult?.succeeded == true -> TelemetryGreen
                            else -> TelemetryRed
                        }
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("emergency_telemetry_card")
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = telemetry.stageText,
                            style = MaterialTheme.typography.titleSmall,
                            color = when {
                                telemetry.isFlashing -> LumiaCyan
                                telemetry.lastResult?.succeeded == true -> TelemetryGreen
                                else -> TelemetryRed
                            }
                        )
                        LinearProgressIndicator(
                            progress = { (telemetry.percentage / 100f).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "${telemetry.percentage}% (${telemetry.bytesWritten} / ${telemetry.totalBytes} B)",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = JetBrainsMonoFamily,
                                color = TextSecondary
                            )
                            Text(
                                text = "${"%.2f".format(telemetry.speedMbps)} MB/s" +
                                    (telemetry.etaSeconds?.let { " • ETA ${it}s" } ?: ""),
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = JetBrainsMonoFamily,
                                color = LumiaCyan
                            )
                        }

                        telemetry.lastResult?.let { res ->
                            if (!res.succeeded) {
                                HorizontalDivider(color = TelemetryRed.copy(alpha = 0.5f))
                                Text(
                                    text = "STOPPED AT FIRST ERROR (No Retries)",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Bold,
                                    color = TelemetryRed
                                )
                                Text(
                                    text = "Step: ${res.failedStep ?: "n/a"}",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = JetBrainsMonoFamily,
                                    color = TextSecondary
                                )
                                Text(
                                    text = "Last Command (TX): ${res.lastCommandHex ?: "n/a"}",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = JetBrainsMonoFamily,
                                    color = TelemetryAmber
                                )
                                Text(
                                    text = "Last Response (RX): ${res.lastResponseHex ?: "n/a"}",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = JetBrainsMonoFamily,
                                    color = TelemetryRed
                                )
                                Text(
                                    text = "Last Offset: ${res.lastOffsetBytes?.let { "0x${it.toString(16).uppercase()}" } ?: "n/a"}",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = JetBrainsMonoFamily,
                                    color = LumiaCyan
                                )
                            }
                            Spacer(modifier = Modifier.height(4.dp))
                            OutlinedButton(
                                onClick = onShareLogs,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("emergency_share_logs_button")
                            ) {
                                Text("Share Session Log File")
                            }
                        }
                    }
                }
            }
        }

        item {
            LiveMonospaceLogCard(
                title = "Emergency 9008 Live Flash Log",
                logLines = appLogLines,
                placeholderText = "Live Sahara / Firehose / DLOAD logs appear here during Emergency Flash.",
                clipboardLabel = "Lumia Emergency Flash Log",
                onClear = if (!telemetry.isFlashing) onClearLog else null,
                testTagPrefix = "emergency_flash_live_log"
            )
        }
    }
}

@Composable
private fun EmergencyHexLogCard(
    entries: List<HexExchangeEntry>,
    onClear: () -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = LumiaSurface),
        border = BorderStroke(1.dp, LumiaBorder),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Qualcomm USB Wire Hex Log (${entries.size})",
                    style = MaterialTheme.typography.titleSmall,
                    color = LumiaCyan
                )
                OutlinedButton(
                    onClick = onClear,
                    modifier = Modifier.testTag("emergency_clear_hex_log_button")
                ) {
                    Text("Clear")
                }
            }
            if (entries.isEmpty()) {
                Text(
                    text = "No USB packets logged yet.",
                    style = MaterialTheme.typography.labelMedium,
                    color = TextMuted
                )
            } else {
                entries.takeLast(30).reversed().forEach { item ->
                    val statusColor = if (item.status.startsWith("OK") || item.status.startsWith("TX")) {
                        TelemetryGreen
                    } else {
                        TelemetryRed
                    }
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
                                style = MaterialTheme.typography.labelSmall,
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
                            fontFamily = JetBrainsMonoFamily,
                            color = TextSecondary
                        )
                        Text(
                            text = "<- RX ${item.rxHex}",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = JetBrainsMonoFamily,
                            color = TextMuted
                        )
                    }
                }
            }
        }
    }
}
