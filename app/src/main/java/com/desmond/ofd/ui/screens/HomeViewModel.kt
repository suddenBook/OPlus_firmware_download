package com.desmond.ofd.ui.screens

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.desmond.ofd.R
import com.desmond.ofd.backend.BackendId
import com.desmond.ofd.backend.BuildVersion
import com.desmond.ofd.backend.VersionRelation
import com.desmond.ofd.backend.danielspringer.DanielspringerLookup
import com.desmond.ofd.backend.danielspringer.DanielspringerSource
import com.desmond.ofd.backend.realmeota.RealmeOtaLookup
import com.desmond.ofd.backend.realmeota.RealmeOtaSource
import com.desmond.ofd.device.Brand
import com.desmond.ofd.device.DeviceProps
import com.desmond.ofd.device.DeviceSnapshot
import com.desmond.ofd.download.DownloadCoordinator
import com.desmond.ofd.download.DownloadParams
import com.desmond.ofd.download.DownloadState
import com.desmond.ofd.download.isRunning
import com.desmond.ofd.diag.BackendDiagnostics
import com.desmond.ofd.diag.CheckDiagnostics
import com.desmond.ofd.diag.DeviceDiagnostics
import com.desmond.ofd.diag.DownloadDiagnostics
import com.desmond.ofd.diag.hostOf
import com.desmond.ofd.diag.redactSafUri
import com.desmond.ofd.firmware.FirmwareSource
import com.desmond.ofd.firmware.FirmwareUrlProbe
import com.desmond.ofd.firmware.FirmwareUrlProbeResult
import com.desmond.ofd.firmware.LinkProblem
import com.desmond.ofd.firmware.md5OrNull
import com.desmond.ofd.firmware.parseFirmwareUrlExpiresEpochSeconds
import com.desmond.ofd.http.RequestTrouble
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Result of asking the ViewModel to begin a download. */
sealed interface DownloadStart {
    data class Started(val id: String) : DownloadStart
    data object AlreadyRunning : DownloadStart
    data object Failed : DownloadStart
}

/** What became of the last tap on Copy URL. */
sealed interface LinkCopy {
    data object None : LinkCopy
    data object Working : LinkCopy

    /**
     * The link is on the clipboard. It works until [expiresAt] on the clock of
     * [SystemClock.elapsedRealtime], or for good if that is null.
     */
    data class Copied(val expiresAt: Long?) : LinkCopy
    data class Failed(val problem: LinkProblem) : LinkCopy
}

/**
 * The build that the user is choosing a place for, with the check that it came from, so that a
 * later failure report is complete.
 */
@Serializable
internal data class PendingDownload(
    val outcome: BackendOutcome.Success,
    val displayName: String,
    val check: CheckDiagnostics,
)

sealed interface HomeUiState {
    data object Idle : HomeUiState
    data object Loading : HomeUiState
    data class Result(
        val marketingName: String,
        /** Device facts captured at check time, for the diagnostics report. */
        val device: DeviceDiagnostics,
        /** When the sources had answered, in milliseconds since 1970. */
        val checkedAt: Long,
        val realmeOta: BackendOutcome,
        val danielspringer: BackendOutcome,
        /** The source that won the version comparison; null when nothing succeeded. */
        val winner: BackendId?,
        val winnerOutcome: BackendOutcome.Success?,
        /** How the winner's build compares with the installed one; null without a winner. */
        val relation: VersionRelation?,
        /**
         * A build that a source has named but cannot deliver, if it is newer than what the user has or
         * can have. Without a word about it the phone would pass for up to date.
         */
        val outOfReach: String?,
    ) : HomeUiState {
        /** The build that the user can download. Going back to an older one is not on offer. */
        val offer: BackendOutcome.Success? get() = winnerOutcome.takeIf { relation != VersionRelation.OLDER }

        /**
         * Every source has left open whether there is firmware to download, and none has named a newer
         * build, so the check itself has failed.
         */
        val isInconclusive: Boolean
            get() = outOfReach == null &&
                outcomes().all { (_, outcome) -> outcome is BackendOutcome.Failure && outcome.reason.leavesOpen }

        /** A source has left open what it has, so there can be newer firmware than the user gets to see. */
        val isIncomplete: Boolean
            get() = outcomes().any { (_, outcome) ->
                outcome.isIncomplete ||
                    outcome is BackendOutcome.Failure && outcome.reason.leavesOpen && outcome.offered == null
            }

        /** Backends in display order, paired with their outcome. */
        fun outcomes(): List<Pair<BackendId, BackendOutcome>> = listOf(
            BackendId.REALME_OTA to realmeOta,
            BackendId.DANIELSPRINGER to danielspringer,
        )
    }

    /** Made by a company that the app does not support, so no source was asked. */
    data object UnsupportedDevice : HomeUiState
}

class HomeViewModel internal constructor(
    application: Application,
    private val savedState: SavedStateHandle,
    internal val realmeOtaSource: RealmeOtaSource = REALME_OTA,
    internal val danielspringerSource: DanielspringerSource = DANIELSPRINGER,
    private val getSnapshot: () -> DeviceSnapshot = { DeviceProps.snapshot(useShellFallback = true) },
    private val enqueueDownload: (Application, DownloadParams) -> String? = { app, params ->
        DownloadCoordinator.get(app).start(params)
    },
    private val sourceTimeLimit: Duration = SOURCE_TIME_LIMIT,
    /** Changes some time after the last activity is gone, so that a rotation does not count as leaving. */
    private val appIsVisible: Flow<Boolean> = ProcessLifecycleOwner.get().lifecycle.currentStateFlow
        .map { it.isAtLeast(Lifecycle.State.STARTED) },
    private val downloads: () -> StateFlow<Map<String, DownloadCoordinator.DownloadJob>> = {
        DownloadCoordinator.get(application).jobs
    },
    private val linkProbe: FirmwareUrlProbe = FirmwareUrlProbe(),
) : AndroidViewModel(application) {

    private val _state = MutableStateFlow<HomeUiState>(HomeUiState.Idle)
    val state: StateFlow<HomeUiState> = _state.asStateFlow()
    private val _linkCopy = MutableStateFlow<LinkCopy>(LinkCopy.None)
    val linkCopy: StateFlow<LinkCopy> = _linkCopy.asStateFlow()

    /** The file picker is another app. Android can end this one while it is open, so the choice is saved. */
    internal var pendingDownload: PendingDownload?
        get() = savedState.get<String>(PENDING_DOWNLOAD)
            ?.let { runCatching { JSON.decodeFromString<PendingDownload>(it) }.getOrNull() }
        private set(value) {
            savedState[PENDING_DOWNLOAD] = value?.let { JSON.encodeToString(it) }
        }

    /** A second tap on Download must not open a second picker. */
    private var isPickerOpen = false

    /**
     * Tracks the in-flight check coroutine so [reset] can cancel it before it overwrites the
     * freshly-cleared state with a stale Result.
     */
    private var checkJob: Job? = null
    private var copyJob: Job? = null

    fun checkAuto() {
        reset()
        checkJob = viewModelScope.launch {
            _state.value = HomeUiState.Loading
            _state.value = withNetworkAccess(troublesOf = HomeUiState::troubles, work = ::runCheck)
        }
    }

    /** Gives up the running check, and forgets the result of the last one with all that belongs to it. */
    fun reset() {
        checkJob?.cancel()
        checkJob = null
        copyJob?.cancel()
        _linkCopy.value = LinkCopy.None
        _state.value = HomeUiState.Idle
    }

    /** Notes what the file picker is about to be opened for. False if one is open already. */
    internal fun beginPicking(choice: PendingDownload): Boolean {
        if (isPickerOpen) return false
        isPickerOpen = true
        pendingDownload = choice
        return true
    }

    /** What the file picker was opened for, or null if that is no longer known. */
    internal fun endPicking(): PendingDownload? {
        isPickerOpen = false
        return pendingDownload.also { pendingDownload = null }
    }

    /**
     * Whether the build is being downloaded already. The coordinator refuses to load it twice, but
     * by then the user would have chosen a place for nothing.
     */
    internal fun isBeingDownloaded(choice: PendingDownload): Boolean = downloads().value.values.any { job ->
        val running = when (val state = job.state) {
            is DownloadState.Active -> state.params
            is DownloadState.Paused -> state.params
            is DownloadState.Verifying -> state.params
            else -> return@any false
        }
        val md5 = md5OrNull(choice.outcome.md5)
        val other = md5OrNull(running.expectedMd5)
        when {
            md5 != null && other != null -> md5 == other
            running.sourceUrl == sourceUrlOf(choice.outcome.source) -> true
            else -> choice.displayName == running.displayName && choice.outcome.sizeBytes == running.expectedSize
        }
    }

    /**
     * Start foreground work immediately after the picker returns. Checking the document and the link
     * happens in that job, so leaving the activity during a slow request cannot turn the later
     * service launch into a forbidden background start. Errors appear on the download card with the
     * original check's diagnostics.
     */
    fun startDownload(
        targetUri: Uri,
        outcome: BackendOutcome.Success,
        displayName: String,
        check: CheckDiagnostics? = (_state.value as? HomeUiState.Result)?.let(::checkDiagnostics),
    ): DownloadStart {
        val params = DownloadParams(
            sourceUrl = sourceUrlOf(outcome.source),
            targetUri = targetUri,
            displayName = displayName,
            expectedSize = outcome.sizeBytes,
            expectedMd5 = outcome.md5,
            diagnostics = check?.let { captured ->
                DownloadDiagnostics(
                    check = captured,
                    sourceLabel = listOfNotNull(
                        captured.winner, hostOf(shareableLink(outcome.source, outcome.displayUrl)),
                    ).joinToString(" / "),
                    expectedSize = outcome.sizeBytes,
                    expectedMd5 = outcome.md5,
                    targetLabel = redactSafUri(targetUri.toString()),
                )
            },
        )
        return try {
            enqueueDownload(getApplication(), params)
                ?.let { DownloadStart.Started(it) }
                ?: DownloadStart.AlreadyRunning
        } catch (e: RuntimeException) {
            Log.w("OFD-DL", "cannot start the download", e)
            DownloadStart.Failed
        }
    }

    /**
     * Mint a link the user can paste into a browser or download manager, and put it on the clipboard.
     *
     * Always resolved fresh. By the time someone presses Copy the check-time link is usually
     * minutes old, and handing out an expired URL reads as a broken app rather than an expired
     * link — especially next to a Download button that mints its own and keeps working.
     */
    fun copyLink(outcome: BackendOutcome.Success) {
        if (_linkCopy.value == LinkCopy.Working) return
        _linkCopy.value = LinkCopy.Working
        copyJob = viewModelScope.launch {
            val probed = withNetworkAccess(
                troublesOf = { listOfNotNull((it as? FirmwareUrlProbeResult.Failure)?.problem?.trouble) },
                work = { linkProbe.probe(sourceUrlOf(outcome.source), outcome.sizeBytes, expectedMd5 = outcome.md5) },
            )
            _linkCopy.value = when (probed) {
                is FirmwareUrlProbeResult.Success -> {
                    val link = shareableLink(outcome.source, probed.resolvedUrl)
                    val app = getApplication<Application>()
                    app.getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText(app.getString(R.string.download_url), link))
                    LinkCopy.Copied(expiryOf(link, probed.serverTime))
                }
                is FirmwareUrlProbeResult.Failure -> LinkCopy.Failed(probed.problem)
            }
        }
    }

    /**
     * The link that can leave the app. A gate URL is useless outside of it (it needs the anti-leech
     * header), so that is the CDN link it was [resolved] to. A direct link stays as it is: where it
     * redirects to can contain the phone's address, as with Google's servers. Only the backup CDN,
     * which has the same path, takes its place.
     */
    private fun shareableLink(source: FirmwareSource, resolved: String): String = when (source) {
        is FirmwareSource.Gate -> resolved
        is FirmwareSource.Direct ->
            if (source.url.toHttpUrlOrNull()?.encodedPath == resolved.toHttpUrlOrNull()?.encodedPath) resolved else source.url
    }

    /** When the link ends. The date of the phone can be wrong, so the time left is taken from the server's clock. */
    private fun expiryOf(link: String, serverTime: Long?): Long? {
        val end = parseFirmwareUrlExpiresEpochSeconds(link) ?: return null
        val now = serverTime ?: (System.currentTimeMillis() / 1000)
        return SystemClock.elapsedRealtime() + (end - now) * 1000
    }

    /**
     * Where to begin whenever a link is needed. For a [FirmwareSource.Gate] that is the gate
     * itself, which gives out a fresh link on request.
     */
    private fun sourceUrlOf(source: FirmwareSource): String = when (source) {
        is FirmwareSource.Direct -> source.url
        is FirmwareSource.Gate -> source.gateUrl
    }

    /** Everything a bug report needs about this check. */
    fun checkDiagnostics(state: HomeUiState.Result): CheckDiagnostics = CheckDiagnostics(
        checkedAt = state.checkedAt,
        device = state.device,
        backends = state.outcomes().map { (id, outcome) ->
            BackendDiagnostics(
                label = backendLabel(id),
                status = when (outcome) {
                    is BackendOutcome.Success -> BackendDiagnostics.Status.OK
                    is BackendOutcome.Failure -> BackendDiagnostics.Status.FAIL
                },
                detail = when (outcome) {
                    is BackendOutcome.Success ->
                        "${outcome.version.inFull()}, ${outcome.sizeBytes} bytes, md5 ${outcome.md5 ?: "-"}" +
                            if (outcome.isIncomplete) ", other entries unreadable" else ""
                    is BackendOutcome.Failure -> outcome.technicalDetail()
                },
            )
        },
        winner = state.winner?.let(::backendLabel),
        relation = state.relation?.name,
    )

    private fun backendLabel(id: BackendId): String = getApplication<Application>().getString(
        when (id) {
            BackendId.REALME_OTA -> R.string.backend_label_realme_ota
            BackendId.DANIELSPRINGER -> R.string.backend_label_danielspringer
        },
    )

    /**
     * Android 15 and later take the network away from an app soon after it has left the screen, unless
     * a download keeps it in the foreground state. Then [work] could only fail, so it is stopped, and
     * begins again when the user returns.
     *
     * In battery saver Android cuts the connections at once, and the app learns only a moment later
     * that it is not visible any more. So a result with [troublesOf] that kind is held back until then.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun <T : Any> withNetworkAccess(troublesOf: (T) -> List<RequestTrouble>, work: suspend () -> T): T =
        combine(appIsVisible, downloads()) { visible, jobs -> visible || jobs.values.any { it.state.isRunning } }
            .distinctUntilChanged()
            .mapLatest { hasNetwork ->
                if (!hasNetwork) return@mapLatest null
                val result = work()
                val isCutOff = troublesOf(result).any { it == RequestTrouble.Offline || it is RequestTrouble.Connection }
                if (isCutOff) delay(LEAVING_NOTICE_MS)
                result
            }
            .filterNotNull()
            .first()

    private suspend fun runCheck(): HomeUiState {
        val snapshot = readAutoSnapshot()
        if (snapshot.brand == Brand.Other && snapshot.otaVersion.isNullOrBlank()) return HomeUiState.UnsupportedDevice
        val (realme, springer) = coroutineScope {
            val realmeDeferred = async { answerOf { onOffer -> realmeOtaOutcome(snapshot, onOffer) } }
            val springerDeferred = async { answerOf { onOffer -> danielspringerOutcome(snapshot, onOffer) } }
            realmeDeferred.await() to springerDeferred.await()
        }
        return checkResult(snapshot, System.currentTimeMillis(), realme, springer)
    }

    /**
     * What one source has, or why it has nothing. Whatever goes wrong becomes the reason in its row,
     * because an exception would also end the question to the other source, or even the app. A build
     * that the source has named by then is kept, because the user should learn that it exists.
     *
     * The source does its work outside of the check. Some of it cannot be interrupted, such as
     * reading an answer that stops in the middle, and nobody should have to wait for that.
     */
    private suspend fun answerOf(ask: suspend (onOffer: (BuildVersion) -> Unit) -> BackendOutcome): BackendOutcome {
        var offered: BuildVersion? = null
        val answer = viewModelScope.async { ask { offered = it } }
        return try {
            withTimeoutOrNull(sourceTimeLimit) { answer.await() }
                ?: BackendOutcome.Failure(FailureReason.TookTooLong, offered)
        } catch (t: Throwable) {
            // Goes on only if the check was not cancelled. A source can run into a cancellation of its own.
            currentCoroutineContext().ensureActive()
            BackendOutcome.Failure(FailureReason.Unexpected("${t::class.simpleName}: ${t.message}"), offered)
        } finally {
            answer.cancel()
        }
    }

    private suspend fun readAutoSnapshot(): DeviceSnapshot {
        repeat(AUTO_SNAPSHOT_ATTEMPTS - 1) { attempt ->
            val snapshot = withContext(Dispatchers.IO) { getSnapshot() }
            if (!snapshot.otaVersion.isNullOrBlank()) return snapshot
            delay(AUTO_SNAPSHOT_RETRY_DELAY_MS * (attempt + 1))
        }
        return withContext(Dispatchers.IO) { getSnapshot() }
    }

    private suspend fun realmeOtaOutcome(snapshot: DeviceSnapshot, onOffer: (BuildVersion) -> Unit): BackendOutcome =
        when (val lookup = realmeOtaSource.latest(snapshot, onOffer)) {
            is RealmeOtaLookup.Found -> BackendOutcome.Success(
                versionName = lookup.versionName,
                realOtaVersion = lookup.realOtaVersion,
                source = lookup.source,
                displayUrl = lookup.displayUrl,
                sizeBytes = lookup.sizeBytes,
                md5 = lookup.md5,
                securityPatch = lookup.securityPatch,
                expiresAtEpochSeconds = lookup.expiresAtEpochSeconds,
            )
            is RealmeOtaLookup.Failed ->
                BackendOutcome.Failure(FailureReason.RealmeOta(lookup.problem), lookup.offered)
        }

    private suspend fun danielspringerOutcome(snapshot: DeviceSnapshot, onOffer: (BuildVersion) -> Unit): BackendOutcome {
        val model = snapshot.modelCode
        if (model.isBlank() || model == Build.UNKNOWN) return BackendOutcome.Failure(FailureReason.ModelUnreadable)
        return when (val lookup = danielspringerSource.latest(model, snapshot.saleRegion, onOffer)) {
            is DanielspringerLookup.Found -> BackendOutcome.Success(
                versionName = lookup.versionName,
                realOtaVersion = lookup.realOtaVersion,
                source = lookup.source,
                displayUrl = lookup.displayUrl,
                sizeBytes = lookup.sizeBytes,
                md5 = lookup.md5,
                securityPatch = lookup.securityPatch,
                expiresAtEpochSeconds = lookup.expiresAtEpochSeconds,
                isIncomplete = lookup.isIncomplete,
            )
            is DanielspringerLookup.LinkUnverified ->
                BackendOutcome.Failure(FailureReason.Danielspringer(lookup), lookup.offered, lookup.isIncomplete)
            is DanielspringerLookup.Failed -> BackendOutcome.Failure(FailureReason.Danielspringer(lookup))
        }
    }

    companion object {
        /** The sources outlive the screen, because they remember which server wants to be left alone. */
        private val REALME_OTA by lazy { RealmeOtaSource() }
        private val DANIELSPRINGER by lazy { DanielspringerSource() }

        private const val PENDING_DOWNLOAD = "pendingDownload"
        private val JSON = Json { encodeDefaults = true }

        /** Longer than the 700 ms after which the process counts as not visible. */
        private const val LEAVING_NOTICE_MS = 1_000L

        private const val AUTO_SNAPSHOT_ATTEMPTS = 3
        private const val AUTO_SNAPSHOT_RETRY_DELAY_MS = 150L

        /**
         * How long the other source's answer is held back at most. Long enough for a slow connection,
         * and for a request that gets no answer to show as such.
         */
        private val SOURCE_TIME_LIMIT = 30.seconds

        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                HomeViewModel(checkNotNull(this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY]), createSavedStateHandle())
            }
        }
    }
}
