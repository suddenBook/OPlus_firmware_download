package com.desmond.ofd.backend.danielspringer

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

    /** The build [offeredVersion] is listed, but its link could not be verified to serve the complete package. */
    data class LinkUnverified(val problem: LinkProblem, val offeredVersion: String) : Failed
}

/** The danielspringer backend: finds the phone's newest build through [DanielspringerApi] and checks its link. */
class DanielspringerSource internal constructor(
    private val api: DanielspringerApi = DanielspringerApi(),
    private val probe: FirmwareUrlProbe = FirmwareUrlProbe(),
) {
    /** The newest build of [model] for [region], which is null when the phone does not name one. */
    suspend fun latest(model: String, region: SaleRegion?): DanielspringerLookup {
        if (region == null) return DanielspringerLookup.RegionUnreadable
        return when (val result = api.latest(model, region)) {
            is DanielspringerApiResult.Found -> resolveApiRelease(result.release)
            is DanielspringerApiResult.Failed -> result.reason
        }
    }

    /**
     * Resolve the catalog URL and check liveness and identity. Size and MD5 are optional in
     * the API; retain its checksum even on CDN edges that don't expose a checksum header.
     */
    private suspend fun resolveApiRelease(release: DanielspringerRelease): DanielspringerLookup =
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
                md5 = release.md5?.trim()?.takeIf { it.isNotBlank() } ?: probed.md5,
                securityPatch = release.securityPatch?.takeIf { it.isNotBlank() },
                realOtaVersion = release.otaVersion?.takeIf { it.isNotBlank() },
                expiresAtEpochSeconds = parseFirmwareUrlExpiresEpochSeconds(probed.resolvedUrl),
            )
            is FirmwareUrlProbeResult.Failure -> DanielspringerLookup.LinkUnverified(probed.problem, release.version)
        }
}
