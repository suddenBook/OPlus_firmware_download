package com.desmond.ofd.backend.danielspringer

import com.desmond.ofd.device.SaleRegion
import com.desmond.ofd.firmware.FirmwareSource
import com.desmond.ofd.firmware.FirmwareUrlProbe
import com.desmond.ofd.firmware.FirmwareUrlProbeResult
import com.desmond.ofd.firmware.firmwareSourceFor
import com.desmond.ofd.firmware.parseFirmwareUrlExpiresEpochSeconds
import com.desmond.ofd.firmware.technicalDetail

/** What the danielspringer backend found, or why it found nothing. */
sealed interface DanielspringerLookup {
    data class Found(
        val versionName: String,
        val source: FirmwareSource,
        val displayUrl: String?,
        val sizeBytes: Long,
        val md5: String?,
        val securityPatch: String?,
        val realOtaVersion: String?,
        val expiresAtEpochSeconds: Long?,
    ) : DanielspringerLookup

    data class Failed(val detail: String) : DanielspringerLookup
}

/** The danielspringer backend: finds the phone's newest build through [DanielspringerApi] and checks its link. */
class DanielspringerSource internal constructor(
    private val api: DanielspringerApi = DanielspringerApi(),
    private val probe: FirmwareUrlProbe = FirmwareUrlProbe(),
) {
    suspend fun latest(model: String, region: SaleRegion): DanielspringerLookup =
        when (val result = api.latest(model, region)) {
            is DanielspringerApiResult.Found -> resolveApiRelease(result.release)
            is DanielspringerApiResult.OtherRegionsOnly -> DanielspringerLookup.Failed(result.detail)
            is DanielspringerApiResult.Unreachable -> DanielspringerLookup.Failed(result.detail)
            is DanielspringerApiResult.Unusable -> DanielspringerLookup.Failed(result.detail)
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
                source = firmwareSourceFor(release.sourceUrl),
                displayUrl = probed.resolvedUrl,
                sizeBytes = probed.totalSize,
                md5 = release.md5?.trim()?.takeIf { it.isNotBlank() } ?: probed.md5,
                securityPatch = release.securityPatch?.takeIf { it.isNotBlank() },
                realOtaVersion = release.otaVersion.takeIf { it.isNotBlank() },
                expiresAtEpochSeconds = parseFirmwareUrlExpiresEpochSeconds(probed.resolvedUrl),
            )
            is FirmwareUrlProbeResult.Failure ->
                DanielspringerLookup.Failed("download link could not be verified: ${probed.problem.technicalDetail()}")
        }
}
