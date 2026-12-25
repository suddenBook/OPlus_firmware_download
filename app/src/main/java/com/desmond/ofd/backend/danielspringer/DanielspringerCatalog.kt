package com.desmond.ofd.backend.danielspringer

import com.desmond.ofd.device.SaleRegion
import kotlinx.serialization.json.Json
import org.jsoup.Jsoup

/**
 * Parses the form HTML at `https://roms.danielspringer.at/index.php?view=ota` and exposes
 *
 *  - [devices] — the raw catalog from the `<select#device data-devices=...>` JSON attribute,
 *    keyed by site device label (e.g. `OP 15`) → site region (e.g. `CN`) → list of display names
 *    (e.g. `PLK110_16.0.7.206(CN01)`).
 *  - [siteForModel] — inverse mapping from a model code (`PLK110`) + a [SaleRegion] to the
 *    site-specific `(deviceLabel, regionLabel)` pair we need to POST.
 *  - [versionIndexFor] — locate a specific display name's index in the list (0 = newest).
 */
class DanielspringerCatalog(val devices: Map<String, Map<String, List<String>>>) {

    /** Pre-built inverse: `modelCode` → ([siteDevice], [siteRegion]). */
    private val byModel: Map<String, Pair<String, String>> = buildMap {
        for ((siteDevice, regions) in devices) {
            for ((siteRegion, displayNames) in regions) {
                for (display in displayNames) {
                    val model = display.substringBefore('_')
                    if (model.isNotEmpty() && model !in this) {
                        put(model, siteDevice to siteRegion)
                    }
                }
            }
        }
    }

    /** The site's `(device, region)` labels for a model, or null when it has none for [region]. */
    fun siteForModel(model: String, region: SaleRegion): Pair<String, String>? {
        val cached = byModel[model] ?: return null
        if (cached.second == region.code) return cached
        // The first listing found was for another region; the same device may list this one too.
        val (siteDevice, _) = cached
        val listed = devices[siteDevice]?.get(region.code)?.any { it.startsWith("${model}_") } == true
        return if (listed) siteDevice to region.code else null
    }

    /** Index of [displayName] inside `devices[siteDevice][siteRegion]`, or -1 if absent. */
    fun versionIndexFor(siteDevice: String, siteRegion: String, displayName: String): Int =
        devices[siteDevice]?.get(siteRegion)?.indexOf(displayName) ?: -1

    /** Total number of unique model codes recognized. */
    val modelCount: Int get() = byModel.size

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        /**
         * Parse the form HTML into a catalog.
         *
         * Degrades to an empty catalog rather than throwing: a markup change should surface as
         * "this model isn't listed", which callers already handle, instead of an exception that
         * has to be caught correctly at every call site. Callers should treat [modelCount] of 0
         * as a parse failure and decline to cache it.
         */
        fun parse(formHtml: String): DanielspringerCatalog {
            val raw = Jsoup.parse(formHtml).selectFirst("select#device")?.attr("data-devices")
            if (raw.isNullOrBlank()) return DanielspringerCatalog(emptyMap())
            val parsed = runCatching {
                json.decodeFromString<Map<String, Map<String, List<String>>>>(raw)
            }.getOrElse { emptyMap() }
            return DanielspringerCatalog(parsed)
        }
    }
}
