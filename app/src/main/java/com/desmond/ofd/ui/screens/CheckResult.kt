package com.desmond.ofd.ui.screens

import androidx.annotation.StringRes
import com.desmond.ofd.R
import com.desmond.ofd.backend.BackendId
import com.desmond.ofd.backend.BuildVersion
import com.desmond.ofd.backend.VersionRelation
import com.desmond.ofd.backend.VersionResolver
import com.desmond.ofd.backend.danielspringer.DanielspringerLookup
import com.desmond.ofd.backend.isForModel
import com.desmond.ofd.backend.pickWinner
import com.desmond.ofd.backend.realmeota.RealmeOtaProblem
import com.desmond.ofd.device.DeviceSnapshot
import com.desmond.ofd.device.toDiagnostics
import com.desmond.ofd.diag.DeviceDiagnostics
import com.desmond.ofd.firmware.FirmwareSource
import com.desmond.ofd.firmware.LinkProblem
import com.desmond.ofd.firmware.isTransient
import com.desmond.ofd.firmware.md5OrNull
import com.desmond.ofd.http.RequestTrouble
import kotlinx.serialization.Serializable

/** What one source has for the device. */
sealed interface BackendOutcome {
    /** The source also has something that the app cannot read and that may be newer. */
    val isIncomplete: Boolean

    @Serializable
    data class Success(
        /** Comparable display version, e.g. `PLK110_16.0.7.206(CN01)` (numeric, dotted). */
        val versionName: String,
        /** Durable handle used to (re)mint a download link — see [FirmwareSource]. */
        val source: FirmwareSource,
        /**
         * The link as resolved during the check, for display only. Pre-signed and short-lived, so
         * it must never be what the downloader uses.
         */
        val displayUrl: String,
        val sizeBytes: Long,
        val md5: String?,
        val securityPatch: String? = null,
        val expiresAtEpochSeconds: Long? = null,
        /**
         * Optional internal OPPO OTA version like `PLK110_11.A.63_0630_202605061316`. It carries the build
         * timestamp, and a number that is compared when [versionName] holds no version.
         */
        val realOtaVersion: String? = null,
        override val isIncomplete: Boolean = false,
    ) : BackendOutcome {
        val version: BuildVersion get() = BuildVersion(versionName, realOtaVersion)
    }

    /** [offered] is the build that the source has but cannot deliver, if there is one. */
    data class Failure(
        val reason: FailureReason,
        val offered: BuildVersion? = null,
        override val isIncomplete: Boolean = false,
    ) : BackendOutcome
}

/** Why a source has nothing to offer. [failureText] puts it into words for the screen. */
sealed interface FailureReason {
    data class RealmeOta(val problem: RealmeOtaProblem) : FailureReason

    data class Danielspringer(val problem: DanielspringerLookup.Failed) : FailureReason

    /** The device does not say which model it is, so the source was not asked. */
    data object ModelUnreadable : FailureReason

    /** The build that the source has is not one for the device's model. */
    data class OtherModel(val versionName: String) : FailureReason

    data object TookTooLong : FailureReason

    /** A fault that no source knows about. [detail] is for the diagnostics report. */
    data class Unexpected(val detail: String) : FailureReason
}

/**
 * Whether the source has left open if there is firmware to download: it was not asked, gave no
 * usable answer, or named a build whose link could not be checked.
 */
internal val FailureReason.leavesOpen: Boolean
    get() = when (this) {
        is FailureReason.RealmeOta -> when (problem) {
            RealmeOtaProblem.OtaVersionUnreadable, RealmeOtaProblem.RegionUnreadable, is RealmeOtaProblem.Request,
            is RealmeOtaProblem.Refused, is RealmeOtaProblem.UnexpectedAnswer -> true
            is RealmeOtaProblem.Link -> problem.problem.leavesOpen
            RealmeOtaProblem.NoPackage, is RealmeOtaProblem.OtherRegion, RealmeOtaProblem.RegionUnconfirmed,
            RealmeOtaProblem.AttestationRequired, RealmeOtaProblem.NoLink -> false
        }
        is FailureReason.Danielspringer -> when (problem) {
            DanielspringerLookup.RegionUnreadable, is DanielspringerLookup.RequestFailed,
            is DanielspringerLookup.UnreadableAnswer -> true
            is DanielspringerLookup.LinkUnverified -> problem.problem.leavesOpen
            DanielspringerLookup.ModelNotListed, is DanielspringerLookup.OtherRegionsOnly -> false
        }
        FailureReason.ModelUnreadable, FailureReason.TookTooLong, is FailureReason.Unexpected -> true
        is FailureReason.OtherModel -> false
    }

private val LinkProblem.leavesOpen: Boolean get() = this is LinkProblem.Request || isTransient

/** What kept a request from being answered, if that is the reason. */
private val FailureReason.trouble: RequestTrouble?
    get() = when (this) {
        is FailureReason.RealmeOta ->
            (problem as? RealmeOtaProblem.Request)?.trouble ?: (problem as? RealmeOtaProblem.Link)?.problem?.trouble
        is FailureReason.Danielspringer ->
            (problem as? DanielspringerLookup.RequestFailed)?.trouble ?: (problem as? DanielspringerLookup.LinkUnverified)?.problem?.trouble
        else -> null
    }

internal val LinkProblem.trouble: RequestTrouble? get() = (this as? LinkProblem.Request)?.trouble

/** What kept requests of the check from being answered. */
internal val HomeUiState.troubles: List<RequestTrouble>
    get() = (this as? HomeUiState.Result)?.outcomes().orEmpty()
        .mapNotNull { (_, outcome) -> (outcome as? BackendOutcome.Failure)?.reason?.trouble }

/** Both names of a build for the diagnostics report, because either of them can decide which build is newer. */
internal fun BuildVersion.inFull(): String = setOfNotNull(name, otaVersion).joinToString()

/** The reason as the source gave it, for the diagnostics report. */
internal fun BackendOutcome.Failure.technicalDetail(): String {
    val offer = offered?.let { ", offered ${it.inFull()}" }.orEmpty()
    return when (reason) {
        is FailureReason.RealmeOta -> "${reason.problem}$offer"
        is FailureReason.Danielspringer -> reason.problem.toString()
        else -> "$reason$offer"
    }
}

/**
 * What the answers of the sources mean for the device. Builds for another model do not count. The
 * newest of the others wins and is compared with the installed one.
 */
internal fun checkResult(
    snapshot: DeviceSnapshot,
    checkedAt: Long,
    realmeOta: BackendOutcome,
    danielspringer: BackendOutcome,
): HomeUiState.Result {
    fun BackendOutcome.ifForDevice(): BackendOutcome =
        if (this is BackendOutcome.Success && !isForModel(versionName, snapshot.modelCode)) {
            BackendOutcome.Failure(FailureReason.OtherModel(versionName))
        } else this

    val outcomes = mapOf(
        BackendId.REALME_OTA to realmeOta.ifForDevice(),
        BackendId.DANIELSPRINGER to danielspringer.ifForDevice(),
    )
    val device = snapshot.toDiagnostics()
    fun BuildVersion.isNewerThan(other: BuildVersion) = VersionResolver.relation(this, other) == VersionRelation.NEWER

    val builds = outcomes.mapNotNull { (id, outcome) -> (outcome as? BackendOutcome.Success)?.let { id to it.version } }
    // Two builds that cannot be compared with each other may still compare with the installed one.
    val winner = pickWinner(builds.filter { (_, build) -> build.isNewerThan(device.installed) }.ifEmpty { builds })
    val newest = outcomes[winner] as? BackendOutcome.Success
    val relation = newest?.let { VersionResolver.relation(it.version, device.installed) }
    // The best build that the user has or can have. A source may have named a newer one.
    val best = if (newest == null || relation == VersionRelation.OLDER) device.installed else newest.version
    val named = outcomes.values.mapNotNull { (it as? BackendOutcome.Failure)?.buildForRegion() }
        .filter { isForModel(it.name, snapshot.modelCode) && it.isNewerThan(best) }
        .maxWithOrNull(VersionResolver::compare)
    return HomeUiState.Result(
        marketingName = snapshot.marketName ?: snapshot.productName,
        device = device,
        checkedAt = checkedAt,
        realmeOta = outcomes.getValue(BackendId.REALME_OTA),
        danielspringer = outcomes.getValue(BackendId.DANIELSPRINGER),
        winner = winner,
        winnerOutcome = newest,
        relation = relation,
        outOfReach = named?.name,
    )
}

/** The build that a source has named but cannot deliver, unless there may be none for the device's region. */
private fun BackendOutcome.Failure.buildForRegion(): BuildVersion? = offered.takeUnless {
    when ((reason as? FailureReason.RealmeOta)?.problem) {
        is RealmeOtaProblem.OtherRegion, RealmeOtaProblem.RegionUnconfirmed, RealmeOtaProblem.NoPackage -> true
        else -> false
    }
}

private val DeviceDiagnostics.installed: BuildVersion get() = BuildVersion(firmwareVersion.orEmpty(), otaBuild)

/** What the row of a source says about its build, or null if it has none. */
@StringRes
internal fun HomeUiState.Result.rowLabel(id: BackendId): Int? {
    val build = outcomes().toMap()[id] as? BackendOutcome.Success ?: return null
    val newest = winnerOutcome ?: return null
    return when {
        // Nothing is offered, so the installed build is what the user will compare it with.
        relation == VersionRelation.OLDER -> when (VersionResolver.relation(build.version, device.installed)) {
            VersionRelation.OLDER -> R.string.backend_older_than_installed
            else -> R.string.backend_not_comparable
        }
        id == winner -> {
            val isRanked = outcomes().none { (_, other) ->
                other is BackendOutcome.Success && VersionResolver.relation(other.version, newest.version) == VersionRelation.UNKNOWN
            }
            if (isRanked) R.string.backend_newest else R.string.backend_not_comparable
        }
        else -> when (VersionResolver.relation(build.version, newest.version)) {
            VersionRelation.SAME ->
                if (isSameFile(build, newest)) R.string.backend_same_version else R.string.backend_same_version_other_file
            VersionRelation.OLDER -> R.string.backend_older
            else -> R.string.backend_not_comparable
        }
    }
}

/** False only if size or checksum prove the opposite. */
private fun isSameFile(a: BackendOutcome.Success, b: BackendOutcome.Success): Boolean {
    val md5 = md5OrNull(a.md5)
    val other = md5OrNull(b.md5)
    return a.sizeBytes == b.sizeBytes && (md5 == null || other == null || md5 == other)
}

/** The day the build was made, e.g. `2025-04-28`. */
internal fun buildDateOf(build: BackendOutcome.Success): String? {
    Regex("""_(\d{4})(\d{2})(\d{2})""").find(build.realOtaVersion ?: build.versionName)?.let {
        val (y, m, d) = it.destructured
        return "$y-$m-$d"
    }
    // The dated path segment only exists in the *resolved* CDN link, never in a gate URL. It is the
    // day of the upload, which can be some days later.
    Regex("""/component-ota/(\d{2})/(\d{2})/(\d{2})/""").find(build.displayUrl)?.let {
        val (y, m, d) = it.destructured
        return "20$y-$m-$d"
    }
    return null
}
