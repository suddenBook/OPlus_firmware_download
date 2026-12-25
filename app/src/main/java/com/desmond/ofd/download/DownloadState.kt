package com.desmond.ofd.download

import android.net.Uri

sealed interface DownloadState {
    data object Idle : DownloadState

    data class Active(
        val params: DownloadParams,
        val bytesDownloaded: Long,
        val totalBytes: Long,
        /** Bytes per second over the last few seconds. */
        val speedBps: Long,
        /** Nothing has arrived for a while, although there is a network. */
        val stalled: Boolean = false,
        /** The first copy did not match its checksum. This is the second one. */
        val repeated: Boolean = false,
    ) : DownloadState {
        val progress: Float get() = fraction(bytesDownloaded, totalBytes)
        val etaSeconds: Long
            get() = if (speedBps > 0 && totalBytes > 0) (totalBytes - bytesDownloaded) / speedBps else 0L
    }

    /** Nothing is transferred at the moment. Everything downloaded so far is kept. */
    data class Paused(
        val params: DownloadParams,
        val bytesDownloaded: Long,
        val totalBytes: Long,
        val reason: PauseReason,
        /** As in [Active]. */
        val repeated: Boolean = false,
    ) : DownloadState {
        val progress: Float get() = fraction(bytesDownloaded, totalBytes)
    }

    data class Verifying(val params: DownloadParams, val bytesChecked: Long, val totalBytes: Long) : DownloadState {
        val progress: Float get() = fraction(bytesChecked, totalBytes)
    }

    data class Completed(val params: DownloadParams, val check: FileCheck) : DownloadState

    data class Failed(
        val params: DownloadParams,
        val failure: DownloadFailure,
        /** The incomplete file could not be deleted. */
        val fileRemains: Boolean = false,
    ) : DownloadState

    /**
     * An incomplete file without a download. The app was killed while it was written, or it could
     * not be deleted. It has its final name and often its full size, so nothing else gives it away.
     */
    data class Leftover(
        val fileName: String,
        val targetUri: Uri,
        val deletionFailed: Boolean = false,
    ) : DownloadState
}

enum class PauseReason {
    /** Continues as soon as there is a network. */
    NO_NETWORK,

    /**
     * Began without costs, and now only a metered network is left, mostly mobile data. Continues on
     * one that is not, or when the user allows it.
     */
    MOBILE_DATA_ONLY,

    /** Android limits how long a download may run in the background. Only the user can continue it. */
    TIME_LIMIT,

    /** The source has sent nothing for a long time. Only the user can continue it. */
    NO_DATA,

    /** Others have taken the room that the rest needs. Only the user can make some, and continue it. */
    NO_SPACE,

    /** The memory card or USB drive with the file is not plugged in. Only the user can change that, and continue it. */
    NO_DRIVE,

    /** It was under way when the app was closed or killed. In the next run of the app only the user can continue it. */
    APP_CLOSED,
}

/** What is known about the content of a complete file. */
enum class FileCheck {
    VERIFIED,

    /** No source named a checksum. */
    NO_CHECKSUM,

    /** The file could not be read back, for example because it was moved in the meantime. */
    UNREADABLE,
}

/** Data is moving, so the phone must not fall asleep. */
val DownloadState.isWorking: Boolean get() = this is DownloadState.Active || this is DownloadState.Verifying

/** The download goes on by itself, now or later, so the app has to stay alive. */
val DownloadState.isRunning: Boolean
    get() = isWorking ||
        this is DownloadState.Paused && (reason == PauseReason.NO_NETWORK || reason == PauseReason.MOBILE_DATA_ONLY)

/** The download can still go on, by itself or because the user wants it to. */
val DownloadState.isUnfinished: Boolean get() = isWorking || this is DownloadState.Paused

/** Nothing will happen, or something may go wrong, until the user has looked at the card. */
val DownloadState.needsUser: Boolean
    get() = this is DownloadState.Leftover || this is DownloadState.Failed ||
        this is DownloadState.Paused && reason != PauseReason.NO_NETWORK

private fun fraction(part: Long, whole: Long): Float =
    if (whole > 0) (part.toFloat() / whole).coerceIn(0f, 1f) else 0f
