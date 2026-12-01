// Copyright (c) 2018, Rene Lergner - @Heathcliff74xda
//
// Permission is hereby granted, free of charge, to any person obtaining a
// copy of this software and associated documentation files (the "Software"),
// to deal in the Software without restriction, including without limitation
// the rights to use, copy, modify, merge, publish, distribute, sublicense,
// and/or sell copies of the Software, and to permit persons to whom the
// Software is furnished to do so, subject to the following conditions:
//
// The above copyright notice and this permission notice shall be included in
// all copies or substantial portions of the Software.
//
// THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
// IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
// FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
// AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
// LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING
// FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER
// DEALINGS IN THE SOFTWARE.

package com.example.protocol

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import com.example.usb.AndroidUsbConnection
import com.example.usb.AndroidUsbTransport
import com.example.usb.UsbDeviceSummary
import com.example.util.AppLogger
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.math.min
import kotlinx.coroutines.delay

/**
 * Port of `WPinternals.ProgressUpdater` (`ProgressUpdater_e1a5253b.cs`).
 */
class ProgressUpdater(
    private val maxValue: Long,
    private val progressCallback: (percentage: Int, remainingTimeSeconds: Long?, speedMbps: Double) -> Unit
) {
    private val initTimeMs: Long = SystemClock.elapsedRealtime()
    private var lastUpdateTimeMs: Long = initTimeMs
    var progress: Long = 0L
        private set
    var progressPercentage: Int = 0
        private set

    // Original C# method: ProgressUpdater.SetProgress(ulong Value)
    fun setProgress(value: Long) {
        val now = SystemClock.elapsedRealtime()
        val elapsedTotalMs = (now - initTimeMs).coerceAtLeast(1L)
        progress = value.coerceIn(0L, maxValue.coerceAtLeast(1L))

        val pct = if (maxValue > 0L) ((progress.toDouble() / maxValue.toDouble()) * 100.0).toInt().coerceIn(0, 100) else 0
        val speedMbps = (progress.toDouble() / (1024.0 * 1024.0)) / (elapsedTotalMs.toDouble() / 1000.0)
        val remainingSeconds = if (progress > 0L && elapsedTotalMs > 1500L && maxValue > progress) {
            val totalEstimatedSeconds = (elapsedTotalMs.toDouble() / 1000.0) / (progress.toDouble() / maxValue.toDouble())
            val remaining = totalEstimatedSeconds - (elapsedTotalMs.toDouble() / 1000.0)
            remaining.toLong().coerceAtLeast(0L)
        } else {
            null
        }

        if (pct != progressPercentage || (now - lastUpdateTimeMs) > 250L || progress >= maxValue) {
            progressPercentage = pct
            lastUpdateTimeMs = now
            progressCallback(progressPercentage, remainingSeconds, speedMbps)
        }
    }

    // Original C# method: ProgressUpdater.IncreaseProgress(ulong Value)
    fun increaseProgress(delta: Long) {
        setProgress(progress + delta)
    }
}

/**
 * Result of a read-only PROBE execution on a connected Lumia USB device.
 */
data class ProbeResult(
    val usbDevice: UsbDeviceSummary,
    val detectedAppType: FlashAppType?,
    val uefiHelloSucceeded: Boolean,
    val bootManagerInfo: LumiaBootManagerPhoneInfo? = null,
    val phoneInfoAppInfo: LumiaPhoneInfoAppPhoneInfo? = null,
    val flashAppInfo: LumiaFlashAppPhoneInfo? = null,
    val gptPartitions: List<GptPartition> = emptyList(),
    val securityStatus: UefiSecurityStatusResponse? = null,
    val flashVersion: FlashVersion? = null,
    val deviceTargetingInfo: DeviceTargetingInfo? = null,
    val simpleIoInfo: SimpleIoInfo? = null,
    val errorMessage: String? = null
)

/**
 * One planned USB bulk write operation generated during DRY RUN.
 */
data class PlannedFlashWrite(
    val index: Int,
    val commandName: String,
    val cSharpMethod: String,
    val ffuFileOffset: Long,
    val payloadBytes: Int,
    val totalUsbPacketBytes: Int,
    val packetHeaderHex: String,
    val progressByte: Int
)

/**
 * Immutable ticket returned when DRY RUN succeeds.
 * FLASH is disabled until a valid DryRunTicket exists for the exact same file and phone.
 */
data class DryRunTicket(
    val ffuUriString: String,
    val ffuDisplayName: String,
    val ffuTotalSize: Long,
    val ffuHeaderSize: Int,
    val ffuPayloadSize: Long,
    val ffuChunkSize: Int,
    val ffuPlatformId: String,
    val ffuFirmwareVersion: String?,
    val ffuSecurityHashHex: String,
    val gptPartitions: List<GptPartition>,
    val phoneUsbDeviceName: String,
    val phoneVid: Int,
    val phonePid: Int,
    val phonePlatformId: String,
    val phoneRkhHex: String,
    val phoneChargePercent: Int?,
    val phoneBootloaderSecure: Boolean,
    val flashOptionsByte: Byte,
    val useProtocolSyncV2: Boolean,
    val transferSize: Int,
    val totalPayloadChunks: Int,
    val isPlatformMatched: Boolean,
    val isProtocolSupported: Boolean,
    val hasBatteryWarning: Boolean,
    val mismatchOrBlockerReason: String?,
    val plannedWritesPreview: List<PlannedFlashWrite>,
    val totalPlannedWritesCount: Int,
    val timestampMs: Long = System.currentTimeMillis(),
    val ffuPlatformIds: List<String> = if (ffuPlatformId.isNotBlank()) listOf(ffuPlatformId) else emptyList(),
    val useSimpleIoProtocol: Boolean = false
) {
    val isReadyToFlash: Boolean
        get() = isPlatformMatched && isProtocolSupported && mismatchOrBlockerReason == null
}

/**
 * Result of executing FLASH.
 */
data class FlashExecutionResult(
    val succeeded: Boolean,
    val bytesFlashed: Long,
    val chunksSent: Int,
    val retriesUsed: Int,
    val elapsedMs: Long,
    val averageSpeedMbps: Double,
    val errorMessage: String? = null,
    val lastCommandHex: String? = null,
    val lastResponseHex: String? = null,
    val lastOffsetBytes: Long? = null
)

/**
 * Orchestrates PROBE, mode switching (`SwitchModeViewModel`), DRY RUN, and FLASH (`LumiaFlashRomViewModel`).
 */
class LumiaFlashOrchestrator(
    private val context: Context,
    private val usbTransport: AndroidUsbTransport
) {
    /**
     * Step 1: PROBE — Runs ONLY read-only identify queries from WPinternals source.
     * Sends no state-modifying flash or erase commands.
     *
     * Original C# methods invoked:
     * - `NokiaUEFIModel.Hello()` (`NOKI`)
     * - `NokiaUEFIModel.GetFlashAppType()` (`NOKV`)
     * - `LumiaBootManagerAppModel.ReadPhoneInfo()` (`NOKV`)
     * - `LumiaPhoneInfoAppModel.ReadPhoneInfo()` (`NOKV`, `NOKH`, `NOKXPH`)
     * - `LumiaFlashAppModel.ReadPhoneInfo(ExtendedInfo = true)` (`NOKV`, `NOKXFR`: `FVER`, `RRKH`, `CS`, `FCS`, `SS`, `FAI`, `SFPI`, `DTI\0`)
     * - `LumiaFlashAppModel.ReadGPT()` (`NOKT`)
     */
    fun probeDevice(deviceSummary: UsbDeviceSummary, chosenInterfaceId: Int? = null): ProbeResult {
        AppLogger.log(
            "Starting READ-ONLY PROBE on ${deviceSummary.productName ?: "USB Device"} " +
                "(${deviceSummary.vidHex}:${deviceSummary.pidHex}, chosenInterfaceId=${chosenInterfaceId ?: "auto"})"
        )

        if (deviceSummary.detectedPhoneInterface == PhoneInterfaces.Qualcomm_Download) {
            return ProbeResult(
                usbDevice = deviceSummary,
                detectedAppType = null,
                uefiHelloSucceeded = false,
                errorMessage = "Device is in Qualcomm Emergency Download (QHSUSB_DLOAD 9008) mode. Stock signed FFU flashing requires Nokia UEFI FlashApp mode."
            )
        }

        if (deviceSummary.detectedPhoneInterface == PhoneInterfaces.Lumia_Normal ||
            deviceSummary.detectedPhoneInterface == PhoneInterfaces.Lumia_Label
        ) {
            // In Normal / Label mode, WPinternals uses NokiaCareSuiteModel (JSON-RPC over Bulk OUT).
            // The provided NokiaCareSuiteModel.cs only implements RebootToFlashMode() ("SetDeviceMode")
            // which reboots the phone, so READ-ONLY PROBE does not send state-modifying commands.
            AppLogger.log(
                "Device is in ${deviceSummary.detectedPhoneInterface.displayName}. " +
                    "Read-only PROBE sends 0 bytes in Normal/Label mode; use 'Switch running phone to Flash mode' to send SetDeviceMode JSON."
            )
            return ProbeResult(
                usbDevice = deviceSummary,
                detectedAppType = null,
                uefiHelloSucceeded = false,
                errorMessage = "Phone is in ${deviceSummary.detectedPhoneInterface.displayName}. " +
                    "Select the target USB interface (if needed) and tap 'Switch running phone to Flash mode' to reboot into Flash mode."
            )
        }

        val connection = try {
            usbTransport.openConnection(deviceSummary.deviceName, interfaceId = chosenInterfaceId)
        } catch (e: Exception) {
            AppLogger.logException(e, "Failed to open USB connection")
            return ProbeResult(
                usbDevice = deviceSummary,
                detectedAppType = null,
                uefiHelloSucceeded = false,
                errorMessage = "Failed to open USB Bulk IN/OUT endpoints on ${deviceSummary.deviceName}: ${e.message}"
            )
        }

        // CRITICAL: Never send NOKI (4E4F4B49) to Microsoft UEFI SimpleIO (0x045E:0x062A).
        // Use SimpleIO SioId (0x01) directly after CDC SET_CONTROL_LINE_STATE (0x21, 0x22, val=1).
        val isSimpleIo = (deviceSummary.vendorId == FfuFlasher.VID_MICROSOFT &&
            deviceSummary.productId == FfuFlasher.PID_MICROSOFT_SIMPLE_IO) ||
            deviceSummary.detectedPhoneInterface == PhoneInterfaces.SimpleIO

        if (isSimpleIo) {
            return connection.use { conn ->
                try {
                    AppLogger.log("Detected SimpleIO (0x045E:0x062A) — running SioId (0x01) query (skipping NOKI/NOKV)")
                    val sioModel = SimpleIoModel(AndroidSimpleIoTransport(conn))
                    val sioInfo = sioModel.readId(timeoutMs = 3000)
                    ProbeResult(
                        usbDevice = deviceSummary,
                        detectedAppType = null,
                        uefiHelloSucceeded = false,
                        simpleIoInfo = sioInfo
                    )
                } catch (e: Exception) {
                    AppLogger.logException(e, "SimpleIO SioId (0x01) PROBE error")
                    ProbeResult(
                        usbDevice = deviceSummary,
                        detectedAppType = null,
                        uefiHelloSucceeded = false,
                        errorMessage = "SimpleIO SioId (0x01) failed: ${e.message}"
                    )
                }
            }
        }

        return connection.use { conn ->
            try {
                val uefiModel = NokiaUefiModel(conn)
                // Read-only NOKI hello handshake with fast 3,000 ms timeout so a stalled pipe fails fast
                val helloResponse = uefiModel.executeRawMethod(
                    byteArrayOf('N'.code.toByte(), 'O'.code.toByte(), 'K'.code.toByte(), 'I'.code.toByte()),
                    label = "NOKI (Hello)",
                    timeoutMs = 3000
                )
                val helloOk = helloResponse != null && helloResponse.size >= 4 &&
                    ByteOperations.readAsciiString(helloResponse, 0, 4) == "NOKI"

                val appType = try {
                    uefiModel.getFlashAppType(timeoutMs = 3000)
                } catch (e: Exception) {
                    if (!helloOk) {
                        val hint = "USB pipe stalled or timed out (3s) on ${deviceSummary.vidHex}:${deviceSummary.pidHex} " +
                            "during NOKI/NOKV handshake. Unplug and re-plug USB OTG, or hold Power + Volume Down (10s) to reboot " +
                            "the Lumia into fresh UEFI Flash / Normal mode and retry PROBE."
                        AppLogger.log("PROBE fast-fail: $hint (${e.message})")
                        return ProbeResult(
                            usbDevice = deviceSummary,
                            detectedAppType = null,
                            uefiHelloSucceeded = false,
                            errorMessage = hint
                        )
                    }
                    throw e
                }
                AppLogger.log("Detected UEFI FlashAppType: $appType (NOKI=$helloOk)")

                when (appType) {
                    FlashAppType.BootManager -> {
                        val bootMgr = LumiaBootManagerAppModel(conn)
                        val bootInfo = bootMgr.readPhoneInfo()
                        val gpt = try {
                            bootMgr.readGpt().partitions
                        } catch (e: Exception) {
                            AppLogger.log("ReadGPT in BootManager skipped/failed: ${e.message}")
                            emptyList<GptPartition>()
                        }
                        ProbeResult(
                            usbDevice = deviceSummary,
                            detectedAppType = appType,
                            uefiHelloSucceeded = helloOk,
                            bootManagerInfo = bootInfo,
                            gptPartitions = gpt
                        )
                    }

                    FlashAppType.PhoneInfoApp -> {
                        val phoneInfoModel = LumiaPhoneInfoAppModel(conn)
                        val info = phoneInfoModel.readPhoneInfo(extendedInfo = true)
                        ProbeResult(
                            usbDevice = deviceSummary,
                            detectedAppType = appType,
                            uefiHelloSucceeded = helloOk,
                            phoneInfoAppInfo = info
                        )
                    }

                    FlashAppType.FlashApp -> {
                        val flashModel = LumiaFlashAppModel(conn)
                        val flashInfo = flashModel.readPhoneInfo(extendedInfo = true)
                        val secStatus = flashModel.readSecurityStatus()
                        val flashVer = flashModel.getFlashVersion()
                        val dti = flashModel.readDeviceTargetInfo()
                        val gpt = try {
                            flashModel.readGpt().partitions
                        } catch (e: Exception) {
                            AppLogger.log("ReadGPT in FlashApp skipped/failed: ${e.message}")
                            emptyList<GptPartition>()
                        }
                        ProbeResult(
                            usbDevice = deviceSummary,
                            detectedAppType = appType,
                            uefiHelloSucceeded = helloOk,
                            flashAppInfo = flashInfo,
                            gptPartitions = gpt,
                            securityStatus = secStatus,
                            flashVersion = flashVer,
                            deviceTargetingInfo = dti
                        )
                    }

                    FlashAppType.Unknown -> {
                        ProbeResult(
                            usbDevice = deviceSummary,
                            detectedAppType = FlashAppType.Unknown,
                            uefiHelloSucceeded = helloOk,
                            errorMessage = "Device responded with unknown FlashAppType."
                        )
                    }
                }
            } catch (e: Exception) {
                AppLogger.logException(e, "PROBE query error")
                ProbeResult(
                    usbDevice = deviceSummary,
                    detectedAppType = null,
                    uefiHelloSucceeded = false,
                    errorMessage = "PROBE error: ${e.message}"
                )
            }
        }
    }

    /**
     * Sends Microsoft UEFI SimpleIO `SioReboot (0x0A)` to a connected `0x045E:0x062A` device.
     */
    suspend fun sendSimpleIoReboot(
        deviceSummary: UsbDeviceSummary,
        chosenInterfaceId: Int? = null
    ) {
        if (!deviceSummary.hasPermission) {
            val granted = usbTransport.requestPermission(deviceSummary.deviceName)
            if (!granted) {
                throw WPinternalsException("USB permission was not granted for ${deviceSummary.deviceName}.")
            }
        }
        val conn = usbTransport.openConnection(deviceSummary.deviceName, interfaceId = chosenInterfaceId)
        conn.use { activeConn ->
            SimpleIoModel(AndroidSimpleIoTransport(activeConn)).reboot()
        }
    }

    /**
     * Sends Microsoft UEFI SimpleIO `SioMassStorage (0x0B)` to switch a connected `0x045E:0x062A`
     * device into USB Mass Storage mode.
     */
    suspend fun sendSimpleIoMassStorage(
        deviceSummary: UsbDeviceSummary,
        chosenInterfaceId: Int? = null
    ) {
        if (!deviceSummary.hasPermission) {
            val granted = usbTransport.requestPermission(deviceSummary.deviceName)
            if (!granted) {
                throw WPinternalsException("USB permission was not granted for ${deviceSummary.deviceName}.")
            }
        }
        val conn = usbTransport.openConnection(deviceSummary.deviceName, interfaceId = chosenInterfaceId)
        conn.use { activeConn ->
            SimpleIoModel(AndroidSimpleIoTransport(activeConn)).switchToMassStorage()
        }
    }

    /**
     * Port of `SwitchModeViewModel.NewDeviceArrived` (`SwitchModeViewModel.cs` lines 287-349) and
     * `NokiaCareSuiteModel.RebootToFlashMode()` (`NokiaCareSuiteModel.cs` lines 74-83)
     * for switching a running phone (`Lumia_Normal` or `Lumia_Label`) to Flash mode.
     *
     * Sends the `SetDeviceMode` JSON message to the bulk OUT pipe of the Normal/Label interface,
     * does not wait for a reply, then uses the attach/detach handling (`waitForArrival`) to wait
     * for the phone to reappear in Flash mode, re-request USB permission, and re-run PROBE.
     */
    suspend fun switchRunningPhoneToFlashMode(
        deviceSummary: UsbDeviceSummary,
        chosenInterfaceId: Int? = null,
        onStatusUpdate: (String) -> Unit
    ): ProbeResult {
        if (!deviceSummary.hasPermission) {
            onStatusUpdate("Requesting USB permission for ${deviceSummary.productName ?: deviceSummary.deviceName}...")
            val granted = usbTransport.requestPermission(deviceSummary.deviceName)
            if (!granted) {
                throw WPinternalsException("USB permission was not granted for ${deviceSummary.deviceName}.")
            }
        }

        if (deviceSummary.detectedPhoneInterface == PhoneInterfaces.Lumia_Normal ||
            deviceSummary.detectedPhoneInterface == PhoneInterfaces.Lumia_Label ||
            deviceSummary.detectedPhoneInterface == null
        ) {
            // Original C# method: SwitchModeViewModel.NewDeviceArrived (Normal / Label -> Flash)
            onStatusUpdate("Sending SetDeviceMode JSON to ${deviceSummary.productName ?: deviceSummary.deviceName}...")
            val conn = usbTransport.openConnection(deviceSummary.deviceName, interfaceId = chosenInterfaceId)
            try {
                val ncsdModel = NokiaCareSuiteModel(conn)
                // Writes JSON-RPC SetDeviceMode to Bulk OUT pipe and does NOT wait for a reply
                ncsdModel.rebootToFlashMode()
            } finally {
                conn.close()
            }

            onStatusUpdate("Waiting for phone to reboot and reappear in Flash mode...")
            AppLogger.log("SetDeviceMode sent; waiting for USB detach/re-attach in Flash/Bootloader mode...")
            val arrived = usbTransport.waitForArrival(
                timeoutMs = 25_000L,
                previousDeviceName = deviceSummary.deviceName,
                previousProductId = deviceSummary.productId
            ) ?: throw WPinternalsException(
                "Phone did not reboot into Flash mode within 25s after sending SetDeviceMode. " +
                    "Check the Hex Log for which USB Interface # was used, select a different Vendor-Specific (0xFF) interface in the Interface Chooser, and try again."
            )

            if (!arrived.hasPermission) {
                onStatusUpdate("Re-requesting USB permission for ${arrived.productName ?: arrived.deviceName}...")
                val granted = usbTransport.requestPermission(arrived.deviceName)
                if (!granted) {
                    throw WPinternalsException("USB permission was not granted after phone reconnected in ${arrived.vidHex}:${arrived.pidHex}.")
                }
            }
        }

        // Now ensure the phone is in FlashApp mode (handles BootManager -> FlashApp if it booted into BootManager first).
        // Pass chosenInterfaceId = null so the stale Normal-mode interface index is not reused on the Flash-mode USB device.
        val (flashConn, _) = ensureFlashAppMode(chosenInterfaceId = null, onStatusUpdate = onStatusUpdate)
        flashConn.close()

        val activeDevice = usbTransport.selectedDevice.value
            ?: usbTransport.refreshDevices().firstOrNull { it.detectedPhoneInterface != null }
            ?: throw WPinternalsException("Phone disconnected after switching to Flash mode.")

        onStatusUpdate("Running read-only PROBE in Flash mode...")
        return probeDevice(activeDevice)
    }

    /**
     * Port of `SwitchModeViewModel.StartSwitch()` (`SwitchModeViewModel_dac5280b.cs` lines 355-360 and 410-417)
     * and `SwitchModeViewModel.NewDeviceArrived` (lines 665-683) for switching the phone from
     * Flash mode (`Lumia_Flash` / `FlashAppType.FlashApp`) or PhoneInfo app mode (`Lumia_PhoneInfo` / `FlashAppType.PhoneInfoApp`)
     * to Normal mode (`PhoneInterfaces.Lumia_Normal`).
     *
     * - In Flash mode (`FlashAppType.FlashApp`): calls `LumiaFlashAppModel.resetPhone()` (`NOKR`).
     * - In PhoneInfo app mode (`FlashAppType.PhoneInfoApp`): calls `LumiaPhoneInfoAppModel.continueBoot()` (`NOKA`).
     * - Waits for the phone to reappear using `usbTransport.waitForArrival` and logs its new mode.
     */
    suspend fun bootToNormalMode(
        deviceSummary: UsbDeviceSummary,
        knownAppType: FlashAppType? = null,
        chosenInterfaceId: Int? = null,
        onStatusUpdate: (String) -> Unit
    ): ProbeResult {
        if (!deviceSummary.hasPermission) {
            onStatusUpdate("Requesting USB permission for ${deviceSummary.productName ?: deviceSummary.deviceName}...")
            val granted = usbTransport.requestPermission(deviceSummary.deviceName)
            if (!granted) {
                throw WPinternalsException("USB permission was not granted for ${deviceSummary.deviceName}.")
            }
        }

        val conn = usbTransport.openConnection(deviceSummary.deviceName, interfaceId = chosenInterfaceId)
        try {
            val appType = knownAppType ?: NokiaUefiModel(conn).getFlashAppType()
            when (appType) {
                FlashAppType.FlashApp -> {
                    // Original C#: SwitchModeViewModel.StartSwitch() case PhoneInterfaces.Lumia_Flash -> case PhoneInterfaces.Lumia_Normal
                    // ((LumiaFlashAppModel)PhoneNotifier.CurrentModel).ResetPhone();
                    onStatusUpdate("Rebooting phone to Normal mode...")
                    AppLogger.log("Rebooting phone to Normal mode")
                    LumiaFlashAppModel(conn).resetPhone()
                }
                FlashAppType.PhoneInfoApp -> {
                    // Original C#: SwitchModeViewModel.StartSwitch() case PhoneInterfaces.Lumia_PhoneInfo -> case PhoneInterfaces.Lumia_Normal
                    // ((LumiaPhoneInfoAppModel)PhoneNotifier.CurrentModel).ContinueBoot();
                    // TODO(UNVERIFIED): SwitchModeViewModel.cs line 414 has "// TODO: Handle which app we go to and reboot too!" after ContinueBoot().
                    onStatusUpdate("Rebooting phone to Normal mode...")
                    AppLogger.log("Rebooting phone to Normal mode")
                    LumiaPhoneInfoAppModel(conn).continueBoot()
                }
                else -> {
                    throw WPinternalsException(
                        "Boot to Normal mode is only supported from Flash mode or PhoneInfo app mode (current UEFI app: $appType)."
                    )
                }
            }
        } finally {
            conn.close()
        }

        onStatusUpdate("Waiting for phone to reappear in Normal mode...")
        var arrived = usbTransport.waitForArrival(
            timeoutMs = 30_000L,
            previousDeviceName = deviceSummary.deviceName,
            previousProductId = deviceSummary.productId
        ) ?: throw WPinternalsException("Timed out waiting for phone to reappear over USB after rebooting to Normal mode.")

        // Original C#: SwitchModeViewModel.NewDeviceArrived lines 678-683:
        // else if ((CurrentMode == PhoneInterfaces.Lumia_Bootloader) && (TargetMode == PhoneInterfaces.Lumia_Normal))
        // {
        //     // Do nothing, because booting to Normal shortly goes into Flash mode too.
        //     // Just wait to arrive in Normal mode;
        //     PhoneNotifier.NewDeviceArrived += NewDeviceArrived;
        // }
        if (arrived.detectedPhoneInterface == PhoneInterfaces.Lumia_Bootloader ||
            arrived.detectedPhoneInterface == PhoneInterfaces.Lumia_Flash
        ) {
            AppLogger.log(
                "Phone briefly enumerated in ${arrived.detectedPhoneInterface.displayName} (${arrived.vidHex}:${arrived.pidHex}) during boot; waiting for Normal mode arrival..."
            )
            val secondArrival = usbTransport.waitForArrival(timeoutMs = 25_000L)
            if (secondArrival != null) {
                arrived = secondArrival
            }
        }

        val newModeLabel = arrived.detectedPhoneInterface?.displayName ?: "Unrecognized USB Interface"
        AppLogger.log("Phone reappeared after Boot to Normal mode: $newModeLabel (${arrived.vidHex}:${arrived.pidHex})")
        onStatusUpdate("Phone reappeared in $newModeLabel (${arrived.vidHex}:${arrived.pidHex})")

        return probeDevice(arrived, chosenInterfaceId = chosenInterfaceId)
    }

    /**
     * Port of `SwitchModeViewModel.StartSwitch()` & `NewDeviceArrived` (`SwitchModeViewModel_dac5280b.cs`)
     * for switching the connected Lumia from Normal/Label (`NokiaCareSuiteModel`), BootManager (`Lumia_Bootloader`),
     * or PhoneInfoApp to `FlashApp`.
     *
     * Handles USB identity change, detach/re-attach events, permission re-request, and re-detection.
     */
    suspend fun ensureFlashAppMode(
        chosenInterfaceId: Int? = null,
        onStatusUpdate: (String) -> Unit
    ): Pair<AndroidUsbConnection, LumiaFlashAppPhoneInfo> {
        var currentSummary = usbTransport.selectedDevice.value
            ?: usbTransport.refreshDevices().firstOrNull { it.detectedPhoneInterface != null }
            ?: throw WPinternalsException("No Nokia Lumia USB device detected.")

        if (!currentSummary.hasPermission) {
            onStatusUpdate("Requesting USB permission for ${currentSummary.productName ?: currentSummary.deviceName}...")
            val granted = usbTransport.requestPermission(currentSummary.deviceName)
            if (!granted) {
                throw WPinternalsException("USB permission was not granted for ${currentSummary.deviceName}.")
            }
        }

        // Original C# method: SwitchModeViewModel.NewDeviceArrived (Normal / Label -> Flash via NokiaCareSuiteModel.RebootToFlashMode)
        if (currentSummary.detectedPhoneInterface == PhoneInterfaces.Lumia_Normal ||
            currentSummary.detectedPhoneInterface == PhoneInterfaces.Lumia_Label
        ) {
            onStatusUpdate("Rebooting phone from ${currentSummary.detectedPhoneInterface.displayName} to Flash mode...")
            val normalConn = usbTransport.openConnection(currentSummary.deviceName, interfaceId = chosenInterfaceId)
            try {
                NokiaCareSuiteModel(normalConn).rebootToFlashMode()
            } finally {
                normalConn.close()
            }

            onStatusUpdate("Waiting for Lumia to reconnect in Flash mode...")
            currentSummary = usbTransport.waitForArrival(
                timeoutMs = 25_000L,
                previousDeviceName = currentSummary.deviceName,
                previousProductId = currentSummary.productId
            ) ?: throw WPinternalsException("Timed out waiting for Lumia to reconnect after SetDeviceMode.")
        }

        val initialConn = usbTransport.openConnection(currentSummary.deviceName)
        val uefiModel = NokiaUefiModel(initialConn)
        val currentAppType = try {
            uefiModel.getFlashAppType()
        } catch (e: Exception) {
            initialConn.close()
            throw e
        }

        if (currentAppType == FlashAppType.FlashApp) {
            val flashModel = LumiaFlashAppModel(initialConn)
            val info = flashModel.readPhoneInfo(extendedInfo = true)
            return initialConn to info
        }

        // Original C# method: SwitchModeViewModel.NewDeviceArrived (Bootloader -> Flash)
        onStatusUpdate("Switching Lumia from $currentAppType to FlashApp mode...")
        AppLogger.log("Switching from $currentAppType to FlashApp mode (SwitchModeViewModel.StartSwitch)")

        try {
            if (currentAppType == FlashAppType.PhoneInfoApp) {
                val phoneInfoModel = LumiaPhoneInfoAppModel(initialConn)
                phoneInfoModel.switchToFlashAppContext()
            } else if (currentAppType == FlashAppType.BootManager) {
                val bootMgr = LumiaBootManagerAppModel(initialConn)
                val info = bootMgr.readPhoneInfo()
                if (info.bootManagerProtocolVersionMajor >= 2) {
                    bootMgr.switchToFlashAppContext()
                } else {
                    bootMgr.resetPhoneToFlashMode()
                }
            }

            // Wait briefly to see if context switch happened in-place or triggered a USB re-enumeration
            delay(600)
            val newType = NokiaUefiModel(initialConn).getFlashAppType()
            if (newType == FlashAppType.FlashApp) {
                AppLogger.log("In-place context switch to FlashApp succeeded.")
                val flashModel = LumiaFlashAppModel(initialConn)
                return initialConn to flashModel.readPhoneInfo(extendedInfo = true)
            }
        } catch (_: Exception) {
            AppLogger.log("Device is re-enumerating over USB after mode switch...")
        }
        initialConn.close()

        // Device detached and is reconnecting with new USB identity
        onStatusUpdate("Waiting for Lumia to reconnect in Flash mode...")
        val reconnected = usbTransport.waitForArrival(timeoutMs = 20_000L)
            ?: throw WPinternalsException("Timed out waiting for Lumia to reconnect in Flash mode.")

        onStatusUpdate("Reconnected to ${reconnected.productName ?: reconnected.deviceName} (${reconnected.vidHex}:${reconnected.pidHex}). Verifying FlashApp...")
        val newConn = usbTransport.openConnection(reconnected.deviceName)
        val flashModel = LumiaFlashAppModel(newConn)
        val finalAppType = try {
            flashModel.getFlashAppType()
        } catch (e: Exception) {
            newConn.close()
            throw e
        }
        if (finalAppType != FlashAppType.FlashApp) {
            newConn.close()
            throw WPinternalsException("Expected FlashApp mode after switch, but phone reported $finalAppType")
        }
        return newConn to flashModel.readPhoneInfo(extendedInfo = true)
    }

    /**
     * Step 2: DRY RUN — Parses a `.ffu` via SAF streaming, checks if it matches the phone,
     * and generates every exact write operation FLASH would perform without sending a single byte to the phone.
     *
     * Port of `LumiaFlashRomViewModel.FlashFFUTask` (`LumiaFlashRomViewModel_e5fff2b3.cs`) and
     * `LumiaFlashAppModel.FlashFFU` (`LumiaFlashAppModel_2a9f6912.cs`).
     */
    fun runDryRun(
        ffuUri: Uri,
        ffuDisplayName: String,
        latestProbeResult: ProbeResult?
    ): DryRunTicket {
        AppLogger.log("Starting DRY RUN for FFU: $ffuDisplayName ($ffuUri)")

        // 1. Parse FFU headers and GPT via FileChannel (streaming only, never loading full FFU into RAM)
        val ffu = FfuFile.parseFromUri(context.contentResolver, ffuUri, ffuDisplayName)
        val totalSizeLong = ffu.totalSize.toLong()
        val headerSizeInt = ffu.headerSize.toInt()
        val payloadSizeLong = ffu.payloadSize.toLong()

        AppLogger.log(
            "Parsed FFU: PlatformID='${ffu.platformId}', TotalSize=$totalSizeLong bytes, " +
                "HeaderSize=0x${"%X".format(headerSizeInt)}, PayloadSize=0x${"%X".format(payloadSizeLong)}, " +
                "ChunkSize=0x${"%X".format(ffu.chunkSize)}, Firmware='${ffu.firmwareVersion ?: "N/A"}'"
        )

        // Compute SHA-256 digest of SecurityHeader for auditability
        val secHashHex = try {
            val digest = MessageDigest.getInstance("SHA-256").digest(ffu.securityHeader)
            HexConverter.convertHexToString(digest, "", maxBytes = 16)
        } catch (_: Exception) {
            "N/A"
        }

        // 2. Inspect phone state from the latest PROBE (no USB writes are performed during DRY RUN)
        val flashInfo = latestProbeResult?.flashAppInfo
        val phoneInfo = latestProbeResult?.phoneInfoAppInfo
        val simpleIoInfo = latestProbeResult?.simpleIoInfo
        val usbDevice = latestProbeResult?.usbDevice
        val isSimpleIoMode = simpleIoInfo != null

        val phonePlatformId = flashInfo?.platformId
            ?: simpleIoInfo?.deviceFriendlyName?.takeIf { it.isNotBlank() }
            ?: phoneInfo?.type
            ?: "UNKNOWN (Run PROBE in FlashApp or SimpleIO mode)"

        val phoneRkhHex = flashInfo?.rkh?.let { HexConverter.convertHexToString(it, "") }
            ?: simpleIoInfo?.deviceUniqueId
            ?: "UNKNOWN"

        val phoneChargePercent = flashInfo?.chargeLevelPercent?.toInt()
        val isBootloaderSecure = flashInfo?.isBootloaderSecure ?: true

        // Port of LumiaFlashRomViewModel.FlashFFUTask lines 74-76:
        val optionsByte: Byte = if (!isBootloaderSecure) {
            FlashOptions.SkipSignatureCheck
        } else {
            0.toByte()
        }

        // Port of LumiaFlashAppModel.FlashFFU lines 651-670 (or SimpleIO 0x02 SioFlash streaming):
        val supportedMaskInt = flashInfo?.secureFfuSupportedProtocolMask?.toInt()
            ?: (FfuProtocol.ProtocolSyncV1.mask or FfuProtocol.ProtocolSyncV2.mask)
        val isProtocolSupported = if (isSimpleIoMode) {
            true
        } else {
            (supportedMaskInt and (FfuProtocol.ProtocolSyncV1.mask or FfuProtocol.ProtocolSyncV2.mask)) != 0
        }
        val useProtocolSyncV2 = !isSimpleIoMode && (supportedMaskInt and FfuProtocol.ProtocolSyncV2.mask) != 0

        // Transfer size: SimpleIO uses <= 16 KB framed packets (4B LE length + <= 16,380B FFU data);
        // Nokia FlashApp uses WriteBufferSize for v2, ChunkSize for v1, or 256 KB fallback.
        val transferSize = when {
            isSimpleIoMode -> SimpleIoModel.MAX_PACKET_PAYLOAD_BYTES
            !useProtocolSyncV2 -> if (ffu.chunkSize > 0) ffu.chunkSize else 0x40000
            else -> {
                val phoneWriteBuf = flashInfo?.writeBufferSize?.toInt() ?: 0
                if (phoneWriteBuf > 0) phoneWriteBuf else 0x40000 // 256 KB fallback
            }
        }

        // Platform ID compatibility check against ALL Platform IDs declared in the FFU StoreHeader
        val ffuPlatformIdsClean = ffu.platformIds.ifEmpty {
            listOf(ffu.platformId.trim()).filter { it.isNotEmpty() }
        }
        val ffuPlatformClean = ffuPlatformIdsClean.joinToString(", ")
        val phonePlatformClean = phonePlatformId.trim()
        val reportedPhoneIdForCheck = flashInfo?.platformId ?: simpleIoInfo?.deviceFriendlyName
        val platformCheck = FfuFlasher.verifyPlatformIdCompatibility(
            ffuPlatformIds = ffuPlatformIdsClean,
            phonePlatformId = reportedPhoneIdForCheck
        )
        val isPlatformMatched = (flashInfo != null || simpleIoInfo != null) && platformCheck.isMatched

        val hasBatteryWarning = phoneChargePercent != null && phoneChargePercent in 0..49

        val blockerReason = when {
            usbDevice == null -> "No Lumia device has been probed yet. Run PROBE first."
            flashInfo == null && simpleIoInfo == null -> "Phone was probed in ${latestProbeResult.detectedAppType ?: "non-FlashApp"} mode. Switch or reconnect in FlashApp or SimpleIO mode and run PROBE to verify Platform ID."
            !isProtocolSupported -> "Sync protocol v1 or v2 is not supported by phone (mask=0x${"%04X".format(supportedMaskInt)})."
            !isPlatformMatched -> platformCheck.errorMessage
                ?: "PLATFORM ID MISMATCH! FFU targets '$ffuPlatformClean' but phone reported '$phonePlatformClean'."
            else -> null
        }

        // 3. Build the exact sequence of USB write packets that FLASH would send
        val plannedWrites = mutableListOf<PlannedFlashWrite>()
        val totalPayloadChunks: Int
        val totalPlannedWritesCount: Int

        if (isSimpleIoMode) {
            // SimpleIO SioFlash (0x02) write plan:
            // Write #0: 1-byte [0x02] (SioFlash)
            plannedWrites.add(
                PlannedFlashWrite(
                    index = 0,
                    commandName = "SimpleIO SioFlash (0x02)",
                    cSharpMethod = "SimpleIOModel.FlashFFU",
                    ffuFileOffset = 0L,
                    payloadBytes = 0,
                    totalUsbPacketBytes = 1,
                    packetHeaderHex = "02",
                    progressByte = 0
                )
            )

            totalPayloadChunks = ((totalSizeLong + transferSize - 1) / transferSize).toInt()
            var position = 0L
            var writeIdx = 1
            while (position < totalSizeLong) {
                val chunkBytesCount = min(transferSize.toLong(), totalSizeLong - position).toInt()
                val progressPct = (((position + chunkBytesCount).toDouble() * 100.0) / totalSizeLong.toDouble()).toInt().coerceIn(0, 100)
                val shouldRecordInPreview = writeIdx <= 40 ||
                    writeIdx % 1000 == 0 ||
                    (position + chunkBytesCount) >= totalSizeLong - (transferSize * 10L)

                if (shouldRecordInPreview) {
                    val lenHdr = ByteArray(4)
                    SimpleIoModel.writeUInt32LE(lenHdr, 0, chunkBytesCount)
                    plannedWrites.add(
                        PlannedFlashWrite(
                            index = writeIdx,
                            commandName = "SimpleIO Framed FFU Packet (u32LE len + data -> SioAck 0x03)",
                            cSharpMethod = "SimpleIOModel.FlashFFU",
                            ffuFileOffset = position,
                            payloadBytes = chunkBytesCount,
                            totalUsbPacketBytes = 4 + chunkBytesCount,
                            packetHeaderHex = HexConverter.convertHexToString(lenHdr, " "),
                            progressByte = progressPct
                        )
                    )
                }
                position += chunkBytesCount
                writeIdx++
            }

            // EOF 4-byte LE 0 marker
            plannedWrites.add(
                PlannedFlashWrite(
                    index = writeIdx,
                    commandName = "SimpleIO End-Of-Stream Marker (u32LE 0 -> SioAck 0x03)",
                    cSharpMethod = "SimpleIOModel.FlashFFU",
                    ffuFileOffset = totalSizeLong,
                    payloadBytes = 0,
                    totalUsbPacketBytes = 4,
                    packetHeaderHex = "00 00 00 00",
                    progressByte = 100
                )
            )
            writeIdx++

            // Final SioReboot (0x0A)
            plannedWrites.add(
                PlannedFlashWrite(
                    index = writeIdx,
                    commandName = "SimpleIO SioReboot (0x0A)",
                    cSharpMethod = "SimpleIOModel.Reboot",
                    ffuFileOffset = totalSizeLong,
                    payloadBytes = 0,
                    totalUsbPacketBytes = 1,
                    packetHeaderHex = "0A",
                    progressByte = 100
                )
            )
            totalPlannedWritesCount = writeIdx + 1
        } else {
            val combinedHeaderBytes = ByteArray(headerSizeInt)
            val headerPacket = LumiaFlashAppModel.buildFfuHeaderV1Packet(combinedHeaderBytes, optionsByte)
            val headerPrefixHex = HexConverter.convertHexToString(headerPacket, " ", maxBytes = 32)

            // Write #0: SendFfuHeaderV1
            plannedWrites.add(
                PlannedFlashWrite(
                    index = 0,
                    commandName = "NOKXFS SendFfuHeaderV1 (0x0001 / Subblock 0x0B)",
                    cSharpMethod = "LumiaFlashAppModel.SendFfuHeaderV1",
                    ffuFileOffset = 0L,
                    payloadBytes = headerSizeInt,
                    totalUsbPacketBytes = headerPacket.size,
                    packetHeaderHex = headerPrefixHex,
                    progressByte = 0
                )
            )

            totalPayloadChunks = ((payloadSizeLong + transferSize - 1) / transferSize).toInt()

            var position = headerSizeInt.toLong()
            var writeIdx = 1
            while (position < totalSizeLong) {
                val chunkBytesCount = min(transferSize.toLong(), totalSizeLong - position).toInt()
                val progressPct = (((position + chunkBytesCount).toDouble() * 100.0) / totalSizeLong.toDouble()).toInt().coerceIn(0, 100)

                val shouldRecordInPreview = writeIdx <= 40 ||
                    writeIdx % 250 == 0 ||
                    (position + chunkBytesCount) >= totalSizeLong - (transferSize * 10L)

                if (shouldRecordInPreview) {
                    val packetHeaderBytes = if (!useProtocolSyncV2) {
                        val hdr = ByteArray(0x1C)
                        System.arraycopy("NOKXFS".toByteArray(Charsets.US_ASCII), 0, hdr, 0x00, 6)
                        System.arraycopy(BigEndian.getBytes(FfuProtocol.ProtocolSyncV1.mask, 2), 0, hdr, 0x06, 2)
                        hdr[0x08] = progressPct.toByte()
                        hdr[0x0B] = 1
                        System.arraycopy(BigEndian.getBytes(0x0000000C, 4), 0, hdr, 0x0C, 4)
                        System.arraycopy(BigEndian.getBytes(chunkBytesCount + 8, 4), 0, hdr, 0x10, 4)
                        System.arraycopy(BigEndian.getBytes(chunkBytesCount, 4), 0, hdr, 0x14, 4)
                        hdr[0x18] = 0
                        hdr
                    } else {
                        val hdr = ByteArray(0x20)
                        System.arraycopy("NOKXFS".toByteArray(Charsets.US_ASCII), 0, hdr, 0x00, 6)
                        System.arraycopy(BigEndian.getBytes(FfuProtocol.ProtocolSyncV2.mask, 2), 0, hdr, 0x06, 2)
                        hdr[0x08] = progressPct.toByte()
                        hdr[0x0B] = 1
                        System.arraycopy(BigEndian.getBytes(0x0000001B, 4), 0, hdr, 0x0C, 4)
                        System.arraycopy(BigEndian.getBytes(chunkBytesCount + 0x0C, 4), 0, hdr, 0x10, 4)
                        System.arraycopy(BigEndian.getBytes(chunkBytesCount, 4), 0, hdr, 0x14, 4)
                        hdr[0x18] = 0
                        hdr
                    }

                    plannedWrites.add(
                        PlannedFlashWrite(
                            index = writeIdx,
                            commandName = if (!useProtocolSyncV2) {
                                "NOKXFS SendFfuPayloadV1 (0x0001 / Subblock 0x0C)"
                            } else {
                                "NOKXFS SendFfuPayloadV2 (0x0004 / Subblock 0x1B)"
                            },
                            cSharpMethod = if (!useProtocolSyncV2) {
                                "LumiaFlashAppModel.SendFfuPayloadV1"
                            } else {
                                "LumiaFlashAppModel.SendFfuPayloadV2"
                            },
                            ffuFileOffset = position,
                            payloadBytes = chunkBytesCount,
                            totalUsbPacketBytes = packetHeaderBytes.size + chunkBytesCount,
                            packetHeaderHex = HexConverter.convertHexToString(packetHeaderBytes, " "),
                            progressByte = progressPct
                        )
                    )
                }

                position += chunkBytesCount
                writeIdx++
            }

            // Final Write: ResetPhone (NOKR)
            plannedWrites.add(
                PlannedFlashWrite(
                    index = writeIdx,
                    commandName = "NOKR ResetPhone",
                    cSharpMethod = "LumiaFlashAppModel.ResetPhone",
                    ffuFileOffset = totalSizeLong,
                    payloadBytes = 0,
                    totalUsbPacketBytes = 4,
                    packetHeaderHex = "4E 4F 4B 52",
                    progressByte = 100
                )
            )
            totalPlannedWritesCount = writeIdx + 1
        }

        val protoSummary = when {
            isSimpleIoMode -> "SimpleIO SioFlash (0x02)"
            useProtocolSyncV2 -> "SyncV2 (0x0004/0x1B)"
            else -> "SyncV1 (0x0001/0x0C)"
        }
        AppLogger.log(
            "DRY RUN complete (0 bytes sent to phone): TotalWrites=$totalPlannedWritesCount, " +
                "Protocol=$protoSummary, TransferSize=$transferSize bytes, ReadyToFlash=${blockerReason == null}"
        )

        return DryRunTicket(
            ffuUriString = ffuUri.toString(),
            ffuDisplayName = ffuDisplayName,
            ffuTotalSize = totalSizeLong,
            ffuHeaderSize = headerSizeInt,
            ffuPayloadSize = payloadSizeLong,
            ffuChunkSize = ffu.chunkSize,
            ffuPlatformId = ffuPlatformClean,
            ffuFirmwareVersion = ffu.firmwareVersion,
            ffuSecurityHashHex = secHashHex,
            gptPartitions = ffu.gpt.partitions,
            phoneUsbDeviceName = usbDevice?.deviceName ?: "NONE",
            phoneVid = usbDevice?.vendorId ?: 0,
            phonePid = usbDevice?.productId ?: 0,
            phonePlatformId = phonePlatformClean,
            phoneRkhHex = phoneRkhHex,
            phoneChargePercent = phoneChargePercent,
            phoneBootloaderSecure = isBootloaderSecure,
            flashOptionsByte = optionsByte,
            useProtocolSyncV2 = useProtocolSyncV2,
            transferSize = transferSize,
            totalPayloadChunks = totalPayloadChunks,
            isPlatformMatched = isPlatformMatched,
            isProtocolSupported = isProtocolSupported,
            hasBatteryWarning = hasBatteryWarning,
            mismatchOrBlockerReason = blockerReason,
            plannedWritesPreview = plannedWrites,
            totalPlannedWritesCount = totalPlannedWritesCount,
            ffuPlatformIds = ffuPlatformIdsClean,
            useSimpleIoProtocol = isSimpleIoMode
        )
    }

    /**
     * Step 3: FLASH — Executes the exact sequence verified by DRY RUN, streaming the `.ffu` file in chunks
     * from disk over USB Bulk transfer, with single-retry error recovery and diagnostic state capture.
     *
     * Port of `LumiaFlashRomViewModel.FlashFFUTask` (`LumiaFlashRomViewModel_e5fff2b3.cs`) and
     * `LumiaFlashAppModel.FlashFFU` (`LumiaFlashAppModel_2a9f6912.cs`).
     */
    suspend fun executeFlash(
        ticket: DryRunTicket,
        isCancelled: () -> Boolean = { false },
        onProgress: (stage: String, percentage: Int, bytesWritten: Long, totalBytes: Long, speedMbps: Double, etaSeconds: Long?, retriesUsed: Int) -> Unit
    ): FlashExecutionResult {
        val startTimeMs = SystemClock.elapsedRealtime()
        var retriesUsed = 0
        var currentOffset = 0L
        var chunksSent = 0
        var activeFlashModel: LumiaFlashAppModel? = null
        var activeSimpleIoModel: SimpleIoModel? = null

        if (!ticket.isReadyToFlash) {
            return FlashExecutionResult(
                succeeded = false,
                bytesFlashed = 0L,
                chunksSent = 0,
                retriesUsed = 0,
                elapsedMs = 0L,
                averageSpeedMbps = 0.0,
                errorMessage = ticket.mismatchOrBlockerReason ?: "Dry Run ticket is not valid for flashing."
            )
        }

        val ffuUri = Uri.parse(ticket.ffuUriString)
        var pfd: ParcelFileDescriptor? = null

        return try {
            if (ticket.useSimpleIoProtocol) {
                onProgress("Verifying Microsoft UEFI SimpleIO (0x045E:0x062A)...", 0, 0L, ticket.ffuTotalSize, 0.0, null, 0)
                val targetDevice = usbTransport.refreshDevices().firstOrNull {
                    it.deviceName == ticket.phoneUsbDeviceName ||
                        (it.vendorId == FfuFlasher.VID_MICROSOFT && it.productId == FfuFlasher.PID_MICROSOFT_SIMPLE_IO)
                } ?: throw WPinternalsException("SimpleIO device (0x045E:0x062A) is no longer connected.")

                if (!targetDevice.hasPermission) {
                    val granted = usbTransport.requestPermission(targetDevice.deviceName)
                    if (!granted) {
                        throw WPinternalsException("USB permission was not granted for ${targetDevice.deviceName}.")
                    }
                }

                // Reuse FriendlyName already verified by PROBE / DRY RUN — do NOT send a redundant
                // SioId (0x01) before SioFlash (0x02) on 0x045E:0x062A.
                val probedFriendlyName = ticket.phonePlatformId.trim()
                val probeCheck = FfuFlasher.verifyPlatformIdCompatibility(
                    ffuPlatformIds = ticket.ffuPlatformIds,
                    phonePlatformId = probedFriendlyName
                )
                if (!probeCheck.isMatched) {
                    throw WPinternalsException(
                        probeCheck.errorMessage
                            ?: "Aborting SimpleIO Flash: Probed DeviceFriendlyName '$probedFriendlyName' does not match FFU Platform ID '${ticket.ffuPlatformId}'."
                    )
                }
                AppLogger.log(
                    "SimpleIO FLASH: Reusing PROBE-verified DeviceFriendlyName='$probedFriendlyName'; " +
                        "opening 0x045E:0x062A and entering SioFlash (0x02) directly (skipping redundant SioId 0x01)."
                )

                val sioConn = usbTransport.openConnection(targetDevice.deviceName)
                sioConn.use { conn ->
                    val sioModel = SimpleIoModel(AndroidSimpleIoTransport(conn))
                    activeSimpleIoModel = sioModel

                    pfd = context.contentResolver.openFileDescriptor(ffuUri, "r")
                        ?: throw WPinternalsException("Unable to open FFU file descriptor for SimpleIO streaming.")

                    FileInputStream(pfd!!.fileDescriptor).channel.use { channel ->
                        channel.position(0L)
                        val progressUpdater = ProgressUpdater(ticket.ffuTotalSize) { pct, etaSec, speedMbps ->
                            onProgress(
                                "SimpleIO SioFlash (0x02): ${ticket.ffuDisplayName}...",
                                pct,
                                currentOffset,
                                ticket.ffuTotalSize,
                                speedMbps,
                                etaSec,
                                retriesUsed
                            )
                        }

                        val stats = sioModel.flashFfuStream(
                            totalSizeBytes = ticket.ffuTotalSize,
                            readNextChunk = { dest, maxLen ->
                                var totalRead = 0
                                val bb = ByteBuffer.wrap(dest, 0, maxLen)
                                while (totalRead < maxLen) {
                                    val r = channel.read(bb)
                                    if (r < 0) break
                                    totalRead += r
                                }
                                totalRead
                            },
                            isCancelled = isCancelled,
                            onLog = { msg -> AppLogger.log(msg) },
                            onProgress = { bytesSent, packetsSent, nackRetries ->
                                currentOffset = bytesSent
                                chunksSent = packetsSent
                                retriesUsed = nackRetries
                                progressUpdater.setProgress(bytesSent)
                            },
                            rebootAfterSuccess = true
                        )
                        currentOffset = stats.bytesSent
                        chunksSent = stats.packetsSent
                        retriesUsed = stats.retriesUsed
                        onProgress("SimpleIO SioReboot (0x0A) sent", 100, currentOffset, ticket.ffuTotalSize, 0.0, 0L, retriesUsed)
                    }
                }
            } else {
            onProgress("Verifying Lumia FlashApp mode...", 0, 0L, ticket.ffuTotalSize, 0.0, null, 0)
            val (usbConn, flashInfo) = ensureFlashAppMode { status ->
                onProgress(status, 0, 0L, ticket.ffuTotalSize, 0.0, null, retriesUsed)
            }

            usbConn.use { conn ->
                // MANDATORY PRE-FLASH SAFETY CHECK: Re-verify live Platform ID against ALL FFU Platform IDs
                val livePlatform = flashInfo.platformId?.trim().orEmpty()
                val liveCheck = FfuFlasher.verifyPlatformIdCompatibility(
                    ffuPlatformIds = ticket.ffuPlatformIds,
                    phonePlatformId = livePlatform
                )
                if (!liveCheck.isMatched) {
                    throw WPinternalsException(
                        liveCheck.errorMessage
                            ?: "Aborting Flash: Live phone Platform ID '$livePlatform' does not match FFU Platform ID '${ticket.ffuPlatformId}'."
                    )
                }

                val flashModel = LumiaFlashAppModel(conn)
                activeFlashModel = flashModel
                // Disable UEFI reboot timeout before long flash operation
                flashModel.disableRebootTimeOut()

                pfd = context.contentResolver.openFileDescriptor(ffuUri, "r")
                    ?: throw WPinternalsException("Unable to open FFU file descriptor for streaming.")

                FileInputStream(pfd!!.fileDescriptor).channel.use { channel ->
                    val progressUpdater = ProgressUpdater(ticket.ffuTotalSize) { pct, etaSec, speedMbps ->
                        onProgress(
                            "Flashing ${ticket.ffuDisplayName}...",
                            pct,
                            currentOffset,
                            ticket.ffuTotalSize,
                            speedMbps,
                            etaSec,
                            retriesUsed
                        )
                    }

                    // 1. Read and send combined FFU header (SendFfuHeaderV1) - no retry, never resend header
                    currentOffset = 0L
                    val combinedHeader = ByteArray(ticket.ffuHeaderSize)
                    channel.position(0L)
                    val headerRead = channel.read(ByteBuffer.wrap(combinedHeader))
                    if (headerRead != ticket.ffuHeaderSize) {
                        throw WPinternalsException("Short read on FFU combined header: expected ${ticket.ffuHeaderSize}, got $headerRead")
                    }

                    AppLogger.log(
                        "FLASH Write #0: SendFfuHeaderV1 (offset=0x0, size=0x${"%X".format(ticket.ffuHeaderSize)}, options=0x${"%02X".format(ticket.flashOptionsByte)})"
                    )

                    executeWithSingleRetry(
                        operationDescription = "SendFfuHeaderV1 at offset 0x0",
                        onRetry = {}
                    ) {
                        flashModel.sendFfuHeaderV1(combinedHeader, ticket.flashOptionsByte)
                    }

                    currentOffset = ticket.ffuHeaderSize.toLong()
                    progressUpdater.setProgress(currentOffset)

                    // 2. Stream payload chunks in transferSize blocks (never loading entire FFU into RAM, never resending chunks)
                    val transferBuffer = ByteArray(ticket.transferSize)
                    while (currentOffset < ticket.ffuTotalSize) {
                        if (isCancelled()) {
                            AppLogger.log("FLASH CANCELLED BY USER between blocks at offset 0x${"%X".format(currentOffset)} ($chunksSent blocks written).")
                            throw WPinternalsException(
                                "Flash cancelled by user between blocks at offset 0x${"%X".format(currentOffset)} ($chunksSent chunks sent). Phone was NOT rebooted."
                            )
                        }
                        val bytesToRead = min(ticket.transferSize.toLong(), ticket.ffuTotalSize - currentOffset).toInt()
                        val chunkSlice = if (bytesToRead == transferBuffer.size) transferBuffer else ByteArray(bytesToRead)

                        channel.position(currentOffset)
                        var totalReadInChunk = 0
                        val byteBuf = ByteBuffer.wrap(chunkSlice)
                        while (totalReadInChunk < bytesToRead) {
                            val r = channel.read(byteBuf)
                            if (r < 0) throw WPinternalsException("Unexpected EOF while streaming FFU at offset 0x${"%X".format(currentOffset)}")
                            totalReadInChunk += r
                        }

                        val nextOffset = currentOffset + bytesToRead
                        val pct = ((nextOffset.toDouble() * 100.0) / ticket.ffuTotalSize.toDouble()).toInt().coerceIn(0, 100)

                        executeWithSingleRetry(
                            operationDescription = "SendFfuPayload at offset 0x${"%X".format(currentOffset)}",
                            onRetry = {}
                        ) {
                            if (!ticket.useProtocolSyncV2) {
                                flashModel.sendFfuPayloadV1(chunkSlice, pct, 0, currentOffset)
                            } else {
                                flashModel.sendFfuPayloadV2(chunkSlice, pct, 0, currentOffset)
                            }
                        }

                        currentOffset = nextOffset
                        chunksSent++
                        progressUpdater.setProgress(currentOffset)
                    }

                    if (isCancelled()) {
                        AppLogger.log("FLASH CANCELLED BY USER before final ResetPhone (NOKR).")
                        throw WPinternalsException("Flash cancelled by user before final ResetPhone (NOKR).")
                    }

                    // 3. Final write: ResetPhone (NOKR)
                    AppLogger.log("FLASH Complete. Sending ResetPhone (NOKR)...")
                    onProgress("Sending ResetPhone (NOKR)...", 100, currentOffset, ticket.ffuTotalSize, 0.0, 0L, retriesUsed)
                    flashModel.resetPhone()
                }
            }
            }

            val elapsedMs = (SystemClock.elapsedRealtime() - startTimeMs).coerceAtLeast(1L)
            val avgSpeedMbps = (currentOffset.toDouble() / (1024.0 * 1024.0)) / (elapsedMs.toDouble() / 1000.0)
            AppLogger.log(
                "FLASH SUCCEEDED: $currentOffset bytes in ${elapsedMs / 1000.0}s (${"%.2f".format(avgSpeedMbps)} MB/s), Retries=$retriesUsed"
            )

            FlashExecutionResult(
                succeeded = true,
                bytesFlashed = currentOffset,
                chunksSent = chunksSent,
                retriesUsed = retriesUsed,
                elapsedMs = elapsedMs,
                averageSpeedMbps = avgSpeedMbps
            )
        } catch (e: Exception) {
            val elapsedMs = (SystemClock.elapsedRealtime() - startTimeMs).coerceAtLeast(1L)
            val avgSpeedMbps = (currentOffset.toDouble() / (1024.0 * 1024.0)) / (elapsedMs.toDouble() / 1000.0)
            val wpEx = e as? WPinternalsException
            val lastCmd = wpEx?.lastCommandHex
                ?: activeFlashModel?.lastCommandBytes?.let { HexConverter.convertHexToString(it, " ", maxBytes = 48) }
                ?: activeSimpleIoModel?.lastCommandBytes?.let { HexConverter.convertHexToString(it, " ", maxBytes = 48) }
                ?: "N/A"
            val lastResp = wpEx?.lastResponseHex
                ?: activeFlashModel?.lastResponseBytes?.let { HexConverter.convertHexToString(it, " ", maxBytes = 48) }
                ?: activeSimpleIoModel?.lastResponseBytes?.let { HexConverter.convertHexToString(it, " ", maxBytes = 48) }
                ?: "N/A"
            val failedOffset = wpEx?.lastOffsetBytes ?: currentOffset

            AppLogger.logException(e, "FLASH stopped at offset 0x${"%X".format(failedOffset)} ($failedOffset bytes)")
            AppLogger.log("Last Command Hex: $lastCmd")
            AppLogger.log("Last Response Hex: $lastResp")

            FlashExecutionResult(
                succeeded = false,
                bytesFlashed = currentOffset,
                chunksSent = chunksSent,
                retriesUsed = retriesUsed,
                elapsedMs = elapsedMs,
                averageSpeedMbps = avgSpeedMbps,
                errorMessage = e.message ?: "Unknown flashing failure",
                lastCommandHex = lastCmd,
                lastResponseHex = lastResp,
                lastOffsetBytes = failedOffset
            )
        } finally {
            try {
                pfd?.close()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Calls [block] exactly once and rethrows any error immediately.
     * Never resends a header or payload chunk.
     */
    private inline fun executeWithSingleRetry(
        operationDescription: String,
        onRetry: () -> Unit,
        block: () -> Unit
    ) {
        block()
    }
}
