package com.desmond.ofd.ui

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.desmond.ofd.R
import com.desmond.ofd.download.DownloadCoordinator
import com.desmond.ofd.download.DownloadEngine
import com.desmond.ofd.download.DownloadRecords
import com.desmond.ofd.download.FileTarget
import com.desmond.ofd.download.NetworkState
import kotlinx.coroutines.flow.flowOf
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h1000dp")
class AppRootTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val temporary = TemporaryFolder()
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @After fun tearDown() = DownloadCoordinator.replaceWith(null)

    @Test fun a_file_left_incomplete_is_marked_on_the_tab_until_the_user_has_dealt_with_it() {
        File(temporary.root, "firmware.zip").writeText("half a file")
        val records = DownloadRecords(File(temporary.root, "downloads.json"))
        records.put(DownloadRecords.Record("old", "content://docs/firmware.zip", "firmware.zip", started = true))
        DownloadCoordinator.replaceWith(
            DownloadCoordinator(
                createEngine = DownloadEngine::create,
                network = flowOf(NetworkState(connected = false)),
                records = records,
                targetFor = { FileTarget(File(temporary.root, it.lastPathSegment!!)) },
                startService = {},
            ),
        )
        compose.setContent { MaterialTheme { AppRoot() } }

        val mark = hasContentDescription(context.getString(R.string.download_needs_attention), substring = true)
        compose.waitUntil(10_000) { compose.onAllNodes(mark, useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
        compose.onNodeWithText(context.getString(R.string.nav_downloads)).performClick()
        compose.onNodeWithText(context.getString(R.string.download_leftover_text)).assertExists()
        compose.onNodeWithText(context.getString(R.string.dismiss)).performClick()
        compose.waitUntil(10_000) { compose.onAllNodes(mark, useUnmergedTree = true).fetchSemanticsNodes().isEmpty() }
    }
}
