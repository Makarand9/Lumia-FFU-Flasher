/*  WinUSBNet library port to Android USB Host API
 *  Original WinUSBNet (C) 2010 Thomas Bleeker (www.madwizard.org)
 *  Original WPinternals (C) 2018 Rene Lergner - @Heathcliff74xda
 *  Licensed under the MIT license.
 */

package com.example.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.hardware.usb.UsbRequest
import android.os.Build
import androidx.core.content.ContextCompat
import com.example.protocol.HexConverter
import com.example.protocol.PhoneInterfaces
import com.example.protocol.WPinternalsException
import com.example.util.AppLogger
import java.nio.ByteBuffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex

/**
 * UI representation of a USB endpoint.
 * Replaces `MadWizard.WinUSBNet.USBPipe` / `WINUSB_PIPE_INFORMATION`.
 */
data class UsbEndpointSummary(
    val address: Int,
    val direction: String,
    val type: String,
    val maxPacketSize: Int
)

/**
 * UI representation of a USB interface.
 * Replaces `MadWizard.WinUSBNet.USBInterface` / `USB_INTERFACE_DESCRIPTOR`.
 */
data class UsbInterfaceSummary(
    val id: Int,
    val alternateSetting: Int = 0,
    val name: String? = null,
    val interfaceClass: Int,
    val interfaceSubclass: Int,
    val interfaceProtocol: Int,
    val endpoints: List<UsbEndpointSummary>,
    val msOsInterfaceGuid: String? = null,
    val matchedWPinternalsGuidLabel: String? = null
)

/**
 * UI representation of a connected USB device.
 * Replaces `MadWizard.WinUSBNet.USBDeviceInfo` & `USBDeviceDescriptor`.
 */
data class UsbDeviceSummary(
    val deviceName: String,
    val vendorId: Int,
    val productId: Int,
    val manufacturerName: String?,
    val productName: String?,
    val serialNumber: String?,
    val hasPermission: Boolean,
    val detectedPhoneInterface: PhoneInterfaces?,
    val interfaces: List<UsbInterfaceSummary>
) {
    val vidHex: String get() = String.format("0x%04X", vendorId)
    val pidHex: String get() = String.format("0x%04X", productId)
}

/**
 * Replaces `MadWizard.WinUSBNet.USBDevice` and `MadWizard.WinUSBNet.USBPipe`
 * using Android's `UsbDeviceConnection`, `UsbInterface`, and `UsbEndpoint`.
 */
class AndroidUsbConnection(
    val usbDevice: UsbDevice,
    private val connection: UsbDeviceConnection,
    val claimedInterface: UsbInterface,
    val inputEndpoint: UsbEndpoint,
    val outputEndpoint: UsbEndpoint,
    val matchedGuidLabel: String? = null
) : AutoCloseable {

    val usbLock = Any()
    var lastWrittenBytes: ByteArray? = null
        private set

    private val isSimpleIo062A: Boolean =
        usbDevice.vendorId == 0x045E && usbDevice.productId == 0x062A

    /**
     * Async URB fallback via Android [UsbRequest] (`USBDEVFS_SUBMITURB`) used once if
     * synchronous `bulkTransfer()` returns `-1` on `0x045E:0x062A` (Lumia SimpleIO).
     */
    private fun transferViaUsbRequest(
        endpoint: UsbEndpoint,
        data: ByteArray,
        offset: Int,
        length: Int,
        timeoutMs: Int,
        isOut: Boolean
    ): Int {
        val request = UsbRequest()
        return try {
            if (!request.initialize(connection, endpoint)) {
                return -1
            }
            val allocLen = length.coerceAtLeast(1)
            val directBuf = ByteBuffer.allocateDirect(allocLen)
            if (isOut) {
                if (length > 0) {
                    directBuf.put(data, offset, length)
                }
                directBuf.flip()
            } else {
                directBuf.limit(length.coerceAtMost(allocLen))
            }

            val queued = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                request.queue(directBuf)
            } else {
                @Suppress("DEPRECATION")
                request.queue(directBuf, length)
            }
            if (!queued) {
                return -1
            }

            val completed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                connection.requestWait(timeoutMs.toLong())
            } else {
                connection.requestWait()
            }
            if (completed != request) {
                try {
                    request.cancel()
                } catch (_: Exception) {
                }
                return -1
            }

            if (isOut) {
                length
            } else {
                val received = directBuf.position().coerceIn(0, length)
                directBuf.flip()
                if (received > 0) {
                    directBuf.get(data, offset, received)
                }
                received
            }
        } catch (e: Exception) {
            AppLogger.log("UsbRequest fallback error on ep 0x${"%02X".format(endpoint.address)}: ${e.message}")
            -1
        } finally {
            try {
                request.close()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Writes [length] bytes starting at [startOffset] over [outEndpoint], NEVER passing more than
     * [MAX_BULK_TRANSFER_BYTES] (16,384 bytes) in a single [UsbDeviceConnection.bulkTransfer] call.
     *
     * Uses the Android API 18+ `bulkTransfer(endpoint, buffer, offset, length, timeout)` overload
     * and retries any slice returning `<= 0` up to [MAX_SLICE_RETRIES] (3) times before throwing.
     * On `0x045E:0x062A` (Lumia SimpleIO), if `bulkTransfer` returns `-1`, automatically retries
     * once via [UsbRequest].
     */
    fun writeBulkChunked(
        outEndpoint: UsbEndpoint,
        data: ByteArray,
        length: Int = data.size,
        timeoutMs: Int = 15000,
        startOffset: Int = 0
    ): Int {
        val snapLen = length.coerceAtMost(16).coerceAtLeast(0)
        val snap = ByteArray(snapLen)
        if (snapLen > 0) {
            System.arraycopy(data, startOffset, snap, 0, snapLen)
        }
        lastWrittenBytes = snap

        var usbRequestTriedOffset = -1
        return writeBulkChunkedInternal(
            data = data,
            startOffset = startOffset,
            length = length,
            maxChunkBytes = MAX_BULK_TRANSFER_BYTES,
            maxRetries = MAX_SLICE_RETRIES,
            onError = { sliceOffset, sliceLen, lastResult, totalWritten ->
                val hexPreview = HexConverter.convertHexToString(snap, "")
                throw WPinternalsException(
                    "Failed to write to pipe: $hexPreview",
                    "bulkTransfer returned $lastResult for slice ($sliceLen B at offset $sliceOffset; " +
                        "wrote $totalWritten of $length B) on OUT endpoint 0x${String.format("%02X", outEndpoint.address)}",
                    lastCommandHex = hexPreview
                )
            }
        ) { buf, off, sliceLen ->
            var res = connection.bulkTransfer(outEndpoint, buf, off, sliceLen, timeoutMs)
            if (res < 0 && isSimpleIo062A && usbRequestTriedOffset != off) {
                usbRequestTriedOffset = off
                AppLogger.log(
                    "0x045E:0x062A bulkTransfer OUT returned $res on ep 0x${"%02X".format(outEndpoint.address)}; " +
                        "retrying once via UsbRequest (${sliceLen}B)..."
                )
                res = transferViaUsbRequest(outEndpoint, buf, off, sliceLen, timeoutMs, isOut = true)
            }
            res
        }
    }

    /**
     * Original C#: `USBPipe.Write(byte[] buffer, int offset, int length)` in `WinUSBNet/USBPipe.cs`
     * Delegates every write (including 917,536-byte FFU Combined Headers and 2,359,296-byte
     * `NOKX` / `ProtocolSyncV2` payload chunks) to [writeBulkChunked] (<= 16,384 bytes per `bulkTransfer`).
     */
    fun writePipe(buffer: ByteArray, offset: Int = 0, length: Int = buffer.size, timeoutMs: Int = 15000) {
        writeBulkChunked(
            outEndpoint = outputEndpoint,
            data = buffer,
            length = length,
            timeoutMs = timeoutMs,
            startOffset = offset
        )
    }

    /**
     * Original C#: `USBPipe.Read(byte[] buffer, int offset, int length)` in `WinUSBNet/USBPipe.cs`
     * Caps each individual `bulkTransfer` IN call at [MAX_BULK_TRANSFER_BYTES] (16,384 bytes)
     * and loops while full 16 KB slices are received and more buffer space remains.
     */
    fun readPipe(buffer: ByteArray, offset: Int = 0, length: Int = buffer.size, timeoutMs: Int = 15000): Int {
        var totalRead = 0
        var usbRequestTried = false
        while (totalRead < length) {
            val sliceLen = minOf(MAX_BULK_TRANSFER_BYTES, length - totalRead)
            var readCount = connection.bulkTransfer(
                inputEndpoint,
                buffer,
                offset + totalRead,
                sliceLen,
                timeoutMs
            )
            if (readCount < 0 && isSimpleIo062A && !usbRequestTried && totalRead == 0) {
                usbRequestTried = true
                AppLogger.log(
                    "0x045E:0x062A bulkTransfer IN returned $readCount on ep 0x${"%02X".format(inputEndpoint.address)}; " +
                        "retrying once via UsbRequest (${sliceLen}B)..."
                )
                readCount = transferViaUsbRequest(
                    inputEndpoint,
                    buffer,
                    offset + totalRead,
                    sliceLen,
                    timeoutMs,
                    isOut = false
                )
            }
            if (readCount < 0) {
                if (totalRead > 0) break
                val lastHex = lastWrittenBytes?.let { HexConverter.convertHexToString(it, "") }
                throw WPinternalsException(
                    "Failed to read from pipe.",
                    "bulkTransfer returned $readCount on IN endpoint 0x${String.format("%02X", inputEndpoint.address)}",
                    lastCommandHex = lastHex
                )
            }
            totalRead += readCount
            // Short packet or 0-byte read terminates the logical USB bulk IN transfer
            if (readCount < sliceLen) break
        }
        return totalRead
    }

    companion object {
        const val MAX_BULK_TRANSFER_BYTES = 16_384 // Android usbfs MAX_USBFS_BUFFER_SIZE (16 KB)
        const val MAX_SLICE_RETRIES = 3

        internal inline fun writeBulkChunkedInternal(
            data: ByteArray,
            startOffset: Int = 0,
            length: Int = data.size - startOffset,
            maxChunkBytes: Int = MAX_BULK_TRANSFER_BYTES,
            maxRetries: Int = MAX_SLICE_RETRIES,
            onError: (sliceOffset: Int, sliceLen: Int, lastResult: Int, totalWritten: Int) -> Nothing,
            transferSlice: (buffer: ByteArray, offset: Int, sliceLen: Int) -> Int
        ): Int {
            if (length == 0) {
                var attempts = 0
                var res = -1
                while (attempts <= maxRetries) {
                    res = transferSlice(data, startOffset, 0)
                    if (res >= 0) return 0
                    attempts++
                }
                onError(startOffset, 0, res, 0)
            }

            var written = 0
            while (written < length) {
                val sliceOffset = startOffset + written
                val sliceLen = minOf(maxChunkBytes, length - written)
                var attempts = 0
                var transferred = -1
                while (attempts <= maxRetries) {
                    transferred = transferSlice(data, sliceOffset, sliceLen)
                    if (transferred > 0) break
                    attempts++
                }
                if (transferred <= 0) {
                    onError(sliceOffset, sliceLen, transferred, written)
                }
                written += transferred
            }
            return written
        }
    }

    /**
     * Original C#: `NokiaPhoneModel.Dispose(bool disposing)` / `USBDevice.Dispose()`
     */
    override fun close() {
        try {
            connection.releaseInterface(claimedInterface)
        } catch (_: Exception) {
        }
        try {
            connection.close()
        } catch (_: Exception) {
        }
    }
}

/**
 * Ported from `ViewModels/PhoneNotifierViewModel.cs` (`WPinternals.PhoneNotifierViewModel`)
 * and `WinUSBNet/USBNotifier.cs` (`MadWizard.WinUSBNet.USBNotifier`).
 *
 * Handles USB device enumeration, VID/PID mode classification, permission requests,
 * attach/detach broadcast events during Lumia mode switches, and opening bulk IN/OUT pipes.
 */
class AndroidUsbTransport(context: Context) {

    private val appContext = context.applicationContext
    private val usbManager: UsbManager? = appContext.getSystemService(Context.USB_SERVICE) as? UsbManager

    private val _devices = MutableStateFlow<List<UsbDeviceSummary>>(emptyList())
    val devices: StateFlow<List<UsbDeviceSummary>> = _devices.asStateFlow()

    private val _selectedDevice = MutableStateFlow<UsbDeviceSummary?>(null)
    val selectedDevice: StateFlow<UsbDeviceSummary?> = _selectedDevice.asStateFlow()

    @Volatile
    private var pendingPermissionDeferred: CompletableDeferred<Boolean>? = null

    @Volatile
    private var pendingArrivalDeferred: CompletableDeferred<UsbDeviceSummary>? = null

    val operationMutex = Mutex()

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    val device: UsbDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    }
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    AppLogger.log("USB permission result for ${device?.deviceName ?: "device"}: granted=$granted")
                    refreshDevices()
                    pendingPermissionDeferred?.complete(granted)
                    pendingPermissionDeferred = null
                }

                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    val device: UsbDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    }
                    AppLogger.log(
                        "USB_DEVICE_ATTACHED: ${device?.deviceName} VID=0x${
                            String.format("%04X", device?.vendorId ?: 0)
                        } PID=0x${String.format("%04X", device?.productId ?: 0)}"
                    )
                    refreshDevices()
                    val summary = _devices.value.find { it.deviceName == device?.deviceName }
                        ?: _devices.value.firstOrNull()
                    if (summary != null) {
                        pendingArrivalDeferred?.complete(summary)
                        pendingArrivalDeferred = null
                    }
                }

                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    val device: UsbDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    }
                    AppLogger.log("Lumia disconnected (USB_DEVICE_DETACHED: ${device?.deviceName})")
                    refreshDevices()
                }
            }
        }
    }

    init {
        try {
            val filter = IntentFilter().apply {
                addAction(ACTION_USB_PERMISSION)
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            }
            ContextCompat.registerReceiver(
                appContext,
                usbReceiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED
            )
        } catch (e: Exception) {
            AppLogger.logException(e, "USB BroadcastReceiver registration warning")
        }
        refreshDevices()
    }

    /**
     * Original C#: `PhoneNotifierViewModel.LumiaNotifier_Arrival(object sender, USBEvent e)` in `ViewModels/PhoneNotifierViewModel.cs`
     * Maps VID & PID to `PhoneInterfaces` prior to `GetFlashAppType()` (`NOKV`) refinement.
     */
    fun classifyPreliminaryInterface(vid: Int, pid: Int): PhoneInterfaces? {
        if (vid == 0x0421 || vid == 0x045E) {
            return when (pid) {
                0x0658 -> PhoneInterfaces.UFP
                0x062A -> PhoneInterfaces.SimpleIO
                0x0660, 0x0713, 0x0A01 -> PhoneInterfaces.Lumia_Label
                0x0661, 0x06FC, 0x0A00 -> PhoneInterfaces.Lumia_Normal
                0x066E, 0x0714, 0x0A02, 0x05EE -> PhoneInterfaces.Lumia_Flash // Refined via GetFlashAppType() (NOKV)
                else -> null
            }
        } else if (vid == 0x05C6) {
            return when (pid) {
                0x9008 -> PhoneInterfaces.Qualcomm_Download
                0x9006 -> PhoneInterfaces.Lumia_BadMassStorage
                else -> null
            }
        }
        return null
    }

    /**
     * Called by `MainActivity.onNewIntent` when Android delivers `ACTION_USB_DEVICE_ATTACHED`
     * directly to the foreground `singleTop` activity.
     */
    fun onUsbDeviceAttached(device: UsbDevice?) {
        AppLogger.log(
            "Activity USB_DEVICE_ATTACHED: ${device?.deviceName} VID=0x${
                String.format("%04X", device?.vendorId ?: 0)
            } PID=0x${String.format("%04X", device?.productId ?: 0)}"
        )
        refreshDevices()
        val summary = _devices.value.find { it.deviceName == device?.deviceName }
            ?: _devices.value.firstOrNull { it.detectedPhoneInterface != null }
            ?: _devices.value.firstOrNull()
        if (summary != null) {
            pendingArrivalDeferred?.complete(summary)
            pendingArrivalDeferred = null
        }
    }

    /**
     * Reads standard read-only USB Microsoft OS 1.0 Extended Properties (`DeviceInterfaceGUID` /
     * `DeviceInterfaceGUIDs`) per interface when USB permission is granted, so Android can match
     * the exact WPinternals WinUSB interface GUIDs from `PhoneNotifierViewModel.cs` lines 63-77.
     */
    private fun queryMsOsInterfaceGuids(manager: UsbManager, dev: UsbDevice): Map<Int, String> {
        val result = mutableMapOf<Int, String>()
        val conn = try {
            manager.openDevice(dev)
        } catch (_: Exception) {
            null
        } ?: return result

        try {
            // 1. Read standard USB String Descriptor 0xEE ("MSFT100" + bMS_VendorCode)
            val osStrBuf = ByteArray(18)
            val osStrLen = conn.controlTransfer(
                0x80, // Device-to-Host | Standard | Device
                0x06, // GET_DESCRIPTOR
                0x03EE, // String descriptor index 0xEE
                0x0000,
                osStrBuf,
                osStrBuf.size,
                1000
            )
            if (osStrLen < 18 || osStrBuf[1].toInt() != 0x03) {
                return result
            }
            val signature = String(osStrBuf, 2, 14, Charsets.UTF_16LE)
            if (signature != "MSFT100") {
                return result
            }
            val vendorCode = osStrBuf[16].toInt() and 0xFF

            // 2. For each unique interface ID, read MS OS 1.0 Extended Properties (wIndex = 0x0005)
            val seenIds = mutableSetOf<Int>()
            for (i in 0 until dev.interfaceCount) {
                val ifaceId = dev.getInterface(i).id
                if (!seenIds.add(ifaceId)) continue

                val propBuf = ByteArray(1024)
                var propLen = conn.controlTransfer(
                    0xC1, // Device-to-Host | Vendor | Interface
                    vendorCode,
                    ifaceId,
                    0x0005, // Extended Properties OS Feature Descriptor
                    propBuf,
                    propBuf.size,
                    1000
                )
                if (propLen < 10) {
                    propLen = conn.controlTransfer(
                        0xC0, // Fallback: Device-to-Host | Vendor | Device
                        vendorCode,
                        ifaceId,
                        0x0005,
                        propBuf,
                        propBuf.size,
                        1000
                    )
                }
                if (propLen >= 10) {
                    val guid = parseDeviceInterfaceGuidFromMsOsExtProps(propBuf, propLen)
                    if (guid != null) {
                        result[ifaceId] = guid
                    }
                }
            }
        } catch (_: Exception) {
            // Read-only probe; ignore devices that stall or do not support MS OS descriptors
        } finally {
            try {
                conn.close()
            } catch (_: Exception) {
            }
        }
        return result
    }

    private fun parseDeviceInterfaceGuidFromMsOsExtProps(buf: ByteArray, length: Int): String? {
        if (length < 10) return null
        val wIndex = (buf[6].toInt() and 0xFF) or ((buf[7].toInt() and 0xFF) shl 8)
        if (wIndex != 0x0005) return null
        val count = (buf[8].toInt() and 0xFF) or ((buf[9].toInt() and 0xFF) shl 8)
        var offset = 10
        for (p in 0 until count) {
            if (offset + 14 > length) break
            val sectionSize = (buf[offset].toInt() and 0xFF) or
                ((buf[offset + 1].toInt() and 0xFF) shl 8) or
                ((buf[offset + 2].toInt() and 0xFF) shl 16) or
                ((buf[offset + 3].toInt() and 0xFF) shl 24)
            if (sectionSize < 14 || offset + sectionSize > length) break

            val nameLen = (buf[offset + 8].toInt() and 0xFF) or ((buf[offset + 9].toInt() and 0xFF) shl 8)
            val nameStart = offset + 10
            if (nameStart + nameLen + 4 > offset + sectionSize) break
            val propName = String(buf, nameStart, nameLen, Charsets.UTF_16LE).trimEnd('\u0000')

            val dataLenOffset = nameStart + nameLen
            val dataLen = (buf[dataLenOffset].toInt() and 0xFF) or
                ((buf[dataLenOffset + 1].toInt() and 0xFF) shl 8) or
                ((buf[dataLenOffset + 2].toInt() and 0xFF) shl 16) or
                ((buf[dataLenOffset + 3].toInt() and 0xFF) shl 24)
            val dataStart = dataLenOffset + 4
            if (dataStart + dataLen <= offset + sectionSize &&
                (propName.equals("DeviceInterfaceGUID", ignoreCase = true) ||
                    propName.equals("DeviceInterfaceGUIDs", ignoreCase = true))
            ) {
                val rawValue = String(buf, dataStart, dataLen, Charsets.UTF_16LE)
                val firstGuid = rawValue.split('\u0000').firstOrNull { it.isNotBlank() }?.trim()
                if (!firstGuid.isNullOrEmpty()) {
                    return firstGuid
                }
            }
            offset += sectionSize
        }
        return null
    }

    private fun labelForWPinternalsGuid(guid: String?): String? {
        if (guid == null) return null
        return when (guid.trim().lowercase()) {
            GUID_NEW_COMBI.lowercase() -> "NewCombiInterfaceGuid (NCSd WP8.1/W10M)"
            GUID_OLD_COMBI.lowercase() -> "OldCombiInterfaceGuid (NCSd WP8.0)"
            GUID_LUMIA_NORMAL.lowercase() -> "LumiaNormalInterfaceGuid"
            GUID_LUMIA_LABEL.lowercase() -> "LumiaLabelInterfaceGuid"
            GUID_LUMIA_FLASH.lowercase() -> "LumiaFlashInterfaceGuid (UEFI/UFP)"
            GUID_SIMPLE_IO.lowercase() -> "SimpleIOInterfaceGuid"
            GUID_LUMIA_EMERGENCY.lowercase() -> "LumiaEmergencyInterfaceGuid"
            else -> null
        }
    }

    /**
     * Enumerates connected USB devices via Android `UsbManager.getDeviceList()`.
     * Replaces `USBDevice.GetDevices(Guid)` in `WinUSBNet/USBDevice.cs`.
     */
    fun refreshDevices(): List<UsbDeviceSummary> {
        val manager = usbManager ?: return emptyList()
        val rawMap = try {
            manager.deviceList ?: emptyMap()
        } catch (e: Throwable) {
            AppLogger.logException(e, "UsbManager.getDeviceList unavailable")
            emptyMap()
        }
        val summaries = rawMap.values.map { dev ->
            val hasPerm = try {
                manager.hasPermission(dev)
            } catch (_: Exception) {
                false
            }
            val msOsGuids = if (hasPerm) queryMsOsInterfaceGuids(manager, dev) else emptyMap()

            val ifaceList = mutableListOf<UsbInterfaceSummary>()
            for (i in 0 until dev.interfaceCount) {
                val iface = dev.getInterface(i)
                val epList = mutableListOf<UsbEndpointSummary>()
                for (k in 0 until iface.endpointCount) {
                    val ep = iface.getEndpoint(k)
                    val dirStr = if (ep.direction == UsbConstants.USB_DIR_IN) "IN" else "OUT"
                    val typeStr = when (ep.type) {
                        UsbConstants.USB_ENDPOINT_XFER_BULK -> "BULK"
                        UsbConstants.USB_ENDPOINT_XFER_INT -> "INTERRUPT"
                        UsbConstants.USB_ENDPOINT_XFER_ISOC -> "ISOCHRONOUS"
                        UsbConstants.USB_ENDPOINT_XFER_CONTROL -> "CONTROL"
                        else -> "UNKNOWN"
                    }
                    epList.add(
                        UsbEndpointSummary(
                            address = ep.address,
                            direction = dirStr,
                            type = typeStr,
                            maxPacketSize = ep.maxPacketSize
                        )
                    )
                }
                val guid = msOsGuids[iface.id]
                val safeIfaceName = try {
                    iface.name
                } catch (_: Exception) {
                    null
                }
                ifaceList.add(
                    UsbInterfaceSummary(
                        id = iface.id,
                        alternateSetting = iface.alternateSetting,
                        name = safeIfaceName,
                        interfaceClass = iface.interfaceClass,
                        interfaceSubclass = iface.interfaceSubclass,
                        interfaceProtocol = iface.interfaceProtocol,
                        endpoints = epList,
                        msOsInterfaceGuid = guid,
                        matchedWPinternalsGuidLabel = labelForWPinternalsGuid(guid)
                    )
                )
            }
            val safeManufacturer = try {
                dev.manufacturerName
            } catch (_: SecurityException) {
                null
            }
            val safeProduct = try {
                dev.productName
            } catch (_: SecurityException) {
                null
            }
            val safeSerial = if (hasPerm) {
                try {
                    dev.serialNumber
                } catch (_: SecurityException) {
                    null
                }
            } else null

            UsbDeviceSummary(
                deviceName = dev.deviceName,
                vendorId = dev.vendorId,
                productId = dev.productId,
                manufacturerName = safeManufacturer,
                productName = safeProduct,
                serialNumber = safeSerial,
                hasPermission = hasPerm,
                detectedPhoneInterface = classifyPreliminaryInterface(dev.vendorId, dev.productId),
                interfaces = ifaceList
            )
        }.sortedWith(
            compareByDescending<UsbDeviceSummary> { it.detectedPhoneInterface != null }
                .thenBy { it.deviceName }
        )

        _devices.value = summaries
        val currentSel = _selectedDevice.value
        _selectedDevice.value = summaries.find { it.deviceName == currentSel?.deviceName }
            ?: summaries.firstOrNull { it.detectedPhoneInterface != null }
            ?: summaries.firstOrNull()

        return summaries
    }

    fun selectDevice(deviceName: String) {
        val match = _devices.value.find { it.deviceName == deviceName }
        if (match != null) {
            _selectedDevice.value = match
        }
    }

    /**
     * Requests Android USB Host permission for the specified device and awaits user approval.
     */
    suspend fun requestPermission(deviceName: String): Boolean {
        val manager = usbManager ?: return false
        val dev = manager.deviceList?.get(deviceName) ?: return false
        if (manager.hasPermission(dev)) {
            refreshDevices()
            return true
        }
        val deferred = CompletableDeferred<Boolean>()
        pendingPermissionDeferred = deferred

        val intent = Intent(ACTION_USB_PERMISSION).setPackage(appContext.packageName)
        val pendingIntent = try {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_ALLOW_UNSAFE_IMPLICIT_INTENT
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            PendingIntent.getBroadcast(appContext, 0, intent, flags)
        } catch (_: IllegalArgumentException) {
            PendingIntent.getBroadcast(
                appContext,
                0,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }
        AppLogger.log("Requesting USB Host permission for ${dev.deviceName} (VID=0x${String.format("%04X", dev.vendorId)} PID=0x${String.format("%04X", dev.productId)})...")
        manager.requestPermission(dev, pendingIntent)
        return deferred.await()
    }

    /**
     * Original C#: `PhoneNotifierViewModel.WaitForArrival()` in `ViewModels/PhoneNotifierViewModel.cs`
     * Waits for a Lumia device to attach after a mode switch or reboot, automatically requesting permission if needed.
     * Uses both USB attach broadcasts and a 500ms `UsbManager.deviceList` fallback poll so re-enumeration
     * is never missed if an attach broadcast races or is delivered to the Activity instead of the receiver.
     */
    suspend fun waitForArrival(
        timeoutMs: Long = 20000L,
        previousDeviceName: String? = null,
        previousProductId: Int? = null
    ): UsbDeviceSummary? {
        AppLogger.log("Waiting for phone to connect...")
        val deferred = CompletableDeferred<UsbDeviceSummary>()
        pendingArrivalDeferred = deferred
        val startTime = android.os.SystemClock.elapsedRealtime()
        var sawDetach = previousDeviceName == null

        return try {
            kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
                while (true) {
                    if (deferred.isCompleted) {
                        val arrived = deferred.await()
                        if (!arrived.hasPermission) {
                            requestPermission(arrived.deviceName)
                        }
                        return@withTimeoutOrNull refreshDevices().find { it.deviceName == arrived.deviceName } ?: arrived
                    }
                    val currentList = refreshDevices()
                    val oldStillPresent = previousDeviceName != null &&
                        currentList.any { it.deviceName == previousDeviceName && (previousProductId == null || it.productId == previousProductId) }
                    if (!oldStillPresent) {
                        sawDetach = true
                    }
                    val newLumia = currentList.firstOrNull { dev ->
                        dev.detectedPhoneInterface != null && (
                            (previousDeviceName != null && dev.deviceName != previousDeviceName) ||
                                (previousProductId != null && dev.productId != previousProductId) ||
                                (sawDetach && previousDeviceName != null)
                            )
                    }
                    if (newLumia != null) {
                        AppLogger.log("Detected reconnected Lumia via USB poll: ${newLumia.deviceName} (${newLumia.vidHex}:${newLumia.pidHex})")
                        if (!newLumia.hasPermission) {
                            requestPermission(newLumia.deviceName)
                        }
                        return@withTimeoutOrNull refreshDevices().find { it.deviceName == newLumia.deviceName } ?: newLumia
                    }
                    if (android.os.SystemClock.elapsedRealtime() - startTime >= timeoutMs) {
                        return@withTimeoutOrNull null
                    }
                    kotlinx.coroutines.delay(500L)
                }
                @Suppress("UNREACHABLE_CODE")
                null
            }
        } finally {
            pendingArrivalDeferred = null
        }
    }

    private fun extractBulkEndpoints(iface: UsbInterface, allowNonBulkFallback: Boolean): Pair<UsbEndpoint?, UsbEndpoint?> {
        var candidateIn: UsbEndpoint? = null
        var candidateOut: UsbEndpoint? = null
        for (k in 0 until iface.endpointCount) {
            val ep = iface.getEndpoint(k)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (ep.direction == UsbConstants.USB_DIR_IN && candidateIn == null) {
                    candidateIn = ep
                } else if (ep.direction == UsbConstants.USB_DIR_OUT && candidateOut == null) {
                    candidateOut = ep
                }
            }
        }
        if (allowNonBulkFallback && (candidateIn == null || candidateOut == null)) {
            for (k in 0 until iface.endpointCount) {
                val ep = iface.getEndpoint(k)
                if (ep.direction == UsbConstants.USB_DIR_IN && candidateIn == null) {
                    candidateIn = ep
                } else if (ep.direction == UsbConstants.USB_DIR_OUT && candidateOut == null) {
                    candidateOut = ep
                }
            }
        }
        return candidateIn to candidateOut
    }

    /**
     * Opens the `UsbDevice` and claims the interface containing bulk IN and bulk OUT endpoints.
     * Original C#: `USBDevice.InitializeInterfaces()` in `WinUSBNet/USBDevice.cs`:
     * Finds the first IN pipe (`pipesInfo[k].PipeId & 0x80`) and first OUT pipe (`!(pipesInfo[k].PipeId & 0x80)`).
     *
     * Note on Normal / Label mode composite USB interfaces (`PhoneNotifierViewModel.cs` lines 63-77 & 225-295):
     * - For Label mode (`PID_0660`, `PID_0713`, `PID_0A01`), `PhoneNotifierViewModel.cs` explicitly checks `&MI_04` (Interface ID 4).
     * - For Normal mode (`PID_0661`, `PID_06FC`, `PID_0A00`), Windows matches by `NewCombiInterfaceGuid`
     *   (`{7eaff726-34cc-4204-b09d-f95471b873cf}`) first, falling back to `OldCombiInterfaceGuid`
     *   (`{0FD3B15C-D457-45d8-A779-C2B2C9F9D0FD}`) on WP8.0, because WP8.1/W10M phones have an unresponsive
     *   old combi-interface alongside MTP (Class 0x06) and the responsive new combi-interface.
     * - In Auto mode on Android, we first query standard read-only MS OS 1.0 Extended Properties (`DeviceInterfaceGUIDs`)
     *   to match `NewCombiInterfaceGuid` / `LumiaNormalInterfaceGuid` / `OldCombiInterfaceGuid` directly.
     * - TODO(UNVERIFIED): If the device does not expose MS OS Extended Properties GUIDs over USB, Auto mode
     *   skips non-vendor classes (such as MTP Class 0x06) and prefers Vendor-Specific (Class 0xFF) Bulk IN+OUT
     *   interfaces (favoring the highest-ID 2-endpoint 0xFF interface when multiple exist), and [interfaceId]
     *   allows the user to explicitly pick any interface from the PROBE screen interface chooser.
     */
    fun openConnection(deviceName: String, interfaceId: Int? = null): AndroidUsbConnection {
        val manager = usbManager
            ?: throw WPinternalsException("USB Host unavailable", "UsbManager system service is not available on this device.")
        val dev = manager.deviceList?.get(deviceName)
            ?: throw WPinternalsException("USB Device not found", "Device $deviceName is no longer connected.")
        if (!manager.hasPermission(dev)) {
            throw WPinternalsException("USB Permission denied", "Grant USB permission for $deviceName first.")
        }

        val msOsGuids = queryMsOsInterfaceGuids(manager, dev)
        val isNormalModePid = (dev.vendorId == 0x0421 || dev.vendorId == 0x045E) &&
            (dev.productId == 0x0661 || dev.productId == 0x06FC || dev.productId == 0x0A00)

        var targetInterface: UsbInterface? = null
        var inEp: UsbEndpoint? = null
        var outEp: UsbEndpoint? = null

        // 1. Determine preferred interface ID: explicit user choice, Label MI_04, or MS OS GUID match
        val preferredInterfaceId: Int? = interfaceId ?: when {
            dev.productId == 0x0660 || dev.productId == 0x0713 || dev.productId == 0x0A01 -> {
                // Verified in PhoneNotifierViewModel.cs: "&PID_0660&MI_04", "&PID_0713&MI_04", "&PID_0A01&MI_04"
                msOsGuids.entries.firstOrNull { it.value.equals(GUID_LUMIA_LABEL, ignoreCase = true) }?.key ?: 4
            }
            isNormalModePid -> {
                // Match WPinternals PhoneNotifierViewModel.cs priority: NewCombi > LumiaNormal > OldCombi
                msOsGuids.entries.firstOrNull { it.value.equals(GUID_NEW_COMBI, ignoreCase = true) }?.key
                    ?: msOsGuids.entries.firstOrNull { it.value.equals(GUID_LUMIA_NORMAL, ignoreCase = true) }?.key
                    ?: msOsGuids.entries.firstOrNull { it.value.equals(GUID_OLD_COMBI, ignoreCase = true) }?.key
            }
            else -> {
                msOsGuids.entries.firstOrNull { it.value.equals(GUID_LUMIA_FLASH, ignoreCase = true) }?.key
                    ?: msOsGuids.entries.firstOrNull { it.value.equals(GUID_SIMPLE_IO, ignoreCase = true) }?.key
            }
        }

        if (preferredInterfaceId != null) {
            // Check ALL alternate settings for preferredInterfaceId (do not stop at alt=0 if alt=0 has 0 endpoints)
            for (i in 0 until dev.interfaceCount) {
                val iface = dev.getInterface(i)
                if (iface.id == preferredInterfaceId) {
                    val (candidateIn, candidateOut) = extractBulkEndpoints(iface, allowNonBulkFallback = false)
                    if (candidateOut != null) {
                        targetInterface = iface
                        inEp = candidateIn ?: iface.getEndpoint(0)
                        outEp = candidateOut
                        break
                    }
                }
            }
            if (targetInterface == null) {
                for (i in 0 until dev.interfaceCount) {
                    val iface = dev.getInterface(i)
                    if (iface.id == preferredInterfaceId) {
                        val (candidateIn, candidateOut) = extractBulkEndpoints(iface, allowNonBulkFallback = true)
                        if (candidateOut != null) {
                            targetInterface = iface
                            inEp = candidateIn ?: iface.getEndpoint(0)
                            outEp = candidateOut
                            break
                        }
                    }
                }
            }
            if (interfaceId != null && (targetInterface == null || outEp == null)) {
                throw WPinternalsException(
                    "Invalid USB interface!",
                    "Selected USB interface #$interfaceId on ${dev.deviceName} does not have an OUT endpoint."
                )
            }
        }

        // 2. For Normal mode (composite USB device with MTP on interface 0 + vendor interfaces),
        // skip MTP (Class 0x06) and other non-vendor interfaces; prefer Vendor-Specific (Class 0xFF) Bulk IN+OUT.
        // TODO(UNVERIFIED): When MS OS Extended Properties GUIDs are absent, prefer the highest-ID 2-endpoint
        // Vendor-Specific (0xFF) Bulk IN+OUT interface because WP8.1/W10M phones expose an unresponsive OldCombi
        // interface before the responsive NewCombi interface (see PhoneNotifierViewModel.cs lines 505-510).
        if (targetInterface == null && isNormalModePid) {
            val vendorCandidates = mutableListOf<Triple<UsbInterface, UsbEndpoint, UsbEndpoint>>()
            for (i in 0 until dev.interfaceCount) {
                val iface = dev.getInterface(i)
                if (iface.interfaceClass == UsbConstants.USB_CLASS_VENDOR_SPEC) {
                    val (candidateIn, candidateOut) = extractBulkEndpoints(iface, allowNonBulkFallback = false)
                    if (candidateIn != null && candidateOut != null) {
                        vendorCandidates.add(Triple(iface, candidateIn, candidateOut))
                    }
                }
            }
            val chosen = vendorCandidates
                .sortedWith(
                    compareByDescending<Triple<UsbInterface, UsbEndpoint, UsbEndpoint>> { it.first.endpointCount == 2 }
                        .thenByDescending { it.first.id }
                )
                .firstOrNull()
            if (chosen != null) {
                targetInterface = chosen.first
                inEp = chosen.second
                outEp = chosen.third
            }
        }

        // 3. Otherwise iterate interfaces in order and pick first bulk IN and first bulk OUT (USBDevice.InitializeInterfaces)
        if (targetInterface == null) {
            for (i in 0 until dev.interfaceCount) {
                val iface = dev.getInterface(i)
                val (candidateIn, candidateOut) = extractBulkEndpoints(iface, allowNonBulkFallback = false)
                if (candidateIn != null && candidateOut != null) {
                    targetInterface = iface
                    inEp = candidateIn
                    outEp = candidateOut
                    break
                }
            }
        }

        // 4. Fallback: any IN and OUT endpoint on the same interface if bulk wasn't matched
        if (targetInterface == null) {
            for (i in 0 until dev.interfaceCount) {
                val iface = dev.getInterface(i)
                val (candidateIn, candidateOut) = extractBulkEndpoints(iface, allowNonBulkFallback = true)
                if (candidateIn != null && candidateOut != null) {
                    targetInterface = iface
                    inEp = candidateIn
                    outEp = candidateOut
                    break
                }
            }
        }

        if (targetInterface == null || inEp == null || outEp == null) {
            throw WPinternalsException(
                "Invalid USB device!",
                "No USB interface with both IN and OUT endpoints found on ${dev.deviceName}."
            )
        }

        // Always open a fresh UsbDeviceConnection for the current UsbDevice (never reuse a stale handle)
        val conn = manager.openDevice(dev)
            ?: throw WPinternalsException("Failed to open device.", "UsbManager.openDevice returned null for ${dev.deviceName}.")

        if (!conn.claimInterface(targetInterface, true)) {
            conn.close()
            throw WPinternalsException(
                "Failed to claim interface.",
                "Could not claim interface #${targetInterface.id} (alt=${targetInterface.alternateSetting}) on ${dev.deviceName}."
            )
        }

        val isSimpleIo062A = dev.vendorId == 0x045E && dev.productId == 0x062A
        var setIfOk = false
        var simpleIoDtrRes: Int? = null

        if (isSimpleIo062A) {
            // REQUIRED SIMPLEIO WAKE-UP CONTROL TRANSFER (fixes bulkTransfer -1 on 0x045E:0x062A):
            // Immediately after claimInterface(usbInterface, true), send CDC SET_CONTROL_LINE_STATE (value=1).
            simpleIoDtrRes = try {
                conn.controlTransfer(0x21, 0x22, 1, 0, null, 0, 2000)
            } catch (e: Exception) {
                AppLogger.log("SimpleIO (0x045E:0x062A) CDC SET_CONTROL_LINE_STATE exception: ${e.message}")
                -1
            }
            AppLogger.log(
                "SimpleIO (0x045E:0x062A) CDC SET_CONTROL_LINE_STATE (0x21, 0x22, val=1, idx=0, 2000ms) -> $simpleIoDtrRes"
            )
            // Only invoke SET_INTERFACE on non-zero alternate settings, and re-assert DTR=1 if changed
            if (targetInterface.alternateSetting != 0) {
                setIfOk = try {
                    conn.setInterface(targetInterface)
                } catch (e: Exception) {
                    AppLogger.log("Warning: setInterface(#${targetInterface.id} alt=${targetInterface.alternateSetting}) failed: ${e.message}")
                    false
                }
                val dtrReassert = try {
                    conn.controlTransfer(0x21, 0x22, 1, 0, null, 0, 2000)
                } catch (_: Exception) {
                    -1
                }
                AppLogger.log("SimpleIO (0x045E:0x062A) re-asserted CDC SET_CONTROL_LINE_STATE -> $dtrReassert")
            }
        } else {
            // Unconditionally send USB SET_INTERFACE (even when alt=0) to reset data toggles and wake
            // Qualcomm/Lumia UEFI endpoints (critical for 0x0421:0x066E / 0x045E:0x0A00).
            setIfOk = try {
                conn.setInterface(targetInterface)
            } catch (e: Exception) {
                AppLogger.log("Warning: setInterface(#${targetInterface.id} alt=${targetInterface.alternateSetting}) failed: ${e.message}")
                false
            }
        }

        // Send USB CLEAR_FEATURE(ENDPOINT_HALT) on BOTH OUT and IN endpoints
        val clearOutRes = try {
            conn.controlTransfer(0x02, 0x01, 0, outEp.address, null, 0, 1000)
        } catch (_: Exception) {
            -1
        }
        val clearInRes = try {
            conn.controlTransfer(0x02, 0x01, 0, inEp.address, null, 0, 1000)
        } catch (_: Exception) {
            -1
        }

        // Drain any stale IN bytes with a short 100 ms read before starting protocol handshake
        var drainedBytes = 0
        try {
            val drainBuf = ByteArray(inEp.maxPacketSize.coerceAtLeast(512).coerceAtMost(4096))
            for (attempt in 0 until 4) {
                val n = conn.bulkTransfer(inEp, drainBuf, drainBuf.size, 100)
                if (n <= 0) break
                drainedBytes += n
            }
        } catch (_: Exception) {
        }

        // Allow Qualcomm/Lumia UEFI endpoints to settle after control transfers / CLEAR_HALT
        try {
            Thread.sleep(if (isSimpleIo062A) 100L else 250L)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }

        val matchedGuid = msOsGuids[targetInterface.id]
        val matchedLabel = labelForWPinternalsGuid(matchedGuid) ?: matchedGuid
        val dtrSuffix = simpleIoDtrRes?.let { ", CDC_DTR=$it" } ?: ""
        AppLogger.log(
            "Opened fresh USB Interface #${targetInterface.id} (VID=0x${"%04X".format(dev.vendorId)} PID=0x${"%04X".format(dev.productId)}, " +
                "alt=${targetInterface.alternateSetting}, setInterface=$setIfOk$dtrSuffix, " +
                "CLEAR_HALT[OUT=$clearOutRes, IN=$clearInRes], drained=${drainedBytes}B, " +
                "Class=0x${"%02X".format(targetInterface.interfaceClass)}, Sub=0x${"%02X".format(targetInterface.interfaceSubclass)}, " +
                "Proto=0x${"%02X".format(targetInterface.interfaceProtocol)}, Name=${targetInterface.name ?: "n/a"}, " +
                "GUID=${matchedLabel ?: "none"}, OUT=0x${"%02X".format(outEp.address)}, IN=0x${"%02X".format(inEp.address)})"
        )

        return AndroidUsbConnection(
            usbDevice = dev,
            connection = conn,
            claimedInterface = targetInterface,
            inputEndpoint = inEp,
            outputEndpoint = outEp,
            matchedGuidLabel = matchedLabel
        )
    }

    companion object {
        const val ACTION_USB_PERMISSION = "com.example.lumiaffuflasher.USB_PERMISSION"

        // Exact WinUSB interface GUIDs from WPinternals ViewModels/PhoneNotifierViewModel.cs lines 63-77
        const val GUID_OLD_COMBI = "{0FD3B15C-D457-45d8-A779-C2B2C9F9D0FD}"
        const val GUID_NEW_COMBI = "{7eaff726-34cc-4204-b09d-f95471b873cf}"
        const val GUID_LUMIA_NORMAL = "{08324F9C-B621-435C-859B-AE4652481B7C}"
        const val GUID_LUMIA_LABEL = "{F4FE0C27-7304-4ED7-AAB5-130893B84B6F}"
        const val GUID_LUMIA_FLASH = "{9e3bd5f7-9690-4fcc-8810-3e2650cd6ecc}"
        const val GUID_LUMIA_EMERGENCY = "{71DE994D-8B7C-43DB-A27E-2AE7CD579A0C}"
        const val GUID_SIMPLE_IO = "{82809dd0-51f5-11e1-b86c-0800200c9a66}"
    }
}
