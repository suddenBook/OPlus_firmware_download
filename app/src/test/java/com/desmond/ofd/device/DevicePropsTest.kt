package com.desmond.ofd.device

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild
import org.robolectric.shadows.ShadowSystemProperties

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DevicePropsTest {

    @Test fun reads_each_fact_from_the_property_that_has_it() {
        ShadowBuild.setProduct("CPH2797EEA")
        ShadowBuild.setModel("CPH2797")
        ShadowBuild.setBrand("OPPO")
        ShadowBuild.setManufacturer("OPPO Electronics")
        for ((name, value) in listOf(
            "ro.build.version.ota" to "CPH2797_11.C.40_1400_202611051704",
            "ro.build.oplus_nv_id" to "01000100",
            "ro.build.version.realmeui" to "V8.0",
            "ro.build.version.oplusrom" to "V17.0.0",
            "ro.build.display.id" to "CPH2797_17.0.1.200(EX01)",
            "ro.vendor.oplus.market.enname" to "OPPO Find X9",
            "ro.vendor.oplus.market.name" to "Find X9",
            "ro.vendor.oplus.regionmark" to "EUEX",
            "ro.oplus.image.my_region.type" to "EUEX_all",
        )) ShadowSystemProperties.override(name, value)
        val expected = DeviceSnapshot(
            productName = "CPH2797EEA", brand = Brand.OPPO, model = "CPH2797", manufacturer = "OPPO Electronics",
            androidRelease = "13", sdkInt = 33, otaVersion = "CPH2797_11.C.40_1400_202611051704", nvId = "01000100",
            realmeUi = "V8.0", oplusRom = "V17.0.0", displayId = "CPH2797_17.0.1.200(EX01)", marketName = "OPPO Find X9",
            regionMark = "EUEX", regionType = "EUEX_all",
        )
        assertEquals(expected, DeviceProps.snapshot())

        ShadowSystemProperties.override("ro.vendor.oplus.market.enname", "")
        assertEquals("Find X9", DeviceProps.snapshot().marketName)
    }

    @Test fun the_region_comes_from_the_firmware_and_not_from_the_country_the_user_chose() {
        ShadowSystemProperties.override("persist.sys.oplus.region", "US")
        ShadowSystemProperties.override("ro.build.oplus_nv_id", "01000100")
        assertEquals(SaleRegion("EU"), DeviceProps.snapshot().saleRegion)

        ShadowSystemProperties.override("ro.oplus.image.my_region.type", "SG_all")
        assertEquals(SaleRegion("SG"), DeviceProps.snapshot().saleRegion)

        ShadowSystemProperties.override("ro.vendor.oplus.regionmark", "TW")
        assertEquals(SaleRegion("TW"), DeviceProps.snapshot().saleRegion)
    }
}
