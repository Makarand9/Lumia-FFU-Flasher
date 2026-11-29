// Copyright (c) 2018, Rene Lergner - @Heathcliff74xda
// Copyright (c) 2024, The DuoWOA authors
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
 * - `Models/Lumia/UEFI/Flash/LumiaFlashAppModel.cs` (`WPinternals.Models.UEFIApps.Flash.LumiaFlashAppModel`)
 * - `Models/UFP/UnifiedFlashingPlatformTransport.ReadParam.cs` (`UnifiedFlashingPlatform.UnifiedFlashingPlatformModel`)
 * - `Models/UFP/UnifiedFlashingPlatformTransport.WPI.cs` (`UnifiedFlashingPlatform.UnifiedFlashingPlatformModel`)
 */
class LumiaFlashAppModel(
    usbConnection: AndroidUsbConnection
) : NokiaUefiModel(usbConnection) {

    val flashAppInfo = LumiaFlashAppPhoneInfo()
    private var cachedSecurityStatus: UefiSecurityStatusResponse? = null

    companion object {
        const val LumiaFlashAppExtendedMessageSignature = "${ExtendedMessageSignature}F" // NOKXF

        // Normal commands
        const val FlashSignature = "${Signature}F"                      // NOKF
        const val FactoryResetSignature = "${Signature}G"               // NOKG
        const val RebootToMassStorageSignature = "${Signature}M"        // NOKM
        const val RebootToPhoneInfoAppSignature = "${Signature}P"       // NOKP
        const val RebootSignature = "${Signature}R"                     // NOKR
        const val GetGPTSignature = "${Signature}T"                     // NOKT
        const val ShutdownSignature = "${Signature}Z"                   // NOKZ

        // Extended FlashApp commands
        const val BackupSignature = "${LumiaFlashAppExtendedMessageSignature}B"            // NOKXFB
        const val CertificateSignature = "${LumiaFlashAppExtendedMessageSignature}C"       // NOKXFC
        const val PlatformSecureBootEnableSignature = "${LumiaFlashAppExtendedMessageSignature}D" // NOKXFD
        const val FlashEraseSignature = "${LumiaFlashAppExtendedMessageSignature}E"        // NOKXFE
        const val AsyncFlashModeSignature = "${LumiaFlashAppExtendedMessageSignature}F"    // NOKXFF
        const val CreateGoldenBackupSignature = "${LumiaFlashAppExtendedMessageSignature}G"// NOKXFG
        const val WriteRootCertificateHashSignature = "${LumiaFlashAppExtendedMessageSignature}H" // NOKXFH
        const val UEFIKeysProvisionSignature = "${LumiaFlashAppExtendedMessageSignature}K" // NOKXFK
        const val LoadSignature = "${LumiaFlashAppExtendedMessageSignature}L"              // NOKXFL
        const val FlashPartitionEraseSignature = "${LumiaFlashAppExtendedMessageSignature}P" // NOKXFP
        const val ReadParamSignature = "${LumiaFlashAppExtendedMessageSignature}R"         // NOKXFR
        const val SecureFlashSignature = "${LumiaFlashAppExtendedMessageSignature}S"       // NOKXFS
        const val TerminalChallengeSignature = "${LumiaFlashAppExtendedMessageSignature}T" // NOKXFT
        const val WriteParamSignature = "${LumiaFlashAppExtendedMessageSignature}W"        // NOKXFW
        const val MMOSStartCommandSignature = "${LumiaFlashAppExtendedMessageSignature}Y"  // NOKXFY

        /**
         * Original C#: `LumiaFlashAppModel.ThrowFlashError(int ErrorCode)` in `Models/Lumia/UEFI/Flash/LumiaFlashAppModel.cs`
         */
        fun getFlashErrorDescription(errorCode: Int): String {
            return when (errorCode) {
                0x0008 -> "Unsupported protocol / Invalid options"
                0x000F -> "Invalid sub block count"
                0x0010 -> "Invalid sub block length"
                0x0012 -> "Authentication required"
                0x000E -> "Invalid sub block type"
                0x0013 -> "Failed async message"
                0x1000 -> "Invalid header type"
                0x1001 -> "FFU header contain unknown extra data"
                0x0001 -> "Couldn't allocate memory"
                0x1106 -> "Security header validation failed"
                0x1105 -> "Invalid hash table size"
                0x1104 -> "Invalid catalog size"
                0x1103 -> "Invalid chunk size"
                0x1102 -> "Unsupported algorithm"
                0x1101 -> "Invalid struct size"
                0x1100 -> "Invalid signature"
                0x1202 -> "Invalid struct size"
                0x1203 -> "Unsupported algorithm"
                0x1204 -> "Invalid chunk size"
                0x1005 -> "Data not aligned correctly"
                0x0009 -> "Locate protocol failed"
                0x1003 -> "Hash mismatch"
                0x1006 -> "Couldn't find hash from security header for index"
                0x1004 -> "Security header import missing / All FFU headers have not been imported"
                0x1304 -> "Invalid platform ID"
                0x1307 -> "Invalid write descriptor info"
                0x1306 -> "Invalid write descriptor info"
                0x1305 -> "Invalid block size"
                0x1303 -> "Unsupported FFU version"
                0x1302 -> "Unsupported struct version"
                0x1301 -> "Invalid update type"
                0x100B -> "Too much payload data, all data has already been written"
                0x1008 -> "Internal error"
                0x1007 -> "Payload data does not contain all data"
                0x0004 -> "Flash write failed"
                0x000D -> "Flash verify failed"
                0x0002 -> "Flash read failed"
                else -> "Unknown error"
            }
        }

        /**
         * Builds the exact 0x20-byte header + payload packet from `LumiaFlashAppModel.SendFfuHeaderV1`.
         */
        fun buildFfuHeaderV1Packet(ffuHeader: ByteArray, options: Byte = 0): ByteArray {
            val request = ByteArray(ffuHeader.size + 0x20)
            val headerBytes = SecureFlashSignature.toByteArray(StandardCharsets.US_ASCII)
            System.arraycopy(headerBytes, 0, request, 0, headerBytes.size)
            System.arraycopy(BigEndian.getBytes(0x0001, 2), 0, request, 0x06, 2) // Protocol version = 0x0001
            request[0x08] = 0 // Progress = 0%
            request[0x0B] = 1 // Subblock count = 1
            System.arraycopy(BigEndian.getBytes(0x0000000B, 4), 0, request, 0x0C, 4) // Subblock type for header = 0x0B
            System.arraycopy(BigEndian.getBytes(ffuHeader.size + 0x0C, 4), 0, request, 0x10, 4) // Subblock length = length + 0x0C
            System.arraycopy(BigEndian.getBytes(0x00000000, 4), 0, request, 0x14, 4) // Header type = 0
            System.arraycopy(BigEndian.getBytes(ffuHeader.size, 4), 0, request, 0x18, 4) // Payload length
            request[0x1C] = options // Header options = 0
            System.arraycopy(ffuHeader, 0, request, 0x20, ffuHeader.size)
            return request
        }

        /**
         * Builds the exact 0x3C-byte header + payload packet from `LumiaFlashAppModel.SendFfuHeaderV2`.
         */
        fun buildFfuHeaderV2Packet(
            totalHeaderLength: UInt,
            offsetForThisPart: UInt,
            ffuHeader: ByteArray,
            options: Byte = 0
        ): ByteArray {
            val request = ByteArray(ffuHeader.size + 0x3C)
            val headerBytes = SecureFlashSignature.toByteArray(StandardCharsets.US_ASCII)
            System.arraycopy(headerBytes, 0, request, 0, headerBytes.size)
            System.arraycopy(BigEndian.getBytes(FfuProtocol.ProtocolSyncV2.mask, 2), 0, request, 0x06, 2)
            request[0x08] = 0 // Progress = 0%
            request[0x0B] = 1 // Subblock count = 1
            System.arraycopy(BigEndian.getBytes(0x00000021, 4), 0, request, 0x0C, 4) // Subblock type for header v2 = 0x21
            System.arraycopy(BigEndian.getBytes(ffuHeader.size + 0x28, 4), 0, request, 0x10, 4)
            System.arraycopy(BigEndian.getBytes(0x00000000, 4), 0, request, 0x14, 4) // Header type = 0
            System.arraycopy(BigEndian.getBytes(totalHeaderLength, 4), 0, request, 0x18, 4)
            request[0x1C] = options
            System.arraycopy(BigEndian.getBytes(offsetForThisPart, 4), 0, request, 0x1D, 4)
            System.arraycopy(BigEndian.getBytes(ffuHeader.size, 4), 0, request, 0x21, 4)
            request[0x25] = 0 // No Erase
            System.arraycopy(ffuHeader, 0, request, 0x3C, ffuHeader.size)
            return request
        }

        /**
         * Builds the exact 0x1C-byte header + chunk packet from `LumiaFlashAppModel.SendFfuPayloadV1`.
         */
        fun buildFfuPayloadV1Packet(ffuChunk: ByteArray, progress: Int = 0, options: Byte = 0): ByteArray {
            val request = ByteArray(ffuChunk.size + 0x1C)
            val headerBytes = SecureFlashSignature.toByteArray(StandardCharsets.US_ASCII)
            System.arraycopy(headerBytes, 0, request, 0, headerBytes.size)
            System.arraycopy(BigEndian.getBytes(FfuProtocol.ProtocolSyncV1.mask, 2), 0, request, 0x06, 2) // 0x0001
            request[0x08] = progress.coerceIn(0, 100).toByte()
            request[0x0B] = 1 // Subblock count = 1
            System.arraycopy(BigEndian.getBytes(0x0000000C, 4), 0, request, 0x0C, 4) // Subblock type for ChunkData = 0x0C
            System.arraycopy(BigEndian.getBytes(ffuChunk.size + 0x08, 4), 0, request, 0x10, 4) // Subblock length = length + 0x08
            System.arraycopy(BigEndian.getBytes(ffuChunk.size, 4), 0, request, 0x14, 4) // Payload length
            request[0x18] = options // Data options = 0
            System.arraycopy(ffuChunk, 0, request, 0x1C, ffuChunk.size)
            return request
        }

        /**
         * Builds the exact 0x20-byte header + chunk packet from `LumiaFlashAppModel.SendFfuPayloadV2`.
         */
        fun buildFfuPayloadV2Packet(ffuChunk: ByteArray, progress: Int = 0, options: Byte = 0): ByteArray {
            val request = ByteArray(ffuChunk.size + 0x20)
            val headerBytes = SecureFlashSignature.toByteArray(StandardCharsets.US_ASCII)
            System.arraycopy(headerBytes, 0, request, 0, headerBytes.size)
            System.arraycopy(BigEndian.getBytes(FfuProtocol.ProtocolSyncV2.mask, 2), 0, request, 0x06, 2) // 0x0004
            request[0x08] = progress.coerceIn(0, 100).toByte()
            request[0x0B] = 1 // Subblock count = 1
            System.arraycopy(BigEndian.getBytes(0x0000001B, 4), 0, request, 0x0C, 4) // Subblock type for Payload v2 = 0x1B
            System.arraycopy(BigEndian.getBytes(ffuChunk.size + 0x0C, 4), 0, request, 0x10, 4) // Subblock length = length + 0x0C
            System.arraycopy(BigEndian.getBytes(ffuChunk.size, 4), 0, request, 0x14, 4) // Payload length
            request[0x18] = options // Data options = 0
            System.arraycopy(ffuChunk, 0, request, 0x20, ffuChunk.size)
            return request
        }
    }

    /**
     * Original C#: `LumiaFlashAppModel.ThrowFlashError(int ErrorCode)` in `Models/Lumia/UEFI/Flash/LumiaFlashAppModel.cs`
     */
    fun throwFlashError(errorCode: Int, fileOffset: Long? = null): Nothing {
        val subMsg = "Error 0x${String.format("%04X", errorCode)}: ${getFlashErrorDescription(errorCode)}"
        throw WPinternalsException(
            message = "Flash failed!",
            subMessage = subMsg,
            lastCommandHex = lastCommandBytes?.let { HexConverter.convertHexToString(it, " ") },
            lastResponseHex = lastResponseBytes?.let { HexConverter.convertHexToString(it, " ") },
            lastOffsetBytes = fileOffset
        )
    }

    /**
     * Original C#: `LumiaFlashAppModel.ReadParam(string Param)` in `Models/Lumia/UEFI/Flash/LumiaFlashAppModel.cs`
     */
    fun readParam(param: String): ByteArray? {
        val request = ByteArray(0x0B)
        val headerBytes = ReadParamSignature.toByteArray(StandardCharsets.US_ASCII)
        val paramBytes = param.toByteArray(StandardCharsets.US_ASCII)
        System.arraycopy(headerBytes, 0, request, 0, headerBytes.size)
        System.arraycopy(paramBytes, 0, request, 7, paramBytes.size.coerceAtMost(4))

        val response = executeRawMethod(request, label = "NOKXFR ($param)")
        if (response == null || response.size < 0x11) {
            return null
        }
        if (ByteOperations.readAsciiString(response, 0, 4) == "NOKU") {
            return null
        }
        val len = response[0x10].toInt() and 0xFF
        if (0x11 + len > response.size) return null
        val result = ByteArray(len)
        System.arraycopy(response, 0x11, result, 0, len)
        return result
    }

    /**
     * Original C#: `LumiaFlashAppModel.ReadStringParam(string Param)` in `Models/Lumia/UEFI/Flash/LumiaFlashAppModel.cs`
     */
    fun readStringParam(param: String): String? {
        val bytes = readParam(param) ?: return null
        return String(bytes, StandardCharsets.US_ASCII).trim('\u0000')
    }

    /**
     * Original C#: `LumiaFlashAppModel.ReadSecurityFlags()` in `Models/Lumia/UEFI/Flash/LumiaFlashAppModel.cs`
     */
    fun readSecurityFlags(): UInt? {
        val response = readParam("FCS")
        if (response == null || response.size != 4) return null
        return BigEndian.toUInt32(response, 0)
    }

    /**
     * Original C#: `LumiaFlashAppModel.ReadCurrentChargeLevel()` in `Models/Lumia/UEFI/Flash/LumiaFlashAppModel.cs`
     */
    fun readCurrentChargeLevel(): UInt? {
        val response = readParam("CS")
        if (response == null || response.size != 8) return null
        return BigEndian.toUInt32(response, 0) + 1u
    }

    /**
     * Original C#: `LumiaFlashAppModel.ReadCurrentChargeCurrent()` in `Models/Lumia/UEFI/Flash/LumiaFlashAppModel.cs`
     */
    fun readCurrentChargeCurrent(): Int? {
        val response = readParam("CS")
        if (response == null || response.size != 8) return null
        val raw = BigEndian.toUInt32(response, 4)
        return (raw.toInt() xor -1) + 1
    }

    /**
     * Original C#: `LumiaFlashAppModel.ReadSecurityStatus()` in `Models/Lumia/UEFI/Flash/LumiaFlashAppModel.cs`
     */
    fun readSecurityStatus(): UefiSecurityStatusResponse? {
        if (cachedSecurityStatus != null) return cachedSecurityStatus
        val response = readParam("SS")
        if (response == null || response.size < 8) return null
        val status = UefiSecurityStatusResponse(
            isTestDevice = response[0],
            platformSecureBootStatus = response[1].toInt() != 0,
            secureFfuEfuseStatus = response[2].toInt() != 0,
            debugStatus = response[3].toInt() != 0,
            rdcStatus = response[4].toInt() != 0,
            authenticationStatus = response[5].toInt() != 0,
            uefiSecureBootStatus = response[6].toInt() != 0,
            cryptoHardwareKey = response[7].toInt() != 0
        )
        cachedSecurityStatus = status
        return status
    }

    /**
     * Original C#: `LumiaFlashAppModel.GetFlashVersion()` in `Models/Lumia/UEFI/Flash/LumiaFlashAppModel.cs`
     */
    fun getFlashVersion(): FlashVersion? {
        val response = readParam("FAI")
        if (response == null || response.size < 6) return null
        return FlashVersion(
            protocolMajor = response[1].toInt() and 0xFF,
            protocolMinor = response[2].toInt() and 0xFF,
            applicationMajor = response[3].toInt() and 0xFF,
            applicationMinor = response[4].toInt() and 0xFF
        )
    }

    /**
     * Original C#: `LumiaFlashAppModel.ReadSecureFfuSupportedProtocolMask()` in `Models/Lumia/UEFI/Flash/LumiaFlashAppModel.cs`
     */
    fun readSecureFfuSupportedProtocolMask(): UShort? {
        val bytes = readParam("SFPI") ?: return null
        if (bytes.size < 2) return null
        return BigEndian.toUInt16(bytes, 0)
    }

    /**
     * Original C#: `UnifiedFlashingPlatformModel.ReadDeviceTargetInfo()` in `Models/UFP/UnifiedFlashingPlatformTransport.ReadParam.cs`
     */
    fun readDeviceTargetInfo(): DeviceTargetingInfo? {
        val bytes = readParam("DTI\u0000") ?: readParam("DTI") ?: return null
        if (bytes.size < 14) return null
        return try {
            val mfgLen = BigEndian.toUInt16(bytes, 0).toInt()
            val famLen = BigEndian.toUInt16(bytes, 2).toInt()
            val prodNameLen = BigEndian.toUInt16(bytes, 4).toInt()
            val prodVerLen = BigEndian.toUInt16(bytes, 6).toInt()
            val skuLen = BigEndian.toUInt16(bytes, 8).toInt()
            val bbMfgLen = BigEndian.toUInt16(bytes, 10).toInt()
            val bbProdLen = BigEndian.toUInt16(bytes, 12).toInt()

            var offset = 14
            val mfg = ByteOperations.readAsciiString(bytes, offset, mfgLen); offset += mfgLen
            val fam = ByteOperations.readAsciiString(bytes, offset, famLen); offset += famLen
            val prodName = ByteOperations.readAsciiString(bytes, offset, prodNameLen); offset += prodNameLen
            val prodVer = ByteOperations.readAsciiString(bytes, offset, prodVerLen); offset += prodVerLen
            val sku = ByteOperations.readAsciiString(bytes, offset, skuLen); offset += skuLen
            val bbMfg = ByteOperations.readAsciiString(bytes, offset, bbMfgLen); offset += bbMfgLen
            val bbProd = ByteOperations.readAsciiString(bytes, offset, bbProdLen)

            DeviceTargetingInfo(mfg, fam, prodName, prodVer, sku, bbMfg, bbProd)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Original C#: `LumiaFlashAppModel.ReadFuseStatus(Fuse fuse)` in `Models/Lumia/UEFI/Flash/LumiaFlashAppModel.cs`
     */
    fun readFuseStatus(fuse: Fuse): Boolean? {
        val flags = readSecurityFlags() ?: return null
        return (flags and fuse.bitMask) != 0u
    }

    /**
     * Original C#: `LumiaFlashAppModel.IsBootLoaderUnlocked()` in `Models/Lumia/UEFI/Flash/LumiaFlashAppModel.cs`
     */
    fun isBootLoaderUnlocked(): Boolean? {
        val ss = readSecurityStatus() ?: return null
        return ss.authenticationStatus || ss.rdcStatus || !ss.secureFfuEfuseStatus
    }

    /**
     * Original C#: `LumiaFlashAppModel.ReadPhoneInfoFlashApp()` in `Models/Lumia/UEFI/Flash/LumiaFlashAppModel.cs`
     * Also supports UFP subblocks 0x22, 0x23, 0x24, 0x25 from `UnifiedFlashingPlatformTransport.WPI.cs`.
     */
    fun readPhoneInfoFlashApp(): LumiaFlashAppPhoneInfo {
        val result = flashAppInfo
        if (result.state == PhoneInfoState.Empty) {
            val request = ByteArray(4)
            ByteOperations.writeAsciiString(request, 0, InfoQuerySignature)
            val response = executeRawMethod(request, label = "NOKV (FlashApp InfoQuery)")
            if (response != null && response.size >= 11 && ByteOperations.readAsciiString(response, 0, 4) != "NOKU") {
                result.app = FlashAppType.fromByte(response[5])
                if (result.app == FlashAppType.FlashApp) {
                    result.flashAppProtocolVersionMajor = response[6].toInt() and 0xFF
                    result.flashAppProtocolVersionMinor = response[7].toInt() and 0xFF
                    result.flashAppVersionMajor = response[8].toInt() and 0xFF
                    result.flashAppVersionMinor = response[9].toInt() and 0xFF
                }

                val subblockCount = response[10].toInt() and 0xFF
                var subblockOffset = 11

                for (i in 0 until subblockCount) {
                    if (subblockOffset + 3 > response.size) break
                    val subblockId = response[subblockOffset].toInt() and 0xFF
                    val subblockLength = BigEndian.toUInt16(response, subblockOffset + 1).toInt()
                    val payloadOffset = subblockOffset + 3
                    if (payloadOffset + subblockLength > response.size) break

                    AppLogger.log("${result.app} SubblockID: 0x${String.format("%02X", subblockId)} (len=$subblockLength)")

                    when (subblockId) {
                        0x01 -> if (subblockLength >= 4) {
                            result.transferSize = BigEndian.toUInt32(response, payloadOffset)
                        }
                        0x02 -> if (subblockLength >= 4) {
                            result.writeBufferSize = BigEndian.toUInt32(response, payloadOffset)
                        }
                        0x03 -> if (subblockLength >= 4) {
                            result.emmcSizeInSectors = BigEndian.toUInt32(response, payloadOffset)
                        }
                        0x04 -> if (subblockLength >= 4) {
                            result.sdCardSizeInSectors = BigEndian.toUInt32(response, payloadOffset)
                        }
                        0x05 -> {
                            result.platformId = ByteOperations.readAsciiString(response, payloadOffset, subblockLength)
                                .trim(' ', '\u0000')
                        }
                        0x0D -> if (subblockLength >= 2) {
                            result.asyncSupport = response[payloadOffset + 1].toInt() == 1
                        }
                        0x0F -> if (subblockLength >= 8) {
                            // SubblockVersion = response[payloadOffset] (0x03)
                            result.platformSecureBootEnabled = response[payloadOffset + 0x01].toInt() == 0x01
                            result.secureFfuEnabled = response[payloadOffset + 0x02].toInt() == 0x01
                            result.jtagDisabled = response[payloadOffset + 0x03].toInt() == 0x01
                            result.rdcPresent = response[payloadOffset + 0x04].toInt() == 0x01
                            val authByte = response[payloadOffset + 0x05].toInt()
                            result.authenticated = (authByte == 0x01 || authByte == 0x02)
                            result.uefiSecureBootEnabled = response[payloadOffset + 0x06].toInt() == 0x01
                            result.secondaryHardwareKeyPresent = response[payloadOffset + 0x07].toInt() == 0x01
                        }
                        0x10 -> if (subblockLength >= 3) {
                            // SubblockVersion = response[payloadOffset] (0x01)
                            result.secureFfuSupportedProtocolMask = BigEndian.toUInt16(response, payloadOffset + 0x01)
                        }
                        0x1F -> if (subblockLength >= 1) {
                            result.mmosOverUsbSupported = response[payloadOffset].toInt() == 1
                        }
                        0x20 -> {
                            // CRC header info
                        }
                        0x23 -> if (subblockLength >= 14) {
                            // UFP DeviceTargetingInfo subblock (from UnifiedFlashingPlatformTransport.WPI.cs)
                            val mfgLen = BigEndian.toUInt16(response, payloadOffset).toInt()
                            val famLen = BigEndian.toUInt16(response, payloadOffset + 2).toInt()
                            val prodNameLen = BigEndian.toUInt16(response, payloadOffset + 4).toInt()
                            val prodVerLen = BigEndian.toUInt16(response, payloadOffset + 6).toInt()
                            val skuLen = BigEndian.toUInt16(response, payloadOffset + 8).toInt()
                            val bbMfgLen = BigEndian.toUInt16(response, payloadOffset + 10).toInt()
                            val bbProdLen = BigEndian.toUInt16(response, payloadOffset + 12).toInt()

                            var cur = payloadOffset + 14
                            val mfg = ByteOperations.readAsciiString(response, cur, mfgLen); cur += mfgLen
                            val fam = ByteOperations.readAsciiString(response, cur, famLen); cur += famLen
                            val prodName = ByteOperations.readAsciiString(response, cur, prodNameLen); cur += prodNameLen
                            val prodVer = ByteOperations.readAsciiString(response, cur, prodVerLen); cur += prodVerLen
                            val sku = ByteOperations.readAsciiString(response, cur, skuLen); cur += skuLen
                            val bbMfg = ByteOperations.readAsciiString(response, cur, bbMfgLen); cur += bbMfgLen
                            val bbProd = ByteOperations.readAsciiString(response, cur, bbProdLen)
                            result.deviceTargetInfo = DeviceTargetingInfo(mfg, fam, prodName, prodVer, sku, bbMfg, bbProd)
                        }
                    }
                    subblockOffset += subblockLength + 3
                }
            }
            result.state = PhoneInfoState.Basic
        }
        result.isBootloaderSecure = !(result.authenticated || result.rdcPresent || !result.secureFfuEnabled)
        return result
    }

    /**
     * Original C#: `LumiaFlashAppModel.ReadPhoneInfo(bool ExtendedInfo)` in `Models/Lumia/UEFI/Flash/LumiaFlashAppModel.cs`
     */
    fun readPhoneInfo(extendedInfo: Boolean = true): LumiaFlashAppPhoneInfo {
        val alreadyLogged = flashAppInfo.state != PhoneInfoState.Empty
        readPhoneInfoFlashApp()
        val result = flashAppInfo

        if (extendedInfo && result.state == PhoneInfoState.Basic) {
            result.firmware = readStringParam("FVER")
            result.rkh = readParam("RRKH")
            result.chargeLevelPercent = readCurrentChargeLevel()
            result.chargeCurrentMa = readCurrentChargeCurrent()
            result.securityFlags = readSecurityFlags()
            result.securityStatus = readSecurityStatus()
            result.flashVersion = getFlashVersion()
            if (result.deviceTargetInfo == null) {
                result.deviceTargetInfo = readDeviceTargetInfo()
            }
            result.state = PhoneInfoState.Extended
        }

        if (!alreadyLogged) {
            logPhoneInfo(result)
        }
        return result
    }

    /**
     * Original C#: `LumiaFlashAppPhoneInfo.Log(LogType Type)` in `Models/Lumia/UEFI/Flash/LumiaFlashAppPhoneInfo.cs`
     */
    private fun logPhoneInfo(info: LumiaFlashAppPhoneInfo) {
        if (info.state == PhoneInfoState.Extended) {
            info.rkh?.let {
                AppLogger.log("Root key hash: ${HexConverter.convertHexToString(it, "")}")
            }
            if (!info.firmware.isNullOrEmpty()) {
                AppLogger.log("Firmware version: ${info.firmware}")
            }
        }
        if (info.app == FlashAppType.FlashApp) {
            AppLogger.log("Flash app: ${info.flashAppVersionMajor}.${info.flashAppVersionMinor}")
            AppLogger.log("Flash protocol: ${info.flashAppProtocolVersionMajor}.${info.flashAppProtocolVersionMinor}")
        }
        AppLogger.log("Platform ID: ${info.platformId ?: "Unknown"}")
        AppLogger.log("TransferSize: ${info.transferSize} bytes, WriteBufferSize: ${info.writeBufferSize} bytes")
        AppLogger.log("eMMC sectors: ${info.emmcSizeInSectors}, Supported FFU Protocol Mask: 0x${String.format("%04X", info.secureFfuSupportedProtocolMask.toInt())}")
        val sbStr = if (!info.platformSecureBootEnabled || !info.uefiSecureBootEnabled) "Disabled" else "Enabled"
        AppLogger.log(
            "SecureBoot: $sbStr (Platform Secure Boot: ${if (info.platformSecureBootEnabled) "Enabled" else "Disabled"}, " +
                    "UEFI Secure Boot: ${if (info.uefiSecureBootEnabled) "Enabled" else "Disabled"})"
        )
        AppLogger.log(
            "Flash app security: ${if (!info.isBootloaderSecure) "Disabled" else "Enabled"} " +
                    "(FFU security: ${if (info.secureFfuEnabled) "Enabled" else "Disabled"}, " +
                    "RDC: ${if (info.rdcPresent) "Present" else "Not found"}, " +
                    "Authenticated: ${if (info.authenticated) "True" else "False"})"
        )
        AppLogger.log("JTAG: ${if (info.jtagDisabled) "Disabled" else "Enabled"}")
        info.chargeLevelPercent?.let { level ->
            AppLogger.log("Battery Charge Level: $level% (Charge current: ${info.chargeCurrentMa ?: 0} mA)")
        }
    }

    /**
     * Original C#: `LumiaFlashAppModel.CanReadGPT()` in `Models/Lumia/UEFI/Flash/LumiaFlashAppModel.cs`
     */
    fun canReadGpt(): Boolean {
        val info = readPhoneInfo(extendedInfo = false)
        return info.isBootloaderSecure
    }

    /**
     * Original C#: `LumiaFlashAppModel.ReadGPT()` in `Models/Lumia/UEFI/Flash/LumiaFlashAppModel.cs`
     */
    fun readGpt(): GptTable {
        if (canReadGpt()) {
            throw IllegalStateException("Bootloader is not unlocked!")
        }
        val request = ByteArray(0x04)
        val headerBytes = GetGPTSignature.toByteArray(StandardCharsets.US_ASCII)
        System.arraycopy(headerBytes, 0, request, 0, headerBytes.size)

        val buffer = executeRawMethod(request, label = "NOKT (ReadGPT)")
        if (buffer == null || buffer.size < 0x4408) {
            throw IllegalStateException("Unable to read GPT!")
        }
        val error = ((buffer[6].toInt() and 0xFF) shl 8) + (buffer[7].toInt() and 0xFF)
        if (error > 0) {
            throwFlashError(error)
        }
        val gptBuffer = ByteArray(buffer.size - 0x208)
        System.arraycopy(buffer, 0x208, gptBuffer, 0, 0x4200.coerceAtMost(gptBuffer.size))
        return GptTable(gptBuffer)
    }

    /**
     * Original C#: `LumiaFlashAppModel.SendFfuHeaderV1(byte[] FfuHeader, byte Options = 0)` in `Models/Lumia/UEFI/Flash/LumiaFlashAppModel.cs`
     */
    fun sendFfuHeaderV1(ffuHeader: ByteArray, options: Byte = 0) {
        val request = buildFfuHeaderV1Packet(ffuHeader, options)
        val response = executeRawMethod(request, label = "NOKXFS (SendFfuHeaderV1)")
            ?: throw WPinternalsException(
                "Bad connection",
                "Null response to SendFfuHeaderV1",
                lastCommandHex = HexConverter.convertHexToString(request, " ", 32),
                lastOffsetBytes = 0L
            )
        if (response.size < 8) {
            throw WPinternalsException(
                "Bad response from phone!",
                "SendFfuHeaderV1 response too short (${response.size} bytes)",
                lastCommandHex = HexConverter.convertHexToString(request, " ", 32),
                lastResponseHex = HexConverter.convertHexToString(response, " "),
                lastOffsetBytes = 0L
            )
        }
        val resultCode = ((response[6].toInt() and 0xFF) shl 8) + (response[7].toInt() and 0xFF)
        if (resultCode != 0) {
            throwFlashError(resultCode, fileOffset = 0L)
        }
    }

    /**
     * Original C#: `LumiaFlashAppModel.SendFfuHeaderV2(uint TotalHeaderLength, uint OffsetForThisPart, byte[] FfuHeader, byte Options = 0)`
     * in `Models/Lumia/UEFI/Flash/LumiaFlashAppModel.cs`
     */
    fun sendFfuHeaderV2(totalHeaderLength: UInt, offsetForThisPart: UInt, ffuHeader: ByteArray, options: Byte = 0) {
        val request = buildFfuHeaderV2Packet(totalHeaderLength, offsetForThisPart, ffuHeader, options)
        val response = executeRawMethod(request, label = "NOKXFS (SendFfuHeaderV2)")
            ?: throw WPinternalsException(
                "Bad connection",
                "Null response to SendFfuHeaderV2",
                lastCommandHex = HexConverter.convertHexToString(request, " ", 0x3C),
                lastOffsetBytes = offsetForThisPart.toLong()
            )
        if (response.size == 4) {
            throw WPinternalsException(
                "Flash protocol v2 not supported",
                "The device reported that the Flash protocol v2 was not supported while sending the FFU header.",
                lastCommandHex = HexConverter.convertHexToString(request, " ", 0x3C),
                lastResponseHex = HexConverter.convertHexToString(response, " "),
                lastOffsetBytes = offsetForThisPart.toLong()
            )
        }
        val resultCode = ((response[6].toInt() and 0xFF) shl 8) + (response[7].toInt() and 0xFF)
        if (resultCode != 0) {
            throwFlashError(resultCode, fileOffset = offsetForThisPart.toLong())
        }
    }

    /**
     * Original C#: `LumiaFlashAppModel.SendFfuPayloadV1(byte[] FfuChunk, int Progress = 0, byte Options = 0)`
     * in `Models/Lumia/UEFI/Flash/LumiaFlashAppModel.cs`
     */
    fun sendFfuPayloadV1(ffuChunk: ByteArray, progress: Int = 0, options: Byte = 0, fileOffset: Long = 0L) {
        val request = buildFfuPayloadV1Packet(ffuChunk, progress, options)
        val response = executeRawMethod(request, label = "NOKXFS (SendFfuPayloadV1 $progress%)")
            ?: throw WPinternalsException(
                "Bad connection",
                "Null response to SendFfuPayloadV1 at offset 0x${fileOffset.toString(16)}",
                lastCommandHex = HexConverter.convertHexToString(request, " ", 0x1C),
                lastOffsetBytes = fileOffset
            )
        if (response.size < 8) {
            throw WPinternalsException(
                "Bad response from phone!",
                "SendFfuPayloadV1 response too short (${response.size} bytes)",
                lastCommandHex = HexConverter.convertHexToString(request, " ", 0x1C),
                lastResponseHex = HexConverter.convertHexToString(response, " "),
                lastOffsetBytes = fileOffset
            )
        }
        val resultCode = ((response[6].toInt() and 0xFF) shl 8) + (response[7].toInt() and 0xFF)
        if (resultCode != 0) {
            throwFlashError(resultCode, fileOffset = fileOffset)
        }
    }

    /**
     * Original C#: `LumiaFlashAppModel.SendFfuPayloadV2(byte[] FfuChunk, int Progress = 0, byte Options = 0)`
     * in `Models/Lumia/UEFI/Flash/LumiaFlashAppModel.cs`
     */
    fun sendFfuPayloadV2(ffuChunk: ByteArray, progress: Int = 0, options: Byte = 0, fileOffset: Long = 0L) {
        val request = buildFfuPayloadV2Packet(ffuChunk, progress, options)
        val response = executeRawMethod(request, label = "NOKXFS (SendFfuPayloadV2 $progress%)")
            ?: throw WPinternalsException(
                "Bad connection",
                "Null response to SendFfuPayloadV2 at offset 0x${fileOffset.toString(16)}",
                lastCommandHex = HexConverter.convertHexToString(request, " ", 0x20),
                lastOffsetBytes = fileOffset
            )
        if (response.size < 8) {
            throw WPinternalsException(
                "Bad response from phone!",
                "SendFfuPayloadV2 response too short (${response.size} bytes)",
                lastCommandHex = HexConverter.convertHexToString(request, " ", 0x20),
                lastResponseHex = HexConverter.convertHexToString(response, " "),
                lastOffsetBytes = fileOffset
            )
        }
        val resultCode = ((response[6].toInt() and 0xFF) shl 8) + (response[7].toInt() and 0xFF)
        if (resultCode != 0) {
            throwFlashError(resultCode, fileOffset = fileOffset)
        }
    }

    /**
     * Original C#: `LumiaFlashAppModel.ResetPhone()` in `Models/Lumia/UEFI/Flash/LumiaFlashAppModel.cs`
     */
    fun resetPhone() {
        AppLogger.log("Rebooting phone (NOKR)")
        try {
            val request = ByteArray(4)
            ByteOperations.writeAsciiString(request, 0, RebootSignature)
            executeRawVoidMethod(request, label = "NOKR (ResetPhone)")
        } catch (ex: Exception) {
            AppLogger.log("Sending reset-request failed; assuming automatic reset already in progress")
        }
    }

    /**
     * Original C#: `LumiaFlashAppModel.Shutdown()` in `Models/Lumia/UEFI/Flash/LumiaFlashAppModel.cs`
     */
    fun shutdown() {
        val request = ByteArray(4)
        val headerBytes = ShutdownSignature.toByteArray(StandardCharsets.US_ASCII)
        System.arraycopy(headerBytes, 0, request, 0, headerBytes.size)
        executeRawMethod(request, label = "NOKZ (Shutdown)")
    }

    /**
     * Original C#: `LumiaFlashAppModel.SwitchToPhoneInfoAppContextLegacy()` in `Models/Lumia/UEFI/Flash/LumiaFlashAppModel.cs`
     */
    fun switchToPhoneInfoAppContextLegacy() {
        val request = ByteArray(4)
        ByteOperations.writeAsciiString(request, 0, RebootToPhoneInfoAppSignature)
        executeRawVoidMethod(request, label = "NOKP (SwitchToPhoneInfoAppContextLegacy)")
    }
}
