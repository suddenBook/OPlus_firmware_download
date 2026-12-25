package com.desmond.ofd.ui.screens

import android.content.ClipData
import android.os.SystemClock
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import com.desmond.ofd.R
import com.desmond.ofd.backend.BackendId
import com.desmond.ofd.backend.VersionRelation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun ResultCard(
    state: HomeUiState.Result,
    linkCopy: LinkCopy,
    onDownloadClick: () -> Unit,
    onCopyUrlClick: () -> Unit,
    onCopied: (label: String) -> Unit,
    /** Rendered on demand, so the report is never built for checks that went fine. */
    diagnosticsText: () -> String,
    modifier: Modifier = Modifier,
) {
    val offer = state.offer
    val md5Label = stringResource(R.string.md5)

    val summary = summaryOf(state)
    // A screen reader announces a pane when it appears. It would ignore a live region that is new itself.
    ElevatedCard(modifier = modifier.fillMaxWidth().semantics { paneTitle = summary }) {
        Column(Modifier.padding(16.dp)) {
            Text(
                text = captionOf(state),
                style = MaterialTheme.typography.labelLarge.copy(lineHeight = 22.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(6.dp))

            if (offer == null) {
                NothingToOffer(state, diagnosticsText, onCopied)
            } else {
                Text(
                    text = firmwareVersion(offer.versionName),
                    style = MaterialTheme.typography.titleLarge.copy(lineHeight = 32.sp),
                )
                for (remark in remarksOn(state)) Explanation(remark)

                Spacer(Modifier.height(16.dp))
                MetadataRow(
                    sizeBytes = offer.sizeBytes,
                    buildDate = buildDateOf(offer),
                )

                Spacer(Modifier.height(12.dp))
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Md5Row(
                    md5 = offer.md5,
                    onCopy = { onCopied(md5Label) },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                Spacer(Modifier.height(12.dp))
                BackendsBreakdown(state)
                CopyDiagnostics(state, diagnosticsText, onCopied)

                Spacer(Modifier.height(12.dp))
                // The countdown belongs to the *copied* link and starts when that link is minted.
                // Showing a check-time countdown would tick down against a URL nobody is using —
                // the Download button mints its own and is unaffected by this expiring.
                when (linkCopy) {
                    LinkCopy.None, LinkCopy.Working -> Unit
                    is LinkCopy.Copied -> CopiedLinkStatus(linkCopy.expiresAt)
                    is LinkCopy.Failed -> LinkStatus(LocalResources.current.linkText(linkCopy.problem), isProblem = true)
                }

                Button(
                    onClick = onDownloadClick,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                ) {
                    Icon(painterResource(R.drawable.ic_download), contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.download_with_size, formatBytes(offer.sizeBytes)))
                }
                Spacer(Modifier.height(4.dp))
                val copying = linkCopy == LinkCopy.Working
                TextButton(
                    enabled = !copying,
                    onClick = onCopyUrlClick,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    // Minting a link takes network requests. A disabled button alone reads as
                    // "broken", so show that work is happening.
                    if (copying) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                        )
                    } else {
                        Icon(painterResource(R.drawable.ic_content_copy), contentDescription = null)
                    }
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(if (copying) R.string.copy_url_working else R.string.copy_url))
                }
            }
        }
    }
}

@Composable
private fun MetadataRow(sizeBytes: Long, buildDate: String?) {
    Row(modifier = Modifier.fillMaxWidth()) {
        MetaCell(
            label = stringResource(R.string.size),
            value = formatBytes(sizeBytes),
            modifier = Modifier.weight(1f),
        )
        MetaCell(
            label = stringResource(R.string.build_date),
            value = buildDate ?: "—",
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun MetaCell(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.titleSmall,
        )
    }
}

@Composable
private fun Md5Row(md5: String?, onCopy: (String) -> Unit) {
    if (md5.isNullOrBlank()) return
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val md5Label = stringResource(R.string.md5)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .clickable {
                scope.launch {
                    clipboard.setClipEntry(
                        ClipEntry(ClipData.newPlainText(md5Label, md5)),
                    )
                    onCopy(md5)
                }
            }
            .padding(vertical = 10.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.md5),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = md5,
                style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
            )
        }
        Spacer(Modifier.width(8.dp))
        Icon(
            painter = painterResource(R.drawable.ic_content_copy),
            contentDescription = stringResource(R.string.copy_md5),
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(20.dp),
        )
    }
}

/** Says that the link was copied, and for how long it works. */
@Composable
private fun CopiedLinkStatus(expiresAt: Long?) {
    val copied = stringResource(R.string.copied_to_clipboard, stringResource(R.string.download_url))
    if (expiresAt == null) {
        LinkStatus(copied, icon = R.drawable.ic_check)
        return
    }
    val now by produceState(initialValue = SystemClock.elapsedRealtime(), expiresAt) {
        while (true) {
            value = SystemClock.elapsedRealtime()
            delay(1000L)
        }
    }
    val secondsLeft = (expiresAt - now).coerceAtLeast(0L) / 1000
    LinkStatus(
        text = when {
            secondsLeft == 0L -> stringResource(R.string.url_expired_recheck)
            secondsLeft >= 60 -> stringResource(R.string.url_valid_minutes_seconds, secondsLeft / 60, secondsLeft % 60)
            else -> stringResource(R.string.url_valid_seconds, secondsLeft)
        },
        isProblem = secondsLeft == 0L,
        announcement = copied,
    )
}

/** What there is to know about the link that the user wanted to copy. */
@Composable
private fun LinkStatus(
    text: String,
    isProblem: Boolean = false,
    @DrawableRes icon: Int = if (isProblem) R.drawable.ic_error_outline else R.drawable.ic_schedule,
    /** What a screen reader says when this appears. The countdown would be too much. */
    announcement: String = text,
) {
    val color = if (isProblem) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
    Row(Modifier.semantics { paneTitle = announcement }, verticalAlignment = Alignment.CenterVertically) {
        Icon(
            painter = painterResource(icon),
            contentDescription = null,
            tint = color,
            modifier = Modifier.size(16.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = color,
        )
    }
    Spacer(Modifier.height(12.dp))
}

@Composable
private fun BackendsBreakdown(state: HomeUiState.Result) {
    state.outcomes().forEachIndexed { index, (id, outcome) ->
        if (index > 0) Spacer(Modifier.height(6.dp))
        BackendRow(
            label = stringResource(backendLabelRes(id)),
            outcome = outcome,
            isWinner = state.winner == id,
            detail = listOfNotNull(
                when (outcome) {
                    is BackendOutcome.Success ->
                        state.rowLabel(id)?.let { stringResource(it, firmwareVersion(outcome.versionName)) }
                    is BackendOutcome.Failure -> LocalResources.current.failureText(outcome, state.device)
                },
                stringResource(R.string.backend_lists_unreadable).takeIf { outcome.isIncomplete },
            ).joinToString("\n"),
        )
    }
}

@StringRes
private fun backendLabelRes(id: BackendId): Int = when (id) {
    BackendId.REALME_OTA -> R.string.backend_label_realme_ota
    BackendId.DANIELSPRINGER -> R.string.backend_label_danielspringer
}

@Composable
private fun BackendRow(label: String, outcome: BackendOutcome, isWinner: Boolean, detail: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        when (outcome) {
            is BackendOutcome.Success -> Icon(
                painter = painterResource(R.drawable.ic_check_circle),
                contentDescription = null,
                tint = if (isWinner) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
            is BackendOutcome.Failure -> Icon(
                painter = painterResource(R.drawable.ic_error_outline),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.outline,
                modifier = Modifier.size(18.dp),
            )
        }
        Spacer(Modifier.width(8.dp))
        Column(Modifier.fillMaxWidth()) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun captionOf(state: HomeUiState.Result): String = stringResource(
    if (state.offer != null && state.outOfReach != null) R.string.latest_downloadable_firmware
    else R.string.latest_firmware,
)

/** What the user has to know about the build or the heading above. */
@Composable
private fun remarksOn(state: HomeUiState.Result): List<String> {
    val older = state.winnerOutcome.takeIf { state.relation == VersionRelation.OLDER }
    return listOfNotNull(
        when {
            state.relation == VersionRelation.SAME -> stringResource(R.string.already_installed)
            state.relation == VersionRelation.UNKNOWN -> stringResource(R.string.not_comparable_with_installed)
            older != null && state.outOfReach == null ->
                stringResource(R.string.newest_is_older, firmwareVersion(older.versionName))
            else -> null
        },
        state.outOfReach?.let { stringResource(R.string.newer_out_of_reach, firmwareVersion(it)) },
        // Next to a newer build, or a check that failed as a whole, this would say nothing new.
        stringResource(R.string.result_incomplete).takeIf {
            state.isIncomplete && !state.isInconclusive && state.relation != VersionRelation.NEWER
        },
    )
}

/** The result in one sentence. */
@Composable
private fun summaryOf(state: HomeUiState.Result): String {
    val offer = state.offer
    val headline = if (offer == null) headingWithoutOffer(state) else "${captionOf(state)} ${firmwareVersion(offer.versionName)}"
    return (listOf(headline) + remarksOn(state)).joinToString(" ")
}

@Composable
private fun headingWithoutOffer(state: HomeUiState.Result): String = stringResource(
    when {
        state.isInconclusive -> R.string.couldnt_check
        state.outOfReach != null -> R.string.newer_exists
        state.winner != null -> R.string.nothing_newer
        else -> R.string.no_firmware_found
    },
)

/** A sentence about what stands above it. */
@Composable
private fun Explanation(text: String) {
    Spacer(Modifier.height(4.dp))
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun NothingToOffer(
    state: HomeUiState.Result,
    diagnosticsText: () -> String,
    onCopied: (String) -> Unit,
) {
    val heading = headingWithoutOffer(state)
    if (state.isInconclusive || state.winner == null && state.outOfReach == null) {
        Text(heading, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.titleMedium)
    } else {
        // Finding nothing newer is not an error.
        Text(heading, style = MaterialTheme.typography.titleLarge.copy(lineHeight = 32.sp))
    }
    for (remark in remarksOn(state)) Explanation(remark)
    Spacer(Modifier.height(12.dp))
    BackendsBreakdown(state)
    CopyDiagnostics(state, diagnosticsText, onCopied)
}

/**
 * Offered as soon as one source failed or could not be read completely, also when there is a build.
 * Nobody would learn of the reason otherwise. It stands out only when there is nothing else to do.
 */
@Composable
private fun CopyDiagnostics(
    state: HomeUiState.Result,
    diagnosticsText: () -> String,
    onCopied: (String) -> Unit,
) {
    if (!state.isIncomplete && state.outcomes().none { (_, outcome) -> outcome is BackendOutcome.Failure }) return
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val label = stringResource(R.string.copy_diagnostics)
    val content = stringResource(R.string.diagnostics)
    val copy: () -> Unit = {
        scope.launch {
            clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(content, diagnosticsText())))
            onCopied(content)
        }
    }
    if (state.winner != null) {
        TextButton(onClick = copy) { Text(label) }
        return
    }
    Spacer(Modifier.height(12.dp))
    OutlinedButton(onClick = copy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Icon(painterResource(R.drawable.ic_content_copy), contentDescription = null)
        Spacer(Modifier.width(8.dp))
        Text(label)
    }
}

/** The version without the model in front of it, which the device card names already. */
internal fun firmwareVersion(versionName: String): String =
    versionName.substringAfter('_', missingDelimiterValue = versionName)

private fun formatBytes(bytes: Long): String = when {
    bytes <= 0 -> "—"
    bytes >= 1L shl 30 -> "%.2f GiB".format(bytes / (1L shl 30).toDouble())
    bytes >= 1L shl 20 -> "%.1f MiB".format(bytes / (1L shl 20).toDouble())
    bytes >= 1L shl 10 -> "%.1f KiB".format(bytes / (1L shl 10).toDouble())
    else -> "$bytes B"
}
