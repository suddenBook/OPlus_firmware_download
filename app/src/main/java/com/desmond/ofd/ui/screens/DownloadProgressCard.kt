package com.desmond.ofd.ui.screens

import android.content.ClipData
import android.os.Build
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.desmond.ofd.BuildConfig
import com.desmond.ofd.R
import com.desmond.ofd.diag.hostOf
import com.desmond.ofd.diag.redactSafUri
import com.desmond.ofd.diag.render
import com.desmond.ofd.download.DownloadFailure
import com.desmond.ofd.download.DownloadState
import com.desmond.ofd.download.FileCheck
import com.desmond.ofd.download.PauseReason
import com.desmond.ofd.download.StorageTrouble
import com.desmond.ofd.firmware.LinkProblem
import com.desmond.ofd.http.RequestTrouble
import kotlinx.coroutines.launch

/** Single-card download UI bound to [DownloadCoordinator]'s state flow. */
@Composable
fun DownloadProgressCard(
    state: DownloadState,
    onCancel: () -> Unit,
    onContinue: () -> Unit,
    onDismiss: () -> Unit,
    onDeleteFile: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (state is DownloadState.Idle) return

    ElevatedCard(modifier = modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            StatusTitle(state)
            Spacer(Modifier.height(4.dp))
            when (state) {
                is DownloadState.Active -> ActiveContent(state, onCancel)
                is DownloadState.Paused -> PausedContent(state, onContinue, onCancel)
                is DownloadState.Verifying -> VerifyingContent(state)
                is DownloadState.Completed -> CompletedContent(state, onDismiss)
                is DownloadState.Failed -> FailedContent(state, onDismiss)
                is DownloadState.Leftover -> LeftoverContent(state, onDeleteFile, onDismiss)
                DownloadState.Idle -> Unit
            }
        }
    }
}

/** Cancelling deletes the file, and with it perhaps hours of downloading. */
@Composable
internal fun CancelQuestion(bytesAtStake: Long, onKeep: () -> Unit, onDelete: () -> Unit) {
    AlertDialog(
        onDismissRequest = onKeep,
        title = { Text(stringResource(R.string.download_cancel_question)) },
        text = { Text(stringResource(R.string.download_cancel_loss, formatBytesShort(bytesAtStake))) },
        confirmButton = {
            TextButton(
                onClick = onDelete,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) { Text(stringResource(R.string.download_delete_file)) }
        },
        dismissButton = { TextButton(onClick = onKeep) { Text(stringResource(R.string.download_keep)) } },
    )
}

/**
 * What the download is doing right now. This is one element for all states, because a screen reader
 * announces only what changes within an element. The progress below it changes far too often for that.
 */
@Composable
private fun StatusTitle(state: DownloadState) {
    val isOver = state is DownloadState.Completed || state is DownloadState.Failed || state is DownloadState.Leftover
    val isBad = state is DownloadState.Failed || state is DownloadState.Leftover
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (isOver) {
            Icon(
                painter = painterResource(if (isBad) R.drawable.ic_error_outline else R.drawable.ic_check_circle),
                contentDescription = null,
                tint = if (isBad) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.width(8.dp))
        }
        Text(
            text = stringResource(
                when (state) {
                    is DownloadState.Active, DownloadState.Idle -> R.string.downloading
                    is DownloadState.Paused -> when (state.reason) {
                        PauseReason.NO_NETWORK -> R.string.download_waiting_for_network
                        PauseReason.MOBILE_DATA_ONLY -> R.string.download_waiting_for_unmetered
                        PauseReason.TIME_LIMIT, PauseReason.NO_DATA, PauseReason.NO_SPACE, PauseReason.NO_DRIVE,
                        PauseReason.APP_CLOSED -> R.string.download_paused
                    }
                    is DownloadState.Verifying -> R.string.verifying
                    is DownloadState.Completed -> when (state.check) {
                        FileCheck.VERIFIED -> R.string.download_complete_md5_verified
                        FileCheck.NO_CHECKSUM -> R.string.download_complete
                        FileCheck.UNREADABLE -> R.string.download_complete_unreadable
                    }
                    is DownloadState.Failed -> R.string.download_failed
                    is DownloadState.Leftover -> R.string.download_leftover
                },
            ),
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            style = if (isOver) MaterialTheme.typography.titleMedium else MaterialTheme.typography.labelLarge,
            color = when {
                isBad -> MaterialTheme.colorScheme.error
                isOver -> MaterialTheme.colorScheme.onSurface
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
    }
}

@Composable
private fun ActiveContent(state: DownloadState.Active, onCancel: () -> Unit) {
    ProgressBlock(state.params.displayName, state.progress, state.bytesDownloaded, state.totalBytes)
    Spacer(Modifier.height(2.dp))
    Note(
        text = when {
            state.stalled -> stringResource(R.string.download_stalled)
            state.etaSeconds > 0 -> formatSpeed(state.speedBps) + "  •  " + formatEta(state.etaSeconds)
            else -> formatSpeed(state.speedBps)
        },
    )
    if (state.repeated) RepetitionNote()

    Spacer(Modifier.height(16.dp))
    WideOutlinedButton(R.string.cancel, onCancel)
}

@Composable
private fun PausedContent(state: DownloadState.Paused, onContinue: () -> Unit, onCancel: () -> Unit) {
    ProgressBlock(state.params.displayName, state.progress, state.bytesDownloaded, state.totalBytes)
    Spacer(Modifier.height(2.dp))
    Note(
        text = stringResource(
            when (state.reason) {
                PauseReason.NO_NETWORK -> R.string.download_paused_no_network
                PauseReason.MOBILE_DATA_ONLY -> R.string.download_paused_mobile_data
                PauseReason.TIME_LIMIT -> R.string.download_paused_time_limit
                PauseReason.NO_DATA -> R.string.download_paused_no_data
                PauseReason.NO_SPACE -> R.string.download_paused_no_space
                PauseReason.NO_DRIVE -> R.string.download_paused_no_drive
                PauseReason.APP_CLOSED -> R.string.download_paused_app_closed
            },
        ),
    )

    if (state.repeated) RepetitionNote()

    Spacer(Modifier.height(16.dp))
    // Without a network there is nothing the user could continue with.
    if (state.reason != PauseReason.NO_NETWORK) {
        WideButton(
            if (state.reason == PauseReason.MOBILE_DATA_ONLY) R.string.download_continue_on_mobile_data
            else R.string.download_continue,
            onContinue,
        )
        Spacer(Modifier.height(8.dp))
    }
    WideOutlinedButton(R.string.cancel, onCancel)
}

@Composable
private fun VerifyingContent(state: DownloadState.Verifying) {
    ProgressBlock(state.params.displayName, state.progress, state.bytesChecked, state.totalBytes)
    Spacer(Modifier.height(2.dp))
    Note(stringResource(R.string.computing_md5))
}

@Composable
private fun CompletedContent(state: DownloadState.Completed, onDismiss: () -> Unit) {
    Text(state.params.displayName, style = MaterialTheme.typography.bodyMedium)
    Spacer(Modifier.height(12.dp))
    WideButton(R.string.done, onDismiss)
}

@Composable
private fun FailedContent(state: DownloadState.Failed, onDismiss: () -> Unit) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val copyErrorDetails = stringResource(R.string.copy_error_details)
    Text(state.params.displayName, style = MaterialTheme.typography.bodyMedium)
    Spacer(Modifier.height(2.dp))
    Note(failureText(state.failure))
    if (state.fileRemains) {
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.download_delete_failed),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
        )
    }
    Spacer(Modifier.height(12.dp))
    OutlinedButton(
        onClick = {
            scope.launch {
                clipboard.setClipEntry(
                    ClipEntry(ClipData.newPlainText(copyErrorDetails, state.errorReport())),
                )
            }
        },
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
    ) {
        Icon(painterResource(R.drawable.ic_content_copy), contentDescription = null)
        Spacer(Modifier.width(8.dp))
        Text(copyErrorDetails)
    }
    Spacer(Modifier.height(4.dp))
    TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.dismiss))
    }
}

@Composable
private fun LeftoverContent(state: DownloadState.Leftover, onDeleteFile: () -> Unit, onDismiss: () -> Unit) {
    Text(state.fileName, style = MaterialTheme.typography.bodyMedium)
    Spacer(Modifier.height(2.dp))
    Note(
        text = stringResource(if (state.deletionFailed) R.string.download_delete_failed else R.string.download_leftover_text),
        // The title does not change when the deletion fails, so this has to be announced.
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
    Spacer(Modifier.height(12.dp))
    WideButton(R.string.download_delete_file, onDeleteFile)
    Spacer(Modifier.height(4.dp))
    TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.dismiss))
    }
}

@Composable
private fun ProgressBlock(fileName: String, progress: Float, bytes: Long, totalBytes: Long) {
    Text(
        text = fileName,
        style = MaterialTheme.typography.titleMedium.copy(lineHeight = 24.sp),
    )

    Spacer(Modifier.height(16.dp))
    LinearProgressIndicator(
        progress = { progress },
        modifier = Modifier
            .fillMaxWidth()
            .height(8.dp),
        color = MaterialTheme.colorScheme.primary,
        trackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    )

    Spacer(Modifier.height(12.dp))
    Text(
        text = "${formatBytesShort(bytes)} / ${formatBytesShort(totalBytes)}",
        modifier = Modifier.fillMaxWidth(),
        style = MaterialTheme.typography.bodyMedium,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/** Without it, nobody would understand why the progress is gone. */
@Composable
private fun RepetitionNote() {
    Spacer(Modifier.height(2.dp))
    Note(stringResource(R.string.download_repeated))
}

@Composable
private fun Note(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        modifier = modifier.fillMaxWidth(),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun WideButton(@StringRes label: Int, onClick: () -> Unit) {
    Button(onClick = onClick, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text(stringResource(label))
    }
}

@Composable
private fun WideOutlinedButton(@StringRes label: Int, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text(stringResource(label))
    }
}

/** The reason in the user's words. The technical one goes into the error report. */
@Composable
private fun failureText(failure: DownloadFailure): String = when (failure) {
    is DownloadFailure.NoSpace -> stringResource(
        R.string.download_error_no_space,
        formatBytesShort(failure.needed),
        if (failure.free > 0) formatBytesShort(failure.free) else "0 B",
    )
    is DownloadFailure.Storage -> stringResource(
        when (failure.trouble) {
            StorageTrouble.FULL -> R.string.download_error_storage_full
            StorageTrouble.FILE_TOO_LARGE -> R.string.download_error_file_too_large
            StorageTrouble.NO_ACCESS -> R.string.save_location_permission_failed
            StorageTrouble.GONE -> R.string.download_error_file_gone
            StorageTrouble.OTHER -> R.string.download_error_storage
        },
    )
    is DownloadFailure.BadLink -> linkProblemText(failure.problem)
    is DownloadFailure.NoData -> stringResource(R.string.download_error_no_data)
    is DownloadFailure.WrongChecksum -> stringResource(R.string.download_error_wrong_checksum)
    DownloadFailure.FileReplaced -> stringResource(R.string.download_error_file_replaced)
    is DownloadFailure.Unexpected -> stringResource(R.string.download_error_unexpected)
}

@Composable
private fun linkProblemText(problem: LinkProblem): String = when (problem) {
    is LinkProblem.Request -> when (val trouble = problem.trouble) {
        is RequestTrouble.Http -> stringResource(R.string.download_error_http, trouble.code)
        else -> stringResource(R.string.download_error_source_unreachable)
    }
    is LinkProblem.AntiLeech -> stringResource(R.string.backend_error_antileech_rejected, problem.code)
    LinkProblem.PackageGone -> stringResource(R.string.backend_error_package_gone)
    is LinkProblem.GateError -> stringResource(R.string.download_error_gate, problem.code)
    is LinkProblem.WrongSize, LinkProblem.ChecksumMismatch -> stringResource(R.string.download_error_wrong_file)
    is LinkProblem.Malformed -> stringResource(R.string.backend_error_bad_link)
}

/**
 * The report the user copies and sends on. Falls back to a bare form when no check is known, because
 * the download began in an earlier run of the app. That form too omits the raw SAF URI, which carries
 * the user's folder names.
 */
private fun DownloadState.Failed.errorReport(): String =
    params.diagnostics?.render(failure.detail) ?: """
        OPlus Firmware ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) — download failure
        Phone: ${Build.MODEL}, Android ${Build.VERSION.RELEASE}
        Source: ${hostOf(params.sourceUrl)}
        File: ${params.displayName}
        Target: ${redactSafUri(params.targetUri.toString())}
        Expected size: ${params.expectedSize}
        Expected MD5: ${params.expectedMd5 ?: "(none)"}

        Error:
        ${failure.detail}
    """.trimIndent()

private fun formatBytesShort(bytes: Long): String = when {
    bytes <= 0 -> "—"
    bytes >= 1L shl 30 -> "%.2f GiB".format(bytes / (1L shl 30).toDouble())
    bytes >= 1L shl 20 -> "%.1f MiB".format(bytes / (1L shl 20).toDouble())
    bytes >= 1L shl 10 -> "%.1f KiB".format(bytes / (1L shl 10).toDouble())
    else -> "$bytes B"
}

private fun formatSpeed(bps: Long): String = when {
    bps <= 0 -> "—"
    bps >= 1L shl 20 -> "%.1f MiB/s".format(bps / (1L shl 20).toDouble())
    bps >= 1L shl 10 -> "%.0f KiB/s".format(bps / (1L shl 10).toDouble())
    else -> "$bps B/s"
}

@Composable
private fun formatEta(seconds: Long): String = when {
    seconds >= 3600 -> stringResource(
        R.string.eta_hours_minutes,
        seconds / 3600,
        (seconds % 3600) / 60,
    )
    seconds >= 60 -> stringResource(R.string.eta_minutes_seconds, seconds / 60, seconds % 60)
    else -> stringResource(R.string.eta_seconds, seconds)
}
