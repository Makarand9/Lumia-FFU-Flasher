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

package com.example.emergency

import com.example.protocol.ByteOperations
import com.example.protocol.HexConverter
import com.example.protocol.WPinternalsException
import com.example.util.AppLogger
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Ported from `QualcommPartition.cs` (`WPinternals.QualcommPartitionHeaderType`)
 */
enum class QualcommPartitionHeaderType {
    Long,
    Short
}

/**
 * Ported from `QualcommPartition.cs` (`WPinternals.QualcommPartition`).
 *
 * Parses ELF (32-bit / 64-bit), Long-header (`D1 DC 4B 84 34 10 D7 73 ...`), and Short-header
 * Qualcomm loader/programmer binaries, extracts the DER X.509 certificate chain (`0x8230`),
 * and computes `rootKeyHash = SHA-256(lastCertificate)`.
 */
class QualcommPartition(
    val binary: ByteArray,
    offset: UInt = 0u,
    val sourceName: String = ""
) {
    val headerOffset: UInt
    val headerType: QualcommPartitionHeaderType
    val imageOffset: UInt
    val imageAddress: UInt
    val imageSize: UInt
    val codeSize: UInt
    val signatureAddress: UInt
    val signatureSize: UInt
    val signatureOffset: UInt
    val certificatesAddress: UInt
    val certificatesSize: UInt
    val certificatesOffset: UInt
    val rootKeyHash: ByteArray?

    /** True if the loader binary contains UTF-16LE `"QHSUSB_ARMPRG"` (Path A V1 loader). */
    val isV1ArmprgLoader: Boolean

    /** True if the loader binary contains UTF-16LE `"QHSUSB__BULK"` (Path B V2 programmer). */
    val isV2BulkLoader: Boolean

    init {
        val longHeaderPattern = byteArrayOf(
            0xD1.toByte(), 0xDC.toByte(), 0x4B, 0x84.toByte(), 0x34, 0x10, 0xD7.toByte(), 0x73,
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()
        )
        val longHeaderMask = byteArrayOf(
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00
        )

        val offInt = offset.toInt()
        var imgOffset: UInt
        val hdrOffset: UInt
        val hdrType: QualcommPartitionHeaderType

        if (ByteOperations.findPattern(
                binary,
                offInt,
                4,
                byteArrayOf(0x7F, 0x45, 0x4C, 0x46),
                byteArrayOf(0x00, 0x00, 0x00, 0x00)
            ) == offInt
        ) {
            // ELF image: first program header = ELF header, second program header = signed hash-table
            hdrType = QualcommPartitionHeaderType.Short
            when (binary[offInt + 0x04].toInt() and 0xFF) {
                1 -> {
                    // 32-bit ELF image
                    val programHeaderOffset = offset + ByteOperations.readUInt32(binary, offInt + 0x1C)
                    val programHeaderEntrySize = ByteOperations.readUInt16(binary, offInt + 0x2A).toUInt()
                    val hashTableProgramHeaderOffset = programHeaderOffset + programHeaderEntrySize
                    imgOffset = offset + ByteOperations.readUInt32(binary, hashTableProgramHeaderOffset.toInt() + 0x04)
                    hdrOffset = imgOffset + 8u
                }
                2 -> {
                    // 64-bit ELF image
                    val programHeaderOffset = offset + ByteOperations.readUInt32(binary, offInt + 0x20)
                    val programHeaderEntrySize = ByteOperations.readUInt16(binary, offInt + 0x36).toUInt()
                    val hashTableProgramHeaderOffset = programHeaderOffset + programHeaderEntrySize
                    imgOffset = offset + ByteOperations.readUInt64(binary, hashTableProgramHeaderOffset.toInt() + 0x08).toUInt()
                    hdrOffset = imgOffset + 8u
                }
                else -> {
                    throw WPinternalsException(
                        "Invalid programmer",
                        "The type of elf image could not be determined from the provided programmer."
                    )
                }
            }
        } else if (ByteOperations.findPattern(
                binary,
                offInt,
                longHeaderPattern.size,
                longHeaderPattern,
                longHeaderMask
            ) == null
        ) {
            hdrType = QualcommPartitionHeaderType.Short
            imgOffset = offset
            hdrOffset = imgOffset + 8u
        } else {
            hdrType = QualcommPartitionHeaderType.Long
            imgOffset = offset
            hdrOffset = imgOffset + longHeaderPattern.size.toUInt()
        }

        headerType = hdrType
        headerOffset = hdrOffset

        val hdrOffInt = headerOffset.toInt()
        if (hdrOffInt + 0x20 > binary.size) {
            throw WPinternalsException(
                "Invalid Qualcomm partition",
                "Partition header offset 0x${headerOffset.toString(16)} exceeds binary size (${binary.size})."
            )
        }

        val explicitImgOffset = ByteOperations.readUInt32(binary, hdrOffInt + 0x00)
        if (explicitImgOffset != 0u) {
            imgOffset = explicitImgOffset
        } else if (headerType == QualcommPartitionHeaderType.Short) {
            imgOffset += 0x28u
        } else {
            imgOffset += 0x50u
        }
        imageOffset = imgOffset

        imageAddress = ByteOperations.readUInt32(binary, hdrOffInt + 0x04)
        imageSize = ByteOperations.readUInt32(binary, hdrOffInt + 0x08)
        codeSize = ByteOperations.readUInt32(binary, hdrOffInt + 0x0C)
        signatureAddress = ByteOperations.readUInt32(binary, hdrOffInt + 0x10)
        signatureSize = ByteOperations.readUInt32(binary, hdrOffInt + 0x14)
        signatureOffset = signatureAddress - imageAddress + imageOffset
        certificatesAddress = ByteOperations.readUInt32(binary, hdrOffInt + 0x18)
        certificatesSize = ByteOperations.readUInt32(binary, hdrOffInt + 0x1C)
        certificatesOffset = certificatesAddress - imageAddress + imageOffset

        // Scan for contiguous DER X.509 certificate chain (`0x30 0x82 <len_be> 0x30 0x82`)
        val signatures = mutableListOf<ByteArray>()
        var lastOffset = 0
        var i = 0
        while (i < binary.size - 6) {
            val offset0 = (binary[i].toInt() and 0xFF) or ((binary[i + 1].toInt() and 0xFF) shl 8)
            val offset1 = (((binary[i + 2].toInt() and 0xFF) shl 8) or (binary[i + 3].toInt() and 0xFF)).toShort().toInt()
            val offset2 = (binary[i + 4].toInt() and 0xFF) or ((binary[i + 5].toInt() and 0xFF) shl 8)

            if (offset0 == 0x8230 && offset1 >= 0 && offset2 == 0x8230) {
                val certificateSize = offset1 + 4 // DER TLV header size is 4
                val isPartOfChain = lastOffset == 0 || lastOffset == i
                if (!isPartOfChain) {
                    break
                }
                if (i + certificateSize > binary.size) {
                    break
                }
                lastOffset = i + certificateSize
                signatures.add(binary.copyOfRange(i, i + certificateSize))
            }
            i++
        }

        rootKeyHash = if (signatures.isNotEmpty()) {
            MessageDigest.getInstance("SHA-256").digest(signatures.last())
        } else {
            null
        }

        isV1ArmprgLoader = ByteOperations.findUnicode(binary, "QHSUSB_ARMPRG") != null
        isV2BulkLoader = ByteOperations.findUnicode(binary, "QHSUSB__BULK") != null
    }
}

/**
 * Evaluation result for a user-picked loader/programmer file compared against the phone's Root Key Hash.
 */
enum class LoaderMatchStatus {
    MATCH,
    MATCH_ENGINEERING_BLANK_RKH,
    NO_MATCH,
    PARSE_ERROR
}

data class LoaderEvaluation(
    val displayName: String,
    val uriString: String,
    val fileSizeBytes: Long,
    val parsedFromHex: Boolean,
    val extractedRkhHex: String?,
    val isV1ArmprgLoader: Boolean,
    val isV2BulkLoader: Boolean,
    val matchStatus: LoaderMatchStatus,
    val detail: String,
    val partition: QualcommPartition? = null
)

/**
 * Ported from `QualcommLoader.cs` (`WPinternals.QualcommLoaders`).
 */
object QualcommLoaders {

    /** Maximum loader file size evaluated in `QualcommLoaders.GetPossibleLoadersForRootKeyHash` (`0x80000` = 512 KiB). */
    const val MAX_LOADER_FILE_SIZE: Long = 0x80000L

    /**
     * Original C#: `QualcommLoaders.ParseAsHexFile(string FilePath)` in `QualcommLoader.cs`.
     *
     * Parses Intel HEX lines starting with `:`, verifies byte count `(LineBytes[0] + 5 == LineBytes.Length)`,
     * and concatenates data records (`LineBytes[3] == 0`). Returns `null` if not a valid Intel HEX file.
     */
    fun parseAsHexFile(inputStream: InputStream): ByteArray? {
        return try {
            val out = ByteArrayOutputStream()
            BufferedReader(InputStreamReader(inputStream, StandardCharsets.US_ASCII)).use { reader ->
                var sawRecord = false
                while (true) {
                    val rawLine = reader.readLine() ?: break
                    val line = rawLine.trimEnd('\r', '\n')
                    if (line.isEmpty()) continue
                    if (line[0] != ':') {
                        return null
                    }
                    val lineBytes = HexConverter.convertStringToHex(line.substring(1))
                    if (lineBytes.size < 5) return null
                    val dataLen = lineBytes[0].toInt() and 0xFF
                    if (dataLen + 5 != lineBytes.size) {
                        return null
                    }
                    sawRecord = true
                    if (lineBytes[3] == 0.toByte()) {
                        out.write(lineBytes, 4, dataLen)
                    }
                }
                if (!sawRecord) null else out.toByteArray()
            }
        } catch (ex: Exception) {
            AppLogger.logException(ex, "QualcommLoaders.parseAsHexFile (not HEX or invalid)")
            null
        }
    }

    /**
     * Original C#: `QualcommLoaders.GetPossibleLoadersForRootKeyHash(string Path, byte[] RootKeyHash)`
     * in `QualcommLoader.cs` — adapted to evaluate a single SAF-picked file (hex or raw binary)
     * and return explicit `MATCH` / `NO MATCH` diagnostics for the EMERGENCY PROBE UI.
     */
    fun evaluateLoaderBytes(
        displayName: String,
        uriString: String,
        rawFileBytes: ByteArray,
        phoneRootKeyHash: ByteArray?,
        requireV1Armprg: Boolean = false
    ): LoaderEvaluation {
        if (rawFileBytes.size.toLong() > MAX_LOADER_FILE_SIZE) {
            return LoaderEvaluation(
                displayName = displayName,
                uriString = uriString,
                fileSizeBytes = rawFileBytes.size.toLong(),
                parsedFromHex = false,
                extractedRkhHex = null,
                isV1ArmprgLoader = false,
                isV2BulkLoader = false,
                matchStatus = LoaderMatchStatus.PARSE_ERROR,
                detail = "File exceeds 0x80000 (512 KiB) loader limit (${rawFileBytes.size} bytes)."
            )
        }

        return try {
            val hexBinary = parseAsHexFile(rawFileBytes.inputStream())
            val parsedFromHex = hexBinary != null
            val partition = QualcommPartition(hexBinary ?: rawFileBytes, sourceName = displayName)
            val loaderRkh = partition.rootKeyHash
            val loaderRkhHex = loaderRkh?.let { HexConverter.convertHexToString(it, "") }

            val phoneRkhIsBlank = phoneRootKeyHash == null || phoneRootKeyHash.all { it == 0.toByte() }
            val rkhEqual = !phoneRkhIsBlank && loaderRkh != null && loaderRkh.contentEquals(phoneRootKeyHash)

            val loaderKind = when {
                partition.isV1ArmprgLoader -> "V1 QHSUSB_ARMPRG"
                partition.isV2BulkLoader -> "V2 QHSUSB__BULK"
                else -> "Qualcomm binary/ELF"
            }

            val status = when {
                requireV1Armprg && !partition.isV1ArmprgLoader -> LoaderMatchStatus.NO_MATCH
                phoneRkhIsBlank -> LoaderMatchStatus.MATCH_ENGINEERING_BLANK_RKH
                rkhEqual -> LoaderMatchStatus.MATCH
                else -> LoaderMatchStatus.NO_MATCH
            }

            val detail = when (status) {
                LoaderMatchStatus.MATCH -> "$loaderKind — RKH matches device"
                LoaderMatchStatus.MATCH_ENGINEERING_BLANK_RKH -> "$loaderKind — blank/engineering device RKH (checks bypassed)"
                LoaderMatchStatus.NO_MATCH -> {
                    if (requireV1Armprg && !partition.isV1ArmprgLoader) {
                        "$loaderKind — not a V1 QHSUSB_ARMPRG loader"
                    } else if (loaderRkhHex == null) {
                        "$loaderKind — no DER certificate chain / RKH found"
                    } else {
                        "$loaderKind — RKH mismatch"
                    }
                }
                LoaderMatchStatus.PARSE_ERROR -> "Parse error"
            }

            LoaderEvaluation(
                displayName = displayName,
                uriString = uriString,
                fileSizeBytes = rawFileBytes.size.toLong(),
                parsedFromHex = parsedFromHex,
                extractedRkhHex = loaderRkhHex,
                isV1ArmprgLoader = partition.isV1ArmprgLoader,
                isV2BulkLoader = partition.isV2BulkLoader,
                matchStatus = status,
                detail = detail,
                partition = partition
            )
        } catch (ex: Exception) {
            LoaderEvaluation(
                displayName = displayName,
                uriString = uriString,
                fileSizeBytes = rawFileBytes.size.toLong(),
                parsedFromHex = false,
                extractedRkhHex = null,
                isV1ArmprgLoader = false,
                isV2BulkLoader = false,
                matchStatus = LoaderMatchStatus.PARSE_ERROR,
                detail = "Parse error: ${ex.message ?: ex.javaClass.simpleName}"
            )
        }
    }

    /**
     * Original C#: `QualcommLoaders.GetPossibleLoadersForRootKeyHash` filter for Path A (V1 `QHSUSB_ARMPRG`).
     */
    fun filterV1LoadersForRootKeyHash(
        evaluations: List<LoaderEvaluation>,
        phoneRootKeyHash: ByteArray?
    ): List<QualcommPartition> {
        val phoneRkhIsBlank = phoneRootKeyHash == null || phoneRootKeyHash.all { it == 0.toByte() }
        return evaluations.mapNotNull { eval ->
            val p = eval.partition ?: return@mapNotNull null
            if (!p.isV1ArmprgLoader) return@mapNotNull null
            if (phoneRkhIsBlank) {
                p
            } else if (p.rootKeyHash != null && p.rootKeyHash.contentEquals(phoneRootKeyHash)) {
                p
            } else {
                null
            }
        }
    }
}

/**
 * Ported from `EmergencyFileEntry.cs` (`WPinternals.Config.EmergencyFileEntry`).
 *
 * Adapted from desktop file paths to Android SAF document URIs (`programmerUri`, `payloadUri`),
 * with zero hard-coded phone models.
 */
data class EmergencyFileEntry(
    val type: String? = null,
    val rkh: ByteArray? = null,
    val programmerUri: String? = null,
    val programmerName: String? = null,
    val payloadUri: String? = null,
    val payloadName: String? = null
) {
    /**
     * Original C#: `EmergencyFileEntry.RKHAsString`
     */
    val rkhAsString: String?
        get() = rkh?.let { HexConverter.convertHexToString(it, "") }

    /**
     * Original C#: `EmergencyFileEntry.ProgrammerExists()`
     */
    fun hasProgrammer(): Boolean = !programmerUri.isNullOrBlank()

    /**
     * Original C#: `EmergencyFileEntry.PayloadExists()`
     */
    fun hasPayload(): Boolean = !payloadUri.isNullOrBlank()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EmergencyFileEntry) return false
        return type == other.type &&
            (rkh?.contentEquals(other.rkh ?: return false) ?: (other.rkh == null)) &&
            programmerUri == other.programmerUri &&
            payloadUri == other.payloadUri
    }

    override fun hashCode(): Int {
        var result = type?.hashCode() ?: 0
        result = 31 * result + (rkh?.contentHashCode() ?: 0)
        result = 31 * result + (programmerUri?.hashCode() ?: 0)
        result = 31 * result + (payloadUri?.hashCode() ?: 0)
        return result
    }
}
