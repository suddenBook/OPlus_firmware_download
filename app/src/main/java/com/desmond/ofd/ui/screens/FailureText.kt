package com.desmond.ofd.ui.screens

import android.content.res.Resources
import com.desmond.ofd.R
import com.desmond.ofd.backend.danielspringer.DanielspringerLookup
import com.desmond.ofd.backend.realmeota.RealmeOtaProblem
import com.desmond.ofd.device.SaleRegion
import com.desmond.ofd.diag.DeviceDiagnostics
import com.desmond.ofd.firmware.LinkProblem
import com.desmond.ofd.firmware.isTransient
import com.desmond.ofd.http.RequestTrouble
import com.desmond.ofd.http.isTransient

/**
 * The reason in the user's words, and what the user can do about it if there is something. The
 * technical reason goes into the diagnostics report.
 */
internal fun Resources.failureText(failure: BackendOutcome.Failure, device: DeviceDiagnostics): String {
    val text = when (val reason = failure.reason) {
        is FailureReason.RealmeOta -> realmeOtaText(reason.problem)
        is FailureReason.Danielspringer -> danielspringerText(reason.problem, device)
        FailureReason.ModelUnreadable -> getString(R.string.backend_error_model_unreadable)
        is FailureReason.OtherModel -> getString(R.string.backend_error_other_model, reason.versionName)
        FailureReason.TookTooLong -> getString(R.string.backend_error_took_too_long)
        is FailureReason.Unexpected -> getString(R.string.backend_error_unexpected)
    }
    val build = failure.offered ?: return text
    return getString(R.string.backend_error_about_build, firmwareVersion(build.name), text)
}

private fun Resources.realmeOtaText(problem: RealmeOtaProblem): String = when (problem) {
    RealmeOtaProblem.OtaVersionUnreadable -> getString(R.string.backend_error_version_unreadable)
    // It can be the NV id alone that is missing, next to a region that the device card shows.
    RealmeOtaProblem.RegionUnreadable -> getString(R.string.backend_error_region_code_unreadable)
    is RealmeOtaProblem.Request -> troubleText(problem.trouble)
    RealmeOtaProblem.NoPackage -> getString(R.string.backend_error_no_package)
    // OPPO's own codes look like HTTP errors, but are none.
    is RealmeOtaProblem.Refused -> problem.code?.let { getString(R.string.backend_error_oppo_error, it) }
        ?: getString(R.string.backend_error_oppo_refused, problem.text.orEmpty())
    is RealmeOtaProblem.UnexpectedAnswer -> getString(R.string.backend_error_unreadable_answer)
    is RealmeOtaProblem.OtherRegion -> getString(R.string.backend_error_other_region)
    RealmeOtaProblem.RegionUnconfirmed -> getString(R.string.backend_error_region_unconfirmed)
    RealmeOtaProblem.AttestationRequired -> getString(R.string.backend_error_gka_required)
    RealmeOtaProblem.NoLink -> getString(R.string.backend_error_no_link)
    is RealmeOtaProblem.Link -> linkText(problem.problem)
}

private fun Resources.danielspringerText(problem: DanielspringerLookup.Failed, device: DeviceDiagnostics): String =
    when (problem) {
        DanielspringerLookup.RegionUnreadable -> getString(R.string.backend_error_region_unreadable)
        DanielspringerLookup.ModelNotListed ->
            getString(R.string.backend_error_model_not_in_catalog, device.modelCode)
        // US phones with a carrier count as a region of their own, but for their users that is North America, too.
        is DanielspringerLookup.OtherRegionsOnly if device.region == "US" && SaleRegion("NA") in problem.regions ->
            getString(R.string.backend_error_us_carrier, device.modelCode)
        is DanielspringerLookup.OtherRegionsOnly -> getString(
            R.string.backend_error_other_regions_only,
            device.modelCode,
            problem.regions.joinToString(getString(R.string.list_separator)) { regionName(it.code) },
            regionName(device.region),
        )
        is DanielspringerLookup.RequestFailed -> troubleText(problem.trouble)
        is DanielspringerLookup.UnreadableAnswer -> getString(R.string.backend_error_unreadable_answer)
        is DanielspringerLookup.LinkUnverified -> linkText(problem.problem)
    }

/** The code of a region says enough, except the one of North America, which reads like "not available". */
internal fun Resources.regionName(code: String): String =
    if (code == "NA") getString(R.string.region_north_america) else code

internal fun Resources.linkText(problem: LinkProblem): String = when (problem) {
    is LinkProblem.Request ->
        getString(R.string.backend_error_download_link_unverified, troubleText(problem.trouble))
    is LinkProblem.AntiLeech -> getString(R.string.backend_error_antileech_rejected, problem.code)
    LinkProblem.PackageGone -> getString(R.string.backend_error_package_gone)
    is LinkProblem.GateError -> getString(
        if (problem.isTransient) R.string.backend_error_gate_trouble else R.string.download_error_gate, problem.code,
    )
    is LinkProblem.WrongSize -> getString(R.string.backend_error_wrong_size)
    LinkProblem.ChecksumMismatch -> getString(R.string.backend_error_wrong_checksum)
    is LinkProblem.Malformed -> getString(R.string.backend_error_bad_link)
}

internal fun Resources.troubleText(trouble: RequestTrouble): String = when (trouble) {
    RequestTrouble.Offline -> getString(R.string.backend_error_offline)
    RequestTrouble.Timeout -> getString(R.string.backend_error_timeout)
    is RequestTrouble.Connection -> getString(R.string.backend_error_connection)
    is RequestTrouble.Http -> when {
        trouble.code == 408 -> getString(R.string.backend_error_timeout)
        trouble.code == 429 -> getString(R.string.backend_error_rate_limit, waitInMinutes(trouble))
        trouble.isTransient -> getString(R.string.backend_error_server, trouble.code)
        trouble.code == 403 -> getString(R.string.backend_error_refused, trouble.code, waitInMinutes(trouble))
        else -> getString(R.string.backend_error_http, trouble.code)
    }
}

/**
 * How long to leave a server alone that has refused: as long as it asks for, but at least 5 minutes
 * and at most an hour. The app itself remembers the refusals of danielspringer.at and the 429 of OPPO's
 * update server and does not ask again, whatever the network.
 */
private fun waitInMinutes(refusal: RequestTrouble.Http): String =
    ((refusal.retryAfterSeconds ?: 0) + 59).div(60).coerceIn(5, 60).toString()
