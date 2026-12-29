package com.example.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.HelpOutline
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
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
import com.example.usb.UsbDeviceSummary

/**
 * Mode Guard Banner shown on the CAB Updater tab whenever the connected phone is currently
 * enumerated in UEFI Flash / SimpleIO Mode (`0xFF/0xFF/0xFF`, e.g., `0x045E:0x062A` or
 * `0x0421:0x066E`) with no MTP Class 6/1/1 interface.
 */
@Composable
fun CabFlashModeGuardBanner(device: UsbDeviceSummary) {
    Surface(
        color = TelemetryRed.copy(alpha = 0.14f),
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.5.dp, TelemetryRed.copy(alpha = 0.75f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("cab_flash_mode_guard_banner")
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.Top
        ) {
            Icon(
                imageVector = Icons.Default.Warning,
                contentDescription = "UEFI Flash Mode Guard Warning",
                tint = TelemetryRed,
                modifier = Modifier.size(22.dp)
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = "${stringResource(R.string.cab_mode_guard_title)} (${device.vidHex}:${device.pidHex})",
                    style = MaterialTheme.typography.labelLarge,
                    color = TelemetryRed,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = stringResource(R.string.cab_mode_guard_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = TextPrimary
                )
            }
        }
    }
}

/**
 * PRIORITY 1 (RECOMMENDED) — Auto-Match via `getdulogs` (`0x9410`) + Universal Online CABs.
 * Reads `DeviceLog.cab` -> `InstalledPackages.csv` (or `.txt` fallback) from the connected phone,
 * matches exact package names against `fadilfadz01/Universal_Updater`, and downloads + auto-loads
 * the exact matching CABs (+ core manifests).
 */
@Composable
fun CabPriorityOneAutoMatchCard(
    state: CabProbeUiState,
    cabProbeHolder: CabProbeStateHolder,
    preferredDeviceName: String?,
    isFlashModeBlocked: Boolean
) {
    var buildMenuExpanded by remember { mutableStateOf(false) }

    Card(
        colors = CardDefaults.cardColors(containerColor = LumiaSurface),
        border = BorderStroke(1.5.dp, TelemetryGreen.copy(alpha = 0.65f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("cab_priority1_card")
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.cab_p1_title),
                        style = MaterialTheme.typography.titleSmall,
                        color = TelemetryGreen,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Surface(
                        color = TelemetryGreen.copy(alpha = 0.16f),
                        shape = RoundedCornerShape(4.dp),
                        border = BorderStroke(1.dp, TelemetryGreen.copy(alpha = 0.55f))
                    ) {
                        Text(
                            text = if (state.buildsLoadedFromGithub) {
                                "${stringResource(R.string.cab_p1_badge)} • GITHUB LIVE"
                            } else {
                                stringResource(R.string.cab_p1_badge)
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = TelemetryGreen,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
                IconButton(
                    onClick = { cabProbeHolder.fetchOnlineBuilds(silent = false) },
                    enabled = !state.isLoadingBuilds && !state.isBusy,
                    modifier = Modifier.testTag("cab_p1_refresh_builds_button")
                ) {
                    if (state.isLoadingBuilds) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "Refresh W10M build catalog from GitHub",
                            tint = TelemetryGreen
                        )
                    }
                }
            }

            Text(
                text = stringResource(R.string.cab_p1_subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary
            )

            // Target Build Dropdown (shared with Priority 3)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "Target Windows 10 Mobile Build",
                    style = MaterialTheme.typography.labelMedium,
                    color = TextPrimary,
                    fontWeight = FontWeight.Medium
                )
                Box(modifier = Modifier.fillMaxWidth()) {
                    Surface(
                        color = LumiaSurfaceElevated,
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(1.dp, LumiaBorder),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(enabled = !state.isBusy) { buildMenuExpanded = true }
                            .testTag("cab_p1_build_dropdown")
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = state.selectedBuild.label,
                                style = MaterialTheme.typography.bodySmall,
                                color = TextPrimary,
                                modifier = Modifier.weight(1f),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            Icon(
                                imageVector = Icons.Default.ArrowDropDown,
                                contentDescription = "Select target build",
                                tint = TelemetryGreen
                            )
                        }
                    }

                    DropdownMenu(
                        expanded = buildMenuExpanded,
                        onDismissRequest = { buildMenuExpanded = false },
                        modifier = Modifier.fillMaxWidth(0.88f)
                    ) {
                        state.availableBuilds.forEach { buildOpt ->
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = buildOpt.label,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = if (buildOpt.buildId == state.selectedBuild.buildId) {
                                            FontWeight.Bold
                                        } else {
                                            FontWeight.Normal
                                        }
                                    )
                                },
                                onClick = {
                                    buildMenuExpanded = false
                                    cabProbeHolder.selectBuild(buildOpt)
                                }
                            )
                        }
                    }
                }
            }

            // Step A: 1-Tap Read Phone Packages (getdulogs 0x9410)
            Button(
                onClick = { cabProbeHolder.readPhonePackagesViaGetDuLogs(preferredDeviceName) },
                enabled = !state.isBusy && !isFlashModeBlocked,
                colors = ButtonDefaults.buttonColors(
                    containerColor = TelemetryGreen,
                    contentColor = LumiaDeepBg
                ),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("cab_getdulogs_button")
            ) {
                if (state.isReadingDuLogs) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = LumiaDeepBg
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.cab_p1_reading_btn),
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        textAlign = TextAlign.Center
                    )
                } else {
                    Icon(Icons.Default.AutoAwesome, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.cab_p1_read_btn),
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        textAlign = TextAlign.Center,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            // Result of getdulogs 0x9410 + Step B: Auto-Match & Download Exact CABs
            // Keep collapsed when triggered from Priority 2 (WPCabFilter) so the screen doesn't jump away from Priority 2
            state.lastDuLogsResult?.takeIf { !state.duLogsTriggeredFromPriority2 }?.let { duRes ->
                val accent = if (duRes.succeeded) TelemetryGreen else TelemetryRed
                Surface(
                    color = LumiaSurfaceElevated,
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(1.dp, accent.copy(alpha = 0.55f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("cab_getdulogs_result_box")
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (duRes.succeeded) {
                            Text(
                                text = "Read DeviceLog.cab (${duRes.cabSizeBytes / 1024L} KB) • " +
                                    "${duRes.installedPackageNames.size} installed package(s) parsed",
                                style = MaterialTheme.typography.labelMedium,
                                color = TelemetryGreen,
                                fontWeight = FontWeight.SemiBold
                            )
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 84.dp)
                                    .verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                duRes.installedPackageNames.take(30).forEach { pkg ->
                                    Text(
                                        text = "• $pkg",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = JetBrainsMonoFamily,
                                        color = TextSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                if (duRes.installedPackageNames.size > 30) {
                                    Text(
                                        text = "... +${duRes.installedPackageNames.size - 30} more packages",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = TextMuted
                                    )
                                }
                            }

                            if (!(state.isDownloadingPack && state.isAutoMatchDownload)) {
                                Button(
                                    onClick = { cabProbeHolder.startAutoMatchedPackDownload() },
                                    enabled = !state.isBusy,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = LumiaCyan,
                                        contentColor = LumiaDeepBg
                                    ),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(48.dp)
                                        .testTag("cab_download_matched_button")
                                ) {
                                    Icon(Icons.Default.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = "Auto-Match & Download (${state.selectedBuild.buildId})",
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            } else {
                                OutlinedButton(
                                    onClick = { cabProbeHolder.cancelOnlinePackDownload() },
                                    border = BorderStroke(1.dp, TelemetryRed),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(48.dp)
                                        .testTag("cab_p1_cancel_download_button")
                                ) {
                                    Icon(Icons.Default.Cancel, contentDescription = null, tint = TelemetryRed, modifier = Modifier.size(18.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Cancel Auto-Match Download", color = TelemetryRed)
                                }
                            }
                        } else {
                            Text(
                                text = "getdulogs (0x9410) failed: ${duRes.errorMessage ?: "Unknown error"}",
                                style = MaterialTheme.typography.labelSmall,
                                color = TelemetryRed
                            )
                        }
                    }
                }
            }

            // Live Progress when Priority 1 Auto-Match download is running
            state.downloadProgress?.takeIf { state.isDownloadingPack && state.isAutoMatchDownload }?.let { prog ->
                Surface(
                    color = LumiaSurfaceElevated,
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(1.dp, LumiaCyan.copy(alpha = 0.55f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("cab_p1_download_progress")
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = prog.headline,
                            style = MaterialTheme.typography.labelLarge,
                            color = LumiaCyan,
                            fontWeight = FontWeight.SemiBold
                        )
                        if (prog.totalFiles > 0) {
                            LinearProgressIndicator(
                                progress = { (prog.percent / 100f).coerceIn(0f, 1f) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(7.dp)
                                    .clip(RoundedCornerShape(4.dp)),
                                color = TelemetryGreen
                            )
                        } else {
                            LinearProgressIndicator(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(7.dp)
                                    .clip(RoundedCornerShape(4.dp)),
                                color = TelemetryGreen
                            )
                        }
                        if (prog.currentFileName.isNotBlank()) {
                            Text(
                                text = prog.currentFileName,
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

/**
 * Collapsible guide for Priority 2 (Pre-Curated Offline CAB Pack / Hikari Calyx Archive)
 * showing which folder to select for every Lumia & Windows Phone generation.
 */
@Composable
fun OfflineCabFolderGuideAccordion() {
    var expanded by remember { mutableStateOf(false) }

    Surface(
        color = LumiaSurfaceElevated,
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(1.dp, LumiaCyan.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded }
                    .padding(horizontal = 12.dp, vertical = 10.dp)
                    .testTag("cab_offline_folder_guide_toggle"),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Default.HelpOutline,
                        contentDescription = null,
                        tint = LumiaCyan,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = stringResource(R.string.cab_p2_guide_btn),
                        style = MaterialTheme.typography.labelMedium,
                        color = LumiaCyan,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Icon(
                    imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = if (expanded) "Collapse offline folder guide" else "Expand offline folder guide",
                    tint = LumiaCyan,
                    modifier = Modifier.size(18.dp)
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    HorizontalDivider(color = LumiaBorder)

                    GuideGenerationBlock(
                        heading = "2nd Gen Lumias (Snapdragon S4 / WP8.1)",
                        entries = listOf(
                            "480x800" to "Lumia 520, 521, 525, 526, 620, 625, 720",
                            "720x1280" to "Lumia 1320",
                            "768x1280" to "Lumia 810, 820, 822, 920, 925, 928, 1020",
                            "1520" to "Lumia 1520 (1080p)"
                        )
                    )

                    GuideGenerationBlock(
                        heading = "3rd Gen Flagships (Snapdragon 800)",
                        entries = listOf(
                            "929-930-ATIVSE" to "Lumia Icon (929), Lumia 930, Samsung ATIV SE"
                        )
                    )

                    GuideGenerationBlock(
                        heading = "3rd & 4th Gen (x30 / x40 / x50 Series)",
                        entries = listOf(
                            "430-830" to "Lumia 430, 435, 530, 532, 535, 630, 635, 636, 638, 730, 735, 830",
                            "540" to "Lumia 540 Dual SIM",
                            "640/XL" to "Lumia 640, Lumia 640 XL",
                            "x50" to "Lumia 550, 650, 950, 950 XL"
                        )
                    )

                    Text(
                        text = "Tip: Pick the pre-curated folder (or .zip) matching your model above, then tap '3. Push CABs & Start Update'.",
                        style = MaterialTheme.typography.labelSmall,
                        color = TextMuted
                    )
                }
            }
        }
    }
}

@Composable
private fun GuideGenerationBlock(
    heading: String,
    entries: List<Pair<String, String>>
) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(
            text = heading,
            style = MaterialTheme.typography.labelSmall,
            color = TelemetryAmber,
            fontWeight = FontWeight.Bold
        )
        entries.forEach { (folder, models) ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = folder,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = JetBrainsMonoFamily,
                    color = LumiaCyan,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "→ $models",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}
