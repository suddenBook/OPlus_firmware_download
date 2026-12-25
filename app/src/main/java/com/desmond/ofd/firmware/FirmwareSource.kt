package com.desmond.ofd.firmware

import kotlinx.serialization.Serializable

/**
 * Where a firmware package is fetched from — expressed as a *durable* address rather than as the
 * link it leads to.
 *
 * The links themselves are pre-signed and live only minutes, while a full package takes far
 * longer to download, so the thing worth remembering is whatever can mint a fresh link. Only
 * [Direct] cannot, which is why it is reserved for sources that hand over a terminal URL and
 * nothing else.
 */
@Serializable
sealed interface FirmwareSource {

    /**
     * An already-final URL with no way to renew it. The ones danielspringer lists for a few builds
     * never expire, because they are not signed.
     */
    @Serializable
    data class Direct(val url: String) : FirmwareSource

    /**
     * An OPPO `/downloadCheck` gate URL. Durable: each hit (with the anti-leech header) answers
     * with a redirect to a newly signed CDN link, so this can be re-resolved indefinitely.
     * Used by realme-ota and by danielspringer, whose catalog mostly stores such URLs.
     */
    @Serializable
    data class Gate(val gateUrl: String) : FirmwareSource
}

/**
 * Classify a URL. An OPPO `/downloadCheck` gate can be re-hit for a freshly signed link;
 * anything else is already terminal and cannot be renewed.
 */
internal fun firmwareSourceFor(url: String): FirmwareSource =
    if (FirmwareDownloadGate.isOplusDownloadGate(url)) {
        FirmwareSource.Gate(url)
    } else {
        FirmwareSource.Direct(url)
    }
