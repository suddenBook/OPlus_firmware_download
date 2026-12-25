package com.desmond.ofd.ui.screens

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions.Companion.EXTRA_PERMISSIONS
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions.Companion.EXTRA_PERMISSION_GRANT_RESULTS
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.desmond.ofd.R
import com.desmond.ofd.download.DownloadCoordinator
import com.desmond.ofd.download.DownloadEngine
import com.desmond.ofd.download.DownloadParams
import com.desmond.ofd.download.DownloadRecords
import com.desmond.ofd.download.DownloadState
import com.desmond.ofd.download.FileTarget
import com.desmond.ofd.download.NetworkState
import com.desmond.ofd.download.PauseReason
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.io.File

/** From the Download button through the system's file picker to the download. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h1000dp")
class HomeScreenPickerTest {
    @get:Rule val compose = createEmptyComposeRule()
    @get:Rule val temporary = TemporaryFolder()
    private val app: Application = RuntimeEnvironment.getApplication()
    private val downloads = MutableStateFlow(emptyMap<String, DownloadCoordinator.DownloadJob>())
    private val started = mutableListOf<DownloadParams>()
    private var enqueue: (DownloadParams) -> String = { started += it; "id" }

    @Before fun setUp() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        DownloadCoordinator.replaceWith(
            DownloadCoordinator(
                createEngine = DownloadEngine::create,
                network = flowOf(NetworkState(connected = false)),
                records = DownloadRecords(File(temporary.root, "downloads.json")),
                targetFor = { FileTarget(File(temporary.root, it.lastPathSegment!!)) },
                startService = {},
            ),
        )
    }

    @After fun tearDown() = DownloadCoordinator.replaceWith(null)

    @Test fun the_chosen_build_survives_the_end_of_the_app_while_the_picker_is_open() {
        val before = open()
        tapDownload()
        val request = shadowOf(before.get()).nextStartedActivityForResult
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, request.intent.action)

        val saved = Bundle()
        before.pause().stop().saveInstanceState(saved).destroy()
        pick(open(saved), request.requestCode)

        val download = started.single()
        assertEquals(DOCUMENT, download.targetUri)
        assertEquals(OFFERED_LINK, download.sourceUrl)
        assertEquals("CPH2797EEA_CPH2797_17.0.2.300.zip", download.displayName)
        assertEquals(OFFERED_SIZE, download.expectedSize)
        assertEquals(OFFERED_MD5, download.expectedMd5)
        // A report about a failure of this download needs the check that it came from.
        assertEquals("realme-ota", download.diagnostics!!.check.winner)
        assertEquals("CPH2797_17.0.1.200(EX01)", download.diagnostics.check.device.firmwareVersion)
        compose.onNodeWithText(text(R.string.download_started)).assertExists()
    }

    @Test fun a_document_that_nobody_knows_the_purpose_of_is_removed_and_the_user_is_told() {
        val before = open()
        tapDownload()
        val request = shadowOf(before.get()).nextStartedActivityForResult
        val document = temporary.newFile("firmware.zip")

        val saved = Bundle()
        before.pause().stop().saveInstanceState(saved).destroy()
        pick(open(saved, SavedStateHandle()), request.requestCode)

        compose.onNodeWithText(text(R.string.download_choice_lost)).assertExists()
        assertEquals(emptyList<DownloadParams>(), started)
        compose.waitUntil(10_000) { !document.exists() }
    }

    @Test fun the_picker_does_not_open_for_a_build_that_is_being_downloaded() {
        val sameBuild = DownloadParams("", DOCUMENT, "renamed.zip", OFFERED_SIZE, OFFERED_MD5.uppercase())
        val activity = open()
        for (state in listOf(
            DownloadState.Active(sameBuild, 1, 4, 1), DownloadState.Verifying(sameBuild, 1, 4),
            DownloadState.Paused(sameBuild, 1, 4, PauseReason.NO_DATA),
            // Without a checksum the name and the size have to do.
            DownloadState.Active(sameBuild.copy(displayName = "CPH2797EEA_CPH2797_17.0.2.300.zip", expectedMd5 = null), 1, 4, 1),
            // The picker renames files, for example to "firmware (1).zip". The address stays.
            DownloadState.Active(sameBuild.copy(sourceUrl = OFFERED_LINK, expectedMd5 = null), 1, 4, 1),
        )) {
            downloads.value = mapOf("id" to DownloadCoordinator.DownloadJob("id", state))
            tapDownload()
            assertNull("$state", shadowOf(activity.get()).nextStartedActivityForResult)
            compose.onNodeWithText(text(R.string.download_already_in_progress)).assertExists()
        }
        // One that is over does not count, and neither does one for another build.
        for (state in listOf(
            DownloadState.Leftover("renamed.zip", DOCUMENT),
            DownloadState.Active(sameBuild.copy(expectedMd5 = "0".repeat(32)), 1, 4, 1),
        )) {
            downloads.value = mapOf("id" to DownloadCoordinator.DownloadJob("id", state))
            tapDownload()
            val request = shadowOf(activity.get()).nextStartedActivityForResult
            assertNotNull("$state", request)
            activity.get().activityResultRegistry.dispatchResult(request.requestCode, Activity.RESULT_CANCELED, null)
        }
    }

    @Test fun the_picker_opens_after_the_question_about_notifications_whatever_the_answer_is() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        for (answer in listOf(PackageManager.PERMISSION_DENIED, PackageManager.PERMISSION_GRANTED)) {
            val activity = open()
            tapDownload()
            val question = shadowOf(activity.get()).lastRequestedPermission
            assertEquals(listOf(Manifest.permission.POST_NOTIFICATIONS), question.requestedPermissions.toList())
            while (true) {
                // The question itself is an activity of the system, too.
                val opened = shadowOf(activity.get()).nextStartedActivityForResult ?: break
                assertNotEquals(Intent.ACTION_CREATE_DOCUMENT, opened.intent.action)
            }

            activity.get().activityResultRegistry.dispatchResult(
                question.requestCode, Activity.RESULT_OK,
                Intent().putExtra(EXTRA_PERMISSIONS, question.requestedPermissions)
                    .putExtra(EXTRA_PERMISSION_GRANT_RESULTS, intArrayOf(answer)),
            )
            compose.waitForIdle()
            assertEquals(Intent.ACTION_CREATE_DOCUMENT, shadowOf(activity.get()).nextStartedActivityForResult?.intent?.action)
            activity.pause().stop().destroy()
        }
    }

    @Test fun a_missing_picker_is_reported_and_does_not_block_the_button() {
        val activity = open()
        shadowOf(app).checkActivities(true)
        tapDownload()
        compose.onNodeWithText(text(R.string.file_picker_missing)).assertExists()

        shadowOf(app).checkActivities(false)
        tapDownload()
        assertNotNull(shadowOf(activity.get()).nextStartedActivityForResult)
    }

    @Test fun a_download_that_android_does_not_let_start_is_reported_in_the_words_of_the_app() {
        enqueue = { throw IllegalStateException("startForegroundService() not allowed") }
        val activity = open()
        tapDownload()
        pick(activity, shadowOf(activity.get()).nextStartedActivityForResult.requestCode)
        compose.onNodeWithText(text(R.string.download_start_failed)).assertExists()
        compose.onAllNodesWithText("not allowed", substring = true).assertCountEquals(0)
    }

    @Test fun a_double_tap_opens_one_picker() {
        val activity = open()
        tapDownload()
        tapDownload()
        assertNotNull(shadowOf(activity.get()).nextStartedActivityForResult)
        assertNull(shadowOf(activity.get()).nextStartedActivityForResult)
    }

    private fun open(saved: Bundle? = null, savedState: SavedStateHandle? = null): ActivityController<ComponentActivity> {
        val factory = viewModelFactory {
            initializer {
                HomeViewModel(
                    app,
                    savedState = savedState ?: createSavedStateHandle(),
                    realmeOtaSource = oppoWith("CPH2797_17.0.2.300(EX01)"),
                    danielspringerSource = emptyDanielspringer(),
                    getSnapshot = { FIND_X9_EU },
                    enqueueDownload = { _, params -> enqueue(params) },
                    appIsVisible = flowOf(true),
                    downloads = { downloads },
                )
            }
        }
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).create(saved)
        controller.get().setContent { MaterialTheme { HomeScreen(vm = viewModel(factory = factory)) } }
        controller.start()
        if (saved != null) controller.restoreInstanceState(saved)
        return controller.postCreate(saved).resume().visible()
    }

    /** Checks first if that has not been done yet. */
    private fun tapDownload() {
        val download = text(R.string.download_with_size, "8.34 GiB")
        if (compose.onAllNodesWithText(download).fetchSemanticsNodes().isEmpty()) {
            compose.onNodeWithText(text(R.string.check_for_firmware)).performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithText(download).fetchSemanticsNodes().isNotEmpty() }
        }
        compose.onNodeWithText(download).performScrollTo().performClick()
        compose.waitForIdle()
    }

    private fun pick(activity: ActivityController<ComponentActivity>, requestCode: Int) {
        compose.waitForIdle()
        activity.get().activityResultRegistry
            .dispatchResult(requestCode, Activity.RESULT_OK, Intent().setData(DOCUMENT))
        compose.waitForIdle()
    }

    private fun text(id: Int, vararg args: Any) = app.getString(id, *args)

    private companion object {
        val DOCUMENT: Uri = Uri.parse("content://docs/firmware.zip")
    }
}
