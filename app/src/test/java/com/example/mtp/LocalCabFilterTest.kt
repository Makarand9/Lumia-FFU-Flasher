package com.example.mtp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalCabFilterTest {

    private fun fakeCab(name: String, size: Long = 1024L): CabPackageItem =
        CabPackageItem(
            displayName = name,
            sizeBytes = size,
            sourceType = CabPackageSourceType.DOCUMENT_URI,
            uriString = "content://test/$name"
        )

    @Test
    fun extractPackageStem_handlesStandardAndDoubleExtensions() {
        assertEquals(
            "microsoft.mainos.production",
            LocalCabFilter.extractPackageStem("Microsoft.MainOS.Production.cab")
        )
        assertEquals(
            "microsoft.mainos.production",
            LocalCabFilter.extractPackageStem("Microsoft.MainOS.Production.cbsu.cab")
        )
        assertEquals(
            "microsoft.phone.lang_en-us",
            LocalCabFilter.extractPackageStem("Microsoft.Phone.Lang_en-US.spkg.cab")
        )
        assertEquals(
            "microsoft.phone.res_768x1280",
            LocalCabFilter.extractPackageStem("Microsoft.Phone.Res_768x1280.cbsr.cab")
        )
    }

    @Test
    fun filterLocalPackages_matchesGdr2PackagesAndExcludesWrongResolutionAndLanguage() {
        val installedCsv = """
            Owner,PackageName,Version,Partition
            Microsoft,Microsoft.MainOS.Production,8.10.12393.890,MainOS
            Microsoft,Microsoft.Phone.Res_768x1280,8.10.12393.890,MainOS
            Microsoft,Microsoft.Phone.Lang_en-US,8.10.12393.890,MainOS
            Microsoft,Microsoft.MobileCore.UpdateOS,8.10.12393.890,UpdateOS
        """.trimIndent()

        val parsedNames = CabReader.parseInstalledPackagesCsv(installedCsv)

        val localFolder = listOf(
            fakeCab("Microsoft.MainOS.Production.cbsu.cab"),
            fakeCab("Microsoft.Phone.Res_768x1280.cbsu.cab"),
            fakeCab("Microsoft.Phone.Res_1080x1920.cbsu.cab"),
            fakeCab("Microsoft.Phone.Res_480x800.cbsu.cab"),
            fakeCab("Microsoft.Phone.Lang_en-US.cbsu.cab"),
            fakeCab("Microsoft.Phone.Lang_ru-RU.cbsu.cab"),
            fakeCab("Microsoft.MobileCore.UpdateOS~31bf3856ad364e35~arm~~8.10.15153.165.cab"),
            fakeCab("Microsoft.SomeOtherDevice.Only.cbsu.cab")
        )

        val result = LocalCabFilter.filterLocalPackages(
            packages = localFolder,
            installedPackagesRawText = installedCsv,
            installedPackageNames = parsedNames
        )

        assertEquals(8, result.totalInput)
        assertEquals(4, result.matched.size)
        assertEquals(4, result.excluded.size)
        assertEquals(
            listOf(
                "Microsoft.MainOS.Production.cbsu.cab",
                "Microsoft.Phone.Res_768x1280.cbsu.cab",
                "Microsoft.Phone.Lang_en-US.cbsu.cab",
                "Microsoft.MobileCore.UpdateOS~31bf3856ad364e35~arm~~8.10.15153.165.cab"
            ),
            result.matched.map { it.displayName }
        )
        assertTrue(result.excluded.any { it.displayName.contains("1080x1920") })
        assertTrue(result.excluded.any { it.displayName.contains("480x800") })
        assertTrue(result.excluded.any { it.displayName.contains("ru-RU") })
    }

    @Test
    fun filterLocalPackages_worksWhenRawTextIsNull() {
        val localFolder = listOf(
            fakeCab("Microsoft.MainOS.Production.cab"),
            fakeCab("Microsoft.Phone.Lang_fr-FR.cab")
        )
        val result = LocalCabFilter.filterLocalPackages(
            packages = localFolder,
            installedPackagesRawText = null,
            installedPackageNames = listOf("Microsoft.MainOS.Production")
        )
        assertEquals(1, result.matched.size)
        assertEquals("Microsoft.MainOS.Production.cab", result.matched.first().displayName)
        assertEquals(1, result.excluded.size)
    }
}
