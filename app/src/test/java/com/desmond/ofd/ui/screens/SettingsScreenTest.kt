package com.desmond.ofd.ui.screens

import android.app.Application
import android.app.LocaleManager
import android.content.Intent
import android.os.LocaleList
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import com.desmond.ofd.R
import com.desmond.ofd.http.RequestTrouble
import com.desmond.ofd.update.UpdateChecker
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h1000dp")
class SettingsScreenTest {
    @get:Rule val compose = createComposeRule()
    private val app: Application = RuntimeEnvironment.getApplication()
    private var isShown by mutableStateOf(true)

    @Test fun the_update_check_goes_on_while_the_user_looks_at_something_else() {
        val answer = CompletableDeferred<UpdateChecker.Result>()
        show(SettingsViewModel { answer.await() })
        tap(R.string.info_check_for_updates)
        isShown = false
        compose.waitForIdle()
        answer.complete(UpdateChecker.Result.Newer("9.9.9", PAGE, "What is new"))
        isShown = true
        compose.onNodeWithText("What is new").assertExists()

        tap(R.string.info_open_release_page)
        assertEquals(PAGE, shadowOf(app).nextStartedActivity.dataString)
        compose.onAllNodesWithText("What is new").assertCountEquals(0)
        compose.onNodeWithText(text(R.string.info_new_version_short, "9.9.9")).assertExists()
    }

    @Test fun long_release_notes_can_be_read_to_the_end() {
        val notes = (1..200).joinToString("\n") { "Line $it" }
        show(SettingsViewModel { UpdateChecker.Result.Newer("9.9.9", PAGE, notes) })
        tap(R.string.info_check_for_updates)
        val inDialog = compose.onNode(hasScrollAction() and hasAnyAncestor(isDialog()))
        inDialog.performTouchInput { swipeUp() }
        compose.waitForIdle()
        val range = inDialog.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        assertTrue("${range.value()} of ${range.maxValue()}", range.value() > 0f)
        // The buttons must not be pushed off the screen.
        tap(R.string.dismiss)
        compose.onAllNodesWithText(notes).assertCountEquals(0)
    }

    @Test fun the_rate_limit_of_github_is_explained_and_leads_to_the_release_page() {
        show(SettingsViewModel { UpdateChecker.Result.RateLimited(resetAt = null) })
        tap(R.string.info_check_for_updates)
        compose.onAllNodesWithText(text(R.string.info_rate_limited)).assertCountEquals(2) // the row and the dialog
        tap(R.string.info_open_release_page)
        assertEquals(
            "https://github.com/suddenBook/OPlus_firmware_download/releases/latest",
            shadowOf(app).nextStartedActivity.dataString,
        )
        compose.onAllNodesWithText(text(R.string.info_rate_limited)).assertCountEquals(1)
    }

    @Test fun a_failed_update_check_gives_its_reason_in_the_users_words() {
        val results = mutableListOf(UpdateChecker.Result.Failed(RequestTrouble.Offline), UpdateChecker.Result.Failed(null))
        show(SettingsViewModel { results.removeFirst() })
        for (reason in listOf(R.string.backend_error_offline, R.string.info_answer_unreadable)) {
            tap(R.string.info_check_for_updates)
            compose.onNodeWithText(text(R.string.info_check_failed, text(reason))).assertExists()
        }
    }

    @Test fun a_link_that_no_app_can_open_is_not_ignored() {
        shadowOf(app).checkActivities(true)
        show()
        tap(R.string.source_code)
        compose.onNodeWithText(text(R.string.no_app_for_link)).assertExists()
    }

    @Test fun realme_ota_is_credited_without_a_page_to_open() {
        show()
        compose.onNodeWithText("realme-ota").assertHasNoClickAction()
        compose.onNodeWithText("R0rt1z2", substring = true).assertExists()
        assertNull(shadowOf(app).nextStartedActivity)

        compose.onNodeWithText("danielspringer.at").performScrollTo().performClick()
        val opened = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, opened.action)
        assertEquals("roms.danielspringer.at", opened.data!!.host)
    }

    @Test @Config(qualifiers = "w1280dp-h400dp-land")
    fun on_a_tablet_the_content_stays_narrow_and_scrolls_from_everywhere() {
        show()
        val language = compose.onNodeWithText(text(R.string.language_english))
        language.assertWidthIsEqualTo(640.dp)
        val before = language.getUnclippedBoundsInRoot()
        assertEquals(320f, before.left.value, 1f)

        // Next to the content, where the window is empty.
        compose.onRoot().performTouchInput { swipe(Offset(right - 20, bottom - 20), Offset(right - 20, top + 100)) }
        compose.waitForIdle()
        assertTrue(language.getUnclippedBoundsInRoot().top < before.top)
    }

    @Test fun the_language_that_the_app_runs_in_is_ticked_also_when_it_was_chosen_in_the_system_settings() {
        val manager = app.getSystemService(LocaleManager::class.java)
        for ((chosen, row) in listOf(
            "" to R.string.language_system,
            "zh-Hans-CN" to R.string.language_simplified_chinese,
            "zh-Hans" to R.string.language_simplified_chinese,
            "zh-Hant-TW" to R.string.language_traditional_chinese,
            "zh-TW" to R.string.language_traditional_chinese,
            "en-GB" to R.string.language_english,
            "en-US" to R.string.language_english,
        )) {
            manager.applicationLocales = LocaleList.forLanguageTags(chosen)
            isShown = false
            compose.waitForIdle()
            isShown = true
            show()
            val ticked = hasContentDescription(text(R.string.state_selected))
            compose.onAllNodes(ticked).assertCountEquals(1)
            compose.onNode(hasText(text(row)) and ticked).assertExists(chosen)
        }
    }

    private var isSet = false

    private fun show(vm: SettingsViewModel = SettingsViewModel { error("nobody asked for a check") }) {
        if (isSet) return
        isSet = true
        compose.setContent { MaterialTheme { if (isShown) SettingsScreen(vm = vm) } }
    }

    private fun tap(label: Int) {
        val node = compose.onNodeWithText(text(label))
        if (compose.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty()) node.performScrollTo()
        node.performClick()
        compose.waitForIdle()
    }

    private fun text(id: Int, vararg args: Any) = app.getString(id, *args)

    private companion object {
        const val PAGE = "https://github.com/suddenBook/OPlus_firmware_download/releases/tag/v9.9.9"
    }
}
