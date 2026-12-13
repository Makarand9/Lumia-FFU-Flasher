package com.example.mtp

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/**
 * Pure-Kotlin Microsoft Cabinet (`.cab` / `MSCF`) reader designed for decoding
 * Windows Phone `DeviceLog.cab` returned by MTP opcode `0x9410` (`getdulogs`).
 *
 * Supports both:
 * - Compression method `0` (`NONE` / uncompressed)
 * - Compression method `1` (`MSZIP` — 2-byte `'C','K'` signature + raw RFC 1951 DEFLATE
 *   with 32 KiB sliding dictionary preservation across consecutive `CFDATA` blocks in a folder)
 */
object CabReader {

    private const val CFHEADER_MAGIC_M = 0x4D.toByte()
    private const val CFHEADER_MAGIC_S = 0x53.toByte()
    private const val CFHEADER_MAGIC_C = 0x43.toByte()
    private const val CFHEADER_MAGIC_F = 0x46.toByte()

    private const val FLAG_PREV_CABINET = 0x0001
    private const val FLAG_NEXT_CABINET = 0x0002
    private const val FLAG_RESERVE_PRESENT = 0x0004

    const val COMPRESS_NONE = 0x0000
    const val COMPRESS_MSZIP = 0x0001
    private const val COMPRESS_MASK = 0x000F
    private const val MAX_MSZIP_BLOCK_UNCOMP = 32_768

    data class CabFolderEntry(
        val index: Int,
        val coffCabStart: Long,
        val cCFData: Int,
        val typeCompress: Int
    ) {
        val compressionMethod: Int get() = typeCompress and COMPRESS_MASK
    }

    data class CabFileEntry(
        val name: String,
        val sizeBytes: Long,
        val folderOffset: Long,
        val folderIndex: Int,
        val attributes: Int
    )

    data class CabIndex(
        val cabinetSize: Long,
        val cbCFDataReserve: Int,
        val folders: List<CabFolderEntry>,
        val files: List<CabFileEntry>
    )

    /**
     * Parses `CFHEADER`, `CFFOLDER[]`, and `CFFILE[]` entries from a `.cab` file.
     */
    fun parseIndex(cabFile: File): CabIndex {
        if (!cabFile.exists() || !cabFile.isFile) {
            throw IOException("CAB file does not exist: ${cabFile.absolutePath}")
        }
        RandomAccessFile(cabFile, "r").use { raf ->
            val fileLen = raf.length()
            if (fileLen < 36L) {
                throw IOException("CAB file too small ($fileLen bytes).")
            }

            val hdr = ByteArray(36)
            raf.readFully(hdr)
            if (hdr[0] != CFHEADER_MAGIC_M || hdr[1] != CFHEADER_MAGIC_S ||
                hdr[2] != CFHEADER_MAGIC_C || hdr[3] != CFHEADER_MAGIC_F
            ) {
                throw IOException("Invalid CAB signature (expected MSCF).")
            }

            val cbCabinet = readU32LE(hdr, 8)
            val coffFiles = readU32LE(hdr, 16)
            val cFolders = readU16LE(hdr, 26)
            val cFiles = readU16LE(hdr, 28)
            val flags = readU16LE(hdr, 30)

            var cbCFFolderReserve = 0
            var cbCFDataReserve = 0
            if ((flags and FLAG_RESERVE_PRESENT) != 0) {
                val resHdr = ByteArray(4)
                raf.readFully(resHdr)
                val cbCFHeaderReserve = readU16LE(resHdr, 0)
                cbCFFolderReserve = resHdr[2].toInt() and 0xFF
                cbCFDataReserve = resHdr[3].toInt() and 0xFF
                if (cbCFHeaderReserve > 0) {
                    raf.skipBytes(cbCFHeaderReserve)
                }
            }
            if ((flags and FLAG_PREV_CABINET) != 0) {
                readNullTerminatedBytes(raf) // szCabinetPrev
                readNullTerminatedBytes(raf) // szDiskPrev
            }
            if ((flags and FLAG_NEXT_CABINET) != 0) {
                readNullTerminatedBytes(raf) // szCabinetNext
                readNullTerminatedBytes(raf) // szDiskNext
            }

            val folders = ArrayList<CabFolderEntry>(cFolders)
            val folderBuf = ByteArray(8)
            for (i in 0 until cFolders) {
                raf.readFully(folderBuf)
                val coffCabStart = readU32LE(folderBuf, 0)
                val cCFData = readU16LE(folderBuf, 4)
                val typeCompress = readU16LE(folderBuf, 6)
                if (cbCFFolderReserve > 0) {
                    raf.skipBytes(cbCFFolderReserve)
                }
                folders.add(CabFolderEntry(i, coffCabStart, cCFData, typeCompress))
            }

            if (coffFiles > fileLen) {
                throw IOException("CAB coffFiles ($coffFiles) exceeds file size ($fileLen).")
            }
            raf.seek(coffFiles)

            val files = ArrayList<CabFileEntry>(cFiles)
            val fileBuf = ByteArray(16)
            for (i in 0 until cFiles) {
                raf.readFully(fileBuf)
                val cbFile = readU32LE(fileBuf, 0)
                val uoffFolderStart = readU32LE(fileBuf, 4)
                val iFolder = readU16LE(fileBuf, 8)
                val attribs = readU16LE(fileBuf, 14)
                val nameBytes = readNullTerminatedBytes(raf)
                val charset = if ((attribs and 0x80) != 0) StandardCharsets.UTF_8 else StandardCharsets.ISO_8859_1
                val fileName = String(nameBytes, charset)
                files.add(
                    CabFileEntry(
                        name = fileName,
                        sizeBytes = cbFile,
                        folderOffset = uoffFolderStart,
                        folderIndex = iFolder,
                        attributes = attribs
                    )
                )
            }

            return CabIndex(
                cabinetSize = cbCabinet,
                cbCFDataReserve = cbCFDataReserve,
                folders = folders,
                files = files
            )
        }
    }

    /**
     * Lists all filenames contained in the `.cab` archive.
     */
    fun listFiles(cabFile: File): List<String> = parseIndex(cabFile).files.map { it.name }

    /**
     * Extracts a single file from [cabFile] matching [targetFileName] (case-insensitive match
     * on either full entry path or base filename after `/` or `\`).
     * Returns `null` if no matching entry exists in the CAB.
     */
    fun extractFile(cabFile: File, targetFileName: String): ByteArray? {
        val index = parseIndex(cabFile)
        val normalizedTarget = targetFileName.trim().lowercase()
        val entry = index.files.firstOrNull { file ->
            val fullLower = file.name.trim().lowercase()
            val baseLower = fullLower.substringAfterLast('\\').substringAfterLast('/')
            fullLower == normalizedTarget || baseLower == normalizedTarget
        } ?: return null

        return extractEntry(cabFile, index, entry)
    }

    /**
     * Extracts the first file matching [predicate] from [cabFile], returning `Pair(entryName, bytes)`.
     */
    fun extractFirstMatching(cabFile: File, predicate: (String) -> Boolean): Pair<String, ByteArray>? {
        val index = parseIndex(cabFile)
        val entry = index.files.firstOrNull { predicate(it.name) } ?: return null
        return entry.name to extractEntry(cabFile, index, entry)
    }

    private fun extractEntry(cabFile: File, index: CabIndex, entry: CabFileEntry): ByteArray {
        if (entry.folderIndex !in index.folders.indices) {
            throw IOException(
                "CAB entry '${entry.name}' references unsupported/split folder index ${entry.folderIndex}."
            )
        }
        val folder = index.folders[entry.folderIndex]
        val method = folder.compressionMethod
        if (method != COMPRESS_NONE && method != COMPRESS_MSZIP) {
            throw IOException(
                "Unsupported CAB compression method $method for '${entry.name}' (only NONE=0 and MSZIP=1 supported)."
            )
        }

        val targetStart = entry.folderOffset
        val targetEnd = entry.folderOffset + entry.sizeBytes
        val out = ByteArrayOutputStream(entry.sizeBytes.coerceAtMost(4L * 1024L * 1024L).toInt())

        RandomAccessFile(cabFile, "r").use { raf ->
            raf.seek(folder.coffCabStart)
            val dataHdr = ByteArray(8)
            var currentFolderPos = 0L
            var prevUncompressedBlock: ByteArray? = null

            for (blockIdx in 0 until folder.cCFData) {
                if (currentFolderPos >= targetEnd) break

                raf.readFully(dataHdr)
                val cbData = readU16LE(dataHdr, 4)
                val cbUncomp = readU16LE(dataHdr, 6)
                if (index.cbCFDataReserve > 0) {
                    raf.skipBytes(index.cbCFDataReserve)
                }

                val compressedPayload = ByteArray(cbData)
                raf.readFully(compressedPayload)

                val uncompressedBlock: ByteArray = when (method) {
                    COMPRESS_NONE -> {
                        if (cbUncomp in 0..compressedPayload.size) {
                            compressedPayload.copyOf(cbUncomp)
                        } else {
                            compressedPayload
                        }
                    }

                    COMPRESS_MSZIP -> {
                        val decoded = decompressMsZipBlock(
                            compressedPayload = compressedPayload,
                            expectedUncompSize = cbUncomp,
                            previousBlockDict = prevUncompressedBlock,
                            blockIndex = blockIdx
                        )
                        prevUncompressedBlock = decoded
                        decoded
                    }

                    else -> throw IOException("Unsupported compression method $method")
                }

                val blockStart = currentFolderPos
                val blockEnd = blockStart + uncompressedBlock.size
                if (blockEnd > targetStart && blockStart < targetEnd) {
                    val sliceStart = (targetStart - blockStart).coerceAtLeast(0L).toInt()
                    val sliceEnd = (targetEnd - blockStart).coerceAtMost(uncompressedBlock.size.toLong()).toInt()
                    if (sliceEnd > sliceStart) {
                        out.write(uncompressedBlock, sliceStart, sliceEnd - sliceStart)
                    }
                }
                currentFolderPos = blockEnd
            }
        }

        return out.toByteArray()
    }

    /**
     * Decodes a single MSZIP `CFDATA` block (`'C','K'` + raw RFC 1951 DEFLATE) with optional
     * 32 KiB sliding dictionary carried over from the immediately preceding block in the folder.
     */
    internal fun decompressMsZipBlock(
        compressedPayload: ByteArray,
        expectedUncompSize: Int,
        previousBlockDict: ByteArray?,
        blockIndex: Int
    ): ByteArray {
        if (compressedPayload.size < 2 ||
            compressedPayload[0] != 0x43.toByte() || // 'C'
            compressedPayload[1] != 0x4B.toByte()    // 'K'
        ) {
            throw IOException(
                "Invalid MSZIP block #$blockIndex header (expected 'CK', got " +
                    "${compressedPayload.take(2).joinToString(" ") { "%02X".format(it) }})."
            )
        }

        // Java Inflater(nowrap=true) requires an extra dummy byte at the end of raw DEFLATE input
        val deflateLen = compressedPayload.size - 2
        val paddedInput = ByteArray(deflateLen + 1)
        System.arraycopy(compressedPayload, 2, paddedInput, 0, deflateLen)
        paddedInput[deflateLen] = 0

        val inflater = Inflater(true)
        try {
            if (previousBlockDict != null && previousBlockDict.isNotEmpty()) {
                val dictStart = (previousBlockDict.size - MAX_MSZIP_BLOCK_UNCOMP).coerceAtLeast(0)
                inflater.setDictionary(previousBlockDict, dictStart, previousBlockDict.size - dictStart)
            }
            inflater.setInput(paddedInput, 0, paddedInput.size)

            val targetSize = expectedUncompSize.coerceAtLeast(0).coerceAtMost(MAX_MSZIP_BLOCK_UNCOMP * 2)
            val result = ByteArrayOutputStream(if (targetSize > 0) targetSize else 4096)
            val tmp = ByteArray(8192)
            while (!inflater.finished()) {
                val count = inflater.inflate(tmp)
                if (count > 0) {
                    result.write(tmp, 0, count)
                } else {
                    if (inflater.needsInput() || inflater.needsDictionary()) {
                        break
                    }
                }
            }
            return result.toByteArray()
        } catch (ex: DataFormatException) {
            throw IOException("MSZIP inflate failed at block #$blockIndex: ${ex.message}", ex)
        } finally {
            inflater.end()
        }
    }

    /**
     * Returns the base filename of a CAB entry after stripping any `/` or `\` folder prefix.
     */
    fun baseFileName(entryName: String): String {
        return entryName.trim().substringAfterLast('\\').substringAfterLast('/')
    }

    /**
     * Finds and extracts the Windows Phone installed-packages file from `DeviceLog.cab`,
     * matching case-insensitively by base filename (stripping any `/` or `\` folder prefix):
     * 1. `installedpackages.csv` (primary Windows Phone `getdulogs` output)
     * 2. `installedpackages.txt` (fallback)
     *
     * Returns `Pair(entryName, rawBytes)` or `null` if neither file exists in [cabFile].
     */
    fun extractInstalledPackagesFile(cabFile: File): Pair<String, ByteArray>? {
        val index = parseIndex(cabFile)
        val entry = index.files.firstOrNull { baseFileName(it.name).equals("installedpackages.csv", ignoreCase = true) }
            ?: index.files.firstOrNull { baseFileName(it.name).equals("installedpackages.txt", ignoreCase = true) }
            ?: return null
        return entry.name to extractEntry(cabFile, index, entry)
    }

    /**
     * Smartly decodes Windows Phone text/CSV files (`InstalledPackages.csv` / `InstalledPackages.txt`)
     * handling UTF-8 BOM, UTF-16LE/BE BOM, BOM-less UTF-16LE, or plain UTF-8/ASCII.
     */
    fun decodeTextSmart(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()
        ) {
            return String(bytes, 3, bytes.size - 3, StandardCharsets.UTF_8)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16LE)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16BE)
        }
        // Heuristic for BOM-less UTF-16LE (common on Windows Phone logs)
        val sampleLen = minOf(bytes.size, 256)
        if (sampleLen >= 8) {
            var oddNulls = 0
            var pairs = 0
            var i = 1
            while (i < sampleLen) {
                pairs++
                if (bytes[i] == 0.toByte()) oddNulls++
                i += 2
            }
            if (pairs > 0 && oddNulls * 100 / pairs >= 60) {
                return String(bytes, StandardCharsets.UTF_16LE)
            }
        }
        return String(bytes, StandardCharsets.UTF_8)
    }

    /**
     * Dispatches package list parsing based on the extracted filename:
     * - `.csv` -> [parseInstalledPackagesCsv]
     * - `.txt` (or other) -> [parseInstalledPackagesColumn1]
     */
    fun parseInstalledPackages(text: String, fileName: String): List<String> {
        return if (baseFileName(fileName).endsWith(".csv", ignoreCase = true)) {
            parseInstalledPackagesCsv(text)
        } else {
            parseInstalledPackagesColumn1(text)
        }
    }

    /**
     * Parses Windows Phone `InstalledPackages.csv`:
     * - Strips UTF-8 BOM (`\uFEFF`), trims whitespace and surrounding quotes on every cell.
     * - Skips empty lines, comment/divider lines, and CSV header rows (e.g. `Owner,PackageName` or `Name`).
     * - Extracts the package name column from comma-separated rows (typically column 2, or the
     *   header-identified package column, or whichever column holds the dot-separated package identity).
     */
    fun parseInstalledPackagesCsv(text: String): List<String> {
        val results = LinkedHashSet<String>()
        val normalizedText = text.trimStart('\uFEFF')
        var detectedPackageColIndex: Int? = null

        val headerKeywords = setOf(
            "owner", "packagename", "package", "packageidentity", "name",
            "version", "partition", "component", "subcomponent", "release",
            "build", "cpu", "architecture", "installedpackages", "installed", "total"
        )
        val packageHeaderTokens = setOf("packagename", "package", "packageidentity", "name")

        for (rawLine in normalizedText.lineSequence()) {
            val line = rawLine.trim().trimStart('\uFEFF')
            if (line.isEmpty()) continue
            if (line.startsWith("#") || line.startsWith("//") || line.startsWith("---") || line.startsWith("===")) {
                continue
            }

            val cells = splitCsvLine(line).map { cell ->
                cell.trim().trimStart('\uFEFF').trim('"', '\'').trim()
            }
            if (cells.all { it.isEmpty() }) continue

            val hasAnyPackageIdentity = cells.any { isDotPackageIdentity(it) || isUnderscorePackageIdentity(it) }
            val lowerCells = cells.map { it.lowercase() }

            // Skip CSV header rows (e.g. "Owner,PackageName,..." or "Name,Version,...")
            if (!hasAnyPackageIdentity) {
                val matchingPkgHeaderIdx = lowerCells.indexOfFirst { it in packageHeaderTokens }
                val isHeaderRow = matchingPkgHeaderIdx >= 0 ||
                    lowerCells.any { it in headerKeywords }
                if (isHeaderRow) {
                    if (matchingPkgHeaderIdx >= 0 && detectedPackageColIndex == null) {
                        detectedPackageColIndex = matchingPkgHeaderIdx
                    }
                    continue
                }
            }

            val candidate: String? = selectCsvPackageColumn(cells, detectedPackageColIndex)
            if (candidate != null) {
                val cleaned = candidate.trim('"', '\'', ' ', '\t').trimEnd(':', ',', ';')
                if (cleaned.length >= 4 && !isNumericVersion(cleaned) && cleaned.lowercase() !in headerKeywords) {
                    results.add(cleaned)
                }
            }
        }
        return results.toList()
    }

    private fun selectCsvPackageColumn(cells: List<String>, detectedPackageColIndex: Int?): String? {
        if (cells.isEmpty()) return null
        if (cells.size == 1) {
            val only = cells[0]
            return if (isDotPackageIdentity(only) || isUnderscorePackageIdentity(only)) only else null
        }

        // 1. If header told us the exact PackageName column and it contains a valid identity, prefer it
        if (detectedPackageColIndex != null && detectedPackageColIndex in cells.indices) {
            val hdrCell = cells[detectedPackageColIndex]
            if (isDotPackageIdentity(hdrCell) || isUnderscorePackageIdentity(hdrCell)) {
                return hdrCell
            }
        }

        // 2. Typical WP getdulogs CSV layout: column 2 (index 1), e.g. Owner,PackageName,...
        if (cells.size > 1 && isDotPackageIdentity(cells[1])) {
            return cells[1]
        }

        // 3. Otherwise whichever column contains the dot-separated package identity
        cells.firstOrNull { isDotPackageIdentity(it) }?.let { return it }

        // 4. Fallback for underscore-only package names (e.g. MS_CommsEnhancementGlobal): prefer column 2, then any
        if (cells.size > 1 && isUnderscorePackageIdentity(cells[1])) {
            return cells[1]
        }
        cells.firstOrNull { isUnderscorePackageIdentity(it) }?.let { return it }

        return null
    }

    private fun splitCsvLine(line: String): List<String> {
        val cells = ArrayList<String>(4)
        val current = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            when {
                ch == '"' -> {
                    if (inQuotes && i + 1 < line.length && line[i + 1] == '"') {
                        current.append('"')
                        i++
                    } else {
                        inQuotes = !inQuotes
                    }
                }
                ch == ',' && !inQuotes -> {
                    cells.add(current.toString())
                    current.setLength(0)
                }
                else -> current.append(ch)
            }
            i++
        }
        cells.add(current.toString())
        return cells
    }

    private val versionRegex = Regex("^\\d+(\\.\\d+)+$")

    private fun isNumericVersion(value: String): Boolean = versionRegex.matches(value)

    private fun isDotPackageIdentity(value: String): Boolean {
        if (value.length < 4 || !value.contains('.')) return false
        if (isNumericVersion(value)) return false
        if (value.any { it.isWhitespace() }) return false
        return value.any { it.isLetter() }
    }

    private fun isUnderscorePackageIdentity(value: String): Boolean {
        if (value.length < 4 || !value.contains('_')) return false
        if (isNumericVersion(value)) return false
        if (value.any { it.isWhitespace() }) return false
        return value.any { it.isLetter() }
    }

    /**
     * Parses column 1 package names from Windows Phone `InstalledPackages.txt`
     * (handles tab, comma, semicolon, pipe, or whitespace-delimited columns, skips
     * header/divider lines, and returns unique package names preserving order).
     */
    fun parseInstalledPackagesColumn1(text: String): List<String> {
        val results = LinkedHashSet<String>()
        val splitRegex = Regex("[\\t,;|\\s]+")

        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim().trimStart('\uFEFF')
            if (line.isEmpty()) continue
            if (line.startsWith("#") || line.startsWith("//") || line.startsWith("---") || line.startsWith("===")) {
                continue
            }

            // Take column 1 before tab/comma/semicolon/pipe/whitespace or ` : `
            val col1 = line.substringBefore(" : ").split(splitRegex).firstOrNull()?.trim()?.trim('"', '\'').orEmpty()
            if (col1.length < 4) continue

            val lower = col1.lowercase()
            if (lower == "packagename" || lower == "package" || lower == "name" ||
                lower == "installedpackages" || lower == "installed" || lower == "version" ||
                lower == "partition" || lower == "total" || lower == "owner"
            ) {
                continue
            }

            // Valid Windows Phone package identifiers contain dots or underscores (e.g., Microsoft.MainOS.Production)
            if (col1.contains('.') || col1.contains('_')) {
                val cleaned = col1.trimEnd(':', ',', ';')
                if (cleaned.length >= 4) {
                    results.add(cleaned)
                }
            }
        }
        return results.toList()
    }

    private fun readNullTerminatedBytes(raf: RandomAccessFile): ByteArray {
        val baos = ByteArrayOutputStream(32)
        while (true) {
            val b = raf.read()
            if (b <= 0) break
            baos.write(b)
        }
        return baos.toByteArray()
    }

    private fun readU16LE(buf: ByteArray, offset: Int): Int {
        return (buf[offset].toInt() and 0xFF) or
            ((buf[offset + 1].toInt() and 0xFF) shl 8)
    }

    private fun readU32LE(buf: ByteArray, offset: Int): Long {
        return (buf[offset].toLong() and 0xFFL) or
            ((buf[offset + 1].toLong() and 0xFFL) shl 8) or
            ((buf[offset + 2].toLong() and 0xFFL) shl 16) or
            ((buf[offset + 3].toLong() and 0xFFL) shl 24)
    }
}
