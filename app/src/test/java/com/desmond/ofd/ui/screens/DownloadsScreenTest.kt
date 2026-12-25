package com.desmond.ofd.ui.screens

import android.net.Uri
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.desmond.ofd.R
import com.desmond.ofd.download.DownloadCoordinator
import com.desmond.ofd.download.DownloadEngine
import com.desmond.ofd.download.DownloadParams
import com.desmond.ofd.download.DownloadRecords
import com.desmond.ofd.download.DownloadState
import com.desmond.ofd.download.FakeCdn
import com.desmond.ofd.download.FakeCdn.Companion.hang
import com.desmond.ofd.download.FastTime
import com.desmond.ofd.download.FileTarget
import com.desmond.ofd.download.NetworkState
import com.desmond.ofd.download.TestFirmware
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** Taps on the real cards of real downloads. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h1000dp")
class DownloadsScreenTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val temporary = TemporaryFolder()
    private val cdn = FakeCdn()
    private val time = FastTime()
    private val network = MutableStateFlow(NetworkState(connected = false))
    private lateinit var coordinator: DownloadCoordinator

    @Before fun setUp() {
        coordinator = DownloadCoordinator(
            createEngine = { DownloadEngine(cdn.client, cdn.client, Dispatchers.IO, time::nowMs, time::pause) },
            network = network,
            records = DownloadRecords(File(temporary.root, "downloads.json")),
            targetFor = { FileTarget(fileOf(it.lastPathSegment!!).apply { createNewFile() }) },
            startService = {},
        )
        DownloadCoordinator.replaceWith(coordinator)
        compose.setContent { MaterialTheme { DownloadsScreen() } }
    }

    @After fun tearDown() {
        coordinator.jobs.value.keys.forEach(coordinator::cancel)
        DownloadCoordinator.replaceWith(null)
    }

    @Test fun cancelling_deletes_the_file_only_after_the_question() {
        // The connections stop after the first few MiB.
        cdn.beforePiece = { _, call -> if (cdn.served.get() > 8L shl 20) hang(call) }
        network.value = NetworkState(connected = true)
        val id = start("firmware.zip")
        compose.waitUntil(20_000) { ((state(id) as? DownloadState.Active)?.bytesDownloaded ?: 0) > 0 }

        press(R.string.cancel)
        press(R.string.download_keep)
        assertTrue(state(id) is DownloadState.Active)
        assertTrue(fileOf("firmware.zip").exists())

        press(R.string.cancel)
        press(R.string.download_delete_file)
        compose.onNodeWithText(text(R.string.no_active_downloads)).assertExists()
        compose.waitUntil(20_000) { !fileOf("firmware.zip").exists() }
    }

    @Test fun a_double_tap_on_cancel_does_not_reach_the_next_download() {
        start("a.zip")
        val second = start("b.zip")
        compose.onAllNodesWithText(text(R.string.cancel)).assertCountEquals(2)
        repeat(2) { compose.onAllNodesWithText(text(R.string.cancel)).onFirst().performClick() }
        assertEquals(setOf(second), coordinator.jobs.value.keys)
        press(R.string.cancel)
        assertTrue(coordinator.jobs.value.isEmpty())
    }

    @Test @Config(qualifiers = "w1280dp-h800dp")
    fun on_a_tablet_the_cards_stay_narrow() {
        start("a.zip")
        // The card has a padding of 16 dp on both sides.
        compose.onNodeWithText(text(R.string.cancel)).assertWidthIsEqualTo(608.dp)
    }

    private fun start(name: String) = coordinator.start(
        DownloadParams("https://cdn.test/$name", Uri.parse("content://docs/$name"), name, TestFirmware.SIZE, null),
    )!!

    private fun state(id: String) = coordinator.jobs.value[id]?.state
    private fun fileOf(name: String) = File(temporary.root, name)

    private fun press(label: Int) {
        // Buttons ignore a tap that comes right after they have appeared.
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithText(text(label)).performClick()
    }

    private fun text(id: Int) = RuntimeEnvironment.getApplication().getString(id)
}
