package com.desmond.ofd.backend.realmeota.data

/**
 * The servers of OPPO's `update/v3` endpoint. Phones sold elsewhere than in China, India and the
 * EU all use [GL]; [com.desmond.ofd.device.SaleRegion.server] picks the one for a phone.
 */
enum class Region(val code: Int, val label: String) {
    GL(0, "GL"),
    CN(1, "CN"),
    IN(2, "IN"),
    EU(3, "EU");

    companion object {
        fun fromCode(code: Int): Region = entries.firstOrNull { it.code == code } ?: GL
    }
}
