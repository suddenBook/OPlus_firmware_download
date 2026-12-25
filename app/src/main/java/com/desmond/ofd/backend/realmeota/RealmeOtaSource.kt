package com.desmond.ofd.backend.realmeota

import com.desmond.ofd.backend.BuildVersion
import com.desmond.ofd.backend.realmeota.data.OtaRequestParams
import com.desmond.ofd.backend.realmeota.data.OtaResponseDto
import com.desmond.ofd.backend.realmeota.data.Region
import com.desmond.ofd.backend.realmeota.network.OtaResult
import com.desmond.ofd.backend.realmeota.network.RealmeOtaClient
import com.desmond.ofd.backend.realmeota.network.RealmeOtaDownloadSelection
import com.desmond.ofd.backend.realmeota.network.RealmeOtaDownloadSelector
import com.desmond.ofd.device.DeviceSnapshot
import com.desmond.ofd.firmware.FirmwareSource
import com.desmond.ofd.firmware.FirmwareUrlProbe
import com.desmond.ofd.firmware.FirmwareUrlProbeResult
import com.desmond.ofd.firmware.LinkProblem
import com.desmond.ofd.firmware.firmwareSourceFor
import com.desmond.ofd.firmware.isTransient
import com.desmond.ofd.firmware.parseFirmwareUrlExpiresEpochSeconds
import com.desmond.ofd.http.LastRefusal
import com.desmond.ofd.http.RequestTrouble

/** What OPPO's update server has for the phone, or why nothing can be offered. */
sealed interface RealmeOtaLookup {

    /**
     * A build for the phone's region with a link that was verified to serve the complete package.
     * It can be the installed build or an older one.
     */
    data class Found(
        /** Comparable display version, e.g. `PLK110_17.0.2.301(CN01)`. */
        val versionName: String,
        val source: FirmwareSource,
        val displayUrl: String,
        val sizeBytes: Long,
        val md5: String?,
        val securityPatch: String?,
        /** OPPO's internal version, e.g. `PLK110_11.C.86_1860_202611250553`. */
        val realOtaVersion: String?,
        val expiresAtEpochSeconds: Long?,
    ) : RealmeOtaLookup

    /** [offered] is the build that OPPO offered, if it offered one. */
    data class Failed(
        val problem: RealmeOtaProblem,
        val offered: BuildVersion? = null,
    ) : RealmeOtaLookup
}

/**
 * The realme-ota backend: asks OPPO's update server for this phone's firmware and checks the link of
 * the build it offers.
 */
class RealmeOtaSource internal constructor(
    private val query: suspend (OtaRequestParams) -> OtaResult = RealmeOtaClient()::query,
    private val probe: FirmwareUrlProbe = FirmwareUrlProbe(),
    now: () -> Long = System::currentTimeMillis,
) {
    /** OPPO's last answer that it gets too many requests. */
    private val refusal = LastRefusal(now)

    /**
     * What OPPO has for the phone. [onOffer] gets the build that OPPO offers before its links are checked, because that
     * can take longer than the caller waits.
     */
    suspend fun latest(snapshot: DeviceSnapshot, onOffer: (BuildVersion) -> Unit = {}): RealmeOtaLookup {
        // It is sent in an HTTP header, which holds printable ASCII only.
        val installed = snapshot.otaVersion?.trim()
            ?.takeIf { it.isNotEmpty() && it.all { char -> char in ' '..'~' } }
            ?: return RealmeOtaLookup.Failed(RealmeOtaProblem.OtaVersionUnreadable)
        val server = snapshot.saleRegion?.server
            ?: return RealmeOtaLookup.Failed(RealmeOtaProblem.RegionUnreadable)
        val nvId = nvIdOf(snapshot, server)
            ?: return RealmeOtaLookup.Failed(RealmeOtaProblem.RegionUnreadable)

        val answer = ask(
            OtaRequestParams(
                model = snapshot.productName,
                otaVersion = installed,
                ruiVersion = snapshot.ruiVersion,
                nvIdentifier = nvId,
                region = server,
            ),
        )
        return when (answer) {
            is OtaResult.Success -> verify(answer.response, nvId, onOffer)
            is OtaResult.Failure -> RealmeOtaLookup.Failed(answer.problem)
        }
    }

    /**
     * Asks as the installed build, which makes OPPO follow its upgrade path for that build. A phone
     * with the newest build gets no package that way. Only then is OPPO asked again, as the lowest
     * version of the phone's branch. What it offers there is usually the installed build, but it can
     * be an older one. Every other answer is final: a further question could replace a newer build
     * by an older one, and OPPO limits how often its servers can be asked.
     */
    private suspend fun ask(asInstalled: OtaRequestParams): OtaResult {
        val answer = askUnlessRefused(asInstalled)
        if (answer != OtaResult.Failure(RealmeOtaProblem.NoPackage)) return answer
        val baseline = baselineOf(asInstalled.otaVersion)?.takeIf { it != asInstalled.otaVersion }
            ?: return answer
        return askUnlessRefused(asInstalled.copy(otaVersion = baseline))
    }

    private suspend fun askUnlessRefused(question: OtaRequestParams): OtaResult {
        refusal.current()?.let { return OtaResult.Failure(RealmeOtaProblem.Request(it)) }
        val answer = query(question)
        val trouble = ((answer as? OtaResult.Failure)?.problem as? RealmeOtaProblem.Request)?.trouble as? RequestTrouble.Http
        if (trouble?.code == 429) refusal.note(trouble)
        return answer
    }

    /** From here on the result is about the offered build, whatever turns out to be wrong with it. */
    private suspend fun verify(response: OtaResponseDto, nvId: String, onOffer: (BuildVersion) -> Unit): RealmeOtaLookup {
        val selected = when (val selection = RealmeOtaDownloadSelector.select(response, nvId)) {
            is RealmeOtaDownloadSelection.Success -> selection
            is RealmeOtaDownloadSelection.Failure ->
                return RealmeOtaLookup.Failed(selection.problem, response.build)
        }
        response.build?.let(onOffer)
        val problems = selected.downloadUrls.map { url ->
            when (val probed = probe.probe(url, expectedSize = selected.sizeBytes, expectedMd5 = selected.md5)) {
                // Keep the URL that actually worked, not the resolved one: it is the gate, and
                // re-hitting it is what lets the download survive its own signature expiring.
                is FirmwareUrlProbeResult.Success -> return RealmeOtaLookup.Found(
                    versionName = selected.versionName,
                    source = firmwareSourceFor(url),
                    displayUrl = probed.resolvedUrl,
                    sizeBytes = probed.totalSize,
                    md5 = selected.md5 ?: probed.md5,
                    securityPatch = selected.securityPatch,
                    realOtaVersion = selected.realOtaVersion,
                    expiresAtEpochSeconds = parseFirmwareUrlExpiresEpochSeconds(probed.resolvedUrl),
                )
                is FirmwareUrlProbeResult.Failure -> probed.problem
            }
        }
        // A problem that may pass matters most, and the package is gone only if every link says so.
        val problem = problems.firstOrNull { it.isTransient }
            ?: problems.firstOrNull { it != LinkProblem.PackageGone }
            ?: LinkProblem.PackageGone
        return RealmeOtaLookup.Failed(RealmeOtaProblem.Link(problem), response.build)
    }

    private companion object {
        /** The form of `ro.build.oplus_nv_id`, which tells the regional variants of a model apart. */
        val NV_ID = Regex("[01]{8}")

        /**
         * The NV id to ask with: the phone's own, or if it has none (blank or `0`), the usual one of
         * the region, provided that the server is for a single region. A value of an unknown form is
         * not replaced, because it may stand for another variant.
         */
        fun nvIdOf(snapshot: DeviceSnapshot, server: Region): String? {
            val own = snapshot.nvId?.trim()
            if (!own.isNullOrEmpty() && own != "0") return own.takeIf(NV_ID::matches)
            return when (server) {
                Region.CN -> "10010111"
                Region.IN -> "00011011"
                Region.EU -> "01000100"
                Region.GL -> null
            }
        }

        /** The model and branch of an OTA version, e.g. `PLK110_11.C` in `PLK110_11.C.86_1860_202611250553`. */
        val BRANCH = Regex("""^(.+_\d+\.[A-Z]+)\.""")

        /** The lowest version of the branch that [otaVersion] belongs to, or null if it names none. */
        fun baselineOf(otaVersion: String): String? =
            BRANCH.find(otaVersion)?.let { "${it.groupValues[1]}.00_0001_100000000000" }
    }
}
