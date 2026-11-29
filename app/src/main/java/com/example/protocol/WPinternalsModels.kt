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

/**
 * Ported from `MainViewModel.cs`: `WPinternals.PhoneInterfaces`
 */
enum class PhoneInterfaces(val displayName: String) {
    Lumia_Normal("Lumia Normal Mode"),
    Lumia_Flash("Lumia UEFI FlashApp Mode"),
    Lumia_Label("Lumia Label Mode"),
    Lumia_MassStorage("Lumia Mass Storage Mode"),
    Lumia_Bootloader("Lumia UEFI BootManager Mode"),
    Qualcomm_Download("Qualcomm Emergency Download (9008)"),
    Qualcomm_Flash("Qualcomm Emergency Flash (9008)"),
    Lumia_BadMassStorage("Lumia Bad Mass Storage (9006)"),
    Lumia_PhoneInfo("Lumia UEFI PhoneInfo Mode"),
    SimpleIO("Lumia SimpleIO Mode"),
    UFP("Unified Flashing Platform (UFP)")
}

/**
 * Ported from `Models/Lumia/UEFI/FlashAppType.cs`: `WPinternals.Models.Lumia.UEFI.FlashAppType`
 */
enum class FlashAppType(val code: Byte) {
    BootManager(1),
    FlashApp(2),
    PhoneInfoApp(3),
    Unknown(0);

    companion object {
        fun fromByte(value: Byte): FlashAppType {
            return entries.find { it.code == value } ?: Unknown
        }
    }
}

/**
 * Ported from `Models/Lumia/UEFI/PhoneInfoState.cs`: `WPinternals.Models.Lumia.UEFI.PhoneInfoState`
 */
enum class PhoneInfoState {
    Empty,
    Basic,
    Extended
}

/**
 * Ported from `Models/Lumia/UEFI/Flash/FfuProtocol.cs`: `WPinternals.Models.UEFIApps.Flash.FfuProtocol`
 */
enum class FfuProtocol(val mask: Int) {
    ProtocolSyncV1(1),
    ProtocolAsyncV1(2),
    ProtocolSyncV2(4),
    ProtocolAsyncV2(8),
    ProtocolAsyncV3(16)
}

/**
 * Ported from `Models/Lumia/UEFI/Flash/FlashOptions.cs`: `WPinternals.Models.UEFIApps.Flash.FlashOptions`
 */
object FlashOptions {
    const val SkipWrite: Byte = 1
    const val SkipHashCheck: Byte = 2
    const val SkipIdCheck: Byte = 4
    const val SkipSignatureCheck: Byte = 8
}

/**
 * Ported from `Models/Lumia/UEFI/Flash/Fuse.cs`: `WPinternals.Models.UEFIApps.Flash.Fuse`
 */
enum class Fuse(val bitMask: UInt) {
    SecureBoot(1u),
    FfuVerify(2u),
    Jtag(4u),
    Shk(8u),
    Simlock(16u),
    ProductionDone(32u),
    Rkh(64u),
    PublicId(128u),
    Dak(256u),
    SecGen(512u),
    OemId(1024u),
    FastBoot(2048u),
    SpdmSecMode(4096u),
    RpmWdog(8192u),
    Ssm(16384u);

    companion object {
        fun decodeFlags(mask: UInt): List<Fuse> {
            return entries.filter { (mask and it.bitMask) != 0u }
        }
    }
}

/**
 * Ported from `Models/Lumia/UEFI/Flash/SecureBootKeyType.cs`: `WPinternals.Models.UEFIApps.Flash.SecureBootKeyType`
 */
enum class SecureBootKeyType(val code: Byte) {
    Retail(0),
    Engineering(1)
}

/**
 * Ported from `Models/Lumia/UEFI/Flash/FlashVersion.cs`: `WPinternals.Models.Lumia.UEFI.Flash.FlashVersion`
 */
data class FlashVersion(
    val applicationMajor: Int,
    val applicationMinor: Int,
    val protocolMajor: Int,
    val protocolMinor: Int
)

/**
 * Ported from `Models/Lumia/UEFI/Flash/UefiSecurityStatusResponse.cs`: `WPinternals.Models.Lumia.UEFI.Flash.UefiSecurityStatusResponse`
 */
data class UefiSecurityStatusResponse(
    val isTestDevice: Byte,
    val platformSecureBootStatus: Boolean,
    val secureFfuEfuseStatus: Boolean,
    val debugStatus: Boolean,
    val rdcStatus: Boolean,
    val authenticationStatus: Boolean,
    val uefiSecureBootStatus: Boolean,
    val cryptoHardwareKey: Boolean
)

/**
 * Ported from `Models/Lumia/UEFI/CommonPhoneInfo.cs`: `WPinternals.Models.Lumia.UEFI.CommonPhoneInfo`
 */
data class CommonPhoneInfo(
    var state: PhoneInfoState = PhoneInfoState.Empty,
    var app: FlashAppType = FlashAppType.Unknown,
    var versionMajor: Int = 0,
    var versionMinor: Int = 0,
    var protocolVersionMajor: Int = 0,
    var protocolVersionMinor: Int = 0
)

/**
 * Ported from `Models/Lumia/UEFI/BootMgr/LumiaBootManagerPhoneInfo.cs`: `WPinternals.Models.UEFIApps.BootMgr.LumiaBootManagerPhoneInfo`
 */
data class LumiaBootManagerPhoneInfo(
    var state: PhoneInfoState = PhoneInfoState.Empty,
    var app: FlashAppType = FlashAppType.BootManager,
    var flashAppVersionMajor: Int = 0,
    var flashAppVersionMinor: Int = 0,
    var flashAppProtocolVersionMajor: Int = 0,
    var flashAppProtocolVersionMinor: Int = 0,
    var bootManagerVersionMajor: Int = 0,
    var bootManagerVersionMinor: Int = 0,
    var bootManagerProtocolVersionMajor: Int = 0,
    var bootManagerProtocolVersionMinor: Int = 0,
    var transferSize: UInt = 0u,
    var mmosOverUsbSupported: Boolean = false
)

/**
 * Ported from `Models/Lumia/UEFI/PhoneInfo/LumiaPhoneInfoAppPhoneInfo.cs`: `WPinternals.Models.UEFIApps.PhoneInfo.LumiaPhoneInfoAppPhoneInfo`
 */
data class LumiaPhoneInfoAppPhoneInfo(
    var state: PhoneInfoState = PhoneInfoState.Empty,
    var type: String? = null,
    var productCode: String? = null,
    var imei: String? = null,
    var app: FlashAppType = FlashAppType.PhoneInfoApp,
    var phoneInfoAppVersionMajor: Int = 0,
    var phoneInfoAppVersionMinor: Int = 0,
    var phoneInfoAppProtocolVersionMajor: Int = 0,
    var phoneInfoAppProtocolVersionMinor: Int = 0
)

/**
 * Ported from `Models/Lumia/UEFI/Flash/LumiaFlashAppPhoneInfo.cs`: `WPinternals.Models.UEFIApps.Flash.LumiaFlashAppPhoneInfo`
 * Extended with additional read-only parameters queried during PROBE (`FVER`, `RRKH`, `CS` battery charge/current, `FCS` security flags, `SS`, `FAI`, `SFPI`, `DPI`, `DTI`).
 */
data class LumiaFlashAppPhoneInfo(
    var state: PhoneInfoState = PhoneInfoState.Empty,
    var firmware: String? = null,
    var rkh: ByteArray? = null,
    var app: FlashAppType = FlashAppType.FlashApp,
    var flashAppVersionMajor: Int = 0,
    var flashAppVersionMinor: Int = 0,
    var flashAppProtocolVersionMajor: Int = 0,
    var flashAppProtocolVersionMinor: Int = 0,
    var transferSize: UInt = 0u,
    var mmosOverUsbSupported: Boolean = false,
    var sdCardSizeInSectors: UInt = 0u,
    var writeBufferSize: UInt = 0u,
    var emmcSizeInSectors: UInt = 0u,
    var platformId: String? = null,
    var secureFfuSupportedProtocolMask: UShort = 0u,
    var asyncSupport: Boolean = false,
    var platformSecureBootEnabled: Boolean = false,
    var secureFfuEnabled: Boolean = false,
    var jtagDisabled: Boolean = false,
    var rdcPresent: Boolean = false,
    var authenticated: Boolean = false,
    var uefiSecureBootEnabled: Boolean = false,
    var secondaryHardwareKeyPresent: Boolean = false,
    var isBootloaderSecure: Boolean = true,
    // Extra read-only parameters from ReadParam queries in LumiaFlashAppModel & UnifiedFlashingPlatformModel:
    var chargeLevelPercent: UInt? = null,
    var chargeCurrentMa: Int? = null,
    var securityFlags: UInt? = null,
    var securityStatus: UefiSecurityStatusResponse? = null,
    var flashVersion: FlashVersion? = null,
    var deviceTargetInfo: DeviceTargetingInfo? = null
)

/**
 * Ported from `Models/UFP/DeviceTargetingInfo.cs`: `UnifiedFlashingPlatform.DeviceTargetingInfo`
 */
data class DeviceTargetingInfo(
    val manufacturer: String,
    val family: String,
    val productName: String,
    val productVersion: String,
    val skuNumber: String,
    val baseboardManufacturer: String,
    val baseboardProduct: String
)

/**
 * Exception class ported from WPinternals `WPinternalsException` and `BadConnectionException`
 * Enhanced with last command, response, and file offset for FLASH failure reporting.
 */
class WPinternalsException(
    message: String,
    val subMessage: String? = null,
    val lastCommandHex: String? = null,
    val lastResponseHex: String? = null,
    val lastOffsetBytes: Long? = null,
    cause: Throwable? = null
) : Exception(if (subMessage != null) "$message ($subMessage)" else message, cause)
