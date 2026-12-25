package com.desmond.ofd.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.desmond.ofd.R
import com.desmond.ofd.download.DownloadCoordinator
import com.desmond.ofd.download.DownloadState
import com.desmond.ofd.download.PauseReason
import com.desmond.ofd.ui.readableWidth
import kotlinx.coroutines.delay

private const val DOUBLE_TAP_IS_OVER_MS = 700L

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DownloadsScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val coordinator = remember { DownloadCoordinator.get(context) }
    val jobs by coordinator.jobs.collectAsStateWithLifecycle()
    Scaffold(
        modifier = modifier,
        topBar = { CenterAlignedTopAppBar(title = { Text(stringResource(R.string.nav_downloads)) }) },
    ) { padding ->
        if (jobs.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = stringResource(R.string.no_active_downloads),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(horizontal = 16.dp, vertical = 12.dp)
                    .verticalScroll(rememberScrollState())
                    .readableWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                DownloadCards(
                    jobs = jobs.values,
                    onCancel = coordinator::cancel,
                    onContinue = coordinator::resume,
                    onDismiss = coordinator::dismiss,
                    onDeleteFile = coordinator::deleteLeftover,
                )
                Spacer(Modifier.height(8.dp))
            }
        }
    }
}

/** A card for each download. Before a cancel deletes what one of them has fetched, the user is asked. */
@Composable
internal fun DownloadCards(
    jobs: Collection<DownloadCoordinator.DownloadJob>,
    onCancel: (id: String) -> Unit,
    onContinue: (id: String) -> Unit,
    onDismiss: (id: String) -> Unit,
    onDeleteFile: (id: String) -> Unit,
) {
    var askingId by rememberSaveable { mutableStateOf<String?>(null) }
    val asking = jobs.find { it.id == askingId && it.state.bytesAtStake > 0 }
    // A question whose object is gone must not come back with the next data.
    LaunchedEffect(asking?.id) { askingId = asking?.id }

    // One guard for all cards, because they move when one of them goes, and are bare again when the question closes.
    val isReady = haveSettled(jobs.map { it.id to it.state.buttons } to asking?.id)
    fun guarded(action: () -> Unit): () -> Unit = { if (isReady) action() }

    jobs.forEach { job ->
        key(job.id) {
            DownloadProgressCard(
                state = job.state,
                onCancel = guarded { if (job.state.bytesAtStake > 0) askingId = job.id else onCancel(job.id) },
                onContinue = guarded { onContinue(job.id) },
                onDismiss = guarded { onDismiss(job.id) },
                onDeleteFile = guarded { onDeleteFile(job.id) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
    if (asking != null) {
        CancelQuestion(
            bytesAtStake = asking.state.bytesAtStake,
            onKeep = guarded { askingId = null },
            onDelete = guarded {
                askingId = null
                onCancel(asking.id)
            },
        )
    }
}

/** What a cancel would delete. */
private val DownloadState.bytesAtStake: Long
    get() = when (this) {
        is DownloadState.Active -> bytesDownloaded
        is DownloadState.Paused -> bytesDownloaded
        else -> 0L
    }

/** Equal for states whose cards have the same buttons in the same places. */
private val DownloadState.buttons: Any
    get() = when (this) {
        is DownloadState.Active -> PauseReason.NO_NETWORK
        is DownloadState.Paused -> reason
        else -> this::class
    }

/**
 * False for a moment after the [buttons] have changed. The second tap of a double tap is meant for
 * what was there before, and must not press whatever has taken its place.
 */
@Composable
private fun haveSettled(buttons: Any): Boolean {
    var settled by remember { mutableStateOf(buttons) }
    LaunchedEffect(buttons) {
        delay(DOUBLE_TAP_IS_OVER_MS)
        settled = buttons
    }
    return settled == buttons
}
