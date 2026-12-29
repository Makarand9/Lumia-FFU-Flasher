package com.example.mtp

import java.util.Locale

/**
 * Result of running on-device WPCabFilter matching against a local folder / ZIP / file list
 * using the connected phone's `InstalledPackages.csv` / `InstalledPackages.txt` from `getdulogs (0x9410)`.
 */
data class LocalCabFilterResult(
    val matched: List<CabPackageItem>,
    val excluded: List<CabPackageItem>,
    val totalInput: Int,
    val installedPackageCount: Int
)

/**
 * Pure-Kotlin Android port of Empyreal96's `WPCabFilter` for filtering unfiltered offline CAB sets
 * (such as WP8.1 Update 2 / GDR2 `8.10.15153.165-Base CAB Set` or full W10M `10586.107` packs)
 * against the connected phone's `InstalledPackages.csv` / `InstalledPackages.txt`.
 */
object LocalCabFilter {

    private val KNOWN_SUB_EXTENSIONS = listOf(
        ".spkg",
        ".spkr",
        ".cbsu",
        ".cbsr",
        ".cbs",
        ".cab",
        ".mum",
        ".msu"
    )

    // Matches Windows Update CDN SHA-1 / SHA-256 hash suffix appended after .spkg_ / .spkr_ / .cbsu_
    // e.g. microsoft.efiesp.production.spkg_1bcdb7ef3a778321cdc263fe130a6f286e8d03c0.cab
    private val TRAILING_HEX_HASH_REGEX = Regex("_[0-9a-f]{8,64}$")

    private val RESOLUTION_REGEX = Regex("(?<![0-9])(\\d{3,4}x\\d{3,4})(?![0-9])")

    private val LANG_TOKEN_REGEX = Regex("(?:^|[._-])lang[._-]([a-z]{2,3}(?:-[a-z]{2,4}){1,2})(?![a-z0-9-])")

    private val ALWAYS_INCLUDE_TOKENS = listOf(
        "microsoftphonefm.platformmanifest",
        "ms_commsenhancementglobal",
        "ms_commsmessagingglobal"
    )

    /**
     * Extracts the normalized Windows Phone package stem from a local `.cab` / `.spkg` filename:
     * - Strips any directory prefix (`/` or `\`) and lowercases.
     * - Strips trailing `.cab` (matching WPCabFilter's `Replace(".cab", "")`).
     * - Strips trailing `_<sha1/hex>` hash suffix (e.g. `.spkg_<40-hex-hash>.cab`).
     * - Strips one trailing known WP sub-extension (`.spkg`, `.spkr`, `.cbsu`, `.cbsr`, `.cbs`, `.mum`, `.msu`, `.cab`)
     *   without truncating real dot-separated package segments like `.Production`.
     */
    fun extractPackageStem(fileName: String): String {
        val base = fileName.trim()
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .lowercase(Locale.US)
        val withoutCab = if (base.endsWith(".cab")) base.removeSuffix(".cab") else base
        val withoutHash = TRAILING_HEX_HASH_REGEX.replace(withoutCab, "")
        for (ext in KNOWN_SUB_EXTENSIONS) {
            if (withoutHash.endsWith(ext) && withoutHash.length > ext.length + 3) {
                return withoutHash.removeSuffix(ext)
            }
        }
        return withoutHash
    }

    /**
     * Filters [packages] to keep only those whose package name is present in the phone's
     * `InstalledPackages.csv` / `InstalledPackages.txt`.
     */
    fun filterLocalPackages(
        packages: List<CabPackageItem>,
        installedPackagesRawText: String?,
        installedPackageNames: Collection<String>
    ): LocalCabFilterResult {
        if (packages.isEmpty()) {
            return LocalCabFilterResult(
                matched = emptyList(),
                excluded = emptyList(),
                totalInput = 0,
                installedPackageCount = installedPackageNames.size
            )
        }

        val rawLower = if (!installedPackagesRawText.isNullOrBlank()) {
            installedPackagesRawText.lowercase(Locale.US)
        } else {
            installedPackageNames.joinToString(separator = "\n").lowercase(Locale.US)
        }

        val normalizedPkgList = ArrayList<String>(installedPackageNames.size)
        val normalizedPkgSet = HashSet<String>(installedPackageNames.size * 2)
        for (rawPkg in installedPackageNames) {
            val clean = extractPackageStem(rawPkg)
            if (clean.length >= 4) {
                normalizedPkgList.add(clean)
                normalizedPkgSet.add(clean)
                normalizedPkgSet.add(clean.replace('.', '_'))
            }
        }

        val installedResTokens = RESOLUTION_REGEX.findAll(rawLower)
            .map { it.groupValues[1] }
            .toSet()

        val installedLangTokens = LANG_TOKEN_REGEX.findAll(rawLower)
            .map { it.groupValues[1] }
            .toSet()

        val matched = ArrayList<CabPackageItem>(packages.size)
        val excluded = ArrayList<CabPackageItem>(packages.size)

        for (pkg in packages) {
            if (matchesPhonePackages(
                    fileName = pkg.displayName,
                    rawLower = rawLower,
                    normalizedPkgList = normalizedPkgList,
                    normalizedPkgSet = normalizedPkgSet,
                    installedResTokens = installedResTokens,
                    installedLangTokens = installedLangTokens
                )
            ) {
                matched.add(pkg)
            } else {
                excluded.add(pkg)
            }
        }

        return LocalCabFilterResult(
            matched = matched,
            excluded = excluded,
            totalInput = packages.size,
            installedPackageCount = installedPackageNames.size
        )
    }

    internal fun matchesPhonePackages(
        fileName: String,
        rawLower: String,
        normalizedPkgList: List<String>,
        normalizedPkgSet: Set<String>,
        installedResTokens: Set<String>,
        installedLangTokens: Set<String>
    ): Boolean {
        val stem = extractPackageStem(fileName)
        if (stem.length < 4) return false

        // Guard against matching a wrong-resolution or wrong-language package
        val fileResTokens = RESOLUTION_REGEX.findAll(stem).map { it.groupValues[1] }.toSet()
        if (fileResTokens.isNotEmpty() && installedResTokens.isNotEmpty() &&
            fileResTokens.none { it in installedResTokens }
        ) {
            return false
        }
        val fileLangTokens = LANG_TOKEN_REGEX.findAll(stem).map { it.groupValues[1] }.toSet()
        if (fileLangTokens.isNotEmpty() && installedLangTokens.isNotEmpty() &&
            fileLangTokens.none { it in installedLangTokens }
        ) {
            return false
        }

        // Always keep required core platform manifests if present in the local pack
        if (ALWAYS_INCLUDE_TOKENS.any { stem.contains(it) }) {
            return true
        }

        val stemUnderscore = stem.replace('.', '_')
        if (stem in normalizedPkgSet || stemUnderscore in normalizedPkgSet) {
            return true
        }

        // Exact Empyreal96 WPCabFilter substring check against InstalledPackages.csv
        if (rawLower.contains(stem)) {
            return true
        }

        // Handle DISM/CBS tilde-delimited filenames (e.g. Microsoft.MainOS.Production~31bf3856...~arm~~8.10.15153.165.cab)
        if (stem.contains('~')) {
            val tildeStem = stem.substringBefore('~')
            if (tildeStem.length >= 4 &&
                (tildeStem in normalizedPkgSet ||
                    tildeStem.replace('.', '_') in normalizedPkgSet ||
                    rawLower.contains(tildeStem))
            ) {
                return true
            }
        }

        // Token-boundary match against parsed InstalledPackages (mirrors CabPackDownloader.matchesPackageToken)
        if (normalizedPkgList.any { pkg ->
                matchesPackageToken(stem, pkg) || matchesPackageToken(stemUnderscore, pkg.replace('.', '_'))
            }
        ) {
            return true
        }

        // Exact C# Path.GetFileNameWithoutExtension fallback for unusual double-extension CABs
        val baseWithoutCab = fileName.trim()
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .lowercase(Locale.US)
            .removeSuffix(".cab")
        val withoutHash = TRAILING_HEX_HASH_REGEX.replace(baseWithoutCab, "")
        val lastDot = withoutHash.lastIndexOf('.')
        if (lastDot > 0) {
            val extPart = withoutHash.substring(lastDot + 1)
            val beforeLastDot = withoutHash.substring(0, lastDot)
            if (extPart.length in 1..5 &&
                extPart.all { it.isLetterOrDigit() } &&
                beforeLastDot.length >= 12 &&
                (beforeLastDot.contains('.') || beforeLastDot.contains('_')) &&
                rawLower.contains(beforeLastDot)
            ) {
                return true
            }
        }

        return false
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
        val remainder = haystack.substring(afterIdx)
        if (remainder.startsWith("_lang_") || remainder.startsWith(".lang_") ||
            remainder.startsWith("_res_") || remainder.startsWith(".res_")
        ) {
            return false
        }
        return beforeOk
    }
}
