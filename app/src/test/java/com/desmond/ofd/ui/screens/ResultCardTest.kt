package com.desmond.ofd.ui.screens

import android.content.ClipboardManager
import android.content.Context
import android.os.SystemClock
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.desmond.ofd.R
import com.desmond.ofd.backend.BuildVersion
import com.desmond.ofd.backend.danielspringer.DanielspringerLookup
import com.desmond.ofd.backend.realmeota.RealmeOtaProblem
import com.desmond.ofd.firmware.FirmwareSource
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
class ResultCardTest {
    @get:Rule val compose = createComposeRule()
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val clipboard get() = context.getSystemService(ClipboardManager::class.java)
    private var state by mutableStateOf<HomeUiState.Result?>(null)
    private var isShown = false
    private var linkCopy by mutableStateOf<LinkCopy>(LinkCopy.None)
    private var downloads = 0
    private val copied = mutableListOf<String>()

    @Test fun a_newer_build_is_offered_without_further_remarks() {
        show(build("CPH2797_17.0.2.300(EX01)"))
        compose.onNodeWithText("17.0.2.300(EX01)").assertIsDisplayed()
        for (remark in listOf(R.string.already_installed, R.string.not_comparable_with_installed)) absent(text(remark))
        assertDownloadIsOffered()
    }

    @Test fun the_installed_build_is_labelled_and_can_still_be_downloaded() {
        show(build("CPH2797_17.0.1.200(EX01)"))
        compose.onNodeWithText(text(R.string.already_installed)).assertIsDisplayed()
        assertDownloadIsOffered()
    }

    @Test fun a_build_that_cannot_be_compared_is_offered_with_a_warning() {
        show(build("CPH2797_11_C.26"))
        compose.onNodeWithText(text(R.string.not_comparable_with_installed)).assertIsDisplayed()
        assertDownloadIsOffered()
    }

    @Test fun an_older_build_is_named_but_not_offered() {
        show(build("CPH2797_17.0.0.100(EX01)"))
        compose.onNodeWithText(text(R.string.nothing_newer)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.newest_is_older, "17.0.0.100(EX01)")).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.backend_older_than_installed, "17.0.0.100(EX01)")).assertIsDisplayed()
        assertNothingIsOffered()
    }

    @Test fun a_newer_build_out_of_reach_is_mentioned_beside_what_is_offered() {
        show(outOfReach("CPH2797_17.0.2.300(EX01)"), build("CPH2797_17.0.1.200(EX01)"))
        compose.onNodeWithText(text(R.string.latest_downloadable_firmware)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.already_installed)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.newer_out_of_reach, "17.0.2.300(EX01)")).assertIsDisplayed()
        assertDownloadIsOffered()
    }

    @Test fun a_phone_is_not_called_up_to_date_when_a_newer_build_is_out_of_reach() {
        show(outOfReach("CPH2797_17.0.2.300(EX01)"), build("CPH2797_17.0.0.100(EX01)"))
        compose.onNodeWithText(text(R.string.newer_exists)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.newer_out_of_reach, "17.0.2.300(EX01)")).assertIsDisplayed()
        for (wrong in listOf(R.string.nothing_newer, R.string.result_incomplete)) absent(text(wrong))
        // The older one that could be had is not the newest available one.
        absent(text(R.string.newest_is_older, "17.0.0.100(EX01)"))
        assertNothingIsOffered()
    }

    @Test fun a_newer_build_out_of_reach_is_named_also_when_there_is_nothing_else() {
        show(outOfReach("CPH2797_17.0.2.300(EX01)"), failure(DanielspringerLookup.ModelNotListed))
        compose.onNodeWithText(text(R.string.newer_exists)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.newer_out_of_reach, "17.0.2.300(EX01)")).assertIsDisplayed()
        absent(text(R.string.no_firmware_found))
        assertNothingIsOffered()
    }

    @Test fun a_check_that_named_a_newer_version_is_not_called_a_failure() {
        val newer = BuildVersion("CPH2797_17.0.2.300(EX01)")
        val refused = DanielspringerLookup.LinkUnverified(LinkProblem.Request(RequestTrouble.Http(403)), newer)
        show(NO_CONNECTION, BackendOutcome.Failure(FailureReason.Danielspringer(refused), newer))
        compose.onNodeWithText(text(R.string.newer_exists)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.newer_out_of_reach, "17.0.2.300(EX01)")).assertIsDisplayed()
        // The other source may be able to deliver it.
        compose.onNodeWithText(text(R.string.result_incomplete)).assertIsDisplayed()
        absent(text(R.string.couldnt_check))
        assertNothingIsOffered()
    }

    @Test fun a_phone_that_seems_up_to_date_may_not_be_if_a_source_gave_no_answer() {
        for ((offered, isDoubtful) in listOf(
            "CPH2797_17.0.1.200(EX01)" to true, "CPH2797_17.0.0.100(EX01)" to true, "CPH2797_17.0.2.300(EX01)" to false,
            "CPH2797_11_C.26" to true,
        )) {
            show(NO_CONNECTION, build(offered))
            compose.onAllNodesWithText(text(R.string.result_incomplete)).assertCountEquals(if (isDoubtful) 1 else 0)
        }
        // This source has answered, only not with a build.
        show(build("CPH2797_17.0.1.200(EX01)"), failure(DanielspringerLookup.ModelNotListed))
        absent(text(R.string.result_incomplete))
        // And this one has named its build, which is no newer.
        val installed = BuildVersion("CPH2797_17.0.1.200(EX01)")
        show(BackendOutcome.Failure(FailureReason.TookTooLong, installed), build("CPH2797_17.0.1.200(EX01)"))
        absent(text(R.string.result_incomplete))
    }

    @Test fun an_entry_of_the_catalog_that_the_app_cannot_read_is_mentioned_because_it_may_be_newer() {
        for ((listed, isDoubtful) in listOf("CPH2797_17.0.1.200(EX01)" to true, "CPH2797_17.0.2.300(EX01)" to false)) {
            show(NO_PACKAGE, build(listed).copy(isIncomplete = true))
            compose.onNodeWithText(text(R.string.backend_lists_unreadable), substring = true).assertIsDisplayed()
            compose.onAllNodesWithText(text(R.string.result_incomplete)).assertCountEquals(if (isDoubtful) 1 else 0)
        }
        // Also if the link of the build that could be read does not work.
        val installed = BuildVersion("CPH2797_17.0.1.200(EX01)")
        val gone = FailureReason.Danielspringer(DanielspringerLookup.LinkUnverified(LinkProblem.PackageGone, installed))
        show(build("CPH2797_17.0.1.200(EX01)"), BackendOutcome.Failure(gone, installed, isIncomplete = true))
        for (told in listOf(R.string.backend_error_package_gone, R.string.backend_lists_unreadable)) {
            compose.onNodeWithText(text(told), substring = true).assertIsDisplayed()
        }
        compose.onNodeWithText(text(R.string.result_incomplete)).assertIsDisplayed()

        show(build("CPH2797_17.0.2.300(EX01)"), build("CPH2797_17.0.2.300(EX01)").copy(isIncomplete = true))
        compose.onNodeWithText(text(R.string.copy_diagnostics)).assertIsDisplayed()
    }

    @Test fun without_an_answer_the_check_has_failed_and_with_one_there_is_no_firmware() {
        val offline = DanielspringerLookup.RequestFailed(RequestTrouble.Offline)
        show(NO_CONNECTION, failure(offline))
        compose.onNodeWithText(text(R.string.couldnt_check)).assertIsDisplayed()
        for (wrong in listOf(R.string.no_firmware_found, R.string.result_incomplete)) absent(text(wrong))
        assertNothingIsOffered()
    }

    @Test fun one_source_that_has_looked_is_enough_to_say_that_there_is_no_firmware() {
        show(NO_CONNECTION, failure(DanielspringerLookup.ModelNotListed))
        compose.onNodeWithText(text(R.string.no_firmware_found)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.result_incomplete)).assertIsDisplayed()
        absent(text(R.string.couldnt_check))
        assertNothingIsOffered()
    }

    @Test fun the_report_is_offered_whenever_a_source_failed() {
        show(build("CPH2797_17.0.2.300(EX01)"), failure(DanielspringerLookup.ModelNotListed))
        compose.onNodeWithText(text(R.string.copy_diagnostics)).performClick()
        compose.waitForIdle()
        assertEquals("the report", clipboard.primaryClip?.getItemAt(0)?.text)
        assertEquals(listOf(text(R.string.diagnostics)), copied)
    }

    @Test fun the_report_is_offered_when_nothing_was_found() {
        show(NO_CONNECTION, failure(DanielspringerLookup.ModelNotListed))
        compose.onNodeWithText(text(R.string.copy_diagnostics)).assertIsDisplayed()
    }

    @Test fun the_report_is_not_offered_when_both_sources_have_answered() {
        show(build("CPH2797_17.0.2.300(EX01)"), build("CPH2797_17.0.2.300(EX01)"))
        absent(text(R.string.copy_diagnostics))
    }

    @Test fun a_copied_link_says_how_long_it_works() {
        val now = SystemClock.elapsedRealtime()
        show(build("CPH2797_17.0.2.300(EX01)"))
        linkCopy = LinkCopy.Copied(expiresAt = now + 9 * 60_000 + 30_000)
        compose.onNodeWithText("Copied link valid for 9m", substring = true).assertIsDisplayed()
        linkCopy = LinkCopy.Copied(expiresAt = now - 1)
        compose.onNodeWithText(text(R.string.url_expired_recheck)).assertIsDisplayed()
        linkCopy = LinkCopy.Copied(expiresAt = null)
        compose.onNodeWithText(text(R.string.copied_to_clipboard, text(R.string.download_url))).assertIsDisplayed()
    }

    @Test fun a_link_that_could_not_be_copied_says_why() {
        show(build("CPH2797_17.0.2.300(EX01)"))
        linkCopy = LinkCopy.Failed(LinkProblem.PackageGone)
        compose.onNodeWithText(text(R.string.backend_error_package_gone)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.copy_url)).assertIsEnabled()
    }

    private fun assertDownloadIsOffered() {
        compose.onNodeWithText(text(R.string.copy_url)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.download_with_size, "8.34 GiB")).performClick()
        assertEquals(1, downloads)
    }

    private fun assertNothingIsOffered() {
        absent(text(R.string.copy_url))
        absent(text(R.string.download_with_size, "8.34 GiB"))
    }

    private fun absent(text: String) = compose.onAllNodesWithText(text).assertCountEquals(0)

    private fun show(realmeOta: BackendOutcome, danielspringer: BackendOutcome = failure(DanielspringerLookup.ModelNotListed)) {
        state = checkResult(FIND_X9_EU, checkedAt = 0, realmeOta, danielspringer)
        if (isShown) return compose.waitForIdle()
        isShown = true
        compose.setContent {
            MaterialTheme {
                ResultCard(
                    state = state!!,
                    linkCopy = linkCopy,
                    onDownloadClick = { downloads++ },
                    onCopyUrlClick = {},
                    onCopied = { copied += it },
                    diagnosticsText = { "the report" },
                )
            }
        }
    }

    private fun text(id: Int, vararg args: Any) = context.getString(id, *args)

    private companion object {
        val NO_CONNECTION =
            BackendOutcome.Failure(FailureReason.RealmeOta(RealmeOtaProblem.Request(RequestTrouble.Offline)))
        val NO_PACKAGE = BackendOutcome.Failure(FailureReason.RealmeOta(RealmeOtaProblem.NoPackage))

        fun outOfReach(versionName: String) = BackendOutcome.Failure(
            FailureReason.RealmeOta(RealmeOtaProblem.Link(LinkProblem.PackageGone)), BuildVersion(versionName),
        )

        fun failure(problem: DanielspringerLookup.Failed) = BackendOutcome.Failure(FailureReason.Danielspringer(problem))

        fun build(versionName: String) = BackendOutcome.Success(
            versionName, FirmwareSource.Direct("https://example.org/a.zip"), "https://example.org/a.zip", 8949830242L, md5 = null,
        )
    }
}
