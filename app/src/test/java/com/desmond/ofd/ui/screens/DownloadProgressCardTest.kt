package com.desmond.ofd.ui.screens

import android.content.Context
import android.net.Uri
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.desmond.ofd.R
import com.desmond.ofd.download.DownloadFailure
import com.desmond.ofd.download.DownloadParams
import com.desmond.ofd.download.DownloadState
import com.desmond.ofd.download.FileCheck
import com.desmond.ofd.download.PauseReason
import com.desmond.ofd.download.StorageTrouble
import com.desmond.ofd.firmware.LinkProblem
import com.desmond.ofd.http.RequestTrouble
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h1000dp")
class DownloadProgressCardTest {
    @get:Rule val compose = createComposeRule()
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val pressed = mutableListOf<String>()
    private var state by mutableStateOf<DownloadState>(DownloadState.Idle)

    @Test fun a_screen_reader_hears_every_change_of_the_status_and_nothing_else() {
        show(DownloadState.Active(PARAMS, 1, 4, 1))
        val titles = listOf(
            DownloadState.Active(PARAMS, 2, 4, 1) to R.string.downloading,
            DownloadState.Paused(PARAMS, 2, 4, PauseReason.NO_NETWORK) to R.string.download_waiting_for_network,
            DownloadState.Paused(PARAMS, 2, 4, PauseReason.TIME_LIMIT) to R.string.download_paused,
            DownloadState.Paused(PARAMS, 2, 4, PauseReason.MOBILE_DATA_ONLY) to R.string.download_waiting_for_wifi,
            DownloadState.Verifying(PARAMS, 1, 4) to R.string.verifying,
            DownloadState.Completed(PARAMS, FileCheck.VERIFIED) to R.string.download_complete_md5_verified,
            DownloadState.Completed(PARAMS, FileCheck.UNREADABLE) to R.string.download_complete_unreadable,
            DownloadState.Failed(PARAMS, DownloadFailure.Unexpected("")) to R.string.download_failed,
        )
        val announced = compose.onNode(
            SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite),
        )
        // The element has to stay the same one, or its changes are not announced.
        val element = announced.fetchSemanticsNode().id
        for ((next, title) in titles) {
            state = next
            announced.assertTextEquals(text(title))
            assertEquals(element, announced.fetchSemanticsNode().id)
        }
    }

    @Test fun without_a_network_the_card_says_so_and_offers_only_to_cancel() {
        show(DownloadState.Paused(PARAMS, 1L shl 30, 4L shl 30, PauseReason.NO_NETWORK))
        compose.onNodeWithText(text(R.string.download_paused_no_network)).assertIsDisplayed()
        compose.onNodeWithText("1.00 GiB / 4.00 GiB").assertIsDisplayed()
        compose.onAllNodesWithText(text(R.string.download_continue), substring = true).assertCountEquals(0)
        press(R.string.cancel)
        assertEquals(listOf("cancel"), pressed)
    }

    @Test fun on_mobile_data_the_card_asks_before_it_goes_on() {
        show(DownloadState.Paused(PARAMS, 1, 4, PauseReason.MOBILE_DATA_ONLY))
        compose.onNodeWithText(text(R.string.download_paused_mobile_data)).assertIsDisplayed()
        press(R.string.download_continue_on_mobile_data)
        assertEquals(listOf("continue"), pressed)
    }

    @Test fun a_double_tap_on_continue_does_not_allow_mobile_data() {
        show(DownloadState.Paused(PARAMS, 1, 4, PauseReason.TIME_LIMIT))
        press(R.string.download_continue)
        // Continuing finds only mobile data, and the button in the same place now asks for more.
        state = DownloadState.Paused(PARAMS, 1, 4, PauseReason.MOBILE_DATA_ONLY)
        compose.onNodeWithText(text(R.string.download_continue_on_mobile_data)).performClick()
        assertEquals(listOf("continue"), pressed)
        press(R.string.download_continue_on_mobile_data)
        assertEquals(listOf("continue", "continue"), pressed)
    }

    @Test fun after_the_time_limit_or_a_long_silence_the_user_continues() {
        for (reason in listOf(PauseReason.TIME_LIMIT to R.string.download_paused_time_limit, PauseReason.NO_DATA to R.string.download_paused_no_data)) {
            pressed.clear()
            show(DownloadState.Paused(PARAMS, 1, 4, reason.first))
            compose.onNodeWithText(text(reason.second)).assertIsDisplayed()
            press(R.string.download_continue)
            assertEquals(listOf("continue"), pressed)
        }
    }

    @Test fun a_second_copy_explains_why_everything_is_gone_also_while_it_waits() {
        for (state in listOf(
            DownloadState.Active(PARAMS, 0, 4, speedBps = 1, repeated = true),
            DownloadState.Paused(PARAMS, 0, 4, PauseReason.MOBILE_DATA_ONLY, repeated = true),
        )) {
            show(state)
            compose.onNodeWithText(text(R.string.download_repeated)).assertIsDisplayed()
        }
    }

    @Test fun a_stalled_download_says_that_it_is_trying() {
        show(DownloadState.Active(PARAMS, 1, 4, speedBps = 0, stalled = true))
        compose.onNodeWithText(text(R.string.download_stalled)).assertIsDisplayed()
        compose.onAllNodesWithText(text(R.string.download_repeated)).assertCountEquals(0)
    }

    @Test fun an_incomplete_file_is_not_to_be_installed_and_can_be_deleted_or_dismissed() {
        show(DownloadState.Leftover("firmware.zip", TARGET))
        compose.onNodeWithText("firmware.zip").assertIsDisplayed()
        compose.onNodeWithText(text(R.string.download_leftover_text)).assertIsDisplayed()
        press(R.string.download_delete_file)
        press(R.string.dismiss)
        assertEquals(listOf("delete", "dismiss"), pressed)

        show(DownloadState.Leftover("firmware.zip", TARGET, deletionFailed = true))
        compose.onNodeWithText(text(R.string.download_delete_failed)).assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
    }

    @Test fun a_file_that_could_not_be_deleted_is_mentioned() {
        show(DownloadState.Failed(PARAMS, DownloadFailure.Storage(StorageTrouble.FULL, ""), fileRemains = true))
        compose.onNodeWithText(text(R.string.download_error_storage_full)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.download_delete_failed)).assertIsDisplayed()
    }

    @Test fun every_failure_is_explained_without_technical_text() {
        val failures = mapOf(
            DownloadFailure.NoSpace(needed = 9L shl 30, free = 5L shl 30) to
                text(R.string.download_error_no_space, "9.00 GiB", "5.00 GiB"),
            DownloadFailure.NoSpace(needed = 9L shl 30, free = 0) to text(R.string.download_error_no_space, "9.00 GiB", "0 B"),
            DownloadFailure.Storage(StorageTrouble.FILE_TOO_LARGE, DETAIL) to text(R.string.download_error_file_too_large),
            DownloadFailure.Storage(StorageTrouble.NO_ACCESS, DETAIL) to text(R.string.save_location_permission_failed),
            DownloadFailure.Storage(StorageTrouble.OTHER, DETAIL) to text(R.string.download_error_storage),
            DownloadFailure.BadLink(LinkProblem.Request(RequestTrouble.Http(403))) to text(R.string.download_error_http, 403),
            DownloadFailure.BadLink(LinkProblem.AntiLeech("2306")) to text(R.string.backend_error_antileech_rejected, "2306"),
            DownloadFailure.BadLink(LinkProblem.PackageGone) to text(R.string.download_error_package_gone),
            DownloadFailure.BadLink(LinkProblem.GateError("401")) to text(R.string.download_error_gate, "401"),
            DownloadFailure.BadLink(LinkProblem.WrongSize(1, 2)) to text(R.string.download_error_wrong_file),
            DownloadFailure.BadLink(LinkProblem.ChecksumMismatch) to text(R.string.download_error_wrong_file),
            DownloadFailure.BadLink(LinkProblem.Malformed(DETAIL)) to text(R.string.download_error_bad_link),
            DownloadFailure.NoData(DETAIL) to text(R.string.download_error_no_data),
            DownloadFailure.WrongChecksum("a", "b") to text(R.string.download_error_wrong_checksum),
            DownloadFailure.FileReplaced to text(R.string.download_error_file_replaced),
            DownloadFailure.Unexpected(DETAIL) to text(R.string.download_error_unexpected),
        )
        for ((failure, explanation) in failures) {
            show(DownloadState.Failed(PARAMS, failure))
            compose.onNodeWithText(explanation).assertIsDisplayed()
            compose.onAllNodesWithText(DETAIL, substring = true).assertCountEquals(0)
        }
    }

    private var isShown = false

    private fun show(next: DownloadState) {
        state = next
        if (isShown) return
        isShown = true
        compose.setContent {
            MaterialTheme {
                DownloadProgressCard(
                    state = state,
                    onCancel = { pressed += "cancel" },
                    onContinue = { pressed += "continue" },
                    onDismiss = { pressed += "dismiss" },
                    onDeleteFile = { pressed += "delete" },
                )
            }
        }
    }

    private fun press(label: Int, vararg args: Any) {
        // Some buttons ignore a tap that comes right after they have appeared.
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithText(text(label, *args)).performClick()
    }

    private fun text(id: Int, vararg args: Any) = context.getString(id, *args)

    private companion object {
        const val DETAIL = "ErrnoException: pwrite failed"
        val TARGET: Uri = Uri.parse("content://docs/firmware.zip")
        val PARAMS = DownloadParams("", TARGET, "firmware.zip", 4L shl 30, null)
    }
}
