package com.desmond.ofd.firmware

import com.desmond.ofd.http.RequestTrouble
import com.desmond.ofd.http.isTransient
import com.desmond.ofd.http.technicalDetail

/** Why a firmware link could not be verified. */
sealed interface LinkProblem {

    /** The gate or the CDN could not be reached, or answered with an error status. */
    data class Request(val trouble: RequestTrouble) : LinkProblem

    /** The gate did not take the app for the phone's own updater: code 2306 or 2309. */
    data class AntiLeech(val code: String) : LinkProblem

    /** The package is no longer offered: code 2404 from the gate, or a 404 from every CDN host that could have it. */
    data object PackageGone : LinkProblem

    /** Any other error code of the gate. */
    data class GateError(val code: String) : LinkProblem

    /** The answer is too small for a full package, or its size is not the [expected] one. */
    data class WrongSize(val observed: Long, val expected: Long?) : LinkProblem

    /** The CDN holds another file than the source describes. */
    data object ChecksumMismatch : LinkProblem

    /** An address or a header that cannot be used. [detail] never contains the address itself. */
    data class Malformed(val detail: String) : LinkProblem
}

/** Whether the link may pass the check after a short wait. */
val LinkProblem.isTransient: Boolean
    get() = when (this) {
        is LinkProblem.Request -> trouble.isTransient
        is LinkProblem.GateError -> code.toIntOrNull()?.let { it in 500..599 } ?: false
        is LinkProblem.AntiLeech, LinkProblem.PackageGone, is LinkProblem.WrongSize,
        LinkProblem.ChecksumMismatch, is LinkProblem.Malformed -> false
    }

/** A short English text for the diagnostics report. */
internal fun LinkProblem.technicalDetail(): String = when (this) {
    is LinkProblem.Request -> trouble.technicalDetail()
    is LinkProblem.AntiLeech -> "Anti-leech rejection (responseCode: $code)"
    LinkProblem.PackageGone -> "package no longer available"
    is LinkProblem.GateError -> "download gate error (responseCode: $code)"
    is LinkProblem.WrongSize ->
        if (observed < MIN_FULL_FIRMWARE_BYTES) "Suspiciously small full-package response: $observed bytes"
        else "Size mismatch: server=$observed bytes, expected=$expected bytes"
    LinkProblem.ChecksumMismatch -> "MD5 mismatch between catalog and CDN"
    is LinkProblem.Malformed -> detail
}
