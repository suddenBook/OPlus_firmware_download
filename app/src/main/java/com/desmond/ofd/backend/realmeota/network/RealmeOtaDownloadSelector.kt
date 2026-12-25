package com.desmond.ofd.backend.realmeota.network

import com.desmond.ofd.backend.realmeota.RealmeOtaProblem
import com.desmond.ofd.backend.realmeota.data.OtaResponseDto
import com.desmond.ofd.firmware.MIN_FULL_FIRMWARE_BYTES

internal object RealmeOtaDownloadSelector {

    /** Picks the package from [response], which OPPO gave to a phone with the NV id [nvId]. */
    fun select(response: OtaResponseDto, nvId: String): RealmeOtaDownloadSelection {
        val packet = response.components.firstOrNull()?.componentPackets
            ?: return RealmeOtaDownloadSelection.Failure(RealmeOtaProblem.NoPackage)

        regionProblem(response.nvId16, nvId)?.let { return RealmeOtaDownloadSelection.Failure(it) }

        // GKA mode: the CDN requires a hardware-attested signature this client can't produce.
        // Fail fast with a clear reason instead of hitting the anti-leech gate and reporting a
        // generic error.
        if (response.gkaReq == 1) {
            return RealmeOtaDownloadSelection.Failure(RealmeOtaProblem.AttestationRequired)
        }

        // A full package is a single component. Of several, the first would be only a part of the
        // firmware.
        if (response.components.size > 1) {
            return RealmeOtaDownloadSelection.Failure(
                RealmeOtaProblem.UnexpectedAnswer("${response.components.size} components instead of one"),
            )
        }

        val downloadUrls = listOfNotNull(
            packet.manualUrl?.takeIf { it.isNotBlank() },
            packet.url.takeIf { it.isNotBlank() },
        ).distinct()
        if (downloadUrls.isEmpty()) {
            return RealmeOtaDownloadSelection.Failure(RealmeOtaProblem.NoLink)
        }

        val sizeBytes = packet.size.toLongOrNull()
        if (sizeBytes == null || sizeBytes < MIN_FULL_FIRMWARE_BYTES) {
            return RealmeOtaDownloadSelection.Failure(
                RealmeOtaProblem.UnexpectedAnswer("package size ${sizeBytes ?: "is not a number"}"),
            )
        }

        return RealmeOtaDownloadSelection.Success(
            versionName = response.buildName?.takeIf { it.isNotBlank() }
                ?: return RealmeOtaDownloadSelection.Failure(RealmeOtaProblem.UnexpectedAnswer("no version name")),
            realOtaVersion = response.realOtaVersion,
            downloadUrls = downloadUrls,
            sizeBytes = sizeBytes,
            md5 = packet.md5.trim().takeIf { it.isNotBlank() },
            securityPatch = response.securityPatch,
        )
    }

    /**
     * Why the build is not known to be for the region that [nvId] stands for; null when it is. Only
     * the NV id can tell, because builds for all regions outside China are named alike.
     */
    private fun regionProblem(nvId16: String?, nvId: String): RealmeOtaProblem? {
        // OPPO's answers give the NV id in hexadecimal: 10010111 is NV97.
        val offeredFor = nvId16?.trim()?.removePrefix("NV")?.toIntOrNull(16)
            ?: return RealmeOtaProblem.RegionUnconfirmed
        return if (offeredFor == nvId.toInt(2)) null else RealmeOtaProblem.OtherRegion(nvId16)
    }
}

internal sealed interface RealmeOtaDownloadSelection {
    data class Success(
        val versionName: String,
        val realOtaVersion: String?,
        val downloadUrls: List<String>,
        val sizeBytes: Long,
        val md5: String?,
        val securityPatch: String?,
    ) : RealmeOtaDownloadSelection

    data class Failure(val problem: RealmeOtaProblem) : RealmeOtaDownloadSelection
}
