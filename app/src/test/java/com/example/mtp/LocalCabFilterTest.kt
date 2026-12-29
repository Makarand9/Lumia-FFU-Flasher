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
    fun extractPackageStem_handlesStandardDoubleAndSha1HashedExtensions() {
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
        assertEquals(
            "microsoft.devicelayout_qc8960.mainos",
            LocalCabFilter.extractPackageStem(
                "microsoft.devicelayout_qc8960.mainos.spkg_c4bf39a110a673e45fef9758e09275df1768b7cc.cab"
            )
        )
        assertEquals(
            "microsoft.efiesp.production",
            LocalCabFilter.extractPackageStem(
                "microsoft.efiesp.production.spkg_1bcdb7ef3a778321cdc263fe130a6f286e8d03c0.cab"
            )
        )
        assertEquals(
            "microsoft.ms_bingapps.mainos",
            LocalCabFilter.extractPackageStem(
                "microsoft.ms_bingapps.mainos.spkr_9f28ef8da794ef57d39094cabd86c2dcc80de725.cab"
            )
        )
    }

    @Test
    fun filterLocalPackages_matchesHashedGdr2BaseCabSetAndExcludesWrongSocResolutionAndLanguage() {
        val installedCsv = """
            Owner,PackageName,Version,Partition
            Microsoft,Microsoft.MainOS.Production,8.10.12393.890,MainOS
            Microsoft,Microsoft.DeviceLayout_QC8960.MainOS,8.10.12393.890,MainOS
            Microsoft,Microsoft.EFIESP.Production,8.10.12393.890,EFIESP
            Microsoft,Microsoft.MS_BingApps.MainOS,8.10.12393.890,MainOS
            Microsoft,Microsoft.Input.mtf_Lang_en-IN,8.10.12393.890,MainOS
            Microsoft,Microsoft.Phone.Res_768x1280,8.10.12393.890,MainOS
            Microsoft,Microsoft.Phone.Lang_en-US,8.10.12393.890,MainOS
            Microsoft,Microsoft.MobileCore.UpdateOS,8.10.12393.890,UpdateOS
        """.trimIndent()

        val parsedNames = CabReader.parseInstalledPackagesCsv(installedCsv)

        val localFolder = listOf(
            fakeCab("microsoft.devicelayout_qc8960.mainos.spkg_c4bf39a110a673e45fef9758e09275df1768b7cc.cab"),
            fakeCab("microsoft.devicelayout_qc8974.mainos.spkg_38d63f019723f247324c32e1416fae945d337996.cab"),
            fakeCab("microsoft.devicelayout_qc8x26.mainos.spkg_9aa9979f65515b29759c1afd44a36c2f13b9afbb.cab"),
            fakeCab("microsoft.efiesp.production.spkg_1bcdb7ef3a778321cdc263fe130a6f286e8d03c0.cab"),
            fakeCab("microsoft.ms_bingapps.mainos.spkr_9f28ef8da794ef57d39094cabd86c2dcc80de725.cab"),
            fakeCab("microsoft.input.mtf_lang_en-in.spkg_7727e0030d555284ce8fa85bcc33f92e4aaf854a.cab"),
            fakeCab("microsoft.input.mtf_lang_ru-ru.spkg_7727e0030d555284ce8fa85bcc33f92e4aaf854a.cab"),
            fakeCab("Microsoft.MainOS.Production.cbsu.cab"),
            fakeCab("Microsoft.Phone.Res_768x1280.cbsu.cab"),
            fakeCab("Microsoft.Phone.Res_1080x1920.cbsu.cab"),
            fakeCab("Microsoft.Phone.Lang_en-US.cbsu.cab"),
            fakeCab("Microsoft.Phone.Lang_zh-CN.cbsu.cab"),
            fakeCab("Microsoft.MobileCore.UpdateOS~31bf3856ad364e35~arm~~8.10.15153.165.cab")
        )

        val result = LocalCabFilter.filterLocalPackages(
            packages = localFolder,
            installedPackagesRawText = installedCsv,
            installedPackageNames = parsedNames
        )

        assertEquals(13, result.totalInput)
        assertEquals(8, result.matched.size)
        assertEquals(5, result.excluded.size)
        assertTrue(result.matched.any { it.displayName.contains("qc8960") })
        assertTrue(result.matched.any { it.displayName.contains("efiesp.production") })
        assertTrue(result.matched.any { it.displayName.contains("ms_bingapps") })
        assertTrue(result.matched.any { it.displayName.contains("lang_en-in") })
        assertTrue(result.excluded.any { it.displayName.contains("qc8974") })
        assertTrue(result.excluded.any { it.displayName.contains("qc8x26") })
        assertTrue(result.excluded.any { it.displayName.contains("1080x1920") })
        assertTrue(result.excluded.any { it.displayName.contains("lang_ru-ru") })
        assertTrue(result.excluded.any { it.displayName.contains("zh-CN") })
    }

    @Test
    fun filterLocalPackages_worksWhenRawTextIsNull() {
        val localFolder = listOf(
            fakeCab("Microsoft.MainOS.Production.spkg_d0d73dc76940cafd6b074dca9ca8018727d973eb.cab"),
            fakeCab("Microsoft.Phone.Lang_fr-FR.spkg_1234567890abcdef1234567890abcdef12345678.cab")
        )
        val result = LocalCabFilter.filterLocalPackages(
            packages = localFolder,
            installedPackagesRawText = null,
            installedPackageNames = listOf("Microsoft.MainOS.Production")
        )
        assertEquals(1, result.matched.size)
        assertTrue(result.matched.first().displayName.startsWith("Microsoft.MainOS.Production"))
        assertEquals(1, result.excluded.size)
    }
}
