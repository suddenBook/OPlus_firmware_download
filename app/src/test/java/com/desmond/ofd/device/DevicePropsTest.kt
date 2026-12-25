package com.desmond.ofd.device

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemProperties

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DevicePropsTest {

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
