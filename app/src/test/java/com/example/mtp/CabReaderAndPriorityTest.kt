package com.example.mtp

import com.example.protocol.FfuFlasher
import com.example.usb.UsbDeviceSummary
import com.example.usb.UsbInterfaceSummary
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.zip.Deflater
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CabReaderAndPriorityTest {

    @Test
    fun cabReader_decodesUncompressedAndMszipInstalledPackagesTxt() {
        val sampleText = buildString {
            appendLine("PackageName\tVersion\tPartition")
            appendLine("Microsoft.MainOS.Production\t10.0.10586.107\tMainOS")
            appendLine("Microsoft.Phone.Res_768x1280\t10.0.10586.107\tMainOS")
            appendLine("Microsoft.MainOS.Production_Lang_en-US\t10.0.10586.107\tMainOS")
            appendLine("Nokia.SOC8960.Platform\t10.0.10586.107\tMainOS")
        }
        val utf8Bytes = sampleText.toByteArray(StandardCharsets.UTF_8)
        val utf16LeWithBom = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
            sampleText.toByteArray(StandardCharsets.UTF_16LE)

        val tempDir = Files.createTempDirectory("cab_reader_test").toFile()
        try {
            // 1. Uncompressed CAB (compression method 0)
            val noneCab = File(tempDir, "none.cab")
            noneCab.writeBytes(buildSyntheticCab("InstalledPackages.txt", utf8Bytes, mszip = false))
            val extractedNone = CabReader.extractFile(noneCab, "installedpackages.txt")
            assertNotNull(extractedNone)
            assertEquals(sampleText, CabReader.decodeTextSmart(extractedNone!!))

            // 2. MSZIP CAB (compression method 1 with 'CK' + raw DEFLATE + UTF-16LE payload)
            val mszipCab = File(tempDir, "mszip.cab")
            mszipCab.writeBytes(buildSyntheticCab("logs\\InstalledPackages.txt", utf16LeWithBom, mszip = true))
            val extractedMszip = CabReader.extractFile(mszipCab, "InstalledPackages.txt")
            assertNotNull(extractedMszip)
            val decoded = CabReader.decodeTextSmart(extractedMszip!!)
            assertEquals(sampleText, decoded)

            val parsedCols = CabReader.parseInstalledPackagesColumn1(decoded)
            assertEquals(
                listOf(
                    "Microsoft.MainOS.Production",
                    "Microsoft.Phone.Res_768x1280",
                    "Microsoft.MainOS.Production_Lang_en-US",
                    "Nokia.SOC8960.Platform"
                ),
                parsedCols
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun getDuLogs0x9410_streamsCabAndParsesInstalledPackages() {
        val sampleText = """
            PackageName Version
            Microsoft.MainOS.Production 10.0.10586.107
            Microsoft.Phone.Res_768x1280 10.0.10586.107
            Microsoft.MainOS.Production_Lang_en-US 10.0.10586.107
        """.trimIndent()
        val cabBytes = buildSyntheticCab(
            fileName = "InstalledPackages.txt",
            content = sampleText.toByteArray(StandardCharsets.UTF_8),
            mszip = true
        )

        val fakeTransport = FakeDuLogsMtpTransport(cabBytes)
        val tempDir = Files.createTempDirectory("getdulogs_test").toFile()
        val logs = mutableListOf<String>()
        try {
            val updater = MtpDuUpdater()
            val result = updater.executeGetDuLogsOnTransport(fakeTransport, tempDir) { logs.add(it) }

            assertTrue("Expected getdulogs to succeed; logs=${logs.joinToString(" | ")}", result.succeeded)
            assertTrue("Expected opcode 0x9410 sent", fakeTransport.receivedGetDuLogsParam1 == 1)
            assertNotNull(result.deviceLogCabFile)
            assertTrue(result.deviceLogCabFile!!.exists())
            assertEquals(
                listOf(
                    "Microsoft.MainOS.Production",
                    "Microsoft.Phone.Res_768x1280",
                    "Microsoft.MainOS.Production_Lang_en-US"
                ),
                result.installedPackageNames
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun getDuLogs0x9410_prefersInstalledPackagesCsvAndParsesBomQuotedColumns() {
        val csvContent = buildString {
            append('\uFEFF')
            appendLine("\"Owner\",\"PackageName\",\"Partition\",\"Version\"")
            appendLine()
            appendLine("\"Microsoft\",\"Microsoft.MainOS.Production\",\"MainOS\",\"8.10.14219.341\"")
            appendLine("  Nokia , \"Nokia.SOC8960.Platform\" , MainOS , 8.10.14219.341 ")
            appendLine("Microsoft,Microsoft.Phone.Res_768x1280,MainOS,8.10.14219.341")
            appendLine("Microsoft,MS_CommsEnhancementGlobal,MainOS,8.10.14219.341")
            // Also verify dot-separated identity in another column when column order differs
            appendLine("8.10.14219.341,MainOS,Microsoft.MainOS.Production_Lang_en-US")
        }
        val cabBytes = buildSyntheticMultiFileCab(
            entries = listOf(
                "logs\\InstalledPackages.txt" to "PackageName\nFallback.Txt.ShouldNotBeChosen\n".toByteArray(StandardCharsets.UTF_8),
                "DeviceLogs/SubDir/INSTALLEDPACKAGES.CSV" to csvContent.toByteArray(StandardCharsets.UTF_8)
            ),
            mszip = true
        )

        val fakeTransport = FakeDuLogsMtpTransport(cabBytes)
        val tempDir = Files.createTempDirectory("getdulogs_csv_test").toFile()
        val logs = mutableListOf<String>()
        try {
            val updater = MtpDuUpdater()
            val result = updater.executeGetDuLogsOnTransport(fakeTransport, tempDir) { logs.add(it) }

            assertTrue("Expected CSV getdulogs to succeed; err=${result.errorMessage}", result.succeeded)
            assertEquals(
                listOf(
                    "Microsoft.MainOS.Production",
                    "Nokia.SOC8960.Platform",
                    "Microsoft.Phone.Res_768x1280",
                    "MS_CommsEnhancementGlobal",
                    "Microsoft.MainOS.Production_Lang_en-US"
                ),
                result.installedPackageNames
            )
            assertFalse(result.installedPackageNames.contains("Fallback.Txt.ShouldNotBeChosen"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun getDuLogs0x9410_whenNeitherFileFound_listsFirst10DecodedCsvTxtFilesInError() {
        val entries = (1..12).map { idx ->
            val ext = if (idx % 2 == 0) "csv" else "txt"
            "diag\\log_file_$idx.$ext" to "hello $idx".toByteArray(StandardCharsets.UTF_8)
        } + ("diag\\binary.bin" to byteArrayOf(1, 2, 3))

        val cabBytes = buildSyntheticMultiFileCab(entries = entries, mszip = false)
        val fakeTransport = FakeDuLogsMtpTransport(cabBytes)
        val tempDir = Files.createTempDirectory("getdulogs_missing_test").toFile()
        try {
            val updater = MtpDuUpdater()
            val result = updater.executeGetDuLogsOnTransport(fakeTransport, tempDir) {}

            assertFalse("Expected failure when neither InstalledPackages file exists", result.succeeded)
            val err = result.errorMessage.orEmpty()
            assertTrue("Error should mention log_file_1.txt: $err", err.contains("log_file_1.txt"))
            assertTrue("Error should mention log_file_10.csv: $err", err.contains("log_file_10.csv"))
            assertFalse("Error should cap preview at first 10 .csv/.txt files: $err", err.contains("log_file_11.txt"))
            assertFalse("Error should exclude binary.bin when .csv/.txt files exist: $err", err.contains("binary.bin"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun buildSyntheticMultiFileCab(
        entries: List<Pair<String, ByteArray>>,
        mszip: Boolean
    ): ByteArray {
        val combinedRaw = ByteArrayOutputStream()
        val offsets = mutableListOf<Int>()
        for ((_, data) in entries) {
            offsets.add(combinedRaw.size())
            combinedRaw.write(data)
        }
        val rawAll = combinedRaw.toByteArray()

        val blockPayload: ByteArray = if (!mszip) {
            rawAll
        } else {
            val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
            deflater.setInput(rawAll)
            deflater.finish()
            val out = ByteArrayOutputStream()
            out.write('C'.code)
            out.write('K'.code)
            val buf = ByteArray(4096)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                if (n > 0) out.write(buf, 0, n)
            }
            deflater.end()
            out.toByteArray()
        }

        val cfHeaderSize = 36
        val cfFolderSize = 8
        val cfFilesSection = ByteArrayOutputStream()
        entries.forEachIndexed { idx, (name, data) ->
            val nameBytes = name.toByteArray(StandardCharsets.UTF_8)
            writeU32LE(cfFilesSection, data.size)
            writeU32LE(cfFilesSection, offsets[idx])
            writeU16LE(cfFilesSection, 0) // iFolder
            writeU16LE(cfFilesSection, 0) // date
            writeU16LE(cfFilesSection, 0) // time
            writeU16LE(cfFilesSection, 0x80) // UTF-8
            cfFilesSection.write(nameBytes)
            cfFilesSection.write(0)
        }
        val cfFilesBytes = cfFilesSection.toByteArray()
        val coffFiles = cfHeaderSize + cfFolderSize
        val coffCabStart = coffFiles + cfFilesBytes.size
        val totalCabinetSize = coffCabStart + 8 + blockPayload.size

        val out = ByteArrayOutputStream(totalCabinetSize)
        out.write(byteArrayOf(0x4D, 0x53, 0x43, 0x46)) // "MSCF"
        writeU32LE(out, 0)
        writeU32LE(out, totalCabinetSize)
        writeU32LE(out, 0)
        writeU32LE(out, coffFiles)
        writeU32LE(out, 0)
        out.write(3)
        out.write(1)
        writeU16LE(out, 1) // cFolders
        writeU16LE(out, entries.size) // cFiles
        writeU16LE(out, 0)
        writeU16LE(out, 0)
        writeU16LE(out, 0)

        writeU32LE(out, coffCabStart)
        writeU16LE(out, 1) // cCFData
        writeU16LE(out, if (mszip) CabReader.COMPRESS_MSZIP else CabReader.COMPRESS_NONE)

        out.write(cfFilesBytes)

        writeU32LE(out, 0) // csum
        writeU16LE(out, blockPayload.size)
        writeU16LE(out, rawAll.size)
        out.write(blockPayload)

        return out.toByteArray()
    }

    @Test
    fun priority1_matchCabUrlsFromInstalledPackages_exactAndCoreManifests() {
        val rawLines = listOf(
            "http://download.windowsupdate.com/d/microsoft.mainos.production.cab",
            "http://download.windowsupdate.com/d/microsoft.mainos.production_lang_en-us.cab",
            "http://download.windowsupdate.com/d/microsoft.mainos.production_lang_fr-fr.cab",
            "http://download.windowsupdate.com/d/microsoft.phone.res_768x1280.cab",
            "http://download.windowsupdate.com/d/microsoft.phone.res_540x960.cab",
            "http://download.windowsupdate.com/d/microsoftphonefm.platformmanifest.cab",
            "http://download.windowsupdate.com/d/ms_commsenhancementglobal.cab",
            "http://download.windowsupdate.com/d/ms_commsmessagingglobal.cab",
            "http://download.windowsupdate.com/d/microsoft.mainos.production_prerelease_protected.cab"
        )
        val installed = listOf(
            "Microsoft.MainOS.Production",
            "Microsoft.MainOS.Production_Lang_en-US",
            "Microsoft.Phone.Res_768x1280"
        )

        val matched = CabPackDownloader.matchCabUrlsFromInstalledPackages(rawLines, installed)
        assertTrue(matched.any { it.endsWith("microsoft.mainos.production.cab") })
        assertTrue(matched.any { it.endsWith("microsoft.mainos.production_lang_en-us.cab") })
        assertTrue(matched.any { it.endsWith("microsoft.phone.res_768x1280.cab") })
        assertTrue(matched.any { it.contains("microsoftphonefm.platformmanifest") })
        assertTrue(matched.any { it.contains("ms_commsenhancementglobal") })
        assertTrue(matched.any { it.contains("ms_commsmessagingglobal") })
        assertFalse("Should NOT include fr-fr lang", matched.any { it.contains("fr-fr") })
        assertFalse("Should NOT include res_540x960", matched.any { it.contains("540x960") })
        assertFalse("Should NOT include prerelease_protected", matched.any { it.contains("prerelease_protected") })
    }

    @Test
    fun priority3_filterCabUrls_strictlyExcludesRes540x960AndPrereleaseProtected() {
        val rawLines = listOf(
            "http://cdn/microsoft.mainos.production.cab",
            "http://cdn/microsoft.phone.res_768x1280.cab",
            "http://cdn/microsoft.phone.res_540x960.cab",
            "http://cdn/microsoft.phone.res_480x854.cab",
            "http://cdn/microsoft.mainos.prerelease_protected.cab",
            "http://cdn/microsoftphonefm.platformmanifest.cab"
        )

        val filtered = CabPackDownloader.filterCabUrls(
            rawLines = rawLines,
            resolutionId = "768x1280",
            socId = "qc8960",
            selectedLanguages = setOf("en-us")
        )
        assertTrue(filtered.any { it.contains("mainos.production") })
        assertTrue(filtered.any { it.contains("res_768x1280") })
        assertTrue(filtered.any { it.contains("microsoftphonefm.platformmanifest") })
        assertFalse("res_540x960 must be strictly excluded", filtered.any { it.contains("res_540x960") })
        assertFalse("res_480x854 must be strictly excluded", filtered.any { it.contains("res_480x854") })
        assertFalse("prerelease_protected must be excluded by default", filtered.any { it.contains("prerelease_protected") })
    }

    @Test
    fun downloader_retriesTransientFailureAndSkips404InsteadOfAborting() {
        val tempDir = Files.createTempDirectory("cab_dl_resilience").toFile()
        val validCab = buildSyntheticCab("dummy.txt", "hello".toByteArray(), mszip = false)
        var flakyAttempts = 0
        val logs = mutableListOf<String>()

        try {
            val downloader = CabPackDownloader(
                httpFetcher = {
                    listOf(
                        "http://example.com/flaky_pkg.cab",
                        "http://example.com/missing_404.cab",
                        "http://example.com/good_pkg.cab"
                    ).joinToString("\n")
                },
                fileDownloader = { url, destFile, _, onBytes ->
                    when {
                        url.contains("missing_404") -> {
                            throw CabPackDownloader.HttpNotFoundException(url, "HTTP 404 Not Found")
                        }
                        url.contains("flaky_pkg") -> {
                            flakyAttempts++
                            if (flakyAttempts < 3) {
                                throw IOException("Transient socket reset #$flakyAttempts")
                            }
                            destFile.writeBytes(validCab)
                            onBytes(validCab.size.toLong())
                            validCab.size.toLong()
                        }
                        else -> {
                            destFile.writeBytes(validCab)
                            onBytes(validCab.size.toLong())
                            validCab.size.toLong()
                        }
                    }
                }
            )

            val build = CabBuildOption("13080.107", "13080.107.txt", "13080.107")
            val result = downloader.downloadCabPack(
                baseFilesDir = tempDir,
                filter = CabDownloadFilter(build, "All", "All", setOf("en-us")),
                onLog = { logs.add(it) },
                onProgress = {}
            )

            assertTrue("Download should succeed despite 404 and transient errors", result.succeeded)
            assertEquals("Flaky file should succeed on 3rd attempt", 3, flakyAttempts)
            assertEquals(2, result.downloadedCount)
            assertEquals(1, result.notFoundSkippedCount)
            assertEquals(2, result.packages.size)
            assertTrue(logs.any { it.contains("HTTP 404") })
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun modeGuard_and_simpleIo062A_flashRecognition() {
        assertTrue(FfuFlasher.isSupportedLumiaFlashVidPid(0x045E, 0x062A))
        assertTrue(FfuFlasher.isSupportedLumiaFlashVidPid(0x0421, 0x066E))
        assertTrue(FfuFlasher.isSupportedLumiaFlashVidPid(0x045E, 0x0A00))
        assertTrue(FfuFlasher.isSupportedLumiaFlashVidPid(0x045E, 0x0A02))

        val flashDevice = UsbDeviceSummary(
            deviceName = "/dev/bus/usb/001/002",
            vendorId = 0x045E,
            productId = 0x062A,
            manufacturerName = "Microsoft",
            productName = "Lumia SimpleIO",
            serialNumber = null,
            hasPermission = true,
            detectedPhoneInterface = null,
            interfaces = listOf(
                UsbInterfaceSummary(
                    id = 0,
                    interfaceClass = 0xFF,
                    interfaceSubclass = 0xFF,
                    interfaceProtocol = 0xFF,
                    endpoints = emptyList()
                )
            )
        )
        assertTrue(MtpDuUpdater.isDeviceInFlashModeNotMtp(flashDevice))

        val mtpNormalDevice = flashDevice.copy(
            productId = 0x0A00,
            interfaces = listOf(
                UsbInterfaceSummary(
                    id = 0,
                    interfaceClass = 6,
                    interfaceSubclass = 1,
                    interfaceProtocol = 1,
                    endpoints = emptyList()
                )
            )
        )
        assertFalse(MtpDuUpdater.isDeviceInFlashModeNotMtp(mtpNormalDevice))
    }

    /**
     * Builds a valid single-file Microsoft Cabinet (`MSCF`) archive in memory (compression 0 or MSZIP 1).
     */
    private fun buildSyntheticCab(fileName: String, content: ByteArray, mszip: Boolean): ByteArray {
        val nameBytes = fileName.toByteArray(StandardCharsets.UTF_8)
        val cfHeaderSize = 36
        val cfFolderSize = 8
        val cfFileSize = 16 + nameBytes.size + 1
        val coffFiles = cfHeaderSize + cfFolderSize
        val coffCabStart = coffFiles + cfFileSize

        val blockPayload: ByteArray = if (!mszip) {
            content
        } else {
            val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
            deflater.setInput(content)
            deflater.finish()
            val out = ByteArrayOutputStream()
            out.write('C'.code)
            out.write('K'.code)
            val buf = ByteArray(4096)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                if (n > 0) out.write(buf, 0, n)
            }
            deflater.end()
            out.toByteArray()
        }

        val totalCabinetSize = coffCabStart + 8 + blockPayload.size
        val out = ByteArrayOutputStream(totalCabinetSize)

        // CFHEADER (36 bytes)
        out.write(byteArrayOf(0x4D, 0x53, 0x43, 0x46)) // "MSCF"
        writeU32LE(out, 0)
        writeU32LE(out, totalCabinetSize)
        writeU32LE(out, 0)
        writeU32LE(out, coffFiles)
        writeU32LE(out, 0)
        out.write(3) // versionMinor
        out.write(1) // versionMajor
        writeU16LE(out, 1) // cFolders
        writeU16LE(out, 1) // cFiles
        writeU16LE(out, 0) // flags
        writeU16LE(out, 0) // setID
        writeU16LE(out, 0) // iCabinet

        // CFFOLDER (8 bytes)
        writeU32LE(out, coffCabStart)
        writeU16LE(out, 1) // cCFData
        writeU16LE(out, if (mszip) CabReader.COMPRESS_MSZIP else CabReader.COMPRESS_NONE)

        // CFFILE (16 + name + NUL)
        writeU32LE(out, content.size)
        writeU32LE(out, 0) // uoffFolderStart
        writeU16LE(out, 0) // iFolder
        writeU16LE(out, 0) // date
        writeU16LE(out, 0) // time
        writeU16LE(out, 0x80) // attribs (UTF-8 name)
        out.write(nameBytes)
        out.write(0)

        // CFDATA (8 + payload)
        writeU32LE(out, 0) // csum
        writeU16LE(out, blockPayload.size)
        writeU16LE(out, content.size)
        out.write(blockPayload)

        return out.toByteArray()
    }

    private fun writeU16LE(out: ByteArrayOutputStream, v: Int) {
        out.write(v and 0xFF)
        out.write((v ushr 8) and 0xFF)
    }

    private fun writeU32LE(out: ByteArrayOutputStream, v: Int) {
        out.write(v and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 24) and 0xFF)
    }

    private class FakeDuLogsMtpTransport(
        private val cabBytes: ByteArray
    ) : MtpBulkTransport {
        override val maxOutPacketSize: Int = 512
        override val maxInPacketSize: Int = 512
        var receivedGetDuLogsParam1: Int? = null

        private val inQueue = ArrayDeque<ByteArray>()

        override fun bulkOut(buffer: ByteArray, length: Int, timeoutMs: Int): Int {
            val type = MtpDuScanner.readUInt16LE(buffer, 4)
            val code = MtpDuScanner.readUInt16LE(buffer, 6)
            val txId = MtpDuScanner.readUInt32LE(buffer, 8)
            if (type == MtpDuScanner.CONTAINER_TYPE_COMMAND) {
                when (code) {
                    MtpDuScanner.OP_OPEN_SESSION,
                    MtpDuScanner.OP_CLOSE_SESSION -> {
                        inQueue.addLast(buildResp(MtpDuScanner.RESP_OK, txId))
                    }
                    MtpDuScanner.OP_GET_DEVICE_INFO -> {
                        inQueue.addLast(buildData(code, txId, ByteArray(16)))
                        inQueue.addLast(buildResp(MtpDuScanner.RESP_OK, txId))
                    }
                    MtpDuScanner.OP_GET_SERVICE_IDS -> {
                        val payload = ByteArray(8)
                        MtpDuScanner.writeUInt32LE(payload, 0, 1)
                        MtpDuScanner.writeUInt32LE(payload, 4, 0x00000042)
                        inQueue.addLast(buildData(code, txId, payload))
                        inQueue.addLast(buildResp(MtpDuScanner.RESP_OK, txId))
                    }
                    MtpDuScanner.OP_GET_SERVICE_INFO -> {
                        inQueue.addLast(buildData(code, txId, buildMtpDuServiceInfoPayload()))
                        inQueue.addLast(buildResp(MtpDuScanner.RESP_OK, txId))
                    }
                    MtpDuUpdater.OP_DU_GET_DU_LOGS -> {
                        if (length >= 16) {
                            receivedGetDuLogsParam1 = MtpDuScanner.readUInt32LE(buffer, 12)
                        }
                        inQueue.addLast(buildData(code, txId, cabBytes))
                        inQueue.addLast(buildResp(MtpDuScanner.RESP_OK, txId))
                    }
                    else -> inQueue.addLast(buildResp(MtpDuScanner.RESP_OK, txId))
                }
            }
            return length
        }

        override fun bulkIn(buffer: ByteArray, length: Int, timeoutMs: Int): Int {
            val next = inQueue.removeFirstOrNull() ?: return 0
            return if (next.size <= length) {
                System.arraycopy(next, 0, buffer, 0, next.size)
                next.size
            } else {
                System.arraycopy(next, 0, buffer, 0, length)
                inQueue.addFirst(next.copyOfRange(length, next.size))
                length
            }
        }

        override fun close() {}

        private fun buildResp(code: Int, txId: Int): ByteArray {
            val pkt = ByteArray(12)
            MtpDuScanner.writeUInt32LE(pkt, 0, 12)
            MtpDuScanner.writeUInt16LE(pkt, 4, MtpDuScanner.CONTAINER_TYPE_RESPONSE)
            MtpDuScanner.writeUInt16LE(pkt, 6, code)
            MtpDuScanner.writeUInt32LE(pkt, 8, txId)
            return pkt
        }

        private fun buildData(code: Int, txId: Int, payload: ByteArray): ByteArray {
            val pkt = ByteArray(12 + payload.size)
            MtpDuScanner.writeUInt32LE(pkt, 0, pkt.size)
            MtpDuScanner.writeUInt16LE(pkt, 4, MtpDuScanner.CONTAINER_TYPE_DATA)
            MtpDuScanner.writeUInt16LE(pkt, 6, code)
            MtpDuScanner.writeUInt32LE(pkt, 8, txId)
            System.arraycopy(payload, 0, pkt, 12, payload.size)
            return pkt
        }

        private fun buildMtpDuServiceInfoPayload(): ByteArray {
            // ServiceID(4) + ServiceStorageID(4) + ServicePGUID(16) + ServiceVersion(4) + ServiceGUID(16) + ServiceName(MTP String)
            val out = ByteArrayOutputStream()
            val hdr = ByteArray(8)
            MtpDuScanner.writeUInt32LE(hdr, 0, 0x42)
            MtpDuScanner.writeUInt32LE(hdr, 4, 0x00010001)
            out.write(hdr)
            out.write(ByteArray(16)) // ServicePGUID
            val ver = ByteArray(4)
            MtpDuScanner.writeUInt32LE(ver, 0, 100)
            out.write(ver)
            // {7CCD96AE-D8B9-4A96-BB1F-2EC3B8247EC9} in little-endian mixed GUID binary format
            val guidBytes = byteArrayOf(
                0xAE.toByte(), 0x96.toByte(), 0xCD.toByte(), 0x7C.toByte(),
                0xB9.toByte(), 0xD8.toByte(),
                0x96.toByte(), 0x4A.toByte(),
                0xBB.toByte(), 0x1F.toByte(),
                0x2E.toByte(), 0xC3.toByte(), 0xB8.toByte(), 0x24.toByte(), 0x7E.toByte(), 0xC9.toByte()
            )
            out.write(guidBytes)
            val svcName = "MtpDuDeviceService"
            out.write(svcName.length + 1)
            for (ch in svcName) {
                out.write(ch.code and 0xFF)
                out.write((ch.code ushr 8) and 0xFF)
            }
            out.write(0)
            out.write(0)
            return out.toByteArray()
        }
    }
}
