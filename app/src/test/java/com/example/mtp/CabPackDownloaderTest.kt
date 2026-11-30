package com.example.mtp

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for [CabPackDownloader]:
 * - GitHub Contents API JSON parsing & fallback to known builds
 * - Universal device filtering (Resolution, Qualcomm SoC `qcXXXX`, `_lang_xx-xx`, and always-include core packages)
 * - Resumable download (skipping existing valid `MSCF` CAB files), cancellation, auto-load, and cleanup
 */
class CabPackDownloaderTest {

    private fun validCabBytes(size: Int = 128): ByteArray {
        val out = ByteArray(size) { 0x2A }
        out[0] = 0x4D // 'M'
        out[1] = 0x53 // 'S'
        out[2] = 0x43 // 'C'
        out[3] = 0x46 // 'F'
        return out
    }

    @Test
    fun parseGithubTxtFileNames_andFallbackToKnownBuilds() {
        val sampleJson = """
            [
              {"name": "13080.107.txt", "type": "file"},
              {"name": "14393.1066.txt", "type": "file"},
              {"name": "README.md", "type": "file"},
              {"name": "15254.603.txt", "type": "file"}
            ]
        """.trimIndent()
        val parsed = CabPackDownloader.parseGithubTxtFileNames(sampleJson)
        assertEquals(listOf("13080.107.txt", "14393.1066.txt", "15254.603.txt"), parsed)

        val failingDownloader = CabPackDownloader(httpFetcher = { throw RuntimeException("offline") })
        val (fallbackBuilds, fromGithub) = failingDownloader.fetchAvailableBuilds {}
        assertFalse(fromGithub)
        assertEquals(6, fallbackBuilds.size)
        assertEquals("13080.107", fallbackBuilds.first().buildId)
        assertTrue(fallbackBuilds.first().label.contains("First W10M upgrade target from WP8.1"))
    }

    @Test
    fun filterCabUrls_filtersResolutionSocLanguagesAndAlwaysIncludesCorePackages() {
        val rawUrls = listOf(
            "# comment line",
            "http://download.windowsupdate.com/c/microsoft.mainos.production_core.cab",
            "http://download.windowsupdate.com/c/microsoftphonefm.platformmanifest_480x800_qc8994_lang_fr-fr.cab",
            "http://download.windowsupdate.com/c/ms_commsenhancementglobal_1080x1920.cab",
            "http://download.windowsupdate.com/c/ms_commsmessagingglobal_qc8x26.cab",
            // Resolution variants
            "http://download.windowsupdate.com/c/microsoft.mobilecore.prod.mainos.768x1280_1234.cab",
            "http://download.windowsupdate.com/c/microsoft.mobilecore.prod.mainos.480x800_1234.cab",
            "http://download.windowsupdate.com/c/microsoft.mobilecore.prod.mainos.1080x1920_1234.cab",
            // SoC variants
            "http://download.windowsupdate.com/c/ms_qc8960_drivers_1234.cab",
            "http://download.windowsupdate.com/c/ms_qc8974_drivers_1234.cab",
            "http://download.windowsupdate.com/c/ms_qc8992_drivers_1234.cab",
            "http://download.windowsupdate.com/c/ms_qc8x26_drivers_1234.cab",
            // Language variants
            "http://download.windowsupdate.com/c/microsoft.mainos.production_lang_en-us_1234.cab",
            "http://download.windowsupdate.com/c/microsoft.mainos.production_lang_en-gb_1234.cab",
            "http://download.windowsupdate.com/c/microsoft.mainos.production_lang_fr-fr_1234.cab",
            // Combined wrong resolution + matching language -> MUST be excluded
            "http://download.windowsupdate.com/c/microsoft.shell.480x800_lang_en-us_1234.cab",
            // Combined matching resolution + matching language -> MUST be included
            "http://download.windowsupdate.com/c/microsoft.shell.768x1280_lang_en-us_1234.cab"
        )

        val filtered = CabPackDownloader.filterCabUrls(
            rawLines = rawUrls,
            resolutionId = "768x1280",
            socId = "qc8960",
            selectedLanguages = setOf("en-us", "en-gb")
        )

        assertTrue(filtered.any { it.contains("microsoft.mainos.production_core.cab") })
        assertTrue(filtered.any { it.contains("microsoftphonefm.platformmanifest") })
        assertTrue(filtered.any { it.contains("ms_commsenhancementglobal") })
        assertTrue(filtered.any { it.contains("ms_commsmessagingglobal") })
        assertTrue(filtered.any { it.contains("mainos.768x1280_") })
        assertTrue(filtered.any { it.contains("ms_qc8960_drivers") })
        assertTrue(filtered.any { it.contains("_lang_en-us_1234") })
        assertTrue(filtered.any { it.contains("_lang_en-gb_1234") })
        assertTrue(filtered.any { it.contains("shell.768x1280_lang_en-us") })

        // Excluded items
        assertFalse(filtered.any { it.contains("mainos.480x800_") })
        assertFalse(filtered.any { it.contains("mainos.1080x1920_") })
        assertFalse(filtered.any { it.contains("ms_qc8974_") })
        assertFalse(filtered.any { it.contains("ms_qc8992_") })
        assertFalse(filtered.any { it.contains("ms_qc8x26_drivers") })
        assertFalse(filtered.any { it.contains("_lang_fr-fr_1234") })
        assertFalse(filtered.any { it.contains("shell.480x800_lang_en-us") })
    }

    @Test
    fun downloadCabPack_skipsExistingValidCabs_autoLoadsPackages_andDeletesCleanly() {
        val baseDir = File.createTempFile("cab_pack_test_", "").apply {
            delete()
            mkdirs()
        }
        try {
            val build = CabPackDownloader.buildOptionsFromFileNames(listOf("13080.107.txt")).first()
            val filter = CabDownloadFilter(
                build = build,
                resolutionId = "768x1280",
                socId = "qc8960",
                languages = setOf("en-us")
            )

            val packDir = File(File(baseDir, CabPackDownloader.CAB_PACKS_ROOT_DIR), "13080.107_768x1280_qc8960")
            packDir.mkdirs()
            // Pre-seed pkg1.cab as an already-downloaded valid CAB to test resume/skip
            val existingCab = File(packDir, "pkg1.cab")
            existingCab.writeBytes(validCabBytes(256))

            val downloadedUrls = mutableListOf<String>()
            val downloader = CabPackDownloader(
                httpFetcher = {
                    """
                    http://download.windowsupdate.com/d/pkg1.cab
                    http://download.windowsupdate.com/d/pkg2.cab
                    http://download.windowsupdate.com/d/pkg_wrong_480x800.cab
                    """.trimIndent()
                },
                fileDownloader = { url, destFile, _, onBytes ->
                    downloadedUrls.add(url)
                    val data = validCabBytes(512)
                    destFile.writeBytes(data)
                    onBytes(data.size.toLong())
                    data.size.toLong()
                }
            )

            val progressHeadlines = mutableListOf<String>()
            val result = downloader.downloadCabPack(
                baseFilesDir = baseDir,
                filter = filter,
                onLog = {},
                onProgress = { progressHeadlines.add(it.headline) }
            )

            assertTrue(result.succeeded)
            assertFalse(result.cancelled)
            assertEquals(1, result.skippedCount)
            assertEquals(1, result.downloadedCount)
            assertEquals(listOf("http://download.windowsupdate.com/d/pkg2.cab"), downloadedUrls)
            assertEquals(2, result.packages.size)
            assertTrue(result.packages.all { it.sourceType == CabPackageSourceType.LOCAL_FILE })
            assertEquals(768L, result.totalBytes)
            assertTrue(progressHeadlines.any { it.contains("Downloading 2 / 2 CABs") })

            val listed = CabPackDownloader.listDownloadedPacks(baseDir)
            assertEquals(1, listed.size)
            assertEquals("13080.107_768x1280_qc8960", listed.first().folderName)
            assertEquals(2, listed.first().fileCount)

            val deletedCount = CabPackDownloader.deleteAllDownloadedPacks(baseDir)
            assertEquals(1, deletedCount)
            assertTrue(CabPackDownloader.listDownloadedPacks(baseDir).isEmpty())
        } finally {
            baseDir.deleteRecursively()
        }
    }
}
