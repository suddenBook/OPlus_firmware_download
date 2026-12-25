package com.desmond.ofd.download

import com.desmond.ofd.backend.danielspringer.DanielspringerLookup
import com.desmond.ofd.backend.danielspringer.DanielspringerSource
import com.desmond.ofd.device.SaleRegion
import com.desmond.ofd.firmware.FirmwareSource
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** Downloads several GB only with explicit opt-in. The temporary package is always deleted. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LiveDownloadTest {
    @Test fun downloads_and_hashes_the_complete_plk110_package() = runBlocking {
        assumeTrue(System.getenv("OFD_LIVE_DOWNLOAD") == "1")
        val lookup = DanielspringerSource().latest("PLK110", SaleRegion.CHINA)
        assertTrue("lookup failed: $lookup", lookup is DanielspringerLookup.Found)
        val version = lookup as DanielspringerLookup.Found
        assertTrue("A checksum is required for this live verification", !version.md5.isNullOrBlank())
        val engine = DownloadEngine.create()
        val directory = File("build/live-download").apply { mkdirs() }
        val target = File.createTempFile("plk110-", ".zip", directory)
        val document = FileTarget(target)
        try {
            var lastPercent = -10
            val outcome = engine.download(
                sourceUrl = (version.source as FirmwareSource.Gate).gateUrl, target = document, transfer = Transfer(),
                expectedSize = version.sizeBytes, expectedMd5 = version.md5,
                onProgress = { (bytes, total, speed) ->
                    val percent = (bytes * 100 / total).toInt()
                    if (percent >= lastPercent + 10) {
                        println("PLK110 full download: $percent%; $bytes/$total bytes; ${speed / 1024} KiB/s")
                        lastPercent = percent
                    }
                },
            )
            assertEquals(DownloadEngine.Outcome.Complete, outcome)
            assertEquals(version.sizeBytes, target.length())
            val actualMd5 = engine.md5(document) {}
            assertEquals(version.md5, actualMd5)
            println("FULL DOWNLOAD VERIFIED: ${version.versionName}; ${target.length()} bytes; md5=$actualMd5")
        } finally {
            target.delete()
            engine.closeIdleConnections()
        }
    }
}
