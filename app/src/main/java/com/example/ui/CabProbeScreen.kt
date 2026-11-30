package com.example.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
import com.example.usb.UsbDeviceSummary
import kotlinx.coroutines.delay

/**
 * "CAB Updater (Probe)" screen — performs a strictly read-only USB OTG MTP 1.1 Device Service
 * scan on a normally booted Windows Phone (WP8.1 / W10M) without modifying or deleting anything.
 */
@Composable
fun CabProbeScreen(
    cabProbeHolder: CabProbeStateHolder,
    connectedDevices: List<UsbDeviceSummary>,
    onScanUsb: () -> Unit
) {
    val state by cabProbeHolder.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var copiedNotice by remember { mutableStateOf(false) }

    val verticalScroll = rememberScrollState()
    val horizontalScroll = rememberScrollState()

    LaunchedEffect(state.logLines.size) {
        if (state.logLines.isNotEmpty()) {
            verticalScroll.scrollTo(verticalScroll.maxValue)
        }
    }

    LaunchedEffect(copiedNotice) {
        if (copiedNotice) {
            delay(2500L)
            copiedNotice = false
        }
    }

    val preferredDevice = remember(connectedDevices) {
        connectedDevices.firstOrNull { it.vendorId == 0x0421 || it.vendorId == 0x045E }
            ?: connectedDevices.firstOrNull()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .widthIn(max = 840.dp)
            .padding(vertical = 12.dp)
            .testTag("cab_probe_screen_root"),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Header & Device Status Card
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
                            text = stringResource(R.string.cab_probe_title),
                            style = MaterialTheme.typography.titleMedium,
                            color = LumiaCyan,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Surface(
                            color = TelemetryGreen.copy(alpha = 0.14f),
                            shape = RoundedCornerShape(4.dp),
                            border = BorderStroke(1.dp, TelemetryGreen.copy(alpha = 0.5f))
                        ) {
                            Text(
                                text = stringResource(R.string.cab_probe_readonly_badge),
                                style = MaterialTheme.typography.labelSmall,
                                color = TelemetryGreen,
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
                    text = stringResource(R.string.cab_probe_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )

                // Detected USB OTG summary chip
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
                                        "Interfaces: ${preferredDevice.interfaces.size} • " +
                                        if (hasMtpClass6) "MTP Class 6 detected" else "Bulk fallback ready",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (hasMtpClass6) TelemetryGreen else TelemetryAmber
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

                // Primary Action Buttons: Scan + Copy Full Log + Clear
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(
                        onClick = { cabProbeHolder.scanLumiaMtpServices(preferredDevice?.deviceName) },
                        enabled = !state.isScanning,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = LumiaCyan,
                            contentColor = LumiaDeepBg
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("scan_lumia_mtp_services_button")
                    ) {
                        if (state.isScanning) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = LumiaDeepBg
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.cab_probe_scanning_btn), maxLines = 1)
                        } else {
                            Icon(
                                imageVector = Icons.Default.Search,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.cab_probe_scan_btn),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        onClick = {
                            val logText = state.fullLogText
                            if (logText.isNotEmpty()) {
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                clipboard?.setPrimaryClip(
                                    ClipData.newPlainText("Lumia MTP Service Scan Log", logText)
                                )
                                copiedNotice = true
                            }
                        },
                        enabled = state.logLines.isNotEmpty(),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("copy_full_log_button")
                    ) {
                        Icon(
                            imageVector = if (copiedNotice) Icons.Default.CheckCircle else Icons.Default.ContentCopy,
                            contentDescription = null,
                            tint = if (copiedNotice) TelemetryGreen else LumiaCyan,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (copiedNotice) {
                                stringResource(R.string.cab_probe_copied_notice)
                            } else {
                                stringResource(R.string.cab_probe_copy_log_btn)
                            },
                            color = if (copiedNotice) TelemetryGreen else TextPrimary
                        )
                    }

                    OutlinedButton(
                        onClick = { cabProbeHolder.clearLog() },
                        enabled = !state.isScanning && state.logLines.isNotEmpty(),
                        modifier = Modifier.testTag("cab_probe_clear_log_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Delete,
                            contentDescription = stringResource(R.string.probe_clear_log_btn),
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(stringResource(R.string.cab_probe_clear_btn))
                    }
                }
            }
        }

        // Scan Result Summary Strip (shown after a scan completes)
        state.lastSummary?.let { summary ->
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
                        "Scan complete: ${summary.serviceCount} service(s), ${summary.matchedUpdateServices.size} DU/Update match(es)"
                    } else {
                        "Scan stopped: ${summary.errorMessage ?: "Unknown error"}"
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

        // Scrollable Monospace Live Log Box
        Surface(
            color = LumiaDeepBg,
            shape = RoundedCornerShape(10.dp),
            border = BorderStroke(1.dp, LumiaBorder),
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .testTag("cab_probe_log_box")
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(LumiaSurfaceElevated)
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.cab_probe_log_header),
                        style = MaterialTheme.typography.labelSmall,
                        color = LumiaCyan,
                        fontFamily = JetBrainsMonoFamily
                    )
                    Text(
                        text = "${state.logLines.size} lines",
                        style = MaterialTheme.typography.labelSmall,
                        color = TextMuted,
                        fontFamily = JetBrainsMonoFamily
                    )
                }

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(10.dp)
                ) {
                    if (state.logLines.isEmpty()) {
                        Text(
                            text = stringResource(R.string.cab_probe_log_placeholder),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = JetBrainsMonoFamily,
                            color = TextMuted
                        )
                    } else {
                        SelectionContainer {
                            Text(
                                text = state.fullLogText,
                                fontFamily = JetBrainsMonoFamily,
                                fontSize = 11.5.sp,
                                lineHeight = 16.sp,
                                color = TextPrimary,
                                softWrap = false,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .verticalScroll(verticalScroll)
                                    .horizontalScroll(horizontalScroll)
                            )
                        }
                    }
                }
            }
        }
    }
}
