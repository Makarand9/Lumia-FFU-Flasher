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
        ".cbsu",
        ".cbsr",
        ".cbs",
        ".spkg",
        ".cab",
        ".mum",
        ".msu"
    )

    private val RESOLUTION_REGEX = Regex("(?<![0-9])(\\d{3,4}x\\d{3,4})(?![0-9])")

    /**
     * Extracts the normalized Windows Phone package stem from a local `.cab` / `.spkg` filename:
     * - Strips any directory prefix (`/` or `\`) and lowercases.
     * - Strips trailing `.cab` (matching WPCabFilter's `Replace(".cab", "")`).
     * - Strips one trailing known WP sub-extension (`.cbsu`, `.cbsr`, `.cbs`, `.spkg`, `.mum`, `.msu`, `.cab`)
     *   without truncating real dot-separated package segments like `.Production`.
     */
    fun extractPackageStem(fileName: String): String {
        val base = fileName.trim()
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .lowercase(Locale.US)
        val withoutCab = if (base.endsWith(".cab")) base.removeSuffix(".cab") else base
        for (ext in KNOWN_SUB_EXTENSIONS) {
            if (withoutCab.endsWith(ext) && withoutCab.length > ext.length + 3) {
                return withoutCab.removeSuffix(ext)
            }
        }
        return withoutCab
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

        val normalizedPkgSet = HashSet<String>(installedPackageNames.size * 2)
        for (rawPkg in installedPackageNames) {
            val clean = extractPackageStem(rawPkg)
            if (clean.length >= 4) {
                normalizedPkgSet.add(clean)
                normalizedPkgSet.add(clean.replace('.', '_'))
            }
        }

        val installedResTokens = RESOLUTION_REGEX.findAll(rawLower)
            .map { it.groupValues[1] }
            .toSet()

        val matched = ArrayList<CabPackageItem>(packages.size)
        val excluded = ArrayList<CabPackageItem>(packages.size)

        for (pkg in packages) {
            if (matchesPhonePackages(pkg.displayName, rawLower, normalizedPkgSet, installedResTokens)) {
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
        normalizedPkgSet: Set<String>,
        installedResTokens: Set<String>
    ): Boolean {
        val stem = extractPackageStem(fileName)
        if (stem.length < 4) return false

        // Guard against matching a wrong-resolution package on substring checks
        val fileResTokens = RESOLUTION_REGEX.findAll(stem).map { it.groupValues[1] }.toSet()
        if (fileResTokens.isNotEmpty() && installedResTokens.isNotEmpty() &&
            fileResTokens.none { it in installedResTokens }
        ) {
            return false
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

        // Exact C# Path.GetFileNameWithoutExtension fallback for unusual double-extension CABs
        val baseWithoutCab = fileName.trim()
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .lowercase(Locale.US)
            .removeSuffix(".cab")
        val lastDot = baseWithoutCab.lastIndexOf('.')
        if (lastDot > 0) {
            val extPart = baseWithoutCab.substring(lastDot + 1)
            val beforeLastDot = baseWithoutCab.substring(0, lastDot)
            // Only apply C# extra-extension strip when the stripped tail looks like a short file extension
            // (<= 5 alphanumeric chars, e.g. ".diff", ".pckg", ".1"), never stripping real package segments.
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
}
