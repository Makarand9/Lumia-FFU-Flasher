package com.example.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.mtp.CabPackDownloader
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

/**
 * "Download CAB Pack (Universal Online)" card on the CAB Updater screen.
 * Allows selecting any W10M build from `fadilfadz01/Universal_Updater`, filtering by
 * Resolution, Qualcomm SoC, and Languages, downloading resumable `.cab` files directly from
 * Windows Update CDN, and auto-loading them into the CAB Updater push queue.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CabPackDownloaderCard(
    state: CabProbeUiState,
    cabProbeHolder: CabProbeStateHolder
) {
    var buildMenuExpanded by remember { mutableStateOf(false) }
    var socMenuExpanded by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }

    val selectedSocOption = remember(state.selectedSoc) {
        CabPackDownloader.SOC_OPTIONS.firstOrNull { it.id == state.selectedSoc }
            ?: CabPackDownloader.SOC_OPTIONS.last()
    }

    if (showDeleteConfirm) {
        val totalMb = state.totalDownloadedPacksBytes / (1024.0 * 1024.0)
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text("Delete Downloaded CAB Packs?", color = TelemetryRed) },
            text = {
                Text(
                    text = "Remove ${state.downloadedPacks.size} saved pack folder(s) " +
                        "(${"%.2f".format(totalMb)} MB) from app storage (filesDir/cab_packs)?",
                    style = MaterialTheme.typography.bodyMedium,
                    color = TextPrimary
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showDeleteConfirm = false
                        cabProbeHolder.deleteAllDownloadedPacks()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = TelemetryRed),
                    modifier = Modifier.testTag("cab_confirm_delete_packs_button")
                ) {
                    Text("Delete Packs", fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showDeleteConfirm = false },
                    modifier = Modifier.testTag("cab_cancel_delete_packs_button")
                ) {
                    Text("Cancel")
                }
            }
        )
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = LumiaSurface),
        border = BorderStroke(1.dp, TelemetryAmber.copy(alpha = 0.55f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("cab_online_downloader_card")
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Header row + Refresh builds button
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.cab_online_title),
                        style = MaterialTheme.typography.titleSmall,
                        color = TelemetryAmber,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Surface(
                        color = TelemetryAmber.copy(alpha = 0.14f),
                        shape = RoundedCornerShape(4.dp),
                        border = BorderStroke(1.dp, TelemetryAmber.copy(alpha = 0.5f))
                    ) {
                        Text(
                            text = if (state.buildsLoadedFromGithub) {
                                "${stringResource(R.string.cab_online_badge)} • LIVE"
                            } else {
                                stringResource(R.string.cab_online_badge)
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = TelemetryAmber,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
                IconButton(
                    onClick = { cabProbeHolder.fetchOnlineBuilds(silent = false) },
                    enabled = !state.isLoadingBuilds && !state.isDownloadingPack,
                    modifier = Modifier.testTag("cab_online_refresh_builds_button")
                ) {
                    if (state.isLoadingBuilds) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "Refresh W10M build catalog from GitHub",
                            tint = TelemetryAmber
                        )
                    }
                }
            }

            // Explicit Fallback-Only Warning Note
            Surface(
                color = TelemetryAmber.copy(alpha = 0.12f),
                shape = RoundedCornerShape(8.dp),
                border = BorderStroke(1.dp, TelemetryAmber.copy(alpha = 0.45f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Icon(
                        imageVector = Icons.Default.Warning,
                        contentDescription = "Fallback Only Warning",
                        tint = TelemetryAmber,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = stringResource(R.string.cab_online_subtitle),
                        style = MaterialTheme.typography.labelSmall,
                        color = TelemetryAmber
                    )
                }
            }

            // 1. W10M Build Selector Dropdown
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
                            .testTag("cab_online_build_dropdown")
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
                                contentDescription = "Select build",
                                tint = LumiaCyan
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

            // 2. Resolution Filter Chips
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "Screen Resolution",
                    style = MaterialTheme.typography.labelMedium,
                    color = TextPrimary,
                    fontWeight = FontWeight.Medium
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    CabPackDownloader.RESOLUTION_OPTIONS.forEach { res ->
                        val selected = state.selectedResolution == res
                        FilterChip(
                            selected = selected,
                            enabled = !state.isBusy,
                            onClick = { cabProbeHolder.selectResolution(res) },
                            label = {
                                Text(
                                    text = res,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = JetBrainsMonoFamily
                                )
                            },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = LumiaCyan.copy(alpha = 0.22f),
                                selectedLabelColor = LumiaCyan
                            ),
                            modifier = Modifier.testTag("cab_res_chip_$res")
                        )
                    }
                }
            }

            // 3. Chipset (SoC) Dropdown
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "Chipset (SoC)",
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
                            .clickable(enabled = !state.isBusy) { socMenuExpanded = true }
                            .testTag("cab_online_soc_dropdown")
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = selectedSocOption.fullLabel,
                                style = MaterialTheme.typography.bodySmall,
                                color = TextPrimary,
                                modifier = Modifier.weight(1f),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            Icon(
                                imageVector = Icons.Default.ArrowDropDown,
                                contentDescription = "Select chipset SoC",
                                tint = LumiaCyan
                            )
                        }
                    }

                    DropdownMenu(
                        expanded = socMenuExpanded,
                        onDismissRequest = { socMenuExpanded = false },
                        modifier = Modifier.fillMaxWidth(0.88f)
                    ) {
                        CabPackDownloader.SOC_OPTIONS.forEach { socOpt ->
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = socOpt.fullLabel,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = if (socOpt.id == state.selectedSoc) {
                                            FontWeight.Bold
                                        } else {
                                            FontWeight.Normal
                                        }
                                    )
                                },
                                onClick = {
                                    socMenuExpanded = false
                                    cabProbeHolder.selectSoc(socOpt.id)
                                }
                            )
                        }
                    }
                }
            }

            // 4. Languages Multi-Select Chips
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "Languages (multi-select — default en-us)",
                    style = MaterialTheme.typography.labelMedium,
                    color = TextPrimary,
                    fontWeight = FontWeight.Medium
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    CabPackDownloader.LANGUAGE_OPTIONS.forEach { lang ->
                        val selected = lang in state.selectedLanguages
                        FilterChip(
                            selected = selected,
                            enabled = !state.isBusy,
                            onClick = { cabProbeHolder.toggleLanguage(lang) },
                            label = {
                                Text(
                                    text = lang,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = JetBrainsMonoFamily
                                )
                            },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = TelemetryGreen.copy(alpha = 0.22f),
                                selectedLabelColor = TelemetryGreen
                            ),
                            modifier = Modifier.testTag("cab_lang_chip_$lang")
                        )
                    }
                }
            }

            // Hint when All/All is left selected
            if (state.selectedResolution == "All" || state.selectedSoc == "All") {
                Text(
                    text = "Tip: Select your Lumia's exact Resolution and SoC to download only matching CABs (or keep 'All' to include all device variants).",
                    style = MaterialTheme.typography.labelSmall,
                    color = TelemetryAmber
                )
            }

            // 5. Download / Cancel Primary Action
            if (!state.isDownloadingPack) {
                Button(
                    onClick = { cabProbeHolder.startOnlinePackDownload() },
                    enabled = !state.isBusy,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = LumiaCyan,
                        contentColor = LumiaDeepBg
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("cab_online_download_button")
                ) {
                    Icon(Icons.Default.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.cab_online_download_btn),
                        fontWeight = FontWeight.Bold
                    )
                }
            } else {
                OutlinedButton(
                    onClick = { cabProbeHolder.cancelOnlinePackDownload() },
                    border = BorderStroke(1.dp, TelemetryRed),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("cab_online_cancel_download_button")
                ) {
                    Icon(Icons.Default.Cancel, contentDescription = null, tint = TelemetryRed, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.cab_online_cancel_btn), color = TelemetryRed)
                }
            }

            // 6. Live Download Progress Box
            state.downloadProgress?.takeIf { state.isDownloadingPack }?.let { prog ->
                Surface(
                    color = LumiaSurfaceElevated,
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(1.dp, LumiaCyan.copy(alpha = 0.55f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("cab_online_download_progress")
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
                                color = LumiaCyan
                            )
                        } else {
                            LinearProgressIndicator(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(7.dp)
                                    .clip(RoundedCornerShape(4.dp)),
                                color = LumiaCyan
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

            // 7. Download Result Banner
            state.lastDownloadResult?.let { dlRes ->
                val accent = when {
                    dlRes.succeeded -> TelemetryGreen
                    dlRes.cancelled -> TelemetryAmber
                    else -> TelemetryRed
                }
                Surface(
                    color = accent.copy(alpha = 0.14f),
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(1.dp, accent.copy(alpha = 0.55f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("cab_online_download_result_banner")
                ) {
                    val mb = dlRes.totalBytes / (1024.0 * 1024.0)
                    val skip404Text = if (dlRes.notFoundSkippedCount > 0) {
                        ", ${dlRes.notFoundSkippedCount} HTTP 404 skipped"
                    } else ""
                    val summaryText = when {
                        dlRes.succeeded ->
                            "Downloaded ${dlRes.packages.size} CAB(s) (${"%.1f".format(mb)} MB) " +
                                "[${dlRes.downloadedCount} new, ${dlRes.skippedCount} cached$skip404Text] — " +
                                "auto-loaded into queue! Tap '3. Push CABs & Start Update' when ready."
                        dlRes.cancelled ->
                            "Download paused/cancelled (${dlRes.downloadedCount + dlRes.skippedCount} valid CABs saved; tap Download again to resume)."
                        else ->
                            "Download error: ${dlRes.errorMessage ?: "Unknown error"} (valid files kept for resume)."
                    }
                    Text(
                        text = summaryText,
                        style = MaterialTheme.typography.labelSmall,
                        color = accent,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }

            // 8. Saved Local Packs + "Delete Downloaded Packs" Cleanup Option
            if (state.downloadedPacks.isNotEmpty()) {
                HorizontalDivider(color = LumiaBorder)
                val totalSavedMb = state.totalDownloadedPacksBytes / (1024.0 * 1024.0)
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Saved Packs (${state.downloadedPacks.size} • ${"%.1f".format(totalSavedMb)} MB)",
                            style = MaterialTheme.typography.labelMedium,
                            color = TextSecondary
                        )
                        TextButton(
                            onClick = { showDeleteConfirm = true },
                            enabled = !state.isBusy,
                            modifier = Modifier.testTag("cab_online_delete_packs_button")
                        ) {
                            Icon(
                                imageVector = Icons.Default.DeleteSweep,
                                contentDescription = null,
                                tint = TelemetryRed,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = stringResource(R.string.cab_online_delete_packs_btn),
                                color = TelemetryRed,
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                    }

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        state.downloadedPacks.forEach { pack ->
                            val packMb = pack.totalBytes / (1024.0 * 1024.0)
                            OutlinedButton(
                                onClick = { cabProbeHolder.loadExistingDownloadedPack(pack) },
                                enabled = !state.isBusy,
                                border = BorderStroke(1.dp, LumiaBorder),
                                modifier = Modifier.testTag("cab_load_saved_pack_${pack.folderName}")
                            ) {
                                Icon(
                                    imageVector = Icons.Default.FolderZip,
                                    contentDescription = null,
                                    tint = LumiaCyan,
                                    modifier = Modifier.size(15.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = "${pack.folderName} (${pack.fileCount} • ${"%.1f".format(packMb)} MB)",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = JetBrainsMonoFamily,
                                    color = TextPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                    Text(
                        text = "Tap any saved pack above to load it into the CAB Updater immediately.",
                        style = MaterialTheme.typography.labelSmall,
                        color = TextMuted
                    )
                }
            }
        }
    }
}
