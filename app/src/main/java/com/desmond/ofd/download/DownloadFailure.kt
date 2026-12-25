package com.desmond.ofd.download

import com.desmond.ofd.firmware.LinkProblem
import com.desmond.ofd.firmware.technicalDetail

/** Why a download ended without a usable file. */
sealed interface DownloadFailure {
    /** Technical text for the error report. The screen explains the failure in its own words. */
    val detail: String

    /** The package does not fit. The document was left alone. [needed] includes the reserve and what other downloads need. */
    data class NoSpace(val needed: Long, val free: Long) : DownloadFailure {
        override val detail get() = "Needs $needed bytes, $free free"
    }

    data class Storage(val trouble: StorageTrouble, override val detail: String) : DownloadFailure

    /** The source leads to no link that can be used, and asking again would not change that. */
    data class BadLink(val problem: LinkProblem) : DownloadFailure {
        override val detail get() = "Download link: ${problem.technicalDetail()}"
    }

    /** There was a network, but the source sent nothing for a long time. */
    data class NoData(override val detail: String) : DownloadFailure

    data class WrongChecksum(val expected: String, val actual: String) : DownloadFailure {
        override val detail get() = "MD5 is $actual, expected $expected"
    }

    /** The file behind the link was replaced during the download, and no checksum can sort out the parts. */
    data object FileReplaced : DownloadFailure {
        override val detail get() = "ETag changed between ranges, and no MD5 is known"
    }

    data class Unexpected(override val detail: String) : DownloadFailure
}

/** The user, or another app, has taken the file away. */
internal val DownloadFailure.isLostFile get() = this is DownloadFailure.Storage && trouble == StorageTrouble.GONE

enum class StorageTrouble {
    FULL,

    /** The drive's format limits the size of a file; FAT32 stops at 4 GiB. */
    FILE_TOO_LARGE,

    /** The provider does not let the app write to the document, or not for long enough. */
    NO_ACCESS,

    /** The document was there when the download began. It has been moved or deleted since, or its drive is gone. */
    GONE,
    OTHER,
}

/** Ends a download at once. Not an [java.io.IOException], so that no retry can mistake it for a broken connection. */
internal class DownloadFailedException(val failure: DownloadFailure, cause: Throwable? = null) :
    Exception(failure.detail, cause)
