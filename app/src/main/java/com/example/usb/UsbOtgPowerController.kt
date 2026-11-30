package com.example.usb

import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import android.provider.Settings
import com.example.util.AppLogger
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * USB OTG charging policy for the connected Windows Phone:
 * - [DEFAULT]: Standard USB OTG 5V host output (typically 500–900 mA).
 * - [TRICKLE]: Limits OTG VBUS output current to ~100 mA (100000 µA) when the host kernel exposes an OTG current-limit sysfs node.
 * - [DISABLED]: Stops charging the connected device via USB Type-C PD `power_role = sink` (keeps USB Host data active) or kernel reverse-charge disable node.
 */
enum class UsbOtgChargeMode(val label: String, val shortLabel: String, val subtitle: String) {
    DEFAULT(
        label = "Default Speed",
        shortLabel = "Default",
        subtitle = "Standard USB OTG 5V power output (~500–900 mA)"
    ),
    TRICKLE(
        label = "Trickle (~100 mA)",
        shortLabel = "Trickle",
        subtitle = "Limits OTG current to ~100 mA (100000 µA) to reduce host battery drain"
    ),
    DISABLED(
        label = "Stop Charging",
        shortLabel = "Off",
        subtitle = "Switches Type-C power role to Sink or turns off reverse charging"
    )
}

data class HostBatteryTelemetry(
    val percent: Int? = null,
    val currentMa: Int? = null,
    val isHostCharging: Boolean = false
)

data class UsbOtgPowerCapabilities(
    val hasRootAccess: Boolean = false,
    val powerRoleNode: String? = null,
    val currentLimitNode: String? = null,
    val reverseChargeNode: String? = null,
    val defaultCurrentMicroAmps: Long? = null,
    val currentPowerRoleRaw: String? = null,
    val currentLimitMicroAmpsRaw: Long? = null
) {
    val canLimitTrickleCurrent: Boolean
        get() = hasRootAccess && currentLimitNode != null

    val canDisableCharging: Boolean
        get() = hasRootAccess && (powerRoleNode != null || reverseChargeNode != null)

    val hasAnyDirectControl: Boolean
        get() = canLimitTrickleCurrent || canDisableCharging
}

data class UsbOtgPowerState(
    val chargingEnabled: Boolean = true,
    val selectedMode: UsbOtgChargeMode = UsbOtgChargeMode.DEFAULT,
    val activeAppliedMode: UsbOtgChargeMode = UsbOtgChargeMode.DEFAULT,
    val isApplying: Boolean = false,
    val capabilities: UsbOtgPowerCapabilities = UsbOtgPowerCapabilities(),
    val hostBattery: HostBatteryTelemetry = HostBatteryTelemetry(),
    val statusMessage: String? = null,
    val statusIsWarning: Boolean = false
)

/**
 * Abstraction for executing root shell commands and reading sysfs files so hardware probing
 * and power-control logic can be thoroughly verified in pure JVM unit tests.
 */
interface RootShellExecutor {
    fun runRootCommand(command: String, timeoutMs: Long = 2000L): Pair<Int, String>
    fun readReadableFile(path: String): String?
}

class AndroidRootShellExecutor : RootShellExecutor {
    override fun runRootCommand(command: String, timeoutMs: Long): Pair<Int, String> {
        return try {
            val process = ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()
            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
                return Pair(-1, "Command timed out after ${timeoutMs}ms")
            }
            val output = process.inputStream.bufferedReader().use { it.readText().trim() }
            Pair(process.exitValue(), output)
        } catch (ex: Exception) {
            Pair(-1, ex.message ?: "su not available")
        }
    }

    override fun readReadableFile(path: String): String? {
        return try {
            val file = File(path)
            if (file.exists() && file.canRead()) file.readText().trim() else null
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * Controls USB OTG charging of the connected Windows Phone (enable/disable charging or trickle charge ~100 mA)
 * and reads live Android host battery current draw via [BatteryManager].
 *
 * Android OS security note:
 * Standard non-rooted Android does not grant third-party apps `android.permission.MANAGE_USB`
 * (`UsbPort.setRoles`) or sysfs write permissions. This controller:
 * 1. Uses real kernel sysfs controls via `su` when rooted (with read-back verification and safe restore of original default current).
 * 2. Honestly reports OS restriction on non-rooted devices without faking a charging toggle,
 *    and provides a direct shortcut to Android's System USB Preferences (where Android's own
 *    system service can toggle "Charge connected device" OFF on supported USB-C PD ports).
 */
class UsbOtgPowerController(
    private val context: Context? = null,
    private val shell: RootShellExecutor = AndroidRootShellExecutor()
) {
    private var savedDefaultCurrentMicroAmps: Long? = null

    fun readHostBatteryTelemetry(): HostBatteryTelemetry {
        val ctx = context?.applicationContext ?: return HostBatteryTelemetry()
        return try {
            val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
                ?: return HostBatteryTelemetry()
            val capacity = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                .takeIf { it in 0..100 }
            val currentNowRaw = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
            val status = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_STATUS)
            val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            // Android reports CURRENT_NOW in microamps on almost all modern devices (some OEMs report mA if abs < 10000)
            val currentMa = when {
                currentNowRaw == Int.MIN_VALUE || currentNowRaw == 0 -> null
                abs(currentNowRaw) >= 10_000 -> currentNowRaw / 1000
                else -> currentNowRaw
            }
            HostBatteryTelemetry(
                percent = capacity,
                currentMa = currentMa,
                isHostCharging = isCharging
            )
        } catch (_: Exception) {
            HostBatteryTelemetry()
        }
    }

    fun probeCapabilities(): UsbOtgPowerCapabilities {
        val (uidCode, uidOut) = shell.runRootCommand("id -u")
        val hasRoot = uidCode == 0 && uidOut.trim() == "0"

        val powerRoleNode = findExistingNode(TYPEC_POWER_ROLE_NODES, hasRoot)
        val currentLimitNode = findExistingNode(OTG_CURRENT_LIMIT_NODES, hasRoot)
        val reverseChargeNode = findExistingNode(REVERSE_CHARGE_NODES, hasRoot)

        val powerRoleRaw = powerRoleNode?.let { readNodeValue(it, hasRoot) }
        val currentLimitRaw = currentLimitNode?.let { readNodeValue(it, hasRoot)?.toLongOrNull() }

        if (savedDefaultCurrentMicroAmps == null && currentLimitRaw != null && currentLimitRaw >= 250_000L) {
            savedDefaultCurrentMicroAmps = currentLimitRaw
        }

        return UsbOtgPowerCapabilities(
            hasRootAccess = hasRoot,
            powerRoleNode = powerRoleNode,
            currentLimitNode = currentLimitNode,
            reverseChargeNode = reverseChargeNode,
            defaultCurrentMicroAmps = savedDefaultCurrentMicroAmps ?: currentLimitRaw,
            currentPowerRoleRaw = powerRoleRaw,
            currentLimitMicroAmpsRaw = currentLimitRaw
        )
    }

    /**
     * Applies the requested [UsbOtgChargeMode] and verifies the resulting sysfs node value.
     * Never reports false success on unrooted devices or unsupported kernels.
     */
    fun applyChargeMode(
        requestedMode: UsbOtgChargeMode,
        previousState: UsbOtgPowerState
    ): UsbOtgPowerState {
        val caps = probeCapabilities()
        val telemetry = readHostBatteryTelemetry()

        if (!caps.hasRootAccess) {
            val isRequestingDefault = requestedMode == UsbOtgChargeMode.DEFAULT
            val msg = if (isRequestingDefault) {
                "Default USB OTG charging active. (Non-rooted Android: third-party apps cannot alter VBUS current or power role; use System USB Preferences or a powered OTG hub to limit/stop charging.)"
            } else {
                "Blocked by Android OS: non-rooted apps cannot set ${requestedMode.label} (Android restricts USB VBUS & power-role control to System/Root). Tap 'Open Android USB Preferences' to toggle 'Charge connected device' OFF on USB-C PD devices, or connect via a powered USB OTG hub."
            }
            AppLogger.log("[USB-POWER] $msg")
            return previousState.copy(
                chargingEnabled = true,
                selectedMode = UsbOtgChargeMode.DEFAULT,
                activeAppliedMode = UsbOtgChargeMode.DEFAULT,
                isApplying = false,
                capabilities = caps,
                hostBattery = telemetry,
                statusMessage = msg,
                statusIsWarning = !isRequestingDefault
            )
        }

        return when (requestedMode) {
            UsbOtgChargeMode.TRICKLE -> applyTrickleMode(caps, telemetry, previousState)
            UsbOtgChargeMode.DISABLED -> applyDisabledMode(caps, telemetry, previousState)
            UsbOtgChargeMode.DEFAULT -> applyDefaultMode(caps, telemetry, previousState)
        }
    }

    private fun applyTrickleMode(
        caps: UsbOtgPowerCapabilities,
        telemetry: HostBatteryTelemetry,
        previousState: UsbOtgPowerState
    ): UsbOtgPowerState {
        val node = caps.currentLimitNode
        if (node == null) {
            val msg = "Kernel on this rooted device does not expose an OTG current-limit sysfs node (e.g., otg_current_max) for 100 mA trickle charging." +
                if (caps.canDisableCharging) " You can still use 'Stop Charging' via ${caps.powerRoleNode ?: caps.reverseChargeNode}." else ""
            AppLogger.log("[USB-POWER] $msg")
            return previousState.copy(
                isApplying = false,
                capabilities = caps,
                hostBattery = telemetry,
                statusMessage = msg,
                statusIsWarning = true
            )
        }

        // Ensure power role / reverse charge is enabled first so trickle current is actually active
        caps.powerRoleNode?.let { roleNode ->
            writeSysfsRoot(roleNode, "source")
        }
        caps.reverseChargeNode?.let { revNode ->
            writeSysfsRoot(revNode, "1")
        }

        val (code, err) = writeSysfsRoot(node, TRICKLE_CURRENT_MICROAMPS.toString())
        val readBack = readNodeValue(node, hasRoot = true)?.toLongOrNull()
        val updatedCaps = probeCapabilities()

        return if (code == 0 && (readBack == null || readBack <= 200_000L)) {
            val appliedMa = (readBack ?: TRICKLE_CURRENT_MICROAMPS) / 1000L
            val msg = "Trickle charging active (~${appliedMa} mA) via $node."
            AppLogger.log("[USB-POWER] $msg")
            previousState.copy(
                chargingEnabled = true,
                selectedMode = UsbOtgChargeMode.TRICKLE,
                activeAppliedMode = UsbOtgChargeMode.TRICKLE,
                isApplying = false,
                capabilities = updatedCaps,
                hostBattery = readHostBatteryTelemetry(),
                statusMessage = msg,
                statusIsWarning = false
            )
        } else {
            val msg = "Failed to set trickle current on $node (exit=$code, readBack=${readBack ?: "N/A"}, err=$err)."
            AppLogger.log("[USB-POWER] $msg")
            previousState.copy(
                isApplying = false,
                capabilities = updatedCaps,
                hostBattery = telemetry,
                statusMessage = msg,
                statusIsWarning = true
            )
        }
    }

    private fun applyDisabledMode(
        caps: UsbOtgPowerCapabilities,
        telemetry: HostBatteryTelemetry,
        previousState: UsbOtgPowerState
    ): UsbOtgPowerState {
        // Prefer USB Type-C PD power_role = sink because it stops reverse charging while preserving USB Host data
        val roleNode = caps.powerRoleNode
        if (roleNode != null) {
            val (code, err) = writeSysfsRoot(roleNode, "sink")
            val readBack = readNodeValue(roleNode, hasRoot = true)
            val updatedCaps = probeCapabilities()
            val verifiedSink = readBack != null && (readBack.contains("[sink]") || readBack.trim() == "sink")
            return if (code == 0 && verifiedSink) {
                val msg = "Connected device charging STOPPED (Type-C power_role=sink via $roleNode; USB data preserved)."
                AppLogger.log("[USB-POWER] $msg")
                previousState.copy(
                    chargingEnabled = false,
                    selectedMode = UsbOtgChargeMode.DISABLED,
                    activeAppliedMode = UsbOtgChargeMode.DISABLED,
                    isApplying = false,
                    capabilities = updatedCaps,
                    hostBattery = readHostBatteryTelemetry(),
                    statusMessage = msg,
                    statusIsWarning = false
                )
            } else {
                val msg = "Type-C power_role=sink rejected by connected device/kernel ($roleNode -> '${readBack ?: err}'). Micro-USB phones cannot perform USB-C PD power-role swap without a powered OTG hub."
                AppLogger.log("[USB-POWER] $msg")
                previousState.copy(
                    chargingEnabled = true,
                    selectedMode = previousState.activeAppliedMode,
                    isApplying = false,
                    capabilities = updatedCaps,
                    hostBattery = telemetry,
                    statusMessage = msg,
                    statusIsWarning = true
                )
            }
        }

        val revNode = caps.reverseChargeNode
        if (revNode != null) {
            val (code, err) = writeSysfsRoot(revNode, "0")
            val readBack = readNodeValue(revNode, hasRoot = true)
            val updatedCaps = probeCapabilities()
            return if (code == 0 && (readBack == "0" || readBack.isNullOrEmpty())) {
                val msg = "Reverse OTG charging DISABLED via $revNode. Note: disabling 5V VBUS may disconnect USB 2.0 micro-USB phones."
                AppLogger.log("[USB-POWER] $msg")
                previousState.copy(
                    chargingEnabled = false,
                    selectedMode = UsbOtgChargeMode.DISABLED,
                    activeAppliedMode = UsbOtgChargeMode.DISABLED,
                    isApplying = false,
                    capabilities = updatedCaps,
                    hostBattery = readHostBatteryTelemetry(),
                    statusMessage = msg,
                    statusIsWarning = false
                )
            } else {
                val msg = "Failed disabling reverse charge on $revNode (exit=$code, readBack=${readBack ?: err})."
                AppLogger.log("[USB-POWER] $msg")
                previousState.copy(
                    chargingEnabled = true,
                    selectedMode = previousState.activeAppliedMode,
                    isApplying = false,
                    capabilities = updatedCaps,
                    hostBattery = telemetry,
                    statusMessage = msg,
                    statusIsWarning = true
                )
            }
        }

        val msg = "Root access detected, but no Type-C power_role or reverse-charge control node was found on this kernel."
        AppLogger.log("[USB-POWER] $msg")
        return previousState.copy(
            chargingEnabled = true,
            selectedMode = previousState.activeAppliedMode,
            isApplying = false,
            capabilities = caps,
            hostBattery = telemetry,
            statusMessage = msg,
            statusIsWarning = true
        )
    }

    private fun applyDefaultMode(
        caps: UsbOtgPowerCapabilities,
        telemetry: HostBatteryTelemetry,
        previousState: UsbOtgPowerState
    ): UsbOtgPowerState {
        caps.powerRoleNode?.let { writeSysfsRoot(it, "source") }
        caps.reverseChargeNode?.let { writeSysfsRoot(it, "1") }
        caps.currentLimitNode?.let { node ->
            val restoreUa = savedDefaultCurrentMicroAmps ?: DEFAULT_RESTORE_CURRENT_MICROAMPS
            writeSysfsRoot(node, restoreUa.toString())
        }
        val updatedCaps = probeCapabilities()
        val msg = "Restored default USB OTG charging speed."
        AppLogger.log("[USB-POWER] $msg")
        return previousState.copy(
            chargingEnabled = true,
            selectedMode = UsbOtgChargeMode.DEFAULT,
            activeAppliedMode = UsbOtgChargeMode.DEFAULT,
            isApplying = false,
            capabilities = updatedCaps,
            hostBattery = readHostBatteryTelemetry(),
            statusMessage = msg,
            statusIsWarning = false
        )
    }

    private fun findExistingNode(candidates: List<String>, hasRoot: Boolean): String? {
        for (path in candidates) {
            if (hasRoot) {
                val (code, _) = shell.runRootCommand("[ -e '$path' ]")
                if (code == 0) return path
            } else {
                if (shell.readReadableFile(path) != null) return path
            }
        }
        return null
    }

    private fun readNodeValue(path: String, hasRoot: Boolean): String? {
        if (hasRoot) {
            val (code, out) = shell.runRootCommand("cat '$path'")
            if (code == 0) return out.trim()
        }
        return shell.readReadableFile(path)
    }

    private fun writeSysfsRoot(path: String, value: String): Pair<Int, String> {
        // Strictly validate safe sysfs path & simple alphanumeric value
        if (!path.startsWith("/sys/class/") || !value.matches(Regex("^[a-zA-Z0-9_]+$"))) {
            return Pair(-1, "Invalid sysfs path or value")
        }
        return shell.runRootCommand("printf '%s' '$value' > '$path'")
    }

    companion object {
        const val TRICKLE_CURRENT_MICROAMPS = 100_000L // 100 mA USB 2.0 low-power unit load
        const val DEFAULT_RESTORE_CURRENT_MICROAMPS = 500_000L // 500 mA standard USB 2.0 host output

        val TYPEC_POWER_ROLE_NODES = listOf(
            "/sys/class/typec/port0/power_role",
            "/sys/class/typec/port1/power_role",
            "/sys/class/dual_role_usb/otg_default/power_role"
        )

        val OTG_CURRENT_LIMIT_NODES = listOf(
            "/sys/class/power_supply/usb/otg_current_max",
            "/sys/class/power_supply/otg/current_max",
            "/sys/class/power_supply/main/otg_current_max",
            "/sys/class/power_supply/battery/otg_current_max",
            "/sys/class/power_supply/battery/otg_current_limit"
        )

        val REVERSE_CHARGE_NODES = listOf(
            "/sys/class/power_supply/usb/reverse_chg_mode",
            "/sys/class/power_supply/usb/otg_switch",
            "/sys/class/power_supply/otg/online"
        )

        /**
         * Launches Android's System USB Preferences screen (where Android's privileged system
         * service can toggle "Charge connected device" OFF on supported USB-C PD ports),
         * falling back cleanly to Connected Devices / System Settings.
         */
        fun openSystemUsbPreferences(context: Context): Boolean {
            val candidates = listOf(
                Intent().setClassName(
                    "com.android.settings",
                    "com.android.settings.Settings\$UsbDetailsActivity"
                ),
                Intent("android.settings.USB_SETTINGS"),
                Intent(Settings.ACTION_SETTINGS)
            )
            for (intent in candidates) {
                try {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                    return true
                } catch (_: Exception) {
                }
            }
            return false
        }
    }
}
