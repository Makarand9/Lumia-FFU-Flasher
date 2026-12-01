package com.example.protocol

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import com.example.usb.AndroidUsbTransport
import com.example.usb.UsbDeviceSummary
import com.example.util.AppLogger
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

/**
 * Result of comparing all Platform IDs declared in an `.ffu` StoreHeader against
 * the connected Lumia's reported Platform ID (`NOKV` / `NOKXFR`).
 */
data class PlatformIdCheckResult(
    val isMatched: Boolean,
    val matchedPlatformId: String?,
    val ffuPlatformIds: List<String>,
    val phonePlatformId: String,
    val errorMessage: String?
)

/**
 * Universal UEFI FFU Flasher (`NOK` FlashApp protocol) supporting both:
 * - Spec A Lumia devices (e.g., Lumia 1020 / 930 — `VID 0x0421`, `PID 0x066E`)
 * - Spec B Lumia devices (e.g., Lumia 950 / 650 — `VID 0x045E`, `PID 0x0A00` / `0x0A02`)
 *
 * Enforces mandatory Platform ID safety verification against ALL Platform IDs in the `.ffu`
 * header before transmitting any flash write blocks, streams blocks directly from SAF without
 * loading the image into RAM, reports live % progress and MB/s speed, and supports clean
 * cancellation between blocks.
 */
class FfuFlasher(
    private val context: Context,
    private val usbTransport: AndroidUsbTransport,
    private val orchestrator: LumiaFlashOrchestrator = LumiaFlashOrchestrator(context, usbTransport)
) {
    private val cancelFlag = AtomicBoolean(false)

    fun cancelBetweenBlocks() {
        cancelFlag.set(true)
    }

    /**
     * Queries `NOKI` / `NOKV` and extended FlashApp info (`NOKXFR` / `NOKT`) on any
     * supported Nokia (`0x0421:0x066E`) or Microsoft (`0x045E:0x0A00`/`0x0A02`) UEFI Flash device.
     */
    fun probeUefiFlashDevice(
        deviceSummary: UsbDeviceSummary,
        chosenInterfaceId: Int? = null
    ): ProbeResult {
        return orchestrator.probeDevice(deviceSummary, chosenInterfaceId = chosenInterfaceId)
    }

    /**
     * Streams a verified `.ffu` image to the phone using the `NOK` FlashApp protocol
     * (`NOKXFS` / `NOKF` / `NOKX` / `NOKR`), checking [isCancelled] before every block.
     */
    suspend fun flashFfu(
        ticket: DryRunTicket,
        isCancelled: () -> Boolean = { cancelFlag.get() },
        onProgress: (stage: String, percentage: Int, bytesWritten: Long, totalBytes: Long, speedMbps: Double, etaSeconds: Long?, retriesUsed: Int) -> Unit
    ): FlashExecutionResult {
        cancelFlag.set(false)
        return orchestrator.executeFlash(
            ticket = ticket,
            isCancelled = { cancelFlag.get() || isCancelled() },
            onProgress = onProgress
        )
    }

    companion object {
        const val VID_NOKIA = 0x0421
        const val PID_NOKIA_UEFI_FLASH = 0x066E
        const val VID_MICROSOFT = 0x045E
        const val PID_MICROSOFT_SIMPLE_IO = 0x062A
        const val PID_MICROSOFT_LUMIA_A00 = 0x0A00
        const val PID_MICROSOFT_UEFI_FLASH = 0x0A02

        /**
         * Returns true if the USB VID/PID matches a known Lumia UEFI Flash Spec A, Spec B,
         * or SimpleIO (`0x045E:0x062A`) device.
         */
        fun isSupportedLumiaFlashVidPid(vendorId: Int, productId: Int): Boolean {
            return (vendorId == VID_NOKIA && productId == PID_NOKIA_UEFI_FLASH) ||
                (
                    vendorId == VID_MICROSOFT && (
                        productId == PID_MICROSOFT_LUMIA_A00 ||
                            productId == PID_MICROSOFT_UEFI_FLASH ||
                            productId == PID_MICROSOFT_SIMPLE_IO
                        )
                    )
        }

        /**
         * MANDATORY SAFETY CHECK: Compares ALL Platform IDs parsed from the `.ffu` header
         * against the connected Lumia's reported Platform ID.
         *
         * Match rule (matching WPinternals / Nokia UEFI FlashApp):
         * - Exact case-insensitive equality, OR
         * - Dot-delimited prefix match (e.g., FFU `"Nokia.MSM8960.P6036.1.2"` matches phone `"Nokia.MSM8960.P6036"`).
         *
         * If no entry matches, returns `isMatched = false` with an explicit error message listing
         * BOTH the FFU Platform ID(s) and the phone's reported Platform ID.
         */
        fun verifyPlatformIdCompatibility(
            ffuPlatformIds: List<String>,
            phonePlatformId: String?
        ): PlatformIdCheckResult {
            val cleanedFfuIds = ffuPlatformIds
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
            val cleanedPhoneId = phonePlatformId?.trim().orEmpty()

            if (cleanedFfuIds.isEmpty()) {
                return PlatformIdCheckResult(
                    isMatched = false,
                    matchedPlatformId = null,
                    ffuPlatformIds = emptyList(),
                    phonePlatformId = cleanedPhoneId.ifEmpty { "UNKNOWN" },
                    errorMessage = "PLATFORM ID MISMATCH: FFU header contains no Platform ID. Phone reported '${cleanedPhoneId.ifEmpty { "UNKNOWN" }}'."
                )
            }

            if (cleanedPhoneId.isEmpty()) {
                return PlatformIdCheckResult(
                    isMatched = false,
                    matchedPlatformId = null,
                    ffuPlatformIds = cleanedFfuIds,
                    phonePlatformId = "UNKNOWN",
                    errorMessage = "PLATFORM ID MISMATCH: Phone Platform ID is UNKNOWN (run PROBE in FlashApp mode). FFU targets: ${cleanedFfuIds.joinToString(", ")}."
                )
            }

            val match = cleanedFfuIds.firstOrNull { candidate ->
                candidate.equals(cleanedPhoneId, ignoreCase = true) ||
                    candidate.startsWith("$cleanedPhoneId.", ignoreCase = true) ||
                    cleanedPhoneId.startsWith("$candidate.", ignoreCase = true)
            }

            return if (match != null) {
                PlatformIdCheckResult(
                    isMatched = true,
                    matchedPlatformId = match,
                    ffuPlatformIds = cleanedFfuIds,
                    phonePlatformId = cleanedPhoneId,
                    errorMessage = null
                )
            } else {
                PlatformIdCheckResult(
                    isMatched = false,
                    matchedPlatformId = null,
                    ffuPlatformIds = cleanedFfuIds,
                    phonePlatformId = cleanedPhoneId,
                    errorMessage = "PLATFORM ID MISMATCH — FLASH ABORTED!\n" +
                        "FFU Platform ID(s): ${cleanedFfuIds.joinToString(", ")}\n" +
                        "Phone Platform ID : $cleanedPhoneId\n" +
                        "Flashing an FFU built for a different Lumia model can permanently brick the device."
                )
            }
        }
    }
}
