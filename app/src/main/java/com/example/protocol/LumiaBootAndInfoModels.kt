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
 * Ported from `Models/Lumia/UEFI/BootMgr/LumiaBootManagerAppModel.cs` (`WPinternals.Models.UEFIApps.BootMgr.LumiaBootManagerAppModel`)
 */
class LumiaBootManagerAppModel(
    usbConnection: AndroidUsbConnection
) : NokiaUefiModel(usbConnection) {

    val bootManagerInfo = LumiaBootManagerPhoneInfo()

    companion object {
        const val ContinueBootSignature = "${Signature}A"            // NOKA
        const val RebootToMassStorageSignature = "${Signature}M"     // NOKM
        const val RebootToPhoneInfoAppSignature = "${Signature}P"    // NOKP
        const val RebootSignature = "${Signature}R"                  // NOKR
        const val RebootToFlashAppSignature = "${Signature}S"        // NOKS
        const val GetGPTSignature = "${Signature}T"                  // NOKT
        const val ShutdownSignature = "${Signature}Z"                // NOKZ
    }

    /**
     * Original C#: `LumiaBootManagerAppModel.ReadPhoneInfo(bool ExtendedInfo)` in `Models/Lumia/UEFI/BootMgr/LumiaBootManagerAppModel.cs`
     */
    fun readPhoneInfo(): LumiaBootManagerPhoneInfo {
        val alreadyLogged = bootManagerInfo.state != PhoneInfoState.Empty
        readPhoneInfoBootManager()
        if (!alreadyLogged) {
            AppLogger.log("Bootmanager: ${bootManagerInfo.bootManagerVersionMajor}.${bootManagerInfo.bootManagerVersionMinor}")
            AppLogger.log("Bootmanager protocol: ${bootManagerInfo.bootManagerProtocolVersionMajor}.${bootManagerInfo.bootManagerProtocolVersionMinor}")
            AppLogger.log("Flash app: ${bootManagerInfo.flashAppVersionMajor}.${bootManagerInfo.flashAppVersionMinor}")
            AppLogger.log("Flash protocol: ${bootManagerInfo.flashAppProtocolVersionMajor}.${bootManagerInfo.flashAppProtocolVersionMinor}")
        }
        return bootManagerInfo
    }

    /**
     * Original C#: `LumiaBootManagerAppModel.ReadPhoneInfoBootManager()` in `Models/Lumia/UEFI/BootMgr/LumiaBootManagerAppModel.cs`
     */
    fun readPhoneInfoBootManager(): LumiaBootManagerPhoneInfo {
        val result = bootManagerInfo
        if (result.state == PhoneInfoState.Empty) {
            val request = ByteArray(4)
            ByteOperations.writeAsciiString(request, 0, InfoQuerySignature)
            val response = executeRawMethod(request, label = "NOKV (BootMgr InfoQuery)")
            if (response != null && response.size >= 11 && ByteOperations.readAsciiString(response, 0, 4) != "NOKU") {
                result.app = FlashAppType.fromByte(response[5])
                if (result.app == FlashAppType.BootManager) {
                    result.bootManagerProtocolVersionMajor = response[6].toInt() and 0xFF
                    result.bootManagerProtocolVersionMinor = response[7].toInt() and 0xFF
                    result.bootManagerVersionMajor = response[8].toInt() and 0xFF
                    result.bootManagerVersionMinor = response[9].toInt() and 0xFF
                }
                val subblockCount = response[10].toInt() and 0xFF
                var subblockOffset = 11
                for (i in 0 until subblockCount) {
                    if (subblockOffset + 3 > response.size) break
                    val subblockId = response[subblockOffset].toInt() and 0xFF
                    val subblockLength = BigEndian.toUInt16(response, subblockOffset + 1).toInt()
                    val payloadOffset = subblockOffset + 3
                    if (payloadOffset + subblockLength > response.size) break

                    when (subblockId) {
                        0x01 -> if (subblockLength >= 4) {
                            result.transferSize = BigEndian.toUInt32(response, payloadOffset)
                        }
                        0x04 -> if (subblockLength >= 4) {
                            result.flashAppProtocolVersionMajor = response[payloadOffset].toInt() and 0xFF
                            result.flashAppProtocolVersionMinor = response[payloadOffset + 1].toInt() and 0xFF
                            result.flashAppVersionMajor = response[payloadOffset + 2].toInt() and 0xFF
                            result.flashAppVersionMinor = response[payloadOffset + 3].toInt() and 0xFF
                        }
                        0x1F -> if (subblockLength >= 1) {
                            result.mmosOverUsbSupported = response[payloadOffset].toInt() == 1
                        }
                    }
                    subblockOffset += subblockLength + 3
                }
            }
            result.state = PhoneInfoState.Basic
        }
        return result
    }

    /**
     * Original C#: `LumiaBootManagerAppModel.ReadGPT()` in `Models/Lumia/UEFI/BootMgr/LumiaBootManagerAppModel.cs`
     */
    fun readGpt(): GptTable {
        val request = ByteArray(4)
        val headerBytes = GetGPTSignature.toByteArray(StandardCharsets.US_ASCII)
        System.arraycopy(headerBytes, 0, request, 0, headerBytes.size)

        val buffer = executeRawMethod(request, label = "NOKT (ReadGPT)")
        if (buffer == null || buffer.size < 0x4408) {
            throw IllegalStateException("Unable to read GPT!")
        }
        val error = ((buffer[6].toInt() and 0xFF) shl 8) + (buffer[7].toInt() and 0xFF)
        if (error > 0) {
            throw UnsupportedOperationException("ReadGPT: Error 0x${String.format("%04X", error)}")
        }
        val gptBuffer = ByteArray(0x4200)
        System.arraycopy(buffer, 0x208, gptBuffer, 0, 0x4200)
        return GptTable(gptBuffer)
    }

    /**
     * Original C#: `LumiaBootManagerAppModel.ResetPhoneToFlashMode()` in `Models/Lumia/UEFI/BootMgr/LumiaBootManagerAppModel.cs`
     */
    fun resetPhoneToFlashMode() {
        val info = readPhoneInfoBootManager()
        val modernFlashApp = info.bootManagerVersionMajor >= 2
        AppLogger.log("Rebooting phone to Flash mode (NOKS)...")
        val request = ByteArray(4)
        ByteOperations.writeAsciiString(request, 0, RebootToFlashAppSignature)
        executeRawVoidMethod(request, label = "NOKS (ResetPhoneToFlashMode)")
        if (modernFlashApp) {
            info.app = FlashAppType.FlashApp
        }
    }

    /**
     * Original C#: `LumiaBootManagerAppModel.ContinueBoot()` in `Models/Lumia/UEFI/BootMgr/LumiaBootManagerAppModel.cs`
     */
    fun continueBoot() {
        AppLogger.log("Continue boot (NOKA)...")
        val request = ByteArray(4)
        ByteOperations.writeAsciiString(request, 0, ContinueBootSignature)
        executeRawVoidMethod(request, label = "NOKA (ContinueBoot)")
    }

    /**
     * Original C#: `LumiaBootManagerAppModel.ResetPhone()` in `Models/Lumia/UEFI/BootMgr/LumiaBootManagerAppModel.cs`
     */
    fun resetPhone() {
        AppLogger.log("Rebooting phone (NOKR)...")
        try {
            val request = ByteArray(4)
            ByteOperations.writeAsciiString(request, 0, RebootSignature)
            executeRawVoidMethod(request, label = "NOKR (ResetPhone)")
        } catch (ex: Exception) {
            AppLogger.log("Sending reset-request failed; assuming automatic reset already in progress")
        }
    }

    /**
     * Original C#: `LumiaBootManagerAppModel.Shutdown()` in `Models/Lumia/UEFI/BootMgr/LumiaBootManagerAppModel.cs`
     */
    fun shutdown() {
        val request = ByteArray(4)
        ByteOperations.writeAsciiString(request, 0, ShutdownSignature)
        executeRawMethod(request, label = "NOKZ (Shutdown)")
    }
}

/**
 * Ported from `Models/Lumia/UEFI/PhoneInfo/LumiaPhoneInfoAppModel.cs` (`WPinternals.Models.UEFIApps.PhoneInfo.LumiaPhoneInfoAppModel`)
 */
class LumiaPhoneInfoAppModel(
    usbConnection: AndroidUsbConnection
) : NokiaUefiModel(usbConnection) {

    val phoneInfoAppInfo = LumiaPhoneInfoAppPhoneInfo()

    companion object {
        const val ContinueBootSignature = "${Signature}A"                       // NOKA
        const val GetPhoneInfoSignature = "${Signature}H"                       // NOKH
        const val PhoneInfoAppExtendedMessageSignature = "${ExtendedMessageSignature}P" // NOKXP
        const val GetVariableSignature = "${PhoneInfoAppExtendedMessageSignature}H"     // NOKXPH
    }

    /**
     * Original C#: `LumiaPhoneInfoAppModel.ContinueBoot()` in `Models/Lumia/UEFI/PhoneInfo/LumiaPhoneInfoAppModel.cs`
     */
    fun continueBoot() {
        AppLogger.log("Continue boot (NOKA)...")
        val request = ByteArray(4)
        ByteOperations.writeAsciiString(request, 0, ContinueBootSignature)
        executeRawVoidMethod(request, label = "NOKA (ContinueBoot)")
    }

    /**
     * Original C#: `LumiaPhoneInfoAppModel.GetPhoneInfo()` in `Models/Lumia/UEFI/PhoneInfo/LumiaPhoneInfoAppModel.cs`
     */
    fun getPhoneInfo(): String? {
        if (phoneInfoAppInfo.phoneInfoAppVersionMajor >= 2) {
            return null
        }
        val request = ByteArray(4)
        ByteOperations.writeAsciiString(request, 0, GetPhoneInfoSignature)
        val response = executeRawMethod(request, label = "NOKH (GetPhoneInfo)")
        if (response == null || response.size < 8 || ByteOperations.readAsciiString(response, 0, 4) == "NOKU") {
            throw UnsupportedOperationException("NOKH not supported")
        }
        val length = BigEndian.toUInt16(response, 0x04).toInt()
        return ByteOperations.readAsciiString(response, 0x08, length)
    }

    /**
     * Original C#: `LumiaPhoneInfoAppModel.ReadPhoneInfoVariable(string VariableName)` in `Models/Lumia/UEFI/PhoneInfo/LumiaPhoneInfoAppModel.cs`
     */
    fun readPhoneInfoVariable(variableName: String): String {
        val request = ByteArray(16)
        ByteOperations.writeAsciiString(request, 0, "$GetVariableSignature$variableName\u0000")
        val response = executeRawMethod(request, label = "NOKXPH ($variableName)")
            ?: return ""
        if (response.size < 8) return ""
        val length = BigEndian.toUInt16(response, 6).toInt()
        return ByteOperations.readAsciiString(response, 8, length).trim(' ', '\u0000')
    }

    /**
     * Original C#: `LumiaPhoneInfoAppModel.ReadPhoneInfoPhoneInfoApp()` in `Models/Lumia/UEFI/PhoneInfo/LumiaPhoneInfoAppModel.cs`
     */
    fun readPhoneInfoPhoneInfoApp(): LumiaPhoneInfoAppPhoneInfo {
        val result = phoneInfoAppInfo
        if (result.state == PhoneInfoState.Empty) {
            val request = ByteArray(4)
            ByteOperations.writeAsciiString(request, 0, InfoQuerySignature)
            val response = executeRawMethod(request, label = "NOKV (PhoneInfoApp InfoQuery)")
            if (response != null && response.size >= 10 && ByteOperations.readAsciiString(response, 0, 4) != "NOKU") {
                result.app = FlashAppType.fromByte(response[5])
                if (result.app == FlashAppType.PhoneInfoApp) {
                    result.phoneInfoAppProtocolVersionMajor = response[6].toInt() and 0xFF
                    result.phoneInfoAppProtocolVersionMinor = response[7].toInt() and 0xFF
                    result.phoneInfoAppVersionMajor = response[8].toInt() and 0xFF
                    result.phoneInfoAppVersionMinor = response[9].toInt() and 0xFF
                }
            }
            result.state = PhoneInfoState.Basic
        }
        return result
    }

    /**
     * Original C#: `LumiaPhoneInfoAppModel.ReadPhoneInfo(bool ExtendedInfo)` in `Models/Lumia/UEFI/PhoneInfo/LumiaPhoneInfoAppModel.cs`
     */
    fun readPhoneInfo(extendedInfo: Boolean = true): LumiaPhoneInfoAppPhoneInfo {
        readPhoneInfoPhoneInfoApp()
        val result = phoneInfoAppInfo
        if (extendedInfo && result.state == PhoneInfoState.Basic) {
            try {
                if (result.phoneInfoAppProtocolVersionMajor >= 2) {
                    result.type = readPhoneInfoVariable("TYPE")
                    result.productCode = readPhoneInfoVariable("CTR")
                    result.imei = readPhoneInfoVariable("IMEI")
                } else {
                    val data = getPhoneInfo()
                    if (!data.isNullOrEmpty()) {
                        val map = mutableMapOf<String, String>()
                        data.split("\n").forEach { line ->
                            if (line.contains(":")) {
                                val parts = line.split(":", limit = 2)
                                map[parts[0].trim()] = parts[1].trim()
                            }
                        }
                        result.type = map["TYPE"]
                        result.productCode = map["CTR"]
                        result.imei = map["IMEI"]
                    }
                }
            } catch (ex: Exception) {
                AppLogger.logException(ex)
            }
            result.state = PhoneInfoState.Extended
        }
        return result
    }
}
