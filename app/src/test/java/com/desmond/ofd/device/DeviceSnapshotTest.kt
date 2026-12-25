package com.desmond.ofd.device

import com.desmond.ofd.backend.realmeota.data.Region
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DeviceSnapshotTest {

    /** Captured props from the user's actual PLK110. */
    private val plk110: DeviceSnapshot = DeviceSnapshot(
        productName = "PLK110",
        brand = Brand.OnePlus,
        model = "PLK110",
        manufacturer = "OnePlus",
        androidRelease = "16",
        sdkInt = 36,
        otaVersion = "PLK110_11.A.63_0630_202605061316",
        nvId = "10010111",
        realmeUi = null,
        oplusRom = "V16.1.0",
        displayId = "PLK110_16.0.7.206(CN01)",
    )

    @Test fun rui_from_oplusrom_V16() {
        assertEquals(7, plk110.ruiVersion)
    }

    @Test fun rui_explicit_realmeui_wins() {
        val s = plk110.copy(realmeUi = "5", oplusRom = "V16.1.0")
        assertEquals(5, s.ruiVersion)
    }

    @Test fun rui_falls_back_to_sdk_when_no_props() {
        val s = plk110.copy(realmeUi = null, oplusRom = null, sdkInt = 34)
        assertEquals(5, s.ruiVersion) // Android 14 → RUI 5
    }

    @Test fun rui_follows_coloros_beyond_the_releases_known_today() {
        assertEquals(8, plk110.copy(oplusRom = "V17.0.0", sdkInt = 37).ruiVersion)
        assertEquals(9, plk110.copy(oplusRom = "V18.0.0", sdkInt = 38).ruiVersion)
        assertEquals(8, plk110.copy(oplusRom = null, sdkInt = 37).ruiVersion)
        assertEquals(9, plk110.copy(oplusRom = null, sdkInt = 38).ruiVersion)
    }

    @Test fun rui_reads_every_form_of_realmeui() {
        for ((realmeUi, expected) in listOf("V7.0" to 7, "8.0" to 8, "8" to 8, "V5.0" to 5)) {
            val s = plk110.copy(realmeUi = realmeUi, oplusRom = null, sdkInt = 30)
            assertEquals(realmeUi, expected, s.ruiVersion)
        }
    }

    @Test fun rui_ignores_a_realmeui_without_a_number() {
        assertEquals(7, plk110.copy(realmeUi = "unknown").ruiVersion)
    }

    @Test fun reads_the_model_code_and_sale_region_of_real_builds() {
        for (build in REAL_BUILDS) {
            val snapshot = build.snapshot()
            assertEquals("${build.productName}: model code", build.modelCode, snapshot.modelCode)
            assertEquals("${build.productName}: region", build.region?.let(::SaleRegion), snapshot.saleRegion)
        }
    }

    @Test fun the_nv_id_alone_names_the_region() {
        for (build in REAL_BUILDS.filter { it.nvId != null }) {
            val snapshot = build.copy(regionMark = null, regionType = null).snapshot()
            assertEquals("${build.productName} NV ${build.nvId}", build.region?.let(::SaleRegion), snapshot.saleRegion)
        }
    }

    @Test fun the_region_mark_comes_before_the_region_type_and_the_nv_id() {
        val chineseNvId = plk110.copy(regionMark = "TW", regionType = "EUEX_all")
        assertEquals(SaleRegion("TW"), chineseNvId.saleRegion)
        assertEquals(SaleRegion("EU"), chineseNvId.copy(regionMark = null).saleRegion)
        assertEquals(SaleRegion("EU"), chineseNvId.copy(regionMark = " ").saleRegion)
        assertEquals(SaleRegion.CHINA, chineseNvId.copy(regionMark = null, regionType = "").saleRegion)
    }

    @Test fun a_us_phone_is_offered_na_builds_only_when_it_has_no_carrier() {
        fun usPhone(nvId: String?) = plk110.copy(regionMark = "US", regionType = "US_all", nvId = nvId)
        assertEquals(SaleRegion("NA"), usPhone("10100001").saleRegion)
        for (carrier in listOf("10100011", "10010001", null)) {
            assertEquals("NV id $carrier", SaleRegion("US"), usPhone(carrier).saleRegion)
        }
    }

    @Test fun an_unreadable_region_is_unknown_instead_of_guessed() {
        val unreadable = plk110.copy(nvId = null)
        assertNull(unreadable.saleRegion)
        assertNull(unreadable.copy(nvId = "11111111", regionMark = "", regionType = "_all").saleRegion)
    }

    @Test fun each_region_uses_the_oppo_server_that_serves_it() {
        assertEquals(Region.CN, SaleRegion.CHINA.server)
        assertEquals(Region.IN, SaleRegion("IN").server)
        assertEquals(Region.EU, SaleRegion("EU").server)
        for (code in listOf("GLO", "NA", "US", "TW", "SG", "RU")) {
            assertEquals(code, Region.GL, SaleRegion(code).server)
        }
    }

    @Test fun the_model_code_falls_back_to_build_model() {
        val unnamed = plk110.copy(model = "CPH2487", otaVersion = null, displayId = "TP1A.220905.001")
        assertEquals("CPH2487", unnamed.modelCode)
        assertEquals("CPH2487", unnamed.copy(displayId = null).modelCode)
        assertEquals("PLK110", unnamed.copy(displayId = "PLK110_16.0.7.206(CN01)").modelCode)
    }

    private data class Build(
        val productName: String,
        val modelCode: String,
        val otaVersion: String,
        val displayId: String,
        val regionMark: String? = null,
        val regionType: String? = null,
        val nvId: String? = null,
        /** The code in the catalogue's naming, or null when the firmware does not say. */
        val region: String?,
    ) {
        fun snapshot() = DeviceSnapshot(
            productName = productName, brand = Brand.Other, model = modelCode, manufacturer = "",
            androidRelease = "", sdkInt = 36, otaVersion = otaVersion, displayId = displayId,
            regionMark = regionMark, regionType = regionType, nvId = nvId,
        )
    }

    private companion object {
        /** Properties of published builds. Missing region properties are missing in the source too. */
        val REAL_BUILDS = listOf(
            Build("PKX110", "PKX110", "PKX110_11.C.47_1470_202606022230", "PKX110_16.0.8.300(CN01)", "CN", null, "10010111", "CN"),
            Build("MT2110_CH", "MT2110", "MT2110_11.A.10_0100_202112132205", "MT2110_11_A.10", "CN", "CN_OnePlus", "10010111", "CN"),
            Build("CPH2797EEA", "CPH2797", "CPH2797_11.A.81_0810_202601070107", "CPH2797_16.0.3.504(EX01)", "EUEX", null, "01000100", "EU"),
            Build("RMX3840EEA", "RMX3840", "RMX3840_11.A.36_0360_202402282157", "RMX3840_14.0.0.608(EX01)", null, "EUEX_all", "01000100", "EU"),
            Build("OnePlus7Pro_EEA", "GM1913", "GM1913_11.H.36_4360_202301302312", "GM1913_11_H.36", "EUEX", "EUEX_all", "01000100", "EU"),
            Build("CPH2649IN", "CPH2649", "CPH2649_11.A.45_0450_202503211524", "CPH2649_15.0.0.703(EX01)", "IN", null, "00011011", "IN"),
            Build("RMX5210IN", "RMX5210", "RMX5210_11.C.02_1020_202604291039", "RMX5210_17.0.0.31(SP01EX01)", "IN", null, "00011011", "IN"),
            Build("CPH2747", "CPH2747", "CPH2747_11.A.46_0460_202607312129", "CPH2747_16.0.10.500(EX01)", "ROW", null, "10100111", "GLO"),
            Build("CPH2551", "CPH2551", "CPH2551_11.F.01_2010_202405062107", "CPH2551_15.0.0.10(EX01)", null, "US_all", "10100001", "NA"),
            Build("LE2125", "LE2125", "LE2125_11.C.44_1440_202201182114", "LE2125_11_C.44", "US", "US_OnePlus", "10100001", "NA"),
            Build("OnePlus9TMO", "LE2117", "LE2117_11.C.16_0160_202203101939", "LE2117_11_C.16", null, "US_OnePlus", "10010001", "US"),
            Build("GN2200", "GN2200", "GN2200_11.A.03_0030_202203042031", "GN2200_11_A.03", null, "US_OnePlus", "10100011", "US"),
            Build("OPG07_jp_kdi", "OPG07", "OPG07_11.C.40_1400_202611051704", "OPG07_17.0.1.200(EX01)", "JP", null, "10001001", "JP"),
            Build("RMX5051RU", "RMX5051", "RMX5051_11.A.27_0270_202412250216", "RMX5051_15.0.0.500(EX01)", "RU", null, "00110111", "RU"),
            Build("CPH2305", "CPH2305", "CPH2305_11.C.01_1010_202205061959", "CPH2305_11_C.01", null, "OCA_all", "10100101", "OCA"),
            Build("OnePlus7T", "HD1905", "OnePlus7TOxygen_13.W.01_GLO_001_2003061944", "HD1905_14_200306", region = null),
        ) + listOf(
            "TW" to "00011010", "SG" to "00101100", "MY" to "00111000", "TH" to "00111001", "VN" to "00111100",
            "ID" to "00110011", "PH" to "00111110", "KZ" to "01011010", "SA" to "10000011",
        ).map { (code, nvId) ->
            // One phone, sold in nine regions under one name and one version.
            Build("CPH2505", "CPH2505", "CPH2505_11.C.44_1440_202411141822", "CPH2505_14.0.0.1310(EX01)", null, "${code}_all", nvId, code)
        }
    }
}
