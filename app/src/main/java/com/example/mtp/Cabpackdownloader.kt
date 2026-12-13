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
    val errorMessage: String? = null,
    val notFoundSkippedCount: Int = 0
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
     * Priority 1 (Recommended): Fetches the selected build's raw `.txt` URL list from GitHub,
     * matches exact package names read from the phone's `InstalledPackages.txt` (`getdulogs 0x9410`)
     * plus mandatory core manifests, downloads them with 3-retry resilience + HTTP 404 skipping,
     * and returns the loaded CAB pack.
     */
    fun downloadMatchedCabPack(
        baseFilesDir: File,
        build: CabBuildOption,
        installedPackageNames: Collection<String>,
        onLog: (String) -> Unit,
        onProgress: (CabDownloadProgress) -> Unit
    ): CabDownloadResult {
        cancelled.set(false)
        val folderName = buildPackFolderName(build.buildId, "automatch", "getdulogs")
        val packDir = File(File(baseFilesDir, CAB_PACKS_ROOT_DIR), folderName)
        return downloadResolvedUrls(
            packDir = packDir,
            resolveUrls = {
                onProgress(
                    CabDownloadProgress(
                        stageLabel = "Fetching ${build.buildId} URL list & matching ${installedPackageNames.size} phone packages..."
                    )
                )
                val rawUrl = buildRawUpdatesTxtUrl(build.fileName)
                onLog("Fetching package manifest: $rawUrl")
                val text = httpFetcher(rawUrl)
                val rawLines = text.lineSequence().toList()
                val matched = matchCabUrlsFromInstalledPackages(
                    rawLines = rawLines,
                    installedPackageNames = installedPackageNames,
                    excludePrereleaseProtected = true
                )
                onLog(
                    "Auto-matched ${matched.size} CAB URL(s) from ${installedPackageNames.size} installed phone package(s) " +
                        "(+ core manifests) for build ${build.buildId}."
                )
                matched
            },
            emptyMessage = "No matching .cab URLs in build ${build.buildId} matched the phone's InstalledPackages.txt.",
            onLog = onLog,
            onProgress = onProgress
        )
    }

    /**
     * Priority 3 (Manual Filter Fallback): Downloads all filtered CABs for [filter] into
     * `baseFilesDir/cab_packs/<build>_<res>_<soc>/`. Existing valid `.cab` files are skipped for
     * clean resume, transient errors retry up to 3 times, and HTTP 404 URLs are skipped with a warning.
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
        return downloadResolvedUrls(
            packDir = packDir,
            resolveUrls = {
                onProgress(
                    CabDownloadProgress(
                        stageLabel = "Fetching ${filter.build.buildId} CAB URL list from GitHub..."
                    )
                )
                fetchAndFilterCabUrls(filter, onLog)
            },
            emptyMessage = "No matching .cab URLs found for build ${filter.build.buildId} with current filter.",
            onLog = onLog,
            onProgress = onProgress
        )
    }

    private fun downloadResolvedUrls(
        packDir: File,
        resolveUrls: () -> List<String>,
        emptyMessage: String,
        onLog: (String) -> Unit,
        onProgress: (CabDownloadProgress) -> Unit
    ): CabDownloadResult {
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
        var notFoundSkippedCount = 0
        var totalBytes = 0L

        return try {
            val urls = resolveUrls()
            if (urls.isEmpty()) {
                onLog("[ERROR] $emptyMessage")
                return CabDownloadResult(
                    succeeded = false,
                    cancelled = false,
                    packDirectory = packDir,
                    packages = emptyList(),
                    downloadedCount = 0,
                    skippedCount = 0,
                    totalBytes = 0L,
                    errorMessage = emptyMessage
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
                        errorMessage = "Download cancelled by user.",
                        notFoundSkippedCount = notFoundSkippedCount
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
                val baseBytesBeforeFile = totalBytes
                var writtenBytes = -1L
                var skipped404 = false
                var lastErr: Exception? = null

                for (attempt in 1..MAX_FILE_DOWNLOAD_ATTEMPTS) {
                    if (cancelled.get()) {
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
                            errorMessage = "Download cancelled by user.",
                            notFoundSkippedCount = notFoundSkippedCount
                        )
                    }

                    if (partFile.exists()) partFile.delete()
                    var lastUiUpdateMs = 0L
                    var currentFileReceived = 0L

                    try {
                        val received = fileDownloader(url, partFile, { cancelled.get() }) { delta ->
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

                        if (!isValidCabFile(partFile)) {
                            partFile.delete()
                            throw IOException("Downloaded file $fileName is invalid or not a CAB archive ($received bytes).")
                        }
                        writtenBytes = received
                        lastErr = null
                        break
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
                            errorMessage = "Download cancelled by user.",
                            notFoundSkippedCount = notFoundSkippedCount
                        )
                    } catch (ex: HttpNotFoundException) {
                        if (partFile.exists()) partFile.delete()
                        notFoundSkippedCount++
                        skipped404 = true
                        onLog("[WARN] HTTP 404 Not Found — skipped missing CAB [${idx + 1}/$totalFiles]: $fileName")
                        break
                    } catch (ex: Exception) {
                        if (partFile.exists()) partFile.delete()
                        lastErr = ex
                        if (attempt < MAX_FILE_DOWNLOAD_ATTEMPTS) {
                            onLog(
                                "[WARN] Attempt $attempt/$MAX_FILE_DOWNLOAD_ATTEMPTS failed for $fileName " +
                                    "(${ex.message ?: ex.javaClass.simpleName}) — retrying..."
                            )
                            try {
                                Thread.sleep(350L * attempt)
                            } catch (_: InterruptedException) {
                                Thread.currentThread().interrupt()
                            }
                        }
                    }
                }

                if (skipped404) {
                    val doneCount = idx + 1
                    onProgress(
                        CabDownloadProgress(
                            completedFiles = doneCount,
                            totalFiles = totalFiles,
                            skippedFiles = skippedCount + notFoundSkippedCount,
                            downloadedBytes = totalBytes,
                            currentFileName = "$fileName (404 skipped)",
                            stageLabel = "Downloading $doneCount / $totalFiles CABs (${"%.1f".format(totalBytes / (1024.0 * 1024.0))} MB)..."
                        )
                    )
                    continue
                }

                if (lastErr != null || writtenBytes < 0L) {
                    throw IOException(
                        "Failed downloading $fileName after $MAX_FILE_DOWNLOAD_ATTEMPTS attempts: ${lastErr?.message}",
                        lastErr
                    )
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
                        skippedFiles = skippedCount + notFoundSkippedCount,
                        downloadedBytes = totalBytes,
                        currentFileName = fileName,
                        stageLabel = "Downloading $doneCount / $totalFiles CABs (${"%.1f".format(totalBytes / (1024.0 * 1024.0))} MB)..."
                    )
                )
            }

            val loadedPackages = MtpDuUpdater.loadLocalDirectoryCabPackages(packDir)
            if (loadedPackages.isEmpty()) {
                val msg = "No valid CAB files were downloaded ($notFoundSkippedCount returned HTTP 404)."
                onLog("[ERROR] $msg")
                return CabDownloadResult(
                    succeeded = false,
                    cancelled = false,
                    packDirectory = packDir,
                    packages = emptyList(),
                    downloadedCount = downloadedCount,
                    skippedCount = skippedCount,
                    totalBytes = totalBytes,
                    errorMessage = msg,
                    notFoundSkippedCount = notFoundSkippedCount
                )
            }

            val warn404Suffix = if (notFoundSkippedCount > 0) ", $notFoundSkippedCount skipped (HTTP 404)" else ""
            onLog(
                "CAB pack ready! ${loadedPackages.size} file(s) (${"%.2f".format(totalBytes / (1024.0 * 1024.0))} MB) — " +
                    "$downloadedCount downloaded, $skippedCount cached$warn404Suffix. Auto-loaded into CAB Updater."
            )
            CabDownloadResult(
                succeeded = true,
                cancelled = false,
                packDirectory = packDir,
                packages = loadedPackages,
                downloadedCount = downloadedCount,
                skippedCount = skippedCount,
                totalBytes = totalBytes,
                notFoundSkippedCount = notFoundSkippedCount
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
                errorMessage = msg,
                notFoundSkippedCount = notFoundSkippedCount
            )
        }
    }

    internal class DownloadCancelledException : IOException("Download cancelled")
    class HttpNotFoundException(val url: String, message: String) : IOException(message)

    companion object {
        const val CAB_PACKS_ROOT_DIR = "cab_packs"
        const val GITHUB_UPDATES_CONTENTS_API =
            "https://api.github.com/repos/fadilfadz01/Universal_Updater/contents/Universal%20Updater/Updates"
        private const val RAW_UPDATES_BASE_URL =
            "https://raw.githubusercontent.com/fadilfadz01/Universal_Updater/main/Universal%20Updater/Updates/"

        private const val CONNECT_TIMEOUT_MS = 20_000
        private const val READ_TIMEOUT_MS = 45_000
        private const val MAX_REDIRECTS = 8
        private const val MAX_FILE_DOWNLOAD_ATTEMPTS = 3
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

        private val ALWAYS_INCLUDE_TOKENS = listOf(
            "microsoftphonefm.platformmanifest",
            "ms_commsenhancementglobal",
            "ms_commsmessagingglobal"
        )

        // Matches ANY screen resolution token such as res_540x960, res_768x1280, 480x800, 1080x1920, etc.
        private val ANY_RESOLUTION_REGEX = Regex("(?<![a-z0-9])(?:res_)?(\\d{3,4}x\\d{3,4})(?![a-z0-9])")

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
         * Priority 1 (Recommended): Matches exact package names from column 1 of the phone's
         * `InstalledPackages.txt` (`getdulogs 0x9410`) against a Universal_Updater `.txt` URL list,
         * always including mandatory core manifests (`microsoftphonefm.platformmanifest`,
         * `ms_commsenhancementglobal`, `ms_commsmessagingglobal`) and excluding `prerelease_protected`
         * by default.
         */
        fun matchCabUrlsFromInstalledPackages(
            rawLines: List<String>,
            installedPackageNames: Collection<String>,
            excludePrereleaseProtected: Boolean = true
        ): List<String> {
            val normalizedPackages = installedPackageNames
                .map { pkg ->
                    pkg.trim().lowercase()
                        .removeSuffix(".cab")
                        .removeSuffix(".spkg")
                        .removeSuffix(".cbsr")
                }
                .filter { it.length >= 4 }
                .toSet()

            // Collect resolution & language tokens explicitly present in the phone's InstalledPackages.txt
            val installedResTokens = normalizedPackages.flatMap { pkg ->
                ANY_RESOLUTION_REGEX.findAll(pkg).map { it.groupValues[1] }.toList()
            }.toSet()
            val installedLangTokens = normalizedPackages.flatMap { pkg ->
                LANG_TOKEN_REGEX.findAll(pkg).map { it.groupValues[1] }.toList()
            }.toSet()

            val normalizedExactSet = HashSet<String>(normalizedPackages.size * 2)
            for (pkg in normalizedPackages) {
                normalizedExactSet.add(pkg)
                normalizedExactSet.add(pkg.replace('.', '_'))
            }

            return rawLines
                .asSequence()
                .map { it.trim() }
                .filter { it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) }
                .distinct()
                .filter { url ->
                    val lower = url.lowercase()

                    // Always include required core manifests & comms packages
                    if (ALWAYS_INCLUDE_TOKENS.any { lower.contains(it) }) {
                        return@filter true
                    }

                    // Exclude prerelease_protected unless explicitly installed on phone
                    if (excludePrereleaseProtected && lower.contains("prerelease_protected")) {
                        val explicitlyInstalled = normalizedPackages.any { it.contains("prerelease_protected") }
                        if (!explicitlyInstalled) return@filter false
                    }

                    val fileName = lower.substringBefore('?').substringBefore('#').substringAfterLast('/')
                    val stem = fileName
                        .removeSuffix(".cab")
                        .removeSuffix(".spkg")
                        .removeSuffix(".cbsr")
                        .removeSuffix(".cbs")
                    val stemUnderscore = stem.replace('.', '_')

                    // Guard against matching a different resolution or language variant by substring
                    val urlResTokens = ANY_RESOLUTION_REGEX.findAll(fileName).map { it.groupValues[1] }.toSet()
                    if (urlResTokens.isNotEmpty() && installedResTokens.isNotEmpty() &&
                        urlResTokens.none { it in installedResTokens }
                    ) {
                        return@filter false
                    }
                    val urlLangTokens = LANG_TOKEN_REGEX.findAll(fileName).map { it.groupValues[1] }.toSet()
                    if (urlLangTokens.isNotEmpty() && installedLangTokens.isNotEmpty() &&
                        urlLangTokens.none { it in installedLangTokens }
                    ) {
                        return@filter false
                    }

                    // Direct exact match against filename stem or hash-suffixed Windows Update filename
                    if (stem in normalizedExactSet || stemUnderscore in normalizedExactSet) {
                        return@filter true
                    }

                    normalizedPackages.any { pkg ->
                        val pkgUnderscore = pkg.replace('.', '_')
                        matchesPackageToken(stem, pkg) || matchesPackageToken(stemUnderscore, pkgUnderscore)
                    }
                }
                .toList()
        }

        private fun matchesPackageToken(haystack: String, pkg: String): Boolean {
            if (haystack == pkg) return true
            val idx = haystack.indexOf(pkg)
            if (idx < 0) return false
            val beforeOk = idx == 0 || !haystack[idx - 1].isLetterOrDigit()
            val afterIdx = idx + pkg.length
            if (afterIdx >= haystack.length) return beforeOk
            val nextChar = haystack[afterIdx]
            if (nextChar.isLetterOrDigit()) return false
            // Allow Windows Update trailing hash/extension suffix (e.g. `_<hex>` or `.cbsu`),
            // but avoid letting a base package accidentally match a distinct `_lang_` or `_res_` subpackage.
            val remainder = haystack.substring(afterIdx)
            if (remainder.startsWith("_lang_") || remainder.startsWith(".lang_") ||
                remainder.startsWith("_res_") || remainder.startsWith(".res_")
            ) {
                return false
            }
            return beforeOk
        }

        /**
         * Priority 3 (Manual Filter Fallback): Smartly filters Universal_Updater `.txt` CAB URL
         * lines according to selected Resolution, Qualcomm SoC, and Languages:
         * - Always keeps core packages matching `microsoftphonefm.platformmanifest`,
         *   `ms_commsenhancementglobal`, or `ms_commsmessagingglobal`.
         * - Strictly excludes `prerelease_protected` packages by default.
         * - Strictly excludes ANY mismatched `res_<W>x<H>` or `<W>x<H>` resolution token
         *   (e.g., NEVER includes `res_540x960` when `768x1280` is selected).
         * - Keeps core OS packages that do NOT carry a different resolution, SoC (`qcXXXX`),
         *   or `_lang_xx-xx` language token.
         */
        fun filterCabUrls(
            rawLines: List<String>,
            resolutionId: String,
            socId: String,
            selectedLanguages: Set<String>,
            excludePrereleaseProtected: Boolean = true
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

                    // 2. Exclude prerelease_protected packages by default
                    if (excludePrereleaseProtected && lower.contains("prerelease_protected")) {
                        return@filter false
                    }

                    // 3. Strict Resolution filter — catches ANY res_<W>x<H> or <W>x<H> token (including res_540x960, etc.)
                    if (filterByRes) {
                        val foundResTokens = ANY_RESOLUTION_REGEX.findAll(lower)
                            .map { it.groupValues[1] }
                            .toSet()
                        if (foundResTokens.isNotEmpty() && normalizedRes !in foundResTokens) {
                            return@filter false
                        }
                    }

                    // 4. Qualcomm SoC filter (matches any qcXXXX token)
                    if (filterBySoc) {
                        val foundSocTokens = SOC_TOKEN_REGEX.findAll(lower)
                            .map { it.groupValues[1] }
                            .toSet()
                        if (foundSocTokens.isNotEmpty() && normalizedSoc !in foundSocTokens) {
                            return@filter false
                        }
                    }

                    // 5. Language filter (_lang_xx-xx)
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
        /**
         * Rewrites Dropbox share links (e.g. `https://www.dropbox.com/s/.../file.cab`) so they
         * return the raw binary `.cab` file (`dl=1`) instead of Dropbox's HTML preview page.
         */
        internal fun normalizeDirectDownloadUrl(rawUrl: String): String {
            val trimmed = rawUrl.trim()
            val parsed = runCatching { URL(trimmed) }.getOrNull() ?: return trimmed
            val host = parsed.host.lowercase()
            if (host == "dropbox.com" || host.endsWith(".dropbox.com")) {
                return when {
                    trimmed.contains("dl=1", ignoreCase = true) -> trimmed
                    trimmed.contains("dl=0", ignoreCase = true) ->
                        trimmed.replace(Regex("(?i)dl=0"), "dl=1")
                    trimmed.contains("?") -> "$trimmed&dl=1"
                    else -> "$trimmed?dl=1"
                }
            }
            return trimmed
        }

        internal fun openConnectionFollowingRedirects(initialUrl: String): HttpURLConnection {
            var currentUrl = normalizeDirectDownloadUrl(initialUrl)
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
                if (code == 404) {
                    throw HttpNotFoundException(url, "HTTP 404 Not Found: $url")
                }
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