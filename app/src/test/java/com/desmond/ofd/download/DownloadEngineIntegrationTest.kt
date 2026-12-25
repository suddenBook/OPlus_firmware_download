package com.desmond.ofd.download

import android.net.Uri
import com.desmond.ofd.download.DownloadEngine.Outcome
import com.desmond.ofd.download.FakeCdn.Companion.GATE
import com.desmond.ofd.firmware.LinkProblem
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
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
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

/** The whole way from a source's link to a document of the system. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DownloadEngineIntegrationTest {
    @get:Rule val temporary = TemporaryFolder()
    private val cdn = FakeCdn()
    private val time = FastTime()
    private val engine = DownloadEngine(cdn.client, cdn.client, Dispatchers.IO, time::nowMs, time::pause)
    private val transfer = Transfer()

    @Before fun setUp() = ShadowFileSystem.reset()

    @Test fun downloads_the_full_file_from_the_verified_backup_after_manual_cdn_404() = runBlocking {
        cdn.intercept = { if (it.url.host == "gauss-compota-c-cn.allawnfs.com") cdn.error(it, 404) else null }
        val target = temporary.newFile()
        var last: DownloadProgress? = null
        assertEquals(Outcome.Complete, download(target, MANUAL_URL) { last = it })
        assertEquals(DownloadProgress(TestFirmware.SIZE, TestFirmware.SIZE), last)
        assertTrue(cdn.requests.filter { it.header("Range") != "bytes=0-0" }.all {
            it.url.host == "gauss-compotaauto-c-cn.allawnfs.com"
        })
        TestFirmware.assertComplete(target)
        assertEquals(TestFirmware.md5, engine.md5(documentOf(target)) {})
    }

    @Test fun reports_probe_404_without_starting_a_blind_full_download() = runBlocking {
        cdn.intercept = { cdn.error(it, 404) }
        val target = temporary.newFile().apply { writeText("existing content") }
        val outcome = download(target, "https://example.org/file.zip")
        assertEquals(Outcome.Failed(DownloadFailure.BadLink(LinkProblem.PackageGone)), outcome)
        assertEquals("only the probe, no blind full GET", 1, cdn.requests.size)
        assertEquals("existing content", target.readText())
    }

    @Test fun a_final_answer_of_the_gate_ends_the_download_and_a_passing_error_does_not() = runBlocking {
        for ((code, problem) in listOf(2306 to LinkProblem.AntiLeech("2306"), 2404 to LinkProblem.PackageGone)) {
            cdn.requests.clear()
            cdn.interceptGate = { cdn.gateError(it, code) }
            assertEquals(Outcome.Failed(DownloadFailure.BadLink(problem)), download(temporary.newFile(), GATE))
            assertEquals("gate code $code", 1, cdn.requests.size)
        }

        val refusals = AtomicInteger()
        cdn.interceptGate = { if (refusals.incrementAndGet() < 3) cdn.gateError(it, 500) else null }
        val target = temporary.newFile()
        assertEquals(Outcome.Complete, download(target, GATE))
        TestFirmware.assertComplete(target)
        assertEquals(3, refusals.get())
    }

    @Test fun refreshes_a_404_during_parallel_download_without_restarting_the_file() = runBlocking {
        cdn.intercept = {
            if (it.url.encodedPath == "/1.zip" && it.header("Range") != "bytes=0-0") cdn.error(it, 404) else null
        }
        val target = temporary.newFile()
        assertEquals(Outcome.Complete, download(target, GATE))
        assertEquals("concurrent 404s share a refresh", 2, cdn.links.get())
        TestFirmware.assertComplete(target)
    }

    @Test fun replacing_a_larger_target_truncates_the_old_trailing_bytes() = runBlocking {
        val target = temporary.newFile()
        java.io.RandomAccessFile(target, "rw").use { it.setLength(TestFirmware.SIZE + 64) }
        assertEquals(Outcome.Complete, download(target, "https://example.org/file.zip"))
        TestFirmware.assertComplete(target)
    }

    @Test fun a_server_that_asks_for_an_absurd_wait_is_just_a_busy_one() = runBlocking {
        val answers = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.responseHeaders.add("Retry-After", "99999999999")
            exchange.sendResponseHeaders(503, -1)
            exchange.close()
            answers.incrementAndGet()
        }
        server.start()
        try {
            // With the connections of the app, because OkHttp reads such an answer itself, and would end the app.
            val outcome = DownloadEngine.create().download(
                "http://127.0.0.1:${server.address.port}/file.zip", documentOf(temporary.newFile()), transfer,
                TestFirmware.SIZE, null,
                giveUpAfterMs = { if (answers.get() < 2) DownloadEngine.GIVE_UP_AFTER_MS else 0 },
            ) {}
            assertEquals(Outcome.Stalled("HTTP 503"), outcome)
        } finally {
            server.stop(0)
        }
    }

    @Test fun too_little_space_on_the_volume_leaves_the_document_alone() = runBlocking {
        ShadowFileSystem.freeBytes = 5L shl 20
        val target = temporary.newFile().apply { writeText("existing content") }
        val failure = (download(target, "https://example.org/file.zip") as Outcome.Failed).failure
        assertEquals(DownloadFailure.NoSpace(needed = TestFirmware.SIZE + (500L shl 20), free = 5L shl 20), failure)
        assertEquals("existing content", target.readText())
    }

    private suspend fun download(
        target: File,
        sourceUrl: String,
        onProgress: (DownloadProgress) -> Unit = {},
    ) = engine.download(
        sourceUrl, documentOf(target), transfer, TestFirmware.SIZE, TestFirmware.md5, onProgress = onProgress,
    )

    private fun documentOf(file: File) = DocumentTarget(RuntimeEnvironment.getApplication(), Uri.fromFile(file))

    private companion object {
        const val MANUAL_URL = "https://gauss-compota-c-cn.allawnfs.com/remove-test/g-test/component-ota/file.zip?Signature=test"
    }
}
