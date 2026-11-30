package com.example.mtp

import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One Windows 10 Mobile build list entry from `fadilfadz01/Universal_Updater`.
 */
data class CabBuildOption(
    val buildId: String,
    val fileName: String,
    val label: String
)

data class CabSocOption(
    val id: String,
    val shortLabel: String,
    val fullLabel: String
)

data class CabDownloadFilter(
    val build: CabBuildOption,
    val resolutionId: String,
    val socId: String,
    val languages: Set<String>
)

data class CabDownloadProgress(
    val completedFiles: Int = 0,
    val totalFiles: Int = 0,
    val skippedFiles: Int = 0,
    val downloadedBytes: Long = 0L,
    val currentFileName: String = "",
    val stageLabel: String = "Idle"
) {
    val percent: Int
        get() = if (totalFiles > 0) ((completedFiles * 100) / totalFiles).coerceIn(0, 100) else 0

    val headline: String
        get() = if (totalFiles > 0) {
            val mb = downloadedBytes / (1024.0 * 1024.0)
            "Downloading $completedFiles / $totalFiles CABs (${"%.1f".format(mb)} MB)..."
        } else {
            stageLabel
        }
}

data class CabDownloadResult(
    val succeeded: Boolean,
    val cancelled: Boolean,
    val packDirectory: File,
    val packages: List<CabPackageItem>,
    val downloadedCount: Int,
    val skippedCount: Int,
    val totalBytes: Long,
    val errorMessage: String? = null
)

data class DownloadedCabPackInfo(
    val folderName: String,
    val directory: File,
    val fileCount: Int,
    val totalBytes: Long
)

/**
 * Universal Online CAB Pack Downloader for Windows Phone 8.1 / Windows 10 Mobile.
 *
 * 1. Queries `fadilfadz01/Universal_Updater` on GitHub for available build `.txt` lists
 *    (with built-in fallback to known builds if offline or GitHub API rate-limited).
 * 2. Fetches the selected build's raw `.txt` URL list and filters URLs by Resolution,
 *    Qualcomm SoC (`qcXXXX`), and Languages (`_lang_xx-xx`) while always preserving core OS
 *    packages (`microsoftphonefm.platformmanifest`, `ms_commsenhancementglobal`,
 *    `ms_commsmessagingglobal`).
 * 3. Downloads filtered `.cab` files from `download.windowsupdate.com` (following HTTP<->HTTPS
 *    redirects and skipping already-downloaded valid `MSCF` files for clean resume) into
 *    `filesDir/cab_packs/<build>_<res>_<soc>/`.
 */
class CabPackDownloader(
    private val httpFetcher: (url: String) -> String = { url -> fetchTextFollowingRedirects(url) },
    private val fileDownloader: (
        url: String,
        destFile: File,
        isCancelled: () -> Boolean,
        onBytes: (deltaBytes: Long) -> Unit
    ) -> Long = { url, destFile, isCancelled, onBytes ->
        downloadFileFollowingRedirects(url, destFile, isCancelled, onBytes)
    }
) {
    private val cancelled = AtomicBoolean(false)

    fun cancel() {
        cancelled.set(true)
    }

    /**
     * Queries GitHub contents API for available `.txt` build lists, falling back to
     * [DEFAULT_KNOWN_BUILD_FILES] if GitHub is unreachable or rate-limited.
     */
    fun fetchAvailableBuilds(onLog: (String) -> Unit): Pair<List<CabBuildOption>, Boolean> {
        return try {
            onLog("Fetching Universal_Updater build catalog from GitHub...")
            val json = httpFetcher(GITHUB_UPDATES_CONTENTS_API)
            val txtFiles = parseGithubTxtFileNames(json)
            if (txtFiles.isEmpty()) {
                onLog("[WARN] GitHub catalog returned 0 .txt build files — using built-in build list.")
                Pair(buildOptionsFromFileNames(DEFAULT_KNOWN_BUILD_FILES), false)
            } else {
                val options = buildOptionsFromFileNames(txtFiles)
                onLog("Loaded ${options.size} build list(s) from GitHub: ${options.joinToString { it.buildId }}")
                Pair(options, true)
            }
        } catch (ex: Exception) {
            onLog("[WARN] GitHub API lookup failed (${ex.message ?: ex.javaClass.simpleName}) — using built-in known builds.")
            Pair(buildOptionsFromFileNames(DEFAULT_KNOWN_BUILD_FILES), false)
        }
    }

    /**
     * Fetches the raw `.txt` URL list for [filter.build] and returns the smartly filtered CAB URLs.
     */
    fun fetchAndFilterCabUrls(
        filter: CabDownloadFilter,
        onLog: (String) -> Unit
    ): List<String> {
        val rawUrl = buildRawUpdatesTxtUrl(filter.build.fileName)
        onLog("Fetching package manifest: $rawUrl")
        val text = httpFetcher(rawUrl)
        val rawLines = text.lineSequence().toList()
        val allUrls = rawLines
            .map { it.trim() }
            .filter { it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) }
            .distinct()
        val filtered = filterCabUrls(
            rawLines = rawLines,
            resolutionId = filter.resolutionId,
            socId = filter.socId,
            selectedLanguages = filter.languages
        )
        onLog(
            "Filtered ${allUrls.size} total URL(s) -> ${filtered.size} matching CAB(s) " +
                "(Res=${filter.resolutionId}, SoC=${filter.socId}, Langs=${filter.languages.sorted().joinToString(",")})"
        )
        return filtered
    }

    /**
     * Downloads all filtered CABs for [filter] into `baseFilesDir/cab_packs/<build>_<res>_<soc>/`.
     * Existing valid `.cab` files (non-empty with valid `MSCF` magic) are skipped so interrupted
     * downloads resume cleanly.
     */
    fun downloadCabPack(
        baseFilesDir: File,
        filter: CabDownloadFilter,
        onLog: (String) -> Unit,
        onProgress: (CabDownloadProgress) -> Unit
    ): CabDownloadResult {
        cancelled.set(false)
        val folderName = buildPackFolderName(filter.build.buildId, filter.resolutionId, filter.socId)
        val packDir = File(File(baseFilesDir, CAB_PACKS_ROOT_DIR), folderName)
        if (!packDir.exists() && !packDir.mkdirs()) {
            val msg = "Unable to create download directory: ${packDir.absolutePath}"
            onLog("[ERROR] $msg")
            return CabDownloadResult(
                succeeded = false,
                cancelled = false,
                packDirectory = packDir,
                packages = emptyList(),
                downloadedCount = 0,
                skippedCount = 0,
                totalBytes = 0L,
                errorMessage = msg
            )
        }

        var downloadedCount = 0
        var skippedCount = 0
        var totalBytes = 0L

        return try {
            onProgress(
                CabDownloadProgress(
                    stageLabel = "Fetching ${filter.build.buildId} CAB URL list from GitHub..."
                )
            )
            val urls = fetchAndFilterCabUrls(filter, onLog)
            if (urls.isEmpty()) {
                val msg = "No matching .cab URLs found for build ${filter.build.buildId} with current filter."
                onLog("[ERROR] $msg")
                return CabDownloadResult(
                    succeeded = false,
                    cancelled = false,
                    packDirectory = packDir,
                    packages = emptyList(),
                    downloadedCount = 0,
                    skippedCount = 0,
                    totalBytes = 0L,
                    errorMessage = msg
                )
            }

            onLog("Destination folder: ${packDir.absolutePath}")
            val totalFiles = urls.size
            val usedNames = HashSet<String>(totalFiles)

            for ((idx, url) in urls.withIndex()) {
                if (cancelled.get()) {
                    onLog("Download cancelled by user at file ${idx + 1}/$totalFiles.")
                    val partial = MtpDuUpdater.loadLocalDirectoryCabPackages(packDir)
                    return CabDownloadResult(
                        succeeded = false,
                        cancelled = true,
                        packDirectory = packDir,
                        packages = partial,
                        downloadedCount = downloadedCount,
                        skippedCount = skippedCount,
                        totalBytes = totalBytes,
                        errorMessage = "Download cancelled by user."
                    )
                }

                val fileName = resolveUniqueFilenameFromUrl(url, idx, usedNames)
                val targetFile = File(packDir, fileName)

                if (targetFile.exists() && isValidCabFile(targetFile)) {
                    val existingLen = targetFile.length()
                    skippedCount++
                    totalBytes += existingLen
                    val doneCount = idx + 1
                    onLog("[$doneCount/$totalFiles] Skipped existing valid file: $fileName (${existingLen / 1024L} KB)")
                    onProgress(
                        CabDownloadProgress(
                            completedFiles = doneCount,
                            totalFiles = totalFiles,
                            skippedFiles = skippedCount,
                            downloadedBytes = totalBytes,
                            currentFileName = fileName,
                            stageLabel = "Downloading $doneCount / $totalFiles CABs (${"%.1f".format(totalBytes / (1024.0 * 1024.0))} MB)..."
                        )
                    )
                    continue
                }

                onProgress(
                    CabDownloadProgress(
                        completedFiles = idx,
                        totalFiles = totalFiles,
                        skippedFiles = skippedCount,
                        downloadedBytes = totalBytes,
                        currentFileName = fileName,
                        stageLabel = "Downloading $idx / $totalFiles CABs (${"%.1f".format(totalBytes / (1024.0 * 1024.0))} MB)..."
                    )
                )

                val partFile = File(packDir, "$fileName.part")
                if (partFile.exists()) partFile.delete()

                var lastUiUpdateMs = 0L
                val baseBytesBeforeFile = totalBytes
                var currentFileReceived = 0L

                val writtenBytes = try {
                    fileDownloader(url, partFile, { cancelled.get() }) { delta ->
                        currentFileReceived += delta
                        val now = System.currentTimeMillis()
                        if (now - lastUiUpdateMs >= 150L) {
                            lastUiUpdateMs = now
                            val liveTotal = baseBytesBeforeFile + currentFileReceived
                            onProgress(
                                CabDownloadProgress(
                                    completedFiles = idx,
                                    totalFiles = totalFiles,
                                    skippedFiles = skippedCount,
                                    downloadedBytes = liveTotal,
                                    currentFileName = fileName,
                                    stageLabel = "Downloading $idx / $totalFiles CABs (${"%.1f".format(liveTotal / (1024.0 * 1024.0))} MB)..."
                                )
                            )
                        }
                    }
                } catch (ex: DownloadCancelledException) {
                    if (partFile.exists()) partFile.delete()
                    onLog("Download cancelled during $fileName.")
                    val partial = MtpDuUpdater.loadLocalDirectoryCabPackages(packDir)
                    return CabDownloadResult(
                        succeeded = false,
                        cancelled = true,
                        packDirectory = packDir,
                        packages = partial,
                        downloadedCount = downloadedCount,
                        skippedCount = skippedCount,
                        totalBytes = totalBytes,
                        errorMessage = "Download cancelled by user."
                    )
                } catch (ex: Exception) {
                    if (partFile.exists()) partFile.delete()
                    throw IOException("Failed downloading $fileName: ${ex.message}", ex)
                }

                if (!isValidCabFile(partFile)) {
                    partFile.delete()
                    throw IOException("Downloaded file $fileName is invalid or not a CAB archive ($writtenBytes bytes).")
                }
                if (targetFile.exists()) {
                    targetFile.delete()
                }
                if (!partFile.renameTo(targetFile)) {
                    partFile.delete()
                    throw IOException("Failed finalizing downloaded file $fileName.")
                }

                downloadedCount++
                totalBytes = baseBytesBeforeFile + writtenBytes
                val doneCount = idx + 1
                onLog("[$doneCount/$totalFiles] Downloaded $fileName (${writtenBytes / 1024L} KB)")
                onProgress(
                    CabDownloadProgress(
                        completedFiles = doneCount,
                        totalFiles = totalFiles,
                        skippedFiles = skippedCount,
                        downloadedBytes = totalBytes,
                        currentFileName = fileName,
                        stageLabel = "Downloading $doneCount / $totalFiles CABs (${"%.1f".format(totalBytes / (1024.0 * 1024.0))} MB)..."
                    )
                )
            }

            val loadedPackages = MtpDuUpdater.loadLocalDirectoryCabPackages(packDir)
            onLog(
                "CAB pack ready! ${loadedPackages.size} file(s) (${"%.2f".format(totalBytes / (1024.0 * 1024.0))} MB) — " +
                    "$downloadedCount downloaded, $skippedCount skipped (cached). Auto-loaded into CAB Updater."
            )
            CabDownloadResult(
                succeeded = true,
                cancelled = false,
                packDirectory = packDir,
                packages = loadedPackages,
                downloadedCount = downloadedCount,
                skippedCount = skippedCount,
                totalBytes = totalBytes
            )
        } catch (ex: Exception) {
            val msg = ex.message ?: ex.javaClass.simpleName
            onLog("[ERROR] Online CAB pack download failed: $msg")
            CabDownloadResult(
                succeeded = false,
                cancelled = false,
                packDirectory = packDir,
                packages = MtpDuUpdater.loadLocalDirectoryCabPackages(packDir),
                downloadedCount = downloadedCount,
                skippedCount = skippedCount,
                totalBytes = totalBytes,
                errorMessage = msg
            )
        }
    }

    internal class DownloadCancelledException : IOException("Download cancelled")

    companion object {
        const val CAB_PACKS_ROOT_DIR = "cab_packs"
        const val GITHUB_UPDATES_CONTENTS_API =
            "https://api.github.com/repos/fadilfadz01/Universal_Updater/contents/Universal%20Updater/Updates"
        private const val RAW_UPDATES_BASE_URL =
            "https://raw.githubusercontent.com/fadilfadz01/Universal_Updater/main/Universal%20Updater/Updates/"

        private const val CONNECT_TIMEOUT_MS = 20_000
        private const val READ_TIMEOUT_MS = 45_000
        private const val MAX_REDIRECTS = 8
        private const val USER_AGENT = "LumiaFFUFlasher-Android/1.0"

        val DEFAULT_KNOWN_BUILD_FILES: List<String> = listOf(
            "13016.108.txt",
            "13037.0.txt",
            "13080.107.txt",
            "14393.1066.txt",
            "15063.297.txt",
            "15254.603.txt"
        )

        val RESOLUTION_OPTIONS: List<String> = listOf(
            "480x800",
            "720x1280",
            "768x1280",
            "1080x1920",
            "1440x2560",
            "All"
        )

        val SOC_OPTIONS: List<CabSocOption> = listOf(
            CabSocOption("qc8960", "qc8960", "qc8960 (Snapdragon S4: 520/820/920/925/1020)"),
            CabSocOption("qc8974", "qc8974", "qc8974 (SD800: 930/1520)"),
            CabSocOption("qc8x26", "qc8x26", "qc8x26 (SD400: 630/640/730/830)"),
            CabSocOption("qc8x12", "qc8x12", "qc8x12 (SD200: 435/532/535)"),
            CabSocOption("qc8992", "qc8992", "qc8992 (Lumia 950)"),
            CabSocOption("qc8994", "qc8994", "qc8994 (Lumia 950 XL)"),
            CabSocOption("All", "All", "All (Include all SoC packages)")
        )

        val LANGUAGE_OPTIONS: List<String> = listOf(
            "en-us",
            "en-gb",
            "en-in",
            "de-de",
            "es-es",
            "fr-fr",
            "it-it",
            "pt-br",
            "ru-ru",
            "zh-cn",
            "hi-in"
        )

        private val KNOWN_RESOLUTION_TOKENS = listOf(
            "480x800",
            "720x1280",
            "768x1280",
            "1080x1920",
            "1440x2560"
        )

        private val ALWAYS_INCLUDE_TOKENS = listOf(
            "microsoftphonefm.platformmanifest",
            "ms_commsenhancementglobal",
            "ms_commsmessagingglobal"
        )

        // Matches Qualcomm SoC tokens such as qc8960, qc8974, qc8x26, qc8x12, qc8992, qc8994, qc8909, qc8916, etc.
        private val SOC_TOKEN_REGEX = Regex("(?<![a-z0-9])(qc[0-9x]{4})(?![a-z0-9])")

        // Matches language tokens such as _lang_en-us, _lang_en-gb, _lang_zh-cn, _lang_sr-latn-rs
        private val LANG_TOKEN_REGEX = Regex("(?:_|\\.)lang_([a-z]{2,3}(?:-[a-z0-9]{2,4})+)")

        // Extracts `"name": "something.txt"` from GitHub Contents API JSON without Android org.json stubs
        private val GITHUB_NAME_REGEX = Regex("\"name\"\\s*:\\s*\"([^\"]+\\.txt)\"", RegexOption.IGNORE_CASE)

        fun buildRawUpdatesTxtUrl(fileName: String): String {
            val encoded = URLEncoder.encode(fileName, "UTF-8").replace("+", "%20")
            return "$RAW_UPDATES_BASE_URL$encoded"
        }

        fun parseGithubTxtFileNames(json: String): List<String> {
            return GITHUB_NAME_REGEX.findAll(json)
                .map { it.groupValues[1].trim() }
                .filter { it.endsWith(".txt", ignoreCase = true) }
                .distinct()
                .toList()
        }

        fun formatBuildLabel(buildId: String): String {
            return when (buildId.trim()) {
                "13080.107" -> "13080.107 (W10M 1511 — First W10M upgrade target from WP8.1)"
                "14393.1066" -> "14393.1066 (W10M 1607 Anniversary)"
                "15063.297" -> "15063.297 (W10M 1703 Creators)"
                "15254.603" -> "15254.603 (W10M 1709 Fall Creators)"
                "13016.108" -> "13016.108 (Earlier Threshold build)"
                "13037.0" -> "13037.0 (Earlier Threshold build)"
                else -> "$buildId (Windows 10 Mobile Build)"
            }
        }

        fun buildOptionsFromFileNames(fileNames: List<String>): List<CabBuildOption> {
            // Preferred ordering puts the primary W10M upgrade milestones at the top cleanly
            val preferredOrder = listOf(
                "13080.107",
                "14393.1066",
                "15063.297",
                "15254.603",
                "13016.108",
                "13037.0"
            )
            return fileNames
                .map { it.trim() }
                .filter { it.endsWith(".txt", ignoreCase = true) }
                .distinctBy { it.lowercase() }
                .map { file ->
                    val buildId = file.removeSuffix(".txt").removeSuffix(".TXT")
                    CabBuildOption(
                        buildId = buildId,
                        fileName = file,
                        label = formatBuildLabel(buildId)
                    )
                }
                .sortedWith(
                    compareBy<CabBuildOption> { opt ->
                        val idx = preferredOrder.indexOf(opt.buildId)
                        if (idx >= 0) idx else preferredOrder.size
                    }.thenBy { it.buildId }
                )
        }

        /**
         * Smartly filters Universal_Updater `.txt` CAB URL lines according to selected
         * Resolution, Qualcomm SoC, and Languages:
         * - Always keeps core packages matching `microsoftphonefm.platformmanifest`,
         *   `ms_commsenhancementglobal`, or `ms_commsmessagingglobal`.
         * - Keeps core OS packages that do NOT carry a different resolution, SoC (`qcXXXX`),
         *   or `_lang_xx-xx` language token.
         * - Keeps packages matching the selected Resolution, SoC, and Languages.
         */
        fun filterCabUrls(
            rawLines: List<String>,
            resolutionId: String,
            socId: String,
            selectedLanguages: Set<String>
        ): List<String> {
            val normalizedRes = resolutionId.trim().lowercase()
            val filterByRes = normalizedRes.isNotEmpty() && normalizedRes != "all"

            val normalizedSoc = socId.trim().lowercase()
            val filterBySoc = normalizedSoc.isNotEmpty() && normalizedSoc != "all"

            val normalizedLangs = selectedLanguages
                .map { it.trim().lowercase() }
                .filter { it.isNotEmpty() }
                .toSet()
            val filterByLang = normalizedLangs.isNotEmpty() && !normalizedLangs.contains("all")

            return rawLines
                .asSequence()
                .map { it.trim() }
                .filter { it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) }
                .distinct()
                .filter { url ->
                    val lower = url.lowercase()

                    // 1. Always include required core manifest & comms packages
                    if (ALWAYS_INCLUDE_TOKENS.any { lower.contains(it) }) {
                        return@filter true
                    }

                    // 2. Resolution filter
                    if (filterByRes) {
                        val foundResTokens = KNOWN_RESOLUTION_TOKENS.filter { lower.contains(it) }
                        if (foundResTokens.isNotEmpty() && normalizedRes !in foundResTokens) {
                            return@filter false
                        }
                    }

                    // 3. Qualcomm SoC filter (matches any qcXXXX token)
                    if (filterBySoc) {
                        val foundSocTokens = SOC_TOKEN_REGEX.findAll(lower)
                            .map { it.groupValues[1] }
                            .toSet()
                        if (foundSocTokens.isNotEmpty() && normalizedSoc !in foundSocTokens) {
                            return@filter false
                        }
                    }

                    // 4. Language filter (_lang_xx-xx)
                    if (filterByLang) {
                        val foundLangTokens = LANG_TOKEN_REGEX.findAll(lower)
                            .map { it.groupValues[1] }
                            .toSet()
                        if (foundLangTokens.isNotEmpty() && foundLangTokens.none { it in normalizedLangs }) {
                            return@filter false
                        }
                    }

                    true
                }
                .toList()
        }

        fun buildPackFolderName(buildId: String, resolutionId: String, socId: String): String {
            val safeBuild = buildId.trim().replace(Regex("[^A-Za-z0-9._-]"), "_")
            val safeRes = resolutionId.trim().replace(Regex("[^A-Za-z0-9._-]"), "_")
            val safeSoc = socId.trim().replace(Regex("[^A-Za-z0-9._-]"), "_")
            return "${safeBuild}_${safeRes}_${safeSoc}"
        }

        fun resolveUniqueFilenameFromUrl(url: String, index: Int, usedNames: MutableSet<String>): String {
            val pathPart = url.substringBefore('?').substringBefore('#')
            var rawName = pathPart.substringAfterLast('/').trim()
            if (rawName.isBlank()) {
                rawName = "package_${index + 1}.cab"
            }
            rawName = rawName.replace(Regex("[^A-Za-z0-9._-]"), "_")
            if (!MtpDuUpdater.isSupportedCabFilename(rawName)) {
                rawName = "$rawName.cab"
            }
            var candidate = rawName
            var dup = 2
            while (!usedNames.add(candidate.lowercase())) {
                val base = rawName.substringBeforeLast('.')
                val ext = rawName.substringAfterLast('.', "cab")
                candidate = "${base}_$dup.$ext"
                dup++
            }
            return candidate
        }

        /**
         * Validates that a downloaded file is non-empty and begins with the Microsoft Cabinet
         * signature `MSCF` (`0x4D 0x53 0x43 0x46`), preventing HTML error pages or truncated files
         * from being accepted as valid `.cab`/`.spkg` packages.
         */
        fun isValidCabFile(file: File): Boolean {
            if (!file.exists() || !file.isFile || file.length() < 36L) return false
            return try {
                val magic = ByteArray(4)
                FileInputStream(file).use { fis ->
                    if (fis.read(magic) != 4) return false
                }
                magic[0] == 0x4D.toByte() &&
                    magic[1] == 0x53.toByte() &&
                    magic[2] == 0x43.toByte() &&
                    magic[3] == 0x46.toByte()
            } catch (_: Exception) {
                false
            }
        }

        fun listDownloadedPacks(baseFilesDir: File): List<DownloadedCabPackInfo> {
            val root = File(baseFilesDir, CAB_PACKS_ROOT_DIR)
            if (!root.exists() || !root.isDirectory) return emptyList()
            val dirs = root.listFiles()?.filter { it.isDirectory } ?: return emptyList()
            return dirs.mapNotNull { dir ->
                val cabs = MtpDuUpdater.loadLocalDirectoryCabPackages(dir)
                if (cabs.isEmpty()) {
                    null
                } else {
                    DownloadedCabPackInfo(
                        folderName = dir.name,
                        directory = dir,
                        fileCount = cabs.size,
                        totalBytes = cabs.sumOf { it.sizeBytes }
                    )
                }
            }.sortedBy { it.folderName.lowercase() }
        }

        fun deleteAllDownloadedPacks(baseFilesDir: File): Int {
            val root = File(baseFilesDir, CAB_PACKS_ROOT_DIR)
            if (!root.exists() || !root.isDirectory) return 0
            val children = root.listFiles() ?: return 0
            var deletedPacks = 0
            for (child in children) {
                if (child.deleteRecursively()) {
                    deletedPacks++
                }
            }
            return deletedPacks
        }

        /**
         * Opens an [HttpURLConnection] following up to [MAX_REDIRECTS] redirects, including
         * cross-scheme HTTP -> HTTPS redirects (which Java's default `instanceFollowRedirects` skips).
         */
        internal fun openConnectionFollowingRedirects(initialUrl: String): HttpURLConnection {
            var currentUrl = initialUrl
            var redirects = 0
            while (redirects <= MAX_REDIRECTS) {
                val urlObj = URL(currentUrl)
                val conn = (urlObj.openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", USER_AGENT)
                    setRequestProperty("Accept", "*/*")
                }
                val status = conn.responseCode
                if (status in listOf(301, 302, 303, 307, 308)) {
                    val location = conn.getHeaderField("Location")
                    conn.disconnect()
                    if (location.isNullOrBlank()) {
                        throw IOException("HTTP $status redirect missing Location header for $currentUrl")
                    }
                    currentUrl = URL(urlObj, location).toString()
                    redirects++
                    continue
                }
                return conn
            }
            throw IOException("Too many HTTP redirects (> $MAX_REDIRECTS) for $initialUrl")
        }

        private fun fetchTextFollowingRedirects(url: String): String {
            val conn = openConnectionFollowingRedirects(url)
            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IOException("HTTP $code fetching $url")
                }
                return conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            } finally {
                conn.disconnect()
            }
        }

        private fun downloadFileFollowingRedirects(
            url: String,
            destFile: File,
            isCancelled: () -> Boolean,
            onBytes: (deltaBytes: Long) -> Unit
        ): Long {
            val conn = openConnectionFollowingRedirects(url)
            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IOException("HTTP $code downloading $url")
                }
                val expectedLength = conn.contentLengthLong
                var totalRead = 0L
                val buf = ByteArray(65536)
                BufferedInputStream(conn.inputStream, 65536).use { input ->
                    FileOutputStream(destFile).use { output ->
                        while (true) {
                            if (isCancelled()) {
                                throw DownloadCancelledException()
                            }
                            val n = input.read(buf)
                            if (n < 0) break
                            if (n > 0) {
                                output.write(buf, 0, n)
                                totalRead += n
                                onBytes(n.toLong())
                            }
                        }
                        output.flush()
                    }
                }
                if (expectedLength > 0L && totalRead != expectedLength) {
                    throw IOException("Truncated download: received $totalRead of $expectedLength bytes.")
                }
                return totalRead
            } finally {
                conn.disconnect()
            }
        }
    }
}
