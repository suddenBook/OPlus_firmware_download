package com.desmond.ofd.download

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.provider.DocumentsContract
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/** The parts as the app puts them together, on a phone without a network. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DownloadWiringTest {
    @get:Rule val temporary = TemporaryFolder()
    private val app: Application = RuntimeEnvironment.getApplication()

    @After fun tearDown() = DownloadCoordinator.replaceWith(null)

    @Test fun a_download_starts_its_service_and_keeps_its_note_out_of_the_backup() = runBlocking {
        shadowOf(app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).setActiveNetworkInfo(null)
        val provider = Robolectric.setupContentProvider(DocumentTargetTest.Documents::class.java, "docs")
        provider.file = temporary.newFile("firmware (1).zip")
        provider.displayName = "firmware (1).zip"
        val coordinator = DownloadCoordinator.get(app)
        val uri = DocumentsContract.buildDocumentUri("docs", "1")

        val id = coordinator.start(DownloadParams("https://cdn.test/file.zip", uri, "firmware.zip", TestFirmware.SIZE, null))!!
        assertEquals(DownloadService::class.java.name, shadowOf(app).nextStartedService.component!!.className)
        val state = withTimeout(10_000) {
            coordinator.jobs.first { it[id]?.state is DownloadState.Paused }.getValue(id).state as DownloadState.Paused
        }
        assertEquals(PauseReason.NO_NETWORK, state.reason)
        assertEquals("firmware (1).zip", state.params.displayName)

        val note = File(app.noBackupFilesDir, "downloads.json")
        assertTrue("firmware (1).zip" in note.readText())
        coordinator.cancel(id)
        withTimeout(10_000) { while (note.exists() || provider.file.exists()) delay(5) }
        assertFalse(coordinator.jobs.value.containsKey(id))
    }
}
