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

import com.example.usb.AndroidUsbConnection
import com.example.util.AppLogger
import java.nio.charset.StandardCharsets

/**
 * Ported from:
 * - `Models/Lumia/NokiaPhoneModel.cs` (`WPinternals.Models.Lumia.NokiaPhoneModel`)
 * - `Models/Lumia/UEFI/NokiaUEFIModel.cs` (`WPinternals.Models.Lumia.UEFI.NokiaUEFIModel`)
 * - `Models/Lumia/UEFI/NokiaUEFIModel.CommonExtendedSwitch.cs` (`WPinternals.Models.Lumia.UEFI.NokiaUEFIModel`)
 */
open class NokiaUefiModel(
    val usbConnection: AndroidUsbConnection
) : AutoCloseable {

    val commonInfo = CommonPhoneInfo()

    var lastCommandBytes: ByteArray? = null
        protected set
    var lastResponseBytes: ByteArray? = null
        protected set

    companion object {
        const val Signature = "NOK"
        const val ExtendedMessageSignature = "${Signature}X"
        const val CommonExtendedMessageSignature = "${ExtendedMessageSignature}C"
        const val SwitchModeSignature = "${CommonExtendedMessageSignature}B" // NOKXCB
        const val EchoSignature = "${CommonExtendedMessageSignature}E"       // NOKXCE

        const val DisableTimeoutsSignature = "${Signature}D"                // NOKD
        const val HelloSignature = "${Signature}I"                          // NOKI
        const val InfoQuerySignature = "${Signature}V"                      // NOKV
    }

    /**
     * Original C#: `NokiaUEFIModel.ExecuteRawMethod(byte[] RawMethod, int Length)` in `Models/Lumia/UEFI/NokiaUEFIModel.cs`
     */
    open fun executeRawMethod(
        rawMethod: ByteArray,
        length: Int = rawMethod.size,
        label: String = "RAW",
        timeoutMs: Int = 15000
    ): ByteArray? {
        val buffer = ByteArray(0x8000) // At least 0x4408 for receiving GPT packet (per C# comment)
        var result: ByteArray? = null
        val txPreview = HexConverter.convertHexToString(rawMethod, " ", maxBytes = 32)
        lastCommandBytes = rawMethod.copyOf(length.coerceAtMost(64))

        synchronized(usbConnection.usbLock) {
            usbConnection.writePipe(rawMethod, 0, length, timeoutMs = timeoutMs)
            try {
                val outputLength = usbConnection.readPipe(buffer, 0, buffer.size, timeoutMs = timeoutMs)
                if (outputLength > 0) {
                    result = ByteArray(outputLength)
                    System.arraycopy(buffer, 0, result!!, 0, outputLength)
                }
                lastResponseBytes = result
                val rxPreview = result?.let { HexConverter.convertHexToString(it, " ", maxBytes = 48) } ?: "<empty>"
                AppLogger.logHexExchange(label, txPreview, rxPreview, "OK (${outputLength}B)")
            } catch (ex: Exception) {
                // Per C# comment: "Reboot command looses connection"
                AppLogger.logHexExchange(label, txPreview, "<no response: ${ex.message}>", "ERR/DISCONNECT")
                AppLogger.logException(ex)
            }
        }
        return result
    }

    /**
     * Original C#: `NokiaUEFIModel.ExecuteRawVoidMethod(byte[] RawMethod, int Length)` in `Models/Lumia/UEFI/NokiaUEFIModel.cs`
     */
    open fun executeRawVoidMethod(
        rawMethod: ByteArray,
        length: Int = rawMethod.size,
        label: String = "VOID",
        timeoutMs: Int = 15000
    ) {
        val txPreview = HexConverter.convertHexToString(rawMethod, " ", maxBytes = 32)
        lastCommandBytes = rawMethod.copyOf(length.coerceAtMost(64))
        synchronized(usbConnection.usbLock) {
            usbConnection.writePipe(rawMethod, 0, length, timeoutMs = timeoutMs)
            AppLogger.logHexExchange(label, txPreview, "<void command>", "SENT")
        }
    }

    /**
     * Original C#: `NokiaUEFIModel.Hello()` in `Models/Lumia/UEFI/NokiaUEFIModel.cs`
     */
    fun hello(timeoutMs: Int = 3000): Boolean {
        val request = ByteArray(4)
        ByteOperations.writeAsciiString(request, 0, HelloSignature)
        val response = executeRawMethod(request, label = "NOKI (Hello)", timeoutMs = timeoutMs)
            ?: throw WPinternalsException("Bad connection", "No response from phone to Hello (NOKI) command.")
        if (ByteOperations.readAsciiString(response, 0, 4) != HelloSignature) {
            throw WPinternalsException(
                "Bad response from phone!",
                "The phone did not answer properly to the Hello message sent."
            )
        }
        return true
    }

    /**
     * Original C#: `NokiaUEFIModel.GetFlashAppType()` in `Models/Lumia/UEFI/NokiaUEFIModel.cs`
     */
    fun getFlashAppType(timeoutMs: Int = 3000): FlashAppType {
        val request = ByteArray(4)
        ByteOperations.writeAsciiString(request, 0, InfoQuerySignature)
        val response = executeRawMethod(request, label = "NOKV (GetFlashAppType)", timeoutMs = timeoutMs)
        if (response == null || response.size < 6 || ByteOperations.readAsciiString(response, 0, 4) == "NOKU") {
            throw UnsupportedOperationException("GetFlashAppType: NOKU or empty response")
        }
        return FlashAppType.fromByte(response[5])
    }

    /**
     * Original C#: `NokiaUEFIModel.ReadPhoneInfoCommon()` in `Models/Lumia/UEFI/NokiaUEFIModel.cs`
     */
    fun readPhoneInfoCommon(): CommonPhoneInfo {
        if (commonInfo.state == PhoneInfoState.Empty) {
            val request = ByteArray(4)
            ByteOperations.writeAsciiString(request, 0, InfoQuerySignature)
            val response = executeRawMethod(request, label = "NOKV (ReadPhoneInfoCommon)")
            if (response != null && response.size >= 10 && ByteOperations.readAsciiString(response, 0, 4) != "NOKU") {
                commonInfo.app = FlashAppType.fromByte(response[5])
                commonInfo.protocolVersionMajor = response[6].toInt() and 0xFF
                commonInfo.protocolVersionMinor = response[7].toInt() and 0xFF
                commonInfo.versionMajor = response[8].toInt() and 0xFF
                commonInfo.versionMinor = response[9].toInt() and 0xFF
            }
            commonInfo.state = PhoneInfoState.Basic
        }
        return commonInfo
    }

    /**
     * Original C#: `NokiaUEFIModel.DisableRebootTimeOut()` in `Models/Lumia/UEFI/NokiaUEFIModel.cs`
     */
    fun disableRebootTimeOut() {
        val request = ByteArray(4)
        val headerBytes = DisableTimeoutsSignature.toByteArray(StandardCharsets.US_ASCII)
        System.arraycopy(headerBytes, 0, request, 0, headerBytes.size)
        executeRawMethod(request, label = "NOKD (DisableRebootTimeOut)")
    }

    /**
     * Original C#: `NokiaUEFIModel.SendCommonExtendedSwitchToCommand(char Mode)` in `Models/Lumia/UEFI/NokiaUEFIModel.CommonExtendedSwitch.cs`
     */
    fun sendCommonExtendedSwitchToCommand(mode: Char) {
        val request = ByteArray(7)
        ByteOperations.writeAsciiString(request, 0, "$SwitchModeSignature$mode")
        val response = executeRawMethod(request, label = "NOKXCB$mode (SwitchContext)")
            ?: return
        if (response.size >= 4 && ByteOperations.readAsciiString(response, 0, 4) == "NOKU") {
            throw UnsupportedOperationException("SendCommonExtendedSwitchToCommand: NOKU")
        }
        if (response.size >= 8) {
            val error = ((response[6].toInt() and 0xFF) shl 8) + (response[7].toInt() and 0xFF)
            if (error > 0) {
                throw UnsupportedOperationException("SendCommonExtendedSwitchToCommand: Error 0x${String.format("%04X", error)}")
            }
        }
    }

    /**
     * Original C#: `NokiaUEFIModel.SwitchToFlashAppContext()` in `Models/Lumia/UEFI/NokiaUEFIModel.CommonExtendedSwitch.cs`
     */
    fun switchToFlashAppContext() {
        val info = readPhoneInfoCommon()
        val modernFlashApp = info.versionMajor >= 2
        sendCommonExtendedSwitchToCommand('F')
        if (modernFlashApp) {
            disableRebootTimeOut()
        }
    }

    /**
     * Original C#: `NokiaUEFIModel.SwitchToPhoneInfoAppContext()` in `Models/Lumia/UEFI/NokiaUEFIModel.CommonExtendedSwitch.cs`
     */
    fun switchToPhoneInfoAppContext() {
        val info = readPhoneInfoCommon()
        val modernFlashApp = info.versionMajor >= 2
        sendCommonExtendedSwitchToCommand('P')
        if (modernFlashApp) {
            disableRebootTimeOut()
            commonInfo.app = FlashAppType.PhoneInfoApp
        }
    }

    /**
     * Original C#: `NokiaUEFIModel.SwitchToBootManagerContext(bool DisableTimeOut)` in `Models/Lumia/UEFI/NokiaUEFIModel.CommonExtendedSwitch.cs`
     */
    fun switchToBootManagerContext() {
        val info = readPhoneInfoCommon()
        val modernFlashApp = info.versionMajor >= 2
        sendCommonExtendedSwitchToCommand('B')
        if (modernFlashApp) {
            disableRebootTimeOut()
        }
    }

    /**
     * Original C#: `NokiaUEFIModel.SwitchToMmosContext()` in `Models/Lumia/UEFI/NokiaUEFIModel.CommonExtendedSwitch.cs`
     */
    fun switchToMmosContext() {
        sendCommonExtendedSwitchToCommand('A')
    }

    /**
     * Original C#: `NokiaUEFIModel.SwitchToNormalModeContext()` in `Models/Lumia/UEFI/NokiaUEFIModel.CommonExtendedSwitch.cs`
     */
    fun switchToNormalModeContext() {
        sendCommonExtendedSwitchToCommand('W')
    }

    /**
     * Original C#: `NokiaUEFIModel.SwitchToMassStorageModeContext()` in `Models/Lumia/UEFI/NokiaUEFIModel.CommonExtendedSwitch.cs`
     */
    fun switchToMassStorageModeContext() {
        sendCommonExtendedSwitchToCommand('M')
    }

    /**
     * Original C#: `NokiaUEFIModel.SwitchToResetContext()` in `Models/Lumia/UEFI/NokiaUEFIModel.CommonExtendedSwitch.cs`
     */
    fun switchToResetContext() {
        sendCommonExtendedSwitchToCommand('R')
    }

    /**
     * Original C#: `NokiaUEFIModel.SwitchToEmergencyMode()` in `Models/Lumia/UEFI/NokiaUEFIModel.CommonExtendedSwitch.cs`
     */
    fun switchToEmergencyMode() {
        sendCommonExtendedSwitchToCommand('E')
    }

    /**
     * Original C#: `NokiaPhoneModel.Dispose()` in `Models/Lumia/NokiaPhoneModel.cs`
     */
    override fun close() {
        usbConnection.close()
    }
}
