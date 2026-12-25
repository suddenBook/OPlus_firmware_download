package com.desmond.ofd.ui.screens

import android.app.Application
import android.net.Uri
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import com.desmond.ofd.R
import com.desmond.ofd.backend.BackendId
import com.desmond.ofd.backend.danielspringer.DanielspringerLookup
import com.desmond.ofd.backend.danielspringer.DanielspringerSource
import com.desmond.ofd.backend.pickWinner
import com.desmond.ofd.backend.realmeota.RealmeOtaLookup
import com.desmond.ofd.backend.realmeota.RealmeOtaProblem
import com.desmond.ofd.backend.realmeota.RealmeOtaSource
import com.desmond.ofd.device.DeviceProps
import com.desmond.ofd.device.DeviceSnapshot
import com.desmond.ofd.device.SaleRegion
import com.desmond.ofd.device.toDiagnostics
import com.desmond.ofd.download.DownloadCoordinator
import com.desmond.ofd.download.DownloadParams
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
import com.desmond.ofd.firmware.formatFirmwareBytes
import com.desmond.ofd.firmware.technicalDetail
import com.desmond.ofd.http.RequestTrouble
import com.desmond.ofd.http.technicalDetail
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface BackendMessage {
    data class Resource(
        @param:StringRes val resId: Int,
        val args: List<String> = emptyList(),
    ) : BackendMessage
    data class Raw(val value: String) : BackendMessage
}

sealed interface BackendOutcome {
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
         * Optional internal OPPO OTA version like `PLK110_11.A.63_0630_202605061316` —
         * carries the build timestamp but contains letters so it's NOT comparable. Used
         * for build-date extraction and display only.
         */
        val realOtaVersion: String? = null,
    ) : BackendOutcome
    data class Failure(val message: BackendMessage) : BackendOutcome
}

/** Result of asking the ViewModel to begin a download. */
sealed interface DownloadStart {
    data class Started(val id: String) : DownloadStart
    data object AlreadyRunning : DownloadStart
    data class Failed(val reason: String) : DownloadStart
}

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
        val realmeOta: BackendOutcome,
        val danielspringer: BackendOutcome,
        /** The source that won the version comparison; null when nothing succeeded. */
        val winner: BackendId?,
        val winnerOutcome: BackendOutcome.Success?,
    ) : HomeUiState {
        /** Backends in display order, paired with their outcome. */
        fun outcomes(): List<Pair<BackendId, BackendOutcome>> = listOf(
            BackendId.REALME_OTA to realmeOta,
            BackendId.DANIELSPRINGER to danielspringer,
        )
    }
    data class Error(val message: String) : HomeUiState
}


class HomeViewModel(
    application: Application,
    private val realmeOtaSource: RealmeOtaSource = RealmeOtaSource(),
    private val danielspringerSource: DanielspringerSource = DanielspringerSource(),
    private val getSnapshot: () -> DeviceSnapshot = { DeviceProps.snapshot(useShellFallback = true) },
    private val enqueueDownload: (Application, DownloadParams) -> String? = { app, params ->
        DownloadCoordinator.get(app).start(params)
    },
) : AndroidViewModel(application) {

    private val _state = MutableStateFlow<HomeUiState>(HomeUiState.Idle)
    val state: StateFlow<HomeUiState> = _state.asStateFlow()
    private val firmwareUrlProbe = FirmwareUrlProbe()
    // The document picker can recreate the activity. Keep its selection with the ViewModel,
    // including the check that produced it, so the result and its diagnostics stay together.
    internal var pendingDownload: PendingDownload? = null

    /**
     * Tracks the in-flight check coroutine so [reset] can cancel it before it overwrites the
     * freshly-cleared state with a stale Result.
     */
    private var checkJob: Job? = null

    fun checkAuto() {
        checkJob?.cancel()
        checkJob = viewModelScope.launch {
            _state.value = HomeUiState.Loading
            val snapshot = readAutoSnapshot()
                ?: return@launch fail(R.string.error_read_device_properties)
            // Without the phone's region any result could be another region's build.
            val region = snapshot.saleRegion
                ?: return@launch fail(R.string.error_read_device_properties)
            runCheck(snapshot, region)
        }
    }

    fun reset() {
        checkJob?.cancel()
        checkJob = null
        _state.value = HomeUiState.Idle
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
                    sourceLabel = listOfNotNull(captured.winner, hostOf(outcome.displayUrl)).joinToString(" / "),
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
            DownloadStart.Failed(e.message ?: "could not start the download service")
        }
    }

    /**
     * Mint a link the user can paste into a browser or download manager.
     *
     * Always resolved fresh. By the time someone presses Copy the check-time link is usually
     * minutes old, and handing out an expired URL reads as a broken app rather than an expired
     * link — especially now that the Download button mints its own and keeps working.
     *
     * Returns null when no shareable link could be produced.
     */
    suspend fun resolveShareableUrl(outcome: BackendOutcome.Success): String? {
        val url = sourceUrlOf(outcome.source)
        // A gate URL is useless outside the app (it needs the anti-leech header), so resolve it
        // through to the CDN link that anything else can actually fetch.
        return when (val probe = firmwareUrlProbe.probe(url, outcome.sizeBytes, expectedMd5 = outcome.md5)) {
            is FirmwareUrlProbeResult.Success -> probe.resolvedUrl
            is FirmwareUrlProbeResult.Failure -> null
        }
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
        device = state.device,
        backends = state.outcomes().map { (id, outcome) ->
            BackendDiagnostics(
                label = backendLabel(id),
                status = when (outcome) {
                    is BackendOutcome.Success -> BackendDiagnostics.Status.OK
                    is BackendOutcome.Failure -> BackendDiagnostics.Status.FAIL
                },
                detail = when (outcome) {
                    is BackendOutcome.Success -> outcome.versionName
                    is BackendOutcome.Failure -> backendMessageText(outcome.message)
                },
            )
        },
        winner = state.winner?.let(::backendLabel),
    )

    private fun backendLabel(id: BackendId): String = getApplication<Application>().getString(
        when (id) {
            BackendId.REALME_OTA -> R.string.backend_label_realme_ota
            BackendId.DANIELSPRINGER -> R.string.backend_label_danielspringer
        },
    )

    private fun backendMessageText(message: BackendMessage): String = when (message) {
        is BackendMessage.Raw -> message.value
        is BackendMessage.Resource -> getApplication<Application>()
            .getString(message.resId, *message.args.toTypedArray())
    }

    private suspend fun runCheck(snapshot: DeviceSnapshot, region: SaleRegion) {
        // Both branches are wrapped: they run as siblings under one coroutineScope, so an uncaught
        // throw in one of them would cancel the other, leave the UI stuck on Loading, and escape
        // viewModelScope into a crash.
        val (realme, springer) = coroutineScope {
            val realmeDeferred = async { guarded { realmeOtaOutcome(snapshot) } }
            val springerDeferred = async { guarded { danielspringerOutcome(snapshot.modelCode, region) } }
            realmeDeferred.await() to springerDeferred.await()
        }
        val byBackend = mapOf(
            BackendId.REALME_OTA to realme,
            BackendId.DANIELSPRINGER to springer,
        )
        val winner = pickWinner(
            byBackend.mapNotNull { (id, outcome) ->
                (outcome as? BackendOutcome.Success)?.let { id to it.versionName }
            },
        )
        _state.value = HomeUiState.Result(
            marketingName = snapshot.marketName ?: snapshot.productName,
            device = snapshot.toDiagnostics(),
            realmeOta = realme,
            danielspringer = springer,
            winner = winner,
            winnerOutcome = winner?.let { byBackend[it] as? BackendOutcome.Success },
        )
    }

    /** Run one backend, turning any escape into a failure row rather than a dead check. */
    private suspend fun guarded(block: suspend () -> BackendOutcome): BackendOutcome =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            BackendOutcome.Failure(
                BackendMessage.Raw(
                    t.message ?: t::class.simpleName
                        ?: getApplication<Application>().getString(R.string.backend_error_unknown),
                ),
            )
        }

    private suspend fun readAutoSnapshot(): DeviceSnapshot? {
        var last: DeviceSnapshot? = null
        repeat(AUTO_SNAPSHOT_ATTEMPTS) { attempt ->
            val snapshot = withContext(Dispatchers.IO) {
                runCatching { getSnapshot() }.getOrNull()
            }
            if (snapshot != null) {
                last = snapshot
                if (!snapshot.otaVersion.isNullOrBlank()) return snapshot
            }
            if (attempt < AUTO_SNAPSHOT_ATTEMPTS - 1) {
                delay(AUTO_SNAPSHOT_RETRY_DELAY_MS * (attempt + 1))
            }
        }
        return last
    }

    private fun fail(@StringRes messageResId: Int) {
        _state.value = HomeUiState.Error(getApplication<Application>().getString(messageResId))
    }

    private suspend fun realmeOtaOutcome(snapshot: DeviceSnapshot): BackendOutcome =
        when (val lookup = realmeOtaSource.latest(snapshot)) {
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
            is RealmeOtaLookup.Failed -> BackendOutcome.Failure(realmeOtaMessage(lookup))
        }

    private fun realmeOtaMessage(failed: RealmeOtaLookup.Failed): BackendMessage {
        fun text(@StringRes resId: Int): String = getApplication<Application>().getString(resId)
        return when (val problem = failed.problem) {
            RealmeOtaProblem.OtaVersionUnreadable, RealmeOtaProblem.RegionUnreadable ->
                backendMessage(R.string.error_read_device_properties)
            is RealmeOtaProblem.Request -> when (val trouble = problem.trouble) {
                is RequestTrouble.Http -> backendMessage(
                    R.string.backend_error_http,
                    trouble.code.toString(),
                    text(R.string.backend_error_source_unavailable),
                )
                else -> backendMessage(R.string.backend_error_network, trouble.technicalDetail())
            }
            RealmeOtaProblem.NoPackage, is RealmeOtaProblem.OtherRegion ->
                backendMessage(R.string.backend_error_no_download_packet)
            is RealmeOtaProblem.Refused -> backendMessage(
                R.string.backend_error_content,
                listOfNotNull(problem.code, problem.text ?: text(R.string.backend_error_no_message)).joinToString(": "),
            )
            is RealmeOtaProblem.UnexpectedAnswer -> backendMessage(R.string.backend_error_content, problem.detail)
            RealmeOtaProblem.RegionUnconfirmed -> backendMessage(R.string.backend_error_content, "nvId16: -")
            RealmeOtaProblem.AttestationRequired -> backendMessage(R.string.backend_error_gka_required)
            RealmeOtaProblem.NoLink -> backendMessage(R.string.backend_error_no_download_url)
            is RealmeOtaProblem.Link -> when (val link = problem.problem) {
                is LinkProblem.AntiLeech -> backendMessage(R.string.backend_error_antileech_rejected, link.code)
                is LinkProblem.WrongSize -> backendMessage(
                    R.string.backend_error_invalid_firmware_size,
                    formatFirmwareBytes(link.observed),
                )
                else -> backendMessage(
                    R.string.backend_error_download_link_unverified,
                    listOfNotNull(failed.offeredVersion, link.technicalDetail()).joinToString(": "),
                )
            }
        }
    }

    private suspend fun danielspringerOutcome(modelCode: String, region: SaleRegion): BackendOutcome =
        when (val found = danielspringerSource.latest(modelCode, region)) {
            is DanielspringerLookup.Found -> BackendOutcome.Success(
                versionName = found.versionName,
                realOtaVersion = found.realOtaVersion,
                source = found.source,
                displayUrl = found.displayUrl,
                sizeBytes = found.sizeBytes,
                md5 = found.md5,
                securityPatch = found.securityPatch,
                expiresAtEpochSeconds = found.expiresAtEpochSeconds,
            )
            is DanielspringerLookup.Failed -> BackendOutcome.Failure(
                when (found) {
                    DanielspringerLookup.RegionUnreadable -> backendMessage(R.string.error_read_device_properties)
                    DanielspringerLookup.ModelNotListed -> backendMessage(R.string.backend_error_model_not_in_catalog)
                    is DanielspringerLookup.OtherRegionsOnly -> BackendMessage.Raw(
                        "$modelCode is in the danielspringer catalog for ${found.regions.joinToString { it.code }}, " +
                            "but not for ${region.code}",
                    )
                    is DanielspringerLookup.RequestFailed ->
                        backendMessage(R.string.backend_error_network, found.trouble.technicalDetail())
                    is DanielspringerLookup.UnreadableAnswer ->
                        backendMessage(R.string.backend_error_content, found.detail)
                    is DanielspringerLookup.LinkUnverified ->
                        backendMessage(R.string.backend_error_download_link_unverified, found.problem.technicalDetail())
                },
            )
        }

    companion object {
        private const val AUTO_SNAPSHOT_ATTEMPTS = 3
        private const val AUTO_SNAPSHOT_RETRY_DELAY_MS = 150L

        private fun backendMessage(@StringRes resId: Int, vararg args: String): BackendMessage =
            BackendMessage.Resource(resId, args.toList())

        val Factory: ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T {
                val app = extras[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY]
                    ?: error("HomeViewModel requires Application")
                return HomeViewModel(app) as T
            }
        }
    }
}
