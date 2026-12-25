package com.desmond.ofd.device

import com.desmond.ofd.backend.realmeota.data.Region

/**
 * The region a phone's firmware was built for, named as danielspringer's catalogue names it:
 * CN, IN, EU, NA, GLO, TW, SG, ...
 */
@JvmInline
value class SaleRegion(val code: String) {

    /** The OPPO update server for this region. */
    val server: Region
        get() = when (code) {
            "CN" -> Region.CN
            "IN" -> Region.IN
            "EU" -> Region.EU
            else -> Region.GL
        }

    companion object {
        val CHINA = SaleRegion("CN")

        /** The NV id of US phones without a carrier, the only ones the catalogue's NA builds are for. */
        private const val US_OPEN_MARKET_NV_ID = "10100001"

        /** What each known `ro.build.oplus_nv_id` stands for, in the firmware's own region codes. */
        private val CODE_BY_NV_ID = mapOf(
            "10010111" to "CN",
            "00011011" to "IN",
            "01000100" to "EUEX",
            "10100111" to "ROW",
            US_OPEN_MARKET_NV_ID to "US",
            "10100011" to "US",
            "10010001" to "US",
            "00011010" to "TW",
            "00101100" to "SG",
            "00111000" to "MY",
            "00111001" to "TH",
            "00111100" to "VN",
            "00110011" to "ID",
            "00111110" to "PH",
            "10001001" to "JP",
            "10100101" to "OCA",
            "00110111" to "RU",
            "01011010" to "KZ",
            "10000011" to "SA",
        )

        /**
         * Reads the region from the firmware: its region mark, else its region type up to the
         * underscore, else its NV id. Null when none of them names one. A guess here would offer
         * the phone another region's build.
         */
        internal fun ofFirmware(regionMark: String?, regionType: String?, nvId: String?): SaleRegion? {
            val id = nvId?.trim()
            val firmwareCode = readCode(regionMark)
                ?: readCode(regionType?.substringBefore('_'))
                ?: CODE_BY_NV_ID[id]
                ?: return null
            return SaleRegion(
                when (firmwareCode) {
                    "EUEX" -> "EU"
                    "ROW", "GL", "EX" -> "GLO"
                    // US carriers get builds of their own, which the catalogue does not have.
                    "US" -> if (id == US_OPEN_MARKET_NV_ID) "NA" else "US"
                    else -> firmwareCode
                },
            )
        }

        private fun readCode(raw: String?): String? = raw?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
    }
}
