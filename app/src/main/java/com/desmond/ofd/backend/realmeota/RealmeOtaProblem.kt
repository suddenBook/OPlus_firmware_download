package com.desmond.ofd.backend.realmeota

import com.desmond.ofd.firmware.LinkProblem
import com.desmond.ofd.http.RequestTrouble

/** Why OPPO's update server yielded no build that can be offered to this phone. */
sealed interface RealmeOtaProblem {

    /** The phone does not say which build it runs, so OPPO was not asked. */
    data object OtaVersionUnreadable : RealmeOtaProblem

    /** The phone's region or its NV id cannot be read, so OPPO was not asked. */
    data object RegionUnreadable : RealmeOtaProblem

    /** OPPO's server could not be reached, or answered with an HTTP error status. */
    data class Request(val trouble: RequestTrouble) : RealmeOtaProblem

    /** OPPO offers no package to this phone, which does not prove that there is none. */
    data object NoPackage : RealmeOtaProblem

    /**
     * OPPO refused for a reason of its own. [code] is OPPO's and no HTTP status; it is null when
     * only a [text] came.
     */
    data class Refused(val code: Int?, val text: String?) : RealmeOtaProblem

    /** The answer cannot be decrypted, or holds something other than one full package. [detail] contains no link. */
    data class UnexpectedAnswer(val detail: String) : RealmeOtaProblem

    /** The build is for the region with the NV id [nvId16], e.g. `NV44`, so there is none for the phone's region. */
    data class OtherRegion(val nvId16: String) : RealmeOtaProblem

    /** The answer does not say which region the build is for. */
    data object RegionUnconfirmed : RealmeOtaProblem

    /** The CDN serves the build only to a phone that signs the request with a key from its hardware. */
    data object AttestationRequired : RealmeOtaProblem

    /** The answer holds a package without a link. */
    data object NoLink : RealmeOtaProblem

    /** No link of the package could be verified to serve the complete package. */
    data class Link(val problem: LinkProblem) : RealmeOtaProblem
}
