package com.desmond.ofd.device

import com.desmond.ofd.diag.DeviceDiagnostics

/**
 * A frozen read of a device's OTA-relevant system properties. Constructed by [DeviceProps.snapshot]
 * on a real device, or directly in tests with hand-picked values.
 *
 * Derived properties ([ruiVersion], [modelCode], [saleRegion]) use lazy evaluation so the data
 * class's [equals]/[hashCode]/[copy] contract stays based on raw inputs.
 */
data class DeviceSnapshot(
    /**
     * `ro.product.name`, by which OPPO's update server knows the phone. It can carry a region
     * suffix, e.g. `CPH2797EEA`; see [modelCode] for the bare code.
     */
    val productName: String,
    /** `ro.product.brand` — coerced to a [Brand] enum. */
    val brand: Brand,
    /** `ro.product.model`, e.g. `CPH2797`. */
    val model: String,
    val manufacturer: String,
    /** `Build.VERSION.RELEASE`, e.g. `"16"`. */
    val androidRelease: String,
    /** `Build.VERSION.SDK_INT`, e.g. 36. */
    val sdkInt: Int,
    /** `ro.build.version.ota`, e.g. `PLK110_11.A.63_0630_202605061316`. */
    val otaVersion: String? = null,
    /** `ro.build.oplus_nv_id`, e.g. `10010111`. */
    val nvId: String? = null,
    /** `ro.build.version.realmeui`, e.g. `V7.0`; realme phones only. */
    val realmeUi: String? = null,
    /** `ro.build.version.oplusrom`, e.g. `V16.1.0`. */
    val oplusRom: String? = null,
    /** `ro.build.display.id`, e.g. `PLK110_16.0.7.206(CN01)`. */
    val displayId: String? = null,
    /** `ro.vendor.oplus.market.enname` (English marketing name, e.g. `OnePlus 15`); localized fallback. */
    val marketName: String? = null,
    /** `ro.vendor.oplus.regionmark`, e.g. `CN` or `EUEX`. */
    val regionMark: String? = null,
    /** `ro.oplus.image.my_region.type`, e.g. `EUEX_all`. */
    val regionType: String? = null,
) {
    /** ColorOS generation inferred from props, with sensible fallbacks: 7 is ColorOS 16, 8 is ColorOS 17. */
    val ruiVersion: Int by lazy { deriveRuiVersion() }

    /** The bare model code, e.g. `CPH2797`, by which firmware catalogues list the phone. */
    val modelCode: String by lazy { modelCodeOf(otaVersion) ?: modelCodeOf(displayId) ?: model }

    /** The region the firmware was built for; null when it does not say. */
    val saleRegion: SaleRegion? by lazy { SaleRegion.ofFirmware(regionMark, regionType, nvId) }

    private fun deriveRuiVersion(): Int {
        // ro.build.version.realmeui names the generation itself, as in "V7.0" or "7".
        realmeUi?.let(::leadingNumber)?.takeIf { it >= 1 }?.let { return it }

        // OPPO/OnePlus often expose version.oplusrom = "V16.1.0" — major number maps:
        //   V11 → RUI 2, V12 → RUI 3, ..., V17 → RUI 8. No upper limit, so that a new
        //   ColorOS is asked for rather than refused.
        oplusRom?.let(::leadingNumber)?.takeIf { it >= 11 }?.let { return it - 9 }

        // SDK-level fallback (each Android release coincides with a RUI bump).
        return when {
            sdkInt >= 33 -> sdkInt - 29 // Android 13 → 4, ..., Android 17 → 8
            sdkInt in 31..32 -> 3 // Android 12 / 12L
            sdkInt == 30 -> 2   // Android 11
            else -> 1
        }
    }

    companion object {
        private val LEADING_NUMBER = Regex("""^\s*V?(\d+)""", RegexOption.IGNORE_CASE)

        private fun leadingNumber(version: String): Int? =
            LEADING_NUMBER.find(version)?.groupValues?.get(1)?.toIntOrNull()

        /** A model code in front of an underscore, e.g. `CPH2797` in `CPH2797_11.A.81_0810_202601070107`. */
        private val MODEL_CODE = Regex("""^([A-Z]+\d[A-Z0-9]*)_""")

        private fun modelCodeOf(buildName: String?): String? =
            buildName?.trim()?.let(MODEL_CODE::find)?.groupValues?.get(1)
    }
}

/**
 * Flatten a snapshot into the plain-value form the diagnostics report uses. Kept here so the
 * report module never has to know about device properties or read them itself.
 */
fun DeviceSnapshot.toDiagnostics(): DeviceDiagnostics = DeviceDiagnostics(
    model = productName,
    modelCode = modelCode,
    marketName = marketName,
    firmwareVersion = displayId,
    otaBuild = otaVersion,
    colorOsVersion = oplusRom,
    ruiVersion = ruiVersion,
    androidRelease = androidRelease,
    sdkInt = sdkInt,
    region = saleRegion?.code ?: "-",
    regionMark = regionMark,
    regionType = regionType,
    nvId = nvId,
)
