package com.desmond.ofd.ui.screens

import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import com.desmond.ofd.diag.CheckDiagnostics
import com.desmond.ofd.diag.DeviceDiagnostics
import com.desmond.ofd.download.DownloadParams
import com.desmond.ofd.firmware.FirmwareSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class HomeViewModelDownloadTest {
    @Test fun hands_the_unresolved_source_to_the_foreground_work_and_keeps_the_selected_check() {
        var queued: DownloadParams? = null
        val viewModel = HomeViewModel(RuntimeEnvironment.getApplication(), SavedStateHandle(), enqueueDownload = { _, params ->
            queued = params
            "queued-id"
        })
        val check = CheckDiagnostics(
            device = DeviceDiagnostics(model = "PLK110"), backends = emptyList(), winner = "realme-ota",
        )
        val selected = BackendOutcome.Success(
            versionName = "PLK110_16.0.10.500(CN01)",
            source = FirmwareSource.Gate("https://component-ota-cn.allawntech.com/downloadCheck?id=plk110"),
            displayUrl = "https://gauss-compota-c-cn.allawnfs.com/component-ota/file.zip?Expires=1785462000",
            sizeBytes = 9146672362L, md5 = "2cbe1af4dece932fff62c81f5e6dbb68",
        )
        val result = viewModel.startDownload(Uri.parse("content://documents/selected"), selected, "firmware.zip", check)
        assertEquals(DownloadStart.Started("queued-id"), result)
        assertEquals("https://component-ota-cn.allawntech.com/downloadCheck?id=plk110", queued!!.sourceUrl)
        assertSame(check, queued.diagnostics!!.check)
        assertEquals(selected.md5, queued.expectedMd5)
    }

    @Test fun a_report_does_not_name_the_server_that_google_picked_for_the_users_provider() {
        var queued: DownloadParams? = null
        val viewModel = HomeViewModel(RuntimeEnvironment.getApplication(), SavedStateHandle(), enqueueDownload = { _, params ->
            queued = params
            "queued-id"
        })
        val selected = BackendOutcome.Success(
            "CPH2749_17.0.2.301(EX01)", FirmwareSource.Direct("https://android.googleapis.com/packages/a.zip"),
            displayUrl = "https://rr6---sn-uhvcpaxoa-bg9e.gvt1.com/packages/data/a.zip?mip=203.0.113.7", sizeBytes = 1, md5 = null,
        )
        val check = CheckDiagnostics(device = DeviceDiagnostics(model = "CPH2749"), backends = emptyList(), winner = "danielspringer.at")
        viewModel.startDownload(Uri.parse("content://documents/selected"), selected, "firmware.zip", check)
        assertEquals("danielspringer.at / android.googleapis.com", queued!!.diagnostics!!.sourceLabel)
    }

    @Test fun service_start_failure_is_reported_to_the_ui() {
        val viewModel = HomeViewModel(RuntimeEnvironment.getApplication(), SavedStateHandle(), enqueueDownload = { _, _ ->
            throw IllegalStateException("Service start refused")
        })
        val selected = BackendOutcome.Success(
            "PLK110_16.0.10.500(CN01)", FirmwareSource.Direct("https://example.org/file.zip"),
            displayUrl = "https://example.org/file.zip", sizeBytes = 9146672362L, md5 = null,
        )
        val result = viewModel.startDownload(Uri.parse("content://documents/selected"), selected, "firmware.zip")
        assertEquals(DownloadStart.Failed("Service start refused"), result)
    }
}
