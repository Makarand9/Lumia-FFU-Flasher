package com.example.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.ui.theme.LumiaBorder
import com.example.ui.theme.LumiaCyan
import com.example.ui.theme.LumiaDeepBg
import com.example.ui.theme.LumiaSurface
import com.example.ui.theme.LumiaSurfaceElevated
import com.example.ui.theme.TelemetryAmber
import com.example.ui.theme.TelemetryGreen
import com.example.ui.theme.TelemetryRed
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.mtp.MtpDuUpdater
import com.example.usb.UsbDeviceSummary
import com.example.usb.UsbOtgChargeMode
import com.example.usb.UsbOtgPowerState

/**
 * Full "Lumia CAB Updater (Android iutool)" screen over MTP 1.1 (`MtpDuDeviceService`):
 * - 1. Probe Device (Read-Only) — intact Step 1 MTP 1.1 scanner
 * - 2. Clean Staging (0x9412)
 * - 3. Push CABs & Start Update (0x9413 with ZLP + 0x9411)
 * Supports Folder of CABs, Multiple .cab Files, .zip Packages, and Universal Online CAB Packs.
 */
@Composable
fun CabProbeScreen(
    cabProbeHolder: CabProbeStateHolder,
    connectedDevices: List<UsbDeviceSummary>,
    usbOtgPowerState: UsbOtgPowerState = UsbOtgPowerState(),
    onToggleUsbCharging: (Boolean) -> Unit = {},
    onSelectUsbChargeMode: (UsbOtgChargeMode) -> Unit = {},
    onRefreshUsbPower: () -> Unit = {},
    onScanUsb: () -> Unit,
    onPickCabFolder: () -> Unit,
    onPickCabFiles: () -> Unit,
    onPickCabZip: () -> Unit
) {
    val state by cabProbeHolder.uiState.collectAsStateWithLifecycle()
    var showPushConfirmDialog by remember { mutableStateOf(false) }

    val preferredDevice = remember(connectedDevices) {
        connectedDevices.firstOrNull { it.vendorId == 0x0421 || it.vendorId == 0x045E }
            ?: connectedDevices.firstOrNull()
    }
    val isFlashModeBlocked = remember(preferredDevice) {
        MtpDuUpdater.isDeviceInFlashModeNotMtp(preferredDevice)
    }

    val totalMb = state.totalSelectedBytes / (1024.0 * 1024.0)

    if (showPushConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showPushConfirmDialog = false },
            icon = {
                Icon(
                    imageVector = Icons.Default.Warning,
                    contentDescription = "Update Safety Confirmation",
                    tint = TelemetryAmber
                )
            },
            title = { Text("Confirm CAB Update Push", color = LumiaCyan) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Ready to push ${state.selectedPackages.size} package(s) (${"%.2f".format(totalMb)} MB) to your Lumia via MTP 1.1 (0x9412 -> 0x9413 -> 0x9411).",
                        style = MaterialTheme.typography.bodyMedium,
                        color = TextPrimary
                    )
                    Surface(
                        color = TelemetryAmber.copy(alpha = 0.14f),
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(1.dp, TelemetryAmber.copy(alpha = 0.6f))
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = "Before continuing, verify:",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = TelemetryAmber
                            )
                            Text(
                                text = "• Lumia battery is above 50%\n" +
                                    "• Phone is booted normally with screen UNLOCKED\n" +
                                    "• Do NOT unplug USB OTG until 0x9411 Start Update returns OK",
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSecondary
                            )
                            if (state.unfilteredLocalPackages.size > 1 && !state.localFilterApplied) {
                                Text(
                                    text = "• Note: WPCabFilter was NOT run on these ${state.selectedPackages.size} local CABs. If this is an unfiltered master pack (e.g. WP8.1 GDR2), tap Cancel and run WPCabFilter first.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = TelemetryAmber,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        showPushConfirmDialog = false
                        cabProbeHolder.pushCabsAndStartUpdate(preferredDevice?.deviceName)
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = TelemetryGreen,
                        contentColor = Color.Black
                    ),
                    modifier = Modifier.testTag("confirm_cab_push_dialog_button")
                ) {
                    Text("Push & Start Update", fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showPushConfirmDialog = false },
                    modifier = Modifier.testTag("cancel_cab_push_dialog_button")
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
            .testTag("cab_probe_screen_root"),
        contentPadding = PaddingValues(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 1. Header & MTP Device Card
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = LumiaSurface),
                border = BorderStroke(1.dp, LumiaBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.cab_updater_title),
                                style = MaterialTheme.typography.titleMedium,
                                color = LumiaCyan,
                                fontWeight = FontWeight.SemiBold
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Surface(
                                color = LumiaCyan.copy(alpha = 0.14f),
                                shape = RoundedCornerShape(4.dp),
                                border = BorderStroke(1.dp, LumiaCyan.copy(alpha = 0.5f))
                            ) {
                                Text(
                                    text = stringResource(R.string.cab_updater_badge),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = LumiaCyan,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                )
                            }
                        }

                        IconButton(
                            onClick = onScanUsb,
                            modifier = Modifier.testTag("cab_probe_refresh_usb_button")
                        ) {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = stringResource(R.string.cd_usb_refresh),
                                tint = LumiaCyan
                            )
                        }
                    }

                    Text(
                        text = stringResource(R.string.cab_updater_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary
                    )

                    Surface(
                        color = LumiaSurfaceElevated,
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(
                            1.dp,
                            if (preferredDevice != null) LumiaCyan.copy(alpha = 0.45f) else LumiaBorder
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Usb,
                                contentDescription = null,
                                tint = if (preferredDevice != null) LumiaCyan else TextMuted,
                                modifier = Modifier.size(18.dp)
                            )
                            if (preferredDevice != null) {
                                val hasStrictMtp = preferredDevice.interfaces.any {
                                    it.interfaceClass == 6 && it.interfaceSubclass == 1 && it.interfaceProtocol == 1
                                }
                                val hasMtpClass6 = preferredDevice.interfaces.any { it.interfaceClass == 6 }
                                val name = listOfNotNull(
                                    preferredDevice.manufacturerName,
                                    preferredDevice.productName
                                ).joinToString(" ").ifBlank { "USB Device" }
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "$name (${preferredDevice.vidHex}:${preferredDevice.pidHex})",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = TextPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = "Perm: ${if (preferredDevice.hasPermission) "Granted" else "Will request"} • " +
                                            when {
                                                hasStrictMtp -> "MTP 1.1 Interface (6/1/1) ready"
                                                hasMtpClass6 -> "MTP Class 6 detected"
                                                isFlashModeBlocked -> "UEFI Flash Mode (0xFF) — Switch to Normal OS Mode!"
                                                else -> "Bulk fallback ready"
                                            },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = when {
                                            hasStrictMtp || hasMtpClass6 -> TelemetryGreen
                                            isFlashModeBlocked -> TelemetryRed
                                            else -> TelemetryAmber
                                        }
                                    )
                                }
                            } else {
                                Text(
                                    text = stringResource(R.string.cab_probe_no_usb),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TextSecondary
                                )
                            }
                        }
                    }
                }
            }
        }

        // 1a. Mode Guard Banner when phone is in UEFI Flash Mode (0xFF/0xFF/0xFF)
        if (isFlashModeBlocked && preferredDevice != null) {
            item {
                CabFlashModeGuardBanner(device = preferredDevice)
            }
        }

        // 1b. Connected Device Charging (USB OTG) Switch & Trickle-Charge Control
        item {
            UsbOtgPowerControlCard(
                powerState = usbOtgPowerState,
                onToggleChargingEnabled = onToggleUsbCharging,
                onSelectChargeMode = onSelectUsbChargeMode,
                onRefreshStatus = onRefreshUsbPower,
                testTagPrefix = "cab_usb_power"
            )
        }

        // 2. PRIORITY 1 (RECOMMENDED) — Auto-Match via getdulogs (0x9410) + Universal Online CABs
        item {
            CabPriorityOneAutoMatchCard(
                state = state,
                cabProbeHolder = cabProbeHolder,
                preferredDeviceName = preferredDevice?.deviceName,
                isFlashModeBlocked = isFlashModeBlocked
            )
        }

        // 3. PRIORITY 2 — Pre-Curated Offline CAB Pack (Hikari Calyx Archive Folder / .zip / .cab)
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = LumiaSurface),
                border = BorderStroke(1.dp, LumiaCyan.copy(alpha = 0.45f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("cab_priority2_card")
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.cab_p2_title),
                                style = MaterialTheme.typography.titleSmall,
                                color = LumiaCyan,
                                fontWeight = FontWeight.SemiBold
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Surface(
                                color = LumiaCyan.copy(alpha = 0.14f),
                                shape = RoundedCornerShape(4.dp),
                                border = BorderStroke(1.dp, LumiaCyan.copy(alpha = 0.45f))
                            ) {
                                Text(
                                    text = stringResource(R.string.cab_p2_badge),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = LumiaCyan,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                        if (state.selectedPackages.isNotEmpty()) {
                            TextButton(
                                onClick = { cabProbeHolder.clearSelectedPackages() },
                                enabled = !state.isBusy,
                                modifier = Modifier.testTag("cab_clear_selection_button")
                            ) {
                                Icon(Icons.Default.Delete, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Clear")
                            }
                        }
                    }

                    OfflineCabFolderGuideAccordion()

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = onPickCabFolder,
                            enabled = !state.isBusy && !state.isLoadingPackages,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("cab_pick_folder_button")
                        ) {
                            Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Folder", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        OutlinedButton(
                            onClick = onPickCabFiles,
                            enabled = !state.isBusy && !state.isLoadingPackages,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("cab_pick_files_button")
                        ) {
                            Icon(Icons.Default.Description, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("CAB Files", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        OutlinedButton(
                            onClick = onPickCabZip,
                            enabled = !state.isBusy && !state.isLoadingPackages,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("cab_pick_zip_button")
                        ) {
                            Icon(Icons.Default.Archive, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(".zip Pkg", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }

                    if (state.isLoadingPackages || state.isFilteringLocalPackages) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }

                    // Built-in WPCabFilter card for local Folder / Files / .zip selections
                    if (state.unfilteredLocalPackages.isNotEmpty()) {
                        val duPackagesCount = state.lastDuLogsResult
                            ?.takeIf { it.succeeded }
                            ?.installedPackageNames
                            ?.size ?: 0
                        val duReady = duPackagesCount > 0
                        val borderAccent = if (state.localFilterApplied) TelemetryGreen else TelemetryAmber
                        Surface(
                            color = LumiaSurfaceElevated,
                            shape = RoundedCornerShape(8.dp),
                            border = BorderStroke(1.dp, borderAccent.copy(alpha = 0.55f)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("cab_p2_wpfilter_card")
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.FilterList,
                                            contentDescription = null,
                                            tint = borderAccent,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Text(
                                            text = stringResource(R.string.cab_p2_wpfilter_title),
                                            style = MaterialTheme.typography.labelLarge,
                                            color = borderAccent,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                    if (state.localFilterApplied) {
                                        TextButton(
                                            onClick = { cabProbeHolder.restoreUnfilteredLocalPackages() },
                                            enabled = !state.isBusy,
                                            modifier = Modifier.testTag("cab_p2_wpfilter_restore_button")
                                        ) {
                                            Text(
                                                text = "${stringResource(R.string.cab_p2_wpfilter_restore_btn)} (${state.unfilteredLocalPackages.size})",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = TextSecondary
                                            )
                                        }
                                    }
                                }

                                if (state.localFilterApplied) {
                                    Text(
                                        text = "WPCabFilter active: ${state.selectedPackages.size} of ${state.unfilteredLocalPackages.size} CABs matched (${"%.2f".format(totalMb)} MB, ${state.localFilterExcludedCount} excluded). Ready to push!",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = TelemetryGreen
                                    )
                                } else {
                                    Text(
                                        text = stringResource(R.string.cab_p2_wpfilter_subtitle),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = TextSecondary
                                    )
                                    Button(
                                        onClick = {
                                            cabProbeHolder.readPhonePackagesAndFilterLocalCabs(
                                                preferredDeviceName = preferredDevice?.deviceName
                                            )
                                        },
                                        enabled = !state.isBusy && (duReady || !isFlashModeBlocked),
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = if (duReady) TelemetryGreen else LumiaCyan,
                                            contentColor = LumiaDeepBg
                                        ),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = 46.dp)
                                            .testTag("cab_p2_wpfilter_apply_button")
                                    ) {
                                        if (state.isReadingDuLogs || state.isFilteringLocalPackages) {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(16.dp),
                                                strokeWidth = 2.dp,
                                                color = LumiaDeepBg
                                            )
                                            Spacer(modifier = Modifier.width(8.dp))
                                            Text(
                                                text = if (state.isReadingDuLogs) {
                                                    stringResource(R.string.cab_p1_reading_btn)
                                                } else {
                                                    "Filtering local CABs…"
                                                },
                                                fontWeight = FontWeight.Bold
                                            )
                                        } else {
                                            Icon(
                                                imageVector = Icons.Default.FilterList,
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp)
                                            )
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Text(
                                                text = if (duReady) {
                                                    "${stringResource(R.string.cab_p2_wpfilter_apply_btn)} ($duPackagesCount phone pkgs)"
                                                } else {
                                                    stringResource(R.string.cab_p2_wpfilter_read_and_filter_btn)
                                                },
                                                fontWeight = FontWeight.Bold,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    state.packageError?.let { err ->
                        Text(
                            text = err,
                            style = MaterialTheme.typography.bodySmall,
                            color = TelemetryRed
                        )
                    }

                    if (state.selectedPackages.isNotEmpty()) {
                        Surface(
                            color = LumiaSurfaceElevated,
                            shape = RoundedCornerShape(8.dp),
                            border = BorderStroke(1.dp, TelemetryGreen.copy(alpha = 0.45f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(
                                        text = "${state.packageSourceLabel ?: "Selected"} • ${state.selectedPackages.size} file(s)",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = TelemetryGreen,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(
                                        text = "${"%.2f".format(totalMb)} MB",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontFamily = JetBrainsMonoFamily,
                                        color = LumiaCyan
                                    )
                                }
                                HorizontalDivider(color = LumiaBorder)
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = 120.dp)
                                        .verticalScroll(rememberScrollState()),
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    state.selectedPackages.forEachIndexed { idx, pkg ->
                                        val sizeKb = pkg.sizeBytes / 1024L
                                        Text(
                                            text = "${idx + 1}. ${pkg.displayName} (${sizeKb} KB)",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontFamily = JetBrainsMonoFamily,
                                            color = TextSecondary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // 3b. PRIORITY 3 (FALLBACK ONLY) — Manual Resolution / SoC / Language Online Filter
        item {
            CabPackDownloaderCard(
                state = state,
                cabProbeHolder = cabProbeHolder
            )
        }

        // 4. Three Core Action Buttons (1. Probe, 2. Clean Staging, 3. Push CABs & Start Update)
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = LumiaSurface),
                border = BorderStroke(1.dp, LumiaBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "MTP 1.1 Update Actions (iutool Flow)",
                        style = MaterialTheme.typography.titleSmall,
                        color = LumiaCyan
                    )

                    // Button 1: Read-Only Probe
                    OutlinedButton(
                        onClick = { cabProbeHolder.scanLumiaMtpServices(preferredDevice?.deviceName) },
                        enabled = !state.isBusy && !isFlashModeBlocked,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("scan_lumia_mtp_services_button")
                    ) {
                        if (state.isScanning) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.cab_probe_scanning_btn))
                        } else {
                            Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.cab_action_probe_btn))
                        }
                    }

                    // Button 2: Clean Staging (0x9412)
                    OutlinedButton(
                        onClick = { cabProbeHolder.runCleanStaging(preferredDevice?.deviceName) },
                        enabled = !state.isBusy && !isFlashModeBlocked,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("cab_clean_staging_button")
                    ) {
                        if (state.isCleaning) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Cleaning Staging (0x9412)…")
                        } else {
                            Icon(Icons.Default.CleaningServices, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.cab_action_clean_btn))
                        }
                    }

                    // Button 3: Push CABs & Start Update
                    Button(
                        onClick = { showPushConfirmDialog = true },
                        enabled = !state.isBusy && !isFlashModeBlocked && state.selectedPackages.isNotEmpty(),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = TelemetryGreen,
                            contentColor = LumiaDeepBg
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(50.dp)
                            .testTag("cab_push_and_start_button")
                    ) {
                        if (state.isPushing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = LumiaDeepBg
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Pushing CAB Packages…", fontWeight = FontWeight.Bold)
                        } else {
                            Icon(Icons.Default.SystemUpdate, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.cab_action_push_btn),
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }

                    if (state.isPushing) {
                        OutlinedButton(
                            onClick = { cabProbeHolder.cancelActivePush() },
                            border = BorderStroke(1.dp, TelemetryRed),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("cab_cancel_push_button")
                        ) {
                            Icon(Icons.Default.Cancel, contentDescription = null, tint = TelemetryRed, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Cancel Transfer", color = TelemetryRed)
                        }
                    }
                }
            }
        }

        // 4. Live Transfer Progress Card
        state.pushProgress?.takeIf { state.isPushing || state.lastUpdateResult != null }?.let { prog ->
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = LumiaSurfaceElevated),
                    border = BorderStroke(1.dp, LumiaCyan.copy(alpha = 0.6f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("cab_push_progress_card")
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = prog.stageLabel,
                            style = MaterialTheme.typography.labelLarge,
                            color = LumiaCyan,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        LinearProgressIndicator(
                            progress = { (prog.overallPercent / 100f).coerceIn(0f, 1f) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(8.dp)
                                .clip(RoundedCornerShape(4.dp)),
                            color = TelemetryGreen
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "File ${prog.fileIndex}/${prog.totalFiles} • ${prog.overallPercent}% • " +
                                    "${"%.2f".format(prog.overallBytesSent / (1024.0 * 1024.0))} / " +
                                    "${"%.2f".format(prog.overallTotalBytes / (1024.0 * 1024.0))} MB",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = JetBrainsMonoFamily,
                                color = TextSecondary
                            )
                            Text(
                                text = "${"%.2f".format(prog.speedMbps)} MB/s",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = JetBrainsMonoFamily,
                                color = TelemetryGreen
                            )
                        }
                    }
                }
            }
        }

        // 5. Result Summary Banner (Probe or Update)
        state.lastUpdateResult?.let { res ->
            item {
                val accent = if (res.succeeded) TelemetryGreen else TelemetryRed
                Surface(
                    color = accent.copy(alpha = 0.14f),
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(1.dp, accent.copy(alpha = 0.6f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("cab_update_result_banner")
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        val headline = when {
                            res.succeeded && res.disconnectedAfterStart ->
                                "USB disconnected — phone is likely rebooting to gears to install updates!"
                            res.succeeded && res.updateStarted ->
                                "Update started! Pushed ${res.filesPushed}/${res.totalFiles} file(s). Keep screen unlocked and check Settings -> Phone update."
                            res.succeeded ->
                                "Clean Staging (0x9412) succeeded."
                            else ->
                                "CAB Update stopped: ${res.errorMessage ?: "Unknown error"}"
                        }
                        Text(
                            text = headline,
                            style = MaterialTheme.typography.labelMedium,
                            color = accent,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }

        state.lastSummary?.let { summary ->
            item {
                val accent = when {
                    !summary.succeeded -> TelemetryRed
                    summary.matchedUpdateServices.isNotEmpty() -> TelemetryGreen
                    else -> TelemetryAmber
                }
                Surface(
                    color = accent.copy(alpha = 0.12f),
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(1.dp, accent.copy(alpha = 0.55f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("cab_probe_summary_banner")
                ) {
                    Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                        val headline = if (summary.succeeded) {
                            "Probe complete: ${summary.serviceCount} service(s), ${summary.matchedUpdateServices.size} DU/Update match(es)"
                        } else {
                            "Probe stopped: ${summary.errorMessage ?: "Unknown error"}"
                        }
                        Text(
                            text = headline,
                            style = MaterialTheme.typography.labelMedium,
                            color = accent,
                            fontWeight = FontWeight.SemiBold
                        )
                        if (summary.matchedUpdateServices.isNotEmpty()) {
                            Text(
                                text = "Matched: ${summary.matchedUpdateServices.joinToString(", ")}",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = JetBrainsMonoFamily,
                                color = TextPrimary
                            )
                        }
                    }
                }
            }
        }

        // 6. Scrollable Monospace Live Log Box with Copy Log Button
        item {
            LiveMonospaceLogCard(
                title = stringResource(R.string.cab_probe_log_header),
                logLines = state.logLines,
                placeholderText = stringResource(R.string.cab_probe_log_placeholder),
                clipboardLabel = "Lumia CAB Updater Log",
                onClear = if (!state.isBusy) ({ cabProbeHolder.clearLog() }) else null,
                logBoxHeight = 260.dp,
                testTagPrefix = "cab_probe_log"
            )
        }
    }
}
