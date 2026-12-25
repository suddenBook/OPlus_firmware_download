package com.desmond.ofd.backend.danielspringer

import com.desmond.ofd.backend.BuildVersion
import com.desmond.ofd.device.SaleRegion
import com.desmond.ofd.firmware.FirmwareSource
import com.desmond.ofd.firmware.FirmwareUrlProbe
import com.desmond.ofd.firmware.FirmwareUrlProbeResult
import com.desmond.ofd.firmware.LinkProblem
import com.desmond.ofd.firmware.firmwareSourceFor
import com.desmond.ofd.firmware.parseFirmwareUrlExpiresEpochSeconds
import com.desmond.ofd.http.RequestTrouble

/** What the danielspringer backend found, or why it found nothing. */
sealed interface DanielspringerLookup {
    data class Found(
        val versionName: String,
        /** The label the catalog lists the build under, which is always the phone's own region. */
        val region: SaleRegion,
        val source: FirmwareSource,
        val displayUrl: String,
        val sizeBytes: Long,
        val md5: String?,
        val securityPatch: String?,
        val realOtaVersion: String?,
        val expiresAtEpochSeconds: Long?,
        /** The catalog also has an entry that the app cannot read and that may be newer. */
        val isIncomplete: Boolean = false,
    ) : DanielspringerLookup

    sealed interface Failed : DanielspringerLookup

    /** The phone does not say which region its firmware is for, so the site was not asked. */
    data object RegionUnreadable : Failed

    data object ModelNotListed : Failed

    /** The catalog has the model, but only for these [regions], whose builds must not stand in. */
    data class OtherRegionsOnly(val regions: List<SaleRegion>) : Failed

    /** The site could not be reached, or answered with an error status. */
    data class RequestFailed(val trouble: RequestTrouble) : Failed

    /** The site answered with something the app cannot read. [detail] is for the diagnostics report. */
    data class UnreadableAnswer(val detail: String) : Failed

    /**
     * The build [offered] is listed, but its link could not be verified to serve the complete package.
     * [isIncomplete] says the same as for [Found].
     */
    data class LinkUnverified(
        val problem: LinkProblem,
        val offered: BuildVersion,
        val isIncomplete: Boolean = false,
    ) : Failed
}

/** The danielspringer backend: finds the phone's newest build through [DanielspringerApi] and checks its link. */
class DanielspringerSource internal constructor(
    private val api: DanielspringerApi = DanielspringerApi(),
    private val probe: FirmwareUrlProbe = FirmwareUrlProbe(),
) {
    /**
     * The newest build of [model] for [region], which is null when the phone does not name one. [onOffer] gets the build
     * that the catalog has before its link is checked, because that can take longer than the caller waits.
     */
    suspend fun latest(model: String, region: SaleRegion?, onOffer: (BuildVersion) -> Unit = {}): DanielspringerLookup {
        if (region == null) return DanielspringerLookup.RegionUnreadable
        return when (val result = api.latest(model, region)) {
            is DanielspringerApiResult.Found -> {
                onOffer(result.release.build)
                resolveApiRelease(result.release, result.isIncomplete)
            }
            is DanielspringerApiResult.Failed -> result.reason
        }
    }

    /**
     * Resolve the catalog URL and check liveness and identity. Size and MD5 are optional in
     * the API; retain its checksum even on CDN edges that don't expose a checksum header.
     */
    private suspend fun resolveApiRelease(release: DanielspringerRelease, isIncomplete: Boolean): DanielspringerLookup =
        when (val probed = probe.probe(
            release.sourceUrl,
            expectedSize = release.sizeBytes?.takeIf { it > 0 } ?: -1L,
            expectedMd5 = release.md5,
        )) {
            is FirmwareUrlProbeResult.Success -> DanielspringerLookup.Found(
                versionName = release.version,
                region = SaleRegion(release.region),
                source = firmwareSourceFor(release.sourceUrl),
                displayUrl = probed.resolvedUrl,
                sizeBytes = probed.totalSize,
                md5 = release.md5?.trim() ?: probed.md5,
                securityPatch = release.securityPatch,
                realOtaVersion = release.otaVersion,
                expiresAtEpochSeconds = parseFirmwareUrlExpiresEpochSeconds(probed.resolvedUrl),
                isIncomplete = isIncomplete,
            )
            is FirmwareUrlProbeResult.Failure ->
                DanielspringerLookup.LinkUnverified(probed.problem, release.build, isIncomplete)
        }
}
