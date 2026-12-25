package com.desmond.ofd.download

import android.net.Uri
import com.desmond.ofd.diag.DownloadDiagnostics

/** Inputs for one download. Created when the user picks a save location via SAF. */
data class DownloadParams(
    /**
     * Where the package comes from: an OPPO `/downloadCheck` gate, or the file itself.
     *
     * A gate leads to a link that is signed and valid for a handful of minutes, while a full
     * package runs to several GB and takes far longer to fetch. But the gate signs a new link on
     * every request. Keeping its address instead of a link is what lets a download outlive the
     * signature it began with.
     */
    val sourceUrl: String,
    val targetUri: Uri,
    val displayName: String,
    val expectedSize: Long,
    val expectedMd5: String?,
    /**
     * Context for the failure report. Carried here because the Downloads screen is a sibling
     * navigation destination that reads the coordinator directly and cannot reach the ViewModel
     * that ran the check — so this is the only route by which check-time context reaches a
     * failure card. Immutable plain values only; this is retained for the lifetime of the card.
     */
    val diagnostics: DownloadDiagnostics? = null,
)
