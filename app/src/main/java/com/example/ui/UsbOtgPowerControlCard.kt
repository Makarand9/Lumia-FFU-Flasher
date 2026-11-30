package com.example.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.BatteryStd
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.ui.theme.LumiaBorder
import com.example.ui.theme.LumiaCyan
import com.example.ui.theme.LumiaSurface
import com.example.ui.theme.LumiaSurfaceElevated
import com.example.ui.theme.TelemetryAmber
import com.example.ui.theme.TelemetryGreen
import com.example.ui.theme.TelemetryRed
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.usb.UsbOtgChargeMode
import com.example.usb.UsbOtgPowerController
import com.example.usb.UsbOtgPowerState

/**
 * Shared "Connected Device Charging (USB OTG)" card shown on the PROBE and CAB Updater screens.
 * Provides:
 * - Enable / Disable Connected Device Charging master switch
 * - Power mode selector: Default Speed / Trickle (~100 mA) / Stop Charging
 * - Live Android host battery % and net current draw (mA) via BatteryManager
 * - Real kernel sysfs control when rooted, or direct System USB Preferences shortcut + honest
 *   OS restriction status when non-rooted.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun UsbOtgPowerControlCard(
    powerState: UsbOtgPowerState,
    onToggleChargingEnabled: (Boolean) -> Unit,
    onSelectChargeMode: (UsbOtgChargeMode) -> Unit,
    onRefreshStatus: () -> Unit,
    testTagPrefix: String = "usb_otg_power"
) {
    val context = LocalContext.current
    val caps = powerState.capabilities
    val battery = powerState.hostBattery

    val badgeColor = when {
        powerState.activeAppliedMode == UsbOtgChargeMode.DISABLED -> TelemetryGreen
        powerState.activeAppliedMode == UsbOtgChargeMode.TRICKLE -> LumiaCyan
        caps.hasAnyDirectControl -> TelemetryGreen
        else -> TelemetryAmber
    }

    val badgeLabel = when {
        powerState.activeAppliedMode == UsbOtgChargeMode.DISABLED -> "CHARGING STOPPED"
        powerState.activeAppliedMode == UsbOtgChargeMode.TRICKLE -> "TRICKLE ~100 mA"
        caps.hasAnyDirectControl -> "ROOT OTG CTRL READY"
        caps.hasRootAccess -> "ROOT • NO OTG NODE"
        else -> "ANDROID OS RESTRICTED"
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = LumiaSurface),
        border = BorderStroke(1.dp, LumiaBorder),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("${testTagPrefix}_card")
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Header + capability badge + refresh
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = if (powerState.chargingEnabled) {
                            Icons.Default.BatteryChargingFull
                        } else {
                            Icons.Default.BatteryStd
                        },
                        contentDescription = null,
                        tint = if (powerState.chargingEnabled) LumiaCyan else TelemetryGreen,
                        modifier = Modifier.size(20.dp)
                    )
                    Column {
                        Text(
                            text = "Connected Device Charging (USB OTG)",
                            style = MaterialTheme.typography.titleSmall,
                            color = LumiaCyan,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Surface(
                            color = badgeColor.copy(alpha = 0.14f),
                            shape = RoundedCornerShape(4.dp),
                            border = BorderStroke(1.dp, badgeColor.copy(alpha = 0.5f))
                        ) {
                            Text(
                                text = badgeLabel,
                                style = MaterialTheme.typography.labelSmall,
                                color = badgeColor,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                }

                IconButton(
                    onClick = onRefreshStatus,
                    enabled = !powerState.isApplying,
                    modifier = Modifier.testTag("${testTagPrefix}_refresh_button")
                ) {
                    if (powerState.isApplying) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "Refresh USB OTG power status",
                            tint = LumiaCyan
                        )
                    }
                }
            }

            // Master Enable/Disable Charging Switch
            Surface(
                color = LumiaSurfaceElevated,
                shape = RoundedCornerShape(8.dp),
                border = BorderStroke(1.dp, LumiaBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Charge Connected Windows Phone",
                            style = MaterialTheme.typography.labelLarge,
                            color = TextPrimary,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = if (powerState.chargingEnabled) {
                                "Active mode: ${powerState.activeAppliedMode.label}"
                            } else {
                                "Charging disabled via kernel power control"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = TextSecondary
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Switch(
                        checked = powerState.chargingEnabled,
                        enabled = !powerState.isApplying,
                        onCheckedChange = onToggleChargingEnabled,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = LumiaCyan,
                            checkedTrackColor = LumiaCyan.copy(alpha = 0.35f)
                        ),
                        modifier = Modifier.testTag("${testTagPrefix}_charge_switch")
                    )
                }
            }

            // 3-way Mode Chips: Default Speed / Trickle (~100 mA) / Stop Charging
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "Charging Speed / Policy",
                    style = MaterialTheme.typography.labelMedium,
                    color = TextSecondary
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    UsbOtgChargeMode.entries.forEach { mode ->
                        val isSelected = powerState.activeAppliedMode == mode
                        FilterChip(
                            selected = isSelected,
                            enabled = !powerState.isApplying,
                            onClick = { onSelectChargeMode(mode) },
                            label = {
                                Text(
                                    text = mode.label,
                                    style = MaterialTheme.typography.labelSmall
                                )
                            },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = when (mode) {
                                    UsbOtgChargeMode.DISABLED -> TelemetryGreen.copy(alpha = 0.22f)
                                    UsbOtgChargeMode.TRICKLE -> LumiaCyan.copy(alpha = 0.22f)
                                    UsbOtgChargeMode.DEFAULT -> TelemetryAmber.copy(alpha = 0.20f)
                                },
                                selectedLabelColor = when (mode) {
                                    UsbOtgChargeMode.DISABLED -> TelemetryGreen
                                    UsbOtgChargeMode.TRICKLE -> LumiaCyan
                                    UsbOtgChargeMode.DEFAULT -> TelemetryAmber
                                }
                            ),
                            modifier = Modifier.testTag("${testTagPrefix}_mode_${mode.name.lowercase()}")
                        )
                    }
                }
            }

            // Live Host Battery Telemetry Row
            val pctText = battery.percent?.let { "$it%" } ?: "N/A"
            val maText = battery.currentMa?.let { "${it} mA" } ?: "N/A"
            val powerRoleInfo = caps.currentPowerRoleRaw?.let { " • Role: $it" } ?: ""
            val limitInfo = caps.currentLimitMicroAmpsRaw?.let { " • Limit: ${it / 1000L} mA" } ?: ""
            Text(
                text = "Host Battery: $pctText • Net Current: $maText$powerRoleInfo$limitInfo",
                style = MaterialTheme.typography.labelSmall,
                fontFamily = JetBrainsMonoFamily,
                color = TextSecondary
            )

            // Status / Feedback banner
            powerState.statusMessage?.let { msg ->
                val accent = if (powerState.statusIsWarning) TelemetryAmber else TelemetryGreen
                Surface(
                    color = accent.copy(alpha = 0.12f),
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(1.dp, accent.copy(alpha = 0.45f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("${testTagPrefix}_status_banner")
                ) {
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.labelSmall,
                        color = accent,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }

            // Always-available System USB Preferences shortcut for non-rooted Android & USB-C PD devices
            if (!caps.hasAnyDirectControl) {
                HorizontalDivider(color = LumiaBorder)
                Text(
                    text = "Note: Unrooted Android blocks apps from throttling or cutting USB OTG 5V power (MANAGE_USB is system-only). On USB-C Lumias (950/950 XL), turn 'Charge connected device' OFF in Android USB Preferences; on micro-USB Lumias (520–1020/930), use a powered USB OTG hub (USB 2.0 data requires 5V VBUS).",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextMuted
                )
                OutlinedButton(
                    onClick = { UsbOtgPowerController.openSystemUsbPreferences(context) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("${testTagPrefix}_open_usb_prefs_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Settings,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Open Android USB Preferences")
                }
            }
        }
    }
}
